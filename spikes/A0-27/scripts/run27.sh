#!/bin/bash
# Cell runner for spike A0.27 (veto layers under strict Private DNS). Same emulator, DO and child user as A0.26:
# emulator-5580, child = user 10 (DPC is its Profile Owner, always-on lockdown VPN), parent = user 0 (DO, no VPN).
# Every cell: Private DNS strict (family.cloudflare-dns.com), 853 relayed, addDnsServer on (the A0.26 product rules).
# Usage: run27.sh [cellName...]
export PATH="$PATH:/c/Users/Eran Finish/AppData/Local/Android/Sdk/platform-tools"
export MSYS_NO_PATHCONV=1
S="-s emulator-5580"
DPC=com.webfilter.spike.a026
PROBE=com.webfilter.spike.a026.probe
ROOT=/c/Projests/WebFilterApp/WebFilterApp/spikes/A0-27
EVI="$ROOT/evidence/cells"
SCR="$ROOT/scratch"
CHILD=10
BLOCK="wikipedia.org,veto-test.example"
mkdir -p "$EVI" "$SCR"

# Cells: name | sni layer | http layer | no-name policy
CELLS=(
  "V0-veto-off|false|false|allow"
  "V1-veto-on-noname-allow|true|true|allow"
  "V2-veto-on-noname-block|true|true|block"
)

dpc()   { local u="$1"; shift; timeout 60 adb $S shell am broadcast --user "$u" -W -n "$DPC/.CmdReceiver" "$@" | grep -o 'data=".*"'; }
probe() { local u="$1"; shift; timeout 20 adb $S shell am broadcast --user "$u" -n "$PROBE/.ProbeReceiver" "$@" >/dev/null; }
fg()    { timeout 20 adb $S shell am switch-user "$1" >/dev/null; sleep 6; timeout 20 adb $S shell am start --user "$1" -n "$PROBE/.WebProbeActivity" >/dev/null; sleep 3; }
logc()  { timeout 15 adb $S logcat -d -s A026P:I | grep -a -c "op=$1 uid="; }

# op <user> <op> [extras...]: runs one probe op and waits for its result line (max 60 s)
op() {
  local u="$1" o="$2"; shift 2
  local before now t=0
  before=$(logc "$o")
  probe "$u" --es op "$o" "$@"
  while [ $t -lt 60 ]; do
    sleep 1; t=$((t+1))
    now=$(logc "$o")
    [ "$now" -gt "$before" ] && break
  done
}

dumpnet() { timeout 60 adb $S shell dumpsys connectivity > "$1"; }

# gate_check <dir>: the parent (user 0, no VPN) resolves example.org, and the family resolver answers 0.0.0.0.
gate_check() {
  local g="$1"
  mkdir -p "$g"
  dpc 0 --es op dns_mode --es mode hostname > "$g/dns-mode.txt"
  fg 0
  timeout 15 adb $S logcat -c
  op 0 resolve --es name example.org
  op 0 resolve --es name malware.testcategory.com
  timeout 15 adb $S logcat -d -s A026P:I | grep -a "op=resolve" | sed 's/^.*A026P *: //' > "$g/gate-results.txt"
  grep -a -q "OK name=example.org" "$g/gate-results.txt" || return 1
  grep -a "name=malware.testcategory.com" "$g/gate-results.txt" | grep -a -q "addrs=0.0.0.0" || return 1
  return 0
}

run_cell() {
  local name="$1" sni="$2" http="$3" noname="$4"
  local C="$EVI/$name"
  mkdir -p "$C"
  echo "== cell $name sni=$sni http=$http noName=$noname"
  if ! gate_check "$C/00-gate"; then
    dpc 0 --es op dns_mode --es mode off > "$C/00-gate/reset-off.txt"
    sleep 5
    if gate_check "$C/00-gate-after-reset"; then
      echo "gate passed after Private DNS reset" > "$C/00-gate/status.txt"
    else
      echo "GATE FAILED: parent resolution broken before $name; cell skipped (not counted)" | tee "$C/00-gate/status.txt"
      return 0
    fi
  else
    echo "gate passed" > "$C/00-gate/status.txt"
  fi

  # 1. tunnel down, config, tunnel up under lockdown
  dpc "$CHILD" --es op lockdown_off >/dev/null
  dpc "$CHILD" --es op stop_self >/dev/null
  sleep 4
  dpc 0 --es op dns_mode --es mode hostname > "$C/01-dns-mode.txt"
  dpc "$CHILD" --es op cfg --es dot853 relay --ez addDns true --ez sni "$sni" --ez http "$http" --es noName "$noname" \
      --es block "$BLOCK" > "$C/02-cfg.txt"
  timeout 15 adb $S logcat -c
  dpc "$CHILD" --es op lockdown_on > "$C/03-lockdown.txt"
  dpc "$CHILD" --es op start > "$C/04-start.txt"
  local t=0 n=0
  while [ $t -lt 40 ]; do
    n=$(timeout 15 adb $S logcat -d -s A026:I | grep -c "establish ok")
    [ "$n" -ge 1 ] && break
    sleep 1; t=$((t+1))
  done
  sleep 8
  timeout 15 adb $S logcat -d -s A026:I > "$C/05-tunnel-log-setup.txt"
  dumpnet "$C/06-dumpsys-tunnel-up.txt"

  # 2. child (user 10): HTTPS by name (blocked, blocked subdomain, allowed), HTTP by name, TLS to an IP literal
  #    (no SNI), UDP to 443 (QUIC path), and the family resolver's own block (both filters must allow).
  fg "$CHILD"
  timeout 15 adb $S logcat -c
  op "$CHILD" http --es url https://en.wikipedia.org/
  op "$CHILD" http --es url https://en.m.wikipedia.org/
  op "$CHILD" http --es url https://example.org/
  op "$CHILD" http --es url http://en.wikipedia.org/
  op "$CHILD" http --es url http://example.org/
  op "$CHILD" doh_sni --es host 1.1.1.1 --es ip 1.1.1.1 --es name example.org --es path /dns-query
  op "$CHILD" udp_dns --es ip 1.1.1.1 --es name example.org --ei port 443
  op "$CHILD" resolve --es name malware.testcategory.com
  op "$CHILD" resolve --es name en.wikipedia.org
  sleep 3
  dpc "$CHILD" --es op stats > /dev/null; sleep 2
  timeout 15 adb $S logcat -d -s A026P:I > "$C/07-child-probe-results.txt"
  timeout 15 adb $S logcat -d -s A026:I > "$C/08-child-forwarder-trace.txt"
  grep -a "A027 \|sni_rst\|http_rst\|udp443" "$C/08-child-forwarder-trace.txt" > "$C/08b-veto-lines.txt"

  # 3. parent (user 0, no VPN): the veto is the child's only; the parent keeps the family resolver
  fg 0
  timeout 15 adb $S logcat -c
  op 0 http --es url https://en.wikipedia.org/
  op 0 resolve --es name malware.testcategory.com
  timeout 15 adb $S logcat -d -s A026P:I > "$C/09-parent-probe-results.txt"
  timeout 30 adb $S logcat -d > "$SCR/$name-full-logcat.txt"
  echo "   cell $name done"
}

if [ $# -eq 0 ]; then SEL=("${CELLS[@]}"); else
  SEL=(); for want in "$@"; do for c in "${CELLS[@]}"; do case "$c" in "$want|"*) SEL+=("$c");; esac; done; done
fi
for c in "${SEL[@]}"; do
  IFS='|' read -r name sni http noname <<< "$c"
  run_cell "$name" "$sni" "$http" "$noname"
done
echo "cells finished"
