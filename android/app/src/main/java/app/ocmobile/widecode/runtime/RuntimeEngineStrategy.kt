package app.ocmobile.widecode.runtime

import android.content.Context
import app.ocmobile.runtime.Downloader
import app.ocmobile.runtime.RuntimePaths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

/**
 * The one binary WideCode ships outside the APK: the headless engine, built for `linux-arm64` and run inside the
 * on-device PRoot Ubuntu filesystem.
 */
data class EngineSpec(
    val version: String,
    val downloadUrl: String,
    val sha256: String,
)

/** Raised when a platform cannot run the engine at this version of the app. */
class EngineUnavailable(message: String) : IllegalStateException(message)

/**
 * How the app runs the engine. Today there is exactly one real implementation ([ProotUbuntuEngine]); the interface is
 * the seam a future native (bionic, no PTY translation) runtime would implement without touching the UI.
 */
interface RuntimeEngineStrategy {
    val id: String
    val displayName: String

    /** Whether this device can run the engine through this strategy. */
    fun isAvailable(context: Context): Boolean

    /** Downloads and verifies the engine, returning the executable to launch. */
    suspend fun prepare(spec: EngineSpec, onProgress: (Float) -> Unit = {}): File
}

/**
 * SHA-256 checks for the engine binary. A download that does not match the published digest is never executed.
 * The digest code is plain JVM, so it is unit-tested (`EngineIntegrityTest`).
 */
object EngineIntegrity {
    const val BINARY_NAME = "widecode-engine-linux-arm64"

    fun normalizeHex(raw: String): String = raw.trim().lowercase().removePrefix("sha256:")

    fun sha256(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(bytes).joinToString("") { "%02x".format(it) }
    }

    fun sha256(file: File): String = sha256(file.readBytes())

    fun verify(file: File, expectedHex: String): Boolean {
        if (!file.isFile || file.length() == 0L) return false
        val expected = normalizeHex(expectedHex)
        if (expected.length != 64) return false
        return sha256(file).equals(expected, ignoreCase = true)
    }
}

/**
 * Installs the engine into the PRoot rootfs (`/usr/local/bin`), the same tree `opencode serve` already lives in.
 * Reuses the app's [Downloader] (resumable, digest-checked) rather than adding a second download path.
 */
class ProotUbuntuEngine(private val paths: RuntimePaths) : RuntimeEngineStrategy {
    override val id: String = "proot-ubuntu"
    override val displayName: String = "PRoot Ubuntu"

    override fun isAvailable(context: Context): Boolean = paths.localSupported

    override suspend fun prepare(spec: EngineSpec, onProgress: (Float) -> Unit): File = withContext(Dispatchers.IO) {
        if (!paths.rootfsReady) throw EngineUnavailable("The Ubuntu rootfs is not installed yet.")
        val destination = File(paths.rootfs, "usr/local/bin/${EngineIntegrity.BINARY_NAME}")
        Downloader.fetch(spec.downloadUrl, destination, EngineIntegrity.normalizeHex(spec.sha256)) { done, total ->
            onProgress(if (total > 0L) (done.toDouble() / total.toDouble()).toFloat() else 0f)
        }
        if (!EngineIntegrity.verify(destination, spec.sha256)) {
            destination.delete()
            throw EngineUnavailable("The engine download did not match its SHA-256 digest and was discarded.")
        }
        if (!destination.setExecutable(true)) {
            throw EngineUnavailable("Could not mark ${destination.name} executable.")
        }
        destination
    }
}

/**
 * On 32-bit devices there is no PRoot and no arm64 engine: the app still connects to a computer, but never pretends it
 * can run the engine locally.
 */
class NativeBionicEngine : RuntimeEngineStrategy {
    override val id: String = "native-bionic"
    override val displayName: String = "On-device (native)"

    override fun isAvailable(context: Context): Boolean = false

    override suspend fun prepare(spec: EngineSpec, onProgress: (Float) -> Unit): File =
        throw EngineUnavailable("The native engine runtime is not available in this build.")
}

object RuntimeEngines {
    /** The strategy to use on this device. */
    fun resolve(context: Context, paths: RuntimePaths): RuntimeEngineStrategy =
        if (paths.localSupported) ProotUbuntuEngine(paths) else NativeBionicEngine()
}
