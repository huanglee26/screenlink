#!/bin/bash
# Creates the virtual gamepads on an emulator and checks that Android sees them as real ones.
set -eu
adb push apk/app-debug.apk /data/local/tmp/s.apk >/dev/null
adb shell id
adb shell "CLASSPATH=/data/local/tmp/s.apk app_process / com.makitian.screenlink.PadSelfTest" > self.txt 2>&1 &
sleep 4
adb shell dumpsys input > input.txt
(timeout 6 adb shell getevent -lt || true) > events.txt
wait || true
cat self.txt
grep -A14 "ScreenLink Player" input.txt | head -60 || true
echo "--- events"; grep -E "BTN_|ABS_" events.txt | head -12 || true
grep -q "open 2: ok" self.txt
grep -q "open 3: ok" self.txt
grep -A14 "ScreenLink Player 2" input.txt | grep -q "GAMEPAD"
grep -A14 "ScreenLink Player 2" input.txt | grep -q "JOYSTICK"
grep -qE "BTN_(GAMEPAD|A|SOUTH) +DOWN" events.txt
grep -qE "ABS_X +0000ffff" events.txt
grep -qE "ABS_HAT0X +00000001" events.txt
echo "PASSED: Android sees the virtual gamepads"
