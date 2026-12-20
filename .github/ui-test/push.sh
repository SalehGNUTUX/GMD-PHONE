#!/bin/bash
# ملفّاتُ التجربةِ إلى المحاكي، ثمّ فهرستُها
adb root; adb wait-for-device; sleep 3
if [ "$PART" = shots ]; then
  adb shell mkdir -p /sdcard/Movies/GMD /sdcard/Music/GMD
  adb push demo/video/. /sdcard/Movies/GMD/ >/dev/null; adb push demo/audio/. /sdcard/Music/GMD/ >/dev/null
else
  adb shell mkdir -p /sdcard/Movies/GMD/serial /sdcard/Music/GMD
  adb push clips/clipA.mp4 clips/clipB.mp4 /sdcard/Movies/GMD/serial/; adb push clips/song.mp3 /sdcard/Music/GMD/
fi
adb shell content call --uri content://media --method scan_volume --arg external_primary
adb shell ls -R /sdcard/Movies/GMD /sdcard/Music/GMD
