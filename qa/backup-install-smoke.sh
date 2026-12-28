#!/usr/bin/env bash
set -euo pipefail
serial=emulator-5562
a(){ adb -s "$serial" "$@"; }
[[ "$(a shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
# Only the disposable CI emulator and synthetic parallel APK are ever affected.
mkdir -p ui-evidence
cp app/build/outputs/apk/debug/app-debug.apk "$RUNNER_TEMP/relay-original-debug.apk"
cp app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk "$RUNNER_TEMP/relay-original-test.apk"
./gradlew :app:assembleDebug -PrelayParallel=true
fixture=app/build/outputs/apk/debug/app-debug.apk
test -s "$fixture"
"$ANDROID_HOME/build-tools/35.0.0/aapt2" dump badging "$fixture" > ui-evidence/fixture-badging.txt
sed -n '1p' ui-evidence/fixture-badging.txt | grep -F "name='kr.dot.relay.parallel'" >/dev/null
a install -r "$RUNNER_TEMP/relay-original-debug.apk"
a shell -T "run-as kr.dot.relay sh -c 'cat > cache/install-fixture.apk'" < "$fixture"
a shell appops set kr.dot.relay REQUEST_INSTALL_PACKAGES allow
a shell am start -W -n kr.dot.relay/.MainActivity
# Install test runner if the connectedDebugAndroidTest task cleaned it up.
a install -r "$RUNNER_TEMP/relay-original-test.apk"
a shell am instrument -w -e class 'kr.dot.relay.backup.BackupDeviceTest#fixtureInstallRequest' -e relayInstallFixture 1 kr.dot.relay.test/androidx.test.runner.AndroidJUnitRunner > ui-evidence/install-fixture-test.txt 2>&1 &
pid=$!
approved=0
for i in $(seq 1 35); do
    if ! kill -0 "$pid" 2>/dev/null; then break; fi
    a shell uiautomator dump /sdcard/relay-install-window.xml >/dev/null || true
    a pull /sdcard/relay-install-window.xml ui-evidence/install-window.xml >/dev/null || true
    # Never use a generic click unless the actual Android installer presents the synthetic fixture.
    hit=$(python3 - <<'PY'
import re,xml.etree.ElementTree as E
try: nodes=list(E.parse('ui-evidence/install-window.xml').iter('node'))
except Exception: nodes=[]
if any('Relay ADB' in n.get('text','') and '병행' in n.get('text','') for n in nodes):
 for n in nodes:
  if n.get('text','').casefold()=='install' and n.get('resource-id')=='android:id/button1' and n.get('package')=='com.android.packageinstaller':
   x,y,z,w=map(int,re.findall(r'\d+',n.get('bounds','')))
   print((x+z)//2,(y+w)//2); break
PY
)
    if [[ -n "$hit" ]]; then
      a exec-out screencap -p > ui-evidence/install-confirmation.png
      read -r x y <<< "$hit"; a shell input tap "$x" "$y"; approved=1; break
    fi
    sleep 2
done
wait "$pid"
cat ui-evidence/install-fixture-test.txt
if [[ "$approved" != 1 ]]; then a exec-out screencap -p > ui-evidence/install-failure.png; fi
test "$approved" -eq 1
grep -q 'OK (1 test)' ui-evidence/install-fixture-test.txt
a shell pm list packages kr.dot.relay.parallel | tr -d '\r' | grep -Fx 'package:kr.dot.relay.parallel'
a shell am start -W -n kr.dot.relay.parallel/kr.dot.relay.MainActivity | tee ui-evidence/fixture-launch.txt
grep -q 'Status: ok' ui-evidence/fixture-launch.txt
a exec-out screencap -p > ui-evidence/installed-fixture-launch.png
printf '%s\n' 'PASS: explicit Android installation approval, package/version/public signer verification, launch status OK.' > ui-evidence/install-fixture-result.txt
