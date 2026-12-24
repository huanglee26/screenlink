#!/bin/bash
# Installs an older release, updates it from inside the app, and checks the version went up.
set -u
P=com.makitian.screenlink
code() { adb shell dumpsys package $P | grep -oE "versionCode=[0-9]+" | head -1 | cut -d= -f2; }
tap() { # Taps the first control whose text matches exactly.
  adb exec-out uiautomator dump /dev/tty 2>/dev/null > ui.xml
  at=$(python3 - "$1" <<'PY'
import re,sys
s=open('ui.xml',errors='ignore').read()
m=re.search(r'text="%s"[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"'%re.escape(sys.argv[1]),s,re.I)
if m: a=list(map(int,m.groups())); print((a[0]+a[2])//2,(a[1]+a[3])//2)
PY
)
  [ -n "$at" ] && echo "tap $1 at $at" && adb shell input tap $at
}
adb install -r old.apk || exit 1
adb shell appops set $P REQUEST_INSTALL_PACKAGES allow
before=$(code); echo "installed $before"
adb logcat -c
adb shell am start -W -n $P/.MainActivity
for i in $(seq 40); do
  sleep 3
  now=$(code)
  if [ -n "$now" ] && [ "$now" -gt "$before" ]; then echo "PASSED: updated from $before to $now"; exit 0; fi
  tap "Update" && continue
  # Not offered yet: scroll down and ask, which also shows any error.
  [ $((i % 4)) = 0 ] && adb shell input swipe 200 500 200 100 && sleep 1 && tap "Check for updates"
done
grep -oE 'text="[^"]+"' ui.xml | head -30
adb logcat -d | grep -E "FATAL|ScreenLink|PackageInstaller" | tail -30
echo "FAILED: still $(code)"; exit 1
