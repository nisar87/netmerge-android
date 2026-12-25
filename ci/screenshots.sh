#!/bin/sh
# Screenshots for the README and docs (workflow "Screenshots", started by hand): every screen in light and dark,
# on a full-size phone emulator with a clean status bar (demo mode), and the widget at its three sizes. Saved in shots/.
mkdir -p shots
shot() { sleep "${2:-3}"; adb shell screencap -p /sdcard/s.png; adb pull /sdcard/s.png "shots/$1.png" > /dev/null && echo "shot $1"; }
app() { adb shell am start -n dev.netmerge.android/.MainActivity "$@" > /dev/null; }
up() { adb shell input swipe 540 1900 540 700 400; }
download() { (adb shell am instrument -w -r -e class dev.netmerge.probe.ProbeTest#download -e conns 8 -e secs "$1" -e size 4000000000 dev.netmerge.probe.test/androidx.test.runner.AndroidJUnitRunner > /dev/null &); }

adb shell svc wifi enable
adb shell svc data enable
for i in $(seq 1 60); do d=$(adb shell dumpsys connectivity); w=$(echo "$d" | grep -c "ni{WIFI CONNECTED.*IS_VALIDATED"); m=$(echo "$d" | grep -c -E "ni\{MOBILE[^ ]* CONNECTED.*IS_VALIDATED"); [ "$w" -ge 1 ] && [ "$m" -ge 1 ] && break; [ $((i % 15)) -eq 0 ] && [ "$w" -lt 1 ] && adb shell svc wifi disable && sleep 2 && adb shell svc wifi enable; [ $((i % 10)) -eq 0 ] && [ "$m" -lt 1 ] && adb shell svc data disable && sleep 2 && adb shell svc data enable; sleep 3; done; echo "validated: wifi=$w mobile=$m"
adb install -r app/build/outputs/apk/debug/app-universal-debug.apk
adb install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb install -r probe/build/outputs/apk/debug/probe-debug.apk
adb install -r probe/build/outputs/apk/androidTest/debug/probe-debug-androidTest.apk
adb shell appops set dev.netmerge.android ACTIVATE_VPN allow
adb shell pm grant dev.netmerge.android android.permission.POST_NOTIFICATIONS || true

# a clean status bar: 12:00, full battery, full Wi-Fi and 4G bars, no notification icons
adb shell settings put global sysui_demo_allowed 1
dm() { adb shell am broadcast -a com.android.systemui.demo -e command "$@" > /dev/null; }
dm enter; dm clock -e hhmm 1200; dm battery -e level 100 -e plugged false
dm network -e wifi show -e level 4; dm network -e mobile show -e datatype 4g -e level 4; dm notifications -e visible false

pass() { # $1: suffix ("" or "-dark")
  s=$1
  app --ez merge false --es tab home; shot "home-off$s" 4
  app --ez merge true --es tab home; sleep 6
  download 30; shot "home-merging$s" 9
  up; shot "home-networks$s" 2
  sleep 16
  app --es tab test; shot "speed$s"
  app --es tab block; shot "blocking$s"
  app --es tab settings; shot "settings$s"
  up; shot "settings-more$s" 2
  app --es tab settings --es settingspage limits; shot "settings-limits$s"
  app --es tab settings --es settingspage battery; shot "settings-battery$s"
}

# the welcome, as on a new install
adb shell am force-stop dev.netmerge.android
app; shot welcome 5
pass ""
# the notification while merging
app --ez merge true --es tab home; sleep 3
adb shell cmd statusbar expand-notifications; shot notification 3; adb shell cmd statusbar collapse
# the speed test with its result (runs on the emulator's networks)
app --ez merge false; sleep 2
app --ez speedtest true; sleep 60; shot speed-test-result 1
# a fast download running
adb shell am start -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT "https://dl.google.com/linux/direct/google-chrome-stable_current_amd64.deb" -n dev.netmerge.android/.ShareDownload > /dev/null
shot fast-download 5
sleep 20
adb shell "rm -f /sdcard/Download/google-chrome*"

adb shell cmd uimode night yes; sleep 2
pass "-dark"
adb shell cmd uimode night no

# the widget, drawn at its three sizes by WidgetShotTest
adb shell am instrument -w -r -e shots 1 -e class dev.netmerge.android.WidgetShotTest dev.netmerge.android.test/androidx.test.runner.AndroidJUnitRunner | tail -3
for f in tiny small large; do adb pull /sdcard/Android/data/dev.netmerge.android/files/shots/widget-$f.png shots/widget-$f.png > /dev/null && echo "shot widget-$f"; done
app --ez merge false
ls -la shots
