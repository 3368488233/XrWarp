#!/usr/bin/env bash
# XrWarp Maven Wrapper：固定使用仓库 .mvn/settings.xml（禁止 mirrorOf=* 拦截本地 xrwarp-pinned 仓库），
# 未安装 mvn 时按 .mvn/wrapper/maven-wrapper.properties 的版本提示/下载 Maven 3.9.16。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")" && pwd)"
MAVEN_VERSION="3.9.16"
if [ -n "${MAVEN_HOME:-}" ] && [ -x "$MAVEN_HOME/bin/mvn" ]; then
  MVN="$MAVEN_HOME/bin/mvn"
elif command -v mvn >/dev/null 2>&1; then
  MVN="$(command -v mvn)"
elif [ -x "/home/user/tools/apache-maven-$MAVEN_VERSION/bin/mvn" ]; then
  MVN="/home/user/tools/apache-maven-$MAVEN_VERSION/bin/mvn"
else
  CACHE="${MAVEN_USER_HOME:-$HOME/.m2}/wrapper/dists/apache-maven-$MAVEN_VERSION"
  MVN="$CACHE/apache-maven-$MAVEN_VERSION/bin/mvn"
  if [ ! -x "$MVN" ]; then
    mkdir -p "$CACHE"
    URL="https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/$MAVEN_VERSION/apache-maven-$MAVEN_VERSION-bin.tar.gz"
    echo "Downloading Maven $MAVEN_VERSION from $URL" >&2
    curl -fsSL "$URL" | tar -xz -C "$CACHE" --strip-components=1
  fi
fi
if [ -f "$HOME/.m2/settings.xml" ] && grep -Eq '<mirrorOf>\s*\*\s*</mirrorOf>' "$HOME/.m2/settings.xml"; then
  echo "WARNING: ~/.m2/settings.xml 存在 mirrorOf=*；mvnw 已强制使用 .mvn/settings.xml 以避免覆盖 xrwarp-pinned。" >&2
fi
exec "$MVN" -s "$ROOT/.mvn/settings.xml" "$@"
