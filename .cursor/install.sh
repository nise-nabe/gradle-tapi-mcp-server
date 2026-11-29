#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "${repo_root}"

# APM generates the Cursor/Copilot MCP configuration. The committed Gradle MCP
# launcher downloads and verifies its release JAR lazily when the server starts.
bash "${repo_root}/.github/scripts/install-apm.sh"
"${HOME}/.local/bin/apm" install --frozen

setup_gh_cli() {
  local gh_source="/exec-daemon/gh"
  if [[ ! -x "${gh_source}" ]]; then
    echo "Warning: ${gh_source} not found; gh CLI will be unavailable in this session." >&2
    return 0
  fi

  if ! mkdir -p "${HOME}/.local/bin" 2>/dev/null; then
    echo "Warning: could not create ${HOME}/.local/bin; gh symlink skipped." >&2
  elif ! ln -sfn "${gh_source}" "${HOME}/.local/bin/gh" 2>/dev/null; then
    echo "Warning: could not symlink gh to ${HOME}/.local/bin/gh." >&2
  fi

  if [[ -w /usr/local/bin ]]; then
    if ! ln -sfn "${gh_source}" /usr/local/bin/gh 2>/dev/null; then
      echo "Warning: could not symlink gh to /usr/local/bin/gh." >&2
    fi
  fi

  if ! "${gh_source}" auth status >/dev/null 2>&1; then
    local token="${GH_TOKEN:-${GITHUB_TOKEN:-}}"
    if [[ -n "${token}" ]]; then
      if ! "${gh_source}" auth login --hostname github.com --git-protocol https --with-token <<<"${token}"; then
        echo "Warning: gh auth login failed; gh CLI may be unavailable for API calls." >&2
        echo "Use ManagePullRequest for PRs, or set GH_TOKEN in Cursor Cloud Secrets." >&2
      fi
    else
      echo "Warning: gh is not authenticated and GH_TOKEN/GITHUB_TOKEN is unset." >&2
      echo "Set GH_TOKEN in Cursor Cloud Secrets, or use the ManagePullRequest tool for PRs." >&2
    fi
  fi

  if ! command -v gh >/dev/null 2>&1; then
    echo "Warning: gh is installed but not on PATH; use /exec-daemon/gh or ~/.local/bin/gh." >&2
  fi
}

find_jdk_home() {
  local version="$1"
  local home
  for home in "/usr/lib/jvm/java-${version}-openjdk-"*; do
    if [[ -d "${home}/bin" && -x "${home}/bin/java" ]]; then
      echo "${home}"
      return 0
    fi
  done
  return 1
}

install_missing_jdks() {
  local packages=()
  find_jdk_home 17 >/dev/null || packages+=(openjdk-17-jdk)
  find_jdk_home 21 >/dev/null || packages+=(openjdk-21-jdk)

  if [[ ${#packages[@]} -eq 0 ]]; then
    return 0
  fi

  if ! command -v sudo >/dev/null 2>&1 || ! sudo -n true 2>/dev/null; then
    echo "sudo is required to install JDK packages: ${packages[*]}" >&2
    return 1
  fi

  echo "Installing JDK packages: ${packages[*]}..." >&2
  sudo apt-get update -qq
  sudo DEBIAN_FRONTEND=noninteractive apt-get install -y -qq "${packages[@]}"
}

ensure_jdks() {
  install_missing_jdks || return 1

  local jdk17_home jdk21_home
  if ! jdk17_home="$(find_jdk_home 17)"; then
    echo "JDK 17 is required for ./gradlew (Java toolchain in build.gradle.kts)." >&2
    return 1
  fi
  if ! jdk21_home="$(find_jdk_home 21)"; then
    echo "JDK 21 is required to run the MCP server JAR (see AGENTS.md)." >&2
    return 1
  fi

  export JAVA_HOME="${jdk17_home}"
  export PATH="${JAVA_HOME}/bin:${jdk21_home}/bin:${PATH}"
}

setup_gh_cli
ensure_jdks
