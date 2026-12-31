#!/usr/bin/env bash
set -euo pipefail

REPO="${BLOOD_HEX_REPO:-selftwo/blood-hex-tinyasr}"
TAG="${BLOOD_HEX_TAG:-v1.0.0}"
APK_NAME="BloodHex-TinyASR-S23Ultra-arm64.apk"
EXPECTED_SHA256="90b1ef1275145be9e71cebdb0ddc8dd2dd6115026bb41ea62f74dc6dff4def77"
OUT_PATH="${1:-$APK_NAME}"

URL="https://github.com/${REPO}/releases/download/${TAG}/${APK_NAME}"
echo "Fetching ${APK_NAME} from ${URL}..."
if command -v gh >/dev/null 2>&1 && gh auth status >/dev/null 2>&1; then
  gh release download "${TAG}" -R "${REPO}" -p "${APK_NAME}" -O "${OUT_PATH}" --clobber
else
  curl -fSL --retry 3 -o "${OUT_PATH}" "${URL}"
fi

echo "Verifying SHA-256..."
ACTUAL_SHA256="$(sha256sum "${OUT_PATH}" | awk '{print $1}')"
if [[ "${ACTUAL_SHA256}" != "${EXPECTED_SHA256}" ]]; then
  echo "ERROR: SHA-256 mismatch!"
  echo "  expected: ${EXPECTED_SHA256}"
  echo "  actual:   ${ACTUAL_SHA256}"
  exit 1
fi
echo "OK: ${OUT_PATH} (${ACTUAL_SHA256})"
