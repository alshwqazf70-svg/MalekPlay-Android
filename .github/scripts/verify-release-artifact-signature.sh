#!/usr/bin/env bash
set -euo pipefail

mode="${1:?usage: verify-release-artifact-signature.sh apk|aab ARTIFACT}"
artifact="${2:?missing artifact path}"
store_file="${MALEKPLAY_RELEASE_STORE_FILE:?missing keystore path}"
store_password="${MALEKPLAY_RELEASE_STORE_PASSWORD:?missing keystore password}"
key_alias="${MALEKPLAY_RELEASE_KEY_ALIAS:?missing release key alias}"

test -s "$artifact"
test -s "$store_file"

expected_cert_sha256="$(
  keytool -exportcert -alias "$key_alias" -keystore "$store_file" \
    -storetype PKCS12 -storepass "$store_password" 2>/dev/null |
    openssl x509 -inform DER -noout -fingerprint -sha256 |
    sed 's/^[^=]*=//; s/://g' | tr '[:upper:]' '[:lower:]'
)"
if [[ ! "$expected_cert_sha256" =~ ^[0-9a-f]{64}$ ]]; then
  echo "::error::Could not derive the expected SHA-256 certificate fingerprint from the release keystore."
  exit 1
fi

case "$mode" in
  apk)
    output="$("$ANDROID_HOME/build-tools/36.0.0/apksigner" verify --print-certs "$artifact")"
    actual_cert_sha256="$(printf '%s\n' "$output" |
      sed -nE 's/.*certificate SHA-256 digest: ([0-9a-fA-F]{64}).*/\1/p' |
      head -n 1 | tr '[:upper:]' '[:lower:]')"
    ;;
  aab)
    output="$(keytool -printcert -jarfile "$artifact")"
    actual_cert_sha256="$(printf '%s\n' "$output" |
      awk -F': ' '/SHA256:/{gsub(/:/, "", $2); print tolower($2); exit}')"
    ;;
  *)
    echo "::error::Unsupported artifact type: $mode"
    exit 2
    ;;
esac

if [[ "$actual_cert_sha256" != "$expected_cert_sha256" ]]; then
  echo "::error::Artifact signer certificate does not match the configured MalekPlayer release key."
  echo "Expected fingerprint: $expected_cert_sha256"
  echo "Actual fingerprint:   ${actual_cert_sha256:-missing}"
  exit 1
fi

echo "Artifact certificate fingerprint matches the configured MalekPlayer release key."
