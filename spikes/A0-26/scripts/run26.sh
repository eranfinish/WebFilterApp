#!/bin/bash
# Matrix runner for spike A0.26 (one cell = one Private DNS mode + one 853 mode + addDnsServer on/off).
# Device: emulator-5580 only. Child = user 10 (DPC is its Profile Owner, always-on lockdown VPN).
# Parent = user 0 (DPC is Device Owner, no VPN). Usage:
#   run26.sh                 -> all cells
#   run26.sh <cellName>...   -> the named cells only
export PATH="$PATH:/c/Users/Eran Finish/AppData/Local/Android/Sdk/platform-tools"
export MSYS_NO_PATHCONV=1
S="-s emulator-5580"
DPC=com.webfilter.spike.a026
PROBE=com.webfilter.spike.a026.probe
ROOT=/c/Projests/WebFilterApp/WebFilterApp/spikes/A0-26
EVI="$ROOT/evidence/cells"
SCR="$ROOT/scratch"          # full logcat and dumpsys copies: working files, not part of the evidence set
CHILD=10
mkdir -p "$EVI" "$SCR"

# Cells: name | 853 mode | addDnsServer | Private DNS mode (global setting)
CELLS=(
  "C1-strict-adddns-relay|relay|true|hostname"
  "C2-strict-adddns-rst|rst|true|hostname"
  "C3-strict-noadddns-relay|relay|false|hostname"
  "C4-strict-noadddns-rst|rst|false|hostname"
  "C5-opportunistic-adddns-relay|relay|true|opportunistic"
  "C6-opportunistic-adddns-rst|rst|true|opportunistic"
  "C7-off-adddns-relay|relay|true|off"
  "C8-strict-adddns-drop|drop|true|hostname"
)

# Names: en.wikipedia.org is blocked by the forwarder's own name list (plain DNS only); malware.testcategory.com is
# blocked by the family resolver (Cloudflare Families answers 0.0.0.0); example.org is the control; the fresh name is
# never resolved before, so netd's cache cannot answer it.
dpc()   { local u="$1"; shift; timeout 60 adb $S shell am broadcast --user "$u" -W -n "$DPC/.CmdReceiver" "$@" | grep -o 'data=".*"'; }
probe() { local u="$1"; shift; timeout 20 adb $S shell am broadcast --user "$u" -n "$PROBE/.ProbeReceiver" "$@" >/dev/null; }
# fg <user>: the probe activity must be in the foreground. In the background the network of the app is blocked
# (dumpsys connectivity: BLOCKED <uid> ... reason 40), and every lookup fails within a few ms (found in the C1 smoke run).
fg()    { timeout 20 adb $S shell am switch-user "$1" >/dev/null; sleep 6; timeout 20 adb $S shell am start --user "$1" -n "$PROBE/.WebProbeActivity" >/dev/null; sleep 3; }
# (A background user has its network blocked too: the child is switched to the foreground for its browsing, the parent after.)
logc()  { timeout 15 adb $S logcat -d -s A026P:I | grep -c "op=$1 uid="; }

# resolve <user> <name>: one getAllByName through the user's default network; waits for its result line (max 90 s)
resolve() {
  local u="$1" n="$2" before now t=0
  before=$(logc resolve)
  probe "$u" --es op resolve --es name "$n"
  while [ $t -lt 90 ]; do
    sleep 1; t=$((t+1))
    now=$(logc resolve)
    [ "$now" -gt "$before" ] && break
  done
}

# dumpnet <file>: full dumpsys of connectivity and dnsresolver (VPN and Wi-Fi networks are both listed)
dumpnet() {
  { echo "### dumpsys connectivity"; timeout 60 adb $S shell dumpsys connectivity
    echo "### dumpsys dnsresolver"; timeout 60 adb $S shell dumpsys dnsresolver; } > "$1"
}

# gate_check <dir>: the parent (user 0, no VPN) must resolve example.org, and malware.testcategory.com must give 0.0.0.0
# (the family resolver is active). Writes gate-results.txt into <dir>. Returns 0 when both hold.
gate_check() {
  local g="$1"
  mkdir -p "$g"
  dpc 0 --es op dns_mode --es mode hostname > "$g/dns-mode.txt"
  fg 0
  timeout 15 adb $S logcat -c
  resolve 0 example.org
  resolve 0 malware.testcategory.com
  timeout 15 adb $S logcat -d -s A026P:I | grep -a "op=resolve" | sed 's/^.*A026P *: //' > "$g/gate-results.txt"
  grep -a -q "OK name=example.org" "$g/gate-results.txt" || return 1
  grep -a "name=malware.testcategory.com" "$g/gate-results.txt" | grep -a -q "OK name=malware.testcategory.com ms=[0-9]* addrs=0.0.0.0" || return 1
  return 0
}

run_cell() {
  local name="$1" dot="$2" adddns="$3" mode="$4"
  local C="$EVI/$name"
  mkdir -p "$C"
  echo "== cell $name dot853=$dot addDns=$adddns privateDns=$mode"

  # 0. baseline gate: the parent must resolve normally before this cell starts. On failure: one Private DNS reset
  #    (off, then hostname) and a second check. A cell that still fails the gate is skipped and recorded as tainted.
  if ! gate_check "$C/00-gate"; then
    dpc 0 --es op dns_mode --es mode off > "$C/00-gate/reset-off.txt"
    sleep 5
    if gate_check "$C/00-gate-after-reset"; then
      echo "   gate passed after Private DNS reset" | tee "$C/00-gate/status.txt"
    else
      echo "GATE FAILED: parent resolution broken before $name; cell skipped (tainted, not counted)" | tee "$C/00-gate/status.txt"
      echo "   cell $name SKIPPED (gate)"
      return 0
    fi
  else
    echo "gate passed" > "$C/00-gate/status.txt"
  fi

  # 1. tunnel down, then the Private DNS mode (device setting, DO) and the tunnel config (child's DPC)
  dpc "$CHILD" --es op lockdown_off >/dev/null
  dpc "$CHILD" --es op stop_self >/dev/null
  sleep 4
  dpc 0 --es op dns_mode --es mode "$mode" > "$C/01-dns-mode.txt"
  dpc "$CHILD" --es op cfg --es dot853 "$dot" --ez addDns "$adddns" > "$C/02-cfg.txt"

  # 2. tunnel up under lockdown, then wait for establish
  timeout 15 adb $S logcat -c
  dpc "$CHILD" --es op lockdown_on > "$C/03-lockdown.txt"
  dpc "$CHILD" --es op start > "$C/04-start.txt"
  local t=0 n=0
  while [ $t -lt 40 ]; do
    n=$(timeout 15 adb $S logcat -d -s A026:I | grep -c "establish ok")
    [ "$n" -ge 1 ] && break
    sleep 1; t=$((t+1))
  done
  sleep 8   # let validation of the network (and of the Private DNS server) finish
  timeout 15 adb $S logcat -d -s A026:I > "$C/05-tunnel-log-setup.txt"
  dumpnet "$C/06-dumpsys-tunnel-up.txt"

  # 3. child browsing (probe app in user 10, its default network = the lockdown VPN)
  fg "$CHILD"
  timeout 15 adb $S logcat -c
  for h in en.wikipedia.org example.org malware.testcategory.com "x$(date +%s).example.org"; do
    resolve "$CHILD" "$h"
  done
  probe "$CHILD" --es op raw --es ip 1.1.1.3 --ei port 853
  sleep 8
  dpc "$CHILD" --es op stats > /dev/null; sleep 2
  timeout 15 adb $S logcat -d -s A026P:I > "$C/07-child-probe-results.txt"
  timeout 15 adb $S logcat -d -s A026:I > "$C/08-child-forwarder-trace.txt"

  # 4. parent check (user 0, no VPN): does the device Private DNS still apply to the parent?
  fg 0
  timeout 15 adb $S logcat -c
  for h in malware.testcategory.com en.wikipedia.org example.org; do resolve 0 "$h"; done
  timeout 15 adb $S logcat -d -s A026P:I > "$C/09-parent-probe-results.txt"
  dumpnet "$C/10-dumpsys-after.txt"

  # 5. full logcat kept in scratch (not evidence), for the reference of the forwarder trace
  timeout 30 adb $S logcat -d > "$SCR/$name-full-logcat.txt"
  echo "   cell $name done"
}

if [ $# -eq 0 ]; then SEL=("${CELLS[@]}"); else
  SEL=(); for want in "$@"; do for c in "${CELLS[@]}"; do case "$c" in "$want|"*) SEL+=("$c");; esac; done; done
fi
for c in "${SEL[@]}"; do
  IFS='|' read -r name dot adddns mode <<< "$c"
  run_cell "$name" "$dot" "$adddns" "$mode"
done
echo "matrix finished"
