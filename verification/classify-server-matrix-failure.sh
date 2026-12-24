#!/usr/bin/env bash
# 服务端矩阵失败分类：仅机器人协议解析/网络环境异常返回 75（可由 CI 有限重试），
# 插件异常、业务断言失败或混合异常一律返回 1（不得重试，最终阻断发布）。
set -euo pipefail
LOG_ROOT="${1:?缺少 LOG_ROOT}"
WORK_ROOT="${2:?缺少 WORK_ROOT}"
SUMMARY="${3:-/dev/null}"
mkdir -p "$LOG_ROOT"
proto="$(grep -RhsE 'array size is abnormally large, not reading|PartialReadError|Unknown packet|ProtocolError|Wrong packet ID|Invalid packet|unexpected end of stream|ECONNRESET|socket hang up' "$WORK_ROOT" "$LOG_ROOT" 2>/dev/null | head -8 || true)"
plugin="$(grep -RhsE 'Error occurred while enabling XrWarp|Could not load .*XrWarp|Exception.*com\.xrwarp|NoSuchMethodError|NoClassDefFoundError.*com\.xrwarp|\[XrWarp\].*(ERROR|SEVERE)' "$WORK_ROOT" "$LOG_ROOT" 2>/dev/null | head -8 || true)"
if [ -n "$proto" ] && [ -z "$plugin" ]; then
  {
    echo "FAILURE_CLASS=ENVIRONMENT_PROTOCOL"
    echo "RETRYABLE=yes"
    echo "REASON=机器人协议解析/网络环境异常，且未发现 XrWarp 插件异常证据"
    echo "PROTOCOL_MATCH=${proto//$'\n'/ | }"
  } > "$LOG_ROOT/failure-classification.txt"
  cat "$LOG_ROOT/failure-classification.txt" | tee -a "$SUMMARY" >&2
  exit 75
fi
{
  echo "FAILURE_CLASS=PLUGIN_ASSERTION"
  echo "RETRYABLE=no"
  if [ -n "$plugin" ]; then
    echo "REASON=检测到 XrWarp/插件异常，禁止重试"
    echo "PLUGIN_MATCH=${plugin//$'\n'/ | }"
  else
    echo "REASON=无机器人协议解析异常证据，按插件/业务断言失败处理，禁止重试"
  fi
  if [ -n "$proto" ]; then
    echo "PROTOCOL_CONTEXT=${proto//$'\n'/ | }"
  fi
} > "$LOG_ROOT/failure-classification.txt"
cat "$LOG_ROOT/failure-classification.txt" | tee -a "$SUMMARY" >&2
exit 1
