#!/usr/bin/env bash
# security 严格档附加门禁：
#   1) 运行时依赖树必须与 verification/dependency-lock.properties 冻结清单一致；
#   2) pom.xml 与运行时/测试依赖中禁止任何 SNAPSHOT；
#   3) 入库固定 Paper API JAR、LGPL 重定位源码包与机器人协议数据归档必须通过 SHA-256 校验。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
test -f verification/dependency-lock.properties || { echo "缺少 verification/dependency-lock.properties" >&2; exit 1; }
test -f target/runtime-dependencies.txt || { echo "缺少 target/runtime-dependencies.txt" >&2; exit 1; }
if grep -RIn --include='pom.xml' 'SNAPSHOT' pom.xml >/dev/null 2>&1; then
  echo "security 门禁失败：pom.xml 包含 SNAPSHOT 依赖或版本" >&2
  exit 1
fi
python3 - <<'PY'
import hashlib, pathlib, re, sys
root = pathlib.Path(".")
pom = (root / "pom.xml").read_text(encoding="utf-8")
m = re.search(r"<paper\.version>([^<]+)</paper\.version>", pom)
if not m:
    print("security 门禁失败：pom.xml 未定义 paper.version", file=sys.stderr)
    sys.exit(1)
paper_version = m.group(1)
lock_lines = (root / "verification/dependency-lock.properties").read_text(encoding="utf-8").splitlines()
lock = {}
for line in lock_lines:
    if line.strip() and not line.startswith("#") and "=" in line:
        k, v = line.split("=", 1)
        lock[k.strip()] = v.strip()
variant_key = f"variant.{paper_version}"
if variant_key not in lock:
    print(f"security 门禁失败：dependency-lock 缺少 {variant_key}", file=sys.stderr)
    sys.exit(1)
frozen = set(lock[variant_key].split(","))
runtime = []
for raw in (root / "target/runtime-dependencies.txt").read_text(encoding="utf-8").splitlines():
    hit = re.match(r"^\s+([\w.\-]+):([\w.\-]+):jar:([^:]+):(\w+)", raw)
    if not hit:
        continue
    g, a, v, scope = hit.groups()
    if scope in ("test", "provided"):
        continue
    if v.upper().endswith("SNAPSHOT"):
        print(f"security 门禁失败：运行时依赖包含 SNAPSHOT：{g}:{a}:{v}", file=sys.stderr)
        sys.exit(1)
    runtime.append(f"{g}:{a}:{v}")
if not runtime:
    print("security 门禁失败：未解析到运行时依赖", file=sys.stderr)
    sys.exit(1)
unexpected = sorted(set(runtime) - frozen)
if unexpected:
    print("security 门禁失败：运行时依赖未在 dependency-lock 冻结清单中：", file=sys.stderr)
    for item in unexpected:
        print("  " + item, file=sys.stderr)
    sys.exit(1)
# 校验固定 Paper API 二进制与 LGPL 源码包哈希（dependency-lock / lgpl/SHA256SUMS 为唯一真源）。
checked = 0
for key, value in lock.items():
    if not key.endswith(".jar.sha256") and not key.endswith(".pom.sha256"):
        continue
    if key.endswith(".jar.sha256"):
        version = key[len("paper."):-len(".jar.sha256")]
        ext = "jar"
    elif key.endswith(".pom.sha256"):
        version = key[len("paper."):-len(".pom.sha256")]
        ext = "pom"
    else:
        continue
    path = root / "third_party/maven-repo/io/papermc/paper/paper-api" / version / f"paper-api-{version}.{ext}"
    if not path.is_file():
        print(f"security 门禁失败：缺少固定 Paper 文件 {path}", file=sys.stderr)
        sys.exit(1)
    actual = hashlib.sha256(path.read_bytes()).hexdigest()
    if actual != value:
        print(f"security 门禁失败：{path} SHA-256 不匹配：期望 {value} 实际 {actual}", file=sys.stderr)
        sys.exit(1)
    checked += 1
lgpl_sums = root / "verification/lgpl/SHA256SUMS"
if not lgpl_sums.is_file():
    print("security 门禁失败：缺少 verification/lgpl/SHA256SUMS", file=sys.stderr)
    sys.exit(1)
for line in lgpl_sums.read_text(encoding="utf-8").splitlines():
    if not line.strip():
        continue
    expected, rel = line.split(None, 1)
    target = root / rel.strip()
    if not target.is_file():
        print(f"security 门禁失败：缺少 LGPL 文件 {rel.strip()}", file=sys.stderr)
        sys.exit(1)
    actual = hashlib.sha256(target.read_bytes()).hexdigest()
    if actual != expected:
        print(f"security 门禁失败：{rel.strip()} SHA-256 不匹配：期望 {expected} 实际 {actual}", file=sys.stderr)
        sys.exit(1)
    checked += 1
mcdata_sums = root / "verification/mcdata/SHA256SUMS"
if not mcdata_sums.is_file():
    print("security 门禁失败：缺少 verification/mcdata/SHA256SUMS", file=sys.stderr)
    sys.exit(1)
mcdata_checked = 0
for line in mcdata_sums.read_text(encoding="utf-8").splitlines():
    if not line.strip():
        continue
    expected, rel = line.split(None, 1)
    target = root / rel.strip()
    if not target.is_file():
        print(f"security 门禁失败：缺少协议数据归档 {rel.strip()}", file=sys.stderr)
        sys.exit(1)
    actual = hashlib.sha256(target.read_bytes()).hexdigest()
    if actual != expected:
        print(f"security 门禁失败：{rel.strip()} SHA-256 不匹配：期望 {expected} 实际 {actual}", file=sys.stderr)
        sys.exit(1)
    checked += 1
    mcdata_checked += 1
print(f"SECURITY 严格档附加门禁通过：运行时依赖 {len(runtime)} 项与 dependency-lock 冻结一致，"
      f"0 个 SNAPSHOT，{checked} 个入库二进制 SHA-256 校验通过（含 {mcdata_checked} 个协议数据归档）")
PY
