import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "io.github.ivivek.dashcamsync"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.ivivek.dashcamsync"
        minSdk = 29          // WifiNetworkSpecifier (join one Wi-Fi from an app) needs Android 10
        targetSdk = 36
        versionCode = 1
        versionName = "0.3"
    }

    buildFeatures {
        buildConfig = true                       // BuildConfig.DEBUG gates the mock camera setting
        compose = true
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

// Screens use Compose + Material 3. The sync code (CamSync, SyncService, TapActivity) uses
// platform APIs only. JUnit is for the JVM tests.
dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.01.00"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.activity:activity-compose:1.9.1")
    testImplementation("junit:junit:4.13.2")
}

tasks.withType<Test>().configureEach {
    environment("MOCK_URL", providers.environmentVariable("MOCK_URL").getOrElse(""))
    environment("RECEIVER_PAIRING", providers.environmentVariable("RECEIVER_PAIRING").getOrElse(""))
    outputs.upToDateWhen { false }               // the mock camera / receiver are outside Gradle's view
    testLogging { showStandardStreams = true }
}
