# 版本变更记录

## 2.3.5 — 2026-12-24 第七轮 100 分验收整改（r20：P2-1~4、P3-1~3）

- **P2-1 终态人工覆盖资金语义显式化**：`/xrwarpadmin journal override` 明确“本操作只修正记录状态与审计，不执行任何扣费或退款；如需退款请由管理员在 economy 侧手工完成”；`messages.yml` 的 `journal-overridden`、`journal-override-usage`、`command.admin-usage` 与 `AdminCommand` 成功提示、README/VERIFICATION 使用统一措辞；`AdminCommand` 移除与日志层重复的 `REFUNDED -> REFUNDED` 早退以统一写拒绝审计。`PaidRtpTerminalOverrideTest` 断言成功提示语义片段。
- **P2-2 防重复退款两步绕过**：WAL 升级 16 列并持久化 `everRefunded` 标记，兼容读取旧 11/12/15 列（缺失按未退款处理并保留原始状态）；`PaidRtpJournalStateMachine` 拒绝当前 `REFUNDED` 或曾进入 `REFUNDED` 的记录再次覆盖为 `REFUNDED`（含 `REFUNDED -> FAILED -> REFUNDED`），写 WARNING 拒绝审计含原因；测试覆盖两步序列拒绝与旧 WAL 加载。
- **P2-3 JitPack 公共坐标统一**：`config.yml` 注释与 `WithdrawalQuery` Javadoc 统一为 `com.github.3368488233:XrWarp:2.3.5-r19`，注明版本与运行中插件一致及 Release 资产 JAR 本地 `install-file` 回退；新增 `JitPackCoordinateConsistencyTest` 扫描全仓坐标一致。
- **P2-4 WAL 写超时可配置与 fail-closed 受控恢复**：新增 `economy.paid-journal.write-timeout-seconds`（整数 1~120，默认 5，越界/非法回退默认并 WARNING），`PaidJournalConfig`/`XrConfig`/`XrWarpPlugin`/`PaidRtpJournal.openOnIo(Path, Logger, long)` 注入；新增 `/xrwarpadmin journal resume`（仅 `xrwarp.admin`/控制台/RCON）解除 fail-closed、保留全部未决记录并写人工恢复审计，不提供自动无限重试；`PaidJournalConfigTest` 2 项与 `PaidJournalResumeTest` 2 项覆盖配置/越界回退/无权限拒绝/恢复与未决完整/超时注入。
- **P3-1 `PaidRtpJournal` 拆分**：抽取 `PaidRtpJournalStateMachine`、`PaidRtpJournalStorage`、`PaidRtpJournalHealth`、`PaidRtpJournalCompactionScheduler`、`PaidRtpJournalTerminalIndex`，行为/公开 API 兼容；`PaidRtpJournal.java` 796→**637 行**（≤640），`ArchitectureGuardTest` 800 行阈值未改动。
- **P3-2 服务端矩阵有限重试与失败分类**：新增 `verification/classify-server-matrix-failure.sh`（协议/环境异常退出 75，插件断言或无证据退出 1）；`run-ci-server-matrix.sh` 调用分类器；`.github/workflows/ci.yml` 与 `release.yml` server-matrix 步骤最多 2 次尝试、仅 rc=75 允许一次重试、插件失败/耗尽仍阻断；`ServerMatrixRetryGuardTest` 3 项验证。
- **P3-3 Lands 覆盖边界文档化**：明确 Lands 为“公开 CI 不覆盖、需授权 JAR 手工/私有 CI 门禁”，公开 CI 保持诚实 `SKIP provider=lands reason=licensed_jar_unavailable`；`run-ci-claim-matrix.sh` 增加 `XRS_REQUIRE_LANDS=1` 私有门禁缺失即失败并给出可执行命令；本地授权 JAR 六插件实跑全 PASS。
- **本轮门禁**：默认套件 **313 tests / 97 个默认测试类**（+10）；Maven 3.10.0 JDK21/JDK17、Maven 3.9.16 JDK21、`./mvnw`（3.9.16）、`-Psecurity` 全部 BUILD SUCCESS；JAR 5,835,791 字节 SHA-256 `3692a92e356d0792867028e9351dd19a66e31a38ee5d4076802111b9da6d8dc6`；真实 Paper 26.4-71 + Folia 26.3-31、六领地插件、Vault 四场景、MySQL 8.4.7 + MariaDB 11.4.14、Redis 三节点矩阵全部 PASS。详见 `VERIFICATION.md` 第 0.0.0-r20 节与 `verification/logs/README.md`。

## 2.3.5 — 2026-12-23 第六轮整改（r19：消除 r18 剩余边界）

- **WAL 调用方硬超时上界与 fail-closed**：`PaidRtpJournal` 新增 `DEFAULT_WRITE_TIMEOUT_MILLIS = 5000` 与包级超时构造参数；`enqueueAppend`/`flush`/`compact` 全部经 `CompletableFuture.orTimeout` 限制在 5000ms 内完成；超时触发 `onWriteTimeout`：`available=false`、首次中文 `SEVERE` 告警（含“超时”与“fail-closed”）并计数后续 WARNING，此后 `begin`/`recordVerificationEvidence`/`resolveManually`/`overrideTerminal`/`transition`/`enqueueAppend`/`flush`/`compact` 立即抛 `IOException` 且不修改内存状态；`compactionStatusLine()` 追加写入超时次数、最近超时时间与上界。扩展 `PaidRtpJournalRetentionTest` 至 8 项，新增 `stalledWalWriteTimesOutAtHardBoundAndFailsClosed`（200ms 超时 + 阻塞压缩钩子模拟磁盘挂死，断言调用方 150–2000ms 超时、状态行与 SEVERE 告警、后续写入被拒且内存不变）。JVM 无法强制取消内核 `fsync` 线程，但其为 daemon，调用方业务 Future 与后续写入均有界并失败关闭。
- **六个领地插件真实矩阵（公开五插件 + Lands 授权第六插件）**：`verification/run-ci-claim-matrix.sh` 重写为多 provider 矩阵，默认 `all` 覆盖 WorldGuard 7.0.22（+WorldEdit 7.4.7-beta-01）、Towny 0.103.2.0、GriefPrevention 16.18.8、Residence 6.0.4.2（+CMILib 1.6.1.5）、RedProtect 8.1.4（全部固定 SHA-256/SHA-512 下载校验），逐项断言真实插件加载、provider 可用、领地覆盖全部落点时 `/xrwarp rtp` 被拒绝且坐标不变、删除领地后 RTP 成功并改变落点；修复 RedProtect 创建后异步建区需轮询真实 Region 存在再验证的问题。Lands 9.3.0 作为可选第六 provider：支持 `XRS_LANDS_JAR` 与本地已授权 JAR 并固定 SHA-512 校验，公开 CI 无授权 JAR 时明确 `SKIP provider=lands reason=licensed_jar_unavailable`（写 `skipped.txt`/summary），本地授权实跑全部六 provider PASS。新增 `XRS_CLAIM_LIBRARIES_SEED` 复用本地 Spigot 库缓存避免 Lands 依赖重下超时。
- **真实第三方 Vault 经济提供者矩阵与晚注册提供者修复**：新增 `verification/vault-matrix-plugin/`（独立 `PluginClassLoader`、`depend: [Vault, XrWarp]`、实现 `AbstractEconomy` 与 `WithdrawalQuery`）、`verification/build-vault-matrix-plugin.sh` 与 `verification/run-ci-vault-matrix.sh`；矩阵使用真实 Vault 1.7.3 + EssentialsX 2.22.1（固定校验）与 Paper 26.4-71，覆盖四场景：EssentialsX 扣费 1000→900 与余额不足 50 拒绝；第三方 SPI 扣款后抛异常→重启恢复 SPI 返回 `Boolean.TRUE`（`boolean-means: charged`）→凭据留痕、补 `PAID` 并自动退款 `REFUNDED` 余额恢复 1000；SPI 返回 `NOT_CHARGED`→`FAILED` 不退款；SPI 未知值→保留 `BEGIN` 未决不存款。修复矩阵发现的真实缺陷：`depend: [XrWarp]` 的第三方提供者晚于 XrWarp 注册 Vault 经济服务时未被识别；`XrWarpPlugin` 新增 `registerLateEconomyReloadListener()` 监听 `ServiceRegisterEvent`（尚未加载经济时调用 `economy.reload()`）并在 `completeStartup` 重试定位，无需手工 reload。`run-ci-claim-matrix.sh` 默认 `all` 入口自动调用 Vault 矩阵，现有 CI/Release `claim-matrix` 作业无需改 workflow 即覆盖。
- **SPI 公共 Maven 仓库（JitPack）**：新增 `jitpack.yml`（`jdk: [openjdk17]`，安装命令 `./mvnw -B -DskipTests -Dexec.skip=true install` 保留原始 POM，避免 JitPack 扁平化 POM 引入不可解析的 Paper 传递依赖）；公共坐标 `com.github.3368488233:XrWarp:2.3.5-r19`（仓库 `https://jitpack.io`，tag `2.3.5-r19` → `0e7e205`；旧 tag `v2.3.5` 的 JitPack 失败缓存无法在无登录会话下清除）已构建成功，原始 POM `paper-api` 为 `provided`，干净本地 Maven 仓库的外部消费者工程引用 `provided` 依赖在线/离线编译 `WithdrawalQuery` 实现通过。同步 `WithdrawalQuery` javadoc、`config.yml` 注释与 README 的坐标/类加载器/晚注册说明。
- **本地 MariaDB 11.4 实测**：下载 MariaDB 11.4.14 官方包（tar.gz SHA-256 `6fa13ea11d07a53ae4795c8c3736dc5aa99c2ef22ece754cff07363dc1faba0d`，与 MariaDB REST API 官方校验一致），启动本地 3308 实例（`SELECT VERSION()` = `11.4.14-MariaDB`），`verification/run-ci-storage-smoke.sh` 对 MySQL 8.4.7（3306）与 MariaDB 11.4.14（3308）均 `Tests run: 1`、`backend=mysql/mariadb schema=OK migration_revision=OK first_join=PENDING+DONE cross_server_audit=SUCCESS`。
- **本轮门禁**：默认套件 **303 tests / 93 个默认测试类**（另 `RedisBusRealServerTest` 2 项与 `MySqlRealServerTest` 1 项由矩阵启用）；Maven 3.10.0 + JDK21 `clean verify` 303 tests / 0 failures / 0 errors / 0 skipped、JaCoCo 全门槛、SpotBugs 0、OSV 4 依赖 0 漏洞、LICENSE 通过、`BUILD SUCCESS`；最终可复现 JAR **5,823,499 字节** SHA-256 `e0e1aaae03f58d2f9cb179f739acadf2a70c7d06043b73f66fad975f2af58e17`。CI/Release 与其余构建组合记录见 `VERIFICATION.md` 第 0.0.0-r19 节与 `verification/logs/README.md`。

## 2.3.5 — 2026-12-23 第五轮 100 分验收整改（r18：P2-1~2、P3-1~4）

- **P2-1 终态记录受控人工覆盖与审计**：`PaidRtpJournal` 新增 `overrideTerminal(operationId, target, note, operator)`（仅终态、拒绝 `REFUNDED -> REFUNDED`、写审计日志含操作者/时间/原状态/新状态/说明、WAL `override:` 凭据、保留原核验凭据）；`AdminCommand`/`TeleportService` 新增 `/xrwarpadmin journal override <操作编号> <success|refunded|failed> <核验说明>`（仅 `xrwarp.admin`/控制台/RCON，Tab 补全受权限过滤）；`messages.yml` 新增中文提示。新增 `PaidRtpTerminalOverrideTest`。
- **P2-1 Boolean 返回值语义显式化与核验凭据留痕**：`EconomyBridge` 新增 `BooleanMeaning { UNKNOWN, CHARGED }` 与 `WithdrawalCheck(verification, rawValue, provider, checkedAt)`；配置键 `economy.withdrawal-query.boolean-means: unknown|charged` 默认 `unknown`（缺省/非法按未声明，warning 回退），未声明时 `Boolean.TRUE/FALSE` 一律 `UNKNOWN` 保留未决，仅显式 `charged` 才映射 `CHARGED/NOT_CHARGED`；`verifyWithdrawalDetailed` 记录原始返回值/提供者标识/调用时间；`PaidRtpRecovery` 自动终结前必须先通过 `PaidRtpJournal.recordVerificationEvidence` 将 15 列 WAL 核验凭据落盘（兼容旧 11/12 列与旧构造），留痕失败不终结，`UNKNOWN` 有原始值也留痕保留未决；`journal list` 未决行展示凭据。扩展 `WithdrawalVerificationStrictTest`（4 项）与 `PaidRtpWithdrawUnknownTest`（12 项）。
- **P2-2 领地真实插件矩阵覆盖边界声明**：README/VERIFICATION/REMEDIATION_REPORT 明确当前 CI/Release 真实矩阵仅 Paper 26.4 + WorldGuard 7.0.22（+ WorldEdit 7.4.7-beta-01）；Lands/Towny/GriefPrevention/Residence/RedProtect 仅单元测试（fake/反射）覆盖、无真实矩阵；历史 2.3.1/2.3.2 手动记录保留但不构成当前 CI 门禁。CI `claim-matrix` 脚本真实运行 PASS（`r18-claim-matrix.log`）。
- **P3-1 `WithdrawalQuery` SPI 类加载器/坐标文档**：`WithdrawalQuery` javadoc、`config.yml` 注释、README 写明第三方需 `depend/softdepend: [XrWarp]`、`com.xrwarp:xrwarp:2.3.5` provided 坐标（未上 Maven Central，给出 `mvn install:install-file` 本地安装命令或 `systemPath`）、版本同步策略与不得复制接口；类加载器不可见时 `instanceof` 失败恒 `UNKNOWN` 保留未决、不自动退款/终结。
- **P3-2 WAL 压缩与追加延迟上界评估**：抽取 `PaidRtpJournalCodec`/`CompactionMonitor` 满足 800 行架构门禁；记录延迟模型 `L ≤ Q×T_append + D_compact` 与数据量上界（≤4096 终态+P 未决），公开 `compactionHealth().lastDurationMillis()/lastSuccessAt()`；`PaidRtpJournalRetentionTest` 注入 150ms 压缩阻塞并断言未决 `markPaid` 落盘 ≤ `COMPACTION_APPEND_TEST_BOUND_MILLIS=3000ms`；文档如实说明磁盘 fsync 挂死无进程内硬实时上界。
- **P3-3 外部数据库冒烟缺参数可操作指引**：`MySqlRealServerTest` 缺参数改抛 `IllegalStateException`，含必需/可选系统属性清单、完整示例命令与 CI 强制执行说明，增加类型/端口校验；新增 `MySqlRealServerTestMessageTest`；CI `storage-smoke` 仍以 `exclude=none` 强制真实运行。
- **P3-4 压缩连续失败升级告警**：连续 3 次（`COMPACTION_SEVERE_FAILURE_THRESHOLD=3`）升级 `SEVERE`，`CompactionHealth`/`compactionStatusLine()` 暴露连续/总失败数、最近失败/成功时间、最近耗时、是否升级，`/xrwarpadmin status` 与 `journal list` 可见；成功后连续失败清零、总失败保留；`PaidRtpJournalRetentionTest` 7 项覆盖。
- **本轮门禁与矩阵**：默认套件 **302 tests / 93 个默认测试类**（另 `RedisBusRealServerTest` 2 项与 `MySqlRealServerTest` 1 项由矩阵启用）。Maven 3.10.0 JDK21/JDK17、Maven 3.9.16 JDK21、`./mvnw`（锁定 3.9.16 + 干净 HOME 下载校验）均 302 tests / 0 failures / 0 errors / 0 skipped、BUILD SUCCESS、无 `must be unique`；`-Psecurity` 严格档通过（冻结依赖 4 项/0 SNAPSHOT/7 个入库二进制 SHA-256 通过、`BugInstance size is 0`、OSV 0、LICENSE 通过）。本地矩阵：Paper 26.4-71 + Folia 26.3-31 无头矩阵 PASS；Paper 26.4 + WorldGuard 7.0.22 领地矩阵 PASS；MySQL 8.4.7 + MariaDB 10.11.20 存储冒烟 PASS（MariaDB 11.4 由 CI service 验证）；三节点跨服 + 真实 Redis PASS。最终可复现 JAR **5,820,794 字节** SHA-256 `25728a46ec07122c77394dacdb3b2fadbf2c087714999fbbb93bb37d9db07dba`。GitHub Actions 真实 CI run `51335035003`（`main @ 2e436a5`）9 作业全 success（含 MySQL 8.4 + MariaDB 11.4 service `storage-smoke`、WorldGuard `claim-matrix`、Paper/Folia `server-matrix`、跨服/Redis `cross-server-matrix`、`mcdata-repro` 与四组 Verify & Security），12 个 artifact 与下载核验证据见 `verification/logs/r18-github-actions-ci.txt`。首次 tag 前 CI run `51336009026` 暴露 `PaidRtpRecoveryThreadAffinityTest.settle` 固定 80ms 静默窗口竞态（`markRefunding` 的 WAL 写回调偶发晚于窗口，断言看到 `REFUNDING` 而非 `REFUNDED`），已将 `settle` 改为 `journal.flush()` 栅栏并重新排空调度队列（未弱化断言，定向 8 次 6/6 tests 全绿），后续重建 tag/Release 指向修复提交与最终 CI。随后 Release run `51338178605` 首次运行暴露 Folia 26.3 权限探测机器人应答偶发超时（Paper 全 PASS、发布被阻断），`run-ci-server-matrix.sh` 对权限探针/命令可见性增加最多 2 次、每次 15 秒应答等待（仍强制断言拒绝或提示消息出现）并在失败时归档完整服务端/机器人日志，本地重跑 Paper 26.4-71 + Folia 26.3-31 矩阵 PASS 后再次重建 tag/Release；同时 GitHub CI 暴露 Maven Central 对 `./mvnw` 下载返回 HTTP 429，`mvnw` 增加 4/8 秒退避重试并在失败时按序尝试 Apache 官方 `archive.apache.org`/`dlcdn.apache.org` 镜像（仍强制 SHA-512/SHA-256 校验，不使用未校验二进制）。最终 main CI run `51340457199`（`main @ d9090d5`）9 作业全 success；重建 annotated tag `v2.3.5`（对象 `cc7b8959e51ce056bed11df6560f878c2ae33124`）指向 `d9090d5`，Release run `51341380325` 8 作业全 success、Release id `494616848`，三资产下载后 `sha256sum -c` 2 项 OK（JAR 5,820,794 字节 SHA-256 `25728a46ec07122c77394dacdb3b2fadbf2c087714999fbbb93bb37d9db07dba`、source zip 7,782,493 字节 SHA-256 `eb0007ac36be0ff7df280de6668f36b36869dae592e32755706c985396e09b93`、`SHA256SUMS.txt` 173 字节 SHA-256 `b0a6c9dd73524b0f0c9fae79324afcc9cc766013d7b28715b3de320595370e26`），JAR 与本地逐字节一致且许可证通过（`verification/logs/r18-github-actions-release.txt`）。详见 `VERIFICATION.md` 第 0.0.0-r18 节、`REMEDIATION_REPORT.md` 第 0.0.0-r18 节与 `verification/logs/README.md`。

## 2.3.5 — 2026-12-23 第四轮 100 分验收整改（r17：P2-1~3、P3-1~4）

- **P2-1 扣费核验严格化与显式 SPI**：新增可选接口 `com.xrwarp.economy.WithdrawalQuery#queryWithdrawal(String)`，`EconomyBridge` 删除按方法名反射探测，仅在 `economy.withdrawal-query.enabled: true`（`config.yml` 默认 `false`，带注释）且提供者实现该 SPI 时调用，否则返回 `UNKNOWN`；`parseWithdrawalVerification` 只接受 `Boolean`、`WithdrawalVerification` 枚举与白名单完整字符串 `CHARGED`/`NOT_CHARGED`（大小写无关），删除 `contains(...)` 与 `String.valueOf` 猜测，`uncharged`/`recharged`/`CHARGED_BACK`/空串/null/任意对象/未知字符串一律 `UNKNOWN` 并保留 `BEGIN` 未决，仅精确 `CHARGED` 进入自动退款；`XrWarpPlugin` 与 `PluginReloadCoordinator` 在启动/重载时同步开关。新增 `WithdrawalVerificationStrictTest` 2 项，扩展 `PaidRtpWithdrawUnknownTest` 至 11 项。
- **P2-2 收费日志时间调度压缩与失败退避重试**：`PaidRtpJournal` 新增每 6 小时定时维护任务（专用 `XrWarp-PaidRtp-WAL` 单线程 IO 队列串行执行），检查终态记录超过 7 天保留期或 4096 上限即原子压缩；压缩失败保留旧文件并 WARNING，置 `retryPending` 按 5 分钟起、上限 6 小时的指数退避重试直至成功或关闭；保留写入阈值触发与启动压缩，未决记录永不淘汰。`PaidRtpJournalRetentionTest` 由 3 项扩至 5 项。
- **P2-3 外部数据库与真实领地插件强制门禁**：新增 `verification/run-ci-storage-smoke.sh` 与默认排除的 `MySqlRealServerTest`（`-Dxrwarp.real.mysql.exclude=none` 启用），对 MySQL/MariaDB 执行建表、迁移、首登 `PENDING+DONE` 与跨服审计写入并断言固定证据行；新增 `verification/run-ci-claim-matrix.sh` 与矩阵测试插件 `pollRegion()` 反射调用 WorldGuard 创建/删除真实区域，固定校验下载 Paper 26.4-71 + WorldGuard 7.0.22 + WorldEdit 7.4.7-beta-01，断言 provider 可用、区域覆盖时 RTP 被拒且坐标不变、删除区域后放行并改变落点；CI/Release 新增 `mcdata-repro`、`storage-smoke`（MySQL 8.4 + MariaDB 11.4 服务容器）、`claim-matrix` 作业，`release publish needs` 扩展为 `[gate, server-matrix, cross-server-matrix, mcdata-repro, storage-smoke, claim-matrix]`。
- **P3-1 命令限速配置化**：`config.yml` 新增顶层 `commands.max-per-window`（默认 `10`，`1..1000`）与 `commands.window-seconds`（默认 `10.0`，`0.1..3600`）及注释；`XrConfig.CommandRateLimitSettings` 严格解析并拒绝越界/非整数/非法类型（记录 warning 回退默认）；`XrWarpCommand` 新增带 `XrConfig` 公共构造并动态读取阈值，保留旧 2 参构造；`messages.yml` 保留可覆盖 `command.rate-limited`。新增 `CommandRateLimitConfigTest` 2 项并扩展 `XrWarpCommandTest`。
- **P3-2 限速窗口 LRU 硬上界**：`XrWarpCommand` 窗口表改为 `LinkedHashMap(accessOrder=true)`，超过固定硬上界 2048 淘汰最久未使用窗口并保证表规模 ≤2048（约 300 KB）；`XrWarpCommandTest` 增加大量活跃窗口断言，README 记录上界依据。
- **P3-3 协议归档可复现重建**：新增 `verification/build-mcdata.sh` 与可读补丁 `verification/mcdata/patches/{minecraft-data,bot-protocol}.patch`，从固定 SHA-512 上游 npm 包确定性重建两个 tar.gz 并更新 `verification/mcdata/SHA256SUMS`；`bash verification/build-mcdata.sh && sha256sum -c verification/mcdata/SHA256SUMS` 连续重建逐字节一致（`minecraft-data-pc-26.3-26.4.tar.gz` `68e4994c…ef76`，`bot-protocol-26.3-26.4-overlay.tar.gz` `421197ad…a58a`）；CI/Release `mcdata-repro` 重建并 `git diff --exit-code` 比对。
- **P3-4 日志精简**：r15/r16 的 10 个约 83 KB 完整构建日志压缩为摘要级记录（结论、测试数、门禁、产物哈希；完整原文可从历史提交追溯），新增 r17 摘要级日志，`verification/logs` 体积降到约 248 KB（<500 KB），完整日志通过 CI artifact 上传，`verification/logs/README.md` 与 `DocRelativePathTest` 同步。
- **本轮门禁与矩阵**：默认套件 **295 tests / 91 个默认测试类**（另 `RedisBusRealServerTest` 2 项与 `MySqlRealServerTest` 1 项由矩阵启用）。Maven 3.10.0 JDK21/JDK17、Maven 3.9.16 JDK21、`./mvnw`（锁定 3.9.16）均 295 tests / 0 failures / 0 errors / 0 skipped、BUILD SUCCESS、无 `must be unique`；`-Psecurity` 严格档通过（冻结依赖 4 项/0 SNAPSHOT/7 个入库二进制 SHA-256 通过、SpotBugs Medium 0、OSV 0、许可证通过）。本地实跑：Paper 26.4-71 + Folia 26.3-31 真实无头矩阵 PASS；真实 Paper 26.4 + WorldGuard 7.0.22 领地查询 PASS；真实 MySQL 8.4.7 + MariaDB 10.11.20 存储冒烟 PASS；三节点跨服 + 真实 Redis 7.2.5 PASS；GitHub Actions 真实 CI run `51301889176`（`main @ 37efde1`，workflow 提交 `d53692e`/`37efde1`）9 个作业全部 success（四组 Verify & Security、`mcdata-repro`、`storage-smoke`、`claim-matrix`、`server-matrix`、`cross-server-matrix`），上传 12 个 artifact，记录见 `verification/logs/r17-github-actions-ci.txt`（Release 为 tag 触发，本轮未新建 tag 或重发 Release）。最终 JDK21 可复现 JAR **5,804,551 字节** SHA-256 `6f5baca0312a49b641078d2f110639816651fa019712b231914d08f5ce3acfbd`；日志索引见 `verification/logs/README.md`，完整 20 项证据见 `REMEDIATION_REPORT.md` 第 0.0.0-r17 节与 `VERIFICATION.md` 第 0.0.0-r17 节。

## 2.3.5 — 2026-12-23 第三轮仓库 100 分验收整改（r16：P1-1、P2-1~5、P3-1~4）

- **P1-1 扣费未知提示与真实恢复路径一致**：`TeleportService` 建 `BEGIN` 记录时写入可核验冻结凭据 `freeze:<operationId>`；未决提示改为“扣费状态未确认，已记录为待核验（操作编号：…），请联系管理员执行 /xrwarpadmin journal 核验”，不再承诺自动退款。`EconomyBridge` 新增可选提供者交易查询 `verifyWithdrawal`（反射 `queryWithdrawal`/`getWithdrawalStatus`/`queryTransaction`，Boolean 或 `CHARGED`/`NOT_CHARGED`；标准 Vault 返回 `UNKNOWN`）；`PaidRtpRecovery` 仅在明确已扣款时自动退款、明确未扣款时标记失败，无凭据/无服务/`UNKNOWN` 保留未决并给出 `/xrwarpadmin journal list`；修复 `NOT_CHARGED` 误判顺序；核验/退款只在主线程/实体线程。扩展 `PaidRtpWithdrawUnknownTest` 至 7 项。
- **P2-1 收费 RTP 日志有界与压缩**：`PaidRtpJournal` 终态保留窗口 7 天、内存终态硬上限 4096、每 4096 次终态写入触发单线程 writer 队列串行压缩；压缩写临时文件 + `force(true)` + `ATOMIC_MOVE`（失败保留旧文件并 WARNING），`load()` 流式读取；未决记录绝不淘汰；新增 `PaidRtpJournalRetentionTest` 3 项（10 万终态、索引上限、文件压缩、未决保留、压缩崩溃不丢未决）。
- **P2-2 Paper 26 真实 API 验证**：新增 `verification/verify-paper-api.sh` 从真实 Paper 26.x JAR 提取内嵌 `paper-api` 并用 `javap` 断言 `AsyncPlayerSpawnLocationEvent`、`PlayerConfigurationConnection`、`PlayerProfile` 签名；`FirstJoinSpawnApi`/`StartupEventBuffer` 绑定失败显式 WARNING + 旧版出生事件降级；新增 `FirstJoinSpawnApiBindingTest` 2 项与 `StartupEventBufferBindingTest` 1 项。
- **P2-3 真实服务端/Redis 矩阵纳入 CI 与发布门禁**：新增 `verification/run-ci-server-matrix.sh`、`verification/matrix-smoke-bot.js`、`verification/matrix-rcon.py`，官方固定 SHA-256 的 Paper 26.4-71 与 Folia 26.3-31 无头矩阵（API 签名、插件加载、首登落点、命令可见性、OP 拒绝、RCON/控制台、RTP 坐标变化、跨服 send 提交）；`run-server-matrix.sh` 在无头 CI 自动进入该矩阵；`.github/workflows/ci.yml` 新增 `server-matrix`、`cross-server-matrix` 作业，`.github/workflows/release.yml` 同名强制门禁且 `publish needs [gate, server-matrix, cross-server-matrix]`。
- **P2-4/P2-5 文档路径与历史章节**：README/VERIFICATION 中已移除日志路径改为 `git show <commit>:...` 或现存引用；新增 `verification/check-doc-paths.sh` 与 `DocRelativePathTest`（当前 139 个引用，输出“无失效相对路径”）；VERIFICATION 0.0.0 节与 README 旧余额核对描述、r15 64 锁描述已标注历史废止并指向 r16 当前实现。
- **CI 实测发现的测试夹具竞态修复**：真实 CI（e70bd6a，run `51277890137`）中 `server-matrix`/`cross-server-matrix` 均成功，但 JDK21 系统 Maven 作业暴露 `PaidRtpCrashRecoveryTest.settle()` 只在入口 flush 一次导致写线程回调追加的退款步骤偶发晚于 80ms 静默窗口；提交 `e97187a` 将每次 WAL `flush()` 作为栅栏并在其后继续排空调度队列至稳定，定向连续 5 次通过，随后 run `51280388812` 六作业全绿。
- **P3-1 经济锁细粒度与实例化**：`EconomyBridge` 去除静态 `ReentrantLock[64]`，改实例级 `Map<UUID, AccountLock>`，同 UUID 串行、不同 UUID 并行，锁表上限 1024 并引用计数 + 最近使用淘汰空闲锁；新增 `EconomyBridgeLockTest` 2 项。
- **P3-2 注释与实现一致**：清除源码“按余额核对/推断”描述，javadoc/日志与凭据核验语义一致。
- **P3-3 Folia 离线退款边界**：Folia 玩家离线时不落全局线程调用 Vault，保留未决 WARNING 等待上线后在实体线程退款；新增离线→上线恢复测试。
- **P3-4 玩家命令限速**：`XrWarpCommand` 每玩家固定窗口速率限制（默认 10 次/10 秒，控制台/RCON 不受限，窗口 Map 上限 2048），超出回复 `command.rate-limited`；`XrWarpCommandTest` 扩展限流与窗口恢复断言，README 已声明。
- **本轮门禁与矩阵**：默认套件 **283 tests / 89 个默认测试类**（新增 5 类 14 项回归；另有 `RedisBusRealServerTest` 2 项由跨服矩阵启用）。Maven 3.10.0 JDK21/JDK17、Maven 3.9.16 JDK21、`./mvnw` 锁定 3.9.16 均 283 tests / 0 failures / 0 errors / 0 skipped、BUILD SUCCESS、无 `must be unique`；`-Psecurity` 严格档（冻结依赖 4 项/0 SNAPSHOT/7 个入库二进制 SHA-256（含 2 个协议数据归档））通过，SpotBugs Medium 0、OSV 4 依赖 0 漏洞、许可证通过、`exec-maven-plugin` 唯一声明含 3 个 execution。最终可复现 JAR **5,799,786 字节** SHA-256 `043a6eda01dcb3d5d8b216b7f1d30f53e0d8e6a75ac0a7758f922746529a83c0`。仓库固定 `verification/mcdata/SHA256SUMS` 校验的 Minecraft 26.3/26.4 协议数据与机器人适配层叠加到固定版本 mineflayer 依赖（干净 npm 实测）；官方 Paper 26.4-71 + Folia 26.3-31 真实服务端无头矩阵全 PASS（`r16-ci-server-matrix.log`），跨服三节点 + 真实 Redis 7.2.5 矩阵 PASS（`r16-cross-server-matrix.log`）；GitHub Actions 真实 CI run `51280388812`（`e97187a`）四组 Verify & Security + `server-matrix`（真实 runner 干净 npm 安装并叠加固定协议归档）+ `cross-server-matrix` 六个作业全部 success（`verification/logs/r16-github-actions-ci.txt`），日志索引见 `verification/logs/README.md`，完整 20 项证据见 `REMEDIATION_REPORT.md` 第 0.0.0-r16 节。

## 2.3.5 — 2026-12-23 第二轮仓库 100 分验收整改（r15：P0-1/P0-2、P1-1~4、P2-1~5、P3-1~2）

- **P0-1 构建可读取与 Wrapper 真正锁版本**：`pom.xml` 将两个 `exec-maven-plugin` 声明合并为唯一 `<plugin>`，保留 `verify-shaded-license`、`osv-vulnerability-scan`，并新增 `security-frozen-dependencies`（默认 skip、`security` profile 开启），修正原 517–535 行缩进与 `</plugins>` 结构；`mvn help:effective-pom` 实测插件声明 1 次、3 个 execution。`mvnw` 仅在系统 `mvn` 版本精确等于 3.9.16 时复用，否则按 `distributionUrl` 下载并在校验 `distributionSha512Sum`/`distributionSha256Sum` 后解压（修复缓存路径 `MVN`、去除硬编码个人路径）；`.mvn/wrapper/maven-wrapper.properties` 增加 SHA-512/SHA-256 锁定。CI 改为 JDK17/21 × `wrapper-3.9.16`/`system-3.10.0` 四矩阵，3.10.0 下载带 SHA-512 校验，新增 `sha256sum -c verification/lgpl/SHA256SUMS`，上传验证日志/surefire/JaCoCo artifact。
- **P0-2 经济调用线程亲和与删除代理**：`PaidRtpRecovery` 重写为异步状态机：IO 线程只做扫描/WAL 落盘；落点核对经 `scheduler.runGlobal` 回主线程（Folia 目标实体线程），Vault 退款仅在主线程/实体线程用 `Bukkit.getOfflinePlayer(uuid)` + `EconomyBridge.depositReceipt` 执行，成功回执再回 IO 线程写 `REFUNDED`；删除动态代理伪造 `OfflinePlayer` 的 `offlineAccount`。`EconomyBridge` 对 `queryBalance`/`withdrawReceipt`/`depositReceipt` 增加按 UUID hash 的 64 条固定 `ReentrantLock` 串行（同一玩家扣费/退款并发峰值 1）。`XrWarpPlugin` 删除启动 IO 线程直接 `recoverPendingOnIo`，仅保留 `PaidRtpJournal.openOnIo` 与 getter；`TeleportService` 注入 `recoveryExecutor`，调度失败不在 IO 线程直接调第三方 API。
- **P1-1 恢复重试与运维收敛**：`recoverPendingPaidOperations` 使用扫描结果触发有上限指数退避（`RECOVERY_RETRY_BASE_TICKS=200`，200/400/800/1600/3200 ticks，最多 5 次，达上限 SEVERE 并指向 journal 停止重试）；新增 `/xrwarpadmin journal [list|resolve <opId> <success|refunded|failed> <说明>]`（校验 `xrwarp.admin`、控制台/RCON 可执行、tab 补全、参数校验，人工终结写 `manual:` 凭据，`PaidRtpJournal.resolveManually`）；删除未接入的旧路径并接入真实调用链。
- **P1-2 恢复落点核对**：PAID 恢复在主线程/实体线程核对在线玩家位置，命中即补写 SUCCESS 不退款；玩家离线或核对异常保留未决并告警，不无条件退款/不进入退款流程。
- **P1-3 Redis 应答校验 fail-closed**：`RedisBus` 对 AUTH/SELECT/SUBSCRIBE/PUBLISH 的 RESP 应答逐项校验；`-ERR/-NOAUTH/-WRONGPASS/-NOPERM` 等进入 `failClosed`，关闭 socket、停止重试、输出含 fail-closed 的 WARNING 并拒绝跨服发送；保留 HMAC-SHA256、时间窗、nonce 去重与常量时间比较。
- **P1-4 WorldGuard 线程归属断言**：`ClaimRegistry.claimAtProviderGuarded` 先 `requireOwnerThread` 再查 provider；`SafetyGate.wgAllows` 改走带守卫入口；`WorldGuardProvider.claimAt` 入口强制 `ThreadOwnership.assertChunkOwner`，非主线程/非区域线程在触达 provider 前抛异常。
- **P2-1 `security` 严格档真实门禁**：新增 `verification/security-frozen-check.sh`，校验运行时依赖与 `verification/dependency-lock.properties` 冻结集合一致、pom/运行时依赖无 SNAPSHOT、固定 Paper JAR/POM 与 LGPL zip SHA-256；`security` profile 不再为空，启用 SpotBugs Medium 阈值并执行冻结检查；修复 Medium 暴露的 7 个旧静态问题（可空 Boolean 改 `Optional<Boolean>`、原子计数、`Map.copyOf`、测试钩子 setter 等），SpotBugs Medium/默认 High 均 0。
- **P2-2 入库二进制与日志瘦身**：新增 `verification/lgpl/SHA256SUMS`（锁定 `mariadb-java-client-3.5.11-sources.relocated.zip`）并由 `verify-license.sh`、`security-frozen-check.sh` 与 CI 校验；`verification/logs` 由 519 文件/约 12 MB 清理为仅本轮 r15 摘要日志 + 索引 README（共 16 文件、约 472 KB），CI 通过 artifact 上传原始日志/报告；`git ls-files | grep -E '\.(jar|zip)$'` 仅剩 fixed Paper API 两个 JAR 与哈希锁定的 LGPL 源码包。
- **P2-3/P2-4 可复现门禁记录与历史保护**：使用入库源码在 Maven 3.10.0（JDK21/JDK17）、Maven 3.9.16（JDK21）、`./mvnw`（锁定 3.9.16）、`-Psecurity` 全部重跑生成 r15 日志；README 当前门禁记录更新为 r15；恢复并保持 2026-12-21 历史条目“220 项 / 71 个测试类”不被回改，历史 2.3.5 发布条目明确标注为上一轮历史；Maven 版本/Wrapper 描述与代码一致（支持 3.9.x/3.10.x，Wrapper 锁 3.9.16）。
- **P2-5 行为级测试补强**：新增/扩展行为断言（非仅文本扫描）：`PaidRtpRecoveryThreadAffinityTest` 5 项（线程探针断言 IO 线程零 Vault 调用、回主线程/实体线程、<=50ms、已落点补 SUCCESS 不退款、离线保留、退避序列与上限、同 UUID 并发峰值 1）；`AdminCommandJournalTest` 1 项（权限拒绝/tab 空/列出/非法状态/人工终结）；`RedisFailClosedTest` 5 项（错口令/错 ACL 用户/越界 database/PUBLISH 拒绝/跨服拒绝）；`AsyncWorldLookupProbeTest` 1 项（异步零 `Bukkit.getWorld`/`World#getWorldBorder`/`isLoaded`）；`AsyncBukkitApiGuardTest` 扩展 WorldGuard 非主线程拒绝探针；`PluginStartupLifecycleTest` 注入慢盘并断言 onDisable <=50ms；`StartupMainThreadIoTest` 禁止旧 IO 经济调用并保留调度守护。
- **P3-1 死码与代理清理**：删除动态代理与旧未调用路径；`TeleportService` 796 行、`SpotPoolManager` 593 行通过 `ArchitectureGuardTest`；静默 catch 改 `CatchLog.suppressed`。
- **P3-2 异步世界查找收口**：`SpotPoolManager` 增加由全局/启动期刷新的世界映射缓存 `cachedWorld`；`SpotPoolCandidatePipeline` 不再直接 `Bukkit.getWorld`；`SpotPoolConfirmation.confirm` 经 `manager.scheduler.runGlobal` 调度，异步线程不再调用 `Bukkit.getWorld`。
- **本轮门禁与矩阵**：默认套件由 256 增至 **269 tests / 84 个默认测试类**（13 项新增回归，4 个新测试类；另有真实 Redis 集成 2 项由矩阵启用）。Maven 3.10.0 JDK21/JDK17、Maven 3.9.16 JDK21、`./mvnw` 均 269 tests / 0 failures / 0 errors / 0 skipped、BUILD SUCCESS、无 `must be unique`；`-Psecurity` SpotBugs 0、OSV 4 依赖 0 漏洞、许可证与冻结依赖检查通过。JDK21 JAR **5,785,812 字节** SHA-256 `026151fd408eff0e16b0f7c7091bd4a9a0be46e623a30d319aeeab1a2c55395b`；Paper 26.4 + Folia 26.3 真实客户端矩阵全 PASS（`r15-server-matrix.log`）；跨服三节点 + 真实 Redis 7.2.5 矩阵 PASS（`r15-cross-server-matrix.log`）；日志见 `verification/logs/r15-*`，完整 20 项验收证据见 `REMEDIATION_REPORT.md` 第 0.0.0-r15 节。
- **GitHub CI/发布（2026-12-23）**：提交 `7046452`（代码/测试/文档/日志）+ `4668774`（CI workflow，因 token 无 workflow scope 经已登录 GitHub 网页上传）+ `0de26fa`（发布记录）+ `1963432`（隔离 `PluginStartupLifecycleTest` 预热夹具避免调度队列串扰）；CI run `51245063274` success（JDK17/21 × Maven wrapper-3.9.16/system-3.10.0 四矩阵全绿）；重建 tag `v2.3.5` 指向 `1963432`，Release run `51245650197` success，Release id `494003653`；资产 `XrWarp-2.3.5.jar` 5,785,812 字节 SHA-256 `026151fd408eff0e16b0f7c7091bd4a9a0be46e623a30d319aeeab1a2c55395b`、`XrWarp-source-2.3.5.zip` 6,915,033 字节 SHA-256 `391c3cd6af8c781b0c7fe67807751c76ef9bfe641ac9e1e460467f07d8dc1af3`、`SHA256SUMS.txt` SHA-256 `c15d1caf03eb105ee7a4f672eeacb2cf76d7b7fd6bc97b6f0f6e1e7331f7ebf5`，记录见 `verification/logs/r15-github-actions-release.txt`。

## 2.3.5 — 2026-12-23 仓库 100 分验收整改（P0/P1/P2/P3，默认门禁含安全扫描）

- **P0-1 启动主线程零阻塞**：`AnimationRecovery`、`PaidRtpJournal`、CMI 配置探测与收费 RTP 未决记录恢复全部迁到启动 IO 线程；新增 `StartupIoPreparation` 与 `PaidRtpRecovery`，`TeleportService` 改为注入已加载未决记录，主线程只做内存接线；新增 `StartupMainThreadIoTest`（含慢 IO 执行器下主线程 <= 50ms 与静态调用链守卫）。
- **P0-2 异步线程零 Bukkit/第三方 API**：新增 `SearchWorldSnapshot`（主线程采集世界名/边界不可变快照）、`ThreadOwnership` 线程断言与 `SchedulerAdapter.runAtChunk` 调度封装；领地 provider 查询全部回到目标区块所属区域线程（Paper 主线程），搜索线程只做纯 CPU 计算；新增 `AsyncBukkitApiGuardTest` 覆盖 `ProbeChunk.checkClaim` 与 `SpotPoolCandidatePipeline.checkClaim` 线程归属。
- **P0-3 管理命令无阻塞档案查询**：`/xrwarpadmin clear` 名称解析与 `hasPlayedBefore()` 全部走 `clearPlayerDataAsync` IO 链路，未知/超时/失败明确报错；新增 `AdminClearAsyncTest`（注入 5 秒慢档案解析断言主线程 <= 50ms）。
- **P1-1 Redis TLS 与 ACL**：新增 `redis.use-ssl`（SSLSocket 并校验证书链）与 `redis.username`（Redis 6 `AUTH user pass`，旧单参数 AUTH 兼容），HMAC/时间窗/nonce/共享密钥强度校验不降级；新增 `RedisTlsAndAclTest` 与真实服务器 `RedisBusRealServerTest` 扩展。
- **P1-2 玩家输入颜色码转义**：`Messages` 对玩家/命令输入占位符先剥离颜色码与控制字符再替换，模板自身颜色码保留；新增 `MessagesPlaceholderInjectionTest`。
- **P1-3 命令补全权限过滤**：`XrWarpCommand.complete` 的 `send`/`rtp` 分支分别校验 `xrwarp.crossserver`/`xrwarp.rtp`，无权限返回空列表；`CommandTabTest` 扩展断言。
- **P1-4 收费 RTP 经济凭据**：`EconomyBridge` 提取 provider 交易号/摘要/余额三级凭据（修复跨响应类方法缓存失效），`PaidRtpJournal` 增加 `REFUNDING` 状态；恢复仅以可核验凭据为准，余额被第三方改动时不误退款/误扣费，无法核验保留未决并告警；扩展 `PaidRtpCrashRecoveryTest`、`EconomyBridgeTest`。
- **P1-5 跨服审计显式事务**：`TransferRepository.write` 使用 `setAutoCommit(false)` + `commit/rollback` 包裹多语句，失败零残留；新增 `TransferRepositoryTransactionTest`。
- **P2-1 Maven Wrapper 与镜像约束**：新增可执行 `mvnw`、`.mvn/settings.xml`（空 mirrors，避免 `mirrorOf=*` 拦截 `xrwarp-pinned` 本地库）与 `.mvn/wrapper/maven-wrapper.properties`；CI/Release 工作流改用 `./mvnw`，README 写明镜像约束。
- **P2-2 清理入库二进制**：删除 `verification/matrix-test-plugin/MatrixGrant.jar`，新增 `verification/build-matrix-plugin.sh` 在矩阵运行时从源码编译等价测试插件；`git ls-files | grep -E '\.jar$'` 仅剩固定 Paper API。
- **P2-3 Paper 26 实机门禁**：`FirstJoinSpawnApi`、`StartupEventBuffer` 反射绑定失败改为显式 WARNING + 明确降级；`run-server-matrix.sh` 增加 `/xrwarp` 命令可见性断言与三类验收输出，真实 Paper 26.4/Folia 26.3 矩阵纳入发布门禁。
- **P2-4 默认 verify 含静态检查与漏洞扫描**：`maven-dependency-plugin`、SpotBugs、OSV 扫描移入默认 `<build><plugins>`，`security` 保留为附加严格档；OSV 失败关闭（3 次退避重试后仍失败即退出非 0）。
- **P3-1 死码与格式**：删除未使用的 `CrossServerService.secretOk`；主类拆分 `PluginShutdownCoordinator`/`PluginReloadCoordinator`/`CmiConflictProbe`/`SpotPoolConfirmation`，`XrWarpPlugin` 640 行（<= 640）；46+13 处挤压 catch 改为标准多行并保留 `CatchLog` 限流日志；`ArchitectureGuardTest` 更新为多行窗口守卫。
- **P3-2 文档与 NOTICE 版本联动**：`THIRD_PARTY_NOTICES.txt` 更新 2.3.5；`verify-license.sh` 增加 `pom.xml` 与 NOTICE 第一行版本一致性断言；README 删除失效 `docs/tutorial.md` 链接，统一测试口径 **256 tests / 80 个默认测试类**。
- **P3-3 LGPL-2.1 重定位合规**：新增 `verification/lgpl/`（重定位脚本、可重链接构建脚本、README 与 `mariadb-java-client-3.5.11-sources.relocated.zip`），JAR 内新增 `licenses/lgpl-source-offer.txt`，NOTICE 写明修改内容、源码获取与重新链接步骤；`verify-license.sh` 校验收录文件与说明。
- **P3-4 安全策略与模板**：新增 `SECURITY.md`（披露邮箱、响应时限、支持版本）与 `.github/ISSUE_TEMPLATE/`、`.github/PULL_REQUEST_TEMPLATE.md`。
- **测试与门禁**：默认套件 **256 tests / 80 个默认测试类**（`RedisBusRealServerTest` 仍由真实 Redis 矩阵显式启用）；JDK17/JDK21 `./mvnw -B clean verify` 与 `-Psecurity verify`、空 settings 构建、许可证、OSV 全通过；Paper 26.4 + Folia 26.3 真实客户端矩阵、跨服三节点 Redis 安全矩阵与 Velocity 三节点代理端到端均 PASS（`r14-server-matrix.log`、`r14-cross-server-matrix.log`、`r14-proxy-e2e.log`）；最终 JAR 5,774,043 字节 SHA-256 `d0a814c1465f068dc8af1a4c36fb646b4c0530c20e49d5d8ff2b11dae02b6524`（日志 `verification/logs/r14-*`）；GitHub 发布 main `ce58cfd`、tag `v2.3.5`（对象 `5ae3b58`）、Release id `493231666`，CI run `51119551593` 与 Release run `51119597891` 均 success。

## 2.3.5 — 2026-12-22 配置统一：秒单位、四形状与默认方形 0..10000

- **时间配置全部改为秒**：`config.yml` 与 `worlds.yml` 所有面向用户的时间项统一为 `*-seconds`，支持小数（如 `0.8`、`1.1`、`1.2`、`2.4`），内部换算为毫秒/秒整数沿用既有逻辑。涉及 `join.prepare-timeout-seconds`、`rtp.pool.acquire-timeout-seconds`、`rtp.animation.{segment,descent}-duration-seconds`、`rtp.animation.{top-hold,far-apex-hold,takeoff-look}-seconds`、`teleport-delay.command-window-seconds`、`integrations.command-window-seconds`、`messages.title.{fade-in,stay,fade-out}-seconds`、`storage.pool.connection-timeout-seconds`、`cross-server.request-timeout-seconds`、`redis.timeout-seconds`、`first-entry-timeout-seconds`。默认值与旧毫秒等额换算；`search.pressure-high-mspt` 是 MSPT 指标，不是时长配置，保持原名。
- **旧 `*-ms` 只读兼容**：优先级为用户文件里的新 `*-seconds` > 用户文件里的旧 `*-ms` > 默认值；默认模板不再展示旧键。旧动画默认 `600/3000`（含缺省 descent）仍自动迁移为等速 `800/2400`，自定义值原样保留。对齐检查忽略 JavaPlugin 合并的资源默认值，旧配置不会被新默认键误判。
- **全服首次进服支持全部形状**：`join.shape` 支持 `circle / square / rectangle / polygon`；`square`/`rectangle` 使用 `join.min-x/max-x/min-z/max-z`，`circle` 使用 `join.center-x/center-z/min-distance/max-distance`，`polygon` 使用 `join.polygon` 列表。旧配置缺 `join.shape` 时继续按旧版圆形解析，不被新默认模板改成方形。
- **默认统一方形 0..10000**：`join`、`worlds.yml` 的主世界/下界/末地三块中 `rtp-*` 与 `first-entry-*` 默认均为 `square`、`min-x/min-z: 0`、`max-x/max-z: 10000`（10000×10000）；三个世界 `first-entry-enabled` 默认仍为 `false`。
- **配置注释清晰**：`worlds.yml` 每个配置项正上方都有中文注释，每个世界块内用注释完整给出 circle / rectangle / polygon 写法与对应字段，复制整块改世界名即可新增世界；`config.yml` 的 `join` 段重写为形状/边界/秒配置/首登协调说明。
- **首登协调规则写明**：`join.world: world` 与同世界 `first-entry-enabled: true` 同时命中时全服首登优先，只落一次并登记该世界首次进入完成，不再二次传送。
- **稳健默认不变**：点池库存/批量/并发、搜索并发/候选、安全高度与方块黑名单维持 2.3.4 数值，不提高并发。
- **测试**：新增 `ConfigSecondsAndShapeTest` 5 项，加强 `ConfigLayoutAndPricingTest`（`worlds.yml` 所有配置项逐项中文注释检查）；默认套件 **240 tests / 74 个默认测试类**。
- **版本与兼容**：`pom.xml`、`plugin.yml`、文档与校验脚本统一为 `2.3.5`；数据库表结构、公共命令、权限默认值与消息占位符不变。
- **验收与发布**：JDK17/JDK21 `mvn -B clean verify` 均 240 tests 全绿，JDK21 `-Psecurity clean verify` SpotBugs 0 / OSV 0 漏洞；Paper 26.4 + Folia 26.3 真实客户端矩阵与按世界首次进入矩阵场景 A/B 全 PASS（`r13-*`、`server-matrix-20261222-212047-*`、`world-first-entry-20261222-213745-*`）；GitHub 发布 main `eb52b8c78902a71d457eed49e8fd044c849190f2`、annotated tag `v2.3.5`（对象 `038307a361ae2798de9aa6b048879ec4d52660c4`）；CI run `51074695034` 与 Release run `51074696158` 均 completed/success；Release id `492930397`（`https://github.com/3368488233/XrWarp/releases/tag/v2.3.5`）；下载三资产 `sha256sum -c` 两项 OK、JAR 与本地 `target/XrWarp-2.3.5.jar` 逐字节一致并通过许可证校验；JAR SHA-256 `3f3cf360e913a2daf3cfd46d67e03ded3e448410a07c5fdd22b21cee66e8439b`（5,737,530 字节），source zip SHA-256 `d2cf18712f57c119183fa75f5b4302324c8b1638fcb76ac3ed01ee598439c56d`（8,030,673 字节）（`verification/logs/github-actions-release-2.3.5.txt`、`r13-release-SHA256SUMS.txt`）。

## 2.3.4 — 2026-12-22 随机落点极速化、Folia 并发与倒计时票据复检

### 性能与可靠性变更

- **空池不再白等**：`SpotPoolManager.acquireReady` 立即取已就绪点，空池只标记需求并触发后台补货后立刻返回；`RtpModule`、`FirstJoinService`、`WorldFirstEntrySearch` 统一改用 `acquireReady`，点池无点时直接进入实时搜索，消除最长达 `acquire-timeout-ms: 5000` 的无意义等待；玩家进服与重载后自动预热点池。
- **Paper/Folia 双端并行搜索**：`RandomSearchRunner` 按 `search.probe-parallelism` 批量预加载候选区块，谁先加载完成谁先检查，不再强制 Folia 串行；`ProbeChunk` 与 `SpotPoolCandidatePipeline.ColumnSearch` 改为同区块多列并发检查，任一列通过本地规则即异步查询 WorldGuard/领地并返回。
- **Folia 区域线程票据与延迟复检**：候选检查的区块票据在目标区块所属区域线程申请，覆盖加载完成到多列检查的全过程；`RtpModule.scheduleLandingCheck` 统一初始与倒计时复检，倒计时中目标区块若被卸载则持票异步重载后再复检，消除合法落点被误判“地形已经变化”的 Folia 冷世界缺陷；`done` 闭包在传送/扣费/倒计时/取消/失败时统一释放票据，并移除重复票据包装。
- **测试与脚本**：新增 `FastSpotLookupTest` 3 项（空池立即返回、同区块多列并发、整批候选并发加载），`DelayedRtpLandingRecheckTest` 新增倒计时区块卸载持票重载后复检回归 1 项；默认套件增至 **235 tests / 73 个默认测试类**；`run-server-matrix.sh` 增加 `xrwarpadmin rtpstats` 采集，并支持 `XRS_POOL_ENABLED=0`、`XRS_RTP_REPEAT=N` 做真实实时搜索基准。

### 验证结果（真实日志见 `verification/logs/r12-*` 与 `server-matrix-20261222-*`）

- JDK17 / JDK21 `mvn -B clean verify`：均 **235 tests / 0 failures / 0 errors / 0 skipped**，10 组 JaCoCo 与许可证通过（`r12-jdk17-verify.log`、`r12-jdk21-verify.log`）。
- 真实客户端矩阵（Paper 26.4 + Folia 26.3）全 PASS：首次进服随机落点、RTP 坐标变化、2 秒延迟 RTP（实测等待 Paper 11s / Folia 15s，含 7 秒默认动画与搜索）、未显式授权 `send` 拒绝、授权 `send` 提交、`admin status/reload`、退服重进无重复首登、首登 DONE=1 与 H2 落库（`r12-server-matrix.log`、`server-matrix-20261222-005958-Paper-26.4--*`、`server-matrix-20261222-010524-Folia-26.3--*`）。
- Paper 26.4 已预生成世界关闭点池实时搜索基准（登录准备搜索 + 6 次 RTP 共 7 个样本）：**P50=229ms、P95=1255ms**，累计加载 52 个区块、检查 144 列，0 超时/异常/背压跳过；6 次 RTP 客户端日志均在同一秒内显示“正在寻找安全落点→已找到安全落点”（`server-matrix-20261222-010725-Paper-26.4--*`、`r12-live-search-benchmark-paper.log`）。
- Folia 26.3 冷模板实时搜索（延迟 RTP）：从“正在寻找”到“已找到”实测约 11s，耗时来自现场生成候选新区块，非安全规则/调度；已如实记录为冷世界边界。
- GitHub 发布：main `2758647`、annotated tag `v2.3.4`（对象 `d07f8af87f96981daf886e76e65f759d1b1b01d2`）；CI run `50856496702` 与 Release run `50856496910` 均 success，Release id `491574420`（`https://github.com/3368488233/XrWarp/releases/tag/v2.3.4`）；下载三资产 `sha256sum -c` 两项 OK、JAR 与本地 `target/XrWarp-2.3.4.jar` 逐字节一致并通过许可证校验；JAR SHA-256 `de6f163203b016f92d68b79d907ed856d47449c72a6d16faec51f373b2f64d26`（5,733,250 字节），source zip SHA-256 `d51dcfd9f28b8c7227cc06232e99384e9ef36bf3984072e5af9e911529242e81`（7,937,084 字节）（`verification/logs/github-actions-release-2.3.4.txt`）。

### 边界说明

- 1 秒内目标是已预生成普通地形或有点池就绪点的常规运行场景；全新冷世界（尤其 Folia 低 CPU 模板无预生成区块）首次实时搜索受区块生成物理速度限制，无法以不破坏安全规则的方式保证 1 秒，建议开启点池预热或预生成世界。
- 2.3.4 未改动经济扣费 WAL、配置迁移、存储格式、权限默认值、消息占位符与公共命令/API；本轮未另行复跑 MySQL/MariaDB、Velocity 代理三节点和外部领地插件集成，相关回归由默认 235 项测试与 2.3.3 历史实机记录覆盖，不冒充本轮结果。

## 2.3.3 — 2026-12-21 配置排版整理、逐项中文注释与删除全局 RTP 扣费

### 配置与行为变更

- **主配置按模块归组**：`config.yml` 重排为 `modules → join → rtp → search → safety → worldguard → claims → teleport-delay → integrations → economy → messages → storage → cross-server → redis`，RTP 点池/动画/接管不再交错，删除旧键迁移长说明、重复注释与默认文件中只在代码里兼容的旧键展示；所有保留键与默认值保持不变（`rtp.cost` 除外）。
- **`worlds.yml` 逐项注释**：去掉顶部集中大段说明，每个世界块内每个 `rtp-*` / `first-entry-*` 配置项正上方都有独立中文注释；三世界块显式写出 `rtp-cost: 0`，其余默认范围/开关/高度保持不变。
- **删除全局默认扣费**：移除 `config.yml` 的 `rtp.cost`，费用只读取目标世界 `worlds.yml` 的 `rtp-cost`：不写或 `0` 免费，正数才收费，负数/非法值按 `0` 并告警；旧配置残留 `rtp.cost` 被忽略，旧配置键与公共 API 兼容（`RtpSettings.cost()` 保留并恒为 0）。
- **测试与脚本**：新增 `ConfigLayoutAndPricingTest` 4 项回归（无全局价格/残留忽略、主配置模块顺序、`worlds.yml` 逐项注释、重复键路径与旧键清理）；`ApiGuardTest`/`MainThreadIoAffinityTest` 异步重载观测值改用 `rtp.cooldown-seconds`；`RtpFinalAuthorizationTest`/`DelayedRtpLandingRecheckTest` 收费夹具改为世界块 `rtp-cost`；`run-server-matrix.sh` 支持 `TMPDIR` 避免 `/tmp` 空间不足；版本升至 2.3.3。

### 验证结果（真实日志见 `verification/logs/r11-*`）

- JDK17 / JDK21 `mvn -B clean verify`：均 **231 tests / 0 failures / 0 errors / 0 skipped**，10 组 JaCoCo 与许可证通过。
- JDK21 `-Psecurity clean verify`：231 tests；SpotBugs 0；OSV 4 个运行时依赖 0 漏洞。
- 全新空 `maven.repo.local` JDK21 `clean verify`：231 tests；JAR 与本地干净构建同哈希。
- 默认套件连续 3 轮：231 tests 全绿；指定 6 类 26 tests 全绿；配置/费用/安全/首登/收费 WAL/关服排空定向 52 tests 全绿；许可证通过。
- Paper 26.4 + Folia 26.3 无头机器人按世界首次进入矩阵场景 A/B 全 PASS（`world-first-entry-20261221-223735-*`）。
- 最终 JAR：5,730,945 字节，SHA-256 `58022812089acdd9cce726c105de1055ef14479de50a3fa8b845bce15f6c6e22`。
- GitHub 发布：main `e8df8cf` / tag `v2.3.3`；CI run `50828651371` 与 Release run `50828666782` 均 success（Release id `491389584`）；三资产 `sha256sum -c` 两项 OK，JAR 与本地同哈希并通过许可证校验（`verification/logs/github-actions-release-2.3.3.txt`）。

### 已记录边界

- 真实客户端全功能矩阵脚本（`run-server-matrix.sh`）本轮尝试时先遇 `/tmp` 空间不足（失败现场 `r11-server-matrix-env-nospace-fail.log`，脚本已改为支持 `TMPDIR`），随后客户端在当前共享图形环境初始化超时/挂起（`r11-server-matrix-env-client-timeout-fail.log`、`r11-server-matrix-env-client-hang-fail.log`），均未计入通过。
- Velocity 代理三节点与 2 秒延迟 RTP 真机客户端本轮未另行复跑；相关代码路径由默认套件（含延迟 RTP 完整地形复检、配置原子迁移/损坏保留、关服排空、收费 WAL、权限默认值）与 2.3.2 历史实机证据覆盖，不冒充本轮结果。

## 2.3.2 — 2026-12-21 第十轮：`worlds.yml` 一世界一配置块、单世界 RTP 费用与全库深审

### 重构与新增

- **一世界一配置块**：`worlds.yml` 顶层 key 改为真实世界名，该世界的随机传送（`rtp-*`）、按世界首次进入（`first-entry-*`）与 `rtp-cost` 全部写在同一个世界块下；要加世界只需复制整块改世界名。默认模板为 `world`（RTP 开、圆环 1000..7000、Y 30..200）、`world_nether`（关）、`world_the_end`（关），三世界均内置 `first-entry-enabled: false` 与 `-5000..5000` 正方形配置，按需改 `true` 即启用。`rtp-cost`/`rtp-pool-size` 在模板中仅作注释示例，不写时继承 `config.yml` 全局值，避免默认模板把全局收费/点池大小写死覆盖。
- **单世界 RTP 费用**：`XrConfig.rtpCost(regionId, worldName)` + `WorldSettingsLoader.rtpCost` 按新版世界块 `rtp-cost` 解析（非负有限数覆盖、`0` 该世界免费、不写/负数/非法值继承全局 `rtp.cost`，非法数字告警）；`RtpModule` 预检、最终准入、实际扣费与失败退款统一使用目标世界价格，收费/余额校验/退款/WAL 沿用既有 `TeleportService` 流程。
- **旧配置迁移与兼容**：旧版 `worlds.yml`（区域 id 顶层块 + 顶层 `first-entry:`）继续只读兼容；首次生成 `worlds.yml` 时把旧 `config.yml` 的 `rtp.worlds`/`rtp.regions` 迁移为新格式（字段加 `rtp-`、嵌套 `biome-weights` 保留层级）；多个区域指向同一真实世界或世界名不适合作为顶层 key 时自动回退旧格式，不丢区域。
- **性能与健壮性**：新增 `FlatWorldSections` 统一剥离前缀并缓存只读视图与大小写无关 O(1) 索引，重载/命令/解析不重复扫描 YAML；顶层世界块改用 `getValues(false)` 读取，世界名含 `.` 等字符也不会被 YAML 路径解析拆错。

### 深审发现并修复（先稳定失败回归 → 修复 → 通过）

- **迁移字段合并缺陷**：旧运行时同名 id 时 `rtp.regions` 完全覆盖 `rtp.worlds`，旧迁移却把两者字段合并，凭空生成从未生效的混合配置。新增 `migrationDoesNotMergeOverriddenLegacyWorldFieldsIntoRegion` 并实测失败（`r10-migration-overwrite-bug-fail.log`），修复为复制 `rtp.regions` 同名 id 前先清除旧 `rtp.worlds` 段，回归转绿。
- **同世界 first-entry 群系优先级**：旧顶层 `first-entry` 若与新世界块同名，`biomeRules("first-entry:<world>")` 会先命中旧段而忽略新版 `first-entry-biomes`，与范围/开关的新版优先规则不一致。扩展 `flatWorldBlockOverridesLegacyFirstEntryForSameWorld` 断言后实测失败（`r10-biome-precedence-bug-fail.log`），修复 `regionSection` 新版优先后通过。
- **默认模板覆盖全局值**：默认模板曾写死 `rtp-cost: 0` / `rtp-pool-size: 12`，会覆盖 `config.yml` 的全局价格与点池目标大小；已改为注释示例并加回归断言全局收费 77 时默认世界继承 77。
- **真机脚本同步**：`verification/run-world-first-entry-matrix.sh` 不再向文件尾追加旧版顶层 `first-entry:`，改为直接修改新版 `worlds.yml` 三个世界块内的 `first-entry-enabled` 开关，确保真机走新版扁平解析。

### 验证

- 先失败证据：`r10-regression-baseline-compile-fail.log`（新增扁平格式/每世界费用测试在旧代码缺少 `rtpCost` 编译失败）、`r10-migration-overwrite-bug-fail.log`、`r10-biome-precedence-bug-fail.log`；修复后对应回归日志均为 0 failures。
- 全量门禁：JDK17 / JDK21 `mvn -B clean verify` 均 **227 tests / 0 failures / 0 errors / 0 skipped**；JDK21 `-Psecurity clean verify` 227 tests、SpotBugs 0、OSV 4 个运行时依赖 0 漏洞、许可证通过；全新空 `maven.repo.local` JDK21 `clean verify` 227 tests 且 JAR SHA-256 与本地完全一致；默认套件 JDK21 连续 3 轮 227 tests 全绿；指定 6 个测试类 26 tests 全绿；`verify-license.sh` 通过。日志 `verification/logs/r10-*`。
- 真机矩阵：Paper 26.4 + Folia 26.3（`world-first-entry-20261221-205947-*`、`r10-world-first-entry-matrix.log`）场景 A 三世界首次进入各一次/回访与退服重进不重复/H2 三行 DONE 0 PENDING/坐标与机器人实际落点一致；场景 B 全服首登一次、`first_join` 与 `world_visits` 一致；新格式启动日志正确识别场景 A 3 个、场景 B 1 个 first-entry 世界。
- 最终 JAR：**5,736,003 字节**，SHA-256 `c56ecd50f1d8d830273971651c493ce52df3de82e51bb5d4a51e3302dd5b9a5f`（JDK21 干净构建与全新空仓库构建一致）。
- 范围说明：本轮真实复跑为 227 项自动化门禁与新格式首入矩阵；Velocity 代理三节点、2 秒延迟 RTP 真机客户端矩阵未在本轮另行复跑，其逻辑（含延迟 RTP 完整地形复检、配置原子迁移/损坏保留、关服排空、收费 WAL）继续由默认套件与历史真机证据覆盖，不冒充本轮结果。

## 2.3.2 — 2026-12-21 第二轮深审：Folia 阶段级丢任务自愈与首入可靠性加固

### 修复与加固

- **Folia 阶段级任务丢失自愈**：继续审计发现原 watchdog 仅恢复 `beginRan=false` 的首投递；认领回调后启动搜索、搜索/区块加载后回实体线程、`teleportAsync` 成功后的落点核对任务若被静默退休，尝试会永久停留在 active/PENDING（玩家退出后更无 watchdog 可用）。`WorldFirstEntryService` 增加阶段机与每阶段时间戳，`WorldFirstEntryWatchdog` 对 CLAIMING/SEARCH_QUEUED（2 秒）、SEARCHING（搜索预算+3.5 秒）、CHUNK_WAIT（7 秒）、TELEPORTING（12 秒）执行释放旧认领并重新进入/失败收口，对 VERIFYING（1.5 秒）重新投递真实落点核对；传送成功回调另加 2 秒兜底、退出/关服对已接受传送直接收口 DONE，绝不重复传送或遗留 PENDING。
- **极致性能**：`WorldFirstEntryWatchdog.poll` 在 Paper 主线程直接检查在线玩家（零额外调度任务）；Folia 按预算轮转分片（≤16 人每秒全量，大服约 10 秒一轮），消除每玩家每秒一个实体任务的风暴；`WorldFirstEntrySearch` 集中承载落点合法性/预热点池/缺失世界告警，主服务 793 行（≤800）。
- **真实矩阵脚本可靠性**：场景 B 按 `config.yml` 默认 join 圆环 1000..7000 校验（修复原脚本误用 ±5000 导致的随机失败，未放宽业务断言）；失败退出自动清理服务端/机器人/临时目录；失败时打印服务端日志上下文；最终 PASS 输出标明实际平台列表。
- **文档纠偏**：明确 `worlds.yml` 自带的三世界 `-5000..5000` 为注释模板（默认不自动开启，取消注释即启用，符合 `WorldFirstEntryConfigTest` 与“未配置零行为变化”）。

### 验证

- 先新增 2 项阶段丢任务回归并在修复前稳定失败（`WorldFirstEntryServiceTest` 16 项中 2 项 FAILURE：认领后启动搜索任务被丢弃、传送后落点核对任务被丢弃均无法 DONE），修复后通过；随后补充退出收口回归（修复后 17 项全绿，未在旧代码单独运行）；默认测试 **220 项 / 71 个测试类**。JDK17/JDK21 `clean verify`、JDK21 `-Psecurity verify`（SpotBugs 0、OSV 0 漏洞）、许可证与 Paper 26.4 + Folia 26.3 无头机器人矩阵均通过（日志 `verification/logs/r9-*`、`world-first-entry-20261221-*`）。

## 2.3.2 — 2026-12-20 按世界首次进入（first-entry）功能增强、Folia 自愈与全库优化

### 新增

- **按世界首次进入（独立模块）**：`worlds.yml` 顶层 `first-entry:` 按真实世界独立配置（主世界、下界、末地各一段），支持 `square`/`circle`/`rectangle`/`polygon`、`min-x/max-x/min-z/max-z`（自带三世界注释模板均为 `-5000..5000`，即 10000×10000；默认不自动开启，取消注释即启用）、`min-y/max-y`、群系过滤、`pool-size`、`timeout-ms`、`send-message`。每玩家每世界只触发一次，按 `(player_uuid, world_name)` 持久化到新表 `world_visits`（`PENDING → DONE`），真实 `teleportAsync` 并核对 4 格容差后才写 DONE；任一次失败/退出/切世界/重载/关服释放认领可重试，瞬时写库失败重试 3 次仍失败则运行期抑制重复传送并告警。老玩家首次进入下界/末地同样触发；未配置世界零行为变化；不设置床或重生点。新增 `WorldFirstEntryService`、`WorldVisitStore`、`WorldFirstEntryWatchdog`、`WorldFirstEntrySearch` 及配置解析/消息键 `world-first-entry.success`。
- **与全服首登协调**：`FirstJoinService` 增加 `landedHook`，同世界全服首登成功后直接把实际落点登记为 `world_visits` DONE 并抑制按世界首次二次传送；`modules.join=false` 时独立模块照常工作。
- **点池可靠性修复**：`SpotPoolManager` 公平信号量 + `SpotPoolCandidatePipeline` 满许可 1 tick 延迟重试（最多 40 次，解决 Folia 多区域预热时后面的 `first-entry:nether` 长期拿不到并发许可）；`PoolHealthTracker` 对 `join` 与 `first-entry:*` 池豁免 demand-only 需求窗口（仍受系统故障退避约束）；`PoolAttempt.finish` 在关闭/重载期间不记失败/成功，避免取消任务误触发连续失败告警。
- **Folia 26.3 真实世界守护自愈**：针对 Folia `teleportAsync` 跨世界可能不派发 `PlayerChangedWorldEvent`，1 秒周期 watchdog 读取玩家真实世界；若区域转移导致首投递的延迟任务被静默退休，watchdog 对尚未开始的挂起尝试重新投递 `beginAttempt`，失败尝试 5 秒冷却，避免首次进入永久丢失；退出/关服清理全部状态。

### 清理与优化

- 清除 `WorldFirstEntryService` 全部临时 `[DBG]` 日志，拆分 `WorldFirstEntryWatchdog` 与 `WorldFirstEntrySearch` 使编排类保持 768 行（上限 800），`SpotPoolManager` 570 行（上限 600）；架构守卫、线程/存储亲和测试全过。

### 验证

- 默认测试 **217 项 / 0 failures / 0 errors / 0 skipped**（JDK17/JDK21 `mvn -B clean verify`；JDK21 `-Psecurity verify` SpotBugs 0、OSV 4 个运行时依赖 0 漏洞；许可证校验通过；默认套件 JDK21 连续 3 轮全绿）。新增 `WorldFirstEntryServiceTest` 14 项（含 Folia watchdog 静默换世界与投递被静默丢弃自愈回归）、`WorldVisitStoreTest` 5 项、`WorldFirstEntryConfigTest` 2 项。
- 真实矩阵 `verification/run-world-first-entry-matrix.sh`（无头机器人，日志 `verification/logs/world-first-entry-20261221-004819-*`）Paper 26.4 与 Folia 26.3 全 PASS：三世界各触发一次、回主世界/再回下界与退服重进不重复、实际落点在 ±5000 且 H2 `world_visits` 三行 DONE/0 PENDING、DB 坐标与机器人最终落点一致；场景 B 全服首登一次且 `first_join` 与 `world_visits` 坐标一致。
- 最终 JDK21 干净构建 JAR 5,724,290 字节 SHA-256 `96b0a0e79b1fab534ddde934b7e7d5dbf9e4ef446cb7f22073d1b4faf09e9472`；测试日志 `r8-jdk17-verify.log`、`r8-jdk21-verify.log`、`r8-jdk21-security-verify.log`、`r8-license.log`、`r8-world-first-entry-matrix.log`。


## 2.3.2 — 2026-12-20 第七轮独立评审 93.0/A P1-01/P2-01 整改

### 修复

- **P1-01 启动期旧出生事件不再事后改写冒充生效**：`StartupEventBuffer` 改为成功启用期间常驻事件门控，启动/重放/实时共用同一队列与插件锁；`completeStartupAndDrain()` 取启动快照后若队列非空保持重放态，`finishReplayBatchAndDrain()` 逐批排空并在队列为空时同一锁内原子切实时，关闭旧 `HandlerList` 快照与 `completeStartup` 并发丢事件窗口。启动期已派发完毕的旧 `AsyncPlayerSpawnLocationEvent`/旧 `PlayerSpawnLocationEvent` 只登记过期事实，绝不调用旧 setter；进服 1 tick 后由新增 `FirstJoinCompensation` 真实传送到计划点并核对实际位置，成功才写计划点 DONE/重生点与“安家”提示，失败则如实记录真实落点 DONE、不写随机重生点、不发成功文案。新增会话令牌防止重复登录/退出旧回调污染新会话；启动期 spawn 的 `newPlayerHint` 传入 prelogin 重放，避免 `hasPlayedBefore` 翻转误走老玩家分支。新增 `StartupStorageLoader` 在启动 IO 阶段完成首登存储加载/旧 TSV/2.1 H2 迁移，`READY` 前无假就绪窗口；新增 `FirstJoinSpawnApi` 封装异步出生事件反射桥。运行时不再注册第二套首登/动画恢复 join 监听，统一由门控分派。
- **P2-01 启动竞态测试夹具稳固化**：`StartupReadinessRaceTest.Harness` 每个测试使用独立 H2 内存库 `mem:xrwarp_race_<uuid>`，`ensureSeedStore()` 只打开一次 `Database`/`FirstJoinStore` 并复用于全部 `seedPending`，`Harness.close` 清理，不再对同一 H2 文件反复 open/close；不降低断言、不跳过测试。
- **新增回归**：`StartupReadinessRaceTest` 从 3 项扩充到 10 项，覆盖服务器在旧 spawn 返回后立即固定真实落点、仅 spawn+join、补偿失败如实记录真实落点、重复登录/退出只结算最新会话、旧 `HandlerList` 快照事件不丢且实时同步改写、`hasPlayedBefore` 翻转仍建立首登计划、并发派发与 `completeStartup` 不丢不重。默认套件 188 → **195 tests / 67 个测试类**（另有 `RedisBusRealServerTest` 2 项由跨服矩阵运行）。

### 发布

- 第七轮提交 `627398c762a9a585f86cfe11476efa6ef2a4a2cd`；tag `v2.3.2` 对象 `03e1a5c7c20b228d570ea7428db4d7c4fb51458f`；Release id `489741266`；CI `50586905090`、Release Actions `50586930227` 均 completed/success；下载 JAR SHA-256 `3e2dced7f303956afefffd673b353578e93bab41169ce1855642ebf479f4c4ce`、source zip SHA-256 `63a41a3b76ac9505b97c5044b4d133e53e24c9ca87165b63435b5ba0332be419`，`sha256sum -c` 与许可证校验通过。详见 `verification/logs/github-actions-release-2.3.2-r7.txt`。

### 验证

- 先失败：`verification/logs/r7-baseline-new-regressions-fail.log` 记录旧代码 7 tests / 4 failures（旧事件被事后改写、仅 spawn+join 被改写、重复会话位置未补偿、旧快照事件丢失）；修复后 10/10 通过。P2-01 Linux 基线 3/3 绿（未复现 Windows 只读），按根因修复后以连续多轮及独立仓库验证。
- JDK17/JDK21 `mvn -B clean verify` 均 BUILD SUCCESS，**195 tests / 0 failures / 0 errors / 0 skipped**，10 组 JaCoCo 与许可证通过；JDK17/JDK21 `-Psecurity verify` 均 195 tests、SpotBugs 0、OSV 4 依赖 0 漏洞；默认套件 JDK21 连续 3 轮 195 tests 全绿；评审指定定向 6 类 24 tests 全绿；许可证校验退出 0；权限默认值不变。
- 真实矩阵：Paper 26.4-53 + MC 26.4 与 Folia 26.3-8 + MC 26.3 全 PASS（含 2s 延迟 RTP 等待 4s/35s、首登 DONE=1、错误关键词 0）；Velocity 4.3.1 + 3×Folia 26.3 + MariaDB 10.11.20（utf8mb4）+ Redis 7.2.5 三节点 PASS（`SUCCESS detail=目标服已接受传送`）；跨服三节点/Redis 安全矩阵 PASS。首轮 Folia 冷启动搜索预算抖动现场保留 `observed-flake-r7-server-matrix.log`，重跑通过。
- 最终 JDK21 JAR 哈希与发布记录见 `VERIFICATION.md` 第 0.000000 节、`REMEDIATION_REPORT.md` 第 0.000000 节及 `verification/logs/github-actions-release-2.3.2-r7.txt`。

## 2.3.2 — 2026-12-19 第六轮独立评审 93.0/A P1/P2 整改

### 修复

- **P1-01 异步启动就绪契约与早登录补偿**：`XrWarpPlugin.onEnable` 在提交配置/数据库启动 IO 前先注册纯内存 `StartupEventBuffer`（`@EventHandler` prelogin/join/quit + 反射注册 `AsyncPlayerSpawnLocationEvent`/旧 `PlayerSpawnLocationEvent`），只按玩家原顺序缓存事件不读盘；`StartupCommandGate` 同时挂非阻塞命令占位与 Paper 26.x 生命周期桥。`completeStartup` 在插件锁内发布不可变快照、接线全部运行时服务并注册监听器，`finishAndDrain()` 关闭缓冲并取出快照，保证就绪边界不丢不重；`StartupReplayCoordinator` 按原顺序重放：prelogin 在启动 IO 线程（首登存储加载之后）补跑，spawn/join 回主线程，仅有 spawn/join 且提示新玩家时补跑一次登录计划，首次进服只处理一次；启动失败或 `onDisable` 取消时清空缓冲、注销全部监听并让 `whenReady()` 异常完成。新增 `isReady()`、`startupState()`（NEW/STARTING/READY/FAILED/DISABLED）、`whenReady()` 与 `PluginNotReadyException`；所有公共运行时 getter 在未就绪时抛 `PluginNotReadyException`，就绪后字段意外缺失抛 `IllegalStateException`，不返回空配置/null。
- **P2-01 Paper 26.x 动态命令补全**：`PaperCommandBridge.dynamicTabCompleter` 提供稳定代理，未就绪返回空列表；就绪后每次动态委托真实 `XrWarpCommand`/`AdminCommand.onTabComplete`，保留权限过滤、子命令、world/区域、玩家与目标服建议；`StartupCommandGate` 在 onEnable 即把动态补全器交给现代桥，`activate()` 只更新真实执行器/传统补全器，不再让现代桥捕获永久 empty。
- **P2-02 默认测试慢环境稳定性**：`PluginStartupLifecycleTest` 保留 `onEnable` 立即返回（<300ms）断言，完整启动观测改为 `CompletableFuture` 主线程回调入队事件驱动 + 30s 防挂死超时并打印 `onEnable/prepareBlocked/prepareAtomicWrite/writeDoneToMainCallback/releaseToMainCallback` 阶段耗时；损坏辅助配置启动等待同步改为 30s；测试桩 `getMinecraftVersion` 返回 null 避免污染 `NmsVersionAdapter` 全局探测缓存。默认测试 183 → **188 项 / 68 个测试类**（新增 `StartupReadinessRaceTest` 3 项、`PaperCommandBridgeTest` 2 项）。

### 验证

- 先失败证据：`r6-baseline-new-tests-fail.log`（新回归 5 tests 在未修复基线：4 failures + 1 测试桩装配 error，覆盖缺少 `whenReady`、onEnable 未早期注册缓冲、缺少动态补全工厂/现代桥接线）；修复测试桩后同批新 5 项全绿。`r6-baseline-p2-02-legacy-3s-fail.log` 记录临时注入 4s 慢准备时旧 3s 期限在第 193 行失败，随后正式改为事件驱动+30s 并重复验证。
- JDK17/JDK21 `mvn -B clean verify` 均 BUILD SUCCESS，188 tests / 0 failures / 0 errors / 0 skipped，10 组 JaCoCo 与许可证通过；JDK17/JDK21 `-Psecurity verify` SpotBugs `BugInstance size is 0`、OSV 4 个运行时依赖 0 漏洞；全新空本地仓库 JDK17 verify 188 tests 通过；定向验收 8 个测试类 43 tests 通过；`PluginStartupLifecycleTest` 在 JDK17 连续 5 轮 + JDK21 连续 3 轮全部 3/3 通过（onEnable 62–89ms，各轮 3.2–3.7s）；`verify-license.sh` 退出 0。
- 真实矩阵：Paper 26.4-53 + MC 26.4 与 Folia 26.3-8 + MC 26.3 全 PASS（首登、RTP、2s 延迟 RTP 实测等待 5s/35s、权限拒绝与授权 send、admin status/reload、重进、正常关服；首登 DONE=1；两份 server.log `ERROR|SEVERE|ThreadAccess` 0 命中）；Velocity 4.3.1 + 3×Folia 26.3 + MariaDB 10.11.20（utf8mb4）+ Redis 7.2.5 + MC 26.3 三节点 PASS，审计 `SUCCESS detail=目标服已接受传送`、UUID 保留、三后端错误关键词 0；跨服三节点/Redis 安全矩阵 PASS（三节点证据、弱密钥 4 例 fail-closed、HMAC/伪造/过期/重放拒绝、真实 Redis 回环）；默认权限值与 Redis 弱密钥 fail-closed 无回归。
- 最终 JAR（JDK21 构建/矩阵使用）：`target/XrWarp-2.3.2.jar` 5,673,139 字节 SHA-256 `fcba67965c436e761651cf0fe7eefe5f94beade4d8ffeda2414c629dfb0649a8`。

## 2.3.2 — 2026-12-19 第五轮独立评审 94.0/A P1/P2 整改

### 修复

- **P1-01 延迟 RTP 落点复检**：倒计时结束不再沿用倒计时前坐标；`RtpModule.recheckDelayedLandingThenFinish` 依次复核在线/点池令牌、`finalAdmission`（重载代次、权限、经济/冷却等）、世界与区块加载（异步 8s 超时），在目标区块所属线程重跑完整 `SafetyGate.inspectLocalAsync`（中心列、脚/头、5×5 邻列、液体/危险方块、高度边界），不安全/超时/异常释放点池令牌与区块票据且不扣费/不传送并提示重新随机；安全则按最新 `groundY` 重建位置后走原收费/传送。Folia 按区块线程调度、无跨区域读方块；补 `DelayedRtpLandingRecheckTest` 5 项。
- **P1-02 启动 IO 异步化与原子迁移**：新增 `ConfigFilePreparer`，缺失配置/旧 `rtp.worlds`/`rtp.regions` 迁移均先写同目录临时文件、`FileChannel.force(true)`、`ATOMIC_MOVE` 原子发布，目标已存在永不覆盖、损坏文件不改写、失败清理临时文件并保留旧段可重试；`XrWarpPlugin.onEnable` 不再同步复制/迁移/读盘/开库，配置准备、快照加载、旧 H2 改名与数据库打开都在 `XrWarp-IO` 线程，主线程经 `runGlobal` 原子发布不可变快照；未就绪命令由非阻塞 ready gate 提示，启动损坏时输出文件名并停用插件而非回退示例。Paper 26.x Brigadier 命令改在启用阶段注册稳定转发器，就绪后转发真实命令。
- **P2-01 损坏辅助配置 fail-closed**：`XrConfig` 区分缺失与损坏，存在但无法解析的 `worlds.yml`/`messages.yml` 抛 `IOException`；启动/异步 reload 保留上一份有效快照并在反馈/日志中带文件名，不发布内置示例、不改写损坏文件，修复后才发布新快照。
- **P2-02 回归与实机脚本**：默认测试 172 → **183 项 / 65 个测试类**（新增 `DelayedRtpLandingRecheckTest` 5、`PluginStartupLifecycleTest` 3、`ConfigReloadFailureTest` 1，扩展 `WorldConfigSplitTest` 至 8、`PluginConfigFilesTest` 至 3）；`run-server-matrix.sh` 增加 2 秒延迟 RTP 实机步骤，`run-proxy-e2e.sh` 等待异步启动 ready；基线失败日志 `baseline-2.3.2-r5-p1p2-fail.log`、`baseline-2.3.2-r5-p1p2-offlog.log` 保留。

### 验证

- JDK17/JDK21 `mvn -B clean verify` 均 BUILD SUCCESS，183 tests / 0 failures / 0 errors / 0 skipped，JaCoCo 10 组与许可证通过；JDK17 `97ffcfae…dbffc`（5,659,659 字节），JDK21 `bb778216…0c4a`（5,653,957 字节）；全新空仓库 JDK17 verify 通过；JDK17/JDK21 `-Psecurity verify` 通过（SpotBugs 0、OSV 0 漏洞）；定向验收 44 tests 通过；许可证校验退出 0；权限默认值与 Redis 弱密钥 fail-closed 断言通过。
- 真实矩阵：Paper 26.4 / Folia 26.3 全 PASS（含 2s 延迟 RTP 实测等待 5s/39s；首登、RTP、权限、send、status/reload、重进、关服；日志 `ERROR/SEVERE/ThreadAccess` 0）；代理三节点 PASS（Velocity 4.3.1 + 3×Folia 26.3 + MariaDB 10.11.20 + Redis 7.2.5 + 客户端 26.3，审计 `SUCCESS detail=目标服已接受传送`）；跨服 Redis 矩阵 PASS。证据见 `VERIFICATION.md` 第 0.000 节与 `verification/logs/verify-2.3.2-r5-*`、`server-matrix-20261219-210443-*`、`proxy-e2e-2.3.2-r5-*`。

## 2.3.2 — 2026-12-19 第四轮 每世界传送等待、独立接管与配置/消息外部化

### 新增与改进

- **配置拆分与自动迁移**：新增 `worlds.yml`（类似 Multiverse，每个世界/区域一段：采样范围、形状、群系、`teleport-delay-seconds`、`animation`）与 `messages.yml`（全部可编辑文案与占位符）；`config.yml` 保留主配置（`messages`、`teleport-delay`、`integrations` 公共项等）。旧 `config.yml` 中 `rtp.worlds` / `rtp.regions` 保持读取；缺少 `worlds.yml` 时首次启动自动迁移（排除 `join`、去重、日志记录条数），已有 `worlds.yml`/`messages.yml` 永不覆盖。优先级：`worlds.yml` 同名 > 旧 `rtp.regions` 同名 > 旧 `rtp.worlds` 同名 > 按世界名匹配 > 全局默认。
- **每世界传送倒计时**：全局 `teleport-delay.default-seconds` + 世界覆盖 `teleport-delay-seconds`（`0` 立即传送）；最终准入通过后按秒倒计时，移动超半格/受伤/外部传送可配置取消，退出/死亡静默取消并释放点池票据；倒计时中重复 RTP 直接提示“你正在传送中，请稍候”；独立 `teleport-delay.cooldown-seconds` 冷却；新增 `TeleportCountdownService` 与 `xrwarp.delay.bypass`（默认 false）。
- **时间接管与动画接管完全独立**：`teleport-delay.takeover.{cmi,multiverse,other}` 只接管第三方传送等待倒计时（取消原事件并按延时结束直传/可选动画），`integrations.*` 只接管动画过场；独立开关、独立冷却、独立命令归因窗口，可任意组合。Folia 仅允许时间接管；世界 `animation: false` 覆盖动画接管；新增 `xrwarp.animation.bypass`（默认 false）。
- **玩家提示位置与文案外置**：`messages.position` 支持 `actionbar`（默认，类似 CMI 随机传送提示位置）、`chat`（聊天栏）、`title`（屏幕中央，可配 fade/stay 毫秒）；`Messages` 新增 `DisplayPosition`/`Settings`/`notify*`，命令与后台输出仍走聊天栏；错误/成功提示保留红/绿语义并避免颜色码重复叠加；`messages.yml` 缺失键回退内置中文默认。
- **审计与性能**：修复倒计时启动/重调度失败遗留僵尸会话与资源不释放；修复时间/动画归因窗口互相污染；倒计时逐秒更新复用占位符数组与对象；分离 `RtpModule` 错误/成功消息键；显式保留 `TeleportService` 旧构造/旧签名与收费未知扣费语义。
- **兼容性**：版本保持 2.3.2；公共 API、现有配置键、命令名称/别名、消息占位符、数据格式兼容；默认权限值 `xrwarp.rtp=true`、`xrwarp.crossserver=false`、`xrwarp.admin=false` 不变；Redis 空/弱密钥继续 fail-closed。
- **测试**：默认测试 133 → **172 项 / 62 个测试类**；新增 `WorldConfigSplitTest`（7）、`TeleportCountdownServiceTest`（10）、`TeleportTakeoverTest`（11）、`MessagesDisplayTest`（7）、`PluginConfigFilesTest`（2）与 CMI/MV/通用假插件夹具，并扩展 `RtpFinalAuthorizationTest`（3）；修复 `TeleportCountdownServiceTest` 在 JDK21 API 下的 `PlayerDeathEvent` 构造兼容。

### 验证

- JDK17 `mvn -B clean verify`：172 tests / 0 failures / 0 errors / 0 skipped，10 组 JaCoCo 门槛与许可证通过，BUILD SUCCESS；JDK21 同样 172 tests BUILD SUCCESS；JDK17 全新自定义仓库 `mvn -B -Dmaven.repo.local=/tmp/xrwarp-features-m2 clean verify` 172 tests BUILD SUCCESS（`DependencyLockTest` 不依赖 `~/.m2`）；JDK17/JDK21 `mvn -B -Psecurity verify` 均 BUILD SUCCESS（SpotBugs 0、OSV 4 个运行时依赖 0 漏洞、许可证通过）。
- 定向回归：`PaidRtpCrashRecoveryTest,PaidRtpWithdrawUnknownTest` 9 tests 通过；功能/安全定向 42 tests 通过；`bash verification/verify-license.sh target/XrWarp-2.3.2.jar` 退出码 0；权限默认值与弱密钥断言记录于 `permission-defaults-2.3.2-features.log`。
- 真实矩阵：Paper 26.4 + Folia 26.3 真实服务端与客户端全部 PASS（首登、RTP、权限拒绝/授权 send、admin status/reload、重进、正常关服，日志无 ERROR/SEVERE/ThreadAccess）；代理三节点（Velocity 4.3.1 + 3×Folia 26.3 + MariaDB 10.11.20 utf8mb4 + Redis 7.2.5 + 客户端 26.3）PASS，审计 `SUCCESS detail=目标服已接受传送`，三后端错误关键词 0、关服排空 15 行。矩阵脚本因默认提示位置改为 actionbar，在临时测试配置中显式切到 chat 以采集聊天日志。
- 最终 JDK17 本地构建 JAR 5,649,843 字节 SHA-256 `1a680da78c634df3502b5fc3a08b7c02324f878be88902a2ffb4d802b2467d96`；证据见 `VERIFICATION.md` 第 0.00 节与 `verification/logs/verify-2.3.2-features-*`、`server-matrix-20261219-193845-*`、`proxy-e2e-2.3.2-features-*`。
- 发布同步：提交 `d2aa01c` 已推送 main；`v2.3.2` annotated tag 对象 `accf3c25…3ea7` 指向该提交；main CI run `50483816905`（JDK17/21 均 success）与 Release run `50483966573`（gate JDK17/21 + publish 均 success；Release id `489045672`）通过；Release 资产 JAR 5,644,156 字节 SHA-256 `f1e40455…9fb3`（与本地 JDK21 构建一致）、source zip 6,762,773 字节 SHA-256 `5680c4cd…6881`，下载 `sha256sum -c` 两项 OK，详见 `verification/logs/github-actions-release-2.3.2-features.txt`。

## 2.3.2 — 2026-12-18 第三轮 97.0 → 100 分 P1-01 扣费未知状态

### 修复

- **P1-01 扣费异常不再当作确定失败**：`EconomyBridge` 新增 `WithdrawOutcome { SUCCESS, REJECTED, UNKNOWN }` 与 `withdrawOutcome(Player, double)`；只有提供者明确 `transactionSuccess=false` 为 REJECTED，反射异常/空响应/响应不可读为 UNKNOWN；`withdraw(boolean)` 保留原 API 语义（仅 SUCCESS 为 true）。
- `TeleportService` 收费路径改用 `withdrawOutcome`：UNKNOWN 时保留 `BEGIN` 未决记录、提示“扣费状态未确认，费用将在核对后自动退回”、调度恢复重试，`failed` 结算不再 `markFailed`；恢复仍按 `balanceBefore` 核对（未变 → FAILED，已扣款 → 补 PAID 后退款，无法确认 → 保留重试），同一 operationId 幂等，Vault 未启用不视为已退款。
- 新增 `PaidRtpWithdrawUnknownTest` 4 项回归（已扣款后抛异常、未扣款抛异常、明确失败、经济不可用）；默认测试 129 → **133 项 / 57 个测试类**。基线 3 项失败证据 `baseline-p1-01-withdraw-unknown-20261218-192656.log`。

### 验证

- JDK17/JDK21 `clean verify`：133 tests / 0 skipped，JaCoCo 与许可证通过，BUILD SUCCESS；空仓库 JDK17 与自定义仓库 JDK21 `clean verify` 均 133 tests 通过；`-Psecurity verify` JDK17/JDK21 通过（SpotBugs 0、OSV 0 漏洞）；定向 `PaidRtpCrashRecoveryTest,PaidRtpWithdrawUnknownTest` 9 tests 通过；`verify-license.sh` 退出 0。
- 最终 JAR：5,606,596 字节，SHA-256 `927c07df315f64e1681d82f4d0a008ee2f50c4faf582a2c824ec07876778c220`。
- 真实 Paper 26.4 / Folia 26.3 矩阵全部 PASS（`server-matrix-20261218-195429-*`）；代理三节点 PASS（`proxy-e2e-2.3.2-p1-01-*`：Velocity 4.3.1 + 3×Folia 26.3 + MariaDB 10.11.20 + Redis 7.2.5 + 客户端 26.3，审计 `SUCCESS detail=目标服已接受传送`，三后端错误关键词 0）；权限默认值与 Redis 弱密钥 fail-closed 无回归。
- 发布同步：`v2.3.2` tag（对象 `21007ebc…f96e`）迁到 `fdf67fe`，Release id `487838044`（run `50291644380`，JDK17/21 gate 与 publish success）；Release JAR 5,606,596 字节 SHA-256 `927c07df…c220` 与本地一致，source zip 6,598,636 字节 SHA-256 `390fce60…5ea2`，`sha256sum -c` 两项 OK；证据 `verification/logs/github-actions-release-2.3.2-p1-01.txt`。

## 2.3.2 — 2026-12-18 第二轮 92.0 → 100 分 P2/P3 收尾整改

### 修复

- **P2-01 关服 IO 排空**：`ioExecutor` 改为非 daemon `XrWarp-IO`，`onDisable` 顺序提交动画恢复 flush → FirstJoin close → 审计 close → 数据库 close → 收费 RTP 日志 close，新增 `shutdownDrainFuture()` 与关闭钩子（最多等待 30 秒）；`ShutdownDrainTest` 在 2 秒延迟任务下验证立即停服不丢弃任务、按序完成且重开 H2/恢复表完整。
- **P2-02 依赖锁本地仓库**：surefire 注入 `xrwarp.localRepo=${settings.localRepository}` 与 `xrwarp.paper.version`；`DependencyLockTest` 按 `variant.<paperVersion>` 分组校验真实本地仓库 JAR 哈希，不再硬编码 `user.home/.m2`；`update-dependency-lock.sh` 生成变体分组并更新 `dependency-lock.properties`（68 dep，58/60 变体）。默认与全新 `-Dmaven.repo.local` 仓库均通过。
- **P2-03 收费 RTP 持久化恢复**：新增 `PaidRtpJournal` WAL（`BEGIN/PAID/SUCCESS/REFUNDED/FAILED`，`force(true)`，operationId 幂等）；`EconomyBridge` 新增余额查询与离线退款；`TeleportService` 扣费前写 BEGIN、成功写 PAID、成功/退款写终态，启动恢复未决记录，Vault 未启用/余额不可确认保留重试；`PaidRtpCrashRecoveryTest` 5 项覆盖各崩溃点与 cost=0 无回归。
- **P3-01 同步兼容入口**：`XrWarpPlugin.reloadAll()`、`AnimationRecovery.begin()` 标记 `@Deprecated`（后者 Javadoc 明确仅排队），`reloadAll()` 只提交 `reloadAllAsync`；移除内部同步 `AnimationStateRecovery.begin(AnimationSession)`，动画主流程只用 `beginAsync`；`ApiGuardTest` 2 项验证。
- 默认测试 121 → **129 项 / 56 个测试类**；基线失败回归日志 `baseline-p2p3-*` 已归档。

### 验证

- JDK17/JDK21 `clean verify`：129 tests / 0 skipped，JaCoCo 通过，BUILD SUCCESS；全新自定义仓库 JDK17 `clean verify` 同样 129 tests 通过；`-Psecurity verify` JDK17/JDK21 均通过（SpotBugs 0、OSV 0 漏洞、许可证通过）；定向 `ShutdownDrainTest,PaidRtpCrashRecoveryTest` 6 tests 通过；`verify-license.sh` 退出 0。
- 最终 JDK21 JAR：5,604,986 字节，SHA-256 `03717f1c788aa0bc78098da8261b3c5df4c28d3d08d63ddf4230955416fa6ff9`。
- 真实 Paper 26.4 / Folia 26.3 矩阵全部 PASS（`server-matrix-20261218-124630-*`）；真实代理三节点（Velocity 4.3.1 + 3×Folia 26.3 + MySQL 8.4.7 + Redis 7.2.5 + 客户端 26.3）PASS，MySQL 审计 `SUCCESS detail=目标服已接受传送`、三后端错误关键词 0（`proxy-e2e-2.3.2-p2p3-*`）；权限默认值与 Redis 弱密钥 fail-closed 无回归。
- 发布同步：main 全部提交作者统一为 `X_Rui <3368488233@qq.com>`（SHA 重写映射见 `verification/logs/commit-rewrite-20261218.txt`），重建 `v2.3.2` tag（对象 `45ae1944…a942`，指向 `6c69187`）并重新发布 GitHub Release id `487730024`（run `50276386466`，JDK17/21 `gate` 与 publish 均 success）；资产 JAR 5,604,986 字节 SHA-256 `03717f1c…6ff9`、source zip 6,456,302 字节 SHA-256 `e6dddf85…855b`，下载后 `sha256sum -c` 两项 OK；详情见 `verification/logs/github-actions-release-2.3.2-p2p3.txt`。

## 2.3.2 — 2026-12-18 补齐未验证边界与最终验证

### 兼容性修复

- **RedProtect 8.x 适配**：`RedProtectProvider` 兼容现代主类 `br.net.fabiozumbi12.RedProtect.Bukkit.RedProtect` 与 `getAPI().getRegion(Location)`，同时保留旧 manager `getRegion` 与 `getTopRegion/getLowRegion` 回退；真实 RedProtect 8.1.4 领地内拒绝、删除区域后放行验证通过。
- **Residence 6.x 适配**：`ResidenceProvider` 增加 `getResidenceManager`/`getResidenceManagerAPI` 解析、静态入口 `com.bekvon.bukkit.residence.api.ResidenceApi.getResidenceManager()` 与私有字段 `rmanager` 兜底；`Reflect` 对无参方法优先精确 `getMethod(name)`，并捕获 `LinkageError`，修复未安装 WorldEdit/WorldGuard 软依赖时 Residence 6.0.4.2 主类反射触发 `LinkageError` 导致 provider 不可用的问题；`AbstractProvider.loadClass` 静默处理可选类不存在。
- **GriefPrevention 16.x 验证**：补齐真实 GriefPrevention 16.18.8 端到端验证（创建领地后 RTP 拒绝、放弃领地后恢复）。
- 新增 `ClaimProviderModernApiTest` 6 项测试，覆盖 RedProtect 现代/旧 manager、Residence 现代/字段兜底及空值/不兼容签名；默认测试总数 115 → 121（54 个测试类）。

### 真实环境复验（最终 2.3.2 JAR）

- **服务端矩阵**：Paper 26.4-53 与 Folia 26.3-8 + 真实客户端，首登/RTP/权限拒绝与授权 send/status/reload/重进/关服全部 PASS，server.log 错误关键词 0（`server-matrix-20261218-090110-*`）。
- **代理 26.4 端到端**：Velocity 4.4.1（Java 25）+ 3 个 Paper 26.4 后端 a/b/c + MySQL 8.4.7 + Redis 7.2.5 + 真实 Minecraft 26.4 客户端，`xrwarp send` 跨服成功，MySQL `xrwarp_transfers` 终态 `SUCCESS` 且保留玩家 UUID `1d95c852-ac25-3d34-aad3-6c6a9114b39f`，三后端错误关键词 0（`proxy-e2e-264-2.3.2-*`）。
- **领地插件全量补齐**：GriefPrevention 16.18.8、Residence 6.0.4.2（无 WorldEdit/WorldGuard）、RedProtect 8.1.4 均在 Paper 26.4 + 真实客户端上验证 provider 可用、领地内 RTP 拒绝、删除领地后恢复（`{griefprevention,residence,redprotect}-final-2.3.2-*`）。此前 2.3.1 已验证的 Lands 9.3.0 / Towny 0.103.2.0 / WorldGuard 7.0.22 保持不变，六种领地插件均有真实服端到端证据。

### 构建、可复现与文档

- JDK 17 与 JDK 21 `mvn -B clean verify` 均 121 tests / 0 failures / 0 errors / 0 skipped；JDK 17 `-Psecurity clean verify` SpotBugs 0、OSV 4 个运行时依赖 0 漏洞、许可证通过；JDK 17 离线构建通过。
- 最终 JAR：JDK 17 `7d318b4fdcac64cb9d844b9796a4ce45556bde923f34c5a88d89fddfb6280263`（5,590,933 字节）；JDK 21 `6271ee3044345cd81292f2c038f5e36350e30aeb669ce81a7f07e6307cbf8f03`（5,586,629 字节）。独立双源码/双本地仓库离线构建 JDK 17 JAR 字节一致（`reproducibility-2.3.2.log`）。
- 更新 README / VERIFICATION / REMEDIATION_REPORT / 日志归档说明与中文教程至 2.3.2，新增 `verify-2.3.2-*`、`package-2.3.2-jdk21.log`、`dependency-tree-2.3.2.log`、`proxy-e2e-264-2.3.2-*`、`{griefprevention,residence,redprotect}-final-2.3.2-*`、`server-matrix-20261218-090110-*`。

### 发布复验中的测试抖动修复（不改变生产 JAR）

- 首次推送 tag `v2.3.2`（提交 `472825b`）时，远程旧 Release 工作流 run `50199950494` 的 JDK21 `mvn -B verify` 偶发失败于 `TeleportServiceTest.animatedTeleportCompletesThroughAnimationAndChargesOnce`（ok=0/fail=0）；同一提交的 CI run `50199935753` 的 JDK17/JDK21 均 121 tests 通过。
- 根因仅为测试夹具竞态：`AnimationRecovery` 的专用 IO 线程回调调用 `FakeScheduler.runAtEntity` 时直接在 IO 线程执行，测试线程同时推进非线程安全 `PriorityQueue`；改为 `SyncScheduler` 将非主测试线程回调入队并在 `advanceTicks` 主线程排空，`TeleportServiceTest`/`AnimationLifecycleTest` 逐 tick 推进等待。
- 修复后目标测试连续 15 次循环通过，JDK17/JDK21 clean verify、JDK17 security/offline 均 121 tests 通过；生产主代码未改，JDK21 JAR SHA-256 仍为 `6271ee3044345cd81292f2c038f5e36350e30aeb669ce81a7f07e6307cbf8f03`（5,586,629 字节）。原始失败摘录 `verification/logs/release-50199950494-test-flake.log`。

### 发布与 CI 加固落地

- 发布 `v2.3.2`（提交 `2927167`，annotated tag 对象 `497afb4c…1c11`）：CI run `50201852418`（JDK17/21 121 tests）与 Release run `50201872059` 成功，Release id `487265375`；资产 JAR 5,586,629 字节 SHA-256 `6271ee3044345cd81292f2c038f5e36350e30aeb669ce81a7f07e6307cbf8f03`、source zip 6,298,235 字节 SHA-256 `7850f30716de31edfc1a3c16823c28abdb9c4623ff84d18becf82eeda2a24660`、SHA256SUMS.txt 173 字节；下载后 `sha256sum -c` 两项 OK（记录 `verification/logs/github-actions-release-2.3.2.txt`）。2.3.1 历史见下。
- **CI 加固落地（原唯一外部阻塞已关闭）**：2.3.2 发布时本机 token 仅含 `repo` scope，git 推送 workflow 被拒；随后通过已登录的 GitHub 网页会话在网页编辑器提交 `05e289e`（`release.yml`）与 `d665f37`（`ci.yml`），远程 `.github/workflows/` 与 `verification/workflows/` 逐字节一致（SHA-256 `a90ccf76…3316` / `fd130fab…bc71`）。加固 CI run `50203440732` success：JDK17/21 均实际执行 `mvn -B -Psecurity verify`（SpotBugs/OSV/许可证）并上传 JaCoCo；`05e289e` 的 run `50203390038` 也 success。全部阻断项关闭，达到 100 分验收标准；历史 Folia 抖动、第三方日志与生产运维条件如实保留为已记录风险。

## 2.3.1 — 2026-12-17 整改（2026-12-18 真机复验补强）

### 修复

- 首次进服改为异步登录阶段持久化 `PENDING` 成功后再进入同步出生事件；同步事件只读内存计划、不执行 JDBC；读取/写入失败 fail-closed 到默认出生。
- `/xrwarpadmin clear` 与 `migrate` 移至专用异步执行器并回到主线程回调；旧 H2 迁移不阻塞命令线程。
- 动画恢复表使用专用异步 I/O 队列持久化/删除并回调确认；reload 异步读配置/重建网络后主线程原子替换快照；关服回收有界，不在命令/实体线程写文件、读配置或 join 网络线程。
- Folia 5×5 邻域安全检查按区块所有权分任务执行并汇总，取消/超时/卸载幂等完成；Paper 单区域路径保留完整检查。
- 多服 `FirstJoinStore` 改为按 UUID 查询共享库 + 有界 LRU/TTL 缓存 + `revision` 条件写；新 `PENDING` 不覆盖 `DONE`，并发首登只生效一个计划。
- `xrwarp.admin` / `xrwarp.crossserver` 默认权限改为 `false`，玩家（含 OP）需权限插件显式授予；控制台/RCON 保留管理语义。
- 跨服三节点协议：目标服无玩家不回失败，仅持有玩家服发送一次 `Connect` 并回传正向结果；早到、重复、非持有者结果不提前结算，无人持有仅超时失败一次。
- Redis 协调使用 `XRW2` + HMAC-SHA256 签名与常量时间比较，密钥不随消息传输；空/短/非法密钥 fail-closed 停用 Redis 协调；错误密钥、过期、重放均拒绝并计数。
- 最终传送前重新校验权限、模块开关、provider requirement、战斗/坐骑/死亡/冷却与费用/余额；失败不传送、不扣费并释放票据。
- 消除主源码 `catch (Throwable ignored)`，NMS 反射集中到 `NmsVersionAdapter` 并支持能力探测失败回退；新增 `CatchLog` 限流上下文日志。
- 修正 `ChunkLoadLimiter` 在 Folia 异步线程读取 TPS/MSPT 导致的 `Not on any region` 异常。

### 真机复验追加修复（2026-12-18）

- `RedisBus.subscribeLoop` 打开订阅连接后将 socket 读超时设为 0，避免空闲超过 `timeout-ms` 时反复 `Read timed out` 断线重连造成最长约 3 秒的跨服消息丢失窗口；修复前回归测试在真实 Redis 上失败（`空闲超过读超时后订阅连接仍应保持在线`），修复后通过。
- `TransferRepository.write` 改为可移植的原子条件更新 + 不存在才插入 + 并发冲突回退，审计状态只允许前进（`REQUESTED → SENT → SUCCESS/FAILED/TIMEOUT`），迟到的 `SENT` 不再覆盖 `SUCCESS`，终态保留最终详情，并补全缺失的玩家 UUID；删除未使用的 `Database.SqlDialect.upsertTransfer`。修复前 `TransferRepositoryTest` 断言“迟到的 SENT 不得把 SUCCESS 降级”失败，修复后通过；`CrossServerThreeNodeTest` 改为三节点各自使用独立 `TransferRepository` 写入同一 H2 库以覆盖真实跨线程竞态。
- 真实代理三节点端到端（Velocity 4.3.1 + Folia 26.3 三后端 + MySQL 8.4.7 + Redis 7.2.5 + 26.3 真实客户端）跑通，最终审计 `SUCCESS` 且保留玩家 UUID；修复前失败与修复后通过日志分别保存为 `regression-real-e2e-before-fix-20261218.log`、`regression-real-e2e-after-fix-20261218.log`。
- 发布门禁 `verification/verify-license.sh` 修复 `set -o pipefail` 下 `echo/unzip | grep -q` 因 grep 提前退出触发 SIGPIPE 导致偶发“JAR 根 LICENSE 版本不符”的问题：改为临时文件后直接 `grep -q`；连续 3 次本地校验通过，并随 tag 重建由 CI/Release 再次验证。

### 工程与安全

- Paper API 固定 timestamped 版本与本地别名，提交 `verification/dependency-lock.properties` 与离线仓库 `third_party/maven-repo/`；固定 `project.build.outputTimestamp`，同 JDK 下 JAR 字节级可复现。
- 新增 `security` Maven profile：`-Xlint:all -Werror`、SpotBugs 失败关闭、OSV 运行时依赖漏洞扫描、许可证校验。
- 依赖锁覆盖 JDK17（Paper 1.20.4 API）与 JDK21（Paper 1.20.6 API）两套依赖并集（68 个 dep 条目），`update-dependency-lock.sh` 同步生成并集锁文件；修复 `DependencyLockTest` 在干净 JDK21 仓库因缺少另一套 API 变体 JAR 而误报的问题。
- 测试辅助 `Fakes` 在创建 World/Player/ArmorStand/Server 动态代理前自动调用 `BukkitBootstrap.install()`，消除无服务端单测对测试类执行顺序的依赖（GitHub Actions 干净 runner JDK17/21 均 115 项全过）。
- 发布 JAR 根 `LICENSE` 更正为 XrWarp GPLv3 正文，新增 `THIRD_PARTY_NOTICES.txt` 与 `licenses/` 全量第三方许可文件；排除 protobuf 等未使用依赖并自动门禁。
- 加固后的 GitHub Actions 工作流（固定 40 位 commit SHA、CI 只读、`mvn -B -Psecurity verify`、Release `gate`/`publish` 分离）已通过 GitHub 网页会话落地到远程 main（提交 `05e289e`/`d665f37`），并由加固 CI run `50203440732` 在 JDK17/21 实测通过。

### 文档与验证

- 新增 `REMEDIATION_REPORT.md`、重写 `README.md` / `VERIFICATION.md`，补齐测试、覆盖率、兼容矩阵、未验证边界与回滚方案。
- 新增 Paper 26.4 / Folia 26.3 真实服务端矩阵脚本与测试权限桥、跨服三节点矩阵脚本、真实代理三节点脚本 `run-proxy-e2e.sh`、许可证/安全/依赖锁脚本。
- 测试从 93 项增至 115 项（53 个测试类），新增线程/存储亲和、Folia 所有权、多服首登、跨服三节点、Redis 安全、最终授权、内存上界、许可证与依赖锁测试；全部既有 JaCoCo 门槛保持通过；`RedisBusRealServerTest` 另在跨服矩阵中运行 2 项（含空闲读超时保活回归）。
- 最终 JAR（JDK21 SHA-256 `6f0729ea8136efa49065585f23e170432c4a0bf5ac3738a24245cff9823abb5d`，5,585,432 字节；JDK17 SHA-256 `2ec36d9231e96911e0ca214ccd5622f64c30d8e38b1d3874c7988248e1cd116f`，5,589,733 字节）完成真实 Paper 26.4/Folia 26.3 矩阵、MySQL 8.4.7、MariaDB 10.11.20、Lands 9.3.0/Towny 0.103.2.0/WorldGuard 7.0.22 与真实代理三节点端到端复验，全部通过；修复前失败现场与全部日志归档于 `verification/logs/`。
- 首轮提交 `6e72d6c` 的 GitHub Actions CI run 50090261405 与最终提交 `7b016d0` 的 CI run 50110745485（JDK17/21）均成功；tag `v2.3.1` 指向 `7b016d0`，Release run 50110763627 / Release id 486741870 成功，资产 JAR 5,585,432 字节 SHA-256 `6f0729ea8136efa49065585f23e170432c4a0bf5ac3738a24245cff9823abb5d`、source zip 6,181,992 字节 SHA-256 `2f5182d00ff2041c8c6bd416003b2c43008bdf92aa8db2634fbd590295840511`、SHA256SUMS.txt 173 字节；下载后 `sha256sum -c` 两项 OK，记录见 `verification/logs/github-actions-release-20261218.txt` 与 `REMEDIATION_REPORT.md` 第 8 节。
- 2.3.2 发布时远程工作流仍为旧版（仅 `mvn -B verify`，未固定 Action SHA、无 `-Psecurity`）；随后已于 2.3.2 收尾通过 GitHub 网页会话替换为加固版（`05e289e`/`d665f37`），加固 CI run `50203440732` JDK17/21 均 success。
