#!/usr/bin/env bash
# 从固定上游 npm 包 + 仓库内可读补丁重建 Minecraft 26.3/26.4 协议数据与机器人适配层归档。
# 输出归档为确定性 tar（固定 mtime/owner/mode + 排序 + gzip -n），可与 verification/mcdata/SHA256SUMS 逐字节校验。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
OUT_DIR="${XRS_MCDATA_OUT_DIR:-$ROOT/verification/mcdata}"
CACHE_DIR="${XRS_MCDATA_CACHE:-${TMPDIR:-/tmp}/xrwarp-mcdata-upstream}"
PATCH_DIR="$ROOT/verification/mcdata/patches"
mkdir -p "$OUT_DIR" "$CACHE_DIR"

MCDATA_VERSION="3.119.0"
MCDATA_URL="https://registry.npmjs.org/minecraft-data/-/minecraft-data-${MCDATA_VERSION}.tgz"
MCDATA_INTEGRITY="sha512-RElo0o2RooEzpeQO+QEHzTmHVTgOdbbomGQYBmWIaU1pupEmAItQb+LpJyL2EDXmpKicOU4swtBVzwIWae5l5g=="

BOT_PACKAGES=(
  "mineflayer|4.39.0|https://registry.npmjs.org/mineflayer/-/mineflayer-4.39.0.tgz|sha512-HptE++dIG55aRmT7GIj3QComS6MhEXstE3RJSuYMFhLtobsQhJJsqWmY9ObfiLp84MrS6Q4Em+wUH0rVQMXLJw=="
  "minecraft-protocol|1.68.0|https://registry.npmjs.org/minecraft-protocol/-/minecraft-protocol-1.68.0.tgz|sha512-atAGg/fhIVqyK6voWvED5QA+4ah65PNwpoDnkHawWhVzQbwFii77KcF6OpsU/Xlbi0o9GpihHiPdORSxXEA+Ug=="
  "prismarine-chunk|1.41.0|https://registry.npmjs.org/prismarine-chunk/-/prismarine-chunk-1.41.0.tgz|sha512-KldSl3pDzPU7jcttxSYWNJ40rJMdiUxYvTpqXzqiQ3lIdNL1HAuJHPdscHcqlKJRB9Hw/cbFcROR1h5ncavY+Q=="
  "prismarine-physics|1.11.1|https://registry.npmjs.org/prismarine-physics/-/prismarine-physics-1.11.1.tgz|sha512-GO9Pqqg5Khs0YxvPqRXYi3Ep3/OoxnL3RtfMknrgddY0ogpT91bTna6HDTQXVeBinfCB3WU9vXaFoTND/3xqyA=="
)

sha512_integrity() {
  python3 - "$1" <<'PY'
import base64, hashlib, sys
with open(sys.argv[1], "rb") as f:
    digest = hashlib.sha512(f.read()).digest()
print("sha512-" + base64.b64encode(digest).decode("ascii"))
PY
}

fetch_pinned() {
  local name="$1" url="$2" integrity="$3" dest="$4"
  if [ -f "$dest" ] && [ "$(sha512_integrity "$dest")" = "$integrity" ]; then
    echo "复用已校验上游包：${name}（SHA-512 匹配）"
    return 0
  fi
  rm -f "$dest" "$dest.tmp"
  echo "下载固定上游包：${name} ${url}"
  curl -fsSL --retry 3 --retry-delay 2 -o "$dest.tmp" "$url"
  local got
  got="$(sha512_integrity "$dest.tmp")"
  if [ "$got" != "$integrity" ]; then
    echo "SHA-512 校验失败：${name} 期望 ${integrity} 实际 ${got}" >&2
    rm -f "$dest.tmp"
    exit 1
  fi
  mv "$dest.tmp" "$dest"
  echo "SHA-512 校验通过：${name}"
}

extract_pkg() {
  local tgz="$1" dest="$2"
  rm -rf "$dest"
  mkdir -p "$dest"
  tar -xzf "$tgz" -C "$dest"
  if [ -d "$dest/package" ]; then
    cp -a "$dest/package/." "$dest/"
    rm -rf "$dest/package"
  fi
}

deterministic_tar_gz() {
  local stage="$1" out="$2"
  shift 2
  local tmp="${out}.tmp-$$"
  tar --format=gnu --sort=name --owner=0 --group=0 --numeric-owner \
      --mtime='@0' --mode='u+rw,go=r' -C "$stage" -cf - "$@" | gzip -n -9 > "$tmp"
  mv "$tmp" "$out"
}

WORK="$(mktemp -d "${TMPDIR:-/tmp}/xrwarp-build-mcdata.XXXXXX")"
trap 'rm -rf "$WORK"' EXIT

MCDATA_TGZ="$CACHE_DIR/minecraft-data-${MCDATA_VERSION}.tgz"
fetch_pinned "minecraft-data@${MCDATA_VERSION}" "$MCDATA_URL" "$MCDATA_INTEGRITY" "$MCDATA_TGZ"
extract_pkg "$MCDATA_TGZ" "$WORK/minecraft-data"

MCDATA_STAGE="$WORK/mcdata-stage"
mkdir -p "$MCDATA_STAGE/minecraft-data/data/pc/common" \
         "$MCDATA_STAGE/minecraft-data/data/pc/26.3" \
         "$MCDATA_STAGE/minecraft-data/data/pc/26.4"
cp "$WORK/minecraft-data/data.js" "$MCDATA_STAGE/data.js"
cp "$WORK/minecraft-data/minecraft-data/data/pc/common/protocolVersions.json" \
   "$MCDATA_STAGE/minecraft-data/data/pc/common/protocolVersions.json"
for version in 26.3 26.4; do
  for src in "$WORK/minecraft-data/minecraft-data/data/pc/26.1/"*; do
    base="$(basename "$src")"
    if [ "$base" = "protocol.json" ] || [ "$base" = "version.json" ]; then continue; fi
    cp "$src" "$MCDATA_STAGE/minecraft-data/data/pc/$version/$base"
  done
done
(cd "$MCDATA_STAGE" && patch -p1 --forward --batch --no-backup-if-mismatch \
    < "$PATCH_DIR/minecraft-data.patch" >/dev/null)
deterministic_tar_gz "$MCDATA_STAGE" \
    "$OUT_DIR/minecraft-data-pc-26.3-26.4.tar.gz" data.js minecraft-data

BOT_STAGE="$WORK/bot-stage"
mkdir -p "$BOT_STAGE"
for entry in "${BOT_PACKAGES[@]}"; do
  IFS='|' read -r pkg version url integrity <<< "$entry"
  tgz="$CACHE_DIR/${pkg}-${version}.tgz"
  fetch_pinned "${pkg}@${version}" "$url" "$integrity" "$tgz"
  extract_pkg "$tgz" "$BOT_STAGE/$pkg"
done
(cd "$BOT_STAGE" && patch -p1 --forward --batch --no-backup-if-mismatch \
    < "$PATCH_DIR/bot-protocol.patch" >/dev/null)
mapfile -t BOT_FILES < <(grep '^+++ b/' "$PATCH_DIR/bot-protocol.patch" | sed 's#^+++ b/##' | LC_ALL=C sort)
if [ "${#BOT_FILES[@]}" -eq 0 ]; then
  echo "机器人协议补丁未声明任何目标文件" >&2
  exit 1
fi
deterministic_tar_gz "$BOT_STAGE" \
    "$OUT_DIR/bot-protocol-26.3-26.4-overlay.tar.gz" "${BOT_FILES[@]}"

echo "协议归档重建完成："
sha256sum "$OUT_DIR/minecraft-data-pc-26.3-26.4.tar.gz" \
          "$OUT_DIR/bot-protocol-26.3-26.4-overlay.tar.gz"
