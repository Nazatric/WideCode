package app.ocmobile.runtime

import app.ocmobile.data.Vault
import app.ocmobile.Graph
import android.app.Application
import android.content.Intent
import androidx.core.content.ContextCompat
import app.ocmobile.api.OpenCodeApi
import app.ocmobile.widecode.runtime.EngineIntegrity
import app.ocmobile.data.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Owns the local server: installs the Ubuntu rootfs and WideCode's engine, runs `widecode-engine serve` inside proot
 * and keeps the process alive.
 *
 * The binary is ours, not upstream OpenCode's. The client speaks v2 (`/api/...`) and only this engine serves it, so a
 * download of `opencode-linux-arm64.tar.gz` here would boot a server the app cannot talk to — which is exactly what
 * used to happen.
 */
class RuntimeController(
    private val app: Application,
    val paths: RuntimePaths,
    private val prefs: Prefs,
    private val api: OpenCodeApi,
) {
    companion object {
        const val ROOTFS_URL = "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.5-base-arm64.tar.gz"
        const val ROOTFS_SHA = "a91d5a93010193712d346d761372b7c9db6dfcf093893161c64ca107f05914f2"
        /** The engine this app is built against. Bumped together with the client, never independently. */
        const val ENGINE_VERSION = "2.0.0-widecode"
        /** Reported by Settings and the updater's bookkeeping; the engine version, not upstream OpenCode's. */
        const val OC_VERSION = ENGINE_VERSION
        const val ENGINE_BIN = "/usr/local/bin/widecode-engine"
        /** The release asset the engine job publishes; the digest sits next to it as `<name>.sha256`. */
        const val ENGINE_URL = "https://github.com/Nazatric/WideCode/releases/latest/download/widecode-engine-linux-arm64"
        const val ENGINE_SHA_URL = "$ENGINE_URL.sha256"

        /**
         * Whether a version the engine reports can be compared with a release tag.
         *
         * A build made outside the release workflow stamps itself `0.0.0-detached-91` or `0.0.0-<branch>-<run>`; that
         * string then went into `Prefs.opencodeVersion`, where the daily update check compared it with real tags and
         * could not make sense of it. On a real install the engine now carries the app's version, so this is the guard
         * for the builds that do not.
         */
        fun isReleaseVersion(version: String): Boolean =
            Regex("""^\d+\.\d+\.\d+([-.+][0-9A-Za-z.+]+)?$""").matches(version) && !version.startsWith("0.0.0-")
    }

    val state = MutableStateFlow<RuntimeState>(
        if (!paths.localSupported || prefs.runtimeReady && paths.opencodeBin.exists()) RuntimeState.Stopped else RuntimeState.NotInstalled
    )
    val log = MutableStateFlow<List<String>>(emptyList())

    private val proot = ProotCommand(paths, prefs, app)
    @Volatile private var process: Process? = null
    @Volatile private var stopRequested = false
    @Volatile private var installing = false

    fun logLine(s: String) = log.update { (it + s).takeLast(600) }

    // ---------- install ----------

    suspend fun install() = withContext(Dispatchers.IO) {
        if (installing || !paths.localSupported) return@withContext
        installing = true
        try {
            step("Preparing", null)
            // The engine is what setup exists for, and a build with nothing published for it cannot get one however
            // much of Ubuntu is unpacked first. Asking for its checksum costs one request and fails in seconds.
            // An engine already on disk is not asked about: resuming an install offline must keep working.
            val digest = if (prefs.engineLocalPath.isBlank() && !paths.engineBin.exists()) fetchDigest() else null
            paths.libDir.mkdirs()
            File(paths.nativeDir, "libtalloc.so").copyTo(File(paths.libDir, "libtalloc.so.2"), overwrite = true)

            if (!paths.rootfsReady) {
                val tgz = File(paths.downloads, "ubuntu-base.tar.gz")
                step("Downloading Ubuntu", 0f)
                Downloader.fetch(ROOTFS_URL, tgz, ROOTFS_SHA) { d, t -> step("Downloading Ubuntu", frac(d, t), mb(d, t)) }
                step("Unpacking Ubuntu", 0f)
                paths.rootfs.deleteRecursively()
                val r = TarExtractor.extract(tgz, paths.rootfs) { d, t -> step("Unpacking Ubuntu", frac(d, t)) }
                logLine("rootfs: ${r.files} files, skipped ${r.skipped}")
                configureRootfs()
                tgz.delete()
            } else {
                noteRootfsBase()
            }

            Vault.restore()
            installEngine(digest)

            prefs.runtimeReady = true
            state.value = RuntimeState.Stopped
        } catch (e: Throwable) {
            logLine("Install failed: ${e.message}")
            state.value = RuntimeState.InstallFailed(e.message ?: e.javaClass.simpleName)
        } finally {
            installing = false
        }
    }

    /**
     * Puts the engine where the rootfs can run it.
     *
     * Two sources: a file the user pointed at (a build from their own machine, for testing CI artifacts), or the release
     * asset with its published SHA-256. The digest is fetched first and checked by [Downloader]; a binary that does not
     * match is deleted rather than executed.
     */
    private suspend fun installEngine(digest: String?) {
        val override = prefs.engineLocalPath
        val destination = paths.engineBin
        destination.parentFile?.mkdirs()
        if (override.isNotBlank()) {
            val source = File(override)
            if (!source.isFile) error("There is no engine at $override")
            step("Installing the engine", 0f)
            source.copyTo(destination, overwrite = true)
            if (!destination.setExecutable(true, false)) error("Could not make the engine executable")
            prefs.opencodeVersion = "local build"
            logLine("engine: installed from $override")
            return
        }
        val expected = digest ?: fetchDigest()
        step("Downloading the WideCode engine", 0f)
        Downloader.fetch(ENGINE_URL, destination, expected) { done, total -> step("Downloading the WideCode engine", frac(done, total), mb(done, total)) }
        if (!EngineIntegrity.verify(destination, expected)) {
            destination.delete()
            error("The engine download did not match its SHA-256 digest and was discarded")
        }
        if (!destination.setExecutable(true, false)) error("Could not make the engine executable")
        prefs.opencodeVersion = ENGINE_VERSION
        logLine("engine: $ENGINE_VERSION, sha256 ${expected.take(12)}…")
    }

    /** The published checksum of the release asset. A 404 here is a build that was never published. */
    private suspend fun fetchDigest(): String = withContext(Dispatchers.IO) {
        val request = okhttp3.Request.Builder().url(ENGINE_SHA_URL).build()
        api.http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                logLine("engine: checksum lookup answered ${response.code} at $ENGINE_SHA_URL")
                error(EngineMessage.forStatus(response.code) ?: "Could not read the engine checksum (${response.code}) from $ENGINE_SHA_URL")
            }
            val text = response.body.string().trim()
            val hex = EngineIntegrity.normalizeHex(text.split('\n').firstOrNull() ?: "")
            if (hex.length != 64) error("The engine checksum at $ENGINE_SHA_URL is not a SHA-256")
            hex
        }
    }

    private fun configureRootfs() {
        fun w(guest: String, text: String) {
            val f = paths.host(guest)
            f.parentFile?.mkdirs()
            f.delete()
            f.writeText(text)
        }
        w("/etc/resolv.conf", "nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
        w("/etc/hosts", "127.0.0.1 localhost\n::1 localhost ip6-localhost\n")
        w("/etc/hostname", "opencode-mobile\n")
        // apt inside proot can't drop privileges to the _apt user.
        w("/etc/apt/apt.conf.d/99proot", "APT::Sandbox::User \"root\";\nAcquire::Retries \"3\";\n")
        Storage.slimApt(paths)
        val pem = app.assets.open("cacert.pem").use { it.readBytes() }
        for (p in listOf("/etc/ssl/certs/ca-certificates.crt", "/etc/ssl/cert.pem")) {
            val f = paths.host(p); f.parentFile?.mkdirs(); f.delete(); f.writeBytes(pem)
        }
        paths.host("/root/work").mkdirs()
        paths.host("/root/.config/opencode").mkdirs()
        paths.host("/tmp").mkdirs()
        File(paths.rootfs, ".oc-configured").writeText("1")
        paths.rootfsStamp.writeText(ROOTFS_SHA)
    }

    /**
     * An image that predates [RuntimePaths.rootfsStamp] cannot be compared with anything, so it is adopted as current
     * rather than reported as out of date — the app has no way to know, and a wrong "Ubuntu is out of date" would cost
     * someone every project in `/root` to satisfy. Only a mismatch after that is a real one.
     */
    private fun noteRootfsBase() {
        val state = RootfsSpec.state(paths.rootfsReady, paths.rootfsStampText, ROOTFS_SHA)
        if (RootfsSpec.adopt(state)) {
            runCatching { paths.rootfsStamp.writeText(ROOTFS_SHA) }
            logLine("rootfs: base recorded as ${ROOTFS_SHA.take(12)}")
        }
        if (state == RootfsSpec.State.Stale) logLine("rootfs: image is from an older base, refresh it in Settings")
    }

    /** Whether the Ubuntu image here came from an older base than the one this build ships. */
    fun rootfsNeedsRefresh(): Boolean =
        RootfsSpec.state(paths.rootfsReady, paths.rootfsStampText, ROOTFS_SHA) == RootfsSpec.State.Stale

    /** The person asked for the newer base: their Ubuntu is deleted and unpacked again, and so is everything in it. */
    suspend fun refreshRootfs() {
        if (installing) return
        logLine("rootfs: refreshing to base ${ROOTFS_SHA.take(12)}")
        resetRuntime()
        install()
    }

    private fun step(name: String, p: Float?, detail: String = "") {
        state.value = RuntimeState.Installing(name, p, detail)
    }
    private fun frac(d: Long, t: Long) = if (t > 0) (d.toFloat() / t).coerceIn(0f, 1f) else null
    private fun mb(d: Long, t: Long) = if (t > 0) "%.0f / %.0f MB".format(d / 1e6, t / 1e6) else "%.0f MB".format(d / 1e6)

    // ---------- run ----------

    suspend fun supervise() = withContext(Dispatchers.IO) {
        stopRequested = false
        Storage.slimApt(paths)
        var failures = 0
        var windowStart = System.currentTimeMillis()
        while (isActive && !stopRequested) {
            state.value = RuntimeState.Starting
            runCatching { killStray() }
            val cmd = proot.build(
                listOf(ENGINE_BIN, "serve", "--hostname", "127.0.0.1", "--port", prefs.serverPort),
                cwd = "/root/work",
                extraEnv = mapOf(
                    "OPENCODE_PASSWORD" to prefs.serverPassword,
                    "OPENCODE_SERVER_PASSWORD" to prefs.serverPassword,
                    "OPENCODE_DISABLE_AUTOUPDATE" to "true",
                ),
            )
            val pb = ProcessBuilder(cmd).redirectErrorStream(true)
            pb.environment().putAll(proot.env())
            val p = try { pb.start() } catch (e: Exception) {
                state.value = RuntimeState.Crashed("Could not start proot: ${e.message}")
                return@withContext
            }
            process = p
            val reader = launch { runCatching { p.inputStream.bufferedReader().forEachLine { logLine(it) } } }
            try {
                var version: String? = null
                val deadline = System.currentTimeMillis() + 120_000
                while (isActive && p.isAlive && System.currentTimeMillis() < deadline && version == null) {
                    val t0 = System.currentTimeMillis()
                    version = try { api.healthVersionOrThrow() } catch (e: Exception) { android.util.Log.d("ocm-health", "err ${e.javaClass.simpleName} ${e.message}"); logLine("health: ${e.javaClass.simpleName} ${e.message}"); null }
                    android.util.Log.d("ocm-health", "version=$version in ${System.currentTimeMillis() - t0}ms")
                    if (version == null) delay(250)
                }
                if (version != null) {
                    state.value = RuntimeState.Running(version)
                    // Keep the build's own version only when it is comparable with release tags; a preview string is
                    // shown in the log, not stored as the installed version.
                    if (isReleaseVersion(version)) prefs.opencodeVersion = version
                    else logLine("engine: reporting $version, keeping ${prefs.opencodeVersion.ifBlank { ENGINE_VERSION }}")
                    failures = 0
                }
                // Watchdog: the process is alive but not answering (hung), so restart it instead of waiting forever.
                val dog = launch {
                    var bad = 0
                    while (isActive && p.isAlive) {
                        delay(15_000)
                        val ok = runCatching { kotlinx.coroutines.withTimeout(10_000) { api.healthVersionOrThrow() } }.isSuccess
                        bad = if (ok) 0 else bad + 1
                        if (bad >= 3) { logLine("Server stopped answering — restarting"); kill(p); break }
                    }
                }
                runInterruptible { p.waitFor() }
                dog.cancel()
            } finally {
                p.destroy()
                if (p.isAlive) { runCatching { p.waitFor(3, TimeUnit.SECONDS) }; if (p.isAlive) p.destroyForcibly() }
                process = null
                reader.cancel()
            }
            if (stopRequested) break
            val code = runCatching { p.exitValue() }.getOrDefault(-1)
            logLine("Server exited (code $code)")
            val now = System.currentTimeMillis()
            if (now - windowStart > 120_000) { failures = 0; windowStart = now }
            failures++
            // Some kernels refuse proot's seccomp filter, and the engine exits before it can answer. One retry without
            // the filter is far better than a phone that installs and then never starts.
            if (failures >= 2 && !prefs.noSeccomp) {
                prefs.noSeccomp = true
                logLine("The engine exited twice quickly — retrying without proot's seccomp filter")
            }
            state.value = RuntimeState.Crashed("Server stopped (code $code). Restarting…")
            // don't give up: restart with a growing pause (up to 30 s) until the user stops the server
            delay((1500L * failures).coerceAtMost(30_000))
        }
        state.value = RuntimeState.Stopped
    }

    /**
     * An `opencode serve` left from an earlier run: proot went away but the server inside it lived on, so the
     * chats still answered while the app said the server was stopped (and a new one could not take the port).
     * It runs under our own user, so it is found in /proc by its arguments and killed.
     */
    private fun killStray() {
        val me = android.os.Process.myPid()
        val port = prefs.serverPort
        File("/proc").listFiles()?.forEach { d ->
            val pid = d.name.toIntOrNull() ?: return@forEach
            if (pid == me) return@forEach
            val args = runCatching { File(d, "cmdline").readText().split('\u0000') }.getOrNull() ?: return@forEach
            if ("serve" in args && "--hostname" in args && args.windowed(2).any { it[0] == "--port" && it[1] == port }) {
                logLine("Stopping a server left from before (pid $pid)")
                android.os.Process.sendSignal(pid, 9)
            }
        }
    }

    /** A hung proot may ignore the polite signal, and waiting for it would keep the server down for good. */
    private fun kill(p: Process) {
        p.destroy()
        if (!runCatching { p.waitFor(4, TimeUnit.SECONDS) }.getOrDefault(false)) p.destroyForcibly()
    }

    /**
     * Back in the app after hours away: the phone may have slept the server into a state where it is alive but
     * deaf. Ask it right away and restart it if it doesn't answer, instead of leaving the screen dead until
     * the watchdog's next minute.
     */
    fun checkNow() {
        if (userStopped || state.value !is RuntimeState.Running) return
        val p = process ?: return startServer()
        Graph.scope.launch(Dispatchers.IO) {
            // a server deep in a reply can be slow to answer: give it time, and never cut a reply that is
            // still running (that ended it with "All fibers interrupted"); the minute watchdog still catches a real hang
            repeat(3) { i ->
                if (runCatching { kotlinx.coroutines.withTimeout(12_000) { api.healthVersionOrThrow() } }.isSuccess) return@launch
                if (Graph.chats.statuses.value.isNotEmpty()) return@launch
                if (i < 2) delay(2_000)
            }
            if (process === p && p.isAlive) { logLine("Server did not answer after the app came back, restarting"); kill(p) }
        }
    }

    /** The user stopped the server: then we don't start it when they come back to the app. */
    @Volatile var userStopped = false

    /** The server process is still alive (after stopServer it doesn't exit right away). */
    val serverAlive get() = process != null

    fun requestStop() {
        stopRequested = true
        process?.destroy()
    }

    /** Start the server through a foreground service, otherwise Android kills the process in the background. */
    fun startServer() {
        val s = state.value
        if (!paths.localSupported) return
        if (s is RuntimeState.NotInstalled || s is RuntimeState.Installing || s is RuntimeState.InstallFailed) return
        userStopped = false
        ContextCompat.startForegroundService(app, Intent(app, ServerService::class.java).setAction(ServerService.ACTION_START))
    }

    /**
     * Stops the engine, waits for the process to be gone, and starts it again.
     *
     * The order is the whole point: a start that races the old process's exit either finds the port still held or the
     * old rootfs still mounted, and the mode the person just chose silently does not apply. Stops are asynchronous, so
     * this waits for the state to leave Running instead of assuming it did.
     */
    fun restartServer() {
        stopServer()
        Graph.scope.launch(Dispatchers.IO) {
            val deadline = System.currentTimeMillis() + 8_000
            while (System.currentTimeMillis() < deadline && (process != null || state.value is RuntimeState.Running)) {
                delay(150)
            }
            withContext(Dispatchers.Main) { startServer() }
        }
    }

    fun stopServer() {
        userStopped = true
        requestStop()
        app.stopService(Intent(app, ServerService::class.java))
        if (state.value !is RuntimeState.NotInstalled) state.value = RuntimeState.Stopped
        Graph.scope.launch(Dispatchers.IO) { delay(3_000); if (userStopped && process == null) runCatching { killStray() } }
    }

    /** A long-running process inside Ubuntu (the updater's test server); the caller stops it. */
    fun startGuest(argv: List<String>, cwd: String, extraEnv: Map<String, String>, logTo: File): Process {
        val pb = ProcessBuilder(proot.build(argv, cwd, extraEnv)).redirectErrorStream(true).redirectOutput(logTo)
        pb.environment().putAll(proot.env())
        return pb.start()
    }

    /** Run a command inside Ubuntu (installing git and so on). */
    suspend fun runGuest(
        argv: List<String>,
        cwd: String = "/root",
        timeoutSec: Long = 900,
        extraEnv: Map<String, String> = emptyMap(),
        onLine: (String) -> Unit = {},
    ): Int = withContext(Dispatchers.IO) {
        val pb = ProcessBuilder(proot.build(argv, cwd, extraEnv)).redirectErrorStream(true)
        pb.environment().putAll(proot.env())
        val p = pb.start()
        val rd = launch { runCatching { p.inputStream.bufferedReader().forEachLine { onLine(it); logLine(it) } } }
        val done = try { runInterruptible { p.waitFor(timeoutSec, TimeUnit.SECONDS) } } finally { if (p.isAlive) p.destroyForcibly() }
        if (!done) { rd.cancel(); return@withContext -1 }
        rd.join()
        p.exitValue()
    }

    /**
     * git, ripgrep and the like: without them the agent in Ubuntu is nearly useless. Compilers (gcc, g++, make,
     * about 250 MB) only when asked. Old uncompressed package lists go first, so the new ones are gzipped.
     */
    suspend fun installDevTools(compilers: Boolean = false, onLine: (String) -> Unit): Int {
        val pkgs = if (compilers) "build-essential" else "git ripgrep curl ca-certificates openssh-client unzip less nano python3"
        val script = "rm -rf /var/lib/apt/lists/* && apt-get update && apt-get install -y --no-install-recommends $pkgs; rc=\$?; apt-get clean; exit \$rc"
        // The sheet that shows this opens on the first line, so it has to have one: an empty output box reads as a
        // feature that did not run, and "Install compilers" was reported as exactly that.
        onLine("apt-get update && apt-get install -y $pkgs")
        onLine("This downloads from Ubuntu's archive; on a slow connection it takes a few minutes.")
        if (!paths.proot.isFile) {
            onLine("Ubuntu is not installed on this phone yet. Finish the setup, then run this again.")
            return 2
        }
        return runCatching {
            Storage.slimApt(paths)
            runGuest(listOf("/bin/bash", "-lc", script), onLine = onLine)
        }.getOrElse { error ->
            onLine("Could not start: " + (error.message ?: error.javaClass.simpleName))
            -1
        }
    }

    fun resetRuntime() {
        Vault.save()
        stopServer()
        paths.rootfs.deleteRecursively()
        paths.downloads.deleteRecursively()
        prefs.runtimeReady = false
        state.value = RuntimeState.NotInstalled
    }
}
