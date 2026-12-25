#!/bin/sh
# Checks for the fixes of v0.2.0-beta.26/27 that the emulator can show:
#  1. NetMerge's log holds no IPv4/IPv6 or MAC addresses (the diagnostics promise), in what the earlier tests wrote.
#  2. Stats lines: a line only when traffic changed, otherwise once a minute.
#  3. A home network address (the Wi-Fi router) goes to Wi-Fi only, never to mobile data.
#  4. Pages (and their DNS) still open afterwards.
#  5. Merging not started because the VPN permission was refused: Home says why.
P=dev.netmerge.probe.test/androidx.test.runner.AndroidJUnitRunner
ev() { adb shell run-as dev.netmerge.android cat files/events.log 2>/dev/null; }
ev1() { adb shell run-as dev.netmerge.android cat files/events.1.log 2>/dev/null; }

# 1. addresses in the log so far (everything since the last test that cleared it). The VPN's own addresses and the
# public DNS servers it uses are not the user's; anything else is.
{ ev1; ev; } > review-log.txt
sh ci/privacy.sh review-log.txt "the earlier tests" || exit 1

adb shell am start -n dev.netmerge.android/.MainActivity --ez merge false; sleep 3
adb shell run-as dev.netmerge.android rm -f files/events.log
adb shell am start -n dev.netmerge.android/.MainActivity --ez merge true --ez ondemand false --ei limitmb 0
for i in $(seq 1 60); do ev | grep -q started && break; sleep 1; done
ev | grep -q started || { echo "merging did not start within 60 s"; ev | grep -v stats | tail -8 | cut -c1-200; exit 1; }
for i in $(seq 1 30); do ev | grep -E "started|networks" | tail -1 | grep -q '"wifi"' && break; sleep 2; done
t0=$(ev | grep -m1 started | cut -d' ' -f1)

# 3. the Wi-Fi router's address (private) on a port nothing listens on, from the shell (its traffic goes through the
# VPN): every try is refused or times out on Wi-Fi; none may be sent to mobile data.
gw=$(adb shell ip route show table all 2>/dev/null | tr -d '\r' | grep -E "^default via [0-9.]+ dev wlan" | head -1 | awk '{print $3}')
lan=""
if [ -z "$gw" ]; then
  echo "::warning::review: no Wi-Fi gateway found (ip route), home network check skipped"
elif ! adb shell "toybox nc -h" > /dev/null 2>&1 && ! adb shell "which nc" > /dev/null 2>&1; then
  echo "::warning::review: no nc on this emulator, home network check skipped"
else
  echo "review: Wi-Fi gateway found; 8 connections to it on port 9"
  adb shell "for i in 1 2 3 4 5 6 7 8; do toybox nc -w 2 $gw 9 < /dev/null > /dev/null 2>&1 || nc -w 2 $gw 9 < /dev/null > /dev/null 2>&1; done" || true
  lan=1
fi

# 2. 75 s of merging with no test traffic
sleep 80
ev > review-events.txt
now=$(adb shell date +%s%3N | tr -d '\r')
grep -E '^[0-9]+ stats ' review-events.txt | awk -v t0="$t0" '$1 >= t0' > review-stats.txt
n=$(wc -l < review-stats.txt)
span=$(( ( $(tail -1 review-stats.txt | cut -d' ' -f1) - $(head -1 review-stats.txt | cut -d' ' -f1) ) / 1000 ))
echo "review: $n stats lines in ${span} s of merging (every 2 s would be about $((span / 2)))"
[ "$n" -ge 2 ] || { echo "fewer than 2 stats lines while merging"; exit 1; }
# the rule, line by line: within a minute of the last line a new one says something changed (the app leaves out the
# fields that change by themselves: heapKB, goroutines, share, cap, rtt); and a line comes at least once a minute
sed -E 's/"(heapKB|goroutines|share|cap|rtt)":[-0-9.eE]+//g' review-stats.txt | awk '
  { t = $1; $1 = ""; $2 = ""; if (NR > 1) { d = t - pt; if (d < 58000 && $0 == p) same++; if (d > max) max = d } p = $0; pt = t }
  END { printf "same=%d maxgap=%d\n", same, max; exit !(same == 0 && max <= 66000) }' > review-rule.txt
r=$?; cat review-rule.txt
[ "$r" -eq 0 ] || { echo "stats lines: an unchanged line within a minute, or more than a minute without one"; head -c 1500 review-stats.txt; exit 1; }
last=$(tail -1 review-stats.txt | cut -d' ' -f1)
case "$now" in *[!0-9]*|"") echo "review: device time not read ($now)";; *)
  echo "review: last stats line $(( (now - last) / 1000 )) s ago"
  [ $((now - last)) -le 66000 ] || { echo "no stats line for more than a minute while merging"; exit 1; };; esac
echo "review: stats lines only when traffic changed, else once a minute: OK"

if [ -n "$lan" ]; then
  # the engine counts failed connections per network and reason, written once a minute
  failed=$(awk -v t0="$t0" '$1 >= t0' review-events.txt | grep "connections that failed" | tr ' ,' '\n\n')
  w=$(echo "$failed" | grep -E '^tcp\.wifi\.' | awk -F= '{s += $2} END {print s + 0}')
  m=$(echo "$failed" | grep -E '^tcp\.mobile\.' | awk -F= '{s += $2} END {print s + 0}')
  echo "review: home network address: failed on Wi-Fi $w, on mobile data $m"
  if [ "$w" -eq 0 ] && [ "$m" -eq 0 ]; then
    echo "::warning::review: the connections to the router were not seen by the engine (accepted, or not through the VPN)"
  elif [ "$m" -ge 3 ]; then
    echo "a home network address was sent to mobile data:"; awk -v t0="$t0" '$1 >= t0' review-events.txt | grep "connections that failed" | cut -c1-300
    exit 1
  elif [ "$m" -gt 0 ]; then
    echo "::warning::review: $m failed connections on mobile data in the same minute (other traffic, or the router's address)"
  else
    echo "review: home network address on Wi-Fi only: OK"
  fi
fi

# 4. pages (and their names) still open
adb shell am instrument -w -r -e class dev.netmerge.probe.ProbeTest#pagesOpen $P > review-pages.txt
grep -q "^OK (" review-pages.txt || { echo "pages failed"; tail -5 review-pages.txt; exit 1; }
echo "review: pages open: OK"

# 5. the VPN permission refused: Home says why (it used to show nothing, the switch just went back off)
adb shell am start -n dev.netmerge.android/.MainActivity --ez merge false; sleep 3
adb shell appops set dev.netmerge.android ACTIVATE_VPN deny
adb shell am start -n dev.netmerge.android/.MainActivity --ez merge true --es tab home
resumed() { adb shell dumpsys activity activities | grep -E "mResumedActivity|topResumedActivity|ResumedActivity:" | head -2; }
for i in $(seq 1 15); do resumed | grep -q -i vpndialogs && break; sleep 1; done
echo "review: resumed now: $(resumed | tr -d '\r' | tr '\n' ' ' | cut -c1-200)"
if resumed | grep -q -i vpndialogs; then
  sleep 1
  adb shell uiautomator dump /sdcard/review-ui.xml > /dev/null 2>&1; adb shell cat /sdcard/review-ui.xml > review-ui.xml 2>/dev/null
  # the dialog's Cancel button (button2), else Back
  b=$(grep -o '<node[^>]*resource-id="android:id/button2"[^>]*>' review-ui.xml | grep -o 'bounds="[^"]*"' | head -1 | tr -c '0-9\n' ' ')
  if [ -n "$b" ]; then set -- $b; adb shell input tap $(( ($1 + $3) / 2 )) $(( ($2 + $4) / 2 )); echo "review: Cancel tapped"; else adb shell input keyevent 4; echo "review: Back pressed"; fi
  for i in $(seq 1 15); do ev | grep -q "ui: VPN permission refused" && break; sleep 1; done
  echo "review: resumed now: $(resumed | tr -d '\r' | tr '\n' ' ' | cut -c1-200)"
  sleep 2
  adb shell uiautomator dump /sdcard/review-ui.xml > /dev/null 2>&1; adb shell cat /sdcard/review-ui.xml > review-ui.xml 2>/dev/null
  adb shell appops set dev.netmerge.android ACTIVATE_VPN allow
  ev | grep -q "ui: VPN permission refused" || { echo "the refused permission was not logged"; ev | grep "ui:" | tail -5; grep -o 'text="[^"]*"' review-ui.xml | head -20; exit 1; }
  grep -q "needs the VPN permission" review-ui.xml || { echo "Home does not say that the VPN permission was refused"; grep -o 'text="[^"]*"' review-ui.xml | head -30; exit 1; }
  echo "review: Home says the VPN permission was refused: OK"
  # a new start clears it
  adb shell am start -n dev.netmerge.android/.MainActivity --ez merge true --es tab home; sleep 8
  adb shell uiautomator dump /sdcard/review-ui.xml > /dev/null 2>&1; adb shell cat /sdcard/review-ui.xml > review-ui.xml 2>/dev/null
  grep -q "needs the VPN permission" review-ui.xml && { echo "the notice stayed after merging started"; exit 1; }
  echo "review: the notice goes with the next start: OK"
else
  adb shell appops set dev.netmerge.android ACTIVATE_VPN allow
  echo "::warning::review: Android did not show the VPN permission dialog; refused-permission check skipped"
fi
adb shell appops set dev.netmerge.android ACTIVATE_VPN allow
# 6. beta.28 (#53): the VPN is metered only while mobile data is among its networks (unless "only when it helps")
starts() { ev | grep -c "started mtu"; }
startwait() { k=$(starts); adb shell am start -n dev.netmerge.android/.MainActivity --ez merge false; sleep 3
  adb shell am start -n dev.netmerge.android/.MainActivity --ez merge true --ez ondemand $1
  for i in $(seq 1 60); do [ "$(starts)" -gt "$k" ] && break; sleep 1; done
  [ "$(starts)" -gt "$k" ] || { echo "merging did not start (ondemand $1)"; exit 1; }
  for i in $(seq 1 30); do ev | grep -E "started mtu|networks \[" | tail -1 | grep -q '"mobile"' && break; sleep 1; done; sleep 3; }
startwait false
vpncaps() { adb shell dumpsys connectivity | tr -d '\r' | grep "ni{VPN" | grep -o "Capabilities: [^ ]*" | head -1; }
basecaps() { adb shell dumpsys connectivity | tr -d '\r' | grep "ni{$1" | grep -o "Capabilities: [^ ]*" | head -1; }
ev | grep "started mtu" | tail -1 | grep -q " metered-as-networks " || { echo "with only-when-it-helps off the start does not say metered-as-networks"; ev | grep "started mtu" | tail -1 | cut -c1-120; exit 1; }
wifiunm=0; basecaps WIFI | grep -q NOT_METERED && wifiunm=1
mobunm=0; basecaps MOBILE | grep -q NOT_METERED && mobunm=1
echo "review: Wi-Fi not metered: $wifiunm, mobile not metered: $mobunm; VPN with both: $(vpncaps | grep -c NOT_METERED)"
if [ $mobunm = 0 ]; then
  vpncaps | grep -q NOT_METERED && { echo "the VPN is not metered while metered mobile data is merged: $(vpncaps)"; exit 1; }
fi
adb shell svc data disable
for i in $(seq 1 30); do ev | grep "networks \[" | tail -1 | grep -q '"mobile"' || break; sleep 1; done
for i in $(seq 1 20); do [ $wifiunm = 0 ] || vpncaps | grep -q NOT_METERED && break; sleep 1; done
alone=$(vpncaps)
adb shell svc data enable
if [ $wifiunm = 1 ]; then
  echo "$alone" | grep -q NOT_METERED || { echo "the VPN stayed metered with Wi-Fi (not metered) alone: $alone"; ev | grep "networks" | tail -2 | cut -c1-160; exit 1; }
  echo "review: VPN not metered with Wi-Fi alone: OK"
else
  echo "::warning::review: the emulator's Wi-Fi is metered; VPN-not-metered check skipped"
fi
# only when it helps: metered always
startwait true
ev | grep "started mtu" | tail -1 | grep -q " metered " || { echo "with only-when-it-helps on the start does not say metered"; ev | grep "started mtu" | tail -1 | cut -c1-120; exit 1; }
vpncaps | grep -q NOT_METERED && { echo "the VPN is not metered with only-when-it-helps on: $(vpncaps)"; exit 1; }
echo "review: metered with only-when-it-helps on: OK"
adb shell am start -n dev.netmerge.android/.MainActivity --ez merge false --ez ondemand false; sleep 2
adb shell am start -n dev.netmerge.android/.MainActivity --ez merge true --ez ondemand false; sleep 10
adb shell am start -n dev.netmerge.android/.MainActivity --ez merge false; sleep 2

# 7. the same networks are not given (and logged) twice in a row within a second (#53: networksChanged serialised)
ev > review-log2.txt
grep -E '^[0-9]+ networks \[' review-log2.txt | awk '{ t = $1; $1 = ""; if (NR > 1 && $0 == p && t - pt < 1000) dup++; p = $0; pt = t } END { print dup + 0 }' > review-dup.txt
echo "review: $(grep -c -E '^[0-9]+ networks \[' review-log2.txt) networks lines, $(cat review-dup.txt) repeated within a second"
[ "$(cat review-dup.txt)" -eq 0 ] || { echo "the same networks were given twice within a second"; grep -E '^[0-9]+ networks \[' review-log2.txt | cut -c1-160; exit 1; }
sh ci/privacy.sh review-log2.txt "this merging session" || exit 1
echo "review: OK"
