# WideCode — rules for the day R8 is turned back on.
#
# Shrinking is currently off (`isMinifyEnabled = false` in `release`): the 4.8 MB minified release APK that CI produced
# closed on launch, and with no phone in CI the only honest thing to ship is a build that starts. Everything below is
# what a minified build would need before it could be trusted — written down here so the next attempt is a decision,
# not a repeat.

# ---------- the app's own entry points ----------
# Manifest components are kept by AGP's generated rules, but the class *names* of anything the framework or a
# reflection path constructs must survive, and members of anything a serialized form names must not be renamed.
-keep class app.ocmobile.OcApp { *; }
-keep class app.ocmobile.MainActivity { *; }
-keepclassmembers class app.ocmobile.** { *; }
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# ---------- WorkManager ----------
# `RecoveryWakeWorker` is instantiated from the class name stored in WorkManager's own database: a renamed worker is a
# ClassNotFoundException the first time the phone wakes the app to resume a session.
-keep class * extends androidx.work.ListenableWorker { *; }
-keep class * extends androidx.work.Worker { *; }
-keep class androidx.work.impl.WorkManagerInitializer { *; }
-keepnames class app.ocmobile.widecode.network.RecoveryWakeWorker

# ---------- kotlinx.serialization ----------
# The plugin generates a `Companion.serializer()` and a `$$serializer` object per @Serializable class; reflection finds
# them by name. Every model in `api/Models.kt` and the v2 wire types go through this.
-keepattributes *Annotation*, InnerClasses, Signature, RuntimeVisible*
-keepclassmembers @kotlinx.serialization.Serializable class ** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
-keepclasseswithmembers class ** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class app.ocmobile.**$$serializer { *; }
-keepclassmembers class app.ocmobile.** { *** Companion; }
-if @kotlinx.serialization.Serializable class **
-keep class <1>$$serializer { *; }

# ---------- the Keystore ----------
# `SecretStore` opens the AES key through `KeyStore.getEntry(alias, null)`; the provider classes come from the platform
# and the key alias is a string, but the crypto provider is looked up by name at run time.
-keep class app.ocmobile.widecode.recovery.SecretStore { *; }
-dontwarn javax.crypto.**

# ---------- OkHttp / Coil / Compose ----------
# OkHttp picks its platform implementation reflectively; Coil and Compose resolve a few things by name.
-dontwarn kotlinx.coroutines.**
-keep class okhttp3.internal.platform.** { *; }
-keep class coil.** { *; }
-keepclasseswithmembernames class * {
    native <methods>;
}

# ---------- ML Kit / Google code scanner ----------
# Firebase components register themselves through a `ComponentRegistrar` that R8 full mode keeps no constructor for
# (firebase-components 16.1.0), which once crashed the scanner with an NPE rather than an exception worth reading.
-keep class * implements com.google.firebase.components.ComponentRegistrar { void <init>(); }

# ---------- keep the line numbers a crash report needs ----------
-keepattributes SourceFile, LineNumberTable
-renamesourcefileattribute SourceFile
