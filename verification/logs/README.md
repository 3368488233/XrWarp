# 实机日志归档说明

采集日期：2026-12-17（UTC+8）。被测版本：XrWarp 2.3.1。本目录顶层文件均为**最终整改工作树/最终 JAR**（JDK 17 可复现构建 SHA-256 `2cf724ee6f4ed98fe8740b87a849b32890ba0c803b6c254a4f81f24a0fba2e59`，5,588,675 字节）的结果；`baseline-pre-remediation/` 是整改前旧日志，不得作为最终验收输出。

## 构建与静态门禁（最终工作树）

- `verify-2.3.1-jdk17.log`：JDK 17.0.21 `mvn -B clean verify` 完整输出：115 tests，0 failures/errors/skips，10 组 JaCoCo 门槛通过，许可证校验通过，BUILD SUCCESS。
- `verify-2.3.1-jdk21.log`：JDK 21.0.13.1 `mvn -B clean verify`：115 tests，0 skip，BUILD SUCCESS。
- `verify-2.3.1-offline-jdk17.log`：JDK 17 `mvn -o -B clean verify`：115 tests，0 skip，BUILD SUCCESS。
- `verify-2.3.1-security-jdk17.log`：JDK 17 `mvn -B -Psecurity clean verify`：115 tests，SpotBugs `BugInstance size is 0`，OSV 4 个运行时依赖 0 漏洞，许可证通过，BUILD SUCCESS。
- `reproducibility-2.3.1.log`：两个互相独立的干净本地仓库 `mvn -o -B -Dmaven.test.skip=true clean package`：两次 JAR SHA-256 均为 `2cf7…2e59`，`cmp` IDENTICAL；4 个运行时依赖 artifact 两侧哈希一致。
- `dependency-tree-2.3.1.log`：`mvn -B dependency:tree` 输出，无 SNAPSHOT。
- `targeted-tests-20261217-225342.log`：8 个指定测试类实际运行，共 11 tests / 0 failures / 0 errors / 0 skipped，BUILD SUCCESS。

## 跨服三节点与 Redis（最终工作树）

- `cross-server-matrix-20261217-225613.log`：`bash verification/run-cross-server-matrix.sh` 完整输出：三节点受控 RESP2 Redis A—B—C 协议证据行（`A_SUCCESS=1 B_CONNECT=1 HLD=1 RES_OK=1 RES_FAIL=0 audit=SUCCESS … early_result=deferred duplicate=settled-once nonholder=rejected timeout=once`）、弱密钥 4 例 fail-closed、强密钥 HMAC-SHA256/无明文/伪造/错误密钥/过期/重放/常量时间证据行，以及真实 Redis 7.2.5 冒烟 `RedisBusRealServerTest` PASS。

## Paper 26.4 与 Folia 26.3 真实服务端矩阵（最终 JAR）

- `server-matrix-20261217-230204-summary.log`：`verification/run-server-matrix.sh` 汇总输出；Paper 26.4 与 Folia 26.3 全部 PASS。
- `server-matrix-20261217-230204-Paper-26.4--{server,client1-chat,client2-chat,admin}.log`、`--Folia-26.3--…`：对应服务端日志、真实客户端聊天与管理员操作记录。服务端日志 grep `Exception|ERROR|SEVERE|ThreadAccess|调度失败|未处理异常|Error occurred while enabling|Could not load` 无命中。测试配置使用最终 JAR 与测试专用权限桥 `verification/matrix-test-plugin/MatrixGrant.jar`（不进发布 JAR）。

## 真实 MariaDB 10.11.20（最终 JAR）

- `mariadb-final-2.3.1-server.log`：Paper 26.4-53 + 最终 JAR 连接 `MariaDB 127.0.0.1:3307/xrwarp_live`；按 UUID 查询/有界缓存日志；Done (9.252s)。
- `mariadb-final-2.3.1-client.log`：Minecraft 26.4 真实客户端聊天首登提示 `[XrWarp] 你已在新世界安家，这里就是你的出生点。`
- `mariadb-final-2.3.1-db-query.txt`：MariaDB 实查 `xrwarp_first_join` 存在 `DONE` 记录（`world 569.5,-60,243.5`）与表清单。

## 整改前历史基线（`baseline-pre-remediation/`，不作为最终结果）

由整改前 `README` 引用的旧日志整体移入该子目录，采集于 2026-12-17 14:18–15:28 +08:00（被测旧 JAR SHA-256 `2d799f…4070`，6,841,229 字节，早于本轮 P0 代码整改）：

- `mysql-2.3.1-*`、`maria-2.3.1-*`、`mysql-mariadb-2.3.1-db-query.txt`：旧版 MySQL 8.4.7（3308）与 MariaDB 10.11.5（3307）首登/send/JSON 字段历史证据。
- `lands-2.3.1-*`、`towny-2.3.1-*`、`worldguard-2.3.1-*`：旧版 Paper 26.4 上 Lands 9.3.0、Towny 0.103.2.0、WorldGuard 7.0.22 真实客户端领地拒绝/放行历史证据。
- `paper26.4-2.3.1-*`、`folia26.3-2.3.1-*`、`load-paper26.4-2.3.1-*`：旧版 Paper/Folia 基线日志与 10 分钟高负载压测（120 采样点）。

脱敏说明：顶层服务端矩阵日志中临时测试服端口随机，玩家名为测试生成的短名；未包含密码、令牌或外部地址。旧日志中的 `<loopback>` 等脱敏标记保持原样。最终验证命令与未验证边界见根目录 `VERIFICATION.md`。