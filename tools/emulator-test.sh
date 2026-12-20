#!/usr/bin/env bash
set -u
adb install -r app/build/outputs/apk/debug/app-x86_64-debug.apk
adb shell pm grant top.cloudgateapp.arielvpn3 android.permission.POST_NOTIFICATIONS || true
adb logcat -c
adb shell am start -n top.cloudgateapp.arielvpn3/.MainActivity \
  --es voucher "$TEST_VOUCHER" \
  --ez autoconnect true \
  --ez selftest true \
  --es device_id emulator-ci-fixed
for i in $(seq 1 30); do
  adb exec-out uiautomator dump /dev/tty > /tmp/window_dump.xml 2>/dev/null || true
  if [ "$i" = "5" ]; then echo "--- window dump sample ---"; head -c 3000 /tmp/window_dump.xml; echo; fi
  if grep -qE 'text="OK"|button1' /tmp/window_dump.xml 2>/dev/null; then
    BOUNDS=$(grep -oE '(text="OK"|resource-id="android:id/button1")[^>]*bounds="[^"]*"' /tmp/window_dump.xml | grep -o 'bounds="[^"]*"' | head -1)
    echo "VPN dialog bounds: $BOUNDS"
    X=$(echo "$BOUNDS" | sed -E 's/bounds="\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\]"/\1 \3/' | awk '{print int(($1+$2)/2)}')
    Y=$(echo "$BOUNDS" | sed -E 's/bounds="\[([0-9]+),([0-9]+)\]\[([0-9]+),([0-9]+)\]"/\2 \4/' | awk '{print int(($1+$2)/2)}')
    echo "Tapping OK at $X $Y"
    adb shell input tap "$X" "$Y"
    sleep 3
    if adb logcat -d | grep -q "vpn STARTED"; then break; fi
  fi
  sleep 2
done
RESULT=""
for i in $(seq 1 48); do
  if adb logcat -d | grep -q 'SELFTEST.*OK google='; then RESULT=OK; break; fi
  if adb logcat -d | grep -q 'SELFTEST.*FAIL'; then RESULT=FAIL; break; fi
  sleep 5
done
echo "===== SELFTEST lines ====="
adb logcat -d | grep -E 'SELFTEST' || true
echo "===== App / core log (tail) ====="
adb logcat -d | grep -E 'MainActivity|ArielVpnService|Platform|sing-box|SELFTEST' | tail -n 300 || true
adb logcat -d > emulator-logcat.txt || true
if [ "$RESULT" != "OK" ]; then
  echo "::error::Emulator VPN self-test did not pass (RESULT=$RESULT)"
  exit 1
fi
echo "Emulator VPN self-test PASSED"
