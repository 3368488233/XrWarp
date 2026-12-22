#!/usr/bin/env bash
# 独立重建与 XrWarp 内嵌版本等价、可替换的 MariaDB Connector/J 重定位 JAR（LGPL-2.1 §6 重新链接）。
# 用法：bash verification/lgpl/build-relocatable-mariadb.sh [输出目录]
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
OUT_DIR="${1:-$ROOT/verification/lgpl/build}"
mkdir -p "$OUT_DIR"
TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT
cat > "$TMP/pom.xml" <<'XML'
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>com.xrwarp.lgpl</groupId><artifactId>mariadb-relocated</artifactId><version>3.5.11</version>
  <properties><maven.compiler.release>17</maven.compiler.release></properties>
  <dependencies>
    <dependency><groupId>org.mariadb.jdbc</groupId><artifactId>mariadb-java-client</artifactId><version>3.5.11</version></dependency>
  </dependencies>
  <build><plugins>
    <plugin><groupId>org.apache.maven.plugins</groupId><artifactId>maven-shade-plugin</artifactId><version>3.5.1</version>
      <executions><execution><phase>package</phase><goals><goal>shade</goal></goals>
        <configuration><createDependencyReducedPom>false</createDependencyReducedPom>
          <relocations><relocation><pattern>org.mariadb</pattern><shadedPattern>com.xrwarp.libs.mariadb</shadedPattern></relocation></relocations>
          <filters><filter><artifact>*:*</artifact><excludes><exclude>META-INF/*.SF</exclude><exclude>META-INF/*.DSA</exclude><exclude>META-INF/*.RSA</exclude></excludes></filter></filters>
        </configuration>
      </execution></executions>
    </plugin>
  </plugins></build>
</project>
XML
MVN="${XRS_MVN:-mvn}"
( cd "$TMP" && "$MVN" -B -q package )
cp "$TMP/target/mariadb-relocated-3.5.11.jar" "$OUT_DIR/mariadb-java-client-3.5.11-relocated.jar"
echo "已生成可替换重定位 JAR：$OUT_DIR/mariadb-java-client-3.5.11-relocated.jar"
