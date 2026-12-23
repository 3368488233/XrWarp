#!/usr/bin/env bash
# 用真实 Paper 26.x 服务端 JAR 内嵌的 paper-api 校验反射绑定点的公开方法签名。
# 用法：bash verification/verify-paper-api.sh /path/to/paper-26.4-71.jar
set -euo pipefail
SERVER_JAR="${1:-}"
if [ -z "$SERVER_JAR" ] || [ ! -f "$SERVER_JAR" ]; then
  echo "用法：bash verification/verify-paper-api.sh <真实 Paper 服务端 JAR>" >&2
  exit 2
fi
if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/javap" ]; then
  JAVAP="$JAVA_HOME/bin/javap"
elif command -v javap >/dev/null 2>&1; then
  JAVAP="$(command -v javap)"
else
  echo "找不到 javap（请设置 JAVA_HOME 指向 JDK 21+）" >&2
  exit 2
fi
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
API_ENTRY="$(unzip -Z1 "$SERVER_JAR" | grep -E '^META-INF/libraries/io/papermc/paper/paper-api/[^/]+/paper-api-[^/]+\.jar$' | head -1 || true)"
if [ -z "$API_ENTRY" ]; then
  echo "真实 Paper 服务端中未找到内嵌 paper-api JAR：$SERVER_JAR" >&2
  exit 1
fi
unzip -p "$SERVER_JAR" "$API_ENTRY" > "$TMP/paper-api.jar"
echo "使用内嵌 paper-api：$API_ENTRY"
check_class() {
  local cls="$1"; shift
  local out
  if ! out="$("$JAVAP" -classpath "$TMP/paper-api.jar" -public "$cls" 2>&1)"; then
    echo "失败：真实 paper-api 中不存在 ${cls}" >&2
    echo "$out" >&2
    exit 1
  fi
  local sig
  for sig in "$@"; do
    if ! grep -Fq "$sig" <<<"$out"; then
      echo "签名断言失败：${cls} 缺少 ${sig}" >&2
      echo "$out" >&2
      exit 1
    fi
  done
  echo "PASS ${cls}"
}
check_class io.papermc.paper.event.player.AsyncPlayerSpawnLocationEvent \
  "public io.papermc.paper.event.player.AsyncPlayerSpawnLocationEvent(io.papermc.paper.connection.PlayerConfigurationConnection, org.bukkit.Location, boolean);" \
  "public io.papermc.paper.connection.PlayerConfigurationConnection getConnection();" \
  "public org.bukkit.Location getSpawnLocation();" \
  "public void setSpawnLocation(org.bukkit.Location);" \
  "public boolean isNewPlayer();"
check_class io.papermc.paper.connection.PlayerConfigurationConnection \
  "public abstract net.kyori.adventure.audience.Audience getAudience();" \
  "public abstract com.destroystokyo.paper.profile.PlayerProfile getProfile();"
check_class com.destroystokyo.paper.profile.PlayerProfile \
  "public abstract java.lang.String getName();" \
  "public abstract java.util.UUID getId();"
echo "Paper 26.x 真实 API 签名断言通过"
