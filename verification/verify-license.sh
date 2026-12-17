#!/usr/bin/env bash
# 校验最终 shaded JAR 的许可证/第三方声明完整性与依赖裁剪边界。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
JAR="${1:-$ROOT/target/XrWarp-2.3.1.jar}"
test -f "$JAR" || { echo "JAR 不存在：$JAR" >&2; exit 1; }
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

LICENSE_TEXT="$(unzip -p "$JAR" LICENSE)"
echo "$LICENSE_TEXT" | grep -q "GNU GENERAL PUBLIC LICENSE" || { echo "JAR 根 LICENSE 不是 GPLv3" >&2; exit 1; }
echo "$LICENSE_TEXT" | grep -q "Version 3, 29 June 2007" || { echo "JAR 根 LICENSE 版本不符" >&2; exit 1; }
cmp -s "$ROOT/LICENSE" "$ROOT/src/main/resources/LICENSE" || { echo "仓库根 LICENSE 与 JAR 资源 LICENSE 不一致" >&2; exit 1; }
unzip -p "$JAR" LICENSE > "$TMP/jar-license"
cmp -s "$ROOT/LICENSE" "$TMP/jar-license" || { echo "仓库根 LICENSE 与 JAR 内 LICENSE 不一致" >&2; exit 1; }

python3 -c 'import zipfile,sys; print("\n".join(zipfile.ZipFile(sys.argv[1]).namelist()))' "$JAR" > "$TMP/entries.txt"
for f in THIRD_PARTY_NOTICES.txt licenses/Apache-2.0.txt licenses/BSD-3-Clause.txt \
         licenses/EPL-1.0.txt licenses/GPL-2.0.txt licenses/GPL-3.0.txt \
         licenses/LGPL-2.1.txt licenses/MPL-2.0.txt licenses/mysql-connector-j-LICENSE.txt; do
  grep -qx "$f" "$TMP/entries.txt" || { echo "JAR 缺少许可文件：$f" >&2; exit 1; }
done
for coord in com.zaxxer:HikariCP:5.1.0 com.h2database:h2:2.3.232 com.mysql:mysql-connector-j:8.4.0 \
             com.google.protobuf:protobuf-java:3.25.1 org.mariadb.jdbc:mariadb-java-client:3.5.11; do
  unzip -p "$JAR" THIRD_PARTY_NOTICES.txt | grep -q "$coord" || { echo "NOTICE 缺少依赖：$coord" >&2; exit 1; }
done
# 必需运行时类必须真实打入 shaded JAR（防止依赖排除/裁剪误删）。
for cls in com/xrwarp/libs/hikari/HikariDataSource.class org/h2/Driver.class \
           com/xrwarp/libs/mysql/cj/jdbc/Driver.class com/xrwarp/libs/mariadb/jdbc/Driver.class; do
  grep -qx "$cls" "$TMP/entries.txt" || { echo "JAR 缺少运行时依赖类：$cls" >&2; exit 1; }
done
# 明确裁剪 X DevAPI/protobuf（已从依赖树与 JAR 排除），避免分发无用攻击面。
if grep -E '^(com/google/protobuf/|com/mysql/cj/x/|com/xrwarp/libs/mysql/cj/x/)' "$TMP/entries.txt" | head -1 | grep -q .; then
  echo "JAR 仍包含已排除的 protobuf 或 MySQL X DevAPI 类" >&2
  exit 1
fi
echo "LICENSE 校验通过：$JAR"
