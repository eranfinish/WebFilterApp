# WebFilter Android agent

Plan: [docs/ANDROID-PLAN.md](../../docs/ANDROID-PLAN.md). Modules: `:core` (engine), `:hub-client`, `:scenario-runner`, `:agent` (app).

## Build on the dev PC

Gradle needs a short Unix-socket temp dir on this machine, and `local.properties` (gitignored) with forward slashes:

```bash
export JAVA_TOOL_OPTIONS='-Djdk.net.unixdomain.tmpdir=C:\gtmp'
echo 'sdk.dir=C:/Users/<you>/AppData/Local/Android/Sdk' > local.properties
./gradlew test --no-daemon                 # JVM modules
./gradlew :agent:assembleDebug --no-daemon # the app
```

Spike code under `spikes/` is throwaway: reuse its findings (each `REPORT.md`), not its code.
