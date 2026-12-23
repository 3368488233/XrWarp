#!/usr/bin/env bash
# 真实第三方 Vault 经济提供者矩阵（Paper 26.4-71 + 真实无头机器人）：
#   1) essentials：真实 Vault 1.7.3 + EssentialsX 2.22.1 货币提供者，验证收费扣款、余额不足拒绝与 WAL 终态；
#   2) spi-true：独立 PluginClassLoader 的第三方提供者（depend: [Vault, XrWarp]）直接实现 WithdrawalQuery，
#      扣款后抛异常 -> 重启恢复时 SPI 返回 Boolean.TRUE（boolean-means=charged）-> 留痕、补 PAID 并自动退款 REFUNDED；
#   3) spi-notcharged：同提供者 SPI 返回 WithdrawalVerification.NOT_CHARGED -> 重启恢复标 FAILED 且不退款；
#   4) spi-unknown：同提供者 SPI 返回未知值 -> 重启恢复保留 BEGIN 未决且不退款。
#   任一步失败退出非 0（阻断发布）。可用 XRS_VAULT_MATRIX_CASES 指定逗号/空格分隔子集。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
STAMP="$(date +%Y%m%d-%H%M%S)"
LOG_ROOT="${XRS_VAULT_MATRIX_LOG_DIR:-$ROOT/verification/logs/ci-vault-matrix-${STAMP}}"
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
WORK="$(mktemp -d "${TMPDIR:-/tmp}/xrwarp-vault-matrix.XXXXXX")"
SERVER_PID=""
BOT_PID=""
cleanup() {
  if [ -n "$BOT_PID" ] && kill -0 "$BOT_PID" 2>/dev/null; then kill "$BOT_PID" 2>/dev/null || true; fi
  if [ -n "$SERVER_PID" ] && kill -0 "$SERVER_PID" 2>/dev/null; then kill "$SERVER_PID" 2>/dev/null || true; fi
  exec 3>&- 2>/dev/null || true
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

VAULT_URL="https://github.com/MilkBowl/Vault/releases/download/1.7.3/Vault.jar"
VAULT_SHA512="aa02af3c9770249bda77b91058ce97240d4fd4cba3f07918534127acace297feb05445122b499c2623123dfde49670e9a763221e0f41ef03f51e6880ea8f6647"
VAULT_JAR="$CACHE_DIR/Vault.jar"
fetch_sha512 "Vault 1.7.3" "$VAULT_URL" "$VAULT_SHA512" "$VAULT_JAR"

ESS_URL="https://cdn.modrinth.com/data/hXiIvTyT/versions/B0EYVC8h/EssentialsX-2.22.1.jar"
ESS_SHA512="fcba6507224594fe50113675878ec0fcbf22eb9bc9d2aac4187fab29c87fae67774df34a6963152a83fc166e48927ea3fce117a7980992b355d31a0ef636d829"
ESS_JAR="$CACHE_DIR/EssentialsX-2.22.1.jar"
fetch_sha512 "EssentialsX 2.22.1" "$ESS_URL" "$ESS_SHA512" "$ESS_JAR"

PAPER_API_EXTRACT="$WORK/paper-api-real.jar"
API_ENTRY="$(unzip -Z1 "$PAPER_JAR" | grep -E '^META-INF/libraries/io/papermc/paper/paper-api/[^/]+/paper-api-[^/]+\.jar$' | head -1)"
unzip -p "$PAPER_JAR" "$API_ENTRY" > "$PAPER_API_EXTRACT"
PAPER_LIBS_EXTRACT="$WORK/paper-libs"
mkdir -p "$PAPER_LIBS_EXTRACT"
unzip -q -o "$PAPER_JAR" 'META-INF/libraries/*' -d "$PAPER_LIBS_EXTRACT" || true
JAVAC_BIN="${XRS_JAVAC:-}"
if [ -z "$JAVAC_BIN" ]; then
  for candidate in /home/user/tools/jdk-25.0.5+8/bin/javac "$(dirname "$JAVA_BIN")/javac"; do
    [ -x "$candidate" ] && JAVAC_BIN="$candidate" && break
  done
fi
[ -n "$JAVAC_BIN" ] && [ -x "$JAVAC_BIN" ] || { echo "找不到 Java 25 javac（Paper 26.4 API 需 class 69）" >&2; exit 2; }
SPI_PLUGIN_JAR="$WORK/VaultMatrixProvider-built.jar"
XRS_JAVAC="$JAVAC_BIN" XRS_JAR="$(dirname "$JAVAC_BIN")/jar" \
  XRS_PAPER_API_JAR="$PAPER_API_EXTRACT" XRS_PAPER_LIBS_DIR="$PAPER_LIBS_EXTRACT/META-INF/libraries" \
  XRS_XRWARP_JAR="$JAR" XRS_VAULT_JAR="$VAULT_JAR" \
  bash "$ROOT/verification/build-vault-matrix-plugin.sh" "$SPI_PLUGIN_JAR" >/dev/null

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

rcon() {
  local port="$1" pw="$2"; shift 2
  python3 "$ROOT/verification/matrix-rcon.py" "$port" "$pw" "$@" 2>&1 || true
}

prepare_server() {
  local server="$1" cost="$2" query_enabled="$3" query_boolean="$4"
  local port="$5" rcon_port="$6" rcon_pw="$7" motd="$8"
  mkdir -p "$server/plugins/XrWarp"
  cp "$JAR" "$server/plugins/XrWarp.jar"
  cp "$VAULT_JAR" "$server/plugins/Vault.jar"
  cp "$PAPER_JAR" "$server/paper.jar"
  if [ -f "$CACHE_DIR/mojang_26.4.jar" ] && [ "$(sha256_of "$CACHE_DIR/mojang_26.4.jar")" = "1b7108022d738aa558ae4834cc361f9fc0082f63b9d4962f21b191866e62465d" ]; then
    mkdir -p "$server/cache"
    cp "$CACHE_DIR/mojang_26.4.jar" "$server/cache/mojang_26.4.jar"
  fi
  cp "$ROOT/src/main/resources/messages.yml" "$server/plugins/XrWarp/messages.yml"
  python3 - "$ROOT/src/main/resources/config.yml" "$ROOT/src/main/resources/worlds.yml" \
    "$server/plugins/XrWarp/config.yml" "$server/plugins/XrWarp/worlds.yml" \
    "$query_enabled" "$query_boolean" "$cost" <<'PY'
import re, sys
cfg_src, worlds_src, cfg_dst, worlds_dst, query_enabled, query_boolean, cost = sys.argv[1:]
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
text, n = re.subn(r'(^  withdrawal-query:\n(?:.*\n)*?^    enabled:\s*)[^\n#]*', lambda m: m.group(1) + query_enabled, text, count=1, flags=re.M)
if n == 0: raise SystemExit('economy.withdrawal-query.enabled 模板未匹配')
text, n = re.subn(r'(^  withdrawal-query:\n(?:.*\n)*?^    boolean-means:\s*)[^\n#]*', lambda m: m.group(1) + query_boolean, text, count=1, flags=re.M)
if n == 0: raise SystemExit('economy.withdrawal-query.boolean-means 模板未匹配')
open(cfg_dst, 'w', encoding='utf-8').write(text)

w = open(worlds_src, encoding='utf-8').read()
def wkey(key, value):
    global w
    w, n = re.subn(r'^(\s*' + re.escape(key) + r':\s*)[^\n#]*', lambda m: m.group(1) + str(value), w, flags=re.M)
    if n == 0: raise SystemExit(f'worlds.yml 键未找到：{key}')
for prefix in ('rtp-', 'first-entry-'):
    for axis, val in [('min-x', -8), ('max-x', 8), ('min-z', -8), ('max-z', 8), ('min-y', -64), ('max-y', 100)]:
        wkey(prefix + axis, val)
wkey('rtp-animation', 'false')
wkey('rtp-cost', cost)
wkey('first-entry-enabled', 'false')
open(worlds_dst, 'w', encoding='utf-8').write(w)
PY
  cat > "$server/server.properties" <<PROPS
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
motd=${motd}
PROPS
  printf 'eula=true\n' > "$server/eula.txt"
  mkdir -p "$server/plugins/XrWarp"
}

start_server() {
  local server="$1" log="$1/server-console.log"
  : > "$log"
  rm -f "$server/console.in"
  mkfifo "$server/console.in"
  exec 3<>"$server/console.in"
  (cd "$server" && exec "$JAVA_BIN" -Xms512M -Xmx2G -jar paper.jar --nogui < "$server/console.in" >> "$log" 2>&1) &
  SERVER_PID=$!
  if ! wait_file_grep "$log" 'Done \(' 180 0; then
    echo "[vault] FAIL 服务端 180 秒内未完成启动" | tee -a "$SUMMARY"
    tail -100 "$log" >&2 || true
    return 1
  fi
  if ! wait_file_grep "$log" 'Enabling XrWarp' 30 1; then
    echo "[vault] FAIL XrWarp 未加载" | tee -a "$SUMMARY"
    tail -100 "$log" >&2 || true
    return 1
  fi
}

stop_server() {
  local server="$1"
  printf 'stop\n' >&3 2>/dev/null || true
  exec 3>&- 2>/dev/null || true
  local end=$(( $(date +%s) + 45 ))
  while [ -n "$SERVER_PID" ] && kill -0 "$SERVER_PID" 2>/dev/null && [ "$(date +%s)" -lt "$end" ]; do sleep 0.4; done
  if [ -n "$SERVER_PID" ] && kill -0 "$SERVER_PID" 2>/dev/null; then kill "$SERVER_PID" 2>/dev/null || true; fi
  if [ -n "$SERVER_PID" ]; then wait "$SERVER_PID" 2>/dev/null || true; fi
  SERVER_PID=""
}

start_bot() {
  local server="$1" port="$2" botlog="$3"
  : > "$botlog"
  : > "$server/bot-commands.txt"
  rm -f "$server/bot-stop.txt"
  "$NODE_BIN" "$ROOT/verification/matrix-smoke-bot.js" "$port" "ClaimBot" "26.4" \
    "$botlog" "$server/bot-commands.txt" "$server/bot-stop.txt" "$NODE_MODULES" > "$server/bot-stdout.log" 2>&1 &
  BOT_PID=$!
  if ! wait_file_grep "$botlog" ' READY$' 60 0 || ! wait_file_grep "$server/server-console.log" 'ClaimBot joined the game' 30 1; then
    echo "[vault] FAIL 机器人未进服" | tee -a "$SUMMARY"
    tail -40 "$botlog" >&2 || true
    return 1
  fi
  sleep 1
}

stop_bot() {
  local server="$1"
  touch "$server/bot-stop.txt" 2>/dev/null || true
  sleep 1
  if [ -n "$BOT_PID" ] && kill -0 "$BOT_PID" 2>/dev/null; then kill "$BOT_PID" 2>/dev/null || true; fi
  if [ -n "$BOT_PID" ]; then wait "$BOT_PID" 2>/dev/null || true; fi
  BOT_PID=""
}

archive_case() {
  local name="$1" server="$2" dest="$LOG_ROOT/$name"
  mkdir -p "$dest"
  cp "$server/server-console.log" "$dest/" 2>/dev/null || true
  cp "$server"/bot-*.log "$dest/" 2>/dev/null || true
  cp "$server/plugins/XrWarp/paid-rtp-journal.tsv" "$dest/" 2>/dev/null || true
  cp "$server/plugins/VaultMatrixProvider/events.log" "$dest/" 2>/dev/null || true
  cp "$server/plugins/VaultMatrixProvider/balance.txt" "$dest/" 2>/dev/null || true
  cp "$server/plugins/VaultMatrixProvider/query.txt" "$dest/" 2>/dev/null || true
  cp "$server/plugins/VaultMatrixProvider/mode.txt" "$dest/" 2>/dev/null || true
}

strip_color() { sed -e 's/\x1b\[[0-9;]*m//g' -e 's/§[0-9a-fk-or]//gi'; }

journal_last_state() {
  local file="$1"
  [ -f "$file" ] || { echo ""; return; }
  awk -F'\t' '!/^#/ && NF>=10 {print $10}' "$file" | tail -1
}

run_essentials() {
  local name="essentials"
  local PORT RCON_PORT RCON_PW="xrwarp_vault_rcon_${RANDOM}"
  PORT="$(free_port)"; RCON_PORT="$(free_port)"
  local server="$WORK/server-$name"
  prepare_server "$server" 100 false unknown "$PORT" "$RCON_PORT" "$RCON_PW" "XrWarp Vault Matrix EssentialsX"
  cp "$ESS_JAR" "$server/plugins/EssentialsX.jar"
  echo "== [vault:${name}] 启动 Paper 26.4 + Vault 1.7.3 + EssentialsX 2.22.1 ==" | tee -a "$SUMMARY"
  start_server "$server" || { archive_case "$name" "$server"; exit 1; }
  if ! wait_file_grep "$server/server-console.log" 'Enabling Essentials' 60 1; then
    echo "[vault:${name}] FAIL EssentialsX 未加载" | tee -a "$SUMMARY"; tail -80 "$server/server-console.log" >&2 || true; archive_case "$name" "$server"; exit 1
  fi
  sleep 3
  start_bot "$server" "$PORT" "$server/bot-1.log" || { archive_case "$name" "$server"; exit 1; }
  rcon "$RCON_PORT" "$RCON_PW" "op ClaimBot" "tp ClaimBot -8 -60 -8" >/dev/null
  local give_out
  give_out="$(rcon "$RCON_PORT" "$RCON_PW" "eco give ClaimBot 1000")"
  echo "[vault:${name}] eco give: $(echo "$give_out" | strip_color | tr '\n' ' ')" | tee -a "$SUMMARY"
  local bal_before
  bal_before="$(rcon "$RCON_PORT" "$RCON_PW" "balance ClaimBot" | strip_color | tr -d ',')"
  echo "[vault:${name}] balance before: $(echo "$bal_before" | tr '\n' ' ')" | tee -a "$SUMMARY"
  if ! grep -Eq '1000([.0]+)?([^0-9]|$)' <<<"$bal_before"; then
    echo "[vault:${name}] FAIL EssentialsX 初始余额不是 1000" | tee -a "$SUMMARY"; archive_case "$name" "$server"; exit 1
  fi
  echo "[vault:${name}] PASS 真实 EssentialsX + Vault 提供者已加载并完成余额发放" | tee -a "$SUMMARY"

  printf '/xrwarp rtp\n' >> "$server/bot-commands.txt"
  if ! wait_file_grep "$server/bot-1.log" '已随机传送到' 45 1; then
    echo "[vault:${name}] FAIL 收费 RTP 未成功" | tee -a "$SUMMARY"
    grep -E 'MSG ' "$server/bot-1.log" | tail -20 >&2 || true; tail -80 "$server/server-console.log" >&2 || true; archive_case "$name" "$server"; exit 1
  fi
  sleep 2
  local bal_after
  bal_after="$(rcon "$RCON_PORT" "$RCON_PW" "balance ClaimBot" | strip_color | tr -d ',')"
  echo "[vault:${name}] balance after: $(echo "$bal_after" | tr '\n' ' ')" | tee -a "$SUMMARY"
  if ! grep -Eq '900([.0]+)?([^0-9]|$)' <<<"$bal_after"; then
    echo "[vault:${name}] FAIL 收费 RTP 未通过真实 EssentialsX 扣除 100（期望余额 900）" | tee -a "$SUMMARY"; archive_case "$name" "$server"; exit 1
  fi
  if ! grep -q $'\tSUCCESS\t' "$server/plugins/XrWarp/paid-rtp-journal.tsv"; then
    echo "[vault:${name}] FAIL 收费 RTP WAL 未写入 SUCCESS 终态" | tee -a "$SUMMARY"; cat "$server/plugins/XrWarp/paid-rtp-journal.tsv" >&2 || true; archive_case "$name" "$server"; exit 1
  fi
  echo "[vault:${name}] PASS 真实 EssentialsX 扣费 100 且 WAL 写入 SUCCESS（余额 1000 -> 900）" | tee -a "$SUMMARY"

  # 余额不足：不应扣费、不应传送
  rcon "$RCON_PORT" "$RCON_PW" "eco set ClaimBot 50" >/dev/null
  sleep 1
  local pos_before pos_after msg_count
  pos_before="$(grep -E ' POS ' "$server/bot-1.log" | tail -1 || true)"
  msg_count="$(grep -Fc '余额不足' "$server/bot-1.log" 2>/dev/null || true)"
  printf '/xrwarp rtp\n' >> "$server/bot-commands.txt"
  if ! wait_file_grep "$server/bot-1.log" '余额不足' 20 1; then
    echo "[vault:${name}] FAIL 余额不足时未被拒绝" | tee -a "$SUMMARY"
    grep -E 'MSG ' "$server/bot-1.log" | tail -20 >&2 || true; archive_case "$name" "$server"; exit 1
  fi
  sleep 2
  pos_after="$(grep -E ' POS ' "$server/bot-1.log" | tail -1 || true)"
  local bal_low
  bal_low="$(rcon "$RCON_PORT" "$RCON_PW" "balance ClaimBot" | strip_color | tr -d ',')"
  if ! grep -Eq '50([.0]+)?([^0-9]|$)' <<<"$bal_low"; then
    echo "[vault:${name}] FAIL 余额不足时余额被改变（期望 50）：$(echo "$bal_low" | tr '\n' ' ')" | tee -a "$SUMMARY"; archive_case "$name" "$server"; exit 1
  fi
  echo "[vault:${name}] PASS 余额 50 时 /xrwarp rtp 被拒绝且余额保持 50" | tee -a "$SUMMARY"

  stop_bot "$server"
  stop_server "$server"
  archive_case "$name" "$server"
}

run_spi_scenario() {
  local name="$1" query_mode="$2" expected_state="$3" expected_balance="$4" expect_deposit="$5"
  local PORT RCON_PORT RCON_PW="xrwarp_vault_rcon_${RANDOM}"
  PORT="$(free_port)"; RCON_PORT="$(free_port)"
  local server="$WORK/server-$name"
  prepare_server "$server" 100 true charged "$PORT" "$RCON_PORT" "$RCON_PW" "XrWarp Vault Matrix SPI ${name}"
  cp "$SPI_PLUGIN_JAR" "$server/plugins/VaultMatrixProvider.jar"
  mkdir -p "$server/plugins/VaultMatrixProvider"
  printf '1000.0\n' > "$server/plugins/VaultMatrixProvider/balance.txt"
  printf 'throw_charge\n' > "$server/plugins/VaultMatrixProvider/mode.txt"
  printf 'unknown\n' > "$server/plugins/VaultMatrixProvider/query.txt"

  echo "== [vault:${name}] 启动 Paper 26.4 + Vault 1.7.3 + 第三方 SPI 提供者（query=${query_mode}） ==" | tee -a "$SUMMARY"
  start_server "$server" || { archive_case "$name" "$server"; exit 1; }
  if ! wait_file_grep "$server/server-console.log" 'ENABLED provider=vaultmatrix.VaultMatrixProviderPlugin$MatrixEconomy spi=true' 30 1; then
    echo "[vault:${name}] FAIL 第三方提供者未加载或未通过 XrWarp 类加载器实现 WithdrawalQuery（spi=true 未出现）" | tee -a "$SUMMARY"
    tail -100 "$server/server-console.log" >&2 || true; archive_case "$name" "$server"; exit 1
  fi
  echo "[vault:${name}] PASS 第三方 Vault 提供者独立类加载器加载成功且 instanceof WithdrawalQuery=true" | tee -a "$SUMMARY"
  sleep 2
  start_bot "$server" "$PORT" "$server/bot-1.log" || { archive_case "$name" "$server"; exit 1; }
  rcon "$RCON_PORT" "$RCON_PW" "op ClaimBot" "tp ClaimBot -8 -60 -8" >/dev/null
  sleep 1
  printf '/xrwarp rtp\n' >> "$server/bot-commands.txt"
  if ! wait_file_grep "$server/bot-1.log" '待核验' 30 1; then
    echo "[vault:${name}] FAIL 扣费后抛异常未进入待核验未决状态" | tee -a "$SUMMARY"
    grep -E 'MSG ' "$server/bot-1.log" | tail -20 >&2 || true; tail -80 "$server/server-console.log" >&2 || true; archive_case "$name" "$server"; exit 1
  fi
  sleep 2
  if ! grep -q 'WITHDRAW_THROW_CHARGED balance=900' "$server/plugins/VaultMatrixProvider/events.log" 2>/dev/null; then
    echo "[vault:${name}] FAIL 提供者未记录扣款后抛异常" | tee -a "$SUMMARY"; cat "$server/plugins/VaultMatrixProvider/events.log" >&2 || true; archive_case "$name" "$server"; exit 1
  fi
  local state1
  state1="$(journal_last_state "$server/plugins/XrWarp/paid-rtp-journal.tsv")"
  if [ "$state1" != "BEGIN" ]; then
    echo "[vault:${name}] FAIL 扣费异常后 WAL 状态应为 BEGIN，实际=${state1}" | tee -a "$SUMMARY"; archive_case "$name" "$server"; exit 1
  fi
  echo "[vault:${name}] PASS 扣费后抛异常 -> XrWarp 记录 BEGIN 未决并提示操作编号（余额 900）" | tee -a "$SUMMARY"
  stop_bot "$server"
  stop_server "$server"

  printf 'normal\n' > "$server/plugins/VaultMatrixProvider/mode.txt"
  printf '%s\n' "$query_mode" > "$server/plugins/VaultMatrixProvider/query.txt"
  start_server "$server" || { archive_case "$name" "$server"; exit 1; }
  sleep 2
  start_bot "$server" "$PORT" "$server/bot-2.log" || { archive_case "$name" "$server"; exit 1; }
  if [ "$expected_state" = "BEGIN" ]; then
    if ! wait_file_grep "$server/server-console.log" '保留未决等待人工核验' 30 1 && ! wait_file_grep "$server/server-console.log" '保留未决' 30 1; then
      echo "[vault:${name}] FAIL 未知 SPI 返回值未触发保留未决日志" | tee -a "$SUMMARY"
      tail -80 "$server/server-console.log" >&2 || true; archive_case "$name" "$server"; exit 1
    fi
  else
    local end=$(( $(date +%s) + 35 ))
    while [ "$(date +%s)" -lt "$end" ]; do
      [ "$(journal_last_state "$server/plugins/XrWarp/paid-rtp-journal.tsv")" = "$expected_state" ] && break
      sleep 0.5
    done
  fi
  sleep 2
  local final_state final_balance
  final_state="$(journal_last_state "$server/plugins/XrWarp/paid-rtp-journal.tsv")"
  final_balance="$(cat "$server/plugins/VaultMatrixProvider/balance.txt" | tr -d '[:space:]')"
  if [ "$final_state" != "$expected_state" ]; then
    echo "[vault:${name}] FAIL 恢复后 WAL 状态期望 ${expected_state} 实际 ${final_state}" | tee -a "$SUMMARY"
    tail -80 "$server/server-console.log" >&2 || true; archive_case "$name" "$server"; exit 1
  fi
  if ! python3 - "$final_balance" "$expected_balance" <<'PY'
import sys
if abs(float(sys.argv[1]) - float(sys.argv[2])) > 1e-6:
    raise SystemExit(f'余额不符：实际 {sys.argv[1]} 期望 {sys.argv[2]}')
PY
  then
    echo "[vault:${name}] FAIL 恢复后提供者余额期望 ${expected_balance} 实际 ${final_balance}" | tee -a "$SUMMARY"; archive_case "$name" "$server"; exit 1
  fi
  if ! grep -q 'QUERY credential=freeze:' "$server/plugins/VaultMatrixProvider/events.log" 2>/dev/null; then
    echo "[vault:${name}] FAIL 提供者未收到 WithdrawalQuery 冻结凭据调用" | tee -a "$SUMMARY"; archive_case "$name" "$server"; exit 1
  fi
  if [ "$expect_deposit" = "yes" ]; then
    if ! grep -q 'DEPOSIT_OK' "$server/plugins/VaultMatrixProvider/events.log" 2>/dev/null; then
      echo "[vault:${name}] FAIL 自动退款未调用提供者 depositPlayer" | tee -a "$SUMMARY"; archive_case "$name" "$server"; exit 1
    fi
    if ! grep -q 'java.lang.Boolean:true' "$server/plugins/XrWarp/paid-rtp-journal.tsv"; then
      echo "[vault:${name}] FAIL WAL 未留下 Boolean.TRUE 核验凭据" | tee -a "$SUMMARY"; archive_case "$name" "$server"; exit 1
    fi
  else
    if grep -q 'DEPOSIT_OK' "$server/plugins/VaultMatrixProvider/events.log" 2>/dev/null; then
      echo "[vault:${name}] FAIL 非 CHARGED 场景不应自动退款" | tee -a "$SUMMARY"; archive_case "$name" "$server"; exit 1
    fi
  fi
  echo "[vault:${name}] PASS SPI 恢复闭环：query=${query_mode} -> state=${final_state}，余额=${final_balance}" | tee -a "$SUMMARY"
  stop_bot "$server"
  stop_server "$server"
  archive_case "$name" "$server"
}

cases_raw="${XRS_VAULT_MATRIX_CASES:-essentials spi-true spi-notcharged spi-unknown}"
cases="$(echo "$cases_raw" | tr ',' ' ')"
[ -n "$cases" ] || { echo "XRS_VAULT_MATRIX_CASES 不能为空" >&2; exit 2; }
for c in $cases; do
  case "$c" in
    essentials) run_essentials;;
    spi-true) run_spi_scenario "spi-true-bool-charged-refund" "true" "REFUNDED" "1000.0" "yes";;
    spi-notcharged) run_spi_scenario "spi-notcharged-enum-failed" "not_charged" "FAILED" "900.0" "no";;
    spi-unknown) run_spi_scenario "spi-unknown-retain-pending" "unknown" "BEGIN" "900.0" "no";;
    *) echo "[vault] FAIL 未知用例：$c" | tee -a "$SUMMARY"; exit 2;;
  esac
done
echo "真实第三方 Vault 提供者矩阵 PASS（cases=${cases}）；日志目录：$LOG_ROOT" | tee -a "$SUMMARY"
