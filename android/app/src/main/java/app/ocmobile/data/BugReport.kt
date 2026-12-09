package app.ocmobile.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import app.ocmobile.BuildConfig
import app.ocmobile.Graph

/**
 * "Report a bug": collects the description, phone details and the tail of the server log, and opens
 * a new GitHub issue with the text filled in. The user sees everything on GitHub before sending.
 * The server password and tokens are cut out of the log.
 */
object BugReport {
    /** A crash this soon after a launch is a startup crash: the app never got as far as being usable. */
    const val LAUNCH_WINDOW_MS = 5_000L

    private const val REPO = "Nazatric/WideCode"
    // GitHub cuts links that are too long; the log is shortened so everything fits
    private const val MAX_URL = 7000

    fun body(what: String, withLog: Boolean): String {
        val rt = Graph.runtime.state.value
        val info = listOf(
            "App: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
            "Phone: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            "Interface: ${Graph.prefs.edition}",
            "Server: ${if (Graph.devices.isRemote) "remote" else stateName(rt)}",
        ).joinToString("\n")
        val sb = StringBuilder()
        sb.append("**What happened**\n\n").append(what.trim().ifBlank { "(describe what you did and what went wrong)" }).append("\n\n")
        sb.append("**Device**\n\n```\n").append(info).append("\n```\n")
        if (withLog) {
            lastCrash()?.let { sb.append("\n**Last crash**\n\n```\n").append(clean(it).joinToString("\n")).append("\n```\n") }
            val log = clean(Graph.runtime.log.value.takeLast(60))
            if (log.isNotEmpty()) sb.append("\n**Server log (last lines)**\n\n```\n").append(log.joinToString("\n")).append("\n```\n")
        }
        return sb.toString()
    }

    private fun crashFile() = java.io.File(Graph.app.filesDir, "last-crash.txt")

    /** Written by the crash handler, and the launch that finds it was started within five seconds of it, is the
     *  "it closed on launch" case; a crash an hour into a session is not. */
    private fun bootFile() = java.io.File(Graph.app.filesDir, "last-boot.txt")

    /** Set when the previous launch died within five seconds of starting: the shell shows it above everything. */
    val startupCrash = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)

    /** Milliseconds since the epoch at which this process started, so a crash can be placed against the launch. */
    @Volatile
    var launchAt: Long = 0L
        private set

    /**
     * A crash closes the app before anyone can see why. Its first lines are kept in a file, and the next bug
     * report carries them (with the log, after the same cleaning), so "it crashed" comes with a cause.
     *
     * This is installed as the very first thing [Graph.init] does — before preferences, before the engine, before any
     * screen — because the failure that matters most is the one that happens while those are being set up.
     */
    fun recordCrashes(app: android.app.Application) {
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching {
                val trace = android.util.Log.getStackTraceString(e).lines().filter { it.isNotBlank() }.take(40)
                crashFile().writeText(
                    "launch=${launchAt}\n" +
                        "${java.time.LocalDateTime.now().withNano(0)}, ${BuildConfig.VERSION_NAME}, thread ${t.name}\n" +
                        trace.joinToString("\n"),
                )
            }
            prev?.uncaughtException(t, e)
        }
    }

    /**
     * Marks the start of this launch and decides whether the last one ended in a crash that nobody could have read.
     *
     * Called first in [Graph.init]. A crash file written by an *earlier* launch is a crash of that launch: if this one
     * starts within [LAUNCH_WINDOW_MS] of it, the app died while starting, and the next screen says so instead of
     * pretending nothing happened. The file is then moved aside, so one crash is reported once.
     */
    fun beginLaunch(app: android.app.Application) {
        launchAt = System.currentTimeMillis()
        runCatching { bootFile().writeText(launchAt.toString()) }
        val crash = crashFile()
        if (!crash.exists()) return
        val lines = runCatching { crash.readLines() }.getOrNull().orEmpty()
        val crashedAt = lines.firstOrNull { it.startsWith("launch=") }?.removePrefix("launch=")?.toLongOrNull()
        val wasStartup = isStartupCrash(crashedAt, crash.lastModified(), launchAt)
        if (!wasStartup) return
        startupCrash.value = lines.filterNot { it.startsWith("launch=") }.take(40).joinToString("\n")
        // Keep the text for the bug report, but stop it from being announced by every later launch.
        runCatching { crash.renameTo(java.io.File(app.filesDir, "last-crash-reported.txt")) }
    }

    /**
     * Whether a crash file describes a launch that never got going.
     *
     * [crashedAt] is the crash's own record of the launch it belonged to, [wroteAt] the file's timestamp, and
     * [launchAt] now. A crash counts as a startup crash when its launch marker is within the last day (a stale file
     * from a week ago is history, not a symptom of this install) and the file was written within
     * [LAUNCH_WINDOW_MS] of that marker. A crash an hour into a long session must not be reported as "closed on
     * launch": the screen says exactly that sentence.
     */
    fun isStartupCrash(crashedAt: Long?, wroteAt: Long, launchAt: Long): Boolean {
        if (crashedAt == null) return false
        if (crashedAt < launchAt - 24 * 3600_000L) return false
        return wroteAt - crashedAt in 0..LAUNCH_WINDOW_MS
    }

    fun dismissStartupCrash() {
        startupCrash.value = null
    }

    /** The last crash of the past week — reported or not — if any. */
    private fun lastCrash(): List<String>? = runCatching {
        val f = listOf(crashFile(), java.io.File(Graph.app.filesDir, "last-crash-reported.txt")).firstOrNull { it.exists() && it.length() > 0 }
            ?: return null
        if (System.currentTimeMillis() - f.lastModified() > 7 * 24 * 3600_000L) null else f.readLines().filterNot { it.startsWith("launch=") }
    }.getOrNull()

    /** Removes the server password and anything that looks like keys and tokens from log lines. */
    private fun clean(lines: List<String>): List<String> {
        val pass = runCatching { Graph.prefs.serverPassword }.getOrDefault("")
        val secret = Regex("""(?i)(password|token|secret|api[_-]?key|authorization)(["'\s:=]+)\S+""")
        val keyLike = Regex("""\b(sk|ghp|gho|ghu|github_pat|xox[abp])[-_][A-Za-z0-9_\-]{8,}""")
        return lines.map { l ->
            var s = if (pass.isNotEmpty()) l.replace(pass, "***") else l
            s = secret.replace(s) { it.groupValues[1] + it.groupValues[2] + "***" }
            keyLike.replace(s, "***")
        }
    }

    fun open(ctx: Context, title: String, what: String, withLog: Boolean) {
        var b = body(what, withLog)
        fun url() = "https://github.com/$REPO/issues/new?title=" + Uri.encode(title.ifBlank { "Bug: " }) + "&body=" + Uri.encode(b)
        // if it doesn't fit, trim the log from the top first, then drop it entirely
        while (url().length > MAX_URL && b.contains("**Server log")) {
            val lines = b.lines().toMutableList()
            val start = lines.indexOfFirst { it.startsWith("**Server log") } + 3
            if (start >= lines.size - 2) { b = body(what, false); break }
            lines.removeAt(start); b = lines.joinToString("\n")
        }
        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url())).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    // simpleName is minified in the release build ("wj2"), so name the states here
    private fun stateName(s: app.ocmobile.runtime.RuntimeState) = when (s) {
        is app.ocmobile.runtime.RuntimeState.NotInstalled -> "not installed"
        is app.ocmobile.runtime.RuntimeState.Installing -> "installing"
        is app.ocmobile.runtime.RuntimeState.InstallFailed -> "install failed: ${s.message}"
        is app.ocmobile.runtime.RuntimeState.Stopped -> "stopped"
        is app.ocmobile.runtime.RuntimeState.Starting -> "starting"
        is app.ocmobile.runtime.RuntimeState.Running -> "running ${s.version}"
        is app.ocmobile.runtime.RuntimeState.Crashed -> "crashed: ${s.message}"
    }
}
