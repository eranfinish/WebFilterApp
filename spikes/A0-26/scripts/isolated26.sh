#!/bin/bash
# Runs each cell on its own: cold boot of emulator-5580 (no wipe), wait for boot, then run26.sh <cell> (which
# checks the parent gate first). Used after the first matrix showed that the state of one cell broke the next.
export PATH="$PATH:/c/Users/Eran Finish/AppData/Local/Android/Sdk/platform-tools"
SDK="/c/Users/Eran Finish/AppData/Local/Android/Sdk"
ROOT=/c/Projests/WebFilterApp/WebFilterApp/spikes/A0-26
CELLS=(
  C1-strict-adddns-relay C2-strict-adddns-rst C3-strict-noadddns-relay C4-strict-noadddns-rst
  C5-opportunistic-adddns-relay C6-opportunistic-adddns-rst C7-off-adddns-relay C8-strict-adddns-drop
)
cold_boot() {
  adb -s emulator-5580 emu kill >/dev/null 2>&1
  sleep 15
  nohup "$SDK/emulator/emulator.exe" -avd Medium_Phone_API_37.0 -port 5580 -gpu swiftshader_indirect \
     -no-boot-anim -no-snapshot -memory 3072 -crash-report-mode disabled -no-metrics >/dev/null 2>&1 &
  for i in $(seq 1 40); do
    s=$(timeout 10 adb -s emulator-5580 shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')
    [ "$s" = "1" ] && { echo "booted after $i checks"; return 0; }
    sleep 8
  done
  echo "boot timeout"; return 1
}
cd "$ROOT"
# Optional arguments select cells (e.g. isolated26.sh C3-strict-noadddns-relay C4-strict-noadddns-rst)
if [ $# -gt 0 ]; then CELLS=("$@"); fi
for c in "${CELLS[@]}"; do
  echo "##### isolated run: $c"
  cold_boot || { echo "SKIP $c: no boot"; continue; }
  sleep 20   # settle: DPC, always-on and network come up
  # After a cold boot the child user is stopped: start it, or the DPC broadcasts to user 10 return nothing.
  adb -s emulator-5580 shell am start-user -w 10 >/dev/null 2>&1
  sleep 10
  rm -rf "evidence/cells/$c"
  bash scripts/run26.sh "$c"
  # A cell whose setup broadcasts returned nothing did not configure the tunnel: its result is invalid.
  if [ ! -s "evidence/cells/$c/02-cfg.txt" ] || [ ! -s "evidence/cells/$c/03-lockdown.txt" ] || [ ! -s "evidence/cells/$c/04-start.txt" ]; then
    echo "INVALID $c: tunnel setup broadcasts returned nothing (cfg/lockdown/start)" | tee "evidence/cells/$c/INVALID.txt"
  fi
done
echo "isolated matrix finished"
