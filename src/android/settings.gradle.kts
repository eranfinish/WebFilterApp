// WebFilter Android agent (ANDROID-PLAN §6). The root files (this one, build.gradle.kts, gradle.properties)
// are owned by the integrator; module work stays inside each module's directory.
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "webfilter-android"

include(":core")            // pure JVM: the engine port and the bundle model
include(":hub-client")      // pure JVM: pairing, mutual TLS, sync, SSE, request queue
include(":scenario-runner") // pure JVM: runs tests/simulation scenarios (platforms: android) against :core
include(":agent")           // the Android app: DPC, tunnel, UI
