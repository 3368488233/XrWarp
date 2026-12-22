#!/usr/bin/env bash
# 按世界首次进入（first-entry）真实服务端验收矩阵：Paper 26.4 + Folia 26.3 + 无头 mineflayer 客户端。
# 场景 A（modules.join=false）：主世界/下界/末地各自 square 0..10000 首次进入一次；回访不重复；退服重进不重复；
#   H2 world_visits 三行 DONE、0 行 PENDING，坐标与机器人最终落点一致且在 0..10000 内。
# 场景 B（modules.join=true）：全服首登与同世界按世界首次进入协调，仅全服首登一次传送；first_join 与 world_visits 坐标一致。
# 说明：真实版本协议适配与无头驱动位于本机工具目录（XRS_BOT_MODULES），仓库仅保存可复现脚本。
# 用法：XRS_MATRIX="Paper-26.4|/path/Paper-26.4|26.4;Folia-26.3|/path/Folia-26.3|26.3" bash verification/run-world-first-entry-matrix.sh
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
VERSION="$(python3 -c "import xml.etree.ElementTree as ET; ns={'m':'http://maven.apache.org/POM/4.0.0'}; print(ET.parse('pom.xml').getroot().find('m:version', ns).text)")"
JAR="$ROOT/target/XrWarp-${VERSION}.jar"
[ -f "$JAR" ] || { echo "缺少 ${JAR}，先运行 mvn -B package" >&2; exit 2; }
NODE_BIN="${XRS_NODE_BIN:-$(command -v node || true)}"
[ -n "$NODE_BIN" ] || { echo "缺少 node" >&2; exit 2; }
BOT_JS="$ROOT/verification/world-first-entry-bot.js"
JAVA_BIN="${XRS_MATRIX_JAVA:-}"
if [ -z "$JAVA_BIN" ]; then
  if [ -x /home/user/tools/jdk-25.0.5+8/bin/java ]; then JAVA_BIN=/home/user/tools/jdk-25.0.5+8/bin/java; else JAVA_BIN="$(command -v java)"; fi
fi
build_matrix_plugin() {
  local out="$1"
  [ -f "$out" ] && return 0
  bash "$ROOT/verification/build-matrix-plugin.sh" "$out" >/dev/null
}

MATRIX="${XRS_MATRIX:-Paper-26.4|/home/user/xrwarp-matrix-src/Paper-26.4|26.4;Folia-26.3|/home/user/xrwarp-matrix-src/Folia-26.3|26.3}"
LOG_DIR="$ROOT/verification/logs"
mkdir -p "$LOG_DIR"
STAMP="$(date +%Y%m%d-%H%M%S)"
TMP_ROOT="$(mktemp -d "${TMPDIR:-/tmp}/xrwarp-wfe.XXXXXX")"
echo "XrWarp ${VERSION} 按世界首次进入实机矩阵开始；临时目录 ${TMP_ROOT}"
free_port() { python3 - <<'PY'
import socket
s=socket.socket(); s.bind(('127.0.0.1',0)); print(s.getsockname()[1]); s.close()
PY
}
wait_file_grep() { local f="$1" p="$2" to="$3" end=$(( $(date +%s) + $3 )); while [ "$(date +%s)" -lt "$end" ]; do [ -f "$f" ] && grep -qa -- "$p" "$f" && return 0; sleep 0.5; done; return 1; }
wait_grep_count() { local f="$1" p="$2" min="$3" to="$4" end=$(( $(date +%s) + $4 )); while [ "$(date +%s)" -lt "$end" ]; do [ -f "$f" ] && [ "$(grep -ac -- "$p" "$f" 2>/dev/null || true)" -ge "$min" ] && return 0; sleep 0.5; done; return 1; }
last_pos_of() {
  local f="$1" dim="$2" line
  line="$(grep -a "^[0-9:]* POS ${dim} " "$f" 2>/dev/null | tail -1 || true)"
  [ -n "$line" ] || return 1
  read -r _ _ _ x y z _ _ <<< "$line"; echo "$x $y $z"
}
assert_range() { python3 - "$1" "$2" "$3" "$4" "$5" <<'PY'
import sys
label, xyz, min_y, max_y, where = sys.argv[1:]
parts = xyz.split()
if len(parts) != 3: raise SystemExit(f'{label} 坐标缺失：{xyz!r}')
x, y, z = map(float, parts)
if not (-0.01 <= x <= 10000.01) or not (-0.01 <= z <= 10000.01): raise SystemExit(f'{label} 坐标超出 0..10000：{x},{y},{z}')
if not (float(min_y) - 2 <= y <= float(max_y) + 2): raise SystemExit(f'{label} Y 超出范围：{y}')
print(f'{label} 坐标在界内：{x:.2f} {y:.2f} {z:.2f} ({where})')
PY
}
assert_join_range() { python3 - "$1" "$2" "$3" <<'PY'
import sys
label, xyz, where = sys.argv[1:]
parts = xyz.split()
if len(parts) != 3: raise SystemExit(f'{label} 坐标缺失：{xyz!r}')
x, y, z = map(float, parts)
# 场景 B 使用 config.yml 默认 join 方形范围：0..10000、Y 30..200，与 first-entry 范围独立但同值。
if not (-0.01 <= x <= 10000.01 and -0.01 <= z <= 10000.01):
    raise SystemExit(f'{label} 超出 join 方形 0..10000：{x},{y},{z}')
if not (28.0 <= y <= 202.0): raise SystemExit(f'{label} Y 超出 30..200：{y}')
print(f'{label} 坐标符合 join 方形 0..10000：{x:.2f} {y:.2f} {z:.2f} ({where})')
PY
}
write_configs() {
  local work="$1" join_enabled="$2" world_mode="$3"
  cp "$ROOT/src/main/resources/config.yml" "$work/plugins/XrWarp/config.yml"
  cp "$ROOT/src/main/resources/worlds.yml" "$work/plugins/XrWarp/worlds.yml"
  cp "$ROOT/src/main/resources/messages.yml" "$work/plugins/XrWarp/messages.yml"
  python3 - "$work/plugins/XrWarp/config.yml" "$join_enabled" "$work/plugins/XrWarp/worlds.yml" "$world_mode" <<'PY2'
import re, sys
cfg, join, worlds, mode = sys.argv[1:]
t = open(cfg, encoding='utf-8').read()
t, n = re.subn(r'(?m)^(\s*position:\s*)(?:actionbar|chat)\s*$', r'\g<1>chat', t, count=1)
if n != 1: raise SystemExit('无法修改 messages.position')
t, n = re.subn(r'(?m)^(\s*join:\s*)(?:true|false)\s*$', r'\g<1>' + join, t, count=1)
if n != 1: raise SystemExit('无法修改 modules.join')
open(cfg, 'w', encoding='utf-8').write(t)
w = open(worlds, encoding='utf-8').read()
# 新版 worlds.yml 为一世界一配置块：直接修改对应世界块内的 first-entry-enabled 开关，
# 不再向文件末尾追加旧版顶层 first-entry 段，真机同时覆盖新版扁平配置解析。
lines = w.splitlines()
current = None
enabled = 0
for i, line in enumerate(lines):
    stripped = line.strip()
    if line and not line.startswith((' ', '#')) and stripped.endswith(':'):
        current = stripped[:-1]
        continue
    if stripped == 'first-entry-enabled: false' and current is not None:
        if mode == 'all' or current == 'world':
            indent = line[:len(line) - len(line.lstrip())]
            lines[i] = indent + 'first-entry-enabled: true'
            enabled += 1
if (mode == 'all' and enabled != 3) or (mode == 'world' and enabled != 1):
    raise SystemExit(f'无法启用 first-entry 世界开关：mode={mode} enabled={enabled}')
open(worlds, 'w', encoding='utf-8').write('\n'.join(lines) + '\n')
PY2
}
start_server() {
  local work="$1" server_jar="$work/paper.jar"
  [ -f "$server_jar" ] || server_jar="$work/folia.jar"
  [ -f "$server_jar" ] || server_jar="$work/server.jar"
  rm -f "$work/console.in"; mkfifo "$work/console.in"; exec 3<>"$work/console.in"
  ( cd "$work" && exec "$JAVA_BIN" -Xms512M -Xmx2G -jar "$(basename "$server_jar")" --nogui < "$work/console.in" > "$work/server-console.log" 2>&1 ) &
  SERVER_PID=$!
}
stop_server() {
  if [ -n "${SERVER_PID:-}" ] && kill -0 "$SERVER_PID" 2>/dev/null; then
    printf 'stop\n' >&3 2>/dev/null || true; exec 3>&- || true
    local end=$(( $(date +%s) + 70 ))
    while kill -0 "$SERVER_PID" 2>/dev/null && [ "$(date +%s)" -lt "$end" ]; do sleep 0.5; done
    if kill -0 "$SERVER_PID" 2>/dev/null; then kill "$SERVER_PID" 2>/dev/null || true; return 1; fi
  fi
  SERVER_PID=""
}
kill_bot() {
  if [ -n "${BOT_PID:-}" ]; then
    : > "${BOT_STOP:-/tmp/none}"; local end=$(( $(date +%s) + 8 ))
    while kill -0 "$BOT_PID" 2>/dev/null && [ "$(date +%s)" -lt "$end" ]; do sleep 0.2; done
    kill "$BOT_PID" 2>/dev/null || true; wait "$BOT_PID" 2>/dev/null || true
  fi
  BOT_PID=""
}
cleanup_matrix() {
  set +e
  kill_bot 2>/dev/null || true
  stop_server 2>/dev/null || true
  rm -rf "$TMP_ROOT" 2>/dev/null || true
}
trap cleanup_matrix EXIT

start_bot() {
  local port="$1" player="$2" mcver="$3" log="$4" life="$5" stopf="$6"
  rm -f "$stopf"
  "$NODE_BIN" "$BOT_JS" "$port" "$player" "$mcver" "$life" "$log" "$stopf" >/dev/null 2>&1 &
  BOT_PID=$!; BOT_STOP="$stopf"
}
check_server_log_clean() {
  local log="$1"
  local bad
  bad="$(grep -naE 'Exception|ERROR|SEVERE|ThreadAccess|调度失败|未处理异常|Error occurred while enabling|Could not load' "$log" | head -20 || true)"
  if [ -n "$bad" ]; then
    echo "服务端日志存在异常/错误：${bad}" >&2
    sed -n '44,56p' "$log" >&2 || true
    return 1
  fi
}
query_db() {
  local work="$1" sql="$2"
  "$JAVA_BIN" -cp "$JAR" org.h2.tools.Shell -url "jdbc:h2:file:$work/plugins/XrWarp/data/xrwarp;MODE=MySQL;DATABASE_TO_LOWER=TRUE" -user '' -password '' -sql "$sql" 2>&1 || true
}
transfer() { printf '%s|%s|0|%s|0' "$1" "$2" "$3" > "$WORK/plugins/MatrixGrant/tp.txt"; sleep 0.4; }

run_platform() {
  local label="$1" source_dir="$2" mc_version="$3"
  local slug; slug="$(echo "$label" | tr -cs 'A-Za-z0-9._-' '-')"
  local work="$TMP_ROOT/$slug"; mkdir -p "$work"; WORK="$work"
  local port; port="$(free_port)"
  local player="W$(date +%s | tail -c 6 | tr -cd '0-9')$(printf '%s' "$slug" | tr -cd 'A-Za-z' | head -c 1)"; player="${player:0:16}"
  local server_log="$work/server-console.log" bot1="$work/bot-a1.log" bot2="$work/bot-a2.log" bot3="$work/bot-b.log"
  echo "===== ${label} 场景 A：三世界独立首次进入（${player}） ====="
  cp -a "$source_dir/." "$work/"
  rm -rf "$work/plugins" "$work/logs" "$work/config" "$work/world" "$work/world_nether" "$work/world_the_end" "$work/usercache.json" 2>/dev/null || true
  mkdir -p "$work/plugins/XrWarp"
  cp "$JAR" "$work/plugins/XrWarp.jar"
  if [ -n "${XRS_EXTRA_PLUGINS:-}" ]; then
    for jar in "$XRS_EXTRA_PLUGINS"/*.jar; do [ -f "$jar" ] && cp -a "$jar" "$work/plugins/"; done
  else
    build_matrix_plugin "$TMP_ROOT/MatrixGrant-built.jar"
    cp -a "$TMP_ROOT/MatrixGrant-built.jar" "$work/plugins/MatrixGrant.jar"
  fi
  python3 - "$work/server.properties" "$port" <<'PY'
import re, sys
path, port = sys.argv[1:]
t = open(path, encoding='utf-8').read()
def put(k, v):
    global t
    if re.search(r'^' + re.escape(k) + r'=', t, re.M): t = re.sub(r'^' + re.escape(k) + r'=.*$', f'{k}={v}', t, flags=re.M)
    else: t += f'\n{k}={v}\n'
for k, v in {'server-port': port, 'online-mode': 'false', 'enforce-secure-profile': 'false', 'max-players': '10',
    'spawn-protection': '0', 'allow-nether': 'true', 'allow-flight': 'true', 'gamemode': 'survival', 'difficulty': 'peaceful',
    'pause-when-empty-seconds': '0', 'view-distance': '4', 'simulation-distance': '4'}.items(): put(k, v)
open(path, 'w', encoding='utf-8').write(t)
PY
  printf 'eula=true\n' > "$work/eula.txt"
  write_configs "$work" false all
  start_server "$work"
  if ! wait_file_grep "$server_log" 'Done (' 120; then echo "服务端未在 120 秒内启动" >&2; tail -60 "$server_log" >&2; stop_server || true; return 1; fi
  sleep 2
  if ! grep -qa '按世界首次进入=3' "$server_log"; then echo "启动日志未识别 3 个 first-entry 世界" >&2; grep XrWarp "$server_log" | head -30 >&2; stop_server || true; return 1; fi
  echo "[${label}] 服务端启动并识别 3 个 first-entry 世界"
  start_bot "$port" "$player" "$mc_version" "$bot1" 110000 "$work/stop-a1"
  if ! wait_file_grep "$server_log" "${player} joined the game" 70; then echo "机器人未加入" >&2; cat "$bot1" >&2 || true; kill_bot; stop_server || true; return 1; fi
  if ! wait_grep_count "$bot1" '你第一次来到这个世界' 1 60; then echo "主世界首次进入未触发" >&2; tail -30 "$bot1" >&2; tail -30 "$server_log" >&2; kill_bot; stop_server || true; return 1; fi
  sleep 3
  local pos_world; pos_world="$(last_pos_of "$bot1" overworld)" || { echo '主世界无 POS' >&2; return 1; }
  assert_range "主世界世界首次进入" "$pos_world" 30 200 "$label"
  echo "[${label}] 主世界 first-entry PASS：${pos_world}"
  transfer "$player" world_nether 140
  if ! wait_grep_count "$bot1" '你第一次来到这个世界' 2 50; then echo "下界首次进入未触发" >&2; tail -25 "$bot1" >&2; tail -30 "$server_log" >&2; kill_bot; stop_server || true; return 1; fi
  sleep 3
  local pos_nether; pos_nether="$(last_pos_of "$bot1" the_nether)" || { echo '下界无 POS' >&2; return 1; }
  assert_range "下界世界首次进入" "$pos_nether" 30 110 "$label"
  echo "[${label}] 下界 first-entry PASS：${pos_nether}"
  transfer "$player" world 100; sleep 4
  if [ "$(grep -ac '你第一次来到这个世界' "$bot1" || true)" -ne 2 ]; then echo "回到主世界后重复触发 first-entry" >&2; kill_bot; stop_server || true; return 1; fi
  transfer "$player" world_nether 140; sleep 4
  if [ "$(grep -ac '你第一次来到这个世界' "$bot1" || true)" -ne 2 ]; then echo "再次进入下界后重复触发 first-entry" >&2; kill_bot; stop_server || true; return 1; fi
  echo "[${label}] 回主世界/再回下界不重复 PASS"
  transfer "$player" world_the_end 100
  if ! wait_grep_count "$bot1" '你第一次来到这个世界' 3 50; then echo "末地首次进入未触发" >&2; tail -25 "$bot1" >&2; tail -30 "$server_log" >&2; kill_bot; stop_server || true; return 1; fi
  sleep 3
  local pos_end; pos_end="$(last_pos_of "$bot1" the_end)" || { echo '末地无 POS' >&2; return 1; }
  assert_range "末地世界首次进入" "$pos_end" 30 200 "$label"
  echo "[${label}] 末地 first-entry PASS：${pos_end}"
  transfer "$player" world 100; sleep 4
  if [ "$(grep -ac '你第一次来到这个世界' "$bot1" || true)" -ne 3 ]; then echo "末地后回主世界重复触发" >&2; kill_bot; stop_server || true; return 1; fi
  # 退服重进：不重复提示
  kill_bot
  if ! wait_file_grep "$server_log" "${player} left the game" 25; then echo "机器人退服事件未出现" >&2; stop_server || true; return 1; fi
  local joins_before; joins_before="$(grep -ac "${player} joined the game" "$server_log" || true)"
  start_bot "$port" "$player" "$mc_version" "$bot2" 35000 "$work/stop-a2"
  local end=$(( $(date +%s) + 60 ))
  while [ "$(date +%s)" -lt "$end" ]; do [ "$(grep -ac "${player} joined the game" "$server_log" || true)" -gt "$joins_before" ] && break; sleep 0.5; done
  if [ "$(grep -ac "${player} joined the game" "$server_log" || true)" -le "$joins_before" ]; then echo "重进未加入" >&2; cat "$bot2" >&2 || true; kill_bot; stop_server || true; return 1; fi
  sleep 5
  if grep -qa '你第一次来到这个世界' "$bot2"; then echo "退服重进重复触发按世界首次进入" >&2; kill_bot; stop_server || true; return 1; fi
  echo "[${label}] 退服重进不重复 PASS"
  kill_bot
  stop_server || { echo "服务端未正常关闭" >&2; return 1; }
  check_server_log_clean "$server_log"
  local db_out
  db_out="$(query_db "$work" "SELECT world_name, visit_state, CAST(ROUND(pos_x) AS INT) AS x, CAST(ROUND(pos_y) AS INT) AS y, CAST(ROUND(pos_z) AS INT) AS z FROM xrwarp_world_visits ORDER BY world_name")"
  printf '%s\n' "$db_out" > "$work/world_visits.txt"
  python3 - "$work/world_visits.txt" "$pos_world" "$pos_nether" "$pos_end" <<'PY'
import re, sys
rows = {}
for line in open(sys.argv[1], encoding='utf-8'):
    parts = [p.strip() for p in line.split('|')]
    if len(parts) == 5 and re.fullmatch(r'-?\d+', parts[2]) and re.fullmatch(r'-?\d+', parts[4]):
        rows[parts[0]] = (parts[1], int(parts[2]), int(parts[3]), int(parts[4]))
actual = dict(zip(('world', 'world_nether', 'world_the_end'), [tuple(map(float, a.split())) for a in sys.argv[2:5]]))
for w in ('world', 'world_nether', 'world_the_end'):
    if w not in rows: raise SystemExit(f'world_visits 缺少 {w}：{rows}')
    st, x, y, z = rows[w]
    if st != 'DONE': raise SystemExit(f'{w} 状态不是 DONE：{rows[w]}')
    if not (0 <= x <= 10000) or not (0 <= z <= 10000): raise SystemExit(f'{w} 超出 0..10000：{rows[w]}')
    if w == 'world_nether' and not (30 <= y <= 110): raise SystemExit(f'{w} Y 超出 30..110：{rows[w]}')
    if w != 'world_nether' and not (30 <= y <= 200): raise SystemExit(f'{w} Y 超出 30..200：{rows[w]}')
    if any(abs(a - b) > 4 for a, b in zip((x, y, z), actual[w])): raise SystemExit(f'{w} 数据库坐标与实际落点不一致：{rows[w]} vs {actual[w]}')
if set(rows) != {'world', 'world_nether', 'world_the_end'}: raise SystemExit(f'出现多余记录：{rows}')
print('world_visits 数据库校验 PASS：' + ', '.join(f'{k}={v}' for k, v in sorted(rows.items())))
PY
  echo "[${label}] 场景 A 全部 PASS（H2 三世界 DONE，0 PENDING，坐标与机器人落点一致）"
  cp "$server_log" "$LOG_DIR/world-first-entry-${STAMP}-${slug}-A-server.log"
  cp "$bot1" "$LOG_DIR/world-first-entry-${STAMP}-${slug}-A-bot1.log"
  cp "$bot2" "$LOG_DIR/world-first-entry-${STAMP}-${slug}-A-bot2.log"
  cp "$work/world_visits.txt" "$LOG_DIR/world-first-entry-${STAMP}-${slug}-A-db.txt"

  echo "===== ${label} 场景 B：全服首登与按世界首次进入协调（新玩家） ====="
  rm -rf "$work/plugins/XrWarp/data" "$work/plugins/MatrixGrant/events.log" "$work/plugins/MatrixGrant/tp.txt" "$work/world" "$work/world_nether" "$work/world_the_end" "$work/usercache.json" 2>/dev/null || true
  rm -f "$server_log"
  local player2="Z$(date +%s | tail -c 6 | tr -cd '0-9')$(printf '%s' "$slug" | tr -cd 'A-Za-z' | head -c 1)"; player2="${player2:0:16}"
  write_configs "$work" true world
  start_server "$work"
  if ! wait_file_grep "$server_log" 'Done (' 120; then echo "场景 B 服务端未启动" >&2; tail -40 "$server_log" >&2; stop_server || true; return 1; fi
  sleep 10
  # 冷启动新世界按 0..10000 范围预热点池需要生成区块；等 join 点池真正有点再进新玩家，
  # 才能稳定验证“全服首登优先且只落一次”，而不是让登录预算超时后退回默认出生点。
  local pool_ready=0
  for _ in $(seq 1 45); do
    printf 'xrwarpadmin pool\n' >&3 2>/dev/null || true
    sleep 2
    if grep -aE '区域 join（.*队列=[1-9]' "$server_log" >/dev/null 2>&1; then pool_ready=1; break; fi
  done
  if [ "$pool_ready" -ne 1 ]; then
    echo "[${label}] join 点池 90 秒内未就绪" >&2
    grep -a '区域 join' "$server_log" | tail -3 >&2 || true
    stop_server || true
    return 1
  fi
  start_bot "$port" "$player2" "$mc_version" "$bot3" 45000 "$work/stop-b"
  if ! wait_file_grep "$server_log" "${player2} joined the game" 70; then echo "场景 B 机器人未加入" >&2; cat "$bot3" >&2 || true; kill_bot; stop_server || true; return 1; fi
  if ! wait_grep_count "$bot3" '你已在新世界安家' 1 55; then echo "场景 B 全服首登未触发" >&2; tail -25 "$bot3" >&2; tail -30 "$server_log" >&2; kill_bot; stop_server || true; return 1; fi
  sleep 4
  if grep -qa '你第一次来到这个世界' "$bot3"; then echo "场景 B 在全服首登后重复触发按世界首次进入" >&2; kill_bot; stop_server || true; return 1; fi
  local pos_join; pos_join="$(last_pos_of "$bot3" overworld)" || { echo '场景 B 无 POS' >&2; return 1; }
  assert_join_range "全服首登落点" "$pos_join" "$label-B"
  kill_bot
  stop_server || { echo "场景 B 服务端未正常关闭" >&2; return 1; }
  check_server_log_clean "$server_log"
  local db_out2
  db_out2="$(query_db "$work" "SELECT world_name, visit_state, CAST(ROUND(pos_x) AS INT) AS x, CAST(ROUND(pos_y) AS INT) AS y, CAST(ROUND(pos_z) AS INT) AS z FROM xrwarp_world_visits ; SELECT record_state, CAST(ROUND(pos_x) AS INT) AS x, CAST(ROUND(pos_y) AS INT) AS y, CAST(ROUND(pos_z) AS INT) AS z FROM xrwarp_first_join")"
  printf '%s\n' "$db_out2" > "$work/scenario-b-db.txt"
  python3 - "$work/scenario-b-db.txt" "$pos_join" <<'PY'
import re, sys
text = open(sys.argv[1], encoding='utf-8').read()
rows = {}
for line in text.splitlines():
    parts = [p.strip() for p in line.split('|')]
    if len(parts) == 5 and parts[0] == 'world' and parts[1] == 'DONE':
        rows['world'] = tuple(int(parts[i]) for i in (2, 3, 4))
    if len(parts) == 4 and parts[0] == 'DONE':
        rows['first_join'] = tuple(int(parts[i]) for i in (1, 2, 3))
if 'world' not in rows or 'first_join' not in rows: raise SystemExit(f'场景 B 数据库缺少 DONE 记录：{text}')
w, f = rows['world'], rows['first_join']
if any(abs(a - b) > 5 for a, b in zip(w, f)): raise SystemExit(f'场景 B world_visits 与 first_join 坐标不一致：{w} vs {f}')
px, py, pz = map(float, sys.argv[2].split())
if any(abs(a - b) > 5 for a, b in zip((px, py, pz), f)): raise SystemExit(f'场景 B 实际落点与数据库不一致：{sys.argv[2]} vs {f}')
print(f'场景 B 数据库校验 PASS：first_join={f} world_visits={w} 实际={sys.argv[2]}')
PY
  echo "[${label}] 场景 B PASS（全服首登一次、同世界不二次传送、坐标一致）"
  cp "$server_log" "$LOG_DIR/world-first-entry-${STAMP}-${slug}-B-server.log"
  cp "$bot3" "$LOG_DIR/world-first-entry-${STAMP}-${slug}-B-bot.log"
  cp "$work/scenario-b-db.txt" "$LOG_DIR/world-first-entry-${STAMP}-${slug}-B-db.txt"
  rm -rf "$work"
}
IFS=';' read -ra ITEMS <<< "$MATRIX"
for item in "${ITEMS[@]}"; do
  [ -n "$item" ] || continue
  IFS='|' read -r label source_dir mc_version <<< "$item"
  [ -d "$source_dir" ] || { echo "XRS_MATRIX 目录不存在：${source_dir}" >&2; exit 2; }
  run_platform "$label" "$source_dir" "$mc_version"
done
rm -rf "$TMP_ROOT"
echo "按世界首次进入实机矩阵全部 PASS（平台：${MATRIX}）"
