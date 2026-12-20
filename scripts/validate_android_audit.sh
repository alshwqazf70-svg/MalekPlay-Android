#!/usr/bin/env bash
set -euo pipefail

audit_repo="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
audit_temp="${TMPDIR:-/tmp/opencode}"
mkdir -p -- "$audit_temp"
export MALEKPLAY_AUDIT_OUTPUT
MALEKPLAY_AUDIT_OUTPUT="$(mktemp -d "$audit_temp/malekplay-audit.XXXXXXXX")"
printf 'Fresh audit outputs: %s\n' "$MALEKPLAY_AUDIT_OUTPUT"

cat > "$MALEKPLAY_AUDIT_OUTPUT/isolated.gradle" <<'GRADLE'
allprojects {
    layout.buildDirectory.set(new File(System.getenv('MALEKPLAY_AUDIT_OUTPUT'), project.name))
}
GRADLE

cd -- "$audit_repo"
audit_python="${PYTHON:-python3}"
"$audit_python" -B -m unittest discover -s scripts -p test_audit_resources.py -v
"$audit_python" -B -m unittest discover -s desktop -v

set +e
./gradlew --no-daemon \
    --init-script "$MALEKPLAY_AUDIT_OUTPUT/isolated.gradle" \
    --project-cache-dir "$MALEKPLAY_AUDIT_OUTPUT/project-cache" \
    --no-build-cache -Pkotlin.incremental=false -Pkapt.incremental.apt=false \
    --console=plain --max-workers=2 \
    :app:testDebugUnitTest :app:lint :app:assembleDebug :app:assembleDebugAndroidTest \
    2>&1 | tee "$MALEKPLAY_AUDIT_OUTPUT/validation.log"
audit_exit=${PIPESTATUS[0]}
set -e
printf 'AUDIT_GRADLE_EXIT=%s\nAUDIT_OUTPUT=%s\n' "$audit_exit" "$MALEKPLAY_AUDIT_OUTPUT"
exit "$audit_exit"
