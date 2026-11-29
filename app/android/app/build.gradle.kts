plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "bryton.app"
    // The one build-core.sh builds with; Gradle needs it to strip the Rust library's debug info from the APK.
    ndkVersion = "30.0.16248370"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        // Same placeholder prefix as the iOS app (Base.xcconfig): nothing personal in git, and a sideload needs no other.
        applicationId = "invalid.example.bryton"
        minSdk = 33
        targetSdk = 37
        versionCode = 1
        versionName = "0.1"
        ndk { abiFilters += "arm64-v8a" }
    }

    buildFeatures { compose = true }

    // The main user only: installDebug otherwise also installs into Samsung's Dual Messenger (its own permissions).
    installation { installOptions += listOf("--user", "0") }

    // Written by build-core.sh: the Rust core and its UniFFI bindings.
    sourceSets["main"].kotlin.directories.add("../Generated/kotlin")
    sourceSets["main"].jniLibs.directories.add("../Generated/jniLibs")
}

dependencies {
    // The UniFFI bindings load the core through JNA; the aar carries its native part for Android.
    implementation("net.java.dev.jna:jna:5.19.1@aar")
    implementation(platform("androidx.compose:compose-bom:2026.11.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.13.0")
}
