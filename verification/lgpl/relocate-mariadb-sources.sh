#!/usr/bin/env bash
# 将 MariaDB Connector/J 上游源码包重定位为 XrWarp 打包使用的包名（LGPL-2.1 §6 对应源码）。
# 用法：bash verification/lgpl/relocate-mariadb-sources.sh <mariadb-java-client-3.5.11-sources.jar> <out.zip>
set -euo pipefail
UPSTREAM="${1:?上游 sources.jar}"
OUT="${2:?输出 relocated-sources zip}"
python3 - "$UPSTREAM" "$OUT" <<'PY'
import sys, zipfile
src, out = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(src) as zin, zipfile.ZipFile(out, 'w', zipfile.ZIP_DEFLATED) as zout:
    for info in zin.infolist():
        if info.is_dir():
            continue
        data = zin.read(info.filename)
        name = info.filename.replace('org/mariadb/', 'com/xrwarp/libs/mariadb/')
        if name.endswith('.java'):
            text = data.decode('utf-8', 'surrogateescape')
            text = text.replace('org.mariadb.', 'com.xrwarp.libs.mariadb.')
            text = text.replace('org/mariadb/', 'com/xrwarp/libs/mariadb/')
            data = text.encode('utf-8', 'surrogateescape')
        zout.writestr(name, data)
PY
echo "已生成重定位源码包：$OUT"
