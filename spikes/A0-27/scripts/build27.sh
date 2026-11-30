#!/bin/bash
# Manual build for spike A0.27 (same package as A0.26, so the APK updates the provisioned emulator in place). Gradle 8.11.1 fails on this host with "Unable to establish loopback connection"
# (the loopback check enumerates IPv6 link-local addresses with a %scope that Windows rejects), so the same steps
# Gradle would run are done here. Versions match the Gradle files: Kotlin 2.0.21 compiler from the Gradle cache,
# android-36 android.jar, build-tools 36.0.0 (d8, aapt2, apksigner), JUnit 4.13.2.
# Usage (from the kotlin folder):  bash ../scripts/build27.sh
set -euo pipefail
ROOT="/c/Projests/WebFilterApp/WebFilterApp/spikes/A0-27/kotlin"
SDK="/c/Users/Eran Finish/AppData/Local/Android/Sdk"
BT="$SDK/build-tools/36.0.0"
ANDROID_JAR="$SDK/platforms/android-36/android.jar"
DEBUG_KS="/c/Users/Eran Finish/.android/debug.keystore"
G="/c/Users/Eran Finish/.gradle/caches/modules-2/files-2.1"
KC=$(find "$G/org.jetbrains.kotlin/kotlin-compiler-embeddable/2.0.21" -name "kotlin-compiler-embeddable-2.0.21.jar" | head -1)
KSTD=$(find "$G/org.jetbrains.kotlin/kotlin-stdlib/2.0.21" -name "kotlin-stdlib-2.0.21.jar" | head -1)
KSCR=$(find "$G/org.jetbrains.kotlin/kotlin-script-runtime/2.0.21" -name "*.jar" | head -1)
KREF=$(find "$G/org.jetbrains.kotlin/kotlin-reflect/2.0.20" -name "*.jar" | head -1)
KDAE=$(find "$G/org.jetbrains.kotlin/kotlin-daemon-embeddable/2.0.21" -name "*.jar" | head -1)
TROVE=$(find "$G/org.jetbrains.intellij.deps/trove4j" -name "*.jar" | head -1)
CORO=$(find "$G/org.jetbrains.kotlinx/kotlinx-coroutines-core-jvm/1.6.4" -name "*.jar" | head -1)
ANN=$(find "$G/org.jetbrains/annotations/13.0" -name "*.jar" | head -1)
KTEST=$(find "$G/org.jetbrains.kotlin/kotlin-test/2.0.21" -name "kotlin-test-2.0.21.jar" | head -1)
KTJ=$(find "$G/org.jetbrains.kotlin/kotlin-test-junit/2.0.21" -name "kotlin-test-junit-2.0.21.jar" | head -1)
JUNIT=$(find "$G/junit/junit/4.13.2" -name "junit-4.13.2.jar" | head -1)
HAM=$(find "$G/org.hamcrest/hamcrest-core/1.3" -name "hamcrest-core-1.3.jar" | head -1)
KCP="$KC:$KSTD:$KSCR:$KREF:$KDAE:$TROVE:$CORO:$ANN"
OUT="$ROOT/build-manual"
rm -rf "$OUT"; mkdir -p "$OUT"
cd "$ROOT"

kc() { java -cp "$KCP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect "$@"; }

echo "== compile app main"
MAIN_SRC=$(find app/src/main/java -name "*.kt")
kc -jvm-target 17 -classpath "$ANDROID_JAR:$KSTD" -d "$OUT/app-classes" $MAIN_SRC

echo "== compile app unit tests"
TEST_SRC=$(find app/src/test/kotlin -name "*.kt")
kc -jvm-target 17 -classpath "$OUT/app-classes:$ANDROID_JAR:$KSTD:$KTEST:$KTJ:$JUNIT:$HAM" -d "$OUT/test-classes" $TEST_SRC

echo "== run unit tests"
CLASSES=$(cd "$OUT/test-classes" && find . -name "*Test.class" | sed 's#^\./##; s#\.class$##; s#/#.#g')
java -cp "$OUT/test-classes:$OUT/app-classes:$KSTD:$KTEST:$KTJ:$JUNIT:$HAM" org.junit.runner.JUnitCore $CLASSES

echo "== compile probe"
PROBE_SRC=$(find probe/src/main/java -name "*.kt")
kc -jvm-target 17 -classpath "$ANDROID_JAR:$KSTD" -d "$OUT/probe-classes" $PROBE_SRC

# dex_and_package <name> <classesDir> <manifest> <resDir or none> <package>
dex_and_package() {
  local name="$1" cls="$2" manifest="$3" res="$4" pkg="$5"
  jar cf "$OUT/$name-classes.jar" -C "$cls" .
  mkdir -p "$OUT/$name-dex"
  java -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 --release --min-api 31 --lib "$ANDROID_JAR" \
     --output "$OUT/$name-dex" "$OUT/$name-classes.jar" "$KSTD"
  local linkArgs=()
  if [ "$res" != "none" ]; then
    "$BT/aapt2.exe" compile --dir "$res" -o "$OUT/$name-res.zip"
    linkArgs+=("$OUT/$name-res.zip")
  fi
  # The sources have no package attribute (AGP takes it from `namespace`): add it to a copy for aapt2.
  sed "s|<manifest xmlns:android=\"http://schemas.android.com/apk/res/android\"|& package=\"$pkg\"|" "$manifest" > "$OUT/$name-AndroidManifest.xml"
  "$BT/aapt2.exe" link -I "$ANDROID_JAR" --manifest "$OUT/$name-AndroidManifest.xml" \
     --min-sdk-version 31 --target-sdk-version 36 -o "$OUT/$name-unsigned.apk" "${linkArgs[@]}"
  (cd "$OUT/$name-dex" && jar uf "$OUT/$name-unsigned.apk" classes.dex)
  java -jar "$BT/lib/apksigner.jar" sign --ks "$DEBUG_KS" --ks-pass pass:android --key-pass pass:android \
     --ks-key-alias androiddebugkey --out "$OUT/$name.apk" "$OUT/$name-unsigned.apk"
  echo "built $OUT/$name.apk"
}

echo "== dex + package app"
dex_and_package a027-dpc "$OUT/app-classes" app/src/main/AndroidManifest.xml app/src/main/res com.webfilter.spike.a026
echo "== dex + package probe"
dex_and_package a027-probe "$OUT/probe-classes" probe/src/main/AndroidManifest.xml none com.webfilter.spike.a026.probe
