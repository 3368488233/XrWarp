#!/usr/bin/env bash
# 依赖漏洞扫描（OSV Maven API）：
#   bash verification/security-scan.sh [runtime-dependencies.txt]
# 读取 mvn dependency:list 输出，扫描非 test/provided 依赖；发现任意已知漏洞或扫描网络错误时失败关闭。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
LIST="${1:-target/runtime-dependencies.txt}"
if [ ! -f "$LIST" ]; then
  echo "缺少依赖清单：$LIST（先执行 mvn -B dependency:list -DincludeScope=runtime -DoutputFile=target/runtime-dependencies.txt）" >&2
  exit 2
fi
LIST="$LIST" python3 - <<'PY'
import json, os, re, sys, urllib.request, urllib.error

path = os.environ["LIST"]
coords = []
seen = set()
for raw in open(path, encoding="utf-8"):
    m = re.match(r"^\s+([\w.\-]+):([\w.\-]+):jar:([^:]+):(\w+)", raw)
    if not m:
        continue
    g, a, v, scope = m.groups()
    if scope in ("test", "provided"):
        continue
    key = f"{g}:{a}:{v}"
    if key not in seen:
        seen.add(key)
        coords.append((g, a, v))
if not coords:
    print("错误：未从依赖清单解析到运行时依赖", file=sys.stderr)
    sys.exit(2)
if any(v.upper().endswith("SNAPSHOT") for _, _, v in coords):
    print("错误：运行时依赖包含 SNAPSHOT", file=sys.stderr)
    sys.exit(1)

vulns = []
for g, a, v in coords:
    body = json.dumps({"package": {"ecosystem": "Maven", "name": f"{g}:{a}"}, "version": v}).encode()
    req = urllib.request.Request("https://api.osv.dev/v1/query", data=body,
                                 headers={"Content-Type": "application/json"})
    data = None
    last_error = None
    for attempt in range(3):
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                data = json.load(resp)
            break
        except Exception as e:
            last_error = e
            if attempt < 2:
                import time
                time.sleep(2 * (attempt + 1))
    if data is None:
        print(f"OSV 扫描失败（fail-closed）：{g}:{a}:{v} -> {last_error}", file=sys.stderr)
        sys.exit(1)
    found = data.get("vulns") or []
    if found:
        for item in found:
            vulns.append((g, a, v, item.get("id", "?"),
                          (item.get("summary") or "").strip()))
    print(f"OSV {g}:{a}:{v}: {len(found)} 个漏洞")

if vulns:
    print("发现已知依赖漏洞，安全门禁失败：", file=sys.stderr)
    for g, a, v, vid, summary in vulns:
        print(f"  {g}:{a}:{v} {vid} {summary}", file=sys.stderr)
    sys.exit(1)
print(f"OSV 依赖漏洞扫描通过：{len(coords)} 个运行时依赖，0 个已知漏洞")
PY
