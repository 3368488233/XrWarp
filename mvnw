#!/usr/bin/env bash
# XrWarp Maven Wrapper：真正锁定 Maven 3.9.16 并强制使用仓库 .mvn/settings.xml
# （禁止 mirrorOf=* 拦截本地 xrwarp-pinned 仓库）。仅当系统 Maven 版本精确等于
# 3.9.16 时才复用；否则按 maven-wrapper.properties 的 distributionUrl 下载，
# 校验 SHA-512/SHA-256 后才解压使用。下载或校验失败立即退出，不使用未校验二进制。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")" && pwd)"
PROPS="$ROOT/.mvn/wrapper/maven-wrapper.properties"
MAVEN_VERSION="3.9.16"

prop_value() {
  sed -n "s/^[[:space:]]*$1[[:space:]]*=[[:space:]]*//p" "$PROPS" | head -n 1 | tr -d '\r'
}

version_of() {
  "$1" -v 2>/dev/null | awk 'NR==1 {print $3}' || true
}

find_locked_existing() {
  local candidate
  for candidate in "${MAVEN_HOME:-}/bin/mvn" "$(command -v mvn 2>/dev/null || true)"; do
    if [ -n "$candidate" ] && [ -x "$candidate" ] \
        && [ "$(version_of "$candidate")" = "$MAVEN_VERSION" ]; then
      printf '%s\n' "$candidate"
      return 0
    fi
  done
  return 1
}

verify_archive() {
  local archive="$1" expected512 expected256 actual512 actual256
  expected512="$(prop_value distributionSha512Sum)"
  expected256="$(prop_value distributionSha256Sum)"
  if [ -n "$expected512" ]; then
    if command -v sha512sum >/dev/null 2>&1; then
      actual512="$(sha512sum "$archive" | awk '{print $1}')"
    elif command -v shasum >/dev/null 2>&1; then
      actual512="$(shasum -a 512 "$archive" | awk '{print $1}')"
    else
      echo "ERROR: 缺少 sha512sum/shasum，无法校验 Maven 下载包" >&2
      return 1
    fi
    [ "$actual512" = "$expected512" ] || {
      echo "ERROR: Maven $MAVEN_VERSION 下载包 SHA-512 校验失败：期望 $expected512，实际 $actual512" >&2
      return 1
    }
  fi
  if [ -n "$expected256" ]; then
    if command -v sha256sum >/dev/null 2>&1; then
      actual256="$(sha256sum "$archive" | awk '{print $1}')"
    elif command -v shasum >/dev/null 2>&1; then
      actual256="$(shasum -a 256 "$archive" | awk '{print $1}')"
    else
      echo "ERROR: 缺少 sha256sum/shasum，无法校验 Maven 下载包" >&2
      return 1
    fi
    [ "$actual256" = "$expected256" ] || {
      echo "ERROR: Maven $MAVEN_VERSION 下载包 SHA-256 校验失败：期望 $expected256，实际 $actual256" >&2
      return 1
    }
  fi
  if [ -z "$expected512" ] && [ -z "$expected256" ]; then
    echo "ERROR: maven-wrapper.properties 未配置 distributionSha512Sum/SHA-256，拒绝使用未校验 Maven" >&2
    return 1
  fi
}

MVN=""
if MVN="$(find_locked_existing)"; then
  :
else
  CACHE="${MAVEN_USER_HOME:-$HOME/.m2}/wrapper/dists/apache-maven-$MAVEN_VERSION"
  MVN="$CACHE/bin/mvn"
  if [ ! -x "$MVN" ] || [ "$(version_of "$MVN")" != "$MAVEN_VERSION" ]; then
    URL="$(prop_value distributionUrl)"
    [ -n "$URL" ] || { echo "ERROR: 缺少 distributionUrl" >&2; exit 1; }
    mkdir -p "$(dirname "$CACHE")"
    TMPDIR_DL="$(mktemp -d "${TMPDIR:-/tmp}/xrwarp-mvn-XXXXXX")"
    trap 'rm -rf "$TMPDIR_DL"' EXIT
    ARCHIVE="$TMPDIR_DL/maven.zip"
    case "$URL" in
      *.zip) ;;
      *.tar.gz) ARCHIVE="$TMPDIR_DL/maven.tar.gz" ;;
      *) echo "ERROR: 不支持的 Maven 归档格式：$URL" >&2; exit 1 ;;
    esac
    echo "Downloading Maven $MAVEN_VERSION from $URL" >&2
    curl -fsSL --retry 3 --retry-delay 2 -o "$ARCHIVE" "$URL"
    verify_archive "$ARCHIVE"
    mkdir -p "$TMPDIR_DL/extract"
    case "$URL" in
      *.zip) unzip -q "$ARCHIVE" -d "$TMPDIR_DL/extract" ;;
      *.tar.gz) tar -xzf "$ARCHIVE" -C "$TMPDIR_DL/extract" ;;
    esac
    EXTRACTED="$(find "$TMPDIR_DL/extract" -mindepth 1 -maxdepth 1 -type d | head -n 1)"
    [ -n "$EXTRACTED" ] || { echo "ERROR: Maven 归档解压后为空" >&2; exit 1; }
    rm -rf "$CACHE"
    mkdir -p "$CACHE"
    cp -R "$EXTRACTED/." "$CACHE/"
    rm -rf "$TMPDIR_DL"
    trap - EXIT
  fi
fi
if [ "$(version_of "$MVN")" != "$MAVEN_VERSION" ]; then
  echo "ERROR: mvnw 预期 Maven $MAVEN_VERSION，实际：$("$MVN" -v 2>/dev/null | head -n 1)" >&2
  exit 1
fi
if [ -f "$HOME/.m2/settings.xml" ] && grep -Eq '<mirrorOf>\s*\*\s*</mirrorOf>' "$HOME/.m2/settings.xml"; then
  echo "WARNING: ~/.m2/settings.xml 存在 mirrorOf=*；mvnw 已强制使用 .mvn/settings.xml 以避免覆盖 xrwarp-pinned。" >&2
fi
exec "$MVN" -s "$ROOT/.mvn/settings.xml" "$@"
