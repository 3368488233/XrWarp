#!/usr/bin/env bash
# CI/无头环境真实服务端矩阵：官方固定校验和 Paper 26.4-71 + Folia 26.3-31。
# 每个服务端执行：插件加载、真实 Paper API 签名校验、OP 无权限拒绝、控制台/RCON 命令、
# 首次进服落点、/xrwarp RTP 落点坐标变化、显式授权后 /xrwarp send 跨服提交。
# 失败时显式分类：机器人协议解析/环境异常返回 75（由 CI 有限重试，最多 2 次尝试）；
# 插件断言或真实功能失败返回 1（永不重试，最终仍阻断发布）。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
VERSION="$(python3 -c "import xml.etree.ElementTree as ET; ns={'m':'http://maven.apache.org/POM/4.0.0'}; print(ET.parse('pom.xml').getroot().find('m:version', ns).text)")"
JAR="${XRS_CI_JAR:-$ROOT/target/XrWarp-${VERSION}.jar}"
if [ ! -f "$JAR" ]; then
  echo "缺少 ${JAR}，请先执行 ./mvnw -B -DskipTests package" >&2
  exit 2
fi
JAVA_BIN="${XRS_MATRIX_JAVA:-}"
if [ -z "$JAVA_BIN" ]; then
  if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then JAVA_BIN="$JAVA_HOME/bin/java"
  elif command -v java >/dev/null 2>&1; then JAVA_BIN="$(command -v java)"
  elif [ -x /home/user/tools/jdk-25.0.5+8/bin/java ]; then JAVA_BIN=/home/user/tools/jdk-25.0.5+8/bin/java
  else echo "找不到 Java（Paper 26.4 需要 Java 25+）" >&2; exit 2; fi
fi
JAVA_MAJOR="$("$JAVA_BIN" -version 2>&1 | awk -F'"' '/version/ {print $2}' | awk -F. '{print $1}')"
if [ "${JAVA_MAJOR:-0}" -lt 25 ]; then
  echo "真实 Paper 26.4/Folia 26.3 需要 Java 25+，当前 ${JAVA_BIN} 为 Java ${JAVA_MAJOR:-未知}" >&2
  exit 2
fi
NODE_BIN="${XRS_NODE_BIN:-$(command -v node 2>/dev/null || true)}"
if [ -z "$NODE_BIN" ]; then
  for candidate in /home/user/tools/node-v26.13.1/bin/node /home/user/tools/node/bin/node; do
    [ -x "$candidate" ] && NODE_BIN="$candidate" && break
  done
fi
if [ -z "$NODE_BIN" ] || [ ! -x "$NODE_BIN" ]; then echo "找不到 node（CI 需要安装 mineflayer）" >&2; exit 2; fi
NODE_MODULES="${XRS_BOT_MODULES:-/home/user/tools/bot/node_modules}"
if [ ! -d "$NODE_MODULES/mineflayer" ]; then echo "缺少 mineflayer：${NODE_MODULES}/mineflayer（可用 XRS_BOT_MODULES 指定）" >&2; exit 2; fi
# 仓库内固定 SHA-256 的 Minecraft 26.3/26.4 协议数据（minecraft-data 3.119.0 发布包尚未包含该两版；
# 内容与原版 26.1 基线 + 真实服务端协议差异，CI 每次运行前按校验和验证并叠加到机器人依赖目录）。
MCDATA_ARCHIVE="$ROOT/verification/mcdata/minecraft-data-pc-26.3-26.4.tar.gz"
MCDATA_SUMS="$ROOT/verification/mcdata/SHA256SUMS"
if [ ! -f "$MCDATA_ARCHIVE" ] || [ ! -f "$MCDATA_SUMS" ]; then echo "缺少固定 Minecraft 协议数据包或 SHA256SUMS" >&2; exit 2; fi
(cd "$ROOT" && sha256sum -c verification/mcdata/SHA256SUMS >/dev/null) || { echo "Minecraft 协议数据包 SHA-256 校验失败" >&2; exit 2; }
MCDATA_PKG_DIR="$NODE_MODULES/minecraft-data"
if [ ! -d "$MCDATA_PKG_DIR/minecraft-data/data/pc" ]; then echo "缺少 minecraft-data 包目录：${MCDATA_PKG_DIR}" >&2; exit 2; fi
tar -xzf "$MCDATA_ARCHIVE" -C "$MCDATA_PKG_DIR"
PROTO_OVERLAY="$ROOT/verification/mcdata/bot-protocol-26.3-26.4-overlay.tar.gz"
if [ ! -f "$PROTO_OVERLAY" ]; then echo "缺少固定机器人协议适配层：${PROTO_OVERLAY}" >&2; exit 2; fi
tar -xzf "$PROTO_OVERLAY" -C "$NODE_MODULES"

WORK_ROOT="$(mktemp -d "${TMPDIR:-/tmp}/xrwarp-ci-matrix.XXXXXX")"
CACHE_DIR="${XRS_CI_MATRIX_CACHE:-${TMPDIR:-/tmp}/xrwarp-ci-matrix-cache}"
mkdir -p "$CACHE_DIR"
STAMP="$(date +%Y%m%d-%H%M%S)"
LOG_ROOT="${XRS_CI_MATRIX_LOG_DIR:-$ROOT/verification/logs/ci-server-matrix-${STAMP}}"
mkdir -p "$LOG_ROOT"
SUMMARY="$LOG_ROOT/summary.txt"
: > "$SUMMARY"
echo "XrWarp ${VERSION} CI 无头服务端矩阵开始；工作目录 ${WORK_ROOT}" | tee -a "$SUMMARY"

SERVER_PID=""
BOT_PID=""
CONSOLE_FD=""
cleanup() {
  if [ -n "$BOT_PID" ] && kill -0 "$BOT_PID" 2>/dev/null; then kill "$BOT_PID" 2>/dev/null || true; fi
  if [ -n "$SERVER_PID" ] && kill -0 "$SERVER_PID" 2>/dev/null; then kill "$SERVER_PID" 2>/dev/null || true; fi
  if [ -n "$CONSOLE_FD" ]; then exec 3>&- 2>/dev/null || true; fi
}
trap cleanup EXIT

fetch_pinned() {
  local name="$1" url="$2" sha="$3" dest="$4"
  if [ -f "$dest" ] && [ "$(sha256sum "$dest" | awk '{print $1}')" = "$sha" ]; then
    echo "复用已校验服务端：${name} (${sha:0:12}…)"
    return 0
  fi
  rm -f "$dest" "$dest.tmp"
  echo "下载固定版本服务端：${name} ${url}"
  curl -fsSL --retry 3 --retry-delay 2 -o "$dest.tmp" "$url"
  local got
  got="$(sha256sum "$dest.tmp" | awk '{print $1}')"
  if [ "$got" != "$sha" ]; then
    echo "SHA-256 校验失败：${name} 期望 ${sha} 实际 ${got}" >&2
    rm -f "$dest.tmp"
    exit 1
  fi
  mv "$dest.tmp" "$dest"
  echo "SHA-256 校验通过：${name} ${got}"
}

PAPER_SHA="78efd34434bddbce82c796b2a5829ecebe1a7ef96260ecb66d380e0da5c69ddd"
FOLIA_SHA="c6c4db65d72cad13f3c6b3ebb994298c787db4b71e849ce44153876b349a086e"
PAPER_URL="https://fill-data.papermc.io/v1/objects/${PAPER_SHA}/paper-26.4-71.jar"
FOLIA_URL="https://fill-data.papermc.io/v1/objects/${FOLIA_SHA}/folia-26.3-31.jar"
PAPER_JAR="${XRS_CI_PAPER_JAR:-$CACHE_DIR/paper-26.4-71.jar}"
FOLIA_JAR="${XRS_CI_FOLIA_JAR:-$CACHE_DIR/folia-26.3-31.jar}"
if [ -n "${XRS_CI_PAPER_JAR:-}" ]; then
  [ -f "$PAPER_JAR" ] && [ "$(sha256sum "$PAPER_JAR" | awk '{print $1}')" = "$PAPER_SHA" ] || { echo "XRS_CI_PAPER_JAR 校验失败" >&2; exit 1; }
else fetch_pinned "Paper 26.4-71" "$PAPER_URL" "$PAPER_SHA" "$PAPER_JAR"; fi
if [ -n "${XRS_CI_FOLIA_JAR:-}" ]; then
  [ -f "$FOLIA_JAR" ] && [ "$(sha256sum "$FOLIA_JAR" | awk '{print $1}')" = "$FOLIA_SHA" ] || { echo "XRS_CI_FOLIA_JAR 校验失败" >&2; exit 1; }
else fetch_pinned "Folia 26.3-31" "$FOLIA_URL" "$FOLIA_SHA" "$FOLIA_JAR"; fi

JAVA_HOME_FOR_JAVAP="$(dirname "$(dirname "$JAVA_BIN")")"
if [ -x "$JAVA_HOME_FOR_JAVAP/bin/javap" ]; then
  echo "== [API] 真实 Paper 26.4 内嵌 API 签名断言 ==" | tee -a "$SUMMARY"
  JAVA_HOME="$JAVA_HOME_FOR_JAVAP" bash "$ROOT/verification/verify-paper-api.sh" "$PAPER_JAR" 2>&1 | tee -a "$SUMMARY"
  grep -Fq "Paper 26.x 真实 API 签名断言通过" "$SUMMARY"
fi

PAPER_API_EXTRACT="$WORK_ROOT/paper-api-real.jar"
API_ENTRY="$(unzip -Z1 "$PAPER_JAR" | grep -E '^META-INF/libraries/io/papermc/paper/paper-api/[^/]+/paper-api-[^/]+\.jar$' | head -1)"
unzip -p "$PAPER_JAR" "$API_ENTRY" > "$PAPER_API_EXTRACT"
PAPER_LIBS_EXTRACT="$WORK_ROOT/paper-libs"
mkdir -p "$PAPER_LIBS_EXTRACT"
unzip -q -o "$PAPER_JAR" 'META-INF/libraries/*' -d "$PAPER_LIBS_EXTRACT" || true
MATRIX_PLUGIN_JAR="$WORK_ROOT/MatrixGrant-built.jar"
XRS_PAPER_API_JAR="$PAPER_API_EXTRACT" XRS_PAPER_LIBS_DIR="$PAPER_LIBS_EXTRACT/META-INF/libraries" XRS_XRWARP_JAR="$JAR" bash "$ROOT/verification/build-matrix-plugin.sh" "$MATRIX_PLUGIN_JAR" >/dev/null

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

send_and_wait() {
  local cmd="$1" pattern="$2" min="$3"
  printf '%s\n' "$cmd" >> "$cmd_file"
  local attempt
  for attempt in 1 2; do
    if wait_file_grep_count "$bot_log" "$pattern" "$min" 15; then return 0; fi
    if [ "$attempt" = "1" ]; then
      printf '%s\n' "$cmd" >> "$cmd_file"
    fi
  done
  return 1
}

archive_run_logs() {
  mkdir -p "$LOG_ROOT/$slug"
  cp "$server_log" "$bot_log" "$work/events.log" "$LOG_ROOT/$slug/" 2>/dev/null || true
  cp "$work/op.txt" "$LOG_ROOT/$slug/" 2>/dev/null || true
}

write_configs() {
  local work="$1"
  python3 - "$ROOT/src/main/resources/config.yml" "$ROOT/src/main/resources/worlds.yml" "$work/plugins/XrWarp/config.yml" "$work/plugins/XrWarp/worlds.yml" <<'PY'
import re, sys
cfg_src, worlds_src, cfg_dst, worlds_dst = sys.argv[1:]
text = open(cfg_src, encoding='utf-8').read()
def change(pattern, repl, count=1):
    global text
    text, n = re.subn(pattern, repl, text, count=count, flags=re.M)
    if n == 0:
        raise SystemExit(f'配置模板未匹配：{pattern}')
def set_key(key, value, indent='  '):
    global text
    pat = r'^(\s*' + re.escape(key) + r':\s*)[^\n#]*'
    text, n = re.subn(pat, lambda m: m.group(1) + str(value), text, count=1, flags=re.M)
    if n == 0:
        raise SystemExit(f'配置键未找到：{key}')
change(r'^(\s*auto-server:\s*)true$', r'\g<1>false')
change(r'^(\s*position:\s*)actionbar$', r'\g<1>chat')
for key, val in [('min-x', -64), ('max-x', 64), ('min-z', -64), ('max-z', 64), ('min-y', -64), ('max-y', 280)]:
    # 仅替换 join 段与 search 段，避免改动 safety.environment 段；search 只有 min-y/max-y
    text, n = re.subn(r'(^join:\n(?:.*\n)*?\s*' + key + r':\s*)[^\n#]*', lambda m: m.group(1) + str(val), text, count=1, flags=re.M)
    if n != 1: raise SystemExit(f'join.{key} 未匹配')
    if key in ('min-y', 'max-y'):
        text, n = re.subn(r'(^search:\n(?:.*\n)*?\s*' + key + r':\s*)[^\n#]*', lambda m: m.group(1) + str(val), text, count=1, flags=re.M)
        if n != 1: raise SystemExit(f'search.{key} 未匹配')
change(r'^(\s*cooldown-seconds:\s*)30$', r'\g<1>0')
change(r'^(\s*combat-tag-seconds:\s*)15$', r'\g<1>0')
change(r'^(\s*target-size:\s*)4$', r'\g<1>2')
change(r'^(\s*pool-size:\s*)8$', r'\g<1>2')
change(r'^(\s*max-candidates:\s*)20$', r'\g<1>10')
change(r'^(\s*max-chunk-loads:\s*)32$', r'\g<1>16')
change(r'^(\s*search-timeout-seconds:\s*)60$', r'\g<1>45')
text = text.replace('  animation:\n    # 是否启用随机传送动画。false 时 RTP 保持原来的瞬间传送。\n    enabled: true',
                    '  animation:\n    # 是否启用随机传送动画。false 时 RTP 保持原来的瞬间传送。\n    enabled: false')
text = text.replace('cross-server:\n  # 是否启用跨服传送；关闭后 /xrwarp send 会提示未启用。\n  enabled: false',
                    'cross-server:\n  # 是否启用跨服传送；关闭后 /xrwarp send 会提示未启用。\n  enabled: true')
text = text.replace('  allowed-servers: []', '  allowed-servers:\n    - server-2')
text = text.replace('  request-cooldown-seconds: 5', '  request-cooldown-seconds: 0')
text = text.replace('  request-timeout-seconds: 5.0', '  request-timeout-seconds: 1.5')
open(cfg_dst, 'w', encoding='utf-8').write(text)

w = open(worlds_src, encoding='utf-8').read()
def wkey(key, value):
    global w
    w, n = re.subn(r'^(\s*' + re.escape(key) + r':\s*)[^\n#]*', lambda m: m.group(1) + str(value), w, flags=re.M)
    if n == 0: raise SystemExit(f'worlds.yml 键未找到：{key}')
for prefix in ('rtp-', 'first-entry-'):
    for axis, val in [('min-x', -64), ('max-x', 64), ('min-z', -64), ('max-z', 64), ('min-y', -64), ('max-y', 280)]:
        wkey(prefix + axis, val)
wkey('first-entry-pool-size', 2)
w, _ = re.subn(r'^(\s*first-entry-timeout-seconds:\s*)[^\n#]*', r'\g<1>5.0', w, flags=re.M)
open(worlds_dst, 'w', encoding='utf-8').write(w)
PY
}

run_one() {
  local label="$1" server_jar="$2" mc_version="$3"
  local slug; slug="$(echo "$label" | tr -cs 'A-Za-z0-9._-' '-')"
  local work="$WORK_ROOT/$slug"
  local port rcon_port rcon_pw player
  port="$(free_port)"; rcon_port="$(free_port)"; rcon_pw="xrwarp_ci_rcon_${RANDOM}"
  player="Ci$(printf '%s' "$label" | tr -cd 'A-Za-z0-9' | cut -c1-8)"
  mkdir -p "$work/plugins/XrWarp"
  cp "$JAR" "$work/plugins/XrWarp.jar"
  cp "$MATRIX_PLUGIN_JAR" "$work/plugins/MatrixGrant.jar"
  cp "$server_jar" "$work/paper.jar"
  if ! write_configs "$work"; then
    echo "[${label}] FAIL 生成矩阵配置失败" | tee -a "$SUMMARY"
    return 1
  fi
  cat > "$work/server.properties" <<PROPS
server-port=${port}
online-mode=false
white-list=false
enforce-whitelist=false
enforce-secure-profile=false
enable-rcon=true
rcon.port=${rcon_port}
rcon.password=${rcon_pw}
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
motd=XrWarp CI Matrix
PROPS
  printf 'eula=true\n' > "$work/eula.txt"
  local server_log="$work/server-console.log"
  local bot_log="$work/bot.log"
  local cmd_file="$work/bot-commands.txt"
  local stop_file="$work/bot-stop.txt"
  : > "$cmd_file"
  echo "===== [${label}] 启动真实服务端 (mc=${mc_version}, port=${port}, rcon=${rcon_port}, player=${player}) =====" | tee -a "$SUMMARY"
  mkfifo "$work/console.in"
  exec 3<>"$work/console.in"
  CONSOLE_FD=3
  ( cd "$work" && exec "$JAVA_BIN" -Xms512M -Xmx2G -jar paper.jar --nogui < "$work/console.in" > "$server_log" 2>&1 ) &
  SERVER_PID=$!
  if ! wait_file_grep "$server_log" 'Done \(' 180 0; then
    echo "[${label}] FAIL 服务端 180 秒内未完成启动" | tee -a "$SUMMARY"
    tail -80 "$server_log" >&2 || true
    return 1
  fi
  if ! wait_file_grep "$server_log" 'Enabling XrWarp' 20 1; then
    echo "[${label}] FAIL 未发现 Enabling XrWarp（插件未加载）" | tee -a "$SUMMARY"
    tail -80 "$server_log" >&2 || true
    return 1
  fi
  if grep -Eq 'Error occurred while enabling XrWarp|Could not load .*XrWarp|Exception.*XrWarp' "$server_log"; then
    echo "[${label}] FAIL 插件启用日志存在异常" | tee -a "$SUMMARY"
    grep -E 'Error occurred while enabling XrWarp|Could not load .*XrWarp|Exception.*XrWarp' "$server_log" >&2 || true
    return 1
  fi
  echo "[${label}] PASS 插件加载/启用：$(grep -m1 'Enabling XrWarp' "$server_log")" | tee -a "$SUMMARY"

  echo "[${label}] 机器人环境：$("$NODE_BIN" -v 2>&1) / ${NODE_MODULES}" | tee -a "$SUMMARY"
  if ! "$NODE_BIN" -e 'const p=process.argv[1]; const mc=require(p+"/minecraft-data"); const mf=require(p+"/mineflayer"); console.log("mineflayer", require(p+"/mineflayer/package.json").version, "mcdata26.4", !!mc("26.4"), "mcdata26.3", !!mc("26.3")); if(!mc("26.4")||!mc("26.3")) process.exit(3)' "$NODE_MODULES" > "$work/bot-preflight.log" 2>&1; then
    echo "[${label}] FAIL 机器人依赖预检失败" | tee -a "$SUMMARY"
    tail -40 "$work/bot-preflight.log" >&2 || true
    return 1
  fi

  "$NODE_BIN" "$ROOT/verification/matrix-smoke-bot.js" "$port" "$player" "$mc_version" "$bot_log" "$cmd_file" "$stop_file" "$NODE_MODULES" > "$work/bot-stdout.log" 2>&1 &
  BOT_PID=$!
  if ! wait_file_grep "$bot_log" ' READY$' 60 0; then
    echo "[${label}] FAIL 机器人 60 秒内未就绪" | tee -a "$SUMMARY"
    echo "[${label}] bot-stdout.log:" >&2
    tail -40 "$work/bot-stdout.log" >&2 || true
    echo "[${label}] bot.log:" >&2
    tail -40 "$bot_log" >&2 || true
    return 1
  fi
  if ! wait_file_grep "$server_log" "${player} joined the game" 30 1; then
    echo "[${label}] FAIL 服务端未记录玩家进服" | tee -a "$SUMMARY"
    tail -40 "$server_log" >&2 || true
    return 1
  fi
  echo "[${label}] PASS 机器人进服 ${player}" | tee -a "$SUMMARY"

  python3 "$ROOT/verification/matrix-rcon.py" "$rcon_port" "$rcon_pw" "op $player" > "$work/op.txt" 2>&1 || true
  sleep 1.5
  if ! wait_file_grep "$bot_log" '你已在新世界安家' 60 1; then
    echo "[${label}] FAIL 首次进服落点提示未出现" | tee -a "$SUMMARY"
    grep -E 'MSG ' "$bot_log" | tail -30 >&2 || true
    return 1
  fi
  local events="$work/plugins/MatrixGrant/events.log"
  local join_pos
  join_pos="$(grep -E "^POSITION ${player} .* JOIN$" "$events" | head -1 | awk '{print $3" "$4" "$5}')"
  if [ -z "$join_pos" ]; then
    echo "[${label}] FAIL 首次进服未记录 JOIN 坐标" | tee -a "$SUMMARY"
    cat "$events" >&2 2>/dev/null || true
    return 1
  fi
  if ! python3 - "$join_pos" <<'PY'
import math, sys
x, y, z = [float(v) for v in sys.argv[1].split()]
if abs(x) > 65 or abs(z) > 65:
    raise SystemExit(f'首次进服落点不在矩阵范围内：{x:.2f},{y:.2f},{z:.2f}')
if math.dist((x, y, z), (0.5, -60.0, 0.5)) <= 1.0:
    raise SystemExit(f'首次进服落点仍是世界默认出生点：{x:.2f},{y:.2f},{z:.2f}')
PY
  then
    echo "[${label}] FAIL 首次进服落点坐标校验失败" | tee -a "$SUMMARY"
    return 1
  fi
  echo "[${label}] PASS 首次进服落点：$(grep -F '你已在新世界安家' "$bot_log" | tail -1)" | tee -a "$SUMMARY"
  echo "[${label}] PASS 首次进服坐标：${join_pos}（非默认出生点，位于矩阵范围）" | tee -a "$SUMMARY"

  if ! send_and_wait "/xrwarpadmin status" '你没有管理权限' 1; then
    echo "[${label}] FAIL 未显式授予 xrwarp.admin 的 OP 未被拒绝" | tee -a "$SUMMARY"
    tail -15 "$bot_log" >&2 || true
    archive_run_logs
    return 1
  fi
  echo "[${label}] PASS 未显式授权 OP 的 /xrwarpadmin 拒绝" | tee -a "$SUMMARY"

  if ! send_and_wait "/xrwarp send ${player} server-2" '没有跨服传送权限' 1; then
    echo "[${label}] FAIL 未显式授予 xrwarp send 的 OP 未被拒绝" | tee -a "$SUMMARY"
    tail -15 "$bot_log" >&2 || true
    archive_run_logs
    return 1
  fi
  echo "[${label}] PASS 未显式授权 OP 的 /xrwarp send 拒绝" | tee -a "$SUMMARY"

  local usage_before; usage_before="$(grep -Fc '随机传送；' "$bot_log" 2>/dev/null || true)"
  if ! send_and_wait "/xrwarp" '随机传送；' $((usage_before + 1)); then
    echo "[${label}] FAIL /xrwarp 用法提示不可见" | tee -a "$SUMMARY"
    tail -20 "$bot_log" >&2 || true
    archive_run_logs
    return 1
  fi
  echo "[${label}] PASS 命令可见性（/xrwarp 用法提示）" | tee -a "$SUMMARY"

  local events="$work/plugins/MatrixGrant/events.log"
  local before_pos; before_pos="$(grep -F "POSITION $player " "$events" | tail -1 | awk '{print $3" "$4" "$5}')"
  printf '/xrwarp rtp\n' >> "$cmd_file"
  if ! wait_file_grep_count "$bot_log" '已随机传送到' 1 90; then
    echo "[${label}] FAIL RTP 未在 90 秒内完成" | tee -a "$SUMMARY"
    tail -30 "$bot_log" >&2 || true
    tail -50 "$server_log" >&2 || true
    return 1
  fi
  sleep 1
  local after_pos; after_pos="$(grep -F "POSITION $player " "$events" | tail -1 | awk '{print $3" "$4" "$5}')"
  python3 - "$before_pos" "$after_pos" <<'PY'
import math, sys
b = [float(x) for x in sys.argv[1].split()]
a = [float(x) for x in sys.argv[2].split()]
d = math.dist(b, a)
if d <= 1.0:
    raise SystemExit(f'RTP 前后坐标未变化：before={b} after={a} distance={d:.2f}')
print(f'RTP 坐标变化距离={d:.2f}')
PY
  if [ "$before_pos" = "$after_pos" ]; then
    echo "[${label}] FAIL RTP 前后实体坐标未变化" | tee -a "$SUMMARY"
    return 1
  fi
  echo "[${label}] PASS RTP 落点坐标变化：before=[${before_pos}] after=[${after_pos}]" | tee -a "$SUMMARY"

  local rcon_status
  rcon_status="$(python3 "$ROOT/verification/matrix-rcon.py" "$rcon_port" "$rcon_pw" "xrwarpadmin status" 2>&1)"
  if ! grep -Fq "XrWarp 状态" <<<"$rcon_status"; then
    echo "[${label}] FAIL RCON 执行 xrwarpadmin status 输出异常" | tee -a "$SUMMARY"
    echo "$rcon_status" >&2
    return 1
  fi
  echo "[${label}] PASS 控制台/RCON 执行 xrwarpadmin status" | tee -a "$SUMMARY"
  printf 'xrwarpadmin reload\n' >&3
  if ! wait_file_grep "$server_log" '已重载' 25 1; then
    echo "[${label}] FAIL 控制台执行 xrwarpadmin reload 输出异常" | tee -a "$SUMMARY"
    tail -20 "$server_log" >&2 || true
    return 1
  fi
  echo "[${label}] PASS 控制台执行 xrwarpadmin reload：$(grep -F '已重载' "$server_log" | tail -1)" | tee -a "$SUMMARY"

  mkdir -p "$work/plugins/MatrixGrant"
  printf '%s\n' "$player" > "$work/plugins/MatrixGrant/grant.txt"
  if ! wait_file_grep "$server_log" "granted xrwarp.crossserver to $player" 15 1; then
    echo "[${label}] FAIL 权限桥未授予 xrwarp.crossserver" | tee -a "$SUMMARY"
    tail -30 "$server_log" >&2 || true
    return 1
  fi
  sleep 1
  printf '/xrwarp send %s server-2\n' "$player" >> "$cmd_file"
  if ! wait_file_grep "$bot_log" "已把 ${player} 提交传送到 server-2" 20 1; then
    echo "[${label}] FAIL 显式授权后跨服 send 未提交" | tee -a "$SUMMARY"
    tail -25 "$bot_log" >&2 || true
    return 1
  fi
  echo "[${label}] PASS 显式授权后 /xrwarp send 提交：$(grep -F "已把 ${player} 提交传送到 server-2" "$bot_log" | tail -1)" | tee -a "$SUMMARY"

  touch "$stop_file"
  sleep 1
  if kill -0 "$BOT_PID" 2>/dev/null; then kill "$BOT_PID" 2>/dev/null || true; fi
  wait "$BOT_PID" 2>/dev/null || true
  BOT_PID=""
  printf 'stop\n' >&3 || true
  exec 3>&-
  CONSOLE_FD=""
  local stop_end=$(( $(date +%s) + 40 ))
  while kill -0 "$SERVER_PID" 2>/dev/null && [ "$(date +%s)" -lt "$stop_end" ]; do sleep 0.5; done
  if kill -0 "$SERVER_PID" 2>/dev/null; then
    echo "[${label}] 服务端 graceful stop 超时，强制结束" >&2
    kill "$SERVER_PID" 2>/dev/null || true
  fi
  wait "$SERVER_PID" 2>/dev/null || true
  SERVER_PID=""

  mkdir -p "$LOG_ROOT/$slug"
  cp "$server_log" "$bot_log" "$work/events.log" "$LOG_ROOT/$slug/" 2>/dev/null || true
  cp "$events" "$LOG_ROOT/$slug/" 2>/dev/null || true
  cp "$work/op.txt" "$LOG_ROOT/$slug/" 2>/dev/null || true
  echo "[${label}] 全部烟测项 PASS；日志 ${LOG_ROOT}/${slug}/" | tee -a "$SUMMARY"
}

# 失败分类交由独立脚本执行：仅协议/环境异常退出 75，插件断言失败退出 1。
classify_failure() {
  bash "$ROOT/verification/classify-server-matrix-failure.sh" "$LOG_ROOT" "$WORK_ROOT" "$SUMMARY"
}

FAILED=0
run_one "Paper-26.4" "$PAPER_JAR" "26.4" || FAILED=1
if [ "$FAILED" = "0" ]; then
  run_one "Folia-26.3" "$FOLIA_JAR" "26.3" || FAILED=1
fi
if [ "$FAILED" != "0" ]; then
  echo "CI 服务端矩阵存在失败项；日志目录：${LOG_ROOT}" | tee -a "$SUMMARY" >&2
  rc=0
  classify_failure || rc=$?
  echo "CI 服务端矩阵失败分类退出码=${rc}（75=环境/协议可重试，1=插件断言不重试）；日志目录：${LOG_ROOT}" | tee -a "$SUMMARY" >&2
  exit "$rc"
fi
echo "CI 服务端矩阵全部 PASS（Paper 26.4-71 + Folia 26.3-31）；日志目录：${LOG_ROOT}" | tee -a "$SUMMARY"
