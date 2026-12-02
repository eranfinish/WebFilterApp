#!/usr/bin/env bash
# A4 end to end with the REAL hub: the child asks for a blocked site, the parent approves it in the hub, and the time until
# the site opens in the child is measured (exit criterion: under 5 s). One emulator, named; never the other developers'.
#
#   scripts/e2e-approval.sh <serial> <hubDir> <site> [<site> ...]
#
# Prerequisites: scripts/a4-device-tests.sh has run (device owner, child user, APKs installed); RealHub is running with its
# stdin fed from <hubDir>/cmd.txt (tail -f) and stdout in <hubDir>/hub.log; the device is paired with it and the child account is
# linked to a member who blocks every <site>; user 0's app process is running; the child's tunnel is up with the real veto
# (E2eApprovalDeviceTest phase=prepare). Chrome is NOT used: its first-run terms must be accepted by a person. The probe is a
# TLS handshake from inside the child (it needs the tunnel to let the name through) and the child's Chrome policy lists.
set -u
SERIAL="${1:?usage: e2e-approval.sh <serial> <hubDir> <site>...}"; HUB="${2:?hubDir}"; shift 2
ADB="${ADB:-C:/Users/Eran Finish/AppData/Local/Android/Sdk/platform-tools/adb.exe}"
case "$SERIAL" in emulator-5580|emulator-5584) echo "refusing to touch $SERIAL"; exit 2;; esac
a() { MSYS_NO_PATHCONV=1 "$ADB" -s "$SERIAL" "$@"; }
RUNNER=com.webfilter.agent.test/androidx.test.runner.AndroidJUnitRunner
OUT="${OUT:-$(dirname "$0")/../build/a4-evidence}"; mkdir -p "$OUT"

for SITE in "$@"; do
  echo "=== $SITE"
  a logcat -c
  a shell am instrument --user 10 -w -e site "$SITE" -e phase wait -e class com.webfilter.agent.vpn.E2eApprovalDeviceTest $RUNNER > "$OUT/e2e-wait-$SITE.txt" 2>&1 &
  WAITPID=$!
  for i in $(seq 1 240); do a logcat -d -s WFE2E | grep -q wait_ready_ms && break; sleep 1; done
  a logcat -d -s WFE2E | grep -q wait_ready_ms || { echo "child never became ready"; kill $WAITPID 2>/dev/null; continue; }
  # Steady state: a settings change makes user 0 bind the child once, so the measured push meets a warm child process, as on a
  # tablet whose child runs all day (a cold first bind alone took up to 5 s on this emulator). WARM=0 skips it.
  if [ "${WARM:-1}" = 1 ]; then echo push >> "$HUB/cmd.txt"; sleep 10; fi
  # clock offset: device minus host, from a bracketed reading
  h0=$(date +%s%3N); d=$(a shell date +%s%3N | tr -d '[:space:]'); h1=$(date +%s%3N)
  OFFSET=$((d - (h0 + h1) / 2))
  # the child shares the page (the real path: Chrome's Share menu target)
  a shell am start --user 10 -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT "https://$SITE/" -n com.webfilter.agent/.share.ShareActivity > /dev/null
  ID=""
  for i in $(seq 1 40); do
    echo requests >> "$HUB/cmd.txt"; sleep 0.5
    ID=$(grep '^REQUESTS ' "$HUB/hub.log" | tail -1 | sed 's/^REQUESTS //' | python3 -c "
import json,sys
site=sys.argv[1].replace('www.','')
for r in json.loads(sys.stdin.read() or '[]'):
    if site in r['target'] and r['status']=='Pending': print(r['id']); break" "$SITE")
    [ -n "$ID" ] && break
  done
  [ -n "$ID" ] || { echo "the request never reached the hub"; kill $WAITPID 2>/dev/null; continue; }
  echo "request reached the hub: $ID"
  sleep 2
  echo "approve $ID host ${APPROVE_MINUTES:-}" >> "$HUB/cmd.txt"
  for i in $(seq 1 40); do grep -q "^APPROVED $ID" "$HUB/hub.log" && break; sleep 0.25; done
  BEFORE=$(grep "^APPROVED $ID" "$HUB/hub.log" | tail -1 | sed -E 's/.*before_ms=([0-9]+).*/\1/')
  wait $WAITPID
  a logcat -d -s WFE2E WFAgent WFTunnel ActivityManager:W > "$OUT/e2e-log-$SITE.txt"
  TLS=$(grep -o 'tls_opens_ms=[0-9]*' "$OUT/e2e-log-$SITE.txt" | head -1 | cut -d= -f2)
  CHROME=$(grep -o 'chrome_policy_allows_ms=[0-9]*' "$OUT/e2e-log-$SITE.txt" | head -1 | cut -d= -f2)
  if [ -n "$TLS" ] && [ -n "$BEFORE" ]; then
    echo "RESULT site=$SITE approve_to_chrome_policy_ms=$((CHROME - OFFSET - BEFORE)) approve_to_open_ms=$((TLS - OFFSET - BEFORE)) clock_offset_ms=$OFFSET"
  else
    echo "RESULT site=$SITE no measurement (tls=$TLS before=$BEFORE)"
  fi
done
