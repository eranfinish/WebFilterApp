#!/usr/bin/env bash
# Device tests for A3 on ONE named emulator (default emulator-5590). Never uses a bare installDebug or
# connectedAndroidTest, which target every connected device.
#
# Prerequisites: ./gradlew :agent:assembleDebug :agent:assembleDebugAndroidTest ; the AVD has no accounts;
# the app is NOT yet device owner (this script sets it), or already is.
set -u
SERIAL="${1:-emulator-5590}"
NAME="${2:-wf-a3-test-child}"
ADB="${ADB:-C:/Users/Eran Finish/AppData/Local/Android/Sdk/platform-tools/adb.exe}"
HERE="$(cd "$(dirname "$0")" && pwd)"
OUT="$(cygpath -w "$HERE/../build/outputs/apk")"
APP="$OUT\debug\agent-debug.apk"
TEST="$OUT\androidTest\debug\agent-debug-androidTest.apk"
PKG=com.webfilter.agent
RUNNER=$PKG.test/androidx.test.runner.AndroidJUnitRunner
a() { MSYS_NO_PATHCONV=1 "$ADB" -s "$SERIAL" "$@"; }
curuser() { a shell am get-current-user | tr -d '[:space:]'; }

case "$SERIAL" in emulator-5580|emulator-5584) echo "refusing to touch $SERIAL"; exit 2;; esac

a install -r -t "$APP" && a install -r -t "$TEST" || exit 1
a shell dpm set-device-owner $PKG/.admin.AgentAdminReceiver

a shell am switch-user 0; for i in $(seq 1 30); do [ "$(a shell am get-current-user | tr -d "")" = "0" ] && break; sleep 2; done; sleep 3
echo "== stage 1: user 0 (device owner)"
a shell am instrument -w -e childName "$NAME" -e class com.webfilter.agent.ParentUserTest,com.webfilter.agent.ParentScreenUiTest,com.webfilter.agent.ParentScreenActionsTest $RUNNER

CHILD_ID=$(a shell pm list users | tr -d '\r' | grep ":$NAME:" | sed -E 's/.*UserInfo\{([0-9]+):.*/\1/')
echo "child user id: $CHILD_ID"
[ -n "$CHILD_ID" ] || { echo "no child user"; exit 1; }
a shell am start-user -w "$CHILD_ID"
a shell pm install-existing --user "$CHILD_ID" $PKG.test

echo "== stage 2: inside the child user"
a shell am switch-user "$CHILD_ID"
sleep 8
# Dismiss the (PIN-less) keyguard of the freshly switched-to user, or UiAutomator cannot inject into it.
a shell input keyevent 82; a shell input swipe 540 1800 540 600 50; sleep 2
a shell am instrument --user "$CHILD_ID" -w -e class com.webfilter.agent.ChildUserTest,com.webfilter.agent.ChildSettingsUiTest $RUNNER
