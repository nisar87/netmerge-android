#!/bin/sh
# Fast download: a link shared to "Download with NetMerge" is downloaded in pieces over Wi-Fi and mobile data at once
# and saved to Downloads. Run 1: Wi-Fi only (merging off), for comparison. Run 2: both networks, with merging on (the
# app's own connections are left out of its VPN, so it works either way). Checks the saved file's size, that both
# networks carried bytes, that a slow network does not hold up the end (run 3), and that neither the link nor the file name reached NetMerge's log. Result: files/download.json.
URL=https://dl.google.com/linux/direct/google-chrome-stable_current_amd64.deb
NAME=google-chrome-stable_current_amd64
ev() { adb shell run-as dev.netmerge.android cat files/events.log 2>/dev/null; }
res() { adb shell run-as dev.netmerge.android cat files/download.json 2>/dev/null; }
saved() { adb shell ls -l /sdcard/Download/ 2>/dev/null | grep "$NAME" | awk '{print $5}' | sort -u | tr '\n' ' '; }
dl() {
  adb shell run-as dev.netmerge.android rm -f files/download.json
  adb shell "rm -f /sdcard/Download/$NAME*"
  adb shell am start -a android.intent.action.SEND -t text/plain --es android.intent.extra.TEXT "$URL" -n dev.netmerge.android/.ShareDownload "$@"
  for i in $(seq 1 90); do res | grep -q '"done":true' && break; sleep 1; [ "$i" -eq 4 ] && [ -n "$SHOT" ] && { adb shell screencap -p /sdcard/$SHOT; adb pull /sdcard/$SHOT . > /dev/null || true; }; done
}
adb shell am start -n dev.netmerge.android/.MainActivity --ez merge false; sleep 3
adb shell run-as dev.netmerge.android rm -f files/events.log
SHOT= dl --ez wifionly true
a=$(res); echo "fast download, Wi-Fi only: $a"
echo "$a" | jq -e '.ok and .bytes == .size and .size > 50000000 and .mobile == 0' > /dev/null || { echo "the Wi-Fi only download failed"; ev | grep "download" | tail -8 | cut -c1-200; exit 1; }
sz=$(echo "$a" | jq .size)
echo " $(saved) " | grep -q " $sz " || { echo "no file of $sz bytes in Downloads (found: $(saved))"; exit 1; }
adb shell am start -n dev.netmerge.android/.MainActivity --ez merge true; sleep 8
SHOT=screen-download.png dl
b=$(res); echo "fast download, both networks: $b"
echo "$b" | jq -e '.ok and .bytes == .size' > /dev/null || { echo "the download over both networks failed"; ev | grep "download" | tail -8 | cut -c1-200; exit 1; }
echo " $(saved) " | grep -q " $sz " || { echo "no file of $sz bytes in Downloads (found: $(saved))"; exit 1; }
echo "$b" | jq -e '.wifi > 1000000 and .mobile > 1000000' > /dev/null || { echo "both networks should carry the download"; ev | grep "download" | tail -8 | cut -c1-200; exit 1; }
# the end: mobile data held to 8 Mbps (test extra), so its first pieces (up to 8 MB) would take about 30 s each. Wi-Fi
# must take over their back parts at the end ("shared"), and the whole download end long before that.
SHOT= dl --ei slowmobilekbps 8000
c=$(res); echo "fast download, slow mobile data: $c"
echo "$c" | jq -e '.ok and .bytes == .size' > /dev/null || { echo "the download with slow mobile data failed"; ev | grep "download" | tail -8 | cut -c1-200; exit 1; }
echo "$c" | jq -e '.shared >= 1' > /dev/null || { echo "no piece was taken over at the end"; exit 1; }
echo "$c" | jq -e '.secs < 25' > /dev/null || { echo "slow mobile data held up the end of the download"; exit 1; }
ev | grep "download:" | cut -c1-220
ev | grep -q -F -e "dl.google.com" -e "$NAME" && { echo "the link or the file name is in NetMerge's log"; exit 1; }
echo "fast download: Wi-Fi only $(echo "$a" | jq '.mbps|floor') Mbps, both $(echo "$b" | jq '.mbps|floor') Mbps (Wi-Fi $(echo "$b" | jq '.wifi/1e6|floor') MB, mobile $(echo "$b" | jq '.mobile/1e6|floor') MB); slow mobile data: $(echo "$c" | jq '.secs') s, $(echo "$c" | jq .shared) pieces taken over at the end"
adb shell "rm -f /sdcard/Download/$NAME*"
adb shell am start -n dev.netmerge.android/.MainActivity --ez merge false; sleep 2
echo "fast download: OK"
