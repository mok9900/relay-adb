#!/usr/bin/env bash
set -euo pipefail
serial="${RELAY_EMULATOR_SERIAL:-emulator-5562}"
[[ "$serial" =~ ^emulator-[0-9]+$ ]] || exit 2
a(){ adb -s "$serial" "$@"; }
[[ "$(a shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]]
out="${RELAY_UI_OUTPUT:-ui-evidence}"
mkdir -p "$out"
a install -r app/build/outputs/apk/debug/app-debug.apk
launch(){ a shell am force-stop kr.dot.relay; a shell am start -W -n kr.dot.relay/.MainActivity; }
dump() { a shell uiautomator dump /sdcard/relay-window.xml >/dev/null; a pull /sdcard/relay-window.xml "$out/window.xml" >/dev/null; }
ui(){
  for n in $(seq 1 8); do
    dump
    hit="$(python3 - "$out/window.xml" "$1" <<'PY'
import re,sys,xml.etree.ElementTree as E
for n in E.parse(sys.argv[1]).iter('node'):
 if n.get('text') == sys.argv[2]:
  a,b,c,d = map(int, re.findall(r'\d+', n.get('bounds')))
  if c>a and d>b:
   print((a+c)//2, (b+d)//2); break
PY
)"
    if [[ -n "$hit" ]]; then
      if [[ "${2:-}" == tap ]]; then read -r x y <<< "$hit"; a shell input tap "$x" "$y"; fi
      return
    fi
    sleep 1
  done
  echo "Missing rendered UI text: $1"; return 4
}
a shell input keyevent 82
a shell cmd uimode night no
launch
ui "기기 개요"
a exec-out screencap -p > "$out/phone-light-overview.png"
ui "앱" tap
ui "앱 관리자"
a exec-out screencap -p > "$out/phone-light-apps-disconnected.png"
ui "연결" tap
ui "Relay ADB / 연결"
a exec-out screencap -p > "$out/phone-light-connection.png"
ui "더보기" tap
ui "백업" tap
ui "백업 및 마이그레이션"
a exec-out screencap -p > "$out/phone-light-backup.png"
a shell cmd uimode night yes
launch
ui "기기 개요"
a exec-out screencap -p > "$out/phone-dark-overview.png"
a shell wm size 1600x2200
a shell wm density 160
launch
ui "앱" tap
ui "앱을 선택하면 여기에 상세 정보가 표시됩니다."
a exec-out screencap -p > "$out/tablet-dark-apps-disconnected.png"
ui "백업" tap
ui "백업 및 마이그레이션"
a exec-out screencap -p > "$out/tablet-dark-backup.png"
ui "새 백업" tap
ui "기본 파일 선택기 사용" tap
ui "백업 유형  ·  사용자 선택 백업  ▾" tap
ui "승인 범위 전체 백업" tap
ui "앱 APK" tap
ui "설치 앱 분석" tap
ui "현재 사용자 읽기 가능한 앱 전체 선택" tap
dump
python3 - "$out/window.xml" <<'PY'
import sys,xml.etree.ElementTree as E
texts=[n.get("text","") for n in E.parse(sys.argv[1]).iter("node")]
assert any("현재 사용자에서 확인된 읽기 가능한 사용자 앱" in t and "선택" in t for t in texts),texts
PY
a exec-out screencap -p > "$out/tablet-full-accessible-selection.png"
a shell wm size reset
a shell wm density reset
RELAY_QA_SYNC=ci-emulator ./gradlew :app:testDebugUnitTest -PrelayQaFixtures=true --tests "*EmulatorAdbSyncTest"
python3 qa/report_tests.py app/build/test-results/testDebugUnitTest | tee "$out/adb-sync-test.json"
grep -q '"skipped": 0' "$out/adb-sync-test.json"
printf '%s\n' 'PASS: rendered Android emulator navigation, light/dark overview and wide app workspace. Backup Center rendered; no ADB pairing or live cloud account tested.' | tee "$out/result.txt"
