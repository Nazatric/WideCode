package app.ocmobile.widecode

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * What a release APK needs, checked as source rather than as a device.
 *
 * The signed release APK of 2026-12-09 was 4.8 MB against the debug build's 19.3 MB, and it closed on launch: R8 had
 * been left on with a ten-line rules file and nothing in CI could see the difference between "small" and "startable".
 * These are the invariants that keep that from happening again by accident —
 *
 *  * shrinking is off unless somebody asks for it with `-Pwidecode.minify=true`, and
 *  * the rules file still contains the keeps a minified build would need (WorkManager instantiates its workers from a
 *    class name stored in its own database; kotlinx.serialization finds `$$serializer` by name; the app's own entry
 *    points are named by the framework), so the day it is switched on it is not the same trap.
 */
class ReleasePackagingTest {
    private fun moduleFile(name: String): File {
        // Unit tests run with the module directory as the working directory, but a Gradle configuration cache can leave
        // the process somewhere else: try the plausible places instead of failing on a path.
        val candidates = listOf(File(name), File("app/$name"), File("../app/$name"))
        return candidates.firstOrNull { it.isFile } ?: error("cannot find $name from ${File(".").absolutePath}")
    }

    @Test
    fun `shrinking is off by default and needs a property to turn on`() {
        val build = moduleFile("build.gradle.kts").readText()
        assertTrue(
            "release must gate R8 behind widecode.minify: " +
                "isMinifyEnabled = minify",
            build.contains("val minify = (findProperty(\"widecode.minify\") as String?) == \"true\"") &&
                build.contains("isMinifyEnabled = minify") &&
                build.contains("isShrinkResources = minify"),
        )
        assertTrue("release must not be debuggable", build.contains("isDebuggable = false"))
        // proot runs executables out of the app's data directory, so its libraries have to be extracted on install.
        assertTrue("jniLibs must stay legacy-packaged", build.contains("jniLibs.useLegacyPackaging = true"))
    }

    @Test
    fun `the rules file keeps what reflection looks up by name`() {
        val rules = moduleFile("proguard-rules.pro").readText()
        val required = listOf(
            "-keep class * extends androidx.work.ListenableWorker { *; }",
            "kotlinx.serialization.KSerializer serializer(...);",
            "-keep class app.ocmobile.OcApp { *; }",
            "-keep class app.ocmobile.MainActivity { *; }",
            "com.google.firebase.components.ComponentRegistrar",
        )
        for (rule in required) assertTrue("proguard-rules.pro lost: $rule", rules.contains(rule))
    }

    @Test
    fun `the manifest extracts native libraries and names our application`() {
        val manifest = moduleFile("src/main/AndroidManifest.xml").readText()
        assertTrue("extractNativeLibs must be true for PRoot", manifest.contains("android:extractNativeLibs=\"true\""))
        assertTrue("the Application class must be named", manifest.contains("android:name=\".OcApp\""))
    }
}
