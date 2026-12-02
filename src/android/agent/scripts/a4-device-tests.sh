#!/usr/bin/env bash
# A4 integration device tests on ONE named emulator. The serial is required: there is no default, because emulators belong to
# different developers (never emulator-5580 or emulator-5584 here). Never uses installDebug or connectedAndroidTest, which
# target every connected device, and never stops the adb server.
#
#   scripts/a4-device-tests.sh <serial> [childName] [hubHost hubCode]
#
# Prerequisites: ./gradlew :agent:assembleDebug :agent:assembleDebugAndroidTest ; the AVD has no accounts ; the app is not yet
# device owner (this script sets it) or already is.
#
# The optional real hub is the C# hub on this PC (src/android/hub-client/tools/RealHub.cs prints "READY port=N code=XXXX-XXXX-XXXX"),
# which the emulator reaches at 10.0.2.2:
#   dotnet run src/android/hub-client/tools/RealHub.cs -- <dataDir> tests/simulation/fixtures/family-base.json
#   scripts/a4-device-tests.sh <serial> wf-a3-test-child 10.0.2.2:<port> <code>
set -u
SERIAL="${1:?usage: a4-device-tests.sh <serial> [childName] [hubHost hubCode]}"
NAME="${2:-wf-a3-test-child}"
HUB_HOST="${3:-}"
HUB_CODE="${4:-}"
ADB="${ADB:-C:/Users/Eran Finish/AppData/Local/Android/Sdk/platform-tools/adb.exe}"
HERE="$(cd "$(dirname "$0")" && pwd)"
OUT="$(cygpath -w "$HERE/../build/outputs/apk")"
APP="$OUT\debug\agent-debug.apk"
TEST="$OUT\androidTest\debug\agent-debug-androidTest.apk"
PKG=com.webfilter.agent
RUNNER=$PKG.test/androidx.test.runner.AndroidJUnitRunner
T=com.webfilter.agent
a() { MSYS_NO_PATHCONV=1 "$ADB" -s "$SERIAL" "$@"; }
curuser() { a shell am get-current-user | tr -d '[:space:]'; }
# Wake the screen and dismiss the (PIN-less) keyguard of the current user, or UiAutomator sees no window.
unlock() { # wm dismiss-keyguard does not unlock a secondary user on API 31: swipe up, scaled to the screen
  local s w h; s=$(a shell wm size | tail -1 | tr -dc '0-9x'); w=${s%x*}; h=${s#*x}
  # Test emulator only: keep the screen on, or the keyguard returns mid-test and hides the screen under test.
  # stayon only holds on power, and an emulator can report that it is unplugged: simulate AC power (an emulator only).
  a shell dumpsys battery set ac 1
  a shell svc power stayon true; a shell settings put --user current system screen_off_timeout 1800000
  a shell input keyevent KEYCODE_WAKEUP; a shell wm dismiss-keyguard; a shell input keyevent 82
  a shell input swipe $((w / 2)) $((h * 7 / 8)) $((w / 2)) $((h / 5)) 150; sleep 2
}

case "$SERIAL" in emulator-5580|emulator-5584) echo "refusing to touch $SERIAL"; exit 2;; esac
fail=0
run() { # run <user args> <extra -e args> <classes>
  local user="$1" extra="$2" classes="$3" out
  # shellcheck disable=SC2086
  out=$(a shell am instrument $user -w -e childName "$NAME" $extra -e class "$classes" $RUNNER)
  echo "$out"
  echo "$out" | grep -q "^OK (" || { echo "STAGE FAILED: $classes"; fail=1; }
}

a install -r -t "$APP" && a install -r -t "$TEST" || exit 1
a shell dpm set-device-owner $PKG/.admin.AgentAdminReceiver
a shell am switch-user 0; for i in $(seq 1 30); do [ "$(a shell am get-current-user | tr -d "
")" = "0" ] && break; sleep 2; done; sleep 3

echo "== S0 user 0: key store, create the child (A3)"
run "" "" "$T.KeyStoreDeviceTest,$T.ParentUserTest"

CHILD_ID=$(a shell pm list users | tr -d '\r' | grep ":$NAME:" | sed -E 's/.*UserInfo\{([0-9]+):.*/\1/')
echo "child user id: $CHILD_ID"
[ -n "$CHILD_ID" ] || { echo "no child user"; exit 1; }
a shell am start-user -w "$CHILD_ID"
a shell pm install-existing --user "$CHILD_ID" $PKG.test
sleep 10   # the child's first policy pass and its DeviceAdminService start

# A background user stops itself about 30 s after it was started (A3 finding), so it is started again right before each stage.
startchild() { a shell am start-user -w "$CHILD_ID" >/dev/null; sleep 3; }

echo "== S1 user 0: push a policy to the running child"
startchild
run "" "" "$T.BridgeUser0Test#pushesPolicyToTheRunningChild,$T.BridgeUser0Test#aPolicyForAnotherAccountIsRefusedByTheChild"
echo "== S2 child: it was stored and applied to Chrome"
startchild
run "--user $CHILD_ID" "" "$T.BridgeChildTest#pushedPolicyIsStoredAndAppliedToChrome,$T.BridgeChildTest#aPolicyAddressedToAnotherUserIsRefusedInsideTheChild"

echo "== S3 user 0: a snapshot (and, if given, a real hub)"
run "" "" "$T.BridgeUser0Test#acceptsASnapshotForTheChild"

echo "== S4 child: pull and Chrome restrictions"
startchild
run "--user $CHILD_ID" "" "$T.BridgeChildTest#childPullsItsPolicyFromUserZeroAndChromeFollows,$T.ChromeRestrictionsDeviceTest"

echo "== S4b user 0: a real hub (pairing replaces the test snapshot, so it runs after the stages that use it)"
if [ -n "$HUB_HOST" ] && [ -n "$HUB_CODE" ]; then
  run "" "-e hubHost $HUB_HOST -e hubCode $HUB_CODE" "$T.RealHubDeviceTest"
fi

echo "== S5 child, on screen: the share target (UiAutomator sees only the current user, as in A3)"
a shell am switch-user "$CHILD_ID"; for i in $(seq 1 30); do [ "$(a shell am get-current-user | tr -d "
")" = "$CHILD_ID" ] && break; sleep 2; done; sleep 8
unlock
# By default the device is not paired: the child is told so. With a real hub paired in S3 and the child's account linked
# by a parent, pass -e expectShare share_sent through EXPECT_SHARE; to rerun within the hour, EXPECT_SHARE=share_sent,share_rate_limited
# (the hub limits a child's requests per hour, approved ones included). Each run shares new sites, so none is merged.
run "--user $CHILD_ID" "-e expectShare ${EXPECT_SHARE:-share_not_paired}" "$T.ShareActivityDeviceTest"
a shell am switch-user 0; for i in $(seq 1 30); do [ "$(a shell am get-current-user | tr -d "
")" = "0" ] && break; sleep 2; done

if [ "$fail" = 0 ]; then echo "ALL A4 STAGES PASSED"; else echo "SOME A4 STAGES FAILED"; exit 1; fi
