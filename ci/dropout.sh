#!/bin/sh
# Wi-Fi drops in the middle of a merged download on the emulator: reports the download (errors, longest stall) and
# whether Wi-Fi joins the merge again. Fails when the download stalled for 5 s or more.
P=dev.netmerge.probe.test/androidx.test.runner.AndroidJUnitRunner
adb shell "rm -f /data/local/tmp/dl.txt; setsid nohup sh -c 'am instrument -w -r -e class dev.netmerge.probe.ProbeTest#download -e conns 8 -e secs 30 -e size 2000000000 $P > /data/local/tmp/dl.txt' > /dev/null 2>&1 < /dev/null &"
sleep 8
adb shell svc wifi disable
echo "Wi-Fi off at $(adb shell date +%s%3N)"
sleep 10
adb shell svc wifi enable
echo "Wi-Fi on at $(adb shell date +%s%3N)"
sleep 20
echo "download during the dropout:"
adb shell cat /data/local/tmp/dl.txt | grep -E "download=|FAILURES|stack=" | tee dropout.txt
for i in $(seq 1 30); do
  adb shell run-as dev.netmerge.android cat files/events.log 2>/dev/null | tail -1 | grep -q '"wifi"' && break
  sleep 2
done
echo "events:"
adb shell run-as dev.netmerge.android cat files/events.log | tail -40 | python3 -c '
import sys, json
for l in sys.stdin:
    t, kind, rest = (l.rstrip().split(" ", 2) + ["", ""])[:3]
    if kind == "stats":
        d = json.loads(rest)
        print(t, "stats", " ".join("%s rx=%d active=%d" % (n["name"], n["rx"], n["active"]) for n in d["nets"]), "drops=%d fails=%d" % (d.get("drops", 0), d["fails"]))
    else:
        print(t, kind, rest[:160])
' 
echo "engine:"
adb shell run-as dev.netmerge.android cat files/engine.json; echo
# the lost Wi-Fi line says its band (emulator: 2.4 GHz), to tell a router moving the phone between bands from a drop
adb shell run-as dev.netmerge.android cat files/events.log | grep "WIFI lost (after" | tail -1
adb shell run-as dev.netmerge.android cat files/events.log | grep "WIFI lost (after" | tail -1 | grep -q "on 2.4 GHz" || { echo "the lost Wi-Fi line does not say its band"; exit 1; }
stall=$(sed -n 's/.*longest stall \([0-9.]*\) s.*/\1/p' dropout.txt)
echo "longest stall: ${stall:-unknown} s"
[ -n "$stall" ] && awk -v s="$stall" 'BEGIN { exit !(s < 5) }'
