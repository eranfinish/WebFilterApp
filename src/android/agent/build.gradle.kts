// :agent — the Android app: Device Owner / Profile Owner, tunnel, managed Chrome, Hebrew RTL UI.
// minSdk 28 (Android 9): the lowest version with Private DNS, which the hybrid model rests on
// (ANDROID-PLAN, 2026-11-21). It keeps the S8 test device (API 28) usable; the family tablet is API 31 (A0.9).
// Calls above 28 are gated at runtime and reported as missing capabilities, not assumed.
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.webfilter.agent"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "com.webfilter.agent"
        minSdk = 28
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
    }

    packaging {
        // BouncyCastle jars (via :hub-client) each carry the same OSGi manifest.
        resources.excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":core"))
    implementation(project(":hub-client"))
    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
}
