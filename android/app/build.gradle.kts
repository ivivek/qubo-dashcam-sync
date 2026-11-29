import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.ivivek.dashcamsync"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.ivivek.dashcamsync"
        minSdk = 29          // WifiNetworkSpecifier (join one Wi-Fi from an app) needs Android 10
        targetSdk = 36
        versionCode = 1
        versionName = "0.1-spike"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

// No dependencies: platform APIs only (keeps the APK tiny and the build offline-friendly).
