#!/usr/bin/env bash
# 跨服三节点 / Redis 安全验收矩阵：
#   1. 受控 RESP2 TCP Redis 上的真实 RedisBus 三节点 A—B—C 协议与早到结果测试；
#   2. 空/短密钥、错误密钥、重放、过期、未授权伪造者失败关闭测试；
#   3. 若存在 redis-server，再启动临时真实 Redis 跑真实 PUBLISH/SUBSCRIBE 回环。
# 用法：bash verification/run-cross-server-matrix.sh
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
MVN="${MVN:-mvn}"
LOG_DIR="verification/logs"
mkdir -p "$LOG_DIR"
STAMP="$(date +%Y%m%d-%H%M%S)"
LOG="$LOG_DIR/cross-server-matrix-${STAMP}.log"
: > "$LOG"

echo "[1/3] 三节点受控 Redis 协议 + Redis 认证加固测试..." | tee -a "$LOG"
"$MVN" -B -Dtest=CrossServerThreeNodeTest,RedisAuthHardeningTest test 2>&1 | tee -a "$LOG"
grep -q "Tests run: 2, Failures: 0, Errors: 0, Skipped: 0.*RedisAuthHardeningTest" "$LOG"
grep -q "Tests run: 1, Failures: 0, Errors: 0, Skipped: 0.*CrossServerThreeNodeTest" "$LOG"
grep -q "XRW2-EVIDENCE three-node: A_SUCCESS=1 B_CONNECT=1 HLD=1 RES_OK=1 RES_FAIL=0 audit=SUCCESS" "$LOG"
grep -q "XRW2-EVIDENCE redis-auth: weak_secret_cases=4 weak_secret_fail_closed=true local_proxy=true" "$LOG"
grep -q "XRW2-EVIDENCE redis-auth: strong_secret_connected=true hmac_sha256=true plaintext_absent=true" "$LOG"
grep -q "XRW2-EVIDENCE redis-auth: .*forged_rejected=true .*expired_rejected=true replay_rejected=true" "$LOG"

echo "[2/3] 检查是否存在本机 redis-server..." | tee -a "$LOG"
REDIS_BIN="${XRW_REDIS_SERVER:-}"
for candidate in "$REDIS_BIN" /home/user/redis-7.2.5/src/redis-server "$(command -v redis-server 2>/dev/null || true)"; do
  if [ -n "$candidate" ] && [ -x "$candidate" ]; then REDIS_BIN="$candidate"; break; fi
done
if [ -n "$REDIS_BIN" ] && [ -x "$REDIS_BIN" ]; then
  WORK="$(mktemp -d)"
  PORT="$(python3 - <<'PY'
import socket
s=socket.socket(); s.bind(('127.0.0.1',0)); print(s.getsockname()[1]); s.close()
PY
)"
  "$REDIS_BIN" --bind 127.0.0.1 --port "$PORT" --save '' --appendonly no --dir "$WORK" --daemonize no > "$WORK/redis.log" 2>&1 &
  REDIS_PID=$!
  trap 'kill "$REDIS_PID" 2>/dev/null || true; rm -rf "$WORK"' EXIT
  python3 - "$PORT" <<'PY'
import socket,sys,time
port=int(sys.argv[1])
end=time.time()+8
while time.time()<end:
    try:
        s=socket.create_connection(('127.0.0.1',port),timeout=1)
        s.sendall(b'*1\r\n$4\r\nPING\r\n')
        if b'PONG' in s.recv(64): sys.exit(0)
        s.close()
    except OSError:
        time.sleep(0.1)
sys.exit(1)
PY
  echo "[3/3] 真实 Redis 传输冒烟（127.0.0.1:${PORT}）..." | tee -a "$LOG"
  "$MVN" -B -Dtest=RedisBusRealServerTest -Dxrwarp.real.redis.exclude=none -Dxrwarp.real.redis.port="$PORT" test 2>&1 | tee -a "$LOG"
  grep -q "Tests run: 1, Failures: 0, Errors: 0, Skipped: 0.*RedisBusRealServerTest" "$LOG"
  kill "$REDIS_PID" 2>/dev/null || true
  wait "$REDIS_PID" 2>/dev/null || true
  trap - EXIT
  rm -rf "$WORK"
else
  echo "[3/3] 未找到 redis-server：受控 RESP2 Redis 测试已通过，真实 Redis 冒烟标记为环境跳过（不伪造）。" | tee -a "$LOG"
fi

echo "跨服三节点与 Redis 安全验收矩阵 PASS；日志：$LOG" | tee -a "$LOG"
