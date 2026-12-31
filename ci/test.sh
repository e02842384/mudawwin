#!/bin/bash
adb logcat -G 16M
if gradle --no-daemon connectedDebugAndroidTest > gradle.log 2>&1; then code=0; else code=1; fi
adb logcat -d > logcat.log
note() { local m; m=$(head -c 3800 | sed 's/%/%25/g' | awk '{printf "%s%%0A",$0}'); echo "::$1 title=$2::$m"; }
grep -E "MUDAWWIN" logcat.log | cut -c32-400 | tail -30 | note notice app
if [ $code != 0 ]; then
  grep -v "^$" gradle.log | grep -v -E "^\s+at " | tail -35 | cut -c1-220 | note error tail
  grep -E -A12 "error:|What went wrong|Tests on .* failed|FlowTest" gradle.log | cut -c1-250 | head -30 | note error gradle
  cat app/build/outputs/androidTest-results/connected/debug/*.xml 2>/dev/null | grep -A12 "<failure" | note error test
  grep -E "JNI DETECTED| F (libc|DEBUG|app\.mudawwin|zzz|art) *:|[0-9] +[0-9]+ F " logcat.log | grep -v -E "dex2oat|Build finger|ABI:|Revision" | cut -c32-330 | head -45 | note error crash
fi
exit $code
