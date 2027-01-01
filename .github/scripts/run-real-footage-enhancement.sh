#!/usr/bin/env bash
set -euo pipefail

FIXTURES="emulator-diagnostics/real-footage/frames"
test -d "$FIXTURES"
for frame in 144p 240p 360p 480p 1080p-reference; do
  test -s "$FIXTURES/$frame.png"
done

# Install both APKs before staging fixtures. Gradle's connected-test task may
# install/reinstall the target app; pushing first can lose external app files.
echo "=== Installing target and instrumentation APKs before staging fixtures ==="
./gradlew --no-daemon --stacktrace --max-workers=2 \
  :app:installDebug :app:installDebugAndroidTest

DEVICE_DIR="/data/local/tmp/malekplay-real-footage-frames"
APP_DIR="files/real-footage/frames"
# Stage through /data/local/tmp, then copy as the debuggable app UID. This avoids
# Android 11+ scoped-storage visibility differences for shell writes to Android/data.
adb shell "rm -rf '$DEVICE_DIR' && mkdir -p '$DEVICE_DIR'"
adb push "$FIXTURES/." "$DEVICE_DIR/"
adb shell "run-as com.malekplay mkdir -p '$APP_DIR'"
for frame in 144p 240p 360p 480p 1080p-reference; do
  adb shell "run-as com.malekplay cp '$DEVICE_DIR/$frame.png' '$APP_DIR/$frame.png'"
done
adb shell "run-as com.malekplay ls -l '$APP_DIR'"

 
echo "=== Running production GLES enhancement against five real footage frames ==="
./gradlew --no-daemon --stacktrace --max-workers=2 \
  -Pandroid.testInstrumentationRunnerArguments.class=com.malekplay.player.effects.RealFootageEnhancementInstrumentedTest \\
  -Pandroid.testInstrumentationRunnerArguments.requireRealFootage=true \
  :app:connectedDebugAndroidTest

OUT="emulator-diagnostics/real-footage-production-gles"
mkdir -p "$OUT"
adb pull /sdcard/Download/MalekPlayer-evidence/real-footage-before-after.png "$OUT/real-footage-before-after.png"
adb pull /sdcard/Download/MalekPlayer-evidence/real-footage-quality-metrics.txt "$OUT/real-footage-quality-metrics.txt"

signature="$(od -An -tx1 -N8 "$OUT/real-footage-before-after.png" | tr -d ' \\n')"
test "$signature" = "89504e470d0a1a0a"
test -s "$OUT/real-footage-quality-metrics.txt"
echo "REAL_FOOTAGE_PRODUCTION_GLES=PASS"
cat "$OUT/real-footage-quality-metrics.txt"
