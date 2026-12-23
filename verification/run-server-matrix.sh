#!/usr/bin/env bash
# Paper 26.4 / Folia 26.3 真实服务端验收矩阵（真实客户端 minecraft 26.4/26.3 + 控制台 FIFO）。
#
# 用法：
#   XRS_MATRIX="Paper-26.4|/path/to/paper264|26.4;Folia-26.3|/path/to/folia263|26.3" \
#     bash verification/run-server-matrix.sh
# 未设置 XRS_MATRIX 时使用本机已准备的测试服：
#   /home/user/tools/server264（Paper 26.4-53）与 /home/user/xrs-test-folia（Folia 26.3-8）
# 客户端目录默认 /home/user/.minecraft-real，可用 XRS_CLIENT_DIR 覆盖；缺少真实客户端时失败关闭，不伪造。
# 每个测试服在独立临时副本中运行，不修改原测试服目录与存档；每项结果写入 verification/logs/。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
VERSION="$(python3 -c "import xml.etree.ElementTree as ET; ns={'m':'http://maven.apache.org/POM/4.0.0'}; print(ET.parse('pom.xml').getroot().find('m:version', ns).text)")"
JAR="$ROOT/target/XrWarp-${VERSION}.jar"
if [ ! -f "$JAR" ]; then
  echo "缺少 ${JAR}，先运行 mvn -B package" >&2
  exit 2
fi
# 无头 CI 环境（无真实 Minecraft 客户端）自动切换到固定校验和的官方 Paper/Folia 无头烟测矩阵。
if [ "${XRS_HEADLESS_CI:-0}" = "1" ] || { [ "${CI:-}" = "true" ] && [ ! -d "${XRS_CLIENT_DIR:-/home/user/.minecraft-real}" ]; }; then
  exec bash "$ROOT/verification/run-ci-server-matrix.sh"
fi
CLIENT_DIR="${XRS_CLIENT_DIR:-/home/user/.minecraft-real}"
if [ ! -d "$CLIENT_DIR" ]; then
  echo "缺少真实 Minecraft 客户端目录（XRS_CLIENT_DIR=${CLIENT_DIR}），无法执行玩家交互验证" >&2
  exit 2
fi
JAVA_BIN="${XRS_MATRIX_JAVA:-}"
if [ -z "$JAVA_BIN" ]; then
  if [ -x /home/user/tools/jdk-25.0.5+8/bin/java ]; then
    JAVA_BIN=/home/user/tools/jdk-25.0.5+8/bin/java
  else
    JAVA_BIN="$(command -v java)"
  fi
fi
build_matrix_plugin() {
  local out="$1"
  [ -f "$out" ] && return 0
  bash "$ROOT/verification/build-matrix-plugin.sh" "$out" >/dev/null
}

MATRIX="${XRS_MATRIX:-Paper-26.4|/home/user/tools/server264|26.4;Folia-26.3|/home/user/xrs-test-folia|26.3}"
LOG_DIR="$ROOT/verification/logs"
mkdir -p "$LOG_DIR"
STAMP="$(date +%Y%m%d-%H%M%S)"
TMP_ROOT="$(mktemp -d "${TMPDIR:-/tmp}/xrwarp-matrix.XXXXXX")"
echo "XrWarp ${VERSION} 服务端矩阵开始；临时目录 ${TMP_ROOT}"

# 启动 :99 Xvfb（如果已有则复用）
if [ -z "${DISPLAY:-}" ]; then export DISPLAY=:99; fi
if ! xdpyinfo -display "$DISPLAY" >/dev/null 2>&1; then
  Xvfb "$DISPLAY" -screen 0 1280x720x24 >/dev/null 2>&1 &
  XVFB_PID=$!
  sleep 1
fi

free_port() {
  python3 - <<'PY'
import socket
s=socket.socket(); s.bind(('127.0.0.1',0)); print(s.getsockname()[1]); s.close()
PY
}

cat > "$TMP_ROOT/rcon.py" <<'PY'
import socket, struct, sys, time

def recvexact(s, n):
    b = b''
    while len(b) < n:
        c = s.recv(n - len(b))
        if not c:
            raise EOFError
        b += c
    return b

def readpkt(s):
    ln = struct.unpack('<i', recvexact(s, 4))[0]
    d = recvexact(s, ln)
    pid, ptype = struct.unpack('<ii', d[:8])
    return pid, ptype, d[8:-2].decode('utf-8', 'ignore')

def main():
    port = int(sys.argv[1]); password = sys.argv[2]; commands = sys.argv[3:]
    deadline = time.time() + 10
    while True:
        try:
            s = socket.create_connection(('127.0.0.1', port), timeout=3)
            break
        except OSError:
            if time.time() > deadline: raise
            time.sleep(0.2)
    body = password.encode() + b'\x00\x00'
    pkt = struct.pack('<ii', 1, 3) + body
    s.sendall(struct.pack('<i', len(pkt)) + pkt)
    readpkt(s)
    out = []
    for i, c in enumerate(commands, start=2):
        b = c.encode() + b'\x00\x00'
        pkt = struct.pack('<ii', i, 2) + b
        s.sendall(struct.pack('<i', len(pkt)) + pkt)
        chunks = []
        s.settimeout(1.0)
        end = time.time() + (3.5 if c.startswith(('xrwarpadmin reload', 'xrwarpadmin status')) else 1.8)
        while time.time() < end:
            try:
                _, _, payload = readpkt(s)
                chunks.append(payload)
            except socket.timeout:
                if chunks: break
            except EOFError:
                break
        out.append('\n'.join(x for x in chunks if x))
        time.sleep(0.4)
    s.close()
    for c, r in zip(commands, out):
        print('>>> ' + c)
        print(r)
main()
PY

start_client() {
  local version="$1" port="$2" player="$3" log="$4" script="$5"
  local template
  if [[ "$version" == 26.4* ]] && [ -f "$CLIENT_DIR/launch_r23_paper.sh" ]; then
    template="$CLIENT_DIR/launch_r23_paper.sh"
  elif [ -f "$CLIENT_DIR/launch_r23_folia.sh" ]; then
    template="$CLIENT_DIR/launch_r23_folia.sh"
  else
    echo "缺少与 ${version} 匹配的真实客户端启动脚本" >&2
    return 1
  fi
  sed -E \
    -e "s/^export DISPLAY=.*/export DISPLAY=${DISPLAY}/" \
    -e "s/127\.0\.0\.1:[0-9]+/127.0.0.1:${port}/g" \
    -e "s#/home/user/\.minecraft-real/client_[A-Za-z0-9_]*\.log#${log}#g" \
    -e 's#^([^ ]*/bin/java )#exec \1#' \
    "$template" > "$script"
  chmod +x "$script"
  DISPLAY="$DISPLAY" bash "$script" "$player" >/dev/null 2>&1 &
  CLIENT_PID=$!
}

wait_file_grep() {
  local file="$1" pattern="$2" timeout="$3"
  local end=$(( $(date +%s) + timeout ))
  while [ "$(date +%s)" -lt "$end" ]; do
    if [ -f "$file" ] && grep -q "$pattern" "$file"; then return 0; fi
    sleep 0.5
  done
  return 1
}

wait_grep_count() {
  local file="$1" pattern="$2" min="$3" timeout="$4"
  local end=$(( $(date +%s) + timeout ))
  while [ "$(date +%s)" -lt "$end" ]; do
    if [ -f "$file" ] && [ "$(grep -c "$pattern" "$file" 2>/dev/null || true)" -ge "$min" ]; then return 0; fi
    sleep 0.5
  done
  return 1
}

send_chat() {
  local command="$1"
  local win=""
  # 无窗口管理器的 Xvfb 下 xdotool search --onlyvisible / getactivewindow 可能不可用，
  # 直接按窗口标题从 X 树查找客户端窗口，并优先用 getwindowfocus 兜底。
  win="$(DISPLAY="$DISPLAY" xwininfo -root -tree 2>/dev/null | sed -n 's/^ *\(0x[0-9a-f]*\) "Minecraft 26\..*/\1/p' | head -1 || true)"
  if [ -z "$win" ]; then
    win="$(DISPLAY="$DISPLAY" xdotool search --name 'Minecraft' 2>/dev/null | tail -1 || true)"
  fi
  if [ -z "$win" ]; then
    win="$(DISPLAY="$DISPLAY" xdotool getwindowfocus 2>/dev/null || true)"
  fi
  if [ -z "$win" ]; then
    echo "未找到 Minecraft 客户端窗口，无法发送命令：$command" >&2
    return 1
  fi
  DISPLAY="$DISPLAY" xdotool windowfocus --sync "$win" 2>/dev/null || true
  DISPLAY="$DISPLAY" xdotool windowactivate --sync "$win" 2>/dev/null || true
  sleep 0.5
  DISPLAY="$DISPLAY" xdotool key --window "$win" t
  sleep 0.5
  DISPLAY="$DISPLAY" xdotool type --window "$win" --delay 30 "$command"
  sleep 0.3
  DISPLAY="$DISPLAY" xdotool key --window "$win" Return
  sleep 0.5
}

run_one() {
  local label="$1" source_dir="$2" mc_version="$3"
  local slug; slug="$(echo "$label" | tr -cs 'A-Za-z0-9._-' '-')"
  local work="$TMP_ROOT/$slug"
  local port rcon_port player
  port="$(free_port)"; rcon_port="$(free_port)"
  player="$(printf 'M%s%s' "$(date +%s | tail -c 6)" "${slug:0:1}" | tr -cd 'A-Za-z0-9')"
  player="${player:0:16}"
  local server_log="$work/server-console.log"
  local client_log="$work/client-1.log"
  local client_log2="$work/client-2.log"
  local rcon_password="xrwarp_matrix_rcon"
  echo "===== ${label} (source=${source_dir}, port=${port}, player=${player}) ====="
  mkdir -p "$work"
  cp -a "$source_dir/." "$work/"
  rm -rf "$work/plugins" "$work/logs" "$work/config" "$work/world/playerdata" "$work/world/advancements" "$work/world/stats" 2>/dev/null || true
  mkdir -p "$work/plugins/XrWarp"
  cp "$JAR" "$work/plugins/XrWarp.jar"
  if [ -n "${XRS_EXTRA_PLUGINS:-}" ]; then
    for jar in "$XRS_EXTRA_PLUGINS"/*.jar; do
      [ -f "$jar" ] && cp -a "$jar" "$work/plugins/"
    done
  else
    build_matrix_plugin "$TMP_ROOT/MatrixGrant-built.jar"
    cp -a "$TMP_ROOT/MatrixGrant-built.jar" "$work/plugins/MatrixGrant.jar"
  fi
  local server_jar="$work/paper.jar"
  [ -f "$server_jar" ] || server_jar="$work/folia.jar"
  [ -f "$server_jar" ] || server_jar="$work/server.jar"
  local level_name
  level_name="$(grep -E '^level-name=' "$work/server.properties" | tail -1 | cut -d= -f2-)"
  [ -n "$level_name" ] || level_name=world
  python3 - "$work/server.properties" "$port" "$rcon_port" "$rcon_password" <<'PY'
import re, sys
path, port, rcon_port, rcon_pw = sys.argv[1:]
text = open(path, encoding='utf-8').read()
def put(k, v):
    global text
    if re.search(r'^' + re.escape(k) + r'=', text, re.M):
        text = re.sub(r'^' + re.escape(k) + r'=.*$', f'{k}={v}', text, flags=re.M)
    else:
        text += f'\n{k}={v}\n'
for k, v in {
    'server-port': port, 'online-mode': 'false', 'enforce-secure-profile': 'false',
    'enable-rcon': 'true', 'rcon.port': rcon_port, 'rcon.password': rcon_pw,
    'max-players': '10', 'spawn-protection': '0', 'allow-nether': 'false',
    'allow-flight': 'true', 'gamemode': 'survival', 'difficulty': 'peaceful',
    'pause-when-empty-seconds': '0'
}.items():
    put(k, v)
open(path, 'w', encoding='utf-8').write(text)
PY
  printf 'eula=true\n' > "$work/eula.txt"
  # 生成矩阵配置：保留默认结构，只缩小采样范围和关闭动画以便自动化等待；
  # 首次进服/随机传送/权限/跨服路径均为真实插件逻辑。
  # 真实客户端日志只固化聊天栏文本，故矩阵显式将提示位置切到 chat 以验证文案；
  # 默认 actionbar 及 chat/title 三种位置由 MessagesDisplayTest 与默认资源断言覆盖。
  python3 - "$ROOT/src/main/resources/config.yml" "$work/plugins/XrWarp/config.yml" "$level_name" <<'PY'
import os, re, sys
src, dst, level = sys.argv[1:]
text = open(src, encoding='utf-8').read()
def change(pattern, repl, count=1):
    global text
    text, n = re.subn(pattern, repl, text, count=count, flags=re.M)
    if n == 0:
        raise SystemExit(f'配置模板未匹配：{pattern}')
change(r'^(\s*auto-server:\s*)true$', r'\g<1>false')
change(r'^(\s*position:\s*)actionbar$', r'\g<1>chat')
change(r'^(\s*join:\s*)$', r'\1')  # no-op anchor
change(r'^(\s*world:\s*)world$', r'\g<1>' + level, count=1)
change(r'^(\s*min-x:\s*)0$', r'\g<1>-350', count=1)
change(r'^(\s*max-x:\s*)10000$', r'\g<1>350', count=1)
change(r'^(\s*min-z:\s*)0$', r'\g<1>-350', count=1)
change(r'^(\s*max-z:\s*)10000$', r'\g<1>350', count=1)
change(r'^(\s*min-y:\s*)30$', r'\g<1>-64', count=1)
change(r'^(\s*max-y:\s*)200$', r'\g<1>280', count=1)
change(r'^(\s*default-world:\s*)world$', r'\g<1>' + level)
text, n1 = re.subn(r'(^search:\n(?:.*\n)*?  min-y:\s*)30\b', r'\g<1>-64', text, count=1, flags=re.M)
text, n2 = re.subn(r'(^search:\n(?:.*\n)*?  max-y:\s*)200\b', r'\g<1> 280', text, count=1, flags=re.M)
if n1 != 1 or n2 != 1:
    raise SystemExit(f'search min-y/max-y 模板未匹配：{n1}/{n2}')
change(r'^(\s*cooldown-seconds:\s*)30$', r'\g<1>0')
# disable animation block specifically (first animation enabled after animation key)
text = text.replace('  animation:\n    # 是否启用随机传送动画。false 时 RTP 保持原来的瞬间传送。\n    enabled: true',
                    '  animation:\n    # 是否启用随机传送动画。false 时 RTP 保持原来的瞬间传送。\n    enabled: false')
if os.environ.get('XRS_POOL_ENABLED', '1') == '0':
    old_pool = '  pool:\n    # 是否启用后台预检点池；false 时 RTP 与首次进服都现场搜索。\n    enabled: true'
    new_pool = '  pool:\n    # 是否启用后台预检点池；false 时 RTP 与首次进服都现场搜索。\n    enabled: false'
    if old_pool not in text:
        raise SystemExit('无法关闭 RTP 点池用于实时搜索基准')
    text = text.replace(old_pool, new_pool, 1)
text = text.replace('  worlds:\n    world:', f'  worlds:\n    {level}:')
text = text.replace('      world: world\n', f'      world: {level}\n', 1)
# join range exact block (first occurrence under join is already altered above for min-distance/max-distance)
# 跨服：启用本地代理提交路径，但本环境没有代理，只验证命令权限与提交结果提示。
text = text.replace('cross-server:\n  # 是否启用跨服传送；关闭后 /xrwarp send 会提示未启用。\n  enabled: false',
                    'cross-server:\n  # 是否启用跨服传送；关闭后 /xrwarp send 会提示未启用。\n  enabled: true')
text = text.replace('  server-id: server-1', '  server-id: server-1')
text = text.replace('  allowed-servers: []', '  allowed-servers:\n    - server-2')
text = text.replace('  request-cooldown-seconds: 5', '  request-cooldown-seconds: 0')
text = text.replace('  request-timeout-seconds: 5.0', '  request-timeout-seconds: 1.5')
open(dst, 'w', encoding='utf-8').write(text)
PY
  # 2.3.3+ 起 RTP 范围/高度在 worlds.yml 每世界块中配置；矩阵使用已预生成的世界中心小范围，
  # 避免冷区块搜索超时，同时保持真实的搜索/复检/延迟倒计时/RTP 全流程。
  # 以仓库默认模板为起点生成 worlds.yml（旧测试服的旧格式/无文件不作为输入）。
  cp "$ROOT/src/main/resources/worlds.yml" "$work/plugins/XrWarp/worlds.yml"
  python3 - "$work/plugins/XrWarp/worlds.yml" "$level_name" <<'PY'
import re, sys
path, level = sys.argv[1:]
lines = open(path, encoding='utf-8').read().splitlines()
out = []
in_world = False
for line in lines:
    if re.match(r'^' + re.escape(level) + r':\s*$', line):
        in_world = True
        out.append(line)
        continue
    if in_world and line and not line.startswith((' ', '\t')):
        in_world = False
    if in_world:
        if re.match(r'^\s+rtp-min-x:\s*', line):
            line = re.sub(r'(rtp-min-x:\s*).*$', r'\g<1>-350', line)
        elif re.match(r'^\s+rtp-max-x:\s*', line):
            line = re.sub(r'(rtp-max-x:\s*).*$', r'\g<1>350', line)
        elif re.match(r'^\s+rtp-min-z:\s*', line):
            line = re.sub(r'(rtp-min-z:\s*).*$', r'\g<1>-350', line)
        elif re.match(r'^\s+rtp-max-z:\s*', line):
            line = re.sub(r'(rtp-max-z:\s*).*$', r'\g<1>350', line)
        elif re.match(r'^\s+rtp-min-y:\s*', line):
            line = re.sub(r'(rtp-min-y:\s*).*$', r'\g<1>-64', line)
        elif re.match(r'^\s+rtp-max-y:\s*', line):
            line = re.sub(r'(rtp-max-y:\s*).*$', r'\g<1>280', line)
    out.append(line)
open(path, 'w', encoding='utf-8').write('\n'.join(out) + '\n')
PY
  mkfifo "$work/console.in"
  exec 3<>"$work/console.in"
  ( cd "$work" && exec "$JAVA_BIN" -Xms512M -Xmx2G -jar "$(basename "$server_jar")" --nogui < "$work/console.in" > "$server_log" 2>&1 ) &
  local server_pid=$!
  SERVER_PID="$server_pid"
  console_cmd() { printf '%s\n' "$1" >&3; sleep 0.6; }
  entity_pos() {
    local line x y z
    if [ "$IS_FOLIA" = 1 ]; then
      # Folia 26.3 控制台不提供 /data 查询；读取测试桥在 PlayerJoin/PlayerTeleportEvent 中记录的实际坐标。
      local end=$(( $(date +%s) + 6 ))
      while [ "$(date +%s)" -lt "$end" ]; do
        if [ -s "$work/plugins/MatrixGrant/events.log" ]; then
          line="$(grep -F "POSITION $player " "$work/plugins/MatrixGrant/events.log" | tail -1 || true)"
          if [ -n "$line" ]; then
            read -r _ _ x y z _ <<< "$line"
            echo "$player has the following entity data: [$x, $y, $z]"
            return 0
          fi
        fi
        sleep 0.2
      done
      return 1
    fi
    local start_line; start_line="$(wc -l < "$server_log")"
    printf 'data get entity %s Pos\n' "$player" >&3
    local end=$(( $(date +%s) + 6 ))
    while [ "$(date +%s)" -lt "$end" ]; do
      line="$(tail -n +$((start_line + 1)) "$server_log" | grep -F "$player has the following entity data:" | tail -1 || true)"
      if [ -n "$line" ]; then echo "$line"; return 0; fi
      sleep 0.2
    done
    return 1
  }
  if ! wait_file_grep "$server_log" 'Done (' 120; then
    echo "服务端未在 120 秒内启动：" >&2
    tail -60 "$server_log" >&2
    kill "$server_pid" 2>/dev/null || true
    return 1
  fi
  sleep 2
  IS_FOLIA=0
  if grep -q 'Loading Folia' "$server_log"; then IS_FOLIA=1; fi
  echo "[${label}] 服务端已启动：$(grep -m1 'Done (' "$server_log")"

  start_client "$mc_version" "$port" "$player" "$client_log" "$work/launch-client-1.sh"
  local client_pid="$CLIENT_PID"
  if ! wait_file_grep "$server_log" "${player} joined the game" 60; then
    echo "客户端未在 60 秒内加入 ${label}" >&2
    tail -40 "$client_log" >&2 || true
    kill "$client_pid" 2>/dev/null || true; kill "$server_pid" 2>/dev/null || true
    return 1
  fi
  sleep 2
  console_cmd "op $player"
  if ! wait_file_grep "$client_log" '你已在新世界安家' 20; then
    echo "首次进服落点提示未出现" >&2
    grep -E '\[CHAT\]' "$client_log" | tail -20 >&2 || true
    kill "$client_pid" 2>/dev/null || true; kill "$server_pid" 2>/dev/null || true
    return 1
  fi
  echo "[${label}] 首次进服落点 PASS：$(grep -m1 '你已在新世界安家' "$client_log" | tail -1)"
  send_chat "/xrwarp"
  if ! wait_file_grep "$client_log" '随机传送；' 10; then
    echo "命令可见性断言失败：/xrwarp 用法提示未出现" >&2
    grep -E '\[CHAT\]' "$client_log" | tail -15 >&2 || true
    kill "$client_pid" 2>/dev/null || true; kill "$server_pid" 2>/dev/null || true
    return 1
  fi
  echo "[${label}] 命令可见性 PASS（/xrwarp 用法提示可见）"
  local before_pos after_pos
  before_pos="$(entity_pos || true)"

  send_chat "/xrwarp rtp"
  if ! wait_file_grep "$client_log" '已随机传送到' 60; then
    echo "随机传送未在 60 秒内完成" >&2
    grep -E '\[CHAT\]' "$client_log" | tail -25 >&2 || true
    tail -40 "$server_log" >&2
    kill "$client_pid" 2>/dev/null || true; kill "$server_pid" 2>/dev/null || true
    return 1
  fi
  after_pos="$(entity_pos || true)"
  echo "[${label}] RTP PASS：$(grep '已随机传送到' "$client_log" | tail -1)"
  echo "[${label}] RTP 坐标变化 PASS：before=${before_pos} after=${after_pos}"
  if [ "$before_pos" = "$after_pos" ]; then
    echo "RTP 前后实体坐标未变化" >&2
    kill "$client_pid" 2>/dev/null || true; kill "$server_pid" 2>/dev/null || true
    return 1
  fi
  console_cmd "xrwarpadmin rtpstats"
  if ! wait_file_grep "$server_log" "RTP 搜索统计" 8; then
    echo "管理员 rtpstats 输出异常" >&2
    kill "$client_pid" 2>/dev/null || true; kill "$server_pid" 2>/dev/null || true
    return 1
  fi
  local repeat="${XRS_RTP_REPEAT:-1}"
  if [ "$repeat" -gt 1 ]; then
    local i success_count
    for i in $(seq 2 "$repeat"); do
      success_count="$(grep -c '已随机传送到' "$client_log" 2>/dev/null || true)"
      send_chat "/xrwarp rtp"
      if ! wait_grep_count "$client_log" '已随机传送到' $((success_count + 1)) 60; then
        echo "第 ${i} 次 RTP 未在 60 秒内完成" >&2
        grep -E '\[CHAT\]' "$client_log" | tail -15 >&2 || true
        kill "$client_pid" 2>/dev/null || true; kill "$server_pid" 2>/dev/null || true
        return 1
      fi
    done
    console_cmd "xrwarpadmin rtpstats"
    if ! wait_file_grep "$server_log" "RTP 搜索统计" 8; then
      echo "多次 RTP 后 rtpstats 输出异常" >&2
      kill "$client_pid" 2>/dev/null || true; kill "$server_pid" 2>/dev/null || true
      return 1
    fi
  fi

  # P1-01 实机回归：延迟 >0 的每世界 RTP 必须经过倒计时并重新复检目标区块后成功。
  python3 - "$work/plugins/XrWarp/worlds.yml" "$level_name" <<'PY'
import re, sys
path, level = sys.argv[1:]
text = open(path, encoding='utf-8').read()
lines = text.splitlines(keepends=True)
in_world = False
changed = False
out = []
for line in lines:
    if re.match(r'^' + re.escape(level) + r':\s*$', line):
        in_world = True
        out.append(line)
        continue
    if in_world and line and not line.startswith((' ', '\t')):
        in_world = False
    if in_world and not changed and re.match(r'^\s+(?:rtp-)?teleport-delay-seconds:\s*0\s*$', line):
        line = re.sub(r'((?:rtp-)?teleport-delay-seconds:\s*)0', r'\g<1>2', line, count=1)
        changed = True
    out.append(line)
if not changed:
    # 兼容平铺/缩进差异的旧迁移文件：只改第一处并确认存在
    text2 = ''.join(out)
    text2, n = re.subn(r'(?m)^(\s*(?:rtp-)?teleport-delay-seconds:\s*)0\s*$', r'\g<1>2', text2, count=1)
    if n != 1:
        raise SystemExit('无法在 worlds.yml 中定位 (rtp-)teleport-delay-seconds: 0')
    open(path, 'w', encoding='utf-8').write(text2)
else:
    open(path, 'w', encoding='utf-8').write(''.join(out))
PY
  console_cmd "xrwarpadmin reload"
  if ! wait_file_grep "$server_log" "已重载" 15; then
    echo "延迟 RTP 测试前 reload 失败" >&2
    kill "$client_pid" 2>/dev/null || true; kill "$server_pid" 2>/dev/null || true
    return 1
  fi
  local success_before countdown_before delay_started
  success_before="$(grep -c '已随机传送到' "$client_log" 2>/dev/null || true)"
  countdown_before="$(grep -c '随机传送将在' "$client_log" 2>/dev/null || true)"
  delay_started="$(date +%s)"
  send_chat "/xrwarp rtp"
  if ! wait_grep_count "$client_log" '随机传送将在' $((countdown_before + 1)) 60; then
    echo "延迟 RTP 未出现倒计时提示" >&2
    grep -E '\[CHAT\]' "$client_log" | tail -10 >&2 || true
    kill "$client_pid" 2>/dev/null || true; kill "$server_pid" 2>/dev/null || true
    return 1
  fi
  if ! wait_grep_count "$client_log" '已随机传送到' $((success_before + 1)) 60; then
    echo "延迟 RTP 未在 60 秒内完成" >&2
    grep -E '\[CHAT\]' "$client_log" | tail -15 >&2 || true
    kill "$client_pid" 2>/dev/null || true; kill "$server_pid" 2>/dev/null || true
    return 1
  fi
  local delay_elapsed=$(( $(date +%s) - delay_started ))
  if [ "$delay_elapsed" -lt 2 ]; then
    echo "延迟 RTP 提前完成（${delay_elapsed}s），倒计时未真实生效" >&2
    kill "$client_pid" 2>/dev/null || true; kill "$server_pid" 2>/dev/null || true
    return 1
  fi
  echo "[${label}] 延迟 RTP PASS（2s 倒计时，实测等待 ${delay_elapsed}s）：$(grep '已随机传送到' "$client_log" | tail -1)"

  send_chat "/xrwarp send $player server-2"
  if ! wait_file_grep "$client_log" "没有跨服传送权限" 10; then
    echo "未显式授权的 OP 未被拒绝跨服 send" >&2
    grep -E '\[CHAT\]' "$client_log" | tail -20 >&2 || true
    kill "$client_pid" 2>/dev/null || true; kill "$server_pid" 2>/dev/null || true
    return 1
  fi
  echo "[${label}] 未显式授权 OP 的 send 拒绝 PASS"
  mkdir -p "$work/plugins/MatrixGrant"
  printf '%s\n' "$player" > "$work/plugins/MatrixGrant/grant.txt"
  if ! wait_file_grep "$server_log" "granted xrwarp.crossserver to $player" 10; then
    echo "测试权限桥未授予 xrwarp.crossserver（确认 XRS_EXTRA_PLUGINS 内含 MatrixGrant.jar）" >&2
    kill "$client_pid" 2>/dev/null || true; kill "$server_pid" 2>/dev/null || true
    return 1
  fi
  sleep 1
  send_chat "/xrwarp send $player server-2"
  if ! wait_file_grep "$client_log" "提交传送到 server-2" 15; then
    echo "跨服 send 本地提交提示未出现" >&2
    grep -E '\[CHAT\]' "$client_log" | tail -20 >&2 || true
    kill "$client_pid" 2>/dev/null || true; kill "$server_pid" 2>/dev/null || true
    return 1
  fi
  echo "[${label}] 显式授权后 send PASS：$(grep '提交传送到 server-2' "$client_log" | tail -1)"

  console_cmd "xrwarpadmin status"
  if ! wait_file_grep "$server_log" "XrWarp 状态" 8; then
    echo "管理员 status 输出异常" >&2
    kill "$client_pid" 2>/dev/null || true; kill "$server_pid" 2>/dev/null || true
    return 1
  fi
  local reload_before
  reload_before="$(grep -c '已重载' "$server_log" 2>/dev/null || true)"
  console_cmd "xrwarpadmin reload"
  if ! wait_grep_count "$server_log" '已重载' $((reload_before + 1)) 15; then
    echo "管理员 reload 输出异常" >&2
    kill "$client_pid" 2>/dev/null || true; kill "$server_pid" 2>/dev/null || true
    return 1
  fi
  grep -E "XrWarp 状态|已重载|RTP 搜索统计|搜索：|区块：|候选：|耗时：|背压：" "$server_log" | tail -24 > "$work/admin.txt"
  echo "[${label}] admin status/reload PASS"

  # 断线重进：同一玩家第二次进服不得再触发首次落点，位置应保持上次落点（服务端 last location）。
  kill "$client_pid" 2>/dev/null || true
  wait "$client_pid" 2>/dev/null || true
  if ! wait_file_grep "$server_log" "${player} left the game" 20; then
    echo "客户端退服事件未出现" >&2
    kill "$server_pid" 2>/dev/null || true
    return 1
  fi
  local joins_before second_join_line
  joins_before="$(grep -c "${player} joined the game" "$server_log" || true)"
  start_client "$mc_version" "$port" "$player" "$client_log2" "$work/launch-client-2.sh"
  local client2_pid="$CLIENT_PID"
  local end=$(( $(date +%s) + 60 ))
  while [ "$(date +%s)" -lt "$end" ]; do
    if [ "$(grep -c "${player} joined the game" "$server_log" || true)" -gt "$joins_before" ]; then break; fi
    sleep 0.5
  done
  second_join_line="$(grep "${player} joined the game" "$server_log" | tail -1 || true)"
  if [ -z "$second_join_line" ] || [ "$(grep -c "${player} joined the game" "$server_log" || true)" -le "$joins_before" ]; then
    echo "重进未成功加入" >&2
    tail -30 "$client_log2" >&2 || true
    kill "$client2_pid" 2>/dev/null || true; kill "$server_pid" 2>/dev/null || true
    return 1
  fi
  sleep 3
  if grep -q '你已在新世界安家' "$client_log2"; then
    echo "重进错误地重复触发首次进服落点" >&2
    kill "$client2_pid" 2>/dev/null || true; kill "$server_pid" 2>/dev/null || true
    return 1
  fi
  echo "[${label}] 退服重进 PASS（无重复首次落点提示）"

  kill "$client2_pid" 2>/dev/null || true
  wait "$client2_pid" 2>/dev/null || true
  sleep 1
  printf 'stop\n' >&3
  exec 3>&-
  local stop_end=$(( $(date +%s) + 60 ))
  while kill -0 "$server_pid" 2>/dev/null && [ "$(date +%s)" -lt "$stop_end" ]; do sleep 0.5; done
  if kill -0 "$server_pid" 2>/dev/null; then
    echo "服务端未在 60 秒内正常关闭" >&2
    kill "$server_pid" 2>/dev/null || true
    return 1
  fi
  if grep -nE 'Exception|ERROR|SEVERE|ThreadAccess|调度失败|未处理异常|Error occurred while enabling|Could not load' "$server_log" | head -20 | grep -q .; then
    echo "服务端日志存在异常/错误：" >&2
    grep -nE 'Exception|ERROR|SEVERE|ThreadAccess|调度失败|未处理异常|Error occurred while enabling|Could not load' "$server_log" | head -30 >&2
    return 1
  fi
  local db="$work/plugins/XrWarp/data/xrwarp.mv.db"
  if [ ! -s "$db" ]; then
    echo "首次进服 H2 数据库未落盘：$db" >&2
    return 1
  fi
  local db_out db_count
  db_out="$("$JAVA_BIN" -cp "$JAR" org.h2.tools.Shell -url "jdbc:h2:file:$work/plugins/XrWarp/data/xrwarp;MODE=MySQL;DATABASE_TO_LOWER=TRUE" -user '' -password '' -sql "SELECT COUNT(*) AS C FROM xrwarp_first_join WHERE record_state='DONE'" 2>&1 || true)"
  db_count="$(printf '%s\n' "$db_out" | grep -E '^[0-9]+$' | tail -1 || true)"
  if [ -z "$db_count" ] || [ "$db_count" -lt 1 ]; then
    echo "首次进服 DONE 记录校验失败：" >&2
    printf '%s\n' "$db_out" >&2
    return 1
  fi
  echo "[${label}] 正常退服 PASS；首登 DONE 行数=${db_count}；H2=$(stat -c%s "$db") 字节"
  cp "$server_log" "$LOG_DIR/server-matrix-${STAMP}-${slug}-server.log"
  grep -E '\[CHAT\]' "$client_log" > "$LOG_DIR/server-matrix-${STAMP}-${slug}-client1-chat.log" 2>/dev/null || true
  grep -E '\[CHAT\]' "$client_log2" > "$LOG_DIR/server-matrix-${STAMP}-${slug}-client2-chat.log" 2>/dev/null || true
  cp "$work/admin.txt" "$LOG_DIR/server-matrix-${STAMP}-${slug}-admin.txt"
  rm -rf "$work"
}

IFS=';' read -ra ITEMS <<< "$MATRIX"
for item in "${ITEMS[@]}"; do
  [ -n "$item" ] || continue
  IFS='|' read -r label source_dir mc_version <<< "$item"
  if [ ! -d "$source_dir" ]; then
    echo "XRS_MATRIX 目录不存在：${source_dir}" >&2
    exit 2
  fi
  run_one "$label" "$source_dir" "$mc_version"
done
rm -rf "$TMP_ROOT"
if [ -n "${XVFB_PID:-}" ]; then kill "$XVFB_PID" 2>/dev/null || true; fi
echo "服务端矩阵全部 PASS（Paper 26.4 + Folia 26.3）"
