# LGPL-2.1 合规：MariaDB Connector/J 重定位

XrWarp 在 Shade 打包时把 `org.mariadb` 重定位为 `com.xrwarp.libs.mariadb`，以防与其他插件的驱动类冲突。
这是对 LGPL-2.1 组件的修改，按 LGPL-2.1 §6 提供对应源码与可重新链接方式：

- **上游版本**：`org.mariadb.jdbc:mariadb-java-client:3.5.11`
- **上游源码**：https://github.com/mariadb-corporation/mariadb-connector-j/tree/3.5.11
  （Maven Central 源码包 `mariadb-java-client-3.5.11-sources.jar`）
- **重定位后完整源码包**：`verification/lgpl/mariadb-java-client-3.5.11-sources.relocated.zip`
  （用 `relocate-mariadb-sources.sh` 从上游源码包重放生成；包名与源码引用已替换为 `com.xrwarp.libs.mariadb`）。
- **可替换构建脚本**：`build-relocatable-mariadb.sh` 使用 Maven Shade 独立构建
  `mariadb-java-client-3.5.11-relocated.jar`，内容与 XrWarp 内嵌的 MariaDB 驱动一致；可解压后替换
  XrWarp JAR 中 `com/xrwarp/libs/mariadb/**` 并重新打包，以实现重新链接。
- **修改内容**：仅包名重定位与环境变量/系统属性前缀替换；未修改任何功能逻辑。
- **许可证**：LGPL-2.1，全文见 `src/main/resources/licenses/LGPL-2.1.txt`。
