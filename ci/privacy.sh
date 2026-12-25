#!/bin/sh
# NetMerge's log must hold no IP or MAC addresses (the diagnostics promise; EventLog.scrub masks them as <ip>).
# Usage: sh ci/privacy.sh <log file> <what it is>. The VPN's own addresses and the public DNS servers it uses are not
# the user's; anything else fails.
f=$1
grep -o -E '(^|[^0-9.])([0-9]{1,3}\.){3}[0-9]{1,3}([^0-9.]|$)' "$f" | grep -o -E '([0-9]{1,3}\.){3}[0-9]{1,3}' \
  | grep -v -x -E '10\.111\.0\.(2|53)|1\.1\.1\.1|8\.8\.8\.8|0\.0\.0\.0' | sort | uniq -c > privacy-v4.txt
grep -o -i -E '([0-9a-f]{1,4}:){3,7}[0-9a-f]{1,4}|[0-9a-f]{1,4}::([0-9a-f]{1,4}(:[0-9a-f]{1,4})*)?|::[0-9a-f]{1,4}' "$f" \
  | grep -v -i -x -E 'fd6e:6d65:7267::(2|53)?|2606:4700:4700::1111|2001:4860:4860::8888' | sort | uniq -c > privacy-v6.txt
if [ -s privacy-v4.txt ] || [ -s privacy-v6.txt ]; then
  echo "addresses in NetMerge's log ($2):"; cat privacy-v4.txt privacy-v6.txt | head -20
  for a in $(cat privacy-v4.txt privacy-v6.txt | awk '{print $2}' | head -5); do grep -F -m2 "$a" "$f" | cut -c1-220; done
  exit 1
fi
echo "privacy: no addresses in $(wc -l < "$f") lines of NetMerge's log ($2), $(grep -c '<ip>' "$f") with masked addresses: OK"
