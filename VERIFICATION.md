# XrWarp 2.3.1 验证记录

本文件只记录有可复现命令与日志证据的结论，并明确区分**最终整改工作树复跑**、**整改前基线历史证据**与**未验证边界**。被测版本：XrWarp 2.3.1（`pom.xml` / `plugin.yml` 均为 2.3.1）。最终代码提交 `6e72d6cea7c5664f8c52237de40955dce22cf190`（tag `v2.3.1`）与 GitHub Actions/Release 运行信息见文末“仓库与发布状态”。

## 1. 环境指纹

- 操作系统：Linux 6.6.95.bck.4-rc6-amd64 x86_64；执行时间：2026-12-17 22:56–23:43 +08:00（Asia/Shanghai；最终回归 23:34–23:43）。
- JDK 17：`/home/user/jdk/jdk-17.0.21+9`，OpenJDK 17.0.21，Eclipse Adoptium Temurin-17.0.21+9。
- JDK 21：`/home/user/jdk21`，OpenJDK 21.0.13.1+2-LTS。
- Maven：3.9.11（`/home/user/maven/bin/mvn`）；源码来自 `/home/user/Doubao/chats/38453971317871106/XrWarp`。
- 最终被测 JAR：`target/XrWarp-2.3.1.jar`，JDK17 构建 5,588,675 字节，SHA-256 `2cf724ee6f4ed98fe8740b87a849b32890ba0c803b6c254a4f81f24a0fba2e59`（本地可复现，JDK17 Paper/Folia/MariaDB 实测）；JDK21 构建/Release 资产 5,584,374 字节，SHA-256 `605c1cdffdaaa7b5e99be5cafb7fbdc0a31345bd7b6685cb38131801b19e7749`（本地 JDK21 构建、GitHub Actions Release 与下载校验三者一致，并复跑 Paper/Folia 矩阵 PASS）。两者差异来自 JDK17 用 Paper 1.20.4 API、JDK21 用 Paper 1.20.6 API，均为 Java 17 字节码。
- 真实服务端运行环境：Paper 26.4-53-main@e19204b、Folia 26.3-8、Minecraft 26.4/26.3 真实客户端、Java 25.0.5+8（服务端/客户端）；Redis 7.2.5；MariaDB 10.11.20。
- 基线提交（整改前）：`bbcc3b2`（`release: record v2.3.1 release run and published asset checksums`），其前序为 `9c3bdee`（原始 2.3.1 发布）；最终代码提交 `6e72d6c`（文档补记在其后追加至 `main`），回滚备份标签 `pre-remediation-2.3.1` 指向 `bbcc3b2`。

## 2. 构建、测试与安全验收

所有证据日志位于 `verification/logs/`。最终提交修复了两处仅影响工程验证顺序/跨 JDK 锁校验的问题：`Fakes` 创建动态代理前自动安装 `BukkitBootstrap`（消除干净 JVM 中 `org.bukkit.Registry` 静态初始化顺序依赖），`DependencyLockTest` 与 `update-dependency-lock.sh` 覆盖 JDK17/JDK21 两套 API 依赖并集（68 个 dep 条目），使 GitHub Actions 干净 runner 上 JDK17/JDK21 均 115 项全过。

| 验收项 | 命令（JDK） | 实际结果 | 证据日志 |
|---|---|---|---|
| JDK 17 默认完整构建 | `mvn -B clean verify`（JDK 17.0.21） | **BUILD SUCCESS**；115 tests / 0 failures / 0 errors / 0 skipped；10 组 JaCoCo 门槛全部 `All coverage checks have been met`；许可证校验通过 | `verify-2.3.1-jdk17.log` |
| JDK 21 交叉构建 | `mvn -B clean verify`（JDK 21.0.13.1） | **BUILD SUCCESS**；115 tests / 0 failures / 0 errors / 0 skipped；10 组 JaCoCo 门槛通过；`-Xlint:all -Werror --release 17` 无告警失败 | `verify-2.3.1-jdk21.log` |
| 离线构建 | `mvn -o -B clean verify`（JDK 17，预置本地仓库） | **BUILD SUCCESS**；115 tests / 0 failures / 0 errors / 0 skipped | `verify-2.3.1-offline-jdk17.log` |
| 安全 Profile 完整构建 | `mvn -B -Psecurity clean verify`（JDK 17，含测试） | **BUILD SUCCESS**；115 tests / 0 skipped；SpotBugs `BugInstance size is 0`；许可证校验通过；OSV 扫描 4 个运行时依赖 0 漏洞 | `verify-2.3.1-security-jdk17.log` |
| 仅打包 | `mvn -B -Dmaven.test.skip=true package` | 退出码 0；`target/XrWarp-2.3.1.jar` 存在（5,588,675 字节，含 shade 依赖） | 可复现日志 `reproducibility-2.3.1.log` |
| 8 个重点测试 | `mvn -B -Dtest=MainThreadStorageAffinityTest,MainThreadIoAffinityTest,FoliaRegionOwnershipTest,MultiServerFirstJoinStoreTest,CrossServerThreeNodeTest,RedisAuthHardeningTest,RtpFinalAuthorizationTest,FirstJoinStoreMemoryTest test` | **BUILD SUCCESS**；8 个测试类实际执行，共 11 tests / 0 failures / 0 errors / 0 skipped | `targeted-tests-20261217-225342.log` |
| 依赖树 | `mvn -B dependency:tree` | **BUILD SUCCESS**，输出不含 `SNAPSHOT`；`rg -n "SNAPSHOT" pom.xml` 无输出 | `dependency-tree-2.3.1.log` |
| 许可证脚本 | `bash verification/verify-license.sh target/XrWarp-2.3.1.jar`（`verify/package` 自动执行） | `LICENSE 校验通过` | 上述 verify 日志 |
| 可复现与依赖哈希 | 两个独立干净仓库执行 `mvn -o -B -Dmaven.test.skip=true clean package -Dmaven.repo.local=/tmp/m2-repro-{c,d}/repository` | 两次 BUILD SUCCESS；JAR SHA-256 均为 `2cf7…2e59`，`cmp` 完全一致；4 个运行时依赖 artifact 在两个仓库 SHA-256 一致 | `reproducibility-2.3.1.log` |

### 2.1 JDK 17 与安全 Profile 关键输出摘录

```text
[INFO] Tests run: 115, Failures: 0, Errors: 0, Skipped: 0
[INFO] All coverage checks have been met.（10 组 check 执行均通过）
LICENSE 校验通过：/home/user/Doubao/chats/38453971317871106/XrWarp/target/XrWarp-2.3.1.jar
[INFO] BUILD SUCCESS
```

```text
[INFO] Tests run: 115, Failures: 0, Errors: 0, Skipped: 0
[INFO] BugInstance size is 0
LICENSE 校验通过：.../target/XrWarp-2.3.1.jar
OSV com.zaxxer:HikariCP:5.1.0: 0 个漏洞
OSV com.h2database:h2:2.3.232: 0 个漏洞
OSV com.mysql:mysql-connector-j:8.4.0: 0 个漏洞
OSV org.mariadb.jdbc:mariadb-java-client:3.5.11: 0 个漏洞
OSV 依赖漏洞扫描通过：4 个运行时依赖，0 个已知漏洞
[INFO] BUILD SUCCESS
```

### 2.2 重点测试实际执行列表（11 项）

```text
[INFO] Tests run: 2, Failures: 0, Errors: 0, Skipped: 0 -- in com.xrwarp.animation.MainThreadIoAffinityTest
[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0 -- in com.xrwarp.module.RtpFinalAuthorizationTest
[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0 -- in com.xrwarp.network.CrossServerThreeNodeTest
[INFO] Tests run: 2, Failures: 0, Errors: 0, Skipped: 0 -- in com.xrwarp.network.RedisAuthHardeningTest
[INFO] Tests run: 2, Failures: 0, Errors: 0, Skipped: 0 -- in com.xrwarp.random.FoliaRegionOwnershipTest
[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0 -- in com.xrwarp.store.FirstJoinStoreMemoryTest
[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0 -- in com.xrwarp.store.MainThreadStorageAffinityTest
[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0 -- in com.xrwarp.store.MultiServerFirstJoinStoreTest
[INFO] Tests run: 11, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```

测试总数：53 个 `*Test.java` 文件 / 115 项测试（原基线 38 个测试类 / 93 项测试；本轮新增 15 个测试类且未删除任何既有测试）。`FoliaRegionOwnershipTest` 含 1000 次跨界坐标零违规扫描；`MultiServerFirstJoinStoreTest` 含 10000 轮并发/缓存一致性校验；`FirstJoinStoreMemoryTest` 使用 10 万/100 万虚拟记录验证容量上界与查询延迟；`MainThreadStorageAffinityTest` 与 `MainThreadIoAffinityTest` 使用受控阻塞/延迟注入断言事件/命令线程无 JDBC、文件写入/移动、磁盘读配置、网络线程 join 且 tick ≤ 50 ms。

### 2.3 JaCoCo 分项覆盖率（与 `pom.xml` 10 个 check 一致，按最终 `target/site/jacoco/jacoco.csv` 计算）

| JaCoCo 门禁 | 行覆盖 / 总行 | 覆盖率 | 门槛 |
|---|---|---|---|
| `check-random-math` | 786 / 910 | 86.4% | 0.70 |
| `check-store` | 675 / 929 | 72.7% | 0.70 |
| `check-network-protocol` | 435 / 476 | 91.4% | 0.70 |
| `check-animation-math` | 123 / 138 | 89.1% | 0.70 |
| `check-animation-orchestration` | 490 / 908 | 54.0% | 0.45 |
| `check-module-orchestration` | 362 / 594 | 60.9% | 0.50 |
| `check-command-orchestration` | 48 / 49 | 98.0% | 0.90 |
| `check-economy` | 51 / 53 | 96.2% | 0.90 |
| `check-claim-orchestration` | 81 / 86 | 94.2% | 0.90 |
| `check-claim-providers` | 193 / 342 | 56.4% | 0.50 |

全项目行覆盖（参考值，非门禁）：4,799 / 8,407 = 57.1%。所有门槛均未降低，沿用基线数值并在 `pom.xml` 中保持。

### 2.4 许可证内容实测

`verify-license.sh`（由 `exec-maven-plugin:3.1.1` 在 `verify` 阶段调用）与 `LicenseNoticeTest` 均通过。实测 JAR 内包含：

- 根路径 `LICENSE` 为 XrWarp GPLv3 正文（不再是 82,896 字节的 MySQL 手册；与根 `LICENSE`、`src/main/resources/LICENSE` 三者逐字节一致）；
- `THIRD_PARTY_NOTICES.txt`：列出 4 个实际 shade 依赖（HikariCP 5.1.0 Apache-2.0、H2 2.3.232 MPL-2.0/EPL-1.0、MySQL Connector/J 8.4.0 GPLv3 + FOSS Exception、MariaDB Java Client 3.5.11 LGPL-2.1），以及版本、URL、修改与重定位到 `com.xrwarp.libs.*` 的事实；历史审计说明 protobuf 已排除、不进入发布 JAR；
- `licenses/` 下各依赖完整许可证/版权正文与 MySQL FOSS Exception；`verify-license.sh` 强制校验不包含 protobuf / MySQL X DevAPI 等旧 shade 残留。

## 3. 真实服务端兼容矩阵（最终 JAR）

### 3.1 Paper 26.4 与 Folia 26.3 真实服务端 + 真实客户端

执行时间：2026-12-17 23:02–23:04（JDK17 JAR，SHA-256 `2cf7…2e59`）与 23:41–23:43（Release JAR，SHA-256 `605c…7749`）；测试权限桥 `verification/matrix-test-plugin/MatrixGrant.jar`（仅验收测试用，不进发布 JAR）。

```bash
XRS_MATRIX='Paper-26.4|/home/user/xrwarp-matrix-src/Paper-26.4|26.4;Folia-26.3|/home/user/xrwarp-matrix-src/Folia-26.3|26.3' \
  bash verification/run-server-matrix.sh
```

结果 **全部 PASS**，证据日志：`server-matrix-20261217-230204-summary.log` 及对应 `-Paper-26.4--*.log`、`-Folia-26.3--*.log`。

```text
===== Paper-26.4 =====
[Paper-26.4] 服务端已启动：[23:02:23 INFO]: Done (10.449s)!
[Paper-26.4] 首次进服 PASS：[XrWarp] 你已在新世界安家，这里就是你的出生点。
[Paper-26.4] RTP PASS：已随机传送到 world（391, 175）
[Paper-26.4] RTP 坐标：before=[-89.5d, -60.0d, -147.5d] after=[390.5d, -60.0d, 174.5d]
[Paper-26.4] 未显式授权 OP 的 send 拒绝 PASS
[Paper-26.4] 显式授权后 send PASS：已把 M19725P 提交传送到 server-2
[Paper-26.4] admin status/reload PASS
[Paper-26.4] 退服重进 PASS（无重复首次落点提示）
[Paper-26.4] 正常退服 PASS；首登 DONE 行数=1；H2=36864 字节
===== Folia-26.3 =====
[Folia-26.3] 服务端已启动：[23:03:28 INFO]: Done (9.439s)!
[Folia-26.3] 首次进服 PASS：[XrWarp] 你已在新世界安家，这里就是你的出生点。
[Folia-26.3] RTP PASS：已随机传送到 world（308, -620）
[Folia-26.3] RTP 坐标：before=[-363.50, 71.00, 575.50] after=[307.50, 69.00, -620.50]
[Folia-26.3] 未显式授权 OP 的 send 拒绝 PASS
[Folia-26.3] 显式授权后 send PASS：已把 M19795F 提交传送到 server-2
[Folia-26.3] admin status/reload PASS
[Folia-26.3] 退服重进 PASS（无重复首次落点提示）
[Folia-26.3] 正常退服 PASS；首登 DONE 行数=1；H2=36864 字节
服务端矩阵全部 PASS（Paper 26.4 + Folia 26.3）
```

Release JAR 复跑（`server-matrix-20261217-234056-*`）同样全部 PASS：Paper Done 9.486s、首登、RTP `(57,475)`、权限、send、status/reload、重进、关服、`DONE=1`；Folia Done 9.071s、首登、RTP `(373,576)`、权限、send、status/reload、重进、关服、`DONE=1`。两份 server.log 错误关键词 grep 0 命中。

**首轮 Folia 实时搜索预算抖动记录**：Release JAR 首次矩阵（23:39）Paper 全部通过；Folia 首登通过，但 `/xrwarp rtp` 实时搜索在 24 秒预算内返回客户端提示“未找到安全落点，请稍后再试”，服务端无 ThreadAccess/ERROR/Exception/崩溃。立即重跑（23:41–23:43）通过。失败现场日志已保留为 `observed-flake-20261217-2339-folia-server.log` 与 `observed-flake-20261217-2339-folia-client.log`，不删除、不伪装；原因与建议见第 6 节未验证边界与根目录报告风险 6。

对两份最终 `server.log` 执行 `grep -nE "Exception|ERROR|SEVERE|ThreadAccess|调度失败|未处理异常|Error occurred while enabling|Could not load"` 返回 0 匹配（退出码 1，即无命中）。测试服使用独立临时副本，未修改原测试服存档；服务端 Java 25.0.5+8。真实客户端为 Minecraft 26.4 / 26.3，加载时为测试权限桥显式授予权限，OP 未授权阶段被拒绝。

### 3.2 三节点跨服与 Redis 安全（受控 + 真实 Redis）

执行时间：2026-12-17 22:56 +08:00；证据日志：`cross-server-matrix-20261217-225613.log`。

```bash
bash verification/run-cross-server-matrix.sh
```

结果 **PASS**（脚本严格 `grep` 关键证据行，无 `|| true`）：

```text
XRW2-EVIDENCE three-node: A_SUCCESS=1 B_CONNECT=1 HLD=1 RES_OK=1 RES_FAIL=0 audit=SUCCESS early_result=deferred duplicate=settled-once nonholder=rejected timeout=once
[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0 -- in com.xrwarp.network.CrossServerThreeNodeTest
XRW2-EVIDENCE redis-auth: strong_secret_connected=true hmac_sha256=true plaintext_absent=true forged_rejected=true wrong_key_rejected=true expired_rejected=true replay_rejected=true constant_time_compare=true
XRW2-EVIDENCE redis-auth: weak_secret_cases=4 weak_secret_fail_closed=true local_proxy=true
[INFO] Tests run: 2, Failures: 0, Errors: 0, Skipped: 0 -- in com.xrwarp.network.RedisAuthHardeningTest
[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0 -- in com.xrwarp.network.RedisBusRealServerTest
跨服三节点与 Redis 安全验收矩阵 PASS
```

覆盖：A（请求）—B（持有玩家）—C（目标）三节点通过真实 RESP2 TCP Redis 协议；C 空服/早到结果/非持有者结果不提前结算；B 恰好一次 Connect、一次 HLD、一次正向 RES；A 恰好一次 SUCCESS 且审计 `SUCCESS`；无人持有只在超时失败；空/空白/短/33 字节全同字符弱密钥 4 例均 fail-closed 停用 Redis 且保留本地代理路径；合法 32 字节密钥 HMAC-SHA256 通过；伪造 `-`、错误密钥、过期时间戳、重放均拒绝并计数；真实 Redis 7.2.5 临时实例上 `RedisBus` PUBLISH/SUBSCRIBE 回环成功。

### 3.3 真实 MariaDB 10.11.20（最终 JAR 复验）

执行时间：2026-12-17 23:12 +08:00；Paper 26.4-53、真实 Minecraft 26.4 客户端、最终 JAR、MariaDB 10.11.20 `127.0.0.1:3307/xrwarp_live`。日志：`mariadb-final-2.3.1-server.log`、`mariadb-final-2.3.1-client.log`、`mariadb-final-2.3.1-db-query.txt`。

- 服务端日志：`存储后端已连接：MariaDB 127.0.0.1:3307/xrwarp_live`、`首次进服记录按 UUID 查询（不预载全表）…读缓存上限=4096 TTL=300000ms`、`跨服传送已启用`、`Done (9.252s)`。
- 真实客户端聊天：`[XrWarp] 你已在新世界安家，这里就是你的出生点。`
- 数据库实查：`xrwarp_first_join` 新增 1 行 `record_state=DONE world=world pos=(569.5,-60,243.5)`；表 `xrwarp_first_join`、`xrwarp_transfers` 由最终 JAR 自动建表/迁移（含 `revision` 列）。
- 服务端日志错误扫描无 ERROR/SEVERE/Exception/ThreadAccess 命中。

### 3.4 真实 MySQL 8.4.7 与领地插件（整改前基线历史证据）

以下日志已明确移入 `verification/logs/baseline-pre-remediation/`，采集于本轮 P0 代码整改前的 2026-12-17 14:18–15:28（UTC+8），**不是最终整改提交的重跑结果**，仅作为原有 2.3.1 存储/领地兼容性的历史背景证据：

- MySQL 8.4.7（3308，库 `xrwarp_live`）：`mysql-2.3.1-{server,client-chat}.log`、`mysql-2.3.1-rcon.txt`；`mysql-mariadb-2.3.1-db-query.txt`；新账号首登、`xrwarp_first_join DONE`、`xrwarp_transfers SENT` 与 MariaDB UTF-8 校验。
- Lands 9.3.0、Towny 0.103.2.0、WorldGuard 7.0.22（Paper 26.4）：`lands-2.3.1-*.log`、`towny-2.3.1-*.log`、`worldguard-2.3.1-*.log`；真实客户端在领地内拒绝（`领地=19`）、区域外 RTP 成功；WorldGuard 对应 `Extent` 构造器反射修复。
- 10 分钟高负载压测：`load-paper26.4-2.3.1-{samples.csv,summary.txt,console.log,rcon-raw.log,script.py}`（120 采样点，系统失败告警 0、XrWarp 异常 0）。

本轮未能在最终 JAR 上重跑 MySQL 8.4.7（本机 MySQL 二进制因 `libaio.so.1` 版本兼容问题无法启动：`mysqld: error while loading shared libraries: libaio.so.1: cannot open shared object file`，改用自带 libaio 后 `ld.so: Inconsistency detected`），因此 MySQL 8.4.7 与 Lands/Towny/WorldGuard 在最终提交上的端到端复验列为未验证/历史基线证据，不冒充当前结果。MariaDB 最终复验已通过（3.3）。

### 3.5 真实代理三节点端到端：尝试记录与未验证

本轮准备了 Paper 26.4 三后端 a/b/c、MariaDB 共享库与真实 Redis 7.2.5，并启动本机已有 BungeeCord 构建（版本 `git:BungeeCord-Proxy:26.1-R0.1-SNAPSHOT:17d5d8c:2113`）。Minecraft 26.4 客户端能以 TCP 连到代理监听端口（代理日志 `InitialHandler has connected`），但握手停在客户端 `Connecting to 127.0.0.1:<port>`，代理未完成登录/Host 阶段也无后续日志；客户端一直未进入后端 b，因此未能执行 A（控制台请求）—B（持有玩家）—C（目标）的真实代理转移。现场证据：`/tmp/xr-proxy-e2e/proxy/proxy.log`、`/tmp/xr-proxy-e2e/client.log`（临时目录，未提交）。

结论：**真实 BungeeCord/Velocity 代理三节点端到端未验证**。现有代理二进制构建于 26.1 周期、与本机 26.4 客户端/后端协议不匹配，且不允许从不可信来源下载新的代理代码；这是外部环境/协议版本阻塞。已通过的替代证据是 3.2 的三节点协议端到端（受控 RESP2 + 真实 Redis）与 3.1 的真实 Paper/Folia 服务端上的 `/xrwarp send` 权限和提交提示验证。按提示词要求，该项如实列为外部阻塞与未验证边界，不宣称兼容性满分。

## 4. 整改前基线日志归档说明

`verification/logs/baseline-pre-remediation/` 保存整改前的旧日志（包括旧 `paper26.4/folia26.3/load`、`mysql/maria`、`lands/towny/worldguard`）。这些旧日志在原 `README` 中曾作为 2.3.1 证据，采集时被测 JAR SHA-256 为 `2d799f…4070`（6,841,229 字节），与最终 JAR（JDK17 `2cf7…2e59` 5,588,675 字节 / JDK21 与 Release `605c…7749` 5,584,374 字节）不同，因此严禁作为最终整改验收输出引用；仅保留作比较和回归背景。最终提交的有效证据以本文件第 2、3 节列出的文件为准。

## 5. CI 与发布状态

- **实际 CI 结果（通过）**：提交 `6e72d6c` 的 GitHub Actions CI run `50090261405` completed/success（`https://github.com/3368488233/XrWarp/actions/runs/50090261405`）。`Verify (JDK 17)` 与 `Verify (JDK 21)` 均输出 `Tests run: 115, Failures: 0, Errors: 0, Skipped: 0`、JaCoCo 10 组门槛通过、`LICENSE 校验通过`、BUILD SUCCESS。早期 run `50087968327`（00708e1）和 `50089003509`（af8d9c1）暴露的两个可复现 CI 问题（测试顺序触发 `Registry` 静态初始化失败；干净 JDK21 仓库缺少另一套 API 变体的锁条目）已在最终提交 `6e72d6c` 修复并被该次绿色运行覆盖。
- **实际 Release 结果（通过）**：tag `v2.3.1` 的 Release run `50090270246` completed/success（`https://github.com/3368488233/XrWarp/actions/runs/50090270246`），Release id `486605173` 已发布（`https://github.com/3368488233/XrWarp/releases/tag/v2.3.1`，published_at `2026-12-17T15:36:31Z`）。三资产：`SHA256SUMS.txt`（173 字节，sha256 `b49190b6…6565`）、`XrWarp-2.3.1.jar`（5,584,374 字节，sha256 `605c1cdffdaaa7b5e99be5cafb7fbdc0a31345bd7b6685cb38131801b19e7749`）、`XrWarp-source-2.3.1.zip`（6,073,699 字节，sha256 `f98ef140a0b2f6ad7e06a02ac7f4ed89906a2350dc22eac3fc186f69bdeb8457`）。下载到 `/tmp/xr-release-check` 后 `sha256sum -c SHA256SUMS.txt` 输出 JAR OK、source zip OK；JAR 内根 LICENSE（35,147 字节 GPLv3）、THIRD_PARTY_NOTICES.txt、licenses/ 8 文件、`plugin.yml version: 2.3.1` 齐全；source zip 含同一 LICENSE/声明与 `pom.xml`；Release JAR 复跑 Paper/Folia 矩阵 PASS。证据记录：`verification/logs/github-actions-release-20261217.txt`。
- **未完成的 workflow 加固（外部阻塞）**：本机 GitHub 凭证为经典 OAuth token，`x-oauth-scopes: repo`，缺少 `workflow` scope。推送修改 `.github/workflows/ci.yml` 被 GitHub 拒绝：`refusing to allow an OAuth App to create or update workflow '.github/workflows/ci.yml' without 'workflow' scope`；Contents API 更新返回 `404 Not Found`。因此实际运行的两条远程工作流仍是整改前旧版（Action 使用 `@v4` 等可变 tag，CI 只读权限未声明，仅执行 `mvn -B verify`，不执行 SpotBugs/OSV，Release 无独立安全 gate）。
- **加固版工作流已备好**：完整可审阅副本位于 `verification/workflows/ci.yml` 与 `verification/workflows/release.yml`：CI `permissions: contents: read`、JDK 17/21 执行 `mvn -B -Psecurity verify`（SpotBugs 失败关闭 + OSV + 许可证）、全部第三方 Action 固定 40 位 commit SHA；Release `gate` job 执行同一安全门禁，`publish` 依赖 `gate` 且写权限仅限 `publish`。应用方式见 `verification/workflows/README.md`，需由具备 `workflow` scope 的维护者替换并重新验证。该项按“缺少必要凭证”的外部阻塞如实记录，不冒充完成。
- **本地等效安全门禁（通过）**：`verify-2.3.1-security-jdk17.log`：115 tests、`BugInstance size is 0`、OSV 4 个运行时依赖 0 漏洞、许可证校验通过、BUILD SUCCESS。

## 6. 未验证边界

- 真实 BungeeCord/Velocity 代理三节点端到端：外部阻塞（3.5）。
- MySQL 8.4.7 与 Lands/Towny/WorldGuard：最终 JAR 未重跑，仅整改前历史基线证据（3.4）；MariaDB 10.11.20 已最终复验（3.3）。
- GriefPrevention / Residence / RedProtect 真实服务端端到端：仅有反射适配代码路径与单测，未在真实服验证。
- 真实网络分区、多节点 Redis TLS/ACL 与跨机时钟漂移：协议层过期/重放/伪造成对测试已覆盖，生产网络隔离需运维保障。
- GitHub 工作流加固因凭证缺少 `workflow` scope 无法推送远程，见第 5 节；远程旧 CI/Release 已成功运行，本地等效命令（含 `-Psecurity`）全部通过。
- Folia 全新世界首次实时 RTP 搜索预算抖动：23:39 首轮在未预热点池的刚生成世界执行 `/xrwarp rtp` 时 24 秒预算耗尽并提示“未找到安全落点”，无异常/跨区访问/崩溃，23:42 重跑通过；失败日志 `observed-flake-20261217-2339-folia-*` 已保留。建议生产预热点池或提高搜索预算。