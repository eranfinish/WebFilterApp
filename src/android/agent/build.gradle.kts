// :agent — the Android app: Device Owner / Profile Owner, tunnel, managed Chrome, Hebrew RTL UI.
// minSdk 28 (Android 9): the lowest version with Private DNS, which the hybrid model rests on
// (ANDROID-PLAN, 2026-11-21). It keeps the S8 test device (API 28) usable; the family tablet is API 31 (A0.9).
// Calls above 28 are gated at runtime and reported as missing capabilities, not assumed.
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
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
    // The agent reads and writes JSON itself (the child policy, the link state) and passes :hub-client's JsonElement around.
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    // QR pairing (ANDROID-PLAN section 5.4): ZXing with its own camera screen, Apache-2.0, no Play Services.
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")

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
    // A4 instrumented tests: a real mutual-TLS handshake with the AndroidKeyStore key (okhttp, its test PKI) and the CSR path.
    androidTestImplementation("com.squareup.okhttp3:okhttp:4.12.0")
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    androidTestImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
    androidTestImplementation("org.bouncycastle:bcpkix-jdk18on:1.78.1")
    androidTestImplementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    testImplementation(kotlin("test"))
    testImplementation("junit:junit:4.13.2")
    // ICU4J stands in for android.icu in JVM tests (IdnMapper), as in :core.
    testImplementation(testFixtures(project(":core")))
    testImplementation("com.ibm.icu:icu4j:75.1")
    testImplementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
}
