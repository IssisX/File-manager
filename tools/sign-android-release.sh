#!/usr/bin/env bash
set -euo pipefail
umask 077
: "${KEYSTORE_B64:?Configure Android signing secrets}"
: "${KEYSTORE_PASSWORD:?Missing keystore password}"
: "${KEY_ALIAS:?Missing key alias}"
: "${KEY_PASSWORD:?Missing key password}"
: "${EXPECTED_CERT:?Pin ANDROID_SIGNING_CERT_SHA256}"
expected="$(printf '%s' "$EXPECTED_CERT" | tr -d ':[:space:]' | tr '[:upper:]' '[:lower:]')"
[[ "$expected" =~ ^[a-f0-9]{64}$ ]] || { echo 'Invalid pinned certificate fingerprint'; exit 1; }
sdk="${ANDROID_SDK_ROOT:-${ANDROID_HOME:?Android SDK unavailable}}"
signer="$(find "$sdk/build-tools" -type f -name apksigner -print | sort -V | tail -n 1)"
test -x "$signer"
align="$(dirname "$signer")/zipalign"
test -x "$align"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
printf '%s' "$KEYSTORE_B64" | base64 --decode > "$work/key.p12"
"$align" -P 16 -f 4 app/build/outputs/apk/release/app-release-unsigned.apk "$work/aligned.apk"
mkdir -p release
# Never publish an unverified or partially signed output.
"$signer" sign --ks "$work/key.p12" --ks-key-alias "$KEY_ALIAS" \
  --ks-pass env:KEYSTORE_PASSWORD --key-pass env:KEY_PASSWORD \
  --out "$work/signed.apk" "$work/aligned.apk"
"$signer" verify --verbose --print-certs "$work/signed.apk" > "$work/cert.txt"
actual="$(awk -F': ' '/^Signer #1 certificate SHA-256 digest: /{print $2}' "$work/cert.txt" | tr '[:upper:]' '[:lower:]')"
test "$(grep -c '^Signer #[0-9][0-9]* certificate SHA-256 digest: ' "$work/cert.txt")" = 1
[[ "$actual" == "$expected" ]] || { echo 'Signing certificate does not match the pinned release identity'; exit 1; }
"$align" -c -P 16 4 "$work/signed.apk"
mv "$work/signed.apk" release/file-manager.apk
printf 'SHA-256 certificate: %s\n' "$actual" > release/signing-certificate.txt
(cd release && sha256sum file-manager.apk > SHA256SUMS)
echo 'APK signature, alignment, and pinned certificate verified.'
