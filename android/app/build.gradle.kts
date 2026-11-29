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
        versionName = "0.2"
    }

    buildFeatures { buildConfig = true }         // BuildConfig.DEBUG gates the mock camera setting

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

// App: platform APIs only (keeps the APK tiny). JUnit is for the JVM tests only.
dependencies {
    testImplementation("junit:junit:4.13.2")
}

tasks.withType<Test>().configureEach {
    environment("MOCK_URL", providers.environmentVariable("MOCK_URL").getOrElse(""))
    outputs.upToDateWhen { false }               // the mock camera is outside Gradle's view
    testLogging { showStandardStreams = true }
}
