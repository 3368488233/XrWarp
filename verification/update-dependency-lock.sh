#!/usr/bin/env bash
# 重新生成 verification/dependency-lock.properties：
#   bash verification/update-dependency-lock.sh
# 锁定：Paper API 固定归档 JAR/POM 的 SHA-256、全部已解析 Maven 依赖 JAR 的 SHA-256。
# 任何依赖版本变更都必须显式提交本文件的 diff，并在 PR 中复核许可证与漏洞扫描结果。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
MVN="${MVN:-mvn}"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

# 同时解析 JDK17（Paper 1.20.4）与 JDK21（Paper 1.20.6）两套 API 依赖，
# 写入同一份并集锁文件；任一 JDK 构建都必须满足对应条目哈希。
for pv in 1.20.4-R0.1-pinned176 1.20.6-R0.1-pinned127; do
  "$MVN" -B -q -DskipTests -Dpaper.version="$pv" dependency:list \
    -DincludeScope=test -DoutputFile="$TMP/deps-$pv.txt" >/dev/null
done
TMPDIR_DEPS="$TMP" ROOT="$ROOT" python3 - <<'PY'
import hashlib, os, re, pathlib

root = pathlib.Path(os.environ["ROOT"])
lines = []
lines.append("# XrWarp dependency lock — 任何依赖变更都必须显式更新本文件并在 PR diff 中复核")
lines.append("# 更新方式：bash verification/update-dependency-lock.sh")

repo = root / "third_party/maven-repo/io/papermc/paper/paper-api"
for ver_dir in sorted(p for p in repo.iterdir() if p.is_dir()):
    ver = ver_dir.name
    jar = ver_dir / f"paper-api-{ver}.jar"
    pom = ver_dir / f"paper-api-{ver}.pom"
    if not jar.is_file() or not pom.is_file():
        raise SystemExit(f"固定 Paper 归档不完整：{ver_dir}")
    upstream = ver
    if "-pinned" in ver:
        # 别名坐标由上游不可变 timestamped 版本归档得到；记录其上游版本。
        marker = ver_dir / "UPSTREAM_VERSION"
        upstream = marker.read_text(encoding="utf-8").strip() if marker.is_file() else ver.split("-pinned")[0] + "-pinned" + ver.split("-pinned")[1]
    lines.append(f"paper.{ver}.upstream={upstream}")
    lines.append(f"paper.{ver}.jar.sha256={hashlib.sha256(jar.read_bytes()).hexdigest()}")
    lines.append(f"paper.{ver}.pom.sha256={hashlib.sha256(pom.read_bytes()).hexdigest()}")

deps = {}
variants = {}
seen = set()
for deps_file in sorted(pathlib.Path(os.environ["TMPDIR_DEPS"]).glob("deps-*.txt")):
    pv = deps_file.stem[len("deps-"):]
    variant_coords = set()
    for raw in deps_file.read_text(encoding="utf-8").splitlines():
        m = re.match(r"^\s+([\w.\-]+):([\w.\-]+):jar:([^:]+):(\w+)", raw)
        if not m:
            continue
        g, a, v, scope = m.groups()
        coord = f"{g}:{a}:{v}"
        if g == "io.papermc.paper" and a == "paper-api":
            continue
        variant_coords.add(coord)
        if coord in seen:
            continue
        seen.add(coord)
        rel = pathlib.Path(*g.split(".")) / a / v / f"{a}-{v}.jar"
        jar = pathlib.Path.home() / ".m2/repository" / rel
        if not jar.is_file():
            raise SystemExit(f"依赖 JAR 不存在，先执行 mvn dependency:resolve：{jar}")
        deps[coord] = hashlib.sha256(jar.read_bytes()).hexdigest()
    variants[pv] = sorted(variant_coords)

for pv in sorted(variants):
    lines.append(f"variant.{pv}=" + ",".join(variants[pv]))

for coord in sorted(deps):
    lines.append(f"dep.{coord}:jar.sha256={deps[coord]}")

out = root / "verification/dependency-lock.properties"
out.write_text("\n".join(lines) + "\n", encoding="utf-8")
print(f"已写入 {out}（{len(deps)} 个依赖，{len(list(repo.iterdir())) if repo.exists() else 0} 个固定 Paper 归档）")
PY
