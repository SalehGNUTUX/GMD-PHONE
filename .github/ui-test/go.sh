#!/bin/bash
set -o pipefail
s=run.py; [ "$1" = shots ] && s=shots.py
python3 .github/ui-test/$s "$1" 2>&1 | tee "$OUT/run.log"; r=$?
adb logcat -d > "$OUT/logcat.txt"; grep -A12 "FATAL EXCEPTION" "$OUT/logcat.txt" && r=1
exit $r
