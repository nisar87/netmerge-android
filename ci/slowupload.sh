#!/bin/sh
# The speed test on a slow uplink (1 Mbps up): it must still measure an upload. Upload requests of 256 KB on 8
# connections (2 MB) never finished in the test's 10 s there, so it said "upload failed: SocketTimeoutException" and
# 0.0 up (diagnostics, December, two phones). Uses the emulator's network speed setting (up:down in kbit/s).
adb emu network speed 1000:20000 || { echo "warning: could not slow the emulator's network; skipped"; exit 0; }
adb shell run-as dev.netmerge.android rm -f files/speedtest.json
adb shell am start -n dev.netmerge.android/.MainActivity --ez speedtest true
for i in $(seq 1 150); do adb shell run-as dev.netmerge.android cat files/speedtest.json 2>/dev/null | grep -q '"done"' && break; sleep 1; done
r=$(adb shell run-as dev.netmerge.android cat files/speedtest.json 2>/dev/null)
adb emu network speed full
echo "slow upload speed test: $r"
echo "$r" | grep -q '"done":true' || { echo "the speed test did not finish"; exit 1; }
# the setting may not reach the emulator's Wi-Fi: then this is just another speed test, and only a warning
echo "$r" | jq -e '.rows[] | select(.label == "Wi-Fi") | .up > 2' > /dev/null && echo "warning: Wi-Fi upload over 2 Mbps, the slow-down did not reach Wi-Fi"
echo "$r" | jq -e '.rows[] | select(.label == "Wi-Fi") | (.up > 0 and .error == "")' > /dev/null || { echo "Wi-Fi upload on a slow uplink failed or measured nothing"; exit 1; }
echo "slowupload: OK"
