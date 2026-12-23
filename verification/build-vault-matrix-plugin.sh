#!/usr/bin/env bash
# 从源码编译真实服务端矩阵用第三方 Vault 提供者插件（依赖 Vault API + XrWarp 公共 SPI + Paper API）。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT="${1:-$ROOT/verification/vault-matrix-plugin/VaultMatrixProvider-built.jar}"
SRC_DIR="$ROOT/verification/vault-matrix-plugin"
VAULT_JAR="${XRS_VAULT_JAR:-/tmp/xrwarp-claim-cache/Vault.jar}"
PAPER_API_JAR="${XRS_PAPER_API_JAR:-}"
if [ -z "$PAPER_API_JAR" ]; then
  PAPER_API_JAR="$(find "${HOME}/.m2/repository/io/papermc/paper/paper-api" \
      -name 'paper-api-*.jar' ! -name '*-sources.jar' ! -name '*-javadoc.jar' 2>/dev/null | head -1 || true)"
fi
test -f "$PAPER_API_JAR" || { echo "缺少 Paper API JAR（可设置 XRS_PAPER_API_JAR）" >&2; exit 2; }
test -f "$VAULT_JAR" || { echo "缺少 Vault JAR（可设置 XRS_VAULT_JAR）" >&2; exit 2; }
XRWARP_JAR="${XRS_XRWARP_JAR:-$(find "$ROOT/target" -maxdepth 1 -name 'XrWarp-*.jar' 2>/dev/null | head -1 || true)}"
test -f "$XRWARP_JAR" || { echo "缺少 XrWarp 公共 SPI JAR（可设置 XRS_XRWARP_JAR）" >&2; exit 2; }
JAVAC_BIN="${XRS_JAVAC:-}"
JAR_BIN="${XRS_JAR:-}"
if [ -z "$JAVAC_BIN" ]; then
  for home in /home/user/tools/jdk-25.0.5+8 /home/user/tools/jdk-21.0.13+9 /home/user/jdk/jdk-17.0.21+9; do
    if [ -x "$home/bin/javac" ]; then JAVAC_BIN="$home/bin/javac"; JAR_BIN="${JAR_BIN:-$home/bin/jar}"; break; fi
  done
fi
test -n "$JAVAC_BIN" && test -x "$JAVAC_BIN" || { echo "找不到 javac" >&2; exit 2; }
[ -n "$JAR_BIN" ] || JAR_BIN="$(dirname "$JAVAC_BIN")/jar"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
M2_REPO="${XRS_M2_REPO:-$HOME/.m2/repository}"
M2_CP="$(find "$M2_REPO" -name '*.jar' ! -name '*-sources.jar' ! -name '*-javadoc.jar' 2>/dev/null | paste -sd: - || true)"
PAPER_LIBS_CP=""
if [ -n "${XRS_PAPER_LIBS_DIR:-}" ] && [ -d "$XRS_PAPER_LIBS_DIR" ]; then
  PAPER_LIBS_CP="$(find "$XRS_PAPER_LIBS_DIR" -name '*.jar' ! -name '*-sources.jar' ! -name '*-javadoc.jar' 2>/dev/null | paste -sd: - || true)"
fi
CP="$PAPER_API_JAR:$XRWARP_JAR:$VAULT_JAR${PAPER_LIBS_CP:+:$PAPER_LIBS_CP}${M2_CP:+:$M2_CP}"
"$JAVAC_BIN" -encoding UTF-8 -cp "$CP" -d "$TMP/classes" \
  "$SRC_DIR/src/vaultmatrix/VaultMatrixProviderPlugin.java"
cp "$SRC_DIR/plugin.yml" "$TMP/classes/plugin.yml"
"$JAR_BIN" cf "$OUT" -C "$TMP/classes" .
echo "已从源码编译第三方 Vault 测试提供者：$OUT"
