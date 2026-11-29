#!/usr/bin/env bash
set -euo pipefail

readonly APM_VERSION="0.39.1"
readonly INSTALL_ROOT="${HOME}/.local/share/apm-cli"
readonly INSTALL_DIR="${INSTALL_ROOT}/v${APM_VERSION}"
readonly MAX_DOWNLOAD_ATTEMPTS=2

for required_tool in curl tar; do
  if ! command -v "${required_tool}" >/dev/null 2>&1; then
    echo "${required_tool} is required to install APM but was not found on PATH." >&2
    exit 1
  fi
done

case "$(uname -s)" in
  Linux) os="linux" ;;
  Darwin) os="darwin" ;;
  *)
    echo "APM install script supports Linux and macOS; install manually on this platform." >&2
    exit 1
    ;;
esac

case "$(uname -m)" in
  x86_64|amd64) arch="x86_64" ;;
  arm64|aarch64) arch="arm64" ;;
  *)
    echo "Unsupported APM architecture: $(uname -m)" >&2
    exit 1
    ;;
esac

readonly ASSET="apm-${os}-${arch}.tar.gz"
case "${ASSET}" in
  apm-linux-x86_64.tar.gz) readonly EXPECTED_SHA256="e6ee846e6625d2ed6e29a73273550e65b8482e6598d2ab3c24a9a68dc6678c17" ;;
  apm-linux-arm64.tar.gz) readonly EXPECTED_SHA256="06e142d76368aa4d8b1e933979b8260b16eaa41abbccbb6173d34be51754f429" ;;
  apm-darwin-x86_64.tar.gz) readonly EXPECTED_SHA256="f69163c25c848504e661b1656b6e50218b45a9922932a376d6eaeb2ffc0615ee" ;;
  apm-darwin-arm64.tar.gz) readonly EXPECTED_SHA256="d220db9fc7331cd7ac7fdcc2fced12a8f2482640b3863e343e332d7fbb4bd7c2" ;;
esac

if command -v sha256sum >/dev/null 2>&1; then
  SHA256_COMMAND=(sha256sum)
elif command -v shasum >/dev/null 2>&1; then
  SHA256_COMMAND=(shasum -a 256)
else
  echo "sha256sum or shasum is required to verify the APM archive" >&2
  exit 1
fi

verify_archive_sha256() {
  local archive_path="$1"
  local actual
  actual="$("${SHA256_COMMAND[@]}" "${archive_path}" | awk '{print $1}')"
  if [[ "${actual}" != "${EXPECTED_SHA256}" ]]; then
    echo "SHA-256 mismatch for ${archive_path}" >&2
    echo "Expected: ${EXPECTED_SHA256}" >&2
    echo "Actual:   ${actual}" >&2
    return 1
  fi
}

download_archive() {
  mkdir -p "${INSTALL_DIR}"
  local tmp
  tmp="$(mktemp "${INSTALL_DIR}/.${ASSET}.XXXXXX")"

  if ! curl -fsSL -o "${tmp}" \
    "https://github.com/microsoft/apm/releases/download/v${APM_VERSION}/${ASSET}"; then
    rm -f "${tmp}"
    echo "curl failed to download ${ASSET}" >&2
    return 1
  fi

  mv -f "${tmp}" "${INSTALL_DIR}/${ASSET}"
}

install_archive() {
  rm -rf "${INSTALL_DIR}/apm-${os}-${arch}"
  tar -xzf "${INSTALL_DIR}/${ASSET}" -C "${INSTALL_DIR}"
  mkdir -p "${HOME}/.local/bin"
  ln -sfn "${INSTALL_DIR}/apm-${os}-${arch}/apm" "${HOME}/.local/bin/apm" 2>/dev/null ||
    cp -f "${INSTALL_DIR}/apm-${os}-${arch}/apm" "${HOME}/.local/bin/apm"
}

ensure_apm() {
  if [[ -x "${HOME}/.local/bin/apm" ]] &&
    "${HOME}/.local/bin/apm" --version 2>/dev/null | grep -q "version ${APM_VERSION} "; then
    return 0
  fi

  local attempt
  for attempt in $(seq 1 "${MAX_DOWNLOAD_ATTEMPTS}"); do
    if [[ ! -f "${INSTALL_DIR}/${ASSET}" ]] && ! download_archive; then
      echo "Download attempt ${attempt}/${MAX_DOWNLOAD_ATTEMPTS} failed." >&2
      continue
    fi
    if verify_archive_sha256 "${INSTALL_DIR}/${ASSET}" && install_archive; then
      return 0
    fi
    echo "Install attempt ${attempt}/${MAX_DOWNLOAD_ATTEMPTS} failed." >&2
    rm -f "${INSTALL_DIR}/${ASSET}"
  done

  echo "Failed to install APM v${APM_VERSION} after ${MAX_DOWNLOAD_ATTEMPTS} attempts." >&2
  return 1
}

ensure_apm
