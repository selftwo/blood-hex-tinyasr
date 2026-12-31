#!/usr/bin/env bash
set -euo pipefail

REPO="${BLOOD_HEX_REPO:-selftwo/blood-hex-tinyasr}"
BRANCH="${BLOOD_HEX_BRANCH:-main}"
RELEASE_DIR="releases/v1.0.0"
APK_NAME="BloodHex-TinyASR-S23Ultra-arm64.apk"
PARTS=("part-00" "part-01" "part-02")
EXPECTED_SHA256="90b1ef1275145be9e71cebdb0ddc8dd2dd6115026bb41ea62f74dc6dff4def77"
OUT_PATH="${1:-$APK_NAME}"

LOCAL_DIR=""
if [[ -n "${BASH_SOURCE[0]:-}" && -f "${BASH_SOURCE[0]}" ]]; then
  SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
  REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
  LOCAL_DIR="${REPO_ROOT}/${RELEASE_DIR}"
fi

if [[ -n "${LOCAL_DIR}" && -f "${LOCAL_DIR}/${APK_NAME}.part-00" && -f "${LOCAL_DIR}/${APK_NAME}.part-01" && -f "${LOCAL_DIR}/${APK_NAME}.part-02" ]]; then
  echo "Reassembling ${APK_NAME} from local ${LOCAL_DIR}..."
  cat "${LOCAL_DIR}/${APK_NAME}.part-00" \
      "${LOCAL_DIR}/${APK_NAME}.part-01" \
      "${LOCAL_DIR}/${APK_NAME}.part-02" > "${OUT_PATH}"
else
  TMP_DIR="$(mktemp -d)"
  trap 'rm -rf "${TMP_DIR}"' EXIT
  BASE_URL="https://raw.githubusercontent.com/${REPO}/${BRANCH}/${RELEASE_DIR}"
  echo "Downloading ${APK_NAME} parts from ${BASE_URL}..."
  for p in "${PARTS[@]}"; do
    curl -fSL --retry 3 -o "${TMP_DIR}/${APK_NAME}.${p}" "${BASE_URL}/${APK_NAME}.${p}"
  done
  cat "${TMP_DIR}/${APK_NAME}.part-00" \
      "${TMP_DIR}/${APK_NAME}.part-01" \
      "${TMP_DIR}/${APK_NAME}.part-02" > "${OUT_PATH}"
fi

echo "Verifying SHA-256..."
ACTUAL_SHA256="$(sha256sum "${OUT_PATH}" | awk '{print $1}')"
if [[ "${ACTUAL_SHA256}" != "${EXPECTED_SHA256}" ]]; then
  echo "ERROR: SHA-256 mismatch!"
  echo "  expected: ${EXPECTED_SHA256}"
  echo "  actual:   ${ACTUAL_SHA256}"
  exit 1
fi
echo "OK: ${OUT_PATH} ($(stat -c%s "${OUT_PATH}") bytes, sha256=${ACTUAL_SHA256})"
