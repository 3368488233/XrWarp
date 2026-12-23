#!/usr/bin/env bash
# 从源码编译矩阵测试插件 MatrixGrant.jar（禁止入库二进制 JAR）。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="${1:-$ROOT/verification/matrix-test-plugin/MatrixGrant-built.jar}"
SRC_DIR="$ROOT/verification/matrix-test-plugin"
PAPER_API_JAR="${XRS_PAPER_API_JAR:-}"
if [ -z "$PAPER_API_JAR" ]; then
  PAPER_API_JAR="$(find "${HOME}/.m2/repository/io/papermc/paper/paper-api" \
      -name 'paper-api-*.jar' ! -name '*-sources.jar' ! -name '*-javadoc.jar' 2>/dev/null | head -1 || true)"
fi
test -f "$PAPER_API_JAR" || { echo "缺少 Paper API JAR（可设置 XRS_PAPER_API_JAR）；先执行 ./mvnw -B clean verify" >&2; exit 2; }
XRWARP_JAR="${XRS_XRWARP_JAR:-$(find "$ROOT/target" -maxdepth 1 -name 'XrWarp-*.jar' 2>/dev/null | head -1 || true)}"
test -f "$XRWARP_JAR" || { echo "缺少 XrWarp 构建产物（先执行 ./mvnw -B clean verify）" >&2; exit 2; }
JAVAC_BIN="${XRS_JAVAC:-}"
JAR_BIN="${XRS_JAR:-}"
if [ -z "$JAVAC_BIN" ]; then
  if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/javac" ]; then
    JAVAC_BIN="$JAVA_HOME/bin/javac"; JAR_BIN="${JAR_BIN:-$JAVA_HOME/bin/jar}"
  elif command -v javac >/dev/null 2>&1; then
    JAVAC_BIN="$(command -v javac)"; JAR_BIN="${JAR_BIN:-$(command -v jar)}"
  else
    for home in /home/user/tools/jdk-25.0.5+8 /home/user/tools/jdk-21.0.13+9 /home/user/jdk/jdk-17.0.21+9; do
      if [ -x "$home/bin/javac" ]; then
        JAVAC_BIN="$home/bin/javac"; JAR_BIN="${JAR_BIN:-$home/bin/jar}"; break
      fi
    done
  fi
fi
test -n "$JAVAC_BIN" && test -x "$JAVAC_BIN" || { echo "找不到 javac（可设置 JAVA_HOME 或 XRS_JAVAC）" >&2; exit 2; }
test -n "$JAR_BIN" || JAR_BIN="$(dirname "$JAVAC_BIN")/jar"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
M2_REPO="${XRS_M2_REPO:-$HOME/.m2/repository}"
M2_CP="$(find "$M2_REPO" -name '*.jar' ! -name '*-sources.jar' ! -name '*-javadoc.jar' 2>/dev/null | paste -sd: - || true)"
# 真实 Paper 26 服务端 JAR 的 META-INF/libraries 内含 paper-api 所需完整 adventure 等传递依赖；
# CI 无本机旧缓存时以该目录补齐 classpath，避免 javac 因缺少 PlayerHeadObjectContents/ObjectContentsLike 失败。
PAPER_LIBS_CP=""
if [ -n "${XRS_PAPER_LIBS_DIR:-}" ] && [ -d "$XRS_PAPER_LIBS_DIR" ]; then
  PAPER_LIBS_CP="$(find "$XRS_PAPER_LIBS_DIR" -name '*.jar' ! -name '*-sources.jar' ! -name '*-javadoc.jar' 2>/dev/null | paste -sd: - || true)"
fi
CP="$PAPER_API_JAR:$XRWARP_JAR${PAPER_LIBS_CP:+:$PAPER_LIBS_CP}${M2_CP:+:$M2_CP}"
"$JAVAC_BIN" -encoding UTF-8 -cp "$CP" -d "$TMP/classes" \
  "$SRC_DIR/src/matrix/MatrixGrantPlugin.java"
cp "$SRC_DIR/plugin.yml" "$TMP/classes/plugin.yml"
"$JAR_BIN" cf "$OUT" -C "$TMP/classes" .
echo "已从源码编译矩阵测试插件：$OUT"
