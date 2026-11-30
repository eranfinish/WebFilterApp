// :core — the engine port (ANDROID-PLAN §1) and the bundle model. Pure JVM, no Android APIs.
plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
    `java-test-fixtures`
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    // ICU4J stands in for android.icu in tests (IdnMapper): test fixtures only, never a dependency of the engine.
    testFixturesImplementation("com.ibm.icu:icu4j:75.1")
    testImplementation("com.ibm.icu:icu4j:75.1")
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
    // The differential corpus is read from the source tree (written by tests/AndroidCorpus).
    systemProperty("webfilter.corpus", projectDir.resolve("src/test/resources/corpus").absolutePath)
    systemProperty("webfilter.fixtures", rootProject.projectDir.resolve("../../tests/simulation/fixtures").canonicalPath)
    systemProperty("webfilter.golden", projectDir.resolve("src/test/resources/golden").absolutePath)
}
