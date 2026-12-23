#!/usr/bin/env bash
# 外部 MySQL 8.4 + MariaDB 11.4 存储冒烟：建表、旧表 revision 迁移、首登 PENDING/DONE 跨节点读取、跨服审计终态。
# 用法：先提供可连接的 MySQL/MariaDB 服务（CI services，或本地实例），再执行本脚本；失败即阻断发布。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
MVN="${MVN:-mvn}"
STAMP="$(date +%Y%m%d-%H%M%S)"
LOG="${XRS_STORAGE_SMOKE_LOG:-$ROOT/verification/logs/storage-smoke-${STAMP}.log}"
mkdir -p "$(dirname "$LOG")"
: > "$LOG"

run_db() {
  local type="$1" port="$2"
  echo "== [storage] 真实 ${type} 存储冒烟（127.0.0.1:${port}）==" | tee -a "$LOG"
  local settings=()
  [ -f "$ROOT/.mvn/settings.xml" ] && settings=(-s "$ROOT/.mvn/settings.xml")
  "$MVN" -B "${settings[@]}" -Dtest=MySqlRealServerTest -Dxrwarp.real.mysql.exclude=none \
    -Dxrwarp.real.db.type="$type" -Dxrwarp.real.db.port="$port" \
    -Dxrwarp.real.db.host="${XRS_REAL_DB_HOST:-127.0.0.1}" \
    -Dxrwarp.real.db.name="${XRS_REAL_DB_NAME:-xrwarp_smoke}" \
    -Dxrwarp.real.db.user="${XRS_REAL_DB_USER:-root}" \
    -Dxrwarp.real.db.password="${XRS_REAL_DB_PASSWORD:-test}" \
    test 2>&1 | tee -a "$LOG"
  grep -q "Tests run: 1, Failures: 0, Errors: 0, Skipped: 0.*MySqlRealServerTest" "$LOG" \
    || { echo "storage smoke FAIL：${type} 测试未通过" >&2; exit 1; }
  grep -Fq "XRW2-EVIDENCE real-db: backend=${type} schema=OK migration_revision=OK first_join=PENDING+DONE cross_server_audit=SUCCESS" "$LOG" \
    || { echo "storage smoke FAIL：${type} 证据缺失" >&2; exit 1; }
}

run_db mysql "${XRS_REAL_MYSQL_PORT:-3306}"
run_db mariadb "${XRS_REAL_MARIADB_PORT:-3307}"
echo "外部 MySQL/MariaDB 存储冒烟 PASS；日志：$LOG" | tee -a "$LOG"
