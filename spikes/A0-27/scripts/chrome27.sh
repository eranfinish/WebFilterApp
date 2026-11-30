#!/bin/bash
# A0.27 Chrome cells in the child user (10). Chrome is enabled by our PO and managed by it (URLBlocklist,
# DnsOverHttpsMode, EncryptedClientHelloEnabled). The tunnel runs with sni/http on, noName=allow,
# block=wikipedia.org,crypto.cloudflare.com. Usage: chrome27.sh <step> <url>
export MSYS_NO_PATHCONV=1
ADB="$LOCALAPPDATA/Android/Sdk/platform-tools/adb.exe"; S="-s emulator-5580"
OUT=/c/Projests/WebFilterApp/WebFilterApp/spikes/A0-27/evidence/chrome
step="$1"; url="$2"
dpc() { local u="$1"; shift; timeout 60 "$ADB" $S shell am broadcast --user "$u" -W -n com.webfilter.spike.a026/.CmdReceiver "$@" | grep -o 'data=".*"'; }
"$ADB" $S shell input keyevent KEYCODE_WAKEUP; "$ADB" $S shell wm dismiss-keyguard; "$ADB" $S shell cmd statusbar collapse
"$ADB" $S logcat -c
"$ADB" $S shell am start --user 10 -a android.intent.action.VIEW -d "$url" -n com.android.chrome/com.google.android.apps.chrome.Main >/dev/null
sleep 12
dpc 10 --es op stats >/dev/null; sleep 2
"$ADB" $S logcat -d -s A026:I > "$OUT/$step-forwarder.txt"
grep -a "A027 \|udp443\|sni_rst\|http_rst\|stats" "$OUT/$step-forwarder.txt" > "$OUT/$step-veto-lines.txt"
"$ADB" $S exec-out screencap -p > "$OUT/$step.png"
echo "$step $url: $(grep -a -c 'verdict=block' "$OUT/$step-forwarder.txt") block lines"
