plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

android {
    namespace = "app.ocmobile"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.widecode.android"
        minSdk = 26
        // 28 on purpose: proot runs binaries from the app data directory,
        // and with targetSdk >= 29 Android forbids exec from app_data_file (same as Termux).
        // The APK is distributed as a file, not through Play.
        targetSdk = 28
        // 101 for 1.0.1: the bug-fix release for the first real-device test report.
        versionCode = 101
        versionName = "1.0.1"
        // -Pabi=armeabi-v7a: a build for 32-bit phones without proot, it only connects to a computer
        ndk { abiFilters += (findProperty("abi") as String? ?: "arm64-v8a") }
    }

    // targetSdk 28: see above; not an error for an APK outside Play
    lint { disable += "ExpiredTargetSdkVersion" }

    /**
     * Release signing.
     *
     * The keystore is never in the repository and never in the APK: CI writes it to a temporary file from the
     * `ANDROID_KEYSTORE_BASE64` secret, and the four values arrive as Gradle properties (`-Pwidecode.storeFile=…` and
     * friends), which keeps them out of build logs. A fork's pull request has no secrets, so the release build falls
     * back to the debug key rather than failing: an installable APK is better than a red build nobody can download,
     * and the workflow only publishes a *signed* release when the secrets exist.
     */
    val keystorePath: String? = (findProperty("widecode.storeFile") as String?)?.takeIf { it.isNotBlank() }
    val keystorePassword = (findProperty("widecode.storePassword") as String?)?.takeIf { it.isNotBlank() }
    val releaseAlias = (findProperty("widecode.keyAlias") as String?)?.takeIf { it.isNotBlank() } ?: "release"
    val keyPassword = (findProperty("widecode.keyPassword") as String?)?.takeIf { it.isNotBlank() }
    val signingReady = keystorePath != null && File(keystorePath!!).isFile && keystorePassword != null && keyPassword != null

    signingConfigs {
        if (signingReady) {
            create("release") {
                // The four properties are named explicitly through `this`: bare `storePassword` would resolve to the
                // local values above and the script would fail to compile.
                this.storeFile = File(keystorePath!!)
                this.storePassword = keystorePassword
                this.keyAlias = releaseAlias
                this.keyPassword = keyPassword
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
        }
        release {
            /**
             * R8 is **off** by default.
             *
             * The signed release APK that shipped from CI on 2026-12-09 was 4.8 MB against the debug build's 19.3 MB,
             * and it closed the moment it was opened on a phone: full-mode R8 with a ten-line rules file had removed
             * something the launch path needs, and there is no device in CI to catch that. An APK that starts is worth
             * more than 14 MB, so shrinking stays off until someone can verify a minified build on a real phone and
             * then pass `-Pwidecode.minify=true` deliberately. The rules in `proguard-rules.pro` are written for that
             * day; they are simply not enabled by default.
             */
            val minify = (findProperty("widecode.minify") as String?) == "true"
            isMinifyEnabled = minify
            isShrinkResources = minify
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            isDebuggable = false
            // A real key when CI provides one; the debug key otherwise, so a fork's APK still installs.
            signingConfig = if (signingReady) signingConfigs.getByName("release") else signingConfigs.getByName("debug")
        }
    }

    buildFeatures { compose = true; buildConfig = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    packaging {
        // proot and its libraries ship as lib*.so and must be extracted to disk,
        // otherwise they can't be run as executables.
        jniLibs.useLegacyPackaging = true
        jniLibs.keepDebugSymbols += "**/*.so"
        resources.excludes += listOf("/META-INF/{AL2.0,LGPL2.1}", "DebugProbesKt.bin")
    }

    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.androidx.activity.compose)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.coil.compose)
    implementation(libs.coil.network)
    implementation(libs.coil.svg)
    implementation(libs.gms.code.scanner)
    implementation(libs.androidx.fragment)
    implementation(libs.androidx.work)

    testImplementation(libs.junit)
}
