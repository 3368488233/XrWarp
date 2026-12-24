#!/usr/bin/env bash
# 真实领地插件查询矩阵（Paper 26.4-71 + MatrixGrant 测试插件）：
#   按 provider 逐一启动独立服务端，断言真实插件加载、provider 可用、领地覆盖全部落点时
#   /xrwarp rtp 被拒绝且坐标不变、删除领地后 /xrwarp rtp 成功并改变落点。
#   默认覆盖 worldguard / towny / griefprevention / residence / redprotect 五个可公开发布下载的插件；
#   Lands 9.3.0 为付费授权插件，设置 XRS_LANDS_JAR 指向已授权 JAR（或本地缓存存在）时自动加入矩阵。
#   任一步失败退出非 0（阻断发布）。可用 XRS_CLAIM_PROVIDERS 指定逗号/空格分隔子集。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
STAMP="$(date +%Y%m%d-%H%M%S)"
LOG_ROOT="${XRS_CLAIM_MATRIX_LOG_DIR:-$ROOT/verification/logs/ci-claim-matrix-${STAMP}}"
mkdir -p "$LOG_ROOT"
SUMMARY="$LOG_ROOT/summary.txt"
: > "$SUMMARY"

JAR="${XRS_XRWARP_JAR:-$(find "$ROOT/target" -maxdepth 1 -name 'XrWarp-*.jar' 2>/dev/null | head -1 || true)}"
[ -f "$JAR" ] || { echo "缺少 XrWarp JAR（先构建 target/XrWarp-*.jar）" >&2; exit 2; }
NODE_BIN="${XRS_NODE_BIN:-$(command -v node 2>/dev/null || true)}"
if [ -z "$NODE_BIN" ]; then
  for candidate in /home/user/tools/node-v26.13.1/bin/node /home/user/tools/node/bin/node; do
    [ -x "$candidate" ] && NODE_BIN="$candidate" && break
  done
fi
[ -n "$NODE_BIN" ] && [ -x "$NODE_BIN" ] || { echo "找不到 node" >&2; exit 2; }
NODE_MODULES="${XRS_BOT_MODULES:-/home/user/tools/bot/node_modules}"
[ -d "$NODE_MODULES/mineflayer" ] || { echo "缺少 mineflayer：$NODE_MODULES" >&2; exit 2; }
JAVA_BIN="${XRS_JAVA_BIN:-}"
if [ -z "$JAVA_BIN" ]; then
  for candidate in /home/user/tools/jdk-25.0.5+8/bin/java "$(command -v java 2>/dev/null || true)"; do
    [ -n "$candidate" ] && [ -x "$candidate" ] && JAVA_BIN="$candidate" && break
  done
fi
[ -n "$JAVA_BIN" ] && [ -x "$JAVA_BIN" ] || { echo "找不到 Java 25" >&2; exit 2; }

# 与无头服务端矩阵一致：校验并叠加固定 26.3/26.4 协议数据与机器人适配层。
(cd "$ROOT" && sha256sum -c verification/mcdata/SHA256SUMS >/dev/null) || {
  echo "Minecraft 协议数据包 SHA-256 校验失败" >&2; exit 2;
}
tar -xzf "$ROOT/verification/mcdata/minecraft-data-pc-26.3-26.4.tar.gz" -C "$NODE_MODULES/minecraft-data"
tar -xzf "$ROOT/verification/mcdata/bot-protocol-26.3-26.4-overlay.tar.gz" -C "$NODE_MODULES"
"$NODE_BIN" -e 'const p=process.argv[1]; const mc=require(p+"/minecraft-data"); if(!mc("26.4")||!mc("26.3")) process.exit(3)' "$NODE_MODULES" \
  || { echo "机器人固定协议数据预检失败" >&2; exit 2; }

CACHE_DIR="${XRS_CLAIM_CACHE:-${TMPDIR:-/tmp}/xrwarp-claim-cache}"
mkdir -p "$CACHE_DIR"
WORK="$(mktemp -d "${TMPDIR:-/tmp}/xrwarp-claim-matrix.XXXXXX")"
SERVER_PID=""
BOT_PID=""
CONSOLE_FD=""
cleanup() {
  if [ -n "$BOT_PID" ] && kill -0 "$BOT_PID" 2>/dev/null; then kill "$BOT_PID" 2>/dev/null || true; fi
  if [ -n "$SERVER_PID" ] && kill -0 "$SERVER_PID" 2>/dev/null; then kill "$SERVER_PID" 2>/dev/null || true; fi
  if [ -n "$CONSOLE_FD" ]; then exec 3>&- 2>/dev/null || true; fi
  rm -rf "$WORK"
}
trap cleanup EXIT

sha256_of() { sha256sum "$1" | awk '{print $1}'; }
sha512_of() { sha512sum "$1" | awk '{print $1}'; }
fetch_sha256() {
  local name="$1" url="$2" expected="$3" dest="$4"
  if [ -f "$dest" ] && [ "$(sha256_of "$dest")" = "$expected" ]; then echo "复用已校验：${name}"; return 0; fi
  rm -f "$dest" "$dest.tmp"
  echo "下载固定版本：${name} ${url}"
  curl -fsSL --retry 3 --retry-delay 2 -o "$dest.tmp" "$url"
  local got; got="$(sha256_of "$dest.tmp")"
  if [ "$got" != "$expected" ]; then echo "SHA-256 校验失败：${name} 期望 ${expected} 实际 ${got}" >&2; rm -f "$dest.tmp"; exit 1; fi
  mv "$dest.tmp" "$dest"
  echo "SHA-256 校验通过：${name}"
}
fetch_sha512() {
  local name="$1" url="$2" expected="$3" dest="$4"
  if [ -f "$dest" ] && [ "$(sha512_of "$dest")" = "$expected" ]; then echo "复用已校验：${name}"; return 0; fi
  rm -f "$dest" "$dest.tmp"
  echo "下载固定版本：${name} ${url}"
  curl -fsSL --retry 3 --retry-delay 2 -o "$dest.tmp" "$url"
  local got; got="$(sha512_of "$dest.tmp")"
  if [ "$got" != "$expected" ]; then echo "SHA-512 校验失败：${name} 期望 ${expected} 实际 ${got}" >&2; rm -f "$dest.tmp"; exit 1; fi
  mv "$dest.tmp" "$dest"
  echo "SHA-512 校验通过：${name}"
}

PAPER_SHA="78efd34434bddbce82c796b2a5829ecebe1a7ef96260ecb66d380e0da5c69ddd"
PAPER_URL="https://fill-data.papermc.io/v1/objects/${PAPER_SHA}/paper-26.4-71.jar"
PAPER_JAR="$CACHE_DIR/paper-26.4-71.jar"
fetch_sha256 "Paper 26.4-71" "$PAPER_URL" "$PAPER_SHA" "$PAPER_JAR"

download_worldguard() {
  WG_URL="https://cdn.modrinth.com/data/DKY9btbd/versions/dsmlZDF4/worldguard-bukkit-7.0.22.jar"
  WG_SHA512="958173e572baccbad007232b9894ef91a2e18c4c3a7703ec690e1d8e7be973c76be5c4f9022455536cc3e7fff92e4a70b9cbcaefb00eebe46b4559e989d429ca"
  WE_URL="https://cdn.modrinth.com/data/1u6JkXh5/versions/zKJ4fmA9/worldedit-bukkit-7.4.7-beta-01.jar"
  WE_SHA512="396ec07991e948eac2f49408640a7bc58a77e54ba2edd5321995623398b155f7ff7db8f012a576e720a3de384d2f97f7d83a940f4d40ae7251012735de6647e1"
  WG_JAR="$CACHE_DIR/worldguard-bukkit-7.0.22.jar"
  WE_JAR="$CACHE_DIR/worldedit-bukkit-7.4.7-beta-01.jar"
  fetch_sha512 "WorldGuard 7.0.22" "$WG_URL" "$WG_SHA512" "$WG_JAR"
  fetch_sha512 "WorldEdit 7.4.7-beta-01" "$WE_URL" "$WE_SHA512" "$WE_JAR"
}
download_towny() {
  TOWNY_URL="https://cdn.modrinth.com/data/Vs77PB2W/versions/pra46LOM/Towny-0.103.2.0.jar"
  TOWNY_SHA512="68afbe2c19a611d2366705959e9d32df0a5f88e656d1e8c8334c166ada36d6ffa500db00fe3990ac4e5483786aafb20c686d5daadc55afae0b79dddeb0139c2f"
  TOWNY_JAR="$CACHE_DIR/Towny-0.103.2.0.jar"
  fetch_sha512 "Towny 0.103.2.0" "$TOWNY_URL" "$TOWNY_SHA512" "$TOWNY_JAR"
}
download_griefprevention() {
  GP_URL="https://cdn.modrinth.com/data/O4o4mKaq/versions/MtwPHMAS/GriefPrevention.jar"
  GP_SHA512="248edc681e94fe333aa4262b4e8858e9e8f79e7e4872a76348ff6df213cc56e6069eea9916c5c4e6476b1513575f0d45db76c91526f5dc032e02b8806341b9e9"
  GP_JAR="$CACHE_DIR/GriefPrevention-16.18.8.jar"
  fetch_sha512 "GriefPrevention 16.18.8" "$GP_URL" "$GP_SHA512" "$GP_JAR"
}
download_residence() {
  RES_URL="https://zrips.net/Residence/download.php?file=Residence6.0.4.2.jar"
  RES_SHA256="e650955915d334914055cec5acc217c7cadcf5e561ad2e033dc3118dac261f3c"
  CMILIB_URL="https://www.zrips.net/CMILib/CMILib1.6.1.5.jar"
  CMILIB_SHA256="968e04de4db843f58f612aa0b33718cf5b9fd3969b87a744ef562a99d18dd1a0"
  RES_JAR="$CACHE_DIR/Residence-6.0.4.2.jar"
  CMILIB_JAR="$CACHE_DIR/CMILib1.6.1.5.jar"
  fetch_sha256 "Residence 6.0.4.2" "$RES_URL" "$RES_SHA256" "$RES_JAR"
  fetch_sha256 "CMILib 1.6.1.5" "$CMILIB_URL" "$CMILIB_SHA256" "$CMILIB_JAR"
}
download_redprotect() {
  RP_URL="https://github.com/FabioZumbi12/RedProtect/releases/download/v8.1.4/RedProtect-8.1.4-b11-release.jar"
  RP_SHA256="ef143cafca8c050154aa8a0d68f821a00d32cf6152f898089583a81534a16bd0"
  RP_JAR="$CACHE_DIR/RedProtect-8.1.4.jar"
  fetch_sha256 "RedProtect 8.1.4" "$RP_URL" "$RP_SHA256" "$RP_JAR"
}
resolve_lands() {
  LANDS_JAR="${XRS_LANDS_JAR:-}"
  if [ -z "$LANDS_JAR" ] && [ -f "$CACHE_DIR/Lands-9.3.0.jar" ]; then
    LANDS_JAR="$CACHE_DIR/Lands-9.3.0.jar"
  fi
  if [ -z "$LANDS_JAR" ] && [ -f "/home/user/tools/server26/plugins/Lands-9.3.0.jar" ]; then
    LANDS_JAR="/home/user/tools/server26/plugins/Lands-9.3.0.jar"
  fi
  if [ -z "$LANDS_JAR" ] || [ ! -f "$LANDS_JAR" ]; then
    return 1
  fi
  local expected="bde7ee1922d777a79777fd44d4444743c0284d84519c5dfd276158d2dd39fd8a1eb081d1cbcc7dcf0d7c49ac655e353bdb769190cdda790acaec7a9751f4684a"
  local got; got="$(sha512_of "$LANDS_JAR")"
  if [ "$got" != "$expected" ]; then
    echo "Lands 9.3.0 JAR SHA-512 校验失败：${LANDS_JAR} 期望 ${expected} 实际 ${got}" >&2
    exit 1
  fi
  echo "Lands 9.3.0 使用已授权本地 JAR 并校验通过：${LANDS_JAR}"
}

free_port() {
  python3 - <<'PY'
import socket
s=socket.socket(); s.bind(('127.0.0.1',0)); print(s.getsockname()[1]); s.close()
PY
}
wait_file_grep() {
  local file="$1" pattern="$2" timeout="$3" fixed="${4:-0}"
  local end=$(( $(date +%s) + timeout ))
  while [ "$(date +%s)" -lt "$end" ]; do
    if [ -f "$file" ]; then
      if [ "$fixed" = "1" ]; then grep -Fq "$pattern" "$file" && return 0
      else grep -Eq "$pattern" "$file" && return 0; fi
    fi
    sleep 0.4
  done
  return 1
}
wait_file_grep_count() {
  local file="$1" pattern="$2" min="$3" timeout="$4"
  local end=$(( $(date +%s) + timeout ))
  while [ "$(date +%s)" -lt "$end" ]; do
    if [ -f "$file" ] && [ "$(grep -Fc "$pattern" "$file" 2>/dev/null || true)" -ge "$min" ]; then return 0; fi
    sleep 0.4
  done
  return 1
}

PAPER_API_EXTRACT="$WORK/paper-api-real.jar"
API_ENTRY="$(unzip -Z1 "$PAPER_JAR" | grep -E '^META-INF/libraries/io/papermc/paper/paper-api/[^/]+/paper-api-[^/]+\.jar$' | head -1)"
unzip -p "$PAPER_JAR" "$API_ENTRY" > "$PAPER_API_EXTRACT"
PAPER_LIBS_EXTRACT="$WORK/paper-libs"
mkdir -p "$PAPER_LIBS_EXTRACT"
unzip -q -o "$PAPER_JAR" 'META-INF/libraries/*' -d "$PAPER_LIBS_EXTRACT" || true
MATRIX_PLUGIN_JAR="$WORK/MatrixGrant-built.jar"
JAVAC_BIN="${XRS_JAVAC:-}"
if [ -z "$JAVAC_BIN" ]; then
  for candidate in /home/user/tools/jdk-25.0.5+8/bin/javac "$(dirname "$JAVA_BIN")/javac"; do
    [ -x "$candidate" ] && JAVAC_BIN="$candidate" && break
  done
fi
[ -n "$JAVAC_BIN" ] && [ -x "$JAVAC_BIN" ] || { echo "找不到 Java 25 javac（Paper 26.4 API 需 class 69）" >&2; exit 2; }
XRS_JAVAC="$JAVAC_BIN" XRS_JAR="$(dirname "$JAVAC_BIN")/jar" \
  XRS_PAPER_API_JAR="$PAPER_API_EXTRACT" XRS_PAPER_LIBS_DIR="$PAPER_LIBS_EXTRACT/META-INF/libraries" XRS_XRWARP_JAR="$JAR" \
  bash "$ROOT/verification/build-matrix-plugin.sh" "$MATRIX_PLUGIN_JAR" >/dev/null

providers_raw="${XRS_CLAIM_PROVIDERS:-all}"
if [ "$providers_raw" = "all" ]; then
  providers="worldguard towny griefprevention residence redprotect lands"
else
  providers="$(echo "$providers_raw" | tr ',' ' ')"
fi
[ -n "$providers" ] || { echo "XRS_CLAIM_PROVIDERS 不能为空" >&2; exit 2; }

archive_provider_logs() {
  local provider="$1" server="$2" dest="$LOG_ROOT/$provider"
  mkdir -p "$dest"
  cp "$server/server-console.log" "$dest/" 2>/dev/null || true
  cp "$server/bot.log" "$dest/" 2>/dev/null || true
  cp "$server/plugins/MatrixGrant/events.log" "$dest/" 2>/dev/null || true
  cp "$server/plugins/XrWarp/paid-rtp-journal.tsv" "$dest/" 2>/dev/null || true
}

EXECUTED_PROVIDERS=""
SKIPPED_PROVIDERS=""

run_provider() {
  local provider="$1"
  local created_id="TestClaim"
  local plugin_display plugin_name
  local extra_jars=()
  case "$provider" in
    worldguard) plugin_display="WorldGuard"; plugin_name="WorldGuard"; created_id="xrwarp_claim_zone"; download_worldguard; extra_jars=("$WG_JAR:WorldGuard.jar" "$WE_JAR:WorldEdit.jar");;
    towny) plugin_display="Towny"; plugin_name="Towny"; created_id="TestTown"; download_towny; extra_jars=("$TOWNY_JAR:Towny.jar");;
    griefprevention) plugin_display="GriefPrevention"; plugin_name="GriefPrevention"; created_id="TestClaim"; download_griefprevention; extra_jars=("$GP_JAR:GriefPrevention.jar");;
    residence) plugin_display="Residence"; plugin_name="Residence"; created_id="ResBig"; download_residence; extra_jars=("$RES_JAR:Residence.jar" "$CMILIB_JAR:CMILib.jar");;
    redprotect) plugin_display="RedProtect"; plugin_name="RedProtect"; created_id="RPRegionBig"; download_redprotect; extra_jars=("$RP_JAR:RedProtect.jar");;
    lands)
      plugin_display="Lands"; plugin_name="Lands"; created_id="TestLand"
      if ! resolve_lands; then
        if [ "${XRS_REQUIRE_LANDS:-0}" = "1" ]; then
          echo "[claim:lands] FAIL 私有门禁要求 Lands 授权 JAR，但未找到/校验失败（设置 XRS_LANDS_JAR）" | tee -a "$SUMMARY" >&2
          return 1
        fi
        echo "[claim:lands] SKIP 需用户授权 JAR（设置 XRS_LANDS_JAR 或以已授权本地 JAR 运行；公开 CI 不覆盖）" | tee -a "$SUMMARY"
        echo "SKIP provider=lands reason=licensed_jar_unavailable" >> "$LOG_ROOT/skipped.txt"
        SKIPPED_PROVIDERS="${SKIPPED_PROVIDERS:+$SKIPPED_PROVIDERS }lands"
        return 0
      fi
      extra_jars=("$LANDS_JAR:Lands.jar");;
    *) echo "[claim] FAIL 未知 provider：$provider" | tee -a "$SUMMARY"; exit 2;;
  esac

  local PORT RCON_PORT RCON_PW PLAYER="ClaimBot"
  PORT="$(free_port)"; RCON_PORT="$(free_port)"; RCON_PW="xrwarp_claim_rcon_${RANDOM}"
  local SERVER="$WORK/server-$provider"
  mkdir -p "$SERVER/plugins/XrWarp" "$SERVER/plugins/MatrixGrant"
  if [ -n "${XRS_CLAIM_LIBRARIES_SEED:-}" ] && [ -d "$XRS_CLAIM_LIBRARIES_SEED" ]; then
    mkdir -p "$SERVER/libraries"
    cp -a "$XRS_CLAIM_LIBRARIES_SEED/." "$SERVER/libraries/"
  fi
  cp "$JAR" "$SERVER/plugins/XrWarp.jar"
  cp "$MATRIX_PLUGIN_JAR" "$SERVER/plugins/MatrixGrant.jar"
  for pair in "${extra_jars[@]}"; do
    local src="${pair%%:*}" dst="${pair##*:}"
    cp "$src" "$SERVER/plugins/$dst"
  done
  cp "$PAPER_JAR" "$SERVER/paper.jar"
  if [ -f "$CACHE_DIR/mojang_26.4.jar" ] && [ "$(sha256_of "$CACHE_DIR/mojang_26.4.jar")" = "1b7108022d738aa558ae4834cc361f9fc0082f63b9d4962f21b191866e62465d" ]; then
    mkdir -p "$SERVER/cache"
    cp "$CACHE_DIR/mojang_26.4.jar" "$SERVER/cache/mojang_26.4.jar"
  fi
  cp "$ROOT/src/main/resources/messages.yml" "$SERVER/plugins/XrWarp/messages.yml"

  python3 - "$ROOT/src/main/resources/config.yml" "$ROOT/src/main/resources/worlds.yml" \
    "$SERVER/plugins/XrWarp/config.yml" "$SERVER/plugins/XrWarp/worlds.yml" <<'PY'
import re, sys
cfg_src, worlds_src, cfg_dst, worlds_dst = sys.argv[1:]
text = open(cfg_src, encoding='utf-8').read()
def change(pattern, repl, name, count=1):
    global text
    text, n = re.subn(pattern, repl, text, count=count, flags=re.M)
    if n == 0:
        raise SystemExit(f'配置模板未匹配：{name}')
change(r'^(\s*auto-server:\s*)true$', r'\g<1>false', 'auto-server')
change(r'^(\s*position:\s*)actionbar$', r'\g<1>chat', 'position')
change(r'^(\s*join:\s*)true$', r'\g<1>false', 'modules.join')
change(r'^(\s*cooldown-seconds:\s*)30$', r'\g<1>0', 'rtp.cooldown-seconds')
change(r'^(\s*combat-tag-seconds:\s*)15$', r'\g<1>0', 'rtp.combat-tag-seconds')
text, n = re.subn(r'(^  pool:\n(?:.*\n)*?^    enabled:\s*)true', r'\g<1>false', text, count=1, flags=re.M)
if n == 0: raise SystemExit('rtp.pool 配置模板未匹配')
text, n = re.subn(r'(^  animation:\n(?:.*\n)*?^    enabled:\s*)true', r'\g<1>false', text, count=1, flags=re.M)
if n == 0: raise SystemExit('rtp.animation 配置模板未匹配')
for key, val in [('max-candidates', 8), ('max-concurrent-searches', 2),
                 ('max-chunk-loads', 8), ('columns-per-chunk', 1),
                 ('max-global-chunk-loads', 8), ('search-timeout-seconds', 20),
                 ('min-y', -64), ('max-y', 100)]:
    change(r'^(  ' + re.escape(key) + r':\s*)[^\n#]*', lambda m, v=val: m.group(1) + str(v), 'search.' + key)
change(r'^(\s*require-provider:\s*)false$', r'\g<1>false', 'claims.require-provider')
open(cfg_dst, 'w', encoding='utf-8').write(text)

w = open(worlds_src, encoding='utf-8').read()
def wkey(key, value):
    global w
    w, n = re.subn(r'^(\s*' + re.escape(key) + r':\s*)[^\n#]*', lambda m: m.group(1) + str(value), w, flags=re.M)
    if n == 0: raise SystemExit(f'worlds.yml 键未找到：{key}')
# 15x15 区域完全位于出生点所在区块 (-1,-1) 内，单区块领地即可覆盖全部 RTP 搜索范围。
for prefix in ('rtp-', 'first-entry-'):
    for axis, val in [('min-x', -8), ('max-x', 8), ('min-z', -8), ('max-z', 8), ('min-y', -64), ('max-y', 100)]:
        wkey(prefix + axis, val)
wkey('rtp-animation', 'false')
wkey('rtp-cost', '0')
wkey('first-entry-enabled', 'false')
open(worlds_dst, 'w', encoding='utf-8').write(w)
PY
  cat > "$SERVER/server.properties" <<PROPS
server-port=${PORT}
online-mode=false
white-list=false
enforce-whitelist=false
enforce-secure-profile=false
enable-rcon=true
rcon.port=${RCON_PORT}
rcon.password=${RCON_PW}
max-players=10
spawn-protection=0
allow-nether=false
allow-flight=true
gamemode=survival
difficulty=peaceful
pause-when-empty-seconds=0
level-name=world
level-type=minecraft\\:flat
generate-structures=false
view-distance=3
simulation-distance=3
motd=XrWarp Claim Matrix ${provider}
PROPS
  printf 'eula=true\n' > "$SERVER/eula.txt"
  local SERVER_LOG="$SERVER/server-console.log" BOT_LOG="$SERVER/bot.log"
  local CMD_FILE="$SERVER/bot-commands.txt" STOP_FILE="$SERVER/bot-stop.txt"
  : > "$CMD_FILE"

  echo "== [claim:${provider}] 启动真实 Paper 26.4 + ${plugin_display} 矩阵 ==" | tee -a "$SUMMARY"
  mkfifo "$SERVER/console.in"
  exec 3<>"$SERVER/console.in"
  CONSOLE_FD=3
  (cd "$SERVER" && exec "$JAVA_BIN" -Xms512M -Xmx2G -jar paper.jar --nogui < "$SERVER/console.in" > "$SERVER_LOG" 2>&1) &
  SERVER_PID=$!
  if ! wait_file_grep "$SERVER_LOG" 'Done \(' 180 0; then
    echo "[claim:${provider}] FAIL 服务端 180 秒内未完成启动" | tee -a "$SUMMARY"
    tail -80 "$SERVER_LOG" >&2 || true; archive_provider_logs "$provider" "$SERVER"; exit 1
  fi
  if ! wait_file_grep "$SERVER_LOG" "Loading server plugin ${plugin_display}" 30 1; then
    echo "[claim:${provider}] FAIL 真实 ${plugin_display} 插件未加载" | tee -a "$SUMMARY"
    tail -80 "$SERVER_LOG" >&2 || true; archive_provider_logs "$provider" "$SERVER"; exit 1
  fi
  if ! wait_file_grep "$SERVER_LOG" 'Enabling XrWarp' 30 1; then
    echo "[claim:${provider}] FAIL XrWarp 未加载" | tee -a "$SUMMARY"; tail -80 "$SERVER_LOG" >&2 || true; archive_provider_logs "$provider" "$SERVER"; exit 1
  fi
  if grep -Eq 'Error occurred while enabling XrWarp|Could not load .*XrWarp|Exception.*XrWarp' "$SERVER_LOG"; then
    echo "[claim:${provider}] FAIL XrWarp 启用日志存在异常" | tee -a "$SUMMARY"
    grep -E 'Error occurred while enabling XrWarp|Could not load .*XrWarp|Exception.*XrWarp' "$SERVER_LOG" >&2 || true; archive_provider_logs "$provider" "$SERVER"; exit 1
  fi
  echo "[claim:${provider}] PASS 真实 Paper 26.4 + ${plugin_display} + XrWarp 插件加载" | tee -a "$SUMMARY"

  "$NODE_BIN" "$ROOT/verification/matrix-smoke-bot.js" "$PORT" "$PLAYER" "26.4" "$BOT_LOG" "$CMD_FILE" "$STOP_FILE" "$NODE_MODULES" > "$SERVER/bot-stdout.log" 2>&1 &
  BOT_PID=$!
  if ! wait_file_grep "$BOT_LOG" ' READY$' 60 0 || ! wait_file_grep "$SERVER_LOG" "${PLAYER} joined the game" 30 1; then
    echo "[claim:${provider}] FAIL 机器人未进服" | tee -a "$SUMMARY"; tail -40 "$BOT_LOG" >&2 || true; archive_provider_logs "$provider" "$SERVER"; exit 1
  fi
  python3 "$ROOT/verification/matrix-rcon.py" "$RCON_PORT" "$RCON_PW" "op ${PLAYER}" >/dev/null 2>&1 || true
  python3 "$ROOT/verification/matrix-rcon.py" "$RCON_PORT" "$RCON_PW" "tp ${PLAYER} -8 -60 -8" >/dev/null 2>&1 || true
  sleep 1
  echo "[claim:${provider}] PASS 机器人进服并定位到测试区块 ${PLAYER} (-8,-60,-8)" | tee -a "$SUMMARY"

  local PROVIDERS_OUT
  PROVIDERS_OUT="$(python3 "$ROOT/verification/matrix-rcon.py" "$RCON_PORT" "$RCON_PW" "xrwarpadmin providers" 2>&1 || true)"
  if ! grep -Eq "(^|[[:space:]])${provider}[[:space:]]+可用=true" <<<"$PROVIDERS_OUT"; then
    echo "[claim:${provider}] FAIL xrwarpadmin providers 未识别 ${provider} 可用" | tee -a "$SUMMARY"
    echo "$PROVIDERS_OUT" >&2; archive_provider_logs "$provider" "$SERVER"; exit 1
  fi
  echo "[claim:${provider}] PASS 真实 ${plugin_display} provider 可用：$(echo "$PROVIDERS_OUT" | tr '\n' ' ')" | tee -a "$SUMMARY"

  local EVENTS="$SERVER/plugins/MatrixGrant/events.log"
  pos_now() { [ -f "$EVENTS" ] && grep -F "POSITION ${PLAYER} " "$EVENTS" | tail -1 | awk '{print $3" "$4" "$5}' || true; }

  if [ "$provider" = "griefprevention" ]; then
    local GP_ADJ
    GP_ADJ="$(python3 "$ROOT/verification/matrix-rcon.py" "$RCON_PORT" "$RCON_PW" "adjustbonusclaimblocks ${PLAYER} 500000" "give ${PLAYER} minecraft:golden_shovel 1" 2>&1 || true)"
    echo "[claim:griefprevention] adjustbonusclaimblocks+golden_shovel: $(echo "$GP_ADJ" | tr '\n' ' ')" | tee -a "$SUMMARY"
  fi
  if [ "$provider" = "worldguard" ]; then
    printf 'CREATE|world|xrwarp_claim_zone|-40|-64|-40|40|100|40\n' > "$SERVER/plugins/MatrixGrant/region.txt"
    if ! wait_file_grep "$SERVER_LOG" 'REGION_CREATED world xrwarp_claim_zone' 20 1; then
      echo "[claim:${provider}] FAIL 无法在真实 WorldGuard 创建区域" | tee -a "$SUMMARY"
      tail -60 "$SERVER_LOG" >&2 || true; archive_provider_logs "$provider" "$SERVER"; exit 1
    fi
  else
    printf 'CREATE|%s|world|%s|%s\n' "$provider" "$created_id" "$PLAYER" > "$SERVER/plugins/MatrixGrant/claim.txt"
    if ! wait_file_grep "$SERVER_LOG" "CLAIM_CREATED ${provider} ${created_id}" 25 1; then
      echo "[claim:${provider}] FAIL 无法创建真实 ${plugin_display} 领地" | tee -a "$SUMMARY"
      tail -80 "$SERVER_LOG" >&2 || true; archive_provider_logs "$provider" "$SERVER"; exit 1
    fi
  fi
  sleep 2
  local BEFORE_BLOCK
  BEFORE_BLOCK="$(pos_now)"
  [ -n "$BEFORE_BLOCK" ] || { echo "[claim:${provider}] FAIL 未记录玩家位置" | tee -a "$SUMMARY"; archive_provider_logs "$provider" "$SERVER"; exit 1; }
  echo "[claim:${provider}] PASS 真实 ${plugin_display} 领地已创建（${created_id}）" | tee -a "$SUMMARY"

  printf '/xrwarp rtp\n' >> "$CMD_FILE"
  if ! wait_file_grep "$BOT_LOG" '未找到安全落点' 45 1; then
    echo "[claim:${provider}] FAIL 领地覆盖全部落点时 RTP 未被 ${plugin_display} 查询拒绝" | tee -a "$SUMMARY"
    grep -E 'MSG ' "$BOT_LOG" | tail -20 >&2 || true; tail -60 "$SERVER_LOG" >&2 || true; archive_provider_logs "$provider" "$SERVER"; exit 1
  fi
  sleep 1
  local AFTER_BLOCK
  AFTER_BLOCK="$(pos_now)"
  if [ "$BEFORE_BLOCK" != "$AFTER_BLOCK" ]; then
    echo "[claim:${provider}] FAIL 领地拒绝时玩家坐标发生变化 before=[$BEFORE_BLOCK] after=[$AFTER_BLOCK]" | tee -a "$SUMMARY"
    archive_provider_logs "$provider" "$SERVER"; exit 1
  fi
  echo "[claim:${provider}] PASS 领地覆盖时 /xrwarp rtp 被真实 ${plugin_display} 拒绝且未传送（坐标 ${BEFORE_BLOCK}）" | tee -a "$SUMMARY"

  if [ "$provider" = "worldguard" ]; then
    printf 'REMOVE|world|xrwarp_claim_zone\n' > "$SERVER/plugins/MatrixGrant/region.txt"
    if ! wait_file_grep "$SERVER_LOG" 'REGION_REMOVED world xrwarp_claim_zone' 20 1; then
      echo "[claim:${provider}] FAIL 无法删除真实 WorldGuard 区域" | tee -a "$SUMMARY"
      tail -60 "$SERVER_LOG" >&2 || true; archive_provider_logs "$provider" "$SERVER"; exit 1
    fi
  else
    printf 'REMOVE|%s|world|%s|%s\n' "$provider" "$created_id" "$PLAYER" > "$SERVER/plugins/MatrixGrant/claim.txt"
    if ! wait_file_grep "$SERVER_LOG" "CLAIM_REMOVED ${provider} ${created_id}" 30 1; then
      echo "[claim:${provider}] FAIL 无法删除真实 ${plugin_display} 领地" | tee -a "$SUMMARY"
      tail -80 "$SERVER_LOG" >&2 || true; archive_provider_logs "$provider" "$SERVER"; exit 1
    fi
  fi
  sleep 2
  echo "[claim:${provider}] PASS 真实 ${plugin_display} 领地已删除" | tee -a "$SUMMARY"

  local START_COUNT
  START_COUNT="$(grep -Fc '已随机传送到' "$BOT_LOG" 2>/dev/null || true)"
  local ATTEMPT
  for ATTEMPT in 1 2 3 4 5; do
    printf '/xrwarp rtp\n' >> "$CMD_FILE"
    if wait_file_grep_count "$BOT_LOG" '已随机传送到' $((START_COUNT + 1)) 15; then break; fi
    sleep 1
  done
  if [ "$(grep -Fc '已随机传送到' "$BOT_LOG" 2>/dev/null || true)" -lt $((START_COUNT + 1)) ]; then
    echo "[claim:${provider}] FAIL 删除领地后 RTP 未成功（已重试 5 次）" | tee -a "$SUMMARY"
    grep -E 'MSG ' "$BOT_LOG" | tail -20 >&2 || true; tail -60 "$SERVER_LOG" >&2 || true; archive_provider_logs "$provider" "$SERVER"; exit 1
  fi
  sleep 1
  local AFTER_ALLOW
  AFTER_ALLOW="$(pos_now)"
  python3 - "$BEFORE_BLOCK" "$AFTER_ALLOW" <<'PY'
import math, sys
b=[float(x) for x in sys.argv[1].split()]
a=[float(x) for x in sys.argv[2].split()]
if math.dist(b,a) <= 1.0:
    raise SystemExit(f'删除领地后 RTP 坐标未变化：before={b} after={a}')
print(f'删除领地后 RTP 坐标变化距离={math.dist(b,a):.2f}')
PY
  echo "[claim:${provider}] PASS 删除领地后 /xrwarp rtp 正常传送并改变落点：before=[${BEFORE_BLOCK}] after=[${AFTER_ALLOW}]" | tee -a "$SUMMARY"

  touch "$STOP_FILE"
  sleep 1
  kill "$BOT_PID" 2>/dev/null || true
  wait "$BOT_PID" 2>/dev/null || true
  BOT_PID=""
  printf 'stop\n' >&3 || true
  exec 3>&-
  CONSOLE_FD=""
  local STOP_END=$(( $(date +%s) + 40 ))
  while kill -0 "$SERVER_PID" 2>/dev/null && [ "$(date +%s)" -lt "$STOP_END" ]; do sleep 0.5; done
  if kill -0 "$SERVER_PID" 2>/dev/null; then kill "$SERVER_PID" 2>/dev/null || true; fi
  wait "$SERVER_PID" 2>/dev/null || true
  SERVER_PID=""
  archive_provider_logs "$provider" "$SERVER"
  EXECUTED_PROVIDERS="${EXECUTED_PROVIDERS:+$EXECUTED_PROVIDERS }$provider"
}

for provider in $providers; do
  run_provider "$provider"
done
if [ -n "$SKIPPED_PROVIDERS" ]; then
  echo "真实领地插件查询矩阵完成：executed=${EXECUTED_PROVIDERS}；skipped=${SKIPPED_PROVIDERS}（reason=licensed_jar_unavailable，见 skipped.txt）；日志目录：$LOG_ROOT" | tee -a "$SUMMARY"
else
  echo "真实领地插件查询矩阵 PASS（providers=${EXECUTED_PROVIDERS}）；日志目录：$LOG_ROOT" | tee -a "$SUMMARY"
fi

# 默认全量入口同时执行真实第三方 Vault 提供者矩阵（EssentialsX + 独立 SPI 提供者），
# 使现有 CI/Release 的 claim-matrix 作业自动覆盖该类边界，不依赖额外 workflow。
if [ "${XRS_RUN_VAULT_MATRIX:-1}" = "1" ] && [ "$providers_raw" = "all" ]; then
  XRS_XRWARP_JAR="$JAR" XRS_NODE_BIN="$NODE_BIN" XRS_BOT_MODULES="$NODE_MODULES" \
    XRS_JAVA_BIN="$JAVA_BIN" XRS_CLAIM_CACHE="$CACHE_DIR" \
    XRS_VAULT_MATRIX_LOG_DIR="${XRS_VAULT_MATRIX_LOG_DIR:-$LOG_ROOT/vault-matrix}" \
    bash "$ROOT/verification/run-ci-vault-matrix.sh" 2>&1 | tee -a "$SUMMARY"
fi
