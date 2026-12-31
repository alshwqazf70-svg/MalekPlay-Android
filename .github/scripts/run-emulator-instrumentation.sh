#!/usr/bin/env bash
# Runs the connected androidTest suite on the emulator started by
# reactivecircus/android-emulator-runner.
#
# The action splits its `script` input into one shell invocation per line
# (src/script-parser.ts), so multi-line shell constructs cannot be written
# inline. Keeping the logic in a file avoids that entirely.
set -o pipefail

echo "=== device ==="
adb shell getprop ro.build.version.sdk
adb shell getprop ro.product.model

# Emulator logs explain an early exit (for example a rejected -accel flag) that
# otherwise only surfaces as "Timeout waiting for emulator to boot".
emulator_log="$(ls -t "${ANDROID_AVD_HOME:-$HOME/.android/avd}"/*.avd/*.log 2>/dev/null | head -1 || true)"
if [ -n "$emulator_log" ]; then
  echo "=== emulator log: $emulator_log ==="
  tail -n 200 "$emulator_log" || true
fi

# Run the complete androidTest suite, not only the video classes: this also
# exercises navigation, Room migrations, network/vault flows, Media3 frame
# processing, GLES pixel checks, and real MediaCodec playback.
status=0
./gradlew --no-daemon --stacktrace --max-workers=2 :app:connectedDebugAndroidTest || status=$?

# The emulator is destroyed when this step ends, so device-side evidence has to
# be collected now, while it is still running.
if [ "$status" -ne 0 ]; then
  mkdir -p emulator-diagnostics
  adb devices -l > emulator-diagnostics/devices.txt 2>&1 || true
  adb shell getprop sys.boot_completed > emulator-diagnostics/boot-completed.txt 2>&1 || true
  adb logcat -d -v threadtime > emulator-diagnostics/logcat.txt 2>&1 || true
  adb shell dumpsys media.codec > emulator-diagnostics/media-codec.txt 2>&1 || true
  adb logcat -d -b crash > emulator-diagnostics/logcat-crash.txt 2>&1 || true
  echo "=== instrumentation failed with status $status ==="
fi

exit "$status"
