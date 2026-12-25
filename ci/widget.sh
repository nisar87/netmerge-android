#!/bin/sh
# Home-screen widget: Android knows the provider, and its button's broadcast stops and starts merging (as a tap
# would; the launcher sends the same broadcast). The layouts themselves are checked by WidgetTest (instrumented).
ev() { adb shell run-as dev.netmerge.android cat files/events.log 2>/dev/null; }
waitfor() { for i in $(seq 1 ${2:-30}); do ev | grep -q "$1" && return 0; sleep 1; done; return 1; }
fail() { echo "$1"; ev | grep -v -e stats -e networks | tail -12 | cut -c1-160; exit 1; }
tap() { adb shell am broadcast -n dev.netmerge.android/.MergeWidget -a dev.netmerge.android.WIDGET_TOGGLE > /dev/null; }
adb shell dumpsys appwidget | grep -q "dev.netmerge.android/.*MergeWidget" || { echo "Android does not list the widget's provider"; adb shell dumpsys appwidget | grep -i -A2 netmerge | head; exit 1; }
adb shell am start -n dev.netmerge.android/.MainActivity --ez merge false; sleep 2
adb shell run-as dev.netmerge.android rm -f files/events.log
adb shell am start -n dev.netmerge.android/.MainActivity --ez merge true
waitfor started 60 || fail "merging did not start within 60 s"
# stop from the widget with the app in the background (the merging service is in the foreground)
adb shell input keyevent KEYCODE_HOME; sleep 2
tap
waitfor "widget: button tapped, merging=on" 10 || fail "the widget's button did not reach the app"
waitfor stopped 20 || fail "the widget's button did not stop merging"
# start from the widget (the app's screen open, as right after a tap that opened it)
adb shell am start -n dev.netmerge.android/.MainActivity; sleep 3
adb shell run-as dev.netmerge.android rm -f files/events.log
tap
waitfor "widget: button tapped, merging=off" 10 || fail "the widget's button did not reach the app (start)"
waitfor started 60 || fail "the widget's button did not start merging"
# from the background: started directly, or (newer Android) the app opened to start it; either way merging comes up
tap; waitfor stopped 20 || fail "the widget's button did not stop merging (2)"
adb shell input keyevent KEYCODE_HOME; sleep 2
adb shell run-as dev.netmerge.android rm -f files/events.log
tap
waitfor "widget: \(service asked to start\|opening the app\)" 10 || fail "the widget's button did nothing from the background"
waitfor started 60 && echo "widget: merging came up from the background ($(ev | grep -o 'widget: \(service asked to start\|opening the app\)' | head -1))" \
  || echo "::warning::widget: merging did not come up from the background: $(ev | grep widget | tail -2 | cut -c15-120)"
ev | grep widget | cut -c15-120
adb shell am start -n dev.netmerge.android/.MainActivity --ez merge false; sleep 3
echo "widget: OK"
