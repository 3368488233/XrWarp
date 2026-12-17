# XrWarp 2.3.1 整改报告与验收清单

整改对象：`https://github.com/3368488233/XrWarp/`（基线版本 2.3.1，整改前 `main` 提交 `bbcc3b2`，原始发布 `9c3bdee`）。本报告记录全部整改、验证证据、兼容矩阵、剩余风险、回滚方案与 19 项验收清单。所有详细日志位于 `verification/logs/`，验证环境与输出见 [VERIFICATION.md](VERIFICATION.md)。

## 1. 变更摘要

### P0 阻断项

- **P0-01 主线程/实体线程 JDBC**：`FirstJoinService` 将首次进服拆为异步登录阶段与同步出生事件；`PENDING` 仅在异步阶段持久化成功后才进入同步事件，持久化/读取失败 fail-closed 回到默认出生；`PlayerSpawnLocationEvent` 只读内存计划，零 JDBC。`AdminCommand` 的 `clear` 与 `migrate` 移入专用异步执行器并回调主线程结果；`LegacyH2Migrator` 的文件/数据库 I/O 只在异步执行器执行。新增 `MainThreadStorageAffinityTest`，慢数据库/延迟注入下实体/命令线程无 JDBC、单 tick ≤ 50 ms。
- **P0-02 主线程/实体线程文件 IO 与网络线程 join**：`AnimationRecoveryStore` 改为专用异步 I/O 队列持久化/删除并回调确认；`RtpAnimationService`、`AnimationCameraController`、`AnimationRecovery`、`AnimationWatchdog`、`AnimationSession`、`AnimationStateRecovery` 消除实体线程文件写入/移动。`XrConfig`/`XrWarpPlugin` 的 reload 在异步线程读取配置、关闭/重建网络并在主线程原子替换快照；`CrossServerService`/`RedisBus` 关闭不再在命令线程 join/awaitTermination；`SpotPoolManager` 关服改为有界交接。新增 `MainThreadIoAffinityTest`，受控阻塞下 tick ≤ 50 ms。
- **P0-03 Folia 5×5 邻区块跨区域读取**：新增 `ProbeChunk`/`ProbeOutcome`，`SafetyGate` 与 `SpotPoolCandidatePipeline` 把 5×5 邻域按区块拆分到所属区域线程执行后汇总；取消/超时/卸载幂等完成 Future 并释放票据；Paper 单区域路径保持完整检查。新增 `FoliaRegionOwnershipTest` 覆盖 1000 次跨界坐标零违规；真实 Folia 26.3 运行矩阵无 `ThreadAccess`/调度异常。
- **P0-04 多服 `FirstJoinStore` 缓存与 DONE 覆盖**：`FirstJoinStore` 启动不再全量预载，登录按 UUID 查询共享数据库；缓存改为有界 LRU + TTL（默认 4096 / 300000 ms）；SQL 使用 `revision` 乐观并发与条件写，新 `PENDING` 不覆盖已有 `DONE`，并发首登只有一个计划生效；读取失败 fail-closed。新增 `MultiServerFirstJoinStoreTest`（两活跃 store 共享库即时可见、并发首登、10000 轮零竞态）。
- **P0-05 默认 OP 权限**：`plugin.yml` 中 `xrwarp.admin` / `xrwarp.crossserver` 默认值改为 `false`，`xrwarp.rtp` 保持 `true`；`AdminCommand`/`CrossServerService` 玩家（含 OP）必须显式授权，控制台/RCON 保留管理语义；README 安装与权限章节已更新显式授权示例。新增 `CommandPermissionTest`、`CommandTabTest`。
- **P0-06 依赖锁定与可复现构建**：`pom.xml` 固定 Paper 本地别名 `1.20.4-R0.1-pinned176` / `1.20.6-R0.1-pinned127`，映射上游 timestamped 版本并记录 JAR/POM SHA-256；提交 `verification/dependency-lock.properties`、`third_party/maven-repo/`、`verification/update-dependency-lock.sh` 与 `DependencyLockTest`，验证无 `SNAPSHOT`；锁文件同时覆盖 JDK17/JDK21 两套 Paper API 依赖并集（68 个 dep 条目），任一 JDK 构建均校验当前实际依赖哈希；新增固定 `project.build.outputTimestamp`，两个干净仓库构建 JAR 字节一致；离线 `mvn -o -B clean verify` 通过。另修复测试基础设施的顺序依赖：`Fakes` 创建 World/Player/ArmorStand/Server 代理前自动调用 `BukkitBootstrap.install()`，避免 CI 干净 JVM 中 `org.bukkit.Registry` 被未引导的静态初始化永久污染（GitHub Actions JDK17/JDK21 均 115 项全过）。
- **P0-07 许可证与第三方声明**：根 `LICENSE` 与 `src/main/resources/LICENSE` 均为 XrWarp GPLv3 正文（35,147 字节，SHA-256 `8ceb4b9e…b903`）；新增 `THIRD_PARTY_NOTICES.txt` 与 `licenses/` 完整依赖许可文本（Apache-2.0、BSD-3-Clause、EPL-1.0、GPL-2.0、GPL-3.0、LGPL-2.1、MPL-2.0、MySQL Connector/J FOSS Exception 手册）；排除 protobuf 与其他未使用依赖；`verify-license.sh`（exec-maven-plugin 3.1.1，替代 antrun 修复 SIGPIPE 问题）与 `LicenseNoticeTest` 自动门禁；根 LICENSE、资源 LICENSE 与 JAR 内 LICENSE 哈希一致。

### P1 高优先级

- **P1-01 三节点结果抢先结算**：`CrossServerService` 目标服 C 无本地玩家不发布失败；只有持有者 B 的 HLD + 正向 RES 生效；请求单一终结、早到/非持有者/重复结果不提前结算；无人持有仅超时失败一次；审计记录最终状态。新增 `CrossServerThreeNodeTest` 与 `run-cross-server-matrix.sh`。
- **P1-02 Redis 弱密钥与明文认证**：新增 `CrossServerCrypto`，`XRW2` + HMAC-SHA256 签名，消息不含原始共享密钥，`MessageDigest.isEqual` 常量时间比较；空/短/含非法字符密钥 fail-closed 停用 Redis 协调并记录告警；错误密钥、过期、重放拒绝并计数。新增 `RedisAuthHardeningTest` 与真实 Redis 7.2.5 `RedisBusRealServerTest`。

### P2 中优先级

- **P2-01 FirstJoinStore 内存无界**：有界 LRU + TTL、按 UUID 查询、不预载全表；`FirstJoinStoreMemoryTest` 验证 10 万/100 万记录下常驻内存有界、查询延迟可测、淘汰后已有 DONE 不会重新随机。
- **P2-02 异步取点后权限复核**：`TeleportService`/`RtpModule` 在最终扣费/传送前重新检查权限、模块开关、provider requirement、战斗/坐骑/死亡/冷却/费用余额；失败不传送不扣费并释放点池票据；reload 使旧搜索提交失效。新增 `RtpFinalAuthorizationTest`，并修正控制台权限判定。
- **P2-03 CI 安全门禁**：`pom.xml` compiler 配置 `-Xlint:all -Werror`；新增 `security` profile：SpotBugs 失败关闭 + `security-scan.sh` 对 4 个运行时依赖执行 OSV 漏洞扫描 + 许可证校验；新增 `verification/security-scan.sh`、`spotbugs-exclude.xml`；加固后的 `ci.yml`/`release.yml`（Action 固定 40 位 SHA、CI 只读、Release gate）保存在 `verification/workflows/`。**外部阻塞**：本机凭证仅含 `repo` scope，缺少 `workflow` scope，GitHub 拒绝推送 `.github/workflows/*`（`refusing to allow an OAuth App to create or update workflow … without workflow scope`），Contents API 返回 404，故远程工作流暂未替换，需有 workflow 权限的凭证应用 `verification/workflows/`。

### P3 架构与可维护性

- **P3-01**：拆分并集中 `NmsVersionAdapter`（启动能力探测，缺失时关闭动画回退普通传送）、`CatchLog` 限流上下文日志（`CatchLogTest`），消除主源码所有 `catch (Throwable ignored)`；`ArchitectureGuardTest` 强化行数上限、Throwable 捕获规范与 NMS 类加载集中约束；`AnimationMovementLock` 等状态组件独立；`ChunkLoadLimiter` 增加 Folia 运行时检测避免异步线程读取 TPS；`AdminCommand`/`CrossServerService` 支持控制台与 RCON；`run-server-matrix.sh` 增加独立测试权限桥 `MatrixGrant`（避免旧 LuckPerms 在 Paper 26.4 命令节点序列化异常）并严格校验首登 DONE、H2 与日志错误。

## 2. 完整修改文件列表

相对整改前基线 `bbcc3b2` 的完整差异（由 `git diff --cached --name-status --find-renames bbcc3b2` 核对，共 174 个文件，含新增、修改、删除/移动；文档、测试与日志归档一并列出）：

- `A` 新增：`CHANGELOG.md`
- `M` 修改：`README.md`
- `A` 新增：`REMEDIATION_REPORT.md`
- `M` 修改：`VERIFICATION.md`
- `M` 修改：`pom.xml`
- `M` 修改：`src/main/java/com/xrwarp/XrWarpPlugin.java`
- `M` 修改：`src/main/java/com/xrwarp/animation/AnimationCameraController.java`
- `A` 新增：`src/main/java/com/xrwarp/animation/AnimationMovementLock.java`
- `M` 修改：`src/main/java/com/xrwarp/animation/AnimationRecovery.java`
- `M` 修改：`src/main/java/com/xrwarp/animation/AnimationRecoveryStore.java`
- `M` 修改：`src/main/java/com/xrwarp/animation/AnimationSession.java`
- `M` 修改：`src/main/java/com/xrwarp/animation/AnimationStateRecovery.java`
- `M` 修改：`src/main/java/com/xrwarp/animation/AnimationWatchdog.java`
- `M` 修改：`src/main/java/com/xrwarp/animation/RtpAnimationService.java`
- `M` 修改：`src/main/java/com/xrwarp/animation/camera/CameraRigs.java`
- `M` 修改：`src/main/java/com/xrwarp/animation/camera/ClientChunkCacheWarmup.java`
- `A` 新增：`src/main/java/com/xrwarp/animation/camera/NmsVersionAdapter.java`
- `M` 修改：`src/main/java/com/xrwarp/animation/camera/PacketCameraRig.java`
- `M` 修改：`src/main/java/com/xrwarp/claim/ClaimRegistry.java`
- `M` 修改：`src/main/java/com/xrwarp/claim/provider/AbstractProvider.java`
- `M` 修改：`src/main/java/com/xrwarp/claim/provider/Reflect.java`
- `M` 修改：`src/main/java/com/xrwarp/claim/provider/TownyProvider.java`
- `M` 修改：`src/main/java/com/xrwarp/claim/provider/WorldGuardProvider.java`
- `M` 修改：`src/main/java/com/xrwarp/command/AdminCommand.java`
- `M` 修改：`src/main/java/com/xrwarp/config/XrConfig.java`
- `M` 修改：`src/main/java/com/xrwarp/module/FirstJoinService.java`
- `M` 修改：`src/main/java/com/xrwarp/module/RtpModule.java`
- `M` 修改：`src/main/java/com/xrwarp/module/TeleportService.java`
- `A` 新增：`src/main/java/com/xrwarp/network/CrossServerCrypto.java`
- `M` 修改：`src/main/java/com/xrwarp/network/CrossServerService.java`
- `M` 修改：`src/main/java/com/xrwarp/network/RedisBus.java`
- `M` 修改：`src/main/java/com/xrwarp/random/BadSpotLedger.java`
- `M` 修改：`src/main/java/com/xrwarp/random/ChunkLoadLimiter.java`
- `A` 新增：`src/main/java/com/xrwarp/random/ProbeChunk.java`
- `A` 新增：`src/main/java/com/xrwarp/random/ProbeOutcome.java`
- `M` 修改：`src/main/java/com/xrwarp/random/RandomSearchRunner.java`
- `M` 修改：`src/main/java/com/xrwarp/random/SafetyGate.java`
- `M` 修改：`src/main/java/com/xrwarp/random/SpotPoolCandidatePipeline.java`
- `M` 修改：`src/main/java/com/xrwarp/random/SpotPoolManager.java`
- `M` 修改：`src/main/java/com/xrwarp/scheduler/FoliaSchedulerAdapter.java`
- `M` 修改：`src/main/java/com/xrwarp/store/Database.java`
- `M` 修改：`src/main/java/com/xrwarp/store/FirstJoinStore.java`
- `M` 修改：`src/main/java/com/xrwarp/store/LegacyH2Migrator.java`
- `A` 新增：`src/main/java/com/xrwarp/util/CatchLog.java`
- `M` 修改：`src/main/java/com/xrwarp/util/CmiBackBridge.java`
- `A` 新增：`src/main/resources/LICENSE`
- `A` 新增：`src/main/resources/THIRD_PARTY_NOTICES.txt`
- `M` 修改：`src/main/resources/config.yml`
- `A` 新增：`src/main/resources/licenses/Apache-2.0.txt`
- `A` 新增：`src/main/resources/licenses/BSD-3-Clause.txt`
- `A` 新增：`src/main/resources/licenses/EPL-1.0.txt`
- `A` 新增：`src/main/resources/licenses/GPL-2.0.txt`
- `A` 新增：`src/main/resources/licenses/GPL-3.0.txt`
- `A` 新增：`src/main/resources/licenses/LGPL-2.1.txt`
- `A` 新增：`src/main/resources/licenses/MPL-2.0.txt`
- `A` 新增：`src/main/resources/licenses/mysql-connector-j-LICENSE.txt`
- `M` 修改：`src/main/resources/plugin.yml`
- `M` 修改：`src/test/java/com/xrwarp/ArchitectureGuardTest.java`
- `A` 新增：`src/test/java/com/xrwarp/DependencyLockTest.java`
- `A` 新增：`src/test/java/com/xrwarp/LicenseNoticeTest.java`
- `M` 修改：`src/test/java/com/xrwarp/animation/AnimationLifecycleTest.java`
- `A` 新增：`src/test/java/com/xrwarp/animation/MainThreadIoAffinityTest.java`
- `A` 新增：`src/test/java/com/xrwarp/animation/camera/NmsVersionAdapterTest.java`
- `A` 新增：`src/test/java/com/xrwarp/command/CommandPermissionTest.java`
- `A` 新增：`src/test/java/com/xrwarp/command/CommandTabTest.java`
- `M` 修改：`src/test/java/com/xrwarp/module/FirstJoinServiceTest.java`
- `A` 新增：`src/test/java/com/xrwarp/module/RtpFinalAuthorizationTest.java`
- `M` 修改：`src/test/java/com/xrwarp/module/TeleportServiceTest.java`
- `M` 修改：`src/test/java/com/xrwarp/network/CrossServerBukkitPathTest.java`
- `M` 修改：`src/test/java/com/xrwarp/network/CrossServerServiceProtocolTest.java`
- `A` 新增：`src/test/java/com/xrwarp/network/CrossServerThreeNodeTest.java`
- `A` 新增：`src/test/java/com/xrwarp/network/RedisAuthHardeningTest.java`
- `A` 新增：`src/test/java/com/xrwarp/network/RedisBusRealServerTest.java`
- `A` 新增：`src/test/java/com/xrwarp/random/FoliaRegionOwnershipTest.java`
- `A` 新增：`src/test/java/com/xrwarp/store/FirstJoinStoreMemoryTest.java`
- `M` 修改：`src/test/java/com/xrwarp/store/FirstJoinStoreTest.java`
- `A` 新增：`src/test/java/com/xrwarp/store/MainThreadStorageAffinityTest.java`
- `A` 新增：`src/test/java/com/xrwarp/store/MultiServerFirstJoinStoreTest.java`
- `A` 新增：`src/test/java/com/xrwarp/testsupport/UnsafeAllocator.java`
- `M` 修改：`src/test/java/com/xrwarp/testutil/Fakes.java`
- `A` 新增：`src/test/java/com/xrwarp/util/CatchLogTest.java`
- `A` 新增：`third_party/maven-repo/io/papermc/paper/paper-api/1.20.4-R0.1-pinned176/UPSTREAM_VERSION`
- `A` 新增：`third_party/maven-repo/io/papermc/paper/paper-api/1.20.4-R0.1-pinned176/paper-api-1.20.4-R0.1-pinned176.jar`
- `A` 新增：`third_party/maven-repo/io/papermc/paper/paper-api/1.20.4-R0.1-pinned176/paper-api-1.20.4-R0.1-pinned176.jar.md5`
- `A` 新增：`third_party/maven-repo/io/papermc/paper/paper-api/1.20.4-R0.1-pinned176/paper-api-1.20.4-R0.1-pinned176.jar.sha1`
- `A` 新增：`third_party/maven-repo/io/papermc/paper/paper-api/1.20.4-R0.1-pinned176/paper-api-1.20.4-R0.1-pinned176.jar.sha256`
- `A` 新增：`third_party/maven-repo/io/papermc/paper/paper-api/1.20.4-R0.1-pinned176/paper-api-1.20.4-R0.1-pinned176.pom`
- `A` 新增：`third_party/maven-repo/io/papermc/paper/paper-api/1.20.4-R0.1-pinned176/paper-api-1.20.4-R0.1-pinned176.pom.md5`
- `A` 新增：`third_party/maven-repo/io/papermc/paper/paper-api/1.20.4-R0.1-pinned176/paper-api-1.20.4-R0.1-pinned176.pom.sha1`
- `A` 新增：`third_party/maven-repo/io/papermc/paper/paper-api/1.20.4-R0.1-pinned176/paper-api-1.20.4-R0.1-pinned176.pom.sha256`
- `A` 新增：`third_party/maven-repo/io/papermc/paper/paper-api/1.20.6-R0.1-pinned127/UPSTREAM_VERSION`
- `A` 新增：`third_party/maven-repo/io/papermc/paper/paper-api/1.20.6-R0.1-pinned127/paper-api-1.20.6-R0.1-pinned127.jar`
- `A` 新增：`third_party/maven-repo/io/papermc/paper/paper-api/1.20.6-R0.1-pinned127/paper-api-1.20.6-R0.1-pinned127.jar.md5`
- `A` 新增：`third_party/maven-repo/io/papermc/paper/paper-api/1.20.6-R0.1-pinned127/paper-api-1.20.6-R0.1-pinned127.jar.sha1`
- `A` 新增：`third_party/maven-repo/io/papermc/paper/paper-api/1.20.6-R0.1-pinned127/paper-api-1.20.6-R0.1-pinned127.jar.sha256`
- `A` 新增：`third_party/maven-repo/io/papermc/paper/paper-api/1.20.6-R0.1-pinned127/paper-api-1.20.6-R0.1-pinned127.pom`
- `A` 新增：`third_party/maven-repo/io/papermc/paper/paper-api/1.20.6-R0.1-pinned127/paper-api-1.20.6-R0.1-pinned127.pom.md5`
- `A` 新增：`third_party/maven-repo/io/papermc/paper/paper-api/1.20.6-R0.1-pinned127/paper-api-1.20.6-R0.1-pinned127.pom.sha1`
- `A` 新增：`third_party/maven-repo/io/papermc/paper/paper-api/1.20.6-R0.1-pinned127/paper-api-1.20.6-R0.1-pinned127.pom.sha256`
- `A` 新增：`verification/dependency-lock.properties`
- `M` 修改：`verification/logs/README.md`
- `R100` 重命名：`verification/logs/folia26.3-2.3.1-client-chat.log -> verification/logs/baseline-pre-remediation/folia26.3-2.3.1-client-chat.log`
- `R100` 重命名：`verification/logs/folia26.3-2.3.1-rcon-send.txt -> verification/logs/baseline-pre-remediation/folia26.3-2.3.1-rcon-send.txt`
- `R100` 重命名：`verification/logs/folia26.3-2.3.1-server.log -> verification/logs/baseline-pre-remediation/folia26.3-2.3.1-server.log`
- `R100` 重命名：`verification/logs/lands-2.3.1-client-chat.log -> verification/logs/baseline-pre-remediation/lands-2.3.1-client-chat.log`
- `R100` 重命名：`verification/logs/lands-2.3.1-rcon.txt -> verification/logs/baseline-pre-remediation/lands-2.3.1-rcon.txt`
- `R100` 重命名：`verification/logs/lands-2.3.1-server.log -> verification/logs/baseline-pre-remediation/lands-2.3.1-server.log`
- `R100` 重命名：`verification/logs/load-paper26.4-2.3.1-console.log -> verification/logs/baseline-pre-remediation/load-paper26.4-2.3.1-console.log`
- `R100` 重命名：`verification/logs/load-paper26.4-2.3.1-rcon-raw.log -> verification/logs/baseline-pre-remediation/load-paper26.4-2.3.1-rcon-raw.log`
- `R100` 重命名：`verification/logs/load-paper26.4-2.3.1-samples.csv -> verification/logs/baseline-pre-remediation/load-paper26.4-2.3.1-samples.csv`
- `R100` 重命名：`verification/logs/load-paper26.4-2.3.1-script.py -> verification/logs/baseline-pre-remediation/load-paper26.4-2.3.1-script.py`
- `R100` 重命名：`verification/logs/load-paper26.4-2.3.1-summary.txt -> verification/logs/baseline-pre-remediation/load-paper26.4-2.3.1-summary.txt`
- `R100` 重命名：`verification/logs/maria-2.3.1-client-chat.log -> verification/logs/baseline-pre-remediation/maria-2.3.1-client-chat.log`
- `R100` 重命名：`verification/logs/maria-2.3.1-rcon.txt -> verification/logs/baseline-pre-remediation/maria-2.3.1-rcon.txt`
- `R100` 重命名：`verification/logs/maria-2.3.1-server.log -> verification/logs/baseline-pre-remediation/maria-2.3.1-server.log`
- `R100` 重命名：`verification/logs/mysql-2.3.1-client-chat.log -> verification/logs/baseline-pre-remediation/mysql-2.3.1-client-chat.log`
- `R100` 重命名：`verification/logs/mysql-2.3.1-rcon.txt -> verification/logs/baseline-pre-remediation/mysql-2.3.1-rcon.txt`
- `R100` 重命名：`verification/logs/mysql-2.3.1-server.log -> verification/logs/baseline-pre-remediation/mysql-2.3.1-server.log`
- `R100` 重命名：`verification/logs/mysql-mariadb-2.3.1-db-query.txt -> verification/logs/baseline-pre-remediation/mysql-mariadb-2.3.1-db-query.txt`
- `R100` 重命名：`verification/logs/paper26.4-2.3.1-client-chat.log -> verification/logs/baseline-pre-remediation/paper26.4-2.3.1-client-chat.log`
- `R100` 重命名：`verification/logs/paper26.4-2.3.1-rcon-send.txt -> verification/logs/baseline-pre-remediation/paper26.4-2.3.1-rcon-send.txt`
- `R100` 重命名：`verification/logs/paper26.4-2.3.1-server.log -> verification/logs/baseline-pre-remediation/paper26.4-2.3.1-server.log`
- `R100` 重命名：`verification/logs/paper26.4-2.3.1-thirdparty-diagnostic.log -> verification/logs/baseline-pre-remediation/paper26.4-2.3.1-thirdparty-diagnostic.log`
- `R100` 重命名：`verification/logs/towny-2.3.1-client-chat.log -> verification/logs/baseline-pre-remediation/towny-2.3.1-client-chat.log`
- `R100` 重命名：`verification/logs/towny-2.3.1-rcon.txt -> verification/logs/baseline-pre-remediation/towny-2.3.1-rcon.txt`
- `R100` 重命名：`verification/logs/towny-2.3.1-server.log -> verification/logs/baseline-pre-remediation/towny-2.3.1-server.log`
- `R100` 重命名：`verification/logs/worldguard-2.3.1-client-chat.log -> verification/logs/baseline-pre-remediation/worldguard-2.3.1-client-chat.log`
- `R100` 重命名：`verification/logs/worldguard-2.3.1-rcon.txt -> verification/logs/baseline-pre-remediation/worldguard-2.3.1-rcon.txt`
- `R100` 重命名：`verification/logs/worldguard-2.3.1-server.log -> verification/logs/baseline-pre-remediation/worldguard-2.3.1-server.log`
- `A` 新增：`verification/logs/cross-server-matrix-20261217-225613.log`
- `A` 新增：`verification/logs/dependency-tree-2.3.1.log`
- `A` 新增：`verification/logs/github-actions-release-20261217.txt`
- `A` 新增：`verification/logs/mariadb-final-2.3.1-client.log`
- `A` 新增：`verification/logs/mariadb-final-2.3.1-db-query.txt`
- `A` 新增：`verification/logs/mariadb-final-2.3.1-server.log`
- `A` 新增：`verification/logs/observed-flake-20261217-2339-folia-client.log`
- `A` 新增：`verification/logs/observed-flake-20261217-2339-folia-server.log`
- `A` 新增：`verification/logs/reproducibility-2.3.1.log`
- `A` 新增：`verification/logs/server-matrix-20261217-230204-Folia-26.3--admin.txt`
- `A` 新增：`verification/logs/server-matrix-20261217-230204-Folia-26.3--client1-chat.log`
- `A` 新增：`verification/logs/server-matrix-20261217-230204-Folia-26.3--client2-chat.log`
- `A` 新增：`verification/logs/server-matrix-20261217-230204-Folia-26.3--server.log`
- `A` 新增：`verification/logs/server-matrix-20261217-230204-Paper-26.4--admin.txt`
- `A` 新增：`verification/logs/server-matrix-20261217-230204-Paper-26.4--client1-chat.log`
- `A` 新增：`verification/logs/server-matrix-20261217-230204-Paper-26.4--client2-chat.log`
- `A` 新增：`verification/logs/server-matrix-20261217-230204-Paper-26.4--server.log`
- `A` 新增：`verification/logs/server-matrix-20261217-230204-summary.log`
- `A` 新增：`verification/logs/server-matrix-20261217-234056-Folia-26.3--admin.txt`
- `A` 新增：`verification/logs/server-matrix-20261217-234056-Folia-26.3--client1-chat.log`
- `A` 新增：`verification/logs/server-matrix-20261217-234056-Folia-26.3--client2-chat.log`
- `A` 新增：`verification/logs/server-matrix-20261217-234056-Folia-26.3--server.log`
- `A` 新增：`verification/logs/server-matrix-20261217-234056-Paper-26.4--admin.txt`
- `A` 新增：`verification/logs/server-matrix-20261217-234056-Paper-26.4--client1-chat.log`
- `A` 新增：`verification/logs/server-matrix-20261217-234056-Paper-26.4--client2-chat.log`
- `A` 新增：`verification/logs/server-matrix-20261217-234056-Paper-26.4--server.log`
- `A` 新增：`verification/logs/server-matrix-20261217-234056-summary.log`
- `A` 新增：`verification/logs/targeted-tests-20261217-225342.log`
- `M` 修改：`verification/logs/verify-2.3.1-jdk17.log`
- `M` 修改：`verification/logs/verify-2.3.1-jdk21.log`
- `A` 新增：`verification/logs/verify-2.3.1-offline-jdk17.log`
- `A` 新增：`verification/logs/verify-2.3.1-security-jdk17.log`
- `A` 新增：`verification/matrix-test-plugin/MatrixGrant.jar`
- `A` 新增：`verification/matrix-test-plugin/README.md`
- `A` 新增：`verification/matrix-test-plugin/plugin.yml`
- `A` 新增：`verification/matrix-test-plugin/src/matrix/MatrixGrantPlugin.java`
- `A` 新增：`verification/run-cross-server-matrix.sh`
- `A` 新增：`verification/run-server-matrix.sh`
- `A` 新增：`verification/security-scan.sh`
- `A` 新增：`verification/spotbugs-exclude.xml`
- `A` 新增：`verification/update-dependency-lock.sh`
- `A` 新增：`verification/verify-license.sh`
- `A` 新增：`verification/workflows/README.md`
- `A` 新增：`verification/workflows/ci.yml`
- `A` 新增：`verification/workflows/release.yml`

说明：`verification/logs/baseline-pre-remediation/*` 是从原 `verification/logs/` 移出的整改前旧日志（Git 识别为删除+新增），仅作历史兼容证据；有效最终日志为 `verification/logs/` 顶层的新文件（含 `github-actions-release-20261217.txt` 与保留的 `observed-flake-20261217-2339-folia-*`）。

## 3. 实际命令与环境输出摘要

执行环境：Linux 6.6.95 x86_64；JDK 17.0.21+9 Temurin；JDK 21.0.13.1+2；Maven 3.9.11；本地验证时间 2026-12-17 22:56–23:43 +08:00（最终回归 23:34–23:43）；最终代码提交 `6e72d6cea7c5664f8c52237de40955dce22cf190`（tag `v2.3.1`）。JDK17 可复现构建 JAR：5,588,675 字节，SHA-256 `2cf724ee6f4ed98fe8740b87a849b32890ba0c803b6c254a4f81f24a0fba2e59`（本地 Paper/Folia/MariaDB 实测）；JDK21 构建 JAR：5,584,374 字节，SHA-256 `605c1cdffdaaa7b5e99be5cafb7fbdc0a31345bd7b6685cb38131801b19e7749`（与 GitHub Release 发布资产哈希一致，并再次通过 Paper/Folia 矩阵）。

```text
$ mvn -B clean verify                    # JDK17
Tests run: 115, Failures: 0, Errors: 0, Skipped: 0
All coverage checks have been met.（10 组）
LICENSE 校验通过：target/XrWarp-2.3.1.jar
BUILD SUCCESS

$ mvn -B clean verify                    # JDK21
Tests run: 115, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS

$ mvn -B clean verify（离线 mvn -o -B clean verify，JDK17）
Tests run: 115, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS

$ mvn -B -Psecurity clean verify         # JDK17
Tests run: 115, Failures: 0, Errors: 0, Skipped: 0
BugInstance size is 0
LICENSE 校验通过：target/XrWarp-2.3.1.jar
OSV 依赖漏洞扫描通过：4 个运行时依赖，0 个已知漏洞
BUILD SUCCESS

$ mvn -B -Dtest=MainThreadStorageAffinityTest,MainThreadIoAffinityTest,FoliaRegionOwnershipTest,MultiServerFirstJoinStoreTest,CrossServerThreeNodeTest,RedisAuthHardeningTest,RtpFinalAuthorizationTest,FirstJoinStoreMemoryTest test
Tests run: 11, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS

$ rg -n "SNAPSHOT" pom.xml
（无输出）
$ mvn -B dependency:tree
BUILD SUCCESS；无 SNAPSHOT

$ 两个干净本地仓库分别 mvn -o -B -Dmaven.test.skip=true clean package -Dmaven.repo.local=/tmp/m2-repro-{c,d}/repository
A JAR SHA-256 2cf724ee6f4ed98fe8740b87a849b32890ba0c803b6c254a4f81f24a0fba2e59
B JAR SHA-256 2cf724ee6f4ed98fe8740b87a849b32890ba0c803b6c254a4f81f24a0fba2e59
cmp：完全一致；4 个运行时依赖 artifact 两侧 SHA-256 一致

$ bash verification/run-cross-server-matrix.sh
XRW2-EVIDENCE three-node: A_SUCCESS=1 B_CONNECT=1 HLD=1 RES_OK=1 RES_FAIL=0 audit=SUCCESS early_result=deferred duplicate=settled-once nonholder=rejected timeout=once
XRW2-EVIDENCE redis-auth: weak_secret_cases=4 weak_secret_fail_closed=true local_proxy=true
XRW2-EVIDENCE redis-auth: strong_secret_connected=true hmac_sha256=true plaintext_absent=true forged_rejected=true wrong_key_rejected=true expired_rejected=true replay_rejected=true constant_time_compare=true
CrossServerThreeNodeTest 1/0/0/0；RedisAuthHardeningTest 2/0/0/0；RedisBusRealServerTest 1/0/0/0
跨服三节点与 Redis 安全验收矩阵 PASS
```

真实服务端矩阵（Paper 26.4-53 + Folia 26.3-8，真实客户端 26.4/26.3，`verification/run-server-matrix.sh`）两份均 PASS：
- JDK17 可复现 JAR（23:02–23:04，`server-matrix-20261217-230204-*`）：首次进服、`/xrwarp rtp`（Paper `[-89.5,-60,-147.5]→[390.5,-60,174.5]`；Folia `[-363.50,71,575.50]→[307.50,69,-620.50]`）、未授权 OP send 拒绝、显式授权 send 成功、`xrwarpadmin status/reload`、重进不重复首登、正常关服、首登 `DONE=1`；server.log 无 ERROR/SEVERE/Exception/ThreadAccess/调度失败。
- Release JAR（SHA-256 `605c…7749`，23:41–23:43，`server-matrix-20261217-234056-*`）：同一套流程全部 PASS（Paper RTP `(57,475)`、Folia RTP `(373,576)`，首登 DONE=1）；server.log 错误 grep 0 命中。首次 23:39 尝试时 Paper 通过、Folia 在全新世界实时搜索 24 秒预算内返回“未找到安全落点”（未发生跨区访问/异常/崩溃），立即重跑通过；原始失败日志保留在 `observed-flake-20261217-2339-folia-*`，列入剩余风险。

GitHub Actions 与 Release（提交 `6e72d6c` / tag `v2.3.1`）：
```text
CI run 50090261405（https://github.com/3368488233/XrWarp/actions/runs/50090261405）
  Verify (JDK 17) success：Tests run: 115, Failures: 0, Errors: 0, Skipped: 0；LICENSE 校验通过；BUILD SUCCESS
  Verify (JDK 21) success：Tests run: 115, Failures: 0, Errors: 0, Skipped: 0；LICENSE 校验通过；BUILD SUCCESS
Release run 50090270246（https://github.com/3368488233/XrWarp/actions/runs/50090270246）
  Build and publish release success：Tests run: 115, Failures: 0, Errors: 0, Skipped: 0；LICENSE 校验通过；BUILD SUCCESS
Release id 486605173（https://github.com/3368488233/XrWarp/releases/tag/v2.3.1，published_at 2026-12-17T15:36:31Z）
  SHA256SUMS.txt 173 字节 sha256 b49190b65a60c00d8beac761805d8adba3d38a7f9e292e58c7d0817c945d6565
  XrWarp-2.3.1.jar 5,584,374 字节 sha256 605c1cdffdaaa7b5e99be5cafb7fbdc0a31345bd7b6685cb38131801b19e7749
  XrWarp-source-2.3.1.zip 6,073,699 字节 sha256 f98ef140a0b2f6ad7e06a02ac7f4ed89906a2350dc22eac3fc186f69bdeb8457
下载后 sha256sum -c SHA256SUMS.txt：JAR OK；source zip OK；JAR 内 LICENSE/THIRD_PARTY_NOTICES/licenses/ plugin.yml=2.3.1 齐全。
```

真实 MariaDB 最终复验（Paper 26.4 + 真实客户端 + 最终 JAR，MariaDB 10.11.20）：存储连接、首登提示、`xrwarp_first_join` 写入 `DONE (569.5,-60,243.5)`，日志见 `verification/logs/mariadb-final-2.3.1-*`。MySQL 8.4.7、Lands、Towny、WorldGuard 仅有整改前基线日志（`verification/logs/baseline-pre-remediation/`），不作为最终提交结果。

## 4. 兼容矩阵

| 环境/维度 | 状态 | 证据 |
|---|---|---|
| JDK 17 构建/测试 | 已通过（本地 + GitHub Actions） | `verify-2.3.1-jdk17.log` 与 CI run 50090261405 JDK17 job：115 tests，0 skip，10 覆盖率门禁 |
| JDK 21 构建/测试 | 已通过（本地 + GitHub Actions） | `verify-2.3.1-jdk21.log` 与 CI run 50090261405 JDK21 job：115 tests，0 skip |
| Paper 26.4（Minecraft 26.4） | 已通过（JDK17 JAR 与 Release JAR） | `server-matrix-20261217-230204-Paper-26.4-*`、`server-matrix-20261217-234056-Paper-26.4-*`，真实客户端完整流程 |
| Folia 26.3（Minecraft 26.3） | 已通过（重跑通过，见风险 6） | `server-matrix-20261217-230204-Folia-26.3-*`、`server-matrix-20261217-234056-Folia-26.3-*`，无 ThreadAccess |
| H2 存储 | 已通过（最终 JAR） | `verify` 存储测试 + 服务端矩阵 H2 首登 DONE + 重启 |
| MariaDB 10.11.20 | 已通过（最终 JAR，Paper 26.4） | `mariadb-final-2.3.1-*`：真实客户端首登 DONE、自动建表 |
| MySQL 8.4.7 | 未在最终 JAR 重跑（历史基线） | `baseline-pre-remediation/mysql-2.3.1-*`、`mysql-mariadb-2.3.1-db-query.txt`；本机 MySQL 二进制 libaio 兼容问题证据见 VERIFICATION 3.4 |
| Lands 9.3.0 | 未在最终 JAR 重跑（历史基线） | `baseline-pre-remediation/lands-2.3.1-*` |
| Towny 0.103.2.0 | 未在最终 JAR 重跑（历史基线） | `baseline-pre-remediation/towny-2.3.1-*` |
| WorldGuard 7.0.22 | 未在最终 JAR 重跑（历史基线） | `baseline-pre-remediation/worldguard-2.3.1-*` |
| 三节点协议 A—B—C + Redis | 已通过（受控 RESP2 + 真实 Redis 7.2.5） | `cross-server-matrix-20261217-225613.log` |
| 真实 BungeeCord/Velocity 代理三节点端到端 | 未验证（外部阻塞） | 见 VERIFICATION 3.5：现有 BungeeCord 26.1 构建与本机 Minecraft 26.4 客户端握手停在 Connecting，无代理登录日志；不得宣称兼容性满分 |
| GriefPrevention / Residence / RedProtect | 未做真实服端到端 | 仅代码与单测路径覆盖 |
| 可复现构建 | 已通过（JDK17 两干净仓库字节一致；JDK21 本地与 CI Release 哈希一致） | `reproducibility-2.3.1.log`；本地/JDK21 Release JAR SHA-256 均 `605c…7749` |
| GitHub Actions CI | 已通过（旧版工作流，仅 `mvn -B verify`） | run 50090261405：JDK17/21 success，115 tests；`-Psecurity` 远程仍未执行（第 9/10 项） |
| GitHub Release | 已发布并通过下载校验 | Release id 486605173、run 50090270246；`sha256sum -c` 两项 OK；证据 `github-actions-release-20261217.txt` |

## 5. 剩余风险与外部条件

1. **真实代理三节点端到端未验证（外部阻塞）**：本机只有 BungeeCord 26.1 构建（`git:BungeeCord-Proxy:26.1-R0.1-SNAPSHOT:17d5d8c:2113`），Minecraft 26.4 客户端连接后代理仅记录 TCP `InitialHandler has connected`，握手不再推进，客户端停在 `Connecting to 127.0.0.1:<port>`；无新版代理二进制且不能从不可信来源下载。影响范围：真实代理转发链路未取得最终端到端证据；已用三节点协议矩阵与 Paper/Folia 真实服务端 send 权限路径覆盖主要代码路径，但真实代理互操作仍属未验证，按验收规则不声称满分。
2. **MySQL 8.4.7 与 Lands/Towny/WorldGuard 未在最终 JAR 重跑**：本机 MySQL 8.4.7 二进制因 `libaio.so.1` 版本缺失/不兼容无法启动（`error while loading shared libraries: libaio.so.1`；使用 `tools/libaio` 后触发 `ld.so: Inconsistency detected`）；这些日志移入 `baseline-pre-remediation/` 仅作历史背景。影响：最终提交对 MySQL 与三领地插件的声明为“未验证/历史兼容证据”，不冒充当前结果。
3. **法律确认**：许可证兼容复核为工程审查结论（GPLv3 + MySQL FOSS Exception、MariaDB LGPL-2.1、H2 MPL/EPL、HikariCP Apache-2.0），如用于商业分发仍需法务出具正式意见。
4. **生产网络与集群运维**：Redis 必须由运维提供内网隔离/TLS/ACL；多节点需共享数据库与一致密钥；本机验证为单机多进程/受控网络，不覆盖真实跨机时钟漂移、网络分区与代理/数据库 HA。
5. **托管 CI 外部条件**：本机凭证缺少 `workflow` scope，无法推送 `.github/workflows/*` 加固版本（GitHub 拒绝信息见 VERIFICATION 第 5 节）；加固工作流保存在 `verification/workflows/`。远程老 CI 已在提交 `6e72d6c` 成功运行（run 50090261405，JDK17/21 均 115 tests、JaCoCo、许可证通过），Release 也已成功发布（run 50090270246）；但老工作流只运行 `mvn -B verify`，不执行 `-Psecurity` 的 SpotBugs/OSV，Action 未固定 40 位 SHA，Release 也无独立安全 gate，需具备 workflow 权限的维护者应用 `verification/workflows/` 后重新验证。
6. **Folia 全新世界首次实时 RTP 的搜索预算抖动**：Release JAR 首轮矩阵（23:39）Folia 在刚生成的全新世界执行 `/xrwarp rtp` 时，实时搜索在 24 秒预算内耗尽并提示“未找到安全落点”，无 ThreadAccess/ERROR/Exception，立即重跑即通过（23:42–23:43）。根因是未预热点池且邻区块生成/加载较慢时安全探测消耗搜索预算；不影响安全拒绝语义，但生产可预热 `rtp.pools` 或适当提高搜索预算。原始失败日志 `observed-flake-20261217-2339-folia-*` 已保留。
7. **JDK17 与 JDK21/Release JAR 字节差异**：JDK17 使用 Paper 1.20.4 API（`adventure 4.16.0`），JDK21 默认使用 Paper 1.20.6 API（`adventure 4.17.0`），因此两个 JAR 哈希不同；两者均为 Java 17 字节码、115 项测试全过，且都通过真实 Paper 26.4/Folia 26.3 矩阵。Release 发布的是 JDK21 构建（SHA-256 `605c…7749`，与下载校验一致）；同 JDK17 两干净仓库字节一致（`2cf7…2e59`），GitHub Actions JDK21 runner 重打包也复现出与本地 JDK21 完全相同的 `605c…7749`。

## 6. 回滚方案

**版本与 Git 回滚**

1. 整改前基线保留独立标签 `pre-remediation-2.3.1`（指向 `bbcc3b2`，即旧 2.3.1 最终文档/资产提交；旧原始发布为 `9c3bdee`）。备份标签故意不以 `v` 开头，避免触发远程 Release 工作流的 `v*` tag 规则；发布前已创建并推送。
2. 回滚代码：`git checkout pre-remediation-2.3.1`（或 `git revert 6e72d6c` 后提交），用旧版 JAR 替换 `plugins/XrWarp-2.3.1.jar`。当前 `v2.3.1` 标签指向整改提交 `6e72d6c`；如需恢复旧 Release 资产，优先使用 `pre-remediation-2.3.1` 重新打包/发布（远程旧版 Release 工作流已删除重建为新版资产），或从备份的旧 JAR（SHA-256 `2d799f3ef47a82c841eb979f8ba79761ee6849b93090804506fa0e16b4484070`）恢复。
3. **禁止新旧混跑**：旧版使用旧消息格式且不识别 `XRW2` HMAC 协议，新版本默认权限/弱密钥 fail-closed 与旧版不同；多服回滚必须停掉全部节点后统一回滚、统一配置后再启动。

**数据库迁移回退**

1. 升级前备份：H2 备份整个 `plugins/XrWarp/data/`；MySQL/MariaDB 执行 `mysqldump --single-transaction --routines --triggers <db> > backup-2.3.1.sql`。
2. 启动时自动迁移只新增 `xrwarp_first_join.revision` 列与兼容索引；旧版查询显式列名，不依赖该列，故单纯旧版本回滚通常无需删除列。如必须严格恢复旧结构：停服确认备份可用后执行 `ALTER TABLE xrwarp_first_join DROP COLUMN revision;`（先对表做备份；若旧版本没有新增列则跳过）。
3. 若新版本写入了不完整的 `PENDING` 记录，回滚前可备份并删除异常测试数据；确认恢复后执行 `SELECT record_state, COUNT(*) FROM xrwarp_first_join GROUP BY record_state;`。

**配置与备份恢复**

1. 升级前备份 `plugins/XrWarp/config.yml` 与代理配置、Redis 配置；回滚时停服替换回备份文件（保留原 `plugins/XrWarp/` 数据目录）。对跨服回滚，确保所有节点 `redis.channel`、`shared-secret` 与 `server-id` 一致（回滚到旧版时旧的空密钥宽松行为会恢复，仅作临时回退，不应长期保留）。
2. 若回滚仅因密钥配置错误，无需降版本：配置至少 32 字节随机 `redis.shared-secret`、重启所有节点即可。

**回滚后验证命令**

```bash
# 确认版本与许可证
unzip -p plugins/XrWarp.jar plugin.yml | grep -E "version:|xrwarp\."
mvn -B clean verify   # 对回滚源码重新跑基线测试；预期基线 93 tests（旧标签）
# 或使用旧 JAR 直接在测试服启动，检查日志
grep -E "XrWarp 已启用|存储后端已连接|Done \(" logs/latest.log
# 真实客户端登录新账号，确认首登提示与数据库记录
mysql -h<host> -P<port> -u<user> -p <db> -e \
  "SELECT record_state,world_name,pos_x,pos_y,pos_z FROM xrwarp_first_join ORDER BY updated_at DESC LIMIT 3;"
# 验证管理/跨服命令（控制台）
# Paper/Folia 矩阵回滚验证：
XRS_MATRIX='Paper-26.4|<paper-dir>|26.4;Folia-26.3|<folia-dir>|26.3' bash verification/run-server-matrix.sh
```

回滚完成判据：目标节点启动日志出现 `XrWarp 已启用` 与 `Done`，无 ERROR/SEVERE/Exception/ThreadAccess；新账号能正常首登且数据库有对应记录；`/xrwarpadmin status` 与控制台 `/xrwarp send` 行为符合旧版本预期。

## 7. 满分验收清单（19 项逐项证据）

说明：“通过”指本轮有最终工作树可复现命令输出；“外部阻塞”指环境/协议外部条件导致未完成，已如实记录，不宣称满分。GitHub Actions 与 Release 实际结果已补记于本节、第 8 节与 `VERIFICATION.md` 第 5 节。

| # | 验收项（对应提示词第四节/第六节） | 状态 | 证据（命令/日志/结果） |
|---|---|---|---|
| 1 | JDK 17 `mvn -B clean verify` 成功，≥93 测试，0 skip，JaCoCo 全过 | 通过 | `verify-2.3.1-jdk17.log`：115 tests / 0 fail/error/skip；10 组 `All coverage checks have been met`；BUILD SUCCESS |
| 2 | JDK 21 `mvn -B clean verify` 成功，≥93 测试，0 skip，JaCoCo 全过 | 通过 | `verify-2.3.1-jdk21.log`：115 tests / 0 fail/error/skip；BUILD SUCCESS |
| 3 | `mvn -B -Dmaven.test.skip=true package` 退出码 0，JAR 存在含 shade 依赖 | 通过 | `reproducibility-2.3.1.log`：`target/XrWarp-2.3.1.jar` 5,588,675 字节；shade 含 HikariCP/H2/MySQL/MariaDB 4 个运行时依赖 |
| 4 | 8 个指定测试类实际执行并 BUILD SUCCESS | 通过 | `targeted-tests-20261217-225342.log`：8 个类全部 Running，共 11 tests / 0 fail/error/skip |
| 5 | 依赖锁定：`rg -n "SNAPSHOT" pom.xml` 无输出；`mvn -B dependency:tree` 无 SNAPSHOT | 通过 | `dependency-tree-2.3.1.log`：BUILD SUCCESS 且 grep 无 SNAPSHOT；`DependencyLockTest` 通过；`verification/dependency-lock.properties` 锁坐标与 SHA-256 |
| 6 | 两个干净本地仓库构建一致依赖 artifact 哈希与可复现 JAR；更新依赖需显式锁文件 diff | 通过 | `reproducibility-2.3.1.log`：两独立仓库 JAR SHA 均 `2cf7…2e59`，`cmp` IDENTICAL；4 个运行时依赖 SHA-256 两侧一致；`DependencyLockTest` 强制锁文件更新 |
| 7 | `mvn -o -B clean verify` 在预置离线仓库 BUILD SUCCESS | 通过 | `verify-2.3.1-offline-jdk17.log`：115 tests / 0 skip；BUILD SUCCESS |
| 8 | 安全 Profile `mvn -B -Psecurity verify` 失败关闭：SpotBugs + 依赖漏洞扫描 + 许可证 | 通过 | `verify-2.3.1-security-jdk17.log`：115 tests；`BugInstance size is 0`；OSV 4 依赖 0 漏洞；许可证通过；BUILD SUCCESS；`security-scan.sh`/spotbugs 失败关闭配置 |
| 9 | CI 实际执行静态分析、依赖漏洞扫描并成功 | 部分通过（远程老 CI 成功但无安全 profile；安全门禁本地通过；外部阻塞） | 远程 CI run 50090261405（提交 `6e72d6c`）success，JDK17/21 均 115 tests、JaCoCo、许可证、BUILD SUCCESS；但老工作流只跑 `mvn -B verify`，不执行 SpotBugs/OSV。凭证缺 `workflow` scope 无法推送加固版；本地 `verify-2.3.1-security-jdk17.log`：`BugInstance size is 0`、OSV 4 依赖 0 漏洞、许可证通过。证据见 `github-actions-release-20261217.txt` |
| 10 | CI/Release 所有第三方 Action 固定 40 位 SHA；CI 只读、Release 写权限仅发布 job 且依赖测试/安全 gate | 外部阻塞（加固文件已备好，远程未替换） | `verification/workflows/ci.yml` 与 `release.yml` 已核对全部 Action 为 40 位 SHA、CI `contents: read`、`publish` `needs: gate` 且写权限仅 `publish`；凭证缺 `workflow` scope 无法推送 `.github/workflows/*`（GitHub 明确拒绝），远程实际运行的仍是老工作流；应用方法见 `verification/workflows/README.md` |
| 11 | 许可证：JAR 根 `LICENSE` 为 GPLv3，包含 `THIRD_PARTY_NOTICES` 及全部第三方许可；自动测试验证；源码与二进制一致 | 通过 | `verify-license.sh` 每次 verify/package 执行通过；`LicenseNoticeTest` 通过；解包实测根 `LICENSE` 35,147 字节 SHA-256 `8ceb4b9e…b903` 与根/资源 `LICENSE` 相同；`THIRD_PARTY_NOTICES.txt` + `licenses/` 8 个文件在 JAR 中；source zip 由 `git archive` 包含同一 LICENSE/声明 |
| 12 | 真实 Paper 26.4 `run-server-matrix.sh` 全流程 PASS，日志无 ERROR/SEVERE/ThreadAccess/调度异常 | 通过（JDK17 与 Release JAR 两次） | `server-matrix-20261217-230204-*`（JDK17 JAR：Done 10.449s、首登、RTP、权限、send、status/reload、重进、关服、DONE=1）与 `server-matrix-20261217-234056-*`（Release JAR：Done 9.486s、RTP `(57,475)`、DONE=1）；两轮 server.log 错误 grep 0 命中 |
| 13 | 真实 Folia 26.3 矩阵 PASS，无 ThreadAccess/调度失败 | 通过（重跑通过；首轮有搜索预算抖动已记录） | `server-matrix-20261217-230204-Folia-26.3-*`（JDK17 JAR：Done 9.439s、RTP `(308,-620)`）与 `server-matrix-20261217-234056-Folia-26.3-*`（Release JAR：Done 9.071s、RTP `(373,576)`、DONE=1）均 PASS，server.log 错误 grep 0 命中；23:39 首轮 Folia 实时 RTP 24 秒预算耗尽未找到落点（无 ThreadAccess/ERROR），失败日志保留于 `observed-flake-20261217-2339-folia-*`，重跑通过并列入风险 6 |
| 14 | 真实三节点代理端到端与 A—B—C 场景 | 外部阻塞/未验证 | 已搭建 3 后端 + MariaDB + Redis + 现有 BungeeCord 26.1 代理并尝试真实客户端；代理仅记录 TCP connected，客户端停在 Connecting，未进入后端 B；证据与原因见 VERIFICATION 3.5、剩余风险 1。按规则不宣称兼容性满分 |
| 15 | 真实/受控 Redis 运行 `verification/run-cross-server-matrix.sh`：A—B—C 恰一次 Connect、A 仅一次 SUCCESS、审计 SUCCESS；弱/错误密钥、重放、延迟结果失败关闭 | 通过 | `cross-server-matrix-20261217-225613.log`：`XRW2-EVIDENCE three-node … A_SUCCESS=1 B_CONNECT=1 HLD=1 RES_OK=1 RES_FAIL=0 audit=SUCCESS …`；弱密钥 4 例 fail-closed；HMAC-SHA256/伪造/过期/重放/常量时间全 true；真实 Redis 冒烟 PASS |
| 16 | README、VERIFICATION、Release 说明反映实际测试/JDK/未验证边界/安全配置，无矛盾宣传 | 通过 | README 重写（异步登录/首登不阻塞主线程、多服按 UUID 查询、权限默认 false、Redis 弱密钥 fail-closed、显式授权示例、未验证边界、workflow 凭证阻塞说明）；VERIFICATION 区分最终复验与历史基线；CHANGELOG 记录本次整改 |
| 17 | Release tag 与 `pom.xml`/`plugin.yml` 版本一致，资产含 JAR、source zip、SHA256SUMS，下载后 sha256sum 校验 | 通过 | tag `v2.3.1`→`6e72d6c`，pom/plugin.yml=2.3.1；Release run 50090270246 success，Release id 486605173 已发布；资产 JAR 5,584,374 字节 SHA-256 `605c…7749`、source zip 6,073,699 字节 `f98e…8457`、SHA256SUMS 173 字节；下载到 `/tmp/xr-release-check` 后 `sha256sum -c` 两项 OK；JAR 内 LICENSE/THIRD_PARTY_NOTICES/licenses 齐全；Release JAR 复跑 Paper/Folia 矩阵 PASS |
| 18 | 兼容矩阵覆盖 Paper/Folia、JDK17/21、MySQL/MariaDB、Lands/Towny/WorldGuard、三节点代理，并逐项标明未验证 | 部分通过（未验证已逐项标明） | 见第 4 节：Paper/Folia、JDK17/21、MariaDB、三节点协议已通过；MySQL 8.4.7 与 Lands/Towny/WorldGuard 仅历史基线、真实代理端到端未验证，明确不冒充当前结果 |
| 19 | 无阻断项且不得宣称 100 分/满分 | 如实声明：代码项完成但存在外部阻塞，不宣称 100 分 | 第 9/10 项 workflow 加固外部阻塞、第 14 项真实代理端到端外部阻塞、MySQL/领地最终复验未执行（第 18 项）、Folia 全新世界首次实时 RTP 搜索预算抖动（风险 6）；其余 P0/P1/P2/P3 代码整改、本地可复现证据、GitHub CI 与 Release 资产校验齐全；按提示词第六节不得宣称满分 |

## 8. 发布后补记

- **推送**：`main` 与 tag `v2.3.1` 已推送至 `https://github.com/3368488233/XrWarp`；最终代码提交 `6e72d6cea7c5664f8c52237de40955dce22cf190`（相对基线 `bbcc3b2` 为单提交整改），tag `v2.3.1` 指向该提交（annotated tag 对象 `1cc7402`）。回滚备份标签 `pre-remediation-2.3.1` 指向 `bbcc3b2`。本次补记文档提交在其后追加至 `main`，不改变代码与 Release 资产。
- **GitHub Actions CI**：run `50090261405`（`https://github.com/3368488233/XrWarp/actions/runs/50090261405`）completed/success；`Verify (JDK 17)` 与 `Verify (JDK 21)` 均 `Tests run: 115, Failures: 0, Errors: 0, Skipped: 0`、JaCoCo 10 组门槛通过、许可证校验通过、BUILD SUCCESS。该运行使用远程旧版工作流（凭证缺 `workflow` scope 无法替换），只执行 `mvn -B verify`，不执行 `-Psecurity`。
- **GitHub Release**：run `50090270246`（`https://github.com/3368488233/XrWarp/actions/runs/50090270246`）completed/success；Release id `486605173`（`https://github.com/3368488233/XrWarp/releases/tag/v2.3.1`，published_at `2026-12-17T15:36:31Z`）已发布三资产：`SHA256SUMS.txt`（173 字节，sha256 `b49190b6…6565`）、`XrWarp-2.3.1.jar`（5,584,374 字节，sha256 `605c1cdffdaaa7b5e99be5cafb7fbdc0a31345bd7b6685cb38131801b19e7749`）、`XrWarp-source-2.3.1.zip`（6,073,699 字节，sha256 `f98ef140a0b2f6ad7e06a02ac7f4ed89906a2350dc22eac3fc186f69bdeb8457`）。
- **下载校验**：三资产已实际下载至 `/tmp/xr-release-check`，`sha256sum -c SHA256SUMS.txt` 输出 `XrWarp-2.3.1.jar: OK` 与 `XrWarp-source-2.3.1.zip: OK`；JAR 内 LICENSE（35,147 字节 GPLv3）、THIRD_PARTY_NOTICES.txt、licenses/ 8 文件与 `plugin.yml version: 2.3.1` 齐全；source zip 包含同一 LICENSE/声明与 pom.xml。
- **Release JAR 实机复验**：用 Release JAR（本地 JDK21 构建哈希一致）重跑 Paper 26.4/Folia 26.3 真实客户端矩阵 PASS（`server-matrix-20261217-234056-*`）；首轮 Folia 全新世界实时 RTP 搜索预算耗尽失败日志已归档为 `observed-flake-20261217-2339-folia-*`，重跑通过并列入剩余风险 6。
- **仍存外部阻塞**：`.github/workflows/*` 加固版因凭证缺 `workflow` scope 未推送；真实 BungeeCord/Velocity 三节点端到端未验证；MySQL 8.4.7 与 Lands/Towny/WorldGuard 最终 JAR 未重跑。故按规则不宣称 100 分。
- 实际 API/下载校验原始记录见 `verification/logs/github-actions-release-20261217.txt`。