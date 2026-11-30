// :agent — the Android app: Device Owner / Profile Owner, tunnel, managed Chrome, Hebrew RTL UI.
// minSdk 28 (Android 9): the lowest version with Private DNS, which the hybrid model rests on
// (ANDROID-PLAN, 2026-11-21). It keeps the S8 test device (API 28) usable; the family tablet is API 31 (A0.9).
// Calls above 28 are gated at runtime and reported as missing capabilities, not assumed.
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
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

    buildFeatures {
        compose = true
        buildConfig = true
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            // ANDROID-PLAN section 3 lists DISALLOW_DEBUGGING_FEATURES; in a debug build it would lock out adb
            // and development, so it is OFF here and ON in release. See DeviceRestrictions.
            buildConfigField("boolean", "ENFORCE_DEBUGGING_RESTRICTION", "false")
        }
        release {
            isMinifyEnabled = false
            buildConfigField("boolean", "ENFORCE_DEBUGGING_RESTRICTION", "true")
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = false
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

    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")

    androidTestImplementation(composeBom)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.uiautomator:uiautomator:2.3.0")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
}
