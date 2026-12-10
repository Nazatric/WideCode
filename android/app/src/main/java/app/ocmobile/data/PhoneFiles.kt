package app.ocmobile.data

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import app.ocmobile.Graph
import java.io.File

/**
 * The phone's shared storage, and how much of it the agent may touch.
 *
 * Ubuntu runs in PRoot with only WideCode's own folder visible, which is the right default: an agent that can read every
 * photo is an agent that can leak every photo. All-Files Access is for the case the folder-only world makes impossible —
 * "look at the CSV in Download" — and even then the mode decides whether it may read, or write.
 *
 * Three modes, in the words the settings screen shows:
 *  - Workspace only (default): PRoot sees the workspace and nothing else. /mnt/phone is empty.
 *  - Read & copy: the whole of the phone is readable and copyable into the workspace; writes to it still come back as
 *    an Allow/Deny card.
 *  - Full: read and write, for someone who wants the agent to manage their files.
 *
 * The mode travels into the engine as WIDECODE_EXTERNAL_ACCESS, so the enforcement lives with the tools rather than in
 * the UI: a mode the engine does not recognise is a mode it treats as workspace-only.
 */
object PhoneFiles {
    /** Where the phone's storage appears inside Ubuntu. */
    const val GUEST = "/mnt/phone"

    enum class Mode(val key: String, val title: String, val subtitle: String) {
        WORKSPACE(
            "workspace",
            "Workspace only",
            "The agent sees this project's folder and WideCode's own files. Nothing else on the phone.",
        ),
        READ(
            "read",
            "Read & copy",
            "The agent can read anything on the phone and copy it into the workspace. Its file tools ask before every write, so it cannot change a file without a tap.",
        ),
        FULL(
            "full",
            "Full access",
            "The agent can read and change files anywhere on the phone. Only for a phone you are happy to hand over.",
        ),
    }

    fun mode(): Mode = Mode.entries.firstOrNull { it.key == Graph.prefs.externalAccess } ?: Mode.WORKSPACE

    fun set(mode: Mode) { Graph.prefs.externalAccess = mode.key }

    /** The phone's shared storage root, or null on a phone that has none. */
    fun root(): File? = runCatching { Environment.getExternalStorageDirectory() }.getOrNull()?.takeIf { it.isDirectory }

    /** All-Files Access is a switch in Android's own settings, only on API 30+; below that it is the storage permission. */
    fun granted(ctx: Context): Boolean = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R -> runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)
        else -> ctx.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) == android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    /** The system dialog for All-Files Access. Below API 30 there is none: the runtime permission is asked instead. */
    fun requestIntent(ctx: Context): Intent? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val pkg = Uri.fromParts("package", ctx.packageName, null)
        return Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, pkg)
            .takeIf { it.resolveActivity(ctx.packageManager) != null }
            ?: Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
    }

    fun openSettings(ctx: Activity) {
        runCatching { requestIntent(ctx)?.let { ctx.startActivity(it) } }
            .onFailure { runCatching { ctx.startActivity(Intent(Settings.ACTION_SETTINGS)) } }
    }

    /**
     * The PRoot bind for the phone's storage: only when the mode needs it and Android has allowed it.
     *
     * PRoot has no read-only bind — its `!` suffix only says "do not dereference a symlink at the guest path", which
     * this code used to (wrongly) present as read-only. So the mount is the same in both modes and the difference is
     * enforced by the engine's file tools, which ask before every write under Read & copy. That is a guardrail around
     * the agent, not a lock on the filesystem: saying so is better than a mode that looks like one.
     */
    fun binds(ctx: Context, rootfs: File? = null): List<String> {
        val mode = mode()
        if (mode == Mode.WORKSPACE) return emptyList()
        if (!granted(ctx)) return emptyList()
        val root = root() ?: return emptyList()
        // PRoot refuses a bind whose guest path is missing, and nothing created /mnt/phone: the mount failed and the
        // mode looked like a switch that did nothing. Create the empty mount point inside the rootfs first.
        if (rootfs != null) runCatching { File(rootfs, GUEST.trimStart('/')).mkdirs() }
        return listOf("--bind=${root.path}:$GUEST")
    }

    /**
     * What the engine is told at start: the mode, plus where the phone's storage is mounted.
     *
     * The root is only announced when the bind will actually exist. Telling the engine about /mnt/phone while the
     * permission is missing hands it a directory that is not there, and "file not found" is a worse answer than "this
     * mode reads nothing".
     */
    fun env(ctx: Context?): Map<String, String> = buildMap {
        put("WIDECODE_EXTERNAL_ACCESS", mode().key)
        if (mode() != Mode.WORKSPACE && ctx != null && granted(ctx) && root() != null) put("WIDECODE_EXTERNAL_ROOT", GUEST)
    }

    /**
     * The line under the permission switch.
     *
     * Granting the Android switch does not change the mode, and the mode is what decides whether anything is mounted —
     * so "granted" alone used to still read "Nothing on the phone is visible to the agent", which is true and useless:
     * the person had just done the thing the screen asked for and the screen said it made no difference.
     */
    fun status(ctx: Context): String {
        val mode = mode()
        val allowed = granted(ctx)
        if (mode == Mode.WORKSPACE) {
            return if (allowed)
                "All-Files Access is granted. The mode above still keeps $GUEST empty: pick Read & copy or Full access to use it."
            else "Nothing on the phone is visible to the agent."
        }
        if (!allowed) return "Android has not allowed All-Files Access yet: tap to open the switch."
        val root = root() ?: return "This phone has no shared storage mounted."
        return when (mode) {
            Mode.FULL -> "Full access to $GUEST: the agent can read and change files there."
            else -> "The agent can read and copy from $GUEST (read only)."
        }
    }
}
