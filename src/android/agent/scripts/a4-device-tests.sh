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
a shell am switch-user 0; sleep 5

echo "== S0 user 0: key store, create the child (A3)"
run "" "" "$T.KeyStoreDeviceTest,$T.ParentUserTest"

CHILD_ID=$(a shell pm list users | tr -d '\r' | grep ":$NAME:" | sed -E 's/.*UserInfo\{([0-9]+):.*/\1/')
echo "child user id: $CHILD_ID"
[ -n "$CHILD_ID" ] || { echo "no child user"; exit 1; }
a shell am start-user -w "$CHILD_ID"
a shell pm install-existing --user "$CHILD_ID" $PKG.test
sleep 10   # the child's first policy pass and its DeviceAdminService start

echo "== S1 user 0: push a policy to the running child"
run "" "" "$T.BridgeUser0Test#pushesPolicyToTheRunningChild,$T.BridgeUser0Test#aPolicyForAnotherAccountIsRefusedByTheChild"
echo "== S2 child: it was stored and applied to Chrome"
run "--user $CHILD_ID" "" "$T.BridgeChildTest#pushedPolicyIsStoredAndAppliedToChrome,$T.BridgeChildTest#aPolicyAddressedToAnotherUserIsRefusedInsideTheChild"

echo "== S3 user 0: a snapshot (and, if given, a real hub)"
run "" "" "$T.BridgeUser0Test#acceptsASnapshotForTheChild"
if [ -n "$HUB_HOST" ] && [ -n "$HUB_CODE" ]; then
  run "" "-e hubHost $HUB_HOST -e hubCode $HUB_CODE" "$T.RealHubDeviceTest"
fi

echo "== S4 child: pull, Chrome restrictions, the share target"
run "--user $CHILD_ID" "" "$T.BridgeChildTest#childPullsItsPolicyFromUserZeroAndChromeFollows,$T.ChromeRestrictionsDeviceTest,$T.ShareActivityDeviceTest"

if [ "$fail" = 0 ]; then echo "ALL A4 STAGES PASSED"; else echo "SOME A4 STAGES FAILED"; exit 1; fi
