// :scenario-runner — runs tests/simulation scenarios marked `platforms: android` against :core (A1 exit criterion).
plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":core"))
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    // IdnMapper backed by ICU4J (tests and tools only; the device uses android.icu).
    implementation(testFixtures(project(":core")))
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
    // Scenario files are read from the repo, not copied: tests/simulation/scenarios relative to src/android.
    systemProperty("webfilter.scenarios", rootProject.projectDir.resolve("../../tests/simulation/scenarios").canonicalPath)
}
