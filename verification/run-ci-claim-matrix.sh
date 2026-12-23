#!/usr/bin/env bash
# 真实领地插件（WorldGuard 7.0.22 + WorldEdit 7.4.7-beta-01）查询冒烟：
#   Paper 26.4-71 真实服务端 + MatrixGrant 反射创建/删除 WorldGuard 区域；
#   验证 xrwarpadmin providers 识别 worldguard 可用、区域存在时 /xrwarp rtp 被拒绝且不传送、
#   删除区域后 /xrwarp rtp 正常传送且坐标变化。任一步失败退出非 0（阻断发布）。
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

WG_URL="https://cdn.modrinth.com/data/DKY9btbd/versions/dsmlZDF4/worldguard-bukkit-7.0.22.jar"
WG_SHA512="958173e572baccbad007232b9894ef91a2e18c4c3a7703ec690e1d8e7be973c76be5c4f9022455536cc3e7fff92e4a70b9cbcaefb00eebe46b4559e989d429ca"
WE_URL="https://cdn.modrinth.com/data/1u6JkXh5/versions/zKJ4fmA9/worldedit-bukkit-7.4.7-beta-01.jar"
WE_SHA512="396ec07991e948eac2f49408640a7bc58a77e54ba2edd5321995623398b155f7ff7db8f012a576e720a3de384d2f97f7d83a940f4d40ae7251012735de6647e1"
WG_JAR="$CACHE_DIR/worldguard-bukkit-7.0.22.jar"
WE_JAR="$CACHE_DIR/worldedit-bukkit-7.4.7-beta-01.jar"
fetch_sha512 "WorldGuard 7.0.22" "$WG_URL" "$WG_SHA512" "$WG_JAR"
fetch_sha512 "WorldEdit 7.4.7-beta-01" "$WE_URL" "$WE_SHA512" "$WE_JAR"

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
XRS_PAPER_API_JAR="$PAPER_API_EXTRACT" XRS_PAPER_LIBS_DIR="$PAPER_LIBS_EXTRACT/META-INF/libraries" XRS_XRWARP_JAR="$JAR" \
  bash "$ROOT/verification/build-matrix-plugin.sh" "$MATRIX_PLUGIN_JAR" >/dev/null

PORT="$(free_port)"; RCON_PORT="$(free_port)"; RCON_PW="xrwarp_claim_rcon_${RANDOM}"
PLAYER="ClaimBot"
SERVER="$WORK/server"
mkdir -p "$SERVER/plugins/XrWarp" "$SERVER/plugins/MatrixGrant"
cp "$JAR" "$SERVER/plugins/XrWarp.jar"
cp "$MATRIX_PLUGIN_JAR" "$SERVER/plugins/MatrixGrant.jar"
cp "$WG_JAR" "$SERVER/plugins/WorldGuard.jar"
cp "$WE_JAR" "$SERVER/plugins/WorldEdit.jar"
cp "$PAPER_JAR" "$SERVER/paper.jar"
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
for prefix in ('rtp-', 'first-entry-'):
    for axis, val in [('min-x', -32), ('max-x', 32), ('min-z', -32), ('max-z', 32), ('min-y', -64), ('max-y', 100)]:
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
motd=XrWarp Claim Matrix
PROPS
printf 'eula=true\n' > "$SERVER/eula.txt"
SERVER_LOG="$SERVER/server-console.log"
BOT_LOG="$SERVER/bot.log"
CMD_FILE="$SERVER/bot-commands.txt"
STOP_FILE="$SERVER/bot-stop.txt"
: > "$CMD_FILE"

echo "== [claim] 启动真实 Paper 26.4 + WorldGuard 7.0.22 + WorldEdit 7.4.7-beta-01 ==" | tee -a "$SUMMARY"
mkfifo "$SERVER/console.in"
exec 3<>"$SERVER/console.in"
CONSOLE_FD=3
(cd "$SERVER" && exec "$JAVA_BIN" -Xms512M -Xmx2G -jar paper.jar --nogui < "$SERVER/console.in" > "$SERVER_LOG" 2>&1) &
SERVER_PID=$!
if ! wait_file_grep "$SERVER_LOG" 'Done \(' 180 0; then
  echo "[claim] FAIL 服务端 180 秒内未完成启动" | tee -a "$SUMMARY"
  tail -80 "$SERVER_LOG" >&2 || true; exit 1
fi
if ! wait_file_grep "$SERVER_LOG" 'Enabling XrWarp' 30 1; then
  echo "[claim] FAIL XrWarp 未加载" | tee -a "$SUMMARY"; tail -80 "$SERVER_LOG" >&2 || true; exit 1
fi
if grep -Eq 'Error occurred while enabling XrWarp|Could not load .*XrWarp|Exception.*XrWarp' "$SERVER_LOG"; then
  echo "[claim] FAIL XrWarp 启用日志存在异常" | tee -a "$SUMMARY"
  grep -E 'Error occurred while enabling XrWarp|Could not load .*XrWarp|Exception.*XrWarp' "$SERVER_LOG" >&2 || true; exit 1
fi
if ! grep -Fq 'Enabling WorldGuard' "$SERVER_LOG"; then
  echo "[claim] FAIL 真实 WorldGuard 插件未加载" | tee -a "$SUMMARY"; tail -60 "$SERVER_LOG" >&2 || true; exit 1
fi
echo "[claim] PASS 真实 Paper 26.4 + WorldGuard + XrWarp 插件加载" | tee -a "$SUMMARY"

"$NODE_BIN" "$ROOT/verification/matrix-smoke-bot.js" "$PORT" "$PLAYER" "26.4" "$BOT_LOG" "$CMD_FILE" "$STOP_FILE" "$NODE_MODULES" > "$SERVER/bot-stdout.log" 2>&1 &
BOT_PID=$!
if ! wait_file_grep "$BOT_LOG" ' READY$' 60 0 || ! wait_file_grep "$SERVER_LOG" "${PLAYER} joined the game" 30 1; then
  echo "[claim] FAIL 机器人未进服" | tee -a "$SUMMARY"; tail -40 "$BOT_LOG" >&2 || true; exit 1
fi
echo "[claim] PASS 机器人进服 ${PLAYER}" | tee -a "$SUMMARY"

PROVIDERS_OUT="$(python3 "$ROOT/verification/matrix-rcon.py" "$RCON_PORT" "$RCON_PW" "xrwarpadmin providers" 2>&1 || true)"
if ! grep -Fq "worldguard" <<<"$PROVIDERS_OUT" || ! grep -Fq "可用=true" <<<"$PROVIDERS_OUT"; then
  echo "[claim] FAIL xrwarpadmin providers 未识别 WorldGuard 可用" | tee -a "$SUMMARY"
  echo "$PROVIDERS_OUT" >&2; exit 1
fi
echo "[claim] PASS 真实 WorldGuard provider 可用：$(echo "$PROVIDERS_OUT" | tr '\n' ' ')" | tee -a "$SUMMARY"

EVENTS="$SERVER/plugins/MatrixGrant/events.log"
pos_now() { [ -f "$EVENTS" ] && grep -F "POSITION ${PLAYER} " "$EVENTS" | tail -1 | awk '{print $3" "$4" "$5}' || true; }
printf 'CREATE|world|xrwarp_claim_zone|-40|-64|-40|40|100|40\n' > "$SERVER/plugins/MatrixGrant/region.txt"
if ! wait_file_grep "$SERVER_LOG" 'REGION_CREATED world xrwarp_claim_zone' 15 1; then
  echo "[claim] FAIL 无法在真实 WorldGuard 创建区域" | tee -a "$SUMMARY"; tail -40 "$SERVER_LOG" >&2 || true; exit 1
fi
echo "[claim] PASS 真实 WorldGuard 区域已创建" | tee -a "$SUMMARY"
sleep 1
BEFORE_BLOCK="$(pos_now)"
printf '/xrwarp rtp\n' >> "$CMD_FILE"
if ! wait_file_grep "$BOT_LOG" '未找到安全落点' 45 1; then
  echo "[claim] FAIL 区域覆盖全部落点时 RTP 未被领地查询拒绝" | tee -a "$SUMMARY"
  grep -E 'MSG ' "$BOT_LOG" | tail -20 >&2 || true; tail -40 "$SERVER_LOG" >&2 || true; exit 1
fi
sleep 1
AFTER_BLOCK="$(pos_now)"
if [ "$BEFORE_BLOCK" != "$AFTER_BLOCK" ]; then
  echo "[claim] FAIL 区域拒绝时玩家坐标发生变化 before=[$BEFORE_BLOCK] after=[$AFTER_BLOCK]" | tee -a "$SUMMARY"
  exit 1
fi
echo "[claim] PASS 区域覆盖时 /xrwarp rtp 被真实 WorldGuard 拒绝且未传送（坐标 ${BEFORE_BLOCK}）" | tee -a "$SUMMARY"

printf 'REMOVE|world|xrwarp_claim_zone\n' > "$SERVER/plugins/MatrixGrant/region.txt"
if ! wait_file_grep "$SERVER_LOG" 'REGION_REMOVED world xrwarp_claim_zone' 15 1; then
  echo "[claim] FAIL 无法删除真实 WorldGuard 区域" | tee -a "$SUMMARY"; tail -40 "$SERVER_LOG" >&2 || true; exit 1
fi
echo "[claim] PASS 真实 WorldGuard 区域已删除" | tee -a "$SUMMARY"
START_COUNT="$(grep -Fc '已随机传送到' "$BOT_LOG" 2>/dev/null || true)"
printf '/xrwarp rtp\n' >> "$CMD_FILE"
if ! wait_file_grep_count "$BOT_LOG" '已随机传送到' $((START_COUNT + 1)) 60; then
  echo "[claim] FAIL 删除区域后 RTP 未成功" | tee -a "$SUMMARY"
  grep -E 'MSG ' "$BOT_LOG" | tail -20 >&2 || true; tail -40 "$SERVER_LOG" >&2 || true; exit 1
fi
sleep 1
AFTER_ALLOW="$(pos_now)"
python3 - "$BEFORE_BLOCK" "$AFTER_ALLOW" <<'PY'
import math, sys
b=[float(x) for x in sys.argv[1].split()]
a=[float(x) for x in sys.argv[2].split()]
if math.dist(b,a) <= 1.0:
    raise SystemExit(f'删除区域后 RTP 坐标未变化：before={b} after={a}')
print(f'删除区域后 RTP 坐标变化距离={math.dist(b,a):.2f}')
PY
echo "[claim] PASS 删除区域后 /xrwarp rtp 正常传送并改变落点：before=[${BEFORE_BLOCK}] after=[${AFTER_ALLOW}]" | tee -a "$SUMMARY"

touch "$STOP_FILE"
sleep 1
kill "$BOT_PID" 2>/dev/null || true
wait "$BOT_PID" 2>/dev/null || true
BOT_PID=""
printf 'stop\n' >&3 || true
exec 3>&-
CONSOLE_FD=""
STOP_END=$(( $(date +%s) + 40 ))
while kill -0 "$SERVER_PID" 2>/dev/null && [ "$(date +%s)" -lt "$STOP_END" ]; do sleep 0.5; done
if kill -0 "$SERVER_PID" 2>/dev/null; then kill "$SERVER_PID" 2>/dev/null || true; fi
wait "$SERVER_PID" 2>/dev/null || true
SERVER_PID=""
cp "$SERVER_LOG" "$BOT_LOG" "$LOG_ROOT/" 2>/dev/null || true
cp "$EVENTS" "$LOG_ROOT/" 2>/dev/null || true
cp "$SERVER/plugins/MatrixGrant/events.log" "$LOG_ROOT/" 2>/dev/null || true
echo "真实领地插件查询矩阵 PASS；日志目录：$LOG_ROOT" | tee -a "$SUMMARY"
