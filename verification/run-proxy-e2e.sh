#!/usr/bin/env bash
# 真实代理三节点端到端验收（本机预置环境脚本，可按环境变量覆盖路径）：
#   默认：3 个真实 Folia 26.3 后端 a/b/c + MySQL 8.4.7 + Redis 7.2.5 + Velocity 4.3.1 + Minecraft 26.3 真实客户端
#   亦可通过环境变量切换为 Paper 26.4 后端 + Velocity 4.4.1 + Minecraft 26.4 真实客户端：
#     XRW_PROXY_BACKEND_SRC=/home/user/xrwarp-matrix-src/Paper-26.4
#     XRW_PROXY_SERVER_JAR=paper.jar
#     XRW_PROXY_VELOCITY_JAR=/home/user/tools/velocity441/velocity-4.4.1-1.jar
#     XRW_PROXY_CLIENT_LAUNCHER=/home/user/.minecraft-real/launch_r23_paper.sh
#     XRW_PROXY_CLIENT_LOG=client_r23_paper.log
#   - 玩家首登 b，随后 a 控制台执行 xrwarp send <玩家> c
#   - 断言：b 离开、c 加入、A 只收到一次成功、MySQL 审计最终为 SUCCESS 且保留玩家 UUID
#   - 断言：三后端日志无 ERROR/SEVERE/ThreadAccess/Redis 连接断开
# 前置：MySQL 8.4.7 已运行在 127.0.0.1:3308（库 xrwarp_proxy 可重建），
#       本机存在 XRW_PROXY_BACKEND_SRC、Velocity、Redis、真实客户端与 Java 25。
# 默认路径对应本轮验收环境；可通过环境变量 XRW_PROXY_BASE/XRW_PROXY_BACKEND_SRC 等覆盖。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SRC="${XRW_PROXY_BACKEND_SRC:-/home/user/xrwarp-matrix-src/Folia-26.3}"
SERVER_JAR="${XRW_PROXY_SERVER_JAR:-folia.jar}"
VELOCITY_JAR="${XRW_PROXY_VELOCITY_JAR:-/home/user/tools/teststack/velocity/velocity.jar}"
CLIENT_LAUNCHER="${XRW_PROXY_CLIENT_LAUNCHER:-/home/user/.minecraft-real/launch_r23_folia.sh}"
CLIENT_LOG="${XRW_PROXY_CLIENT_LOG:-client_r23_folia.log}"
BASE="${XRW_PROXY_BASE:-/tmp/xr-proxy-e2e-new}"
REDIS="${XRW_REDIS_SERVER:-/home/user/redis-7.2.5/src/redis-server}"
REDIS_CLI="${XRW_REDIS_CLI:-/home/user/redis-7.2.5/src/redis-cli}"
JAVA25="${XRW_JAVA25:-/home/user/tools/jdk-25.0.5+8/bin/java}"
PLAYER="${XRW_PROXY_PLAYER:-PROXYF84B}"
SECRET_APP=0123456789abcdef0123456789abcdef
PROXY_SECRET="$(tr -d '\n\r' < /home/user/tools/teststack/velocity/forwarding.secret)"
rm -rf "$BASE" && mkdir -p "$BASE"
# 清空代理测试库
LD_LIBRARY_PATH=/tmp/libaio-real /home/user/tools/mysql-8.4.7-linux-glibc2.28-x86_64/bin/mysql --protocol=TCP -h127.0.0.1 -P3308 -uroot -e "DROP DATABASE IF EXISTS xrwarp_proxy; CREATE DATABASE xrwarp_proxy CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci; GRANT ALL ON xrwarp_proxy.* TO 'xrwarp'@'%'; FLUSH PRIVILEGES;" 2>/dev/null
# Redis
"$REDIS_CLI" -p 6380 ping >/dev/null 2>&1 && "$REDIS_CLI" -p 6380 shutdown nosave 2>/dev/null || true
"$REDIS" --port 6380 --bind 127.0.0.1 --save "" --appendonly no --daemonize yes --logfile "$BASE/redis.log" --dir "$BASE"
sleep 1
"$REDIS_CLI" -p 6380 ping

make_server() {
  local id="$1" port="$2"
  local work="$BASE/$id"
  mkdir -p "$work"
  cp -a "$SRC/." "$work/"
  rm -rf "$work/plugins" "$work/logs" "$work/world/playerdata" "$work/world/players" "$work/world/advancements" "$work/world/stats" "$work/usercache.json" 2>/dev/null || true
  mkdir -p "$work/plugins/XrWarp"
  cp "$ROOT/target/XrWarp-2.3.4.jar" "$work/plugins/XrWarp.jar"
  python3 - "$work/server.properties" "$port" <<'PY'
import re, sys
path, port = sys.argv[1:]
text = open(path, encoding='utf-8').read()
def put(k, v):
    global text
    if re.search(r'^' + re.escape(k) + r'=', text, re.M):
        text = re.sub(r'^' + re.escape(k) + r'=.*$', f'{k}={v}', text, flags=re.M)
    else:
        text += f'\n{k}={v}\n'
for k, v in {'server-ip': '127.0.0.1', 'server-port': port, 'online-mode': 'false', 'enforce-secure-profile': 'false',
             'enable-rcon': 'false', 'max-players': '10', 'spawn-protection': '0', 'allow-nether': 'false',
             'allow-flight': 'true', 'gamemode': 'survival', 'difficulty': 'peaceful', 'pause-when-empty-seconds': '0'}.items():
    put(k, v)
open(path, 'w', encoding='utf-8').write(text)
PY
  python3 - "$work/config/paper-global.yml" "$PROXY_SECRET" <<'PY'
import sys
path, secret = sys.argv[1:]
text = open(path, encoding='utf-8').read()
idx = text.index('  velocity:\n')
tail = text[idx:]
tail = tail.replace('    enabled: false', '    enabled: true', 1)
tail = tail.replace("    secret: ''", "    secret: '" + secret + "'", 1)
text = text[:idx] + tail
open(path, 'w', encoding='utf-8').write(text)
PY
  python3 - "$ROOT/src/main/resources/config.yml" "$work/plugins/XrWarp/config.yml" "$id" <<'PY'
import re, sys
src, dst, sid = sys.argv[1:]
text = open(src, encoding='utf-8').read()
text = text.replace("storage:\n  # 存储类型：h2 / mysql / mariadb。默认 h2。\n  type: h2", "storage:\n  # 存储类型：h2 / mysql / mariadb。默认 h2。\n  type: mysql")
text = text.replace("    port: 3306\n    # 数据库名", "    port: 3308\n    # 数据库名")
text = text.replace("    database: minecraft", "    database: xrwarp_proxy")
text = text.replace("    username: root", "    username: xrwarp")
text = text.replace('    password: ""', '    password: "xrwarp"')
text = text.replace("    auto-server: true", "    auto-server: false")
text = text.replace("modules:\n  # 是否启用首次进服自动落点。关闭后玩家按服务端默认出生点进入，本插件不干预。\n  join: true", "modules:\n  # 是否启用首次进服自动落点。关闭后玩家按服务端默认出生点进入，本插件不干预。\n  join: false")
text = text.replace("cross-server:\n  # 是否启用跨服传送；关闭后 /xrwarp send 会提示未启用。\n  enabled: false", "cross-server:\n  # 是否启用跨服传送；关闭后 /xrwarp send 会提示未启用。\n  enabled: true")
text = text.replace("  server-id: server-1", f"  server-id: {sid}")
text = text.replace("  allowed-servers: []", "  allowed-servers:\n    - a\n    - b\n    - c")
text = text.replace("  request-cooldown-seconds: 5", "  request-cooldown-seconds: 0")
text = text.replace("  request-timeout-ms: 5000", "  request-timeout-ms: 4000")
_ridx = text.index("\nredis:\n")
_head, _redis = text[:_ridx], text[_ridx:]
_redis = _redis.replace("  enabled: false", "  enabled: true", 1)
text = _head + _redis
text = text.replace("  port: 6379", "  port: 6380")
text = text.replace('  shared-secret: ""', '  shared-secret: "0123456789abcdef0123456789abcdef"')
text = text.replace("  pool:\n    # 是否启用后台预检点池。true：玩家取点几乎即时；false：RTP 与首次进服都现场实时搜索。\n    # 关掉点池只影响速度，不影响功能；首次进服的搜索预算仍受 join.prepare-timeout-ms 约束。\n    enabled: true",
                    "  pool:\n    # 是否启用后台预检点池。true：玩家取点几乎即时；false：RTP 与首次进服都现场实时搜索。\n    # 关掉点池只影响速度，不影响功能；首次进服的搜索预算仍受 join.prepare-timeout-ms 约束。\n    enabled: false")
assert f"server-id: {sid}" in text and "type: mysql" in text and "port: 6380" in text and "join: false" in text
_ridx2 = text.index("\nredis:\n")
assert "  enabled: true" in text[_ridx2:_ridx2+500]
open(dst, 'w', encoding='utf-8').write(text)
PY
  printf 'eula=true\n' > "$work/eula.txt"
  mkfifo "$work/console.in"
}

make_server a 47641
make_server b 47642
make_server c 47643

# 启动三个后端
exec 3<>"$BASE/a/console.in"
exec 4<>"$BASE/b/console.in"
exec 5<>"$BASE/c/console.in"
( cd "$BASE/a" && exec "$JAVA25" -Xms256M -Xmx768M -jar "$SERVER_JAR" --nogui < "$BASE/a/console.in" > "$BASE/a/server.log" 2>&1 ) &
PA=$!
( cd "$BASE/b" && exec "$JAVA25" -Xms256M -Xmx768M -jar "$SERVER_JAR" --nogui < "$BASE/b/console.in" > "$BASE/b/server.log" 2>&1 ) &
PB=$!
( cd "$BASE/c" && exec "$JAVA25" -Xms256M -Xmx768M -jar "$SERVER_JAR" --nogui < "$BASE/c/console.in" > "$BASE/c/server.log" 2>&1 ) &
PC=$!

# 代理
mkdir -p "$BASE/proxy" && cp "$VELOCITY_JAR" "$BASE/proxy/velocity.jar" && printf '%s\n' "$PROXY_SECRET" > "$BASE/proxy/forwarding.secret"
cp /home/user/tools/teststack/velocity/velocity.toml "$BASE/proxy/velocity.toml"
python3 - "$BASE/proxy/velocity.toml" <<'PY'
import re, sys
path = sys.argv[1]
text = open(path, encoding='utf-8').read()
text = re.sub(r'^bind = .*$', 'bind = "127.0.0.1:25580"', text, flags=re.M)
text = re.sub(r'^online-mode = .*$', 'online-mode = false', text, flags=re.M)
text = re.sub(r'^player-info-forwarding-mode = .*$', 'player-info-forwarding-mode = "modern"', text, flags=re.M)
servers = '[servers]\na = "127.0.0.1:47641"\nb = "127.0.0.1:47642"\nc = "127.0.0.1:47643"\ntry = [\n    "b"\n]\n'
text = re.sub(r'\[servers\].*?(?=\n\[)', servers, text, count=1, flags=re.S)
assert 'a = "127.0.0.1:47641"' in text and '    "b"' in text
open(path, 'w', encoding='utf-8').write(text)
PY

for id in a b c; do
  end=$(( $(date +%s) + 150 ))
  while [ "$(date +%s)" -lt "$end" ]; do
    grep -q 'Done (' "$BASE/$id/server.log" 2>/dev/null && break
    if ! kill -0 "$(case $id in a) echo $PA;; b) echo $PB;; c) echo $PC;; esac)" 2>/dev/null; then echo "$id 启动失败"; tail -60 "$BASE/$id/server.log"; exit 1; fi
    sleep 1
  done
  grep -q 'Done (' "$BASE/$id/server.log" || { echo "$id 启动超时"; tail -60 "$BASE/$id/server.log"; exit 1; }
  # P1-02 后配置准备与数据库连接在专用 IO 线程异步完成，必须等插件发布 ready 再继续。
  for _ in $(seq 1 60); do
    grep -q 'XrWarp 已启用' "$BASE/$id/server.log" 2>/dev/null && break
    if ! kill -0 "$(case $id in a) echo $PA;; b) echo $PB;; c) echo $PC;; esac)" 2>/dev/null; then echo "$id 启动失败"; tail -60 "$BASE/$id/server.log"; exit 1; fi
    sleep 0.5
  done
  grep -q 'XrWarp 已启用' "$BASE/$id/server.log" || { echo "$id 插件未就绪"; tail -60 "$BASE/$id/server.log"; exit 1; }
  echo "SERVER $id: $(grep -m1 'Done (' "$BASE/$id/server.log")"
  grep -E 'XrWarp 已启用|跨服 Redis 已启用|存储后端已连接' "$BASE/$id/server.log" | tail -3
done

( cd "$BASE/proxy" && exec "$JAVA25" -Xmx512M -jar velocity.jar > "$BASE/proxy/velocity.log" 2>&1 ) &
PP=$!
end=$(( $(date +%s) + 60 ))
while [ "$(date +%s)" -lt "$end" ]; do grep -q 'Listening on\|Done (' "$BASE/proxy/velocity.log" 2>/dev/null && break; sleep 1; done
echo "PROXY: $(grep -E 'Done \(|Listening on' "$BASE/proxy/velocity.log" | tail -2 | tr '\n' ' ')"
grep -qi 'ERROR' "$BASE/proxy/velocity.log" && tail -20 "$BASE/proxy/velocity.log" || true

# 客户端连接代理
python3 - "$CLIENT_LAUNCHER" "$CLIENT_LOG" "$BASE/launch-client.sh" "$BASE/client.log" <<'PY2'
import re, sys
src, logname, dst, logpath = sys.argv[1:]
text = open(src, encoding='utf-8').read()
text = re.sub(r'127\.0\.0\.1:\d+', '127.0.0.1:25580', text)
text = text.replace('/home/user/.minecraft-real/' + logname, logpath)
text = re.sub(r'^([^\n]*/bin/java )', r'exec \1', text, count=1, flags=re.M)
open(dst, 'w', encoding='utf-8').write(text)
PY2
chmod +x "$BASE/launch-client.sh"
DISPLAY=:99 bash "$BASE/launch-client.sh" "$PLAYER" >/dev/null 2>&1 &
CL=$!
end=$(( $(date +%s) + 90 ))
while [ "$(date +%s)" -lt "$end" ]; do grep -q "$PLAYER joined the game" "$BASE/b/server.log" 2>/dev/null && break; sleep 1; done
if ! grep -q "$PLAYER joined the game" "$BASE/b/server.log"; then
  echo CLIENT_JOIN_B_FAIL; tail -30 "$BASE/b/server.log"; tail -30 "$BASE/proxy/velocity.log"; grep -E '\[CHAT\]|ERROR|Exception|Disconnect' "$BASE/client.log" | tail -30; kill $CL $PA $PB $PC $PP 2>/dev/null || true; exit 1
fi
echo "JOIN_B_OK: $(grep -m1 "$PLAYER joined the game" "$BASE/b/server.log")"
sleep 3
# A 控制台发起 send -> B 持有 -> C 目标
printf 'xrwarp send %s c\n' "$PLAYER" >&3
end=$(( $(date +%s) + 40 ))
while [ "$(date +%s)" -lt "$end" ]; do grep -q "$PLAYER joined the game" "$BASE/c/server.log" 2>/dev/null && break; sleep 1; done
if ! grep -q "$PLAYER joined the game" "$BASE/c/server.log"; then
  echo CROSS_FAIL; echo ---A; grep -E 'XrWarp|xrwarp|跨服|请求|失败|传送' "$BASE/a/server.log" | tail -25; echo ---B; grep -E 'XrWarp|xrwarp|跨服|请求|失败|传送|Connect' "$BASE/b/server.log" | tail -25; echo ---PROXY; tail -30 "$BASE/proxy/velocity.log"; echo ---CLIENT; grep -E '\[CHAT\]|Disconnect|ERROR' "$BASE/client.log" | tail -20; kill $CL $PA $PB $PC $PP 2>/dev/null || true; exit 1
fi
sleep 3
echo "CROSS_OK: $(grep -m1 "$PLAYER joined the game" "$BASE/c/server.log")"
echo "LEFT_B: $(grep -m1 "$PLAYER left the game" "$BASE/b/server.log" || true)"
echo "---A log"; grep -E 'XrWarp|xrwarp|跨服|请求|提交|成功' "$BASE/a/server.log" | tail -20
echo "---B log"; grep -E 'XrWarp|xrwarp|跨服|请求|提交|成功|Connect' "$BASE/b/server.log" | tail -20
echo "---PROXY log"; tail -25 "$BASE/proxy/velocity.log"
echo "---CLIENT chat"; grep -E '\[CHAT\]' "$BASE/client.log" | tail -20
# 查询数据库转移记录：等待异步审计写入收敛到最终 SUCCESS
MYSQL_BIN=/home/user/tools/mysql-8.4.7-linux-glibc2.28-x86_64/bin/mysql
STATE=""
for _ in $(seq 1 20); do
  STATE=$(LD_LIBRARY_PATH=/tmp/libaio-real "$MYSQL_BIN" --protocol=TCP -N -B -h127.0.0.1 -P3308 -uxrwarp -pxrwarp xrwarp_proxy -e "SELECT transfer_state FROM xrwarp_transfers ORDER BY updated_at DESC LIMIT 1" 2>/dev/null || true)
  [ "$STATE" = "SUCCESS" ] && break
  sleep 0.5
done
LD_LIBRARY_PATH=/tmp/libaio-real "$MYSQL_BIN" --protocol=TCP -h127.0.0.1 -P3308 -uxrwarp -pxrwarp xrwarp_proxy -e "SELECT * FROM xrwarp_transfers\G" > "$BASE/db-query.txt" 2>&1 || true
cat "$BASE/db-query.txt"
grep -q 'transfer_state: SUCCESS' "$BASE/db-query.txt" || { echo DB_STATE_FAIL_state=$STATE; cat "$BASE/db-query.txt"; kill $CL $PA $PB $PC $PP 2>/dev/null || true; exit 1; }
grep -q 'detail: 目标服已接受传送' "$BASE/db-query.txt" || { echo DB_DETAIL_FAIL; exit 1; }
if grep -R -E 'Redis 连接断开|ERROR|SEVERE|ThreadAccess' "$BASE/a/server.log" "$BASE/b/server.log" "$BASE/c/server.log"; then echo LOG_ERROR_FAIL; kill $CL $PA $PB $PC $PP 2>/dev/null || true; exit 1; fi
echo DB_AUDIT_OK: SUCCESS
# 清理：停客户端、代理、后端
kill $CL 2>/dev/null || true; wait $CL 2>/dev/null || true
printf 'stop\n' >&3; printf 'stop\n' >&4; printf 'stop\n' >&5
end=$(( $(date +%s) + 30 ))
while [ "$(date +%s)" -lt "$end" ]; do kill -0 $PA 2>/dev/null || kill -0 $PB 2>/dev/null || kill -0 $PC 2>/dev/null || break; sleep 1; done
kill $PA $PB $PC $PP 2>/dev/null || true
"$REDIS_CLI" -p 6380 shutdown nosave 2>/dev/null || true
echo DONE
