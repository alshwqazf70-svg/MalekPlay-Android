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

DEVICE_DIR="/sdcard/Android/data/com.malekplay/files/real-footage/frames"
adb shell "run-as com.malekplay mkdir -p /sdcard/Android/data/com.malekplay/files/real-footage/frames" 2>/dev/null || true
adb shell mkdir -p "$DEVICE_DIR"
adb push "$FIXTURES/." "$DEVICE_DIR/"
adb shell "ls -l '$DEVICE_DIR'"
 
echo "=== Running production GLES enhancement against five real footage frames ==="
./gradlew --no-daemon --stacktrace --max-workers=2 \
  -Pandroid.testInstrumentationRunnerArguments.class=com.malekplay.player.effects.RealFootageEnhancementInstrumentedTest \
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
