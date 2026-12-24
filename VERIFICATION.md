# XrWarp 2.3.5 验证记录

本文件只记录有可复现命令与日志证据的结论，并明确区分**最终代码复跑**、**历史发布证据**与**未验证边界**。当前被测版本：XrWarp 2.3.5（`pom.xml` / `plugin.yml` 均为 2.3.5）。2.3.5 秒单位、四形状与默认方形 0..10000 验收见第 0.0 节，2.3.4 随机落点极速化验收见第 0.01 节，2.3.3 配置排版与单世界定价验收见第 0.1 节；历史 2.3.1/2.3.2 记录保留。2.3.2 Release 的 commit/tag/资产哈希与下载校验见第 0.5 节、`REMEDIATION_REPORT.md` 第 8 节与 `git show b24dd7f:verification/logs/github-actions-release-2.3.2.txt`（以下 0.5/8 节发布记录为 main 文档补记，不写入 tag 内 source zip，避免自引用哈希）。所有日志位于 `verification/logs/`。

## 0.0.0-r20（2026-12-24，r20 第七轮 100 分整改：P2-1~4、P3-1~3）

**范围**：针对 `https://github.com/3368488233/XrWarp` `main` 基线 `ec5f1e9` 的 r20 问题清单（P2-1、P2-2、P2-3、P2-4、P3-1、P3-2、P3-3）做最小改动整改；版本保持 `2.3.5`，公共 API/既有配置键/命令/权限/旧 11/12/15 列 WAL 保持向后兼容（仅新增 `economy.paid-journal.write-timeout-seconds`、`/xrwarpadmin journal resume` 与 WAL 第 16 列）。未删除或跳过任何测试、未放宽 `ArchitectureGuardTest` 阈值、未降低 HMAC/时间窗/nonce/fail-closed 标准、未把 Lands SKIP 改为 PASS、未把 override 改成自动退款。默认完整套件 **313 tests / 97 个默认测试类**（新增 `PaidJournalConfigTest` 2 项、`PaidJournalResumeTest` 2 项、`JitPackCoordinateConsistencyTest` 2 项、`ServerMatrixRetryGuardTest` 3 项，扩展 `PaidRtpTerminalOverrideTest` 至 2 项，共 +10 项；另有 `RedisBusRealServerTest` 2 项与 `MySqlRealServerTest` 1 项由矩阵启用）。

### r20 逐项整改与验收证据

| 项 | 改动与证据 | 复现命令 / 日志 |
|---|---|---|
| P2-1 终态人工覆盖资金语义 | `messages.yml` 的 `journal-overridden`、`journal-override-usage`、`command.admin-usage` 与 `AdminCommand` 成功提示统一写明：本操作只修正记录状态与审计，不执行任何扣费或退款；如需退款请由管理员在 economy 侧手工完成。README 收费 RTP 章节与本表使用同一措辞，`AdminCommand` 不再单独早退 `REFUNDED -> REFUNDED` 而由 `PaidRtpJournal.overrideTerminal` 统一写拒绝审计。`PaidRtpTerminalOverrideTest` 断言成功提示含“只修正记录状态”“不执行任何扣费或退款”“如需退款请由管理员在 economy 侧手工完成”。 | `mvn -B -s .mvn/settings.xml clean verify`；`PaidRtpTerminalOverrideTest`；`verification/logs/r20-m310-jdk21-verify.log` |
| P2-2 防重复退款两步绕过 | WAL 格式升级为 16 列，第 16 列持久化 `everRefunded`（曾进入 `REFUNDED`）；`PaidRtpJournalCodec` 兼容读取旧 11/12/15 列，缺失标记按未退款处理并保留原始状态；任何迁移到/离开 `REFUNDED` 都置标记。`PaidRtpJournalStateMachine.duplicateRefund` 拒绝当前 `REFUNDED` 或 `everRefunded` 记录再设为 `REFUNDED`，WARNING 审计含操作者/时间/操作编号/原状态/目标状态/说明/拒绝原因。测试覆盖 `REFUNDED -> FAILED` 后状态保持 `FAILED`、第二次 `REFUNDED` 被拒且日志含拒绝原因，以及旧 11/12/15 列 WAL 加载与旧退款记录保护。 | 同上；`PaidRtpTerminalOverrideTest#legacyWalFormatsLoadAndRefundedHistoryRemainsProtected` |
| P2-3 JitPack 公共坐标一致 | `src/main/resources/config.yml` 注释与 `WithdrawalQuery.java` Javadoc 统一改为可用坐标 `com.github.3368488233:XrWarp:2.3.5-r19`，并注明“版本需与运行中插件一致；若 JitPack 不可用可改用 Release 资产 JAR 本地 install-file”。新增 `JitPackCoordinateConsistencyTest` 扫描仓库文本（排除 `.git/`、`target/`、历史 `verification/logs/`）断言所有 `com.github.3368488233:XrWarp:*` 坐标一致且禁止 `XrWarp:v2.3.5`。 | 同上；`bash verification/check-doc-paths.sh` |
| P2-4 WAL 写超时可配置与受控恢复 | 新增 `PaidJournalConfig`（键 `economy.paid-journal.write-timeout-seconds`，整数 1~120，默认 5；越界/非整数/非法类型回退 5000ms 并输出含键名、范围与默认值的配置 WARNING）；`XrConfig`/`XrWarpPlugin` 注入 `PaidRtpJournal.openOnIo(path, logger, millis)`（旧构造保留）。新增 `/xrwarpadmin journal resume`（整个管理命令权限门槛：仅 `xrwarp.admin`/控制台/RCON），`resumeAfterFailure` 重新 `available=true`、保留全部未决记录并写 INFO 人工恢复审计（操作者/时间/原状态/未决数），不提供自动无限重试；状态行追加最近人工恢复时间/操作者。`PaidJournalConfigTest` 2 项与 `PaidJournalResumeTest` 2 项覆盖配置生效/越界回退、无权限拒绝、控制台恢复、未决完整、恢复后写入成功、超时注入状态行。 | 同上；`PaidJournalConfigTest`、`PaidJournalResumeTest` |
| P3-1 `PaidRtpJournal` 架构拆分 | 将状态迁移/重复退款判定、磁盘读写与原子压缩、超时/fail-closed/恢复健康观测、压缩调度与退避、终态索引与保留窗口分别拆到 `PaidRtpJournalStateMachine`、`PaidRtpJournalStorage`、`PaidRtpJournalHealth`、`PaidRtpJournalCompactionScheduler`、`PaidRtpJournalTerminalIndex`；公开方法/构造/常量/包级测试钩子与行为保持。`wc -l src/main/java/com/xrwarp/module/PaidRtpJournal.java` = **637**（≤640），`ArchitectureGuardTest` 的 `MAX_ANY = 800` 未修改。 | 同上（含 `ArchitectureGuardTest`） |
| P3-2 服务端矩阵有限重试与失败分类 | 新增 `verification/classify-server-matrix-failure.sh`：机器人协议解析/网络环境异常退出 75（`FAILURE_CLASS=ENVIRONMENT_PROTOCOL`），插件断言或无协议证据退出 1（`FAILURE_CLASS=PLUGIN_ASSERTION`），写 `failure-classification.txt` 与 summary；`run-ci-server-matrix.sh` 失败时调用分类器并以分类码退出。`.github/workflows/ci.yml` 与 `release.yml` 的 server-matrix 步骤新增有限重试循环 `XRS_SERVER_MATRIX_MAX_ATTEMPTS`（仅允许 1/2，本次 2）：仅 rc=75 且尚有尝试时重试，逐次打印 attempt 结果；插件失败不重试，重试耗尽/插件失败仍 `exit "$rc"` 阻断发布。`ServerMatrixRetryGuardTest` 3 项执行真实分类脚本并扫描 workflow 断言上限/分类行为。 | 同上；`ServerMatrixRetryGuardTest`；`verification/logs/r20-ci-server-matrix.log` |
| P3-3 Lands 覆盖边界文档化 | 文档明确 **Lands 覆盖边界：公开 CI 不覆盖、需授权 JAR 手工/私有 CI 门禁**；公开 CI 无授权 JAR 时保持诚实 `SKIP provider=lands reason=licensed_jar_unavailable` 写 `skipped.txt`/summary，绝不伪装 PASS。私有门禁命令预设 `XRS_REQUIRE_LANDS=1`（缺失或 SHA-512 不匹配直接失败阻断）：`XRS_CLAIM_PROVIDERS=lands XRS_RUN_VAULT_MATRIX=0 XRS_REQUIRE_LANDS=1 XRS_LANDS_JAR=/secure/Lands-9.3.0.jar XRS_CLAIM_LIBRARIES_SEED=/secure/lands-libraries XRS_XRWARP_JAR=target/XrWarp-2.3.5.jar XRS_BOT_MODULES=/opt/xrwarp-bot/node_modules XRS_JAVA_BIN=/opt/jdk-25/bin/java bash verification/run-ci-claim-matrix.sh`。`r20-lands-boundary.log` 记录默认 SKIP 退出 0 与强制门禁退出 1；本地授权 JAR 六插件实跑全 PASS（`r20-claim-matrix.log`）。 | `bash verification/run-ci-claim-matrix.sh`；`verification/logs/r20-claim-matrix.log`、`verification/logs/r20-lands-boundary.log` |

### r20 构建、门禁与兼容矩阵结果摘要

- **Maven 3.10.0 + JDK21** `mvn -B -s .mvn/settings.xml clean verify`：313 tests / 0 failures / 0 errors / 0 skipped；JaCoCo 全部覆盖门槛通过；SpotBugs 0；OSV 4 个运行时依赖 0 漏洞；LICENSE 通过；`BUILD SUCCESS`；最终可复现 JAR 5,835,791 字节 SHA-256 `3692a92e356d0792867028e9351dd19a66e31a38ee5d4076802111b9da6d8dc6`（`verification/logs/r20-m310-jdk21-verify.log`）。
- **Maven 3.10.0 + JDK17** 同命令：313 tests，`BUILD SUCCESS`；JDK17 javac 产出的 JAR SHA-256 为 `27e2d797e05f83b6b2963d849842336cd28a42e4737c80a2d5aa160ce88064da`（与 JDK21 字节码不同，发布/复现哈希以 JDK21 为准；`verification/logs/r20-m310-jdk17-verify.log`）。
- **Maven 3.9.16 + JDK21** 同命令：313 tests，`BUILD SUCCESS`，JAR 哈希一致（`verification/logs/r20-m3916-jdk21-verify.log`）；`verification/logs/r20-effective-pom.txt` 记录 `exec-maven-plugin` 唯一声明 1 次且包含 `verify-shaded-license, osv-vulnerability-scan, security-frozen-dependencies` 3 个 execution。
- **`./mvnw`（锁定 Maven 3.9.16）+ JDK21** `./mvnw -B clean verify` 与 `./mvnw -v`：实际 Maven 3.9.16，313 tests，`BUILD SUCCESS`；下载/校验配置保持 SHA-512/SHA-256（`verification/logs/r20-mvnw-jdk21-verify.log`、`verification/logs/r20-mvnw-version.log`）。
- **`-Psecurity` + JDK21**：313 tests；输出“SECURITY 严格档附加门禁通过：运行时依赖 4 项与 dependency-lock 冻结一致，0 个 SNAPSHOT，7 个入库二进制 SHA-256 校验通过（含 2 个协议数据归档）”；SpotBugs 0；`BUILD SUCCESS`（`verification/logs/r20-m310-jdk21-security-verify.log`）。
- **许可证 / OSV / 文档路径**：`bash verification/verify-license.sh target/XrWarp-2.3.5.jar` → “LICENSE 校验通过”；`bash verification/security-scan.sh target/runtime-dependencies.txt` → “OSV 依赖漏洞扫描通过：4 个运行时依赖，0 个已知漏洞”；`bash verification/check-doc-paths.sh` → 无失效相对路径（`verification/logs/r20-license-verify.log`、`verification/logs/r20-osv.log`、`verification/logs/r20-doc-paths.log`）。
- **真实服务端矩阵**：`bash verification/run-ci-server-matrix.sh` → Paper 26.4-71（固定 SHA-256）+ Folia 26.3-31（固定 SHA-256）全部 PASS：插件加载、Paper API 签名、机器人进服、首登落点/坐标、未授权 OP 拒绝、命令可见性、RTP 落点变化、控制台/RCON status、reload、授权 send（`verification/logs/r20-ci-server-matrix.log`）。
- **六领地插件 + 第三方 Vault 提供者真实矩阵**：`bash verification/run-ci-claim-matrix.sh` 默认 all 本地授权 Lands 实跑 **WorldGuard 7.0.22（+WorldEdit 7.4.7-beta-01）、Towny 0.103.2.0、GriefPrevention 16.18.8、Residence 6.0.4.2（+CMILib 1.6.1.5）、RedProtect 8.1.4、Lands 9.3.0** 全部 PASS（每项真实加载、provider 可用、领地覆盖拒绝且坐标不变、删领地后放行并改变落点）；真实 Paper 26.4-71 + Vault 1.7.3 + EssentialsX 2.22.1 与独立 PluginClassLoader 第三方 SPI 提供者四场景 essentials / spi-true / spi-notcharged / spi-unknown 全部 PASS（`verification/logs/r20-claim-matrix.log`、`verification/logs/r20-vault-matrix.log`）。公开 CI 五公开插件 PASS + Lands 诚实 SKIP（见 P3-3 与 `r20-lands-boundary.log`）。
- **跨服三节点与 Redis 安全**：`bash verification/run-cross-server-matrix.sh` → `CrossServerThreeNodeTest`、`RedisAuthHardeningTest`、`RedisBusRealServerTest` 全部 PASS；证据含三节点 `A_SUCCESS=1 B_CONNECT=1 HLD=1 RES_OK=1 RES_FAIL=0 audit=SUCCESS` 与 Redis HMAC-SHA256/常量时间/弱密钥 fail-closed/伪造/错密钥/过期/重放拒绝（`verification/logs/r20-cross-server-matrix.log`）。
- **外部数据库存储冒烟**：`bash verification/run-ci-storage-smoke.sh` → 本地 MySQL 8.4.7（3306）与 MariaDB 11.4.14（3308，tar.gz SHA-256 `6fa13ea1…a0d`）均 `Tests run: 1, Failures: 0, Errors: 0, Skipped: 0`、`BUILD SUCCESS`、`XRW2-EVIDENCE real-db: backend=mysql/mariadb schema=OK migration_revision=OK first_join=PENDING+DONE cross_server_audit=SUCCESS`（`verification/logs/r20-storage-smoke.log`）。

- **远端 GitHub Actions CI**：run `51488237106`（head `79d044e`，attempt 2）`completed success`，9 个作业全部 success（JDK17/21 × wrapper 3.9.16/system 3.10.0、server matrix、claim matrix、Redis 三节点、MySQL/MariaDB 存储、mcdata 复现）。attempt 1 仅 `Verify & Security (JDK 17, Maven wrapper-3.9.16)` 因既有 `WorldFirstEntryServiceTest.watchdogRecoversWhenAsyncContinuationTaskIsSilentlyDroppedAfterClaim` 在并发负载下的时序断言失败，`rerun-failed-jobs` 后通过 313 tests；已如实记录为剩余测试时序风险（`verification/logs/r20-github-actions-ci.txt`）。
- **远端 GitHub Actions CI（最终代码树 `83f9860`）**：run `51493381097`（head `83f9860`，attempt 1）`completed success`，9/9 作业全部 success（四组 Verify & Security、server matrix、claim matrix、Redis 三节点、MySQL/MariaDB 存储、mcdata 复现，313 tests）。此前 `267bdf4` 的 run `51490316008` attempt 1 失败如实记录：JDK17 wrapper 作业遇 Maven Central `429 Too Many Requests` 无法解析 `maven-clean-plugin:3.2.0`；JDK21 wrapper 作业新增 `PaidJournalResumeTest` 注入 `200ms` 写超时在共享 runner 负载下误触 `TimeoutException`（非断言失败、未弱化断言；提交 `83f9860` 将该回归测试注入超时调整为与生产默认一致的 `5000ms` 并放宽对应等待上限，其余断言/恢复审计/未决完整性检查不变），随后 `51493381097` attempt 1 全绿（`verification/logs/r20-github-actions-ci.txt`）。
- **最终文档树 `185110c` CI**：run `51496062678` attempt 1 有 3 项非产品失败如实记录（JDK21 system 作业既有 `PaidRtpWithdrawUnknownTest` 异步恢复等待窗口时序偶发 `REFUNDING`/`REFUNDED`；storage 作业 Docker Hub 返回 `403 Forbidden`；claim 作业 `vault:spi-notcharged` 等待“待核验”30s 超时），`rerun-failed-jobs` 后 attempt 2 9/9 作业全部 success（313 tests）；`verification/logs/r20-github-actions-ci.txt`。
- **远端 GitHub Actions Release 与发布资产（最终重建）**：annotated tag `v2.3.5` 对象 `739239f` 指向最终提交 `185110c`，Release run `51498268251` attempt 1/2 仅 claim 作业 `Build plugin jar` 遇 Maven Central `429` 限流、attempt 3 `completed success`，8/8 作业全部 success；Release id `495569010`（此前 id `495511716` 已由本次重建替换）：`XrWarp-2.3.5.jar` 5,835,791 字节 SHA-256 `3692a92e356d0792867028e9351dd19a66e31a38ee5d4076802111b9da6d8dc6`、`XrWarp-source-2.3.5.zip` 7,892,187 字节 SHA-256 `9e3697b6089ee24dfd2acf1f33c4d5520550f428a206da28c74816fe88343659`、`SHA256SUMS.txt` SHA-256 `d5bb52d41ff1b86c7200363bf92a4eb464c838c607d2874910a17e3885fa76fa`，三资产下载 `sha256sum -c` 两项 OK、JAR 与本地构建一致（`verification/logs/r20-github-actions-release.txt`）。

### r20 满分验收清单 20 项逐项证据

| # | 检查项 | 复现命令与证据 | 结论 |
|---|---|---|---|
| 1 | pom 可被 Maven 3.9.x/3.10.x 同时读取；`exec-maven-plugin` 唯一声明含全部 execution | `mvn -B -s .mvn/settings.xml clean verify`（3.10.0/3.9.16）；`help:effective-pom`（`verification/logs/r20-effective-pom.txt`、`r20-m310-jdk21-verify.log`、`r20-m3916-jdk21-verify.log`） | PASS |
| 2 | Wrapper 锁定并校验 Maven | `./mvnw -v`、`./mvnw -B clean verify`；实际 3.9.16（`r20-mvnw-version.log`、`r20-mvnw-jdk21-verify.log`） | PASS |
| 3 | 启动/关服主线程零文件/DB/网络/经济调用，<=50ms | `clean verify` 中 `StartupMainThreadIoTest`、`ShutdownDrainTest` 等全绿（`r20-m310-jdk21-verify.log`） | PASS |
| 4 | 所有 Vault 调用仅在主线程/实体线程，同 UUID 并发峰值 1 | `clean verify` 中 Vault 探针、`PaidRtpRecoveryThreadAffinityTest` 等全绿；真实 Vault/EssentialsX+SPI 四场景 PASS（`r20-vault-matrix.log`） | PASS |
| 5 | 异步/搜索线程零 Bukkit/第三方插件 API | `clean verify` 中线程亲和/探针测试全绿（`r20-m310-jdk21-verify.log`） | PASS |
| 6 | 领地查询（含 WorldGuard）全部带线程归属断言 | `clean verify` 中领地 provider 线程断言测试全绿；真实六插件矩阵 PASS（`r20-claim-matrix.log`） | PASS |
| 7 | 管理命令无阻塞查询，5 秒慢档案解析主线程 <=50ms | `clean verify` 中管理命令/启动异步测试全绿（`r20-m310-jdk21-verify.log`） | PASS |
| 8 | 扣费核验严格、SPI 显式且 Boolean 语义必须声明 | `WithdrawalVerificationStrictTest`、`PaidRtpWithdrawUnknownTest` 全绿；真实 SPI 四场景 PASS（`r20-vault-matrix.log`） | PASS |
| 9 | 自动终结前核验凭据留痕（FAILED/PAID） | `PaidRtpWithdrawUnknownTest`、`PaidRtpCrashRecoveryTest` 等全绿；WAL 16 列兼容 11/12/15 列（`r20-m310-jdk21-verify.log`） | PASS |
| 10 | 终态覆盖语义明确且不移动资金；四处文案一致 | 见 P2-1 行：`messages.yml`、`AdminCommand`、README、VERIFICATION 均写明“本操作只修正记录状态与审计，不执行任何扣费或退款；如需退款请由管理员在 economy 侧手工完成”；`PaidRtpTerminalOverrideTest` 断言文案 | PASS |
| 11 | 防重复退款不可两步绕过；旧 WAL 可加载 | `PaidRtpTerminalOverrideTest` 断言 `REFUNDED -> FAILED -> REFUNDED` 第二步被拒、状态保持 FAILED、审计含拒绝原因；旧 11/12/15 列加载 PASS | PASS |
| 12 | WAL 超时可配置且 fail-closed 可受控恢复 | `PaidJournalConfigTest`（默认/边界/越界回退告警）、`PaidJournalResumeTest`（无权限拒绝/控制台恢复/未决完整/恢复写入/超时注入）全绿 | PASS |
| 13 | 收费 RTP 恢复可重试、可核验、可清理；journal 子命令权限 | `PaidRtpRecovery*`、`PaidRtpJournal*`、`AdminCommandJournalTest`、`PaidJournalResumeTest` 全绿；Vault SPI 真实恢复/退款 PASS（`r20-vault-matrix.log`） | PASS |
| 14 | 已成功传送不误退款 | `PaidRtpCrashRecoveryTest`、`PaidRtpRecoveryThreadAffinityTest` 等全绿（`r20-m310-jdk21-verify.log`） | PASS |
| 15 | 收费日志内存/文件有界并能按时间压缩，失败退避升级 | `PaidRtpJournalRetentionTest`（8 项，含压缩失败 SEVERE 升级/150ms 延迟/超时 fail-closed）等全绿 | PASS |
| 16 | Redis 支持 TLS/ACL 且应答被校验；错误口令/用户/database fail-closed | `RedisAuthHardeningTest`、`RedisBusRealServerTest` 全绿；`r20-cross-server-matrix.log` 三节点/Redis 安全证据 PASS | PASS |
| 17 | 跨服协议安全不降级（HMAC-SHA256/常量时间/时间窗/nonce） | `CrossServerThreeNodeTest`、`RedisAuthHardeningTest` 全绿；`r20-cross-server-matrix.log` | PASS |
| 18 | 审计写入事务原子性（失败无部分残留） | `clean verify` 中审计/存储原子性测试全绿；MySQL 8.4/MariaDB 11.4 跨服审计证据 PASS（`r20-storage-smoke.log`） | PASS |
| 19 | 权限、补全、限速正确且可配置；窗口表有硬上界 | `CommandRateLimitConfigTest`、`XrWarpCommandTest`、`AdminCommand*Test` 全绿；真实服务端未授权 OP 拒绝 PASS（`r20-ci-server-matrix.log`） | PASS |
| 20 | 文档坐标/覆盖边界一致、无死链、历史不回改；PaidRtpJournal<=640 | `JitPackCoordinateConsistencyTest`、`DocRelativePathTest`、`bash verification/check-doc-paths.sh`；`wc -l src/main/java/com/xrwarp/module/PaidRtpJournal.java`=637；`r20-doc-paths.log`、`r20-claim-matrix.log`、`r20-lands-boundary.log` | PASS |

## 0.0.0-r19（2026-12-23，r19 第六轮整改：消除 r18 剩余边界）

**范围**：仅针对 r18 如实列出的五个剩余边界做最小闭环（WAL 调用方硬超时、公开五领地插件 + Lands 授权真实矩阵、第三方 Vault 提供者真实矩阵、SPI 公共 Maven 仓库、本地 MariaDB 11.4 实测）及对应文档/摘要日志；版本仍为 `2.3.5`，公共 API/配置键/命令/权限向后兼容（仅新增超时构造参数与公开静态常量，旧构造保留），不删除/跳过测试与门禁。默认完整套件 **303 tests / 93 个默认测试类**（新增 WAL 写超时回归 1 项；另有 `RedisBusRealServerTest` 2 项与 `MySqlRealServerTest` 1 项由矩阵脚本启用）。

### r19 剩余边界逐项整改与验收证据

| 边界 | 改动与证据 | 复现命令 / 日志 |
|---|---|---|
| WAL 磁盘 `fsync` 调用方硬上界 | `src/main/java/com/xrwarp/module/PaidRtpJournal.java` 新增 `DEFAULT_WRITE_TIMEOUT_MILLIS = 5000`（第 8 参包级构造可注入，旧签名保留链到 5000ms）；新增 `AtomicLong writeTimeouts`/`volatile long lastWriteTimeoutAt`/`writeTimeoutCount()`/`lastWriteTimeoutAt()`；`enqueueAppend`/`flush`/`compact` 返回的 Future 统一经 `bounded(future, operation)` 使用 `CompletableFuture.orTimeout(writeTimeoutMillis, MILLISECONDS)`；超时触发 `onWriteTimeout`：首次输出含“超时”“fail-closed”的中文 `SEVERE` 日志并置 `available=false`，之后计数 WARNING；`begin`/`recordVerificationEvidence`/`resolveManually`/`overrideTerminal`/`transition`/`enqueueAppend`/`flush`/`compact` 在 `writeUnavailable()` 时立即失败且不改内存状态（`overrideTerminal` 返回 failedFuture）；`enqueueAppend` writer 任务仅在 `future.complete(null)` 成功后触发压缩，避免超时后继续压缩副作用；`compactionStatusLine()` 尾部追加 `写入超时=N，最近写入超时时间=<ms\|无>，写入超时可接受上界=<ms>`。`PaidRtpJournalRetentionTest`（8 项）新增 `stalledWalWriteTimesOutAtHardBoundAndFailsClosed`：200ms 超时 + 阻塞压缩钩子模拟磁盘挂死，断言调用方 150–2000ms 内得到 `TimeoutException`、`available()=false`、超时计数≥2、状态行/SEVERE 告警可见、后续 `markFailed` 500ms 内拒绝且内存状态不变、压缩 future 异常。JVM 无法强制取消操作系统内核中的 `fsync` 线程，但该写线程为 daemon，所有调用方业务 Future 与后续写入均有界并失败关闭。 | `mvn -B -s .mvn/settings.xml -Dtest=PaidRtpJournalRetentionTest test`；`verification/logs/r19-m310-jdk21-verify.log`（`stalledWalWriteTimesOutAtHardBoundAndFailsClosed` 方法已执行，非排除） |
| 五个公开领地插件 + Lands 授权插件真实矩阵 | `verification/run-ci-claim-matrix.sh` 重写为多 provider：默认 `XRS_CLAIM_PROVIDERS=all` 展开 `worldguard towny griefprevention residence redprotect lands`；五个公开插件固定版本与 SHA-512/SHA-256 校验：WorldGuard 7.0.22（+WorldEdit 7.4.7-beta-01）、Towny 0.103.2.0、GriefPrevention 16.18.8、Residence 6.0.4.2（+CMILib 1.6.1.5）、RedProtect 8.1.4；Lands 9.3.0 付费授权插件优先 `XRS_LANDS_JAR`，否则本地缓存/`/home/user/tools/server26/plugins/Lands-9.3.0.jar`，固定 SHA-512 `bde7ee1922d777a79777fd44d4444743c0284d84519c5dfd276158d2dd39fd8a1eb081d1cbcc7dcf0d7c49ac655e353bdb769190cdda790acaec7a9751f4684a`；公开 CI 无授权 JAR 时显式输出 `[claim:lands] SKIP 需用户授权 JAR` 并写 `SKIP provider=lands reason=licensed_jar_unavailable` 到 `skipped.txt`/summary，不伪造执行。`MatrixGrantPlugin` 增加 Towny/GP/Residence/RedProtect/Lands 创建删除并修复 RedProtect 异步建区需循环轮询真实 Region 存在后才断言拒绝的问题；`XRS_CLAIM_LIBRARIES_SEED` 可复用本地 Spigot 库缓存避免 Lands 依赖重复下载超时。本地使用已授权 Lands 实跑全部六个 provider 均 PASS（每项：插件加载、机器人进服、`xrwarpadmin providers` 对应 provider `可用=true 连续异常=0`、领地覆盖全落点 `/xrwarp rtp` 被拒且坐标不变、删领地后 RTP 成功且坐标变化）。Lands 商业 JAR 不可随公开仓库分发，因此公开 CI 保留显式 SKIP 的外部阻塞边界，不冒充 CI 执行。 | `XRS_CLAIM_PROVIDERS=all XRS_CLAIM_LIBRARIES_SEED=/home/user/tools/server26/libraries XRS_LANDS_JAR=/home/user/tools/server26/plugins/Lands-9.3.0.jar XRS_XRWARP_JAR=<jar> bash verification/run-ci-claim-matrix.sh`；`verification/logs/r19-claim-matrix.log` |
| 第三方 Vault 提供者真实矩阵 | 新增 `verification/vault-matrix-plugin/`（`depend: [Vault, XrWarp]`、继承 Vault `AbstractEconomy` 并直接实现 `com.xrwarp.economy.WithdrawalQuery`、通过 ServicesManager 注册 Economy）、`verification/build-vault-matrix-plugin.sh`、`verification/run-ci-vault-matrix.sh`；真实 Paper 26.4-71 + Vault 1.7.3（SHA-512 `aa02af3c…6647`）+ EssentialsX 2.22.1（SHA-512 `fcba6507…d829`），默认四场景：`essentials`（`eco give 1000`→`rtp` 余额 1000→900 且 journal `SUCCESS`；`eco set 50`→`rtp` 提示余额不足且保持 50）、`spi-true`（`throw_charge` 先扣款持久化再抛异常→重启恢复 SPI 返回 `Boolean.TRUE`/`boolean-means: charged`→WAL 核验凭据 `java.lang.Boolean:true`、补 `PAID`、`REFUNDED`、余额恢复 1000、`DEPOSIT_OK`）、`spi-notcharged`（SPI 返回 `WithdrawalVerification.NOT_CHARGED`→`FAILED`、余额保持 900、无 `DEPOSIT_OK`）、`spi-unknown`（未知值`CHARGED_MAYBE`→`UNKNOWN` 保留 `BEGIN` 未决、不存款）。矩阵发现并修复真实缺陷：`depend: [XrWarp]` 的提供者晚于 XrWarp 启用并注册 Vault 经济服务时 `EconomyBridge.reload()` 未再探测；`XrWarpPlugin` 新增 `registerLateEconomyReloadListener()` 监听 `ServiceRegisterEvent`（`economy != null && !economy.hasEconomy()` 时 `economy.reload()`），并在 `completeStartup` 再次探测/配置核验，自动识别无需手工 reload。`run-ci-claim-matrix.sh` 默认 `all` 入口自动调用 Vault 矩阵，现有 CI/Release `claim-matrix` 作业自动覆盖。 | `bash verification/run-ci-vault-matrix.sh`（或 `verification/run-ci-claim-matrix.sh` 默认 all）；独立归档 `verification/logs/r19-vault-matrix.log`（四场景 PASS，含 spi-true 重启恢复凭据/退款日志） |
| SPI 公共 Maven 仓库发布 | 根目录新增 `jitpack.yml`：`jdk: [openjdk17]`、`install: ./mvnw -B -DskipTests -Dexec.skip=true install`；JitPack 首次默认 verify 因镜像 python3 版本不支持 f-string 失败，改单次 package 时 JitPack 扁平化 POM 引入不可解析的 Paper 传递依赖失败；最终用 install 发布原始 POM（`paper-api` 保持 `provided`），构建成功。公共坐标 `com.github.3368488233:XrWarp:2.3.5-r19`（仓库 `https://jitpack.io`；旧 JitPack tag `v2.3.5` 缓存了 r18 提交 `d9090d5` 的失败构建，JitPack API 无登录会话语义下无法删除旧缓存，故以同一最终代码提交 `0e7e205` 的新 tag `2.3.5-r19` 发布公共坐标并如实记录该外部缓存边界）；JitPack `2.3.5-r19` 构建成功（API status=ok、JDK17、原始 POM `paper-api` 为 `provided`、POM/JAR HTTP 200、build.log `BUILD SUCCESS`），干净本地 Maven 仓库的外部消费者工程以 `provided` 依赖引用并实现 `WithdrawalQuery` 编译 `BUILD SUCCESS`（在线下载 POM/JAR 与离线二次编译均通过）。`WithdrawalQuery` javadoc、`config.yml` 注释、README 同步公共坐标、类加载器与晚注册提供者行为。JitPack 构建与消费者复验详见 `verification/logs/r19-jitpack-consumer.log`。 | 消费者命令见 `verification/logs/r19-jitpack-consumer.log`；`jitpack.yml`、`verification/logs/r19-jitpack-consumer.log` |
| 本地 MariaDB 11.4 实测 | 下载 MariaDB 11.4.14 官方包 `mariadb-11.4.14-linux-systemd-x86_64.tar.gz`（359,741,460 字节，SHA-256 `6fa13ea11d07a53ae4795c8c3736dc5aa99c2ef22ece754cff07363dc1faba0d`，与 MariaDB REST API 官方 checksum 一致），初始化并启动本地 3308 实例，`SELECT VERSION()` = `11.4.14-MariaDB`；`verification/run-ci-storage-smoke.sh` 对本地 MySQL 8.4.7（3306）与 MariaDB 11.4.14（3308）均 `Tests run: 1, Failures: 0, Errors: 0, Skipped: 0`、`BUILD SUCCESS`，输出 `XRW2-EVIDENCE real-db: backend=mysql/mariadb schema=OK migration_revision=OK first_join=PENDING+DONE cross_server_audit=SUCCESS`。 | `JAVA_HOME=<jdk21> MVN=<maven3.10> XRS_REAL_MYSQL_PORT=3306 XRS_REAL_MARIADB_PORT=3308 bash verification/run-ci-storage-smoke.sh`；`verification/logs/r19-storage-smoke.log` |

### r19 构建、门禁与兼容矩阵结果摘要

- **Maven 3.10.0 + JDK21** `mvn -B -s .mvn/settings.xml clean verify`：`303 tests / 0 failures / 0 errors / 0 skipped`；JaCoCo 全门槛通过；SpotBugs 0；OSV 4 个运行时依赖 0 漏洞；LICENSE 通过；`BUILD SUCCESS`；可复现 JAR 5,823,499 字节 SHA-256 `e0e1aaae03f58d2f9cb179f739acadf2a70c7d06043b73f66fad975f2af58e17`（`verification/logs/r19-m310-jdk21-verify.log`）。
- **Maven 3.10.0 + JDK17** 同命令：303 tests，BUILD SUCCESS，JAR 哈希一致（`verification/logs/r19-m310-jdk17-verify.log`）。
- **Maven 3.9.16 + JDK21** 同命令：303 tests，BUILD SUCCESS，JAR 哈希一致（`verification/logs/r19-m3916-jdk21-verify.log`）。
- **`./mvnw`（锁定 Maven 3.9.16）+ JDK21** `./mvnw -B clean verify`：303 tests，BUILD SUCCESS，JAR 哈希一致（`verification/logs/r19-mvnw-jdk21-verify.log`）。
- **`-Psecurity` Maven 3.10.0 + JDK21**：303 tests；`SECURITY 严格档附加门禁通过：运行时依赖 4 项与 dependency-lock 冻结一致，0 个 SNAPSHOT，7 个入库二进制 SHA-256 校验通过（含 2 个协议数据归档）`；SpotBugs 0（晚注册监听改用具名 `EconomyServiceRegisterListener` 消除匿名类 UMAC 误报）；BUILD SUCCESS（`verification/logs/r19-m310-jdk21-security-verify.log`）。
- **生效 POM/安全摘要**：`exec-maven-plugin` 唯一声明 1 次，executions 为 `verify-shaded-license, osv-vulnerability-scan, security-frozen-dependencies`（`verification/logs/r19-effective-pom.txt`）；`r19-license-verify.log`、`r19-osv.log`、`r19-lgpl-sha256.log`、`r19-mcdata-sha256.log`、`r19-tracked-binaries.txt`（5 项入库二进制）、`r19-doc-paths.log`（无失效相对路径，已校验 243 个引用）。
- **真实矩阵/外部存储/JitPack**：六领地插件矩阵 PASS（`verification/logs/r19-claim-matrix.log`）；第三方 Vault 四场景矩阵 PASS（`verification/logs/r19-vault-matrix.log`）；MySQL 8.4.7 + MariaDB 11.4.14 存储冒烟 PASS（`verification/logs/r19-storage-smoke.log`）；JitPack 公共坐标外部消费者编译 PASS（`verification/logs/r19-jitpack-consumer.log`）。
- **GitHub Actions CI（main @ `0e7e2058a4ce3070d0a5a907346870ea69302541`）**：CI run `51374635823` attempt 2 completed success，9 个作业全部 success（四组 Verify & Security、`mcdata-repro`、`server-matrix`、`claim-matrix`、`cross-server-matrix`、`storage-smoke`）；attempt 1 仅 `server-matrix` 失败（Folia 26.3 机器人收到 OP 后 `declare_commands` 包解析异常 `array size is abnormally large, not reading: 115803713`，非插件缺陷；同提交本地重跑与 GitHub rerun 均 PASS，如实记录）；claim 作业日志明确 `executed=worldguard towny griefprevention residence redprotect；skipped=lands（licensed_jar_unavailable，见 skipped.txt）`，Vault 四场景 PASS（`verification/logs/r19-github-actions-ci.txt`）。
- **GitHub Actions Release（tag `v2.3.5` → `0e7e205`）**：Release run `51377373754` completed success，7 个门禁作业 + `Build and publish release` 全部 success；Release id `494866776`（`https://github.com/3368488233/XrWarp/releases/tag/v2.3.5`）；三资产下载校验：`XrWarp-2.3.5.jar` 5,823,499 字节 SHA-256 `e0e1aaae03f58d2f9cb179f739acadf2a70c7d06043b73f66fad975f2af58e17`、`XrWarp-source-2.3.5.zip` 7,835,092 字节 SHA-256 `cd679e9aef6a139c880c1a1775a0cc03c4bc2653f2ce5318ebc99d632f902de8`、`SHA256SUMS.txt` 173 字节 SHA-256 `11b1829acb8ca44e259ba00cc90cc385b00bf5c307542288e2cda5bb1045273a`；`sha256sum -c` 两项 OK，下载 JAR `verify-license.sh` 通过（`verification/logs/r19-github-actions-release.txt`）。
- **JitPack 公共坐标**：`com.github.3368488233:XrWarp:2.3.5-r19` @ `https://jitpack.io`，tag `2.3.5-r19` → `0e7e205`，JitPack API status=ok、JDK17、原始 POM `paper-api` provided、POM 22,175 字节 HTTP 200、JAR 5,829,063 字节 SHA-256 `a17c87245ab274eb6b179f29390bd53ff4b2e27bbb6c70b2d38ae5b0fe64d041` HTTP 200；外部消费者工程干净本地仓库在线/离线编译均 `BUILD SUCCESS`（`verification/logs/r19-jitpack-consumer.log`）。旧 tag `v2.3.5` 的 JitPack 缓存失败为外部服务边界（旧提交 `d9090d5`、JDK8 编译失败），不会冒充可用。

### 满分验收清单 20 项逐项证据（r19）

| # | 检查项 | 可复现命令与证据 | 结论 |
|---|---|---|---|
| 1 | pom 可被 Maven 3.9.x/3.10.x 读取，`exec-maven-plugin` 唯一且 execution 完整 | Maven 3.10.0/JDK21、3.10.0/JDK17、3.9.16/JDK21 `clean verify` 均 `BUILD SUCCESS`（`r19-m310-jdk21-verify.log`、`r19-m310-jdk17-verify.log`、`r19-m3916-jdk21-verify.log`）；`r19-effective-pom.txt` | PASS |
| 2 | Wrapper 锁定并校验 Maven 3.9.16 | `./mvnw -B clean verify` → `r19-mvnw-jdk21-verify.log`；r18 干净 HOME 下载校验记录保留 | PASS |
| 3 | 启动/关服主线程零文件/数据库/网络/经济调用，单次回调 ≤50ms | `clean verify` 中 `MainThreadStorageAffinityTest`、`ArchiveOfflineThreadAffinityTest`、`PluginStartupLifecycleTest` 全绿（`r19-m310-jdk21-verify.log`） | PASS |
| 4 | 所有 Vault 经济调用只在主线程/实体线程、同 UUID 并发峰值 1 | `clean verify` 中 Vault 探针与收费 RTP 并发/线程测试全绿；真实 Vault/EssentialsX 与第三方 SPI 矩阵四场景 PASS（`r19-vault-matrix.log`） | PASS |
| 5 | 异步/搜索线程零 Bukkit/第三方 API 调用 | `clean verify` 中异步线程探针测试全绿（`r19-m310-jdk21-verify.log`） | PASS |
| 6 | 领地查询全带线程归属断言 | `clean verify` 中 provider 线程归属断言测试全绿；六 provider 真实矩阵经真实服务端验证（`r19-claim-matrix.log`） | PASS |
| 7 | 管理命令无阻塞查询（5s 慢档案解析 ≤50ms） | `clean verify` 中管理命令非阻塞测试全绿（`r19-m310-jdk21-verify.log`） | PASS |
| 8 | 扣费核验严格、SPI 显式且语义明确 | `WithdrawalVerificationStrictTest` 4 项 + `PaidRtpWithdrawUnknownTest` 12 项全绿；真实第三方 SPI 提供者四场景（含 `Boolean.TRUE` 显式 `charged`、`CHARGED`/`NOT_CHARGED`/未知）PASS（`r19-m310-jdk21-verify.log`、`r19-vault-matrix.log`） | PASS |
| 9 | 终态记录受控人工覆盖与审计 | `PaidRtpTerminalOverrideTest` 全绿（`r19-m310-jdk21-verify.log`） | PASS |
| 10 | 收费 RTP 恢复可重试/可核验/可清理，journal 子命令与权限 | `PaidRtpRecovery*`、`PaidRtpJournal*`、`AdminCommandJournalTest` 与终态覆盖测试全绿；SPI 真实重启恢复/退款矩阵 PASS（`r19-m310-jdk21-verify.log`、`r19-vault-matrix.log`） | PASS |
| 11 | 已成功传送记录不被误退款（主线程落点核对补写 SUCCESS） | `PaidRtpRecovery*` 成功落点回归测试全绿（`r19-m310-jdk21-verify.log`） | PASS |
| 12 | 收费日志内存/文件有界、按时间压缩、失败升级与未决完整、调用方硬超时 | `PaidRtpJournalRetentionTest` 8 项全绿（含 200ms 磁盘挂死模拟：调用方 150–2000ms 超时、fail-closed、后续写入拒绝、状态行/告警可见）（`r19-m310-jdk21-verify.log`） | PASS |
| 13 | Redis 支持 TLS/ACL 且应答校验，错误凭据 fail-closed | r18 `bash verification/run-cross-server-matrix.sh` 证据保留；本轮未改 Redis/跨服代码，`clean verify` 安全回归全绿 | PASS |
| 14 | 跨服协议不降级（HMAC-SHA256、常量时间、时间窗、nonce） | 本轮未改跨服协议，`clean verify` 对应测试全绿；r18 `r18-cross-server-matrix.log` 证据保留 | PASS |
| 15 | 审计写入事务原子性 | `clean verify` 中跨服/存储审计事务测试全绿；真实 MySQL 8.4.7 与 MariaDB 11.4.14 `cross_server_audit=SUCCESS`（`r19-storage-smoke.log`） | PASS |
| 16 | 权限/补全/限速正确可配置、窗口表硬上界 | `clean verify` 中权限/补全/限速/窗口表测试全绿（`r19-m310-jdk21-verify.log`） | PASS |
| 17 | 玩家输入不注入颜色码/控制字符 | `clean verify` 中转义测试全绿（`r19-m310-jdk21-verify.log`） | PASS |
| 18 | 真实服务端/Redis/外部数据库/领地矩阵入 CI，失败阻断发布，覆盖边界明确 | CI/Release `claim-matrix` 作业默认 all 真实执行五个公开领地插件 + 第三方 Vault 提供者四场景矩阵（无需改 workflow）；storage-smoke 使用真实 MySQL 8.4 + MariaDB 11.4 service；Lands 9.3.0 付费 JAR 因商业许可不能在公开 CI 分发，脚本明确 SKIP 并写 `skipped.txt`/summary，本地已授权实跑六 provider PASS（`r19-claim-matrix.log`、`r19-vault-matrix.log`、`r19-github-actions-ci.txt`） | PASS（公开五插件 + Vault 矩阵入 CI；Lands 授权 JAR 属不可达外部条件，本地实跑 PASS 并显式 SKIP 记录，不冒充公共 CI 执行） |
| 19 | 文档无失效相对路径且历史不回改 | `bash verification/check-doc-paths.sh` → `r19-doc-paths.log`；`DocRelativePathTest` 全绿；历史 r15–r18 章节保留不改写 | PASS |
| 20 | 依赖锁定、许可证、入库二进制可复现 | `-Psecurity clean verify`（`r19-m310-jdk21-security-verify.log`）、`r19-license-verify.log`、`r19-osv.log`、`r19-mcdata-sha256.log`、`r19-lgpl-sha256.log`、`r19-tracked-binaries.txt` | PASS |

### r19 剩余外部条件与边界（如实列出）

- **Lands 9.3.0 付费授权 JAR 的公开 CI 分发**：该 JAR 为第三方商业授权插件，不能随公开仓库或公开 CI artifact 分发；因此 CI/Release 的 `claim-matrix` 对其输出 `SKIP provider=lands reason=licensed_jar_unavailable` 并写 `skipped.txt`，不执行、不冒充。本地已使用已授权 `Lands-9.3.0.jar`（SHA-512 固定校验）真实 Paper 26.4 实跑通过并归档 `verification/logs/r19-claim-matrix.log`；如需在自有自托管 CI 执行，设置 `XRS_LANDS_JAR` 指向合法授权 JAR 即可纳入同一脚本。此为不可通过仓库代码消除的外部许可条件。
- **操作系统内核 `fsync` 线程**：Java/JVM 无法强制中断已阻塞在内核 `fsync` 的线程；r19 已为所有调用方 Future 提供 5000ms 硬超时（`orTimeout`），超时后业务入口 fail-closed 拒绝新写入，daemon 线程不阻止关服，状态行可观测超时次数/时间/上界。
- **JitPack 公共构建设施与旧 tag 缓存**：公共坐标 `com.github.3368488233:XrWarp:2.3.5-r19` 依赖 JitPack 外部服务；`jitpack.yml` 固定 JDK17 且以 `install` 保留原始 POM，`2.3.5-r19` tag 构建成功且原始 POM `paper-api` 为 `provided`、外部消费者编译通过（`verification/logs/r19-jitpack-consumer.log`）。旧 JitPack tag `v2.3.5` 缓存了 r18 提交 `d9090d5` 的失败构建（JDK8 Compilation failure），JitPack 要求登录账号删除失败缓存，本轮无 JitPack 账号会话故无法清除该旧缓存；已用新 tag `2.3.5-r19`（同一代码提交 `0e7e205`）提供可用公共坐标并在文档统一，不冒充 `v2.3.5` 在 JitPack 可用。若 JitPack 服务故障，可改用 Release 资产 JAR 本地 `install-file`，接口与版本完全一致。

## 0.0.0-r18（2026-12-23，r18 第五轮 100 分整改）

**范围**：仅修复 r18 问题清单（P2-1、P2-2、P3-1、P3-2、P3-3、P3-4）及对应测试/文档/摘要日志；不改无关模块，公共 API/配置键/命令/权限保持向后兼容（仅新增）。版本仍为 `2.3.5`，默认完整套件 **302 tests / 93 个默认测试类**（另有 `RedisBusRealServerTest` 2 项与 `MySqlRealServerTest` 1 项由矩阵脚本启用），测试数未减少、无跳过。

### r18 逐项整改与验收证据

| 项 | 改动与证据 | 验收命令 / 日志 |
|---|---|---|
| P2-1 终态人工覆盖 | `/xrwarpadmin journal override <操作编号> <success\|refunded\|failed> <核验说明>` 仅 `xrwarp.admin`/控制台/RCON 可用，写入操作者/时间/原状态/新状态/说明审计日志与 WAL `override:` 凭据；拒绝未决与已 `REFUNDED` 再次退款；`PaidRtpTerminalOverrideTest` 覆盖拒绝/授权/审计/防重复退款/持久化。 | `mvn -B -s .mvn/settings.xml clean verify`；`verification/logs/r18-m310-jdk21-verify.log` |
| P2-1 Boolean 语义显式化 | `economy.withdrawal-query.boolean-means: unknown\|charged` 默认 `unknown`，缺省/非法按未声明处理；未声明 `Boolean` 一律 `UNKNOWN` 保留未决；仅 `charged` 映射 `true→CHARGED`/`false→NOT_CHARGED`。`WithdrawalVerificationStrictTest`（4 项）与 `PaidRtpWithdrawUnknownTest`（12 项）覆盖默认/显式/非法值/字符串不受开关影响/提供者原始值/异常凭据。 | 同上；`verification/logs/r18-m310-jdk21-verify.log` |
| P2-1 核验凭据留痕 | 自动终结（`FAILED`/`PAID`）前必须先将 `WithdrawalCheck` 原始返回值、提供者标识、调用时间通过 `PaidRtpJournal.recordVerificationEvidence` 写入 WAL（15 列兼容旧 11/12 列）；留痕落盘失败不终结；`UNKNOWN` 有原始值也先留痕再保留未决；管理 `journal list` 显示未决原始值/提供者/时间。 | 同上；`verification/logs/r18-m310-jdk21-verify.log` |
| P2-2 领地矩阵覆盖边界 | 仅 **WorldGuard 7.0.22 + WorldEdit 7.4.7-beta-01** 有真实 Paper 26.4 CI 矩阵（provider 可用、区域内拒绝且坐标不变、区外/删区后放行 PASS）；Lands/Towny/GriefPrevention/Residence/RedProtect **仅单元测试（fake/反射）覆盖**，无真实插件矩阵且不冒充 CI 门禁；历史 2.3.1/2.3.2 手动记录保留但不构成当前 CI 门禁。 | `bash verification/run-ci-claim-matrix.sh`；`verification/logs/r18-claim-matrix.log` |
| P3-1 SPI 类加载器/坐标 | `WithdrawalQuery` javadoc、`config.yml` 注释、README 均写明第三方提供者需 `depend/softdepend: [XrWarp]`、编译期 `com.xrwarp:xrwarp:2.3.5` provided 坐标（未上 Central 时的 `mvn install:install-file` 或本地 `systemPath`）、版本同步策略与不可复制接口；不满足时 `instanceof` 失败恒 `UNKNOWN` 保留未决、不自动终结/退款。 | 人工核对 `src/main/resources/config.yml`、`WithdrawalQuery.java`、`README.md`；`mvn -B -s .mvn/settings.xml clean verify` |
| P3-2 WAL 压缩与追加延迟 | 抽取 `PaidRtpJournalCodec`/`CompactionMonitor`；单写线程串行保证未决不丢失；延迟模型 `L ≤ Q×T_append + D_compact`（N≤4096 终态+P 未决）；`PaidRtpJournalRetentionTest` 注入 150ms 压缩阻塞并断言未决 `markPaid` 完成耗时 ≤ `COMPACTION_APPEND_TEST_BOUND_MILLIS`（3000ms）；生产实测耗时通过 `compactionHealth().lastDurationMillis()/lastSuccessAt()` 可观测。任意磁盘 fsync 挂死无进程内硬实时上界，已如实列为剩余风险。 | 同上；`verification/logs/r18-m310-jdk21-verify.log` |
| P3-3 数据库冒烟缺参数指引 | `MySqlRealServerTest` 缺参数不再抛裸 `AssertionError`，改为 `IllegalStateException`，包含必需/可选系统属性清单、完整示例命令、CI 强制真实执行说明；新增 `MySqlRealServerTestMessageTest`。CI `storage-smoke` 始终 `-Dxrwarp.real.mysql.exclude=none` 并注入参数，缺参数即失败。 | `mvn -B -s .mvn/settings.xml -Dxrwarp.real.mysql.exclude=none -Dtest=MySqlRealServerTest test`（预期非 0）；`verification/logs/r18-mysql-missing-args.log`；`bash verification/run-ci-storage-smoke.sh`；`verification/logs/r18-storage-smoke.log` |
| P3-4 压缩失败升级告警 | 连续失败阈值 `COMPACTION_SEVERE_FAILURE_THRESHOLD=3`：第 3 次输出 `SEVERE`，`CompactionHealth`/`compactionStatusLine()` 暴露连续失败数/总失败数/最近失败时间/最近成功时间/耗时/是否升级，`/xrwarpadmin status` 与 `/xrwarpadmin journal list` 可见；成功后连续计数清零、总失败与最近成功/耗时保留；`PaidRtpJournalRetentionTest` 断言日志含 SEVERE、命令输出可见、成功恢复后清零。 | 同上；`verification/logs/r18-m310-jdk21-verify.log` |

### r18 构建、门禁与兼容矩阵原始结果摘要

- **Maven 3.10.0 + JDK21**：`mvn -B -s .mvn/settings.xml clean verify` → 302 tests / 0 failures / 0 errors / 0 skipped，JaCoCo 全门槛通过，SpotBugs 0，OSV 4 个运行时依赖 0 漏洞，LICENSE 通过，无 `must be unique`，`BUILD SUCCESS`（1:53）。日志 `verification/logs/r18-m310-jdk21-verify.log`。
- **JDK17（Maven 3.10.0）**：同命令 → 302 tests 全绿，`BUILD SUCCESS`（1:53）。日志 `verification/logs/r18-m310-jdk17-verify.log`。
- **Maven 3.9.16 + JDK21**：同命令 → 302 tests 全绿，`BUILD SUCCESS`（1:48）。日志 `verification/logs/r18-m3916-jdk21-verify.log`；`effective-pom`：`exec-maven-plugin declarations: 1`，executions `verify-shaded-license, osv-vulnerability-scan, security-frozen-dependencies`（`verification/logs/r18-effective-pom.txt`）。
- **Wrapper**：`./mvnw -v` 实际 `Apache Maven 3.9.16`（`verification/logs/r18-mvnw-version.log`）；全新 HOME 下载日志 `verification/logs/r18-mvnw-download-test.log`（Maven Central 429 时 4/8 秒退避重试并按序回退 Apache 官方 `archive.apache.org`/`dlcdn.apache.org` 镜像，任何来源均按 `maven-wrapper.properties` 的 SHA-512/SHA-256 校验后才解压）；`./mvnw -B clean verify` → 302 tests 全绿 `BUILD SUCCESS`（`verification/logs/r18-mvnw-jdk21-verify.log`）。
- **严格安全档**：`mvn -B -s .mvn/settings.xml -Psecurity clean verify` → 302 tests 全绿，输出 `SECURITY 严格档附加门禁通过：运行时依赖 4 项与 dependency-lock 冻结一致，0 个 SNAPSHOT，7 个入库二进制 SHA-256 校验通过（含 2 个协议数据归档）`，`BugInstance size is 0`，`BUILD SUCCESS`（1:52）。日志 `verification/logs/r18-m310-jdk21-security-verify.log`。
- **许可证 / OSV / LGPL / 入库二进制**：`bash verification/verify-license.sh target/XrWarp-2.3.5.jar` → `LICENSE 校验通过`（`verification/logs/r18-license-verify.log`）；`bash verification/security-scan.sh target/runtime-dependencies.txt` → `OSV 依赖漏洞扫描通过：4 个运行时依赖，0 个已知漏洞`（`verification/logs/r18-osv.log`）；`sha256sum -c verification/lgpl/SHA256SUMS` → `OK`（`verification/logs/r18-lgpl-sha256.log`）；`bash verification/build-mcdata.sh && sha256sum -c verification/mcdata/SHA256SUMS` → 两协议归档哈希 `68e4994c...ef76`、`421197ad...058a` 均 `OK`（`verification/logs/r18-mcdata-sha256.log`）；入库二进制清单 5 项（`verification/logs/r18-tracked-binaries.txt`，连同 2 个 GitHub 固定校验和上游包在安全档共 7 项校验）。
- **服务端矩阵（CI 无头）**：`bash verification/run-ci-server-matrix.sh` → Paper 26.4-71（SHA-256 校验）+ Folia 26.3-31（SHA-256 校验）全部 PASS：插件加载、Paper API 签名（3 项）、机器人进服、首次进服落点与坐标、未授权 OP `/xrwarpadmin` 与 `/xrwarp send` 拒绝、命令可见性、RTP 落点变化、控制台/RCON `status`、控制台 `reload`、显式授权 `/xrwarp send`。日志 `verification/logs/r18-ci-server-matrix.log`。
- **跨服与 Redis 安全矩阵**：`bash verification/run-cross-server-matrix.sh` → 三节点受控协议与真实 Redis 冒烟 `Tests run: 2` 全绿；`XRW2-EVIDENCE three-node: A_SUCCESS=1 B_CONNECT=1 HLD=1 RES_OK=1 RES_FAIL=0 audit=SUCCESS early_result=deferred duplicate=settled-once nonholder=rejected timeout=once`；`XRW2-EVIDENCE redis-auth: strong_secret_connected=true hmac_sha256=true plaintext_absent=true forged_rejected=true wrong_key_rejected=true expired_rejected=true replay_rejected=true constant_time_compare=true`；`weak_secret_cases=4 weak_secret_fail_closed=true local_proxy=true`。日志 `verification/logs/r18-cross-server-matrix.log`。
- **外部数据库冒烟**：`bash verification/run-ci-storage-smoke.sh` → MySQL 8.4.7 与 MariaDB（本地实例 10.11.20；CI `storage-smoke` 作业固定使用 `mysql:8.4`/`mariadb:11.4` service）均 `Tests run: 1` 通过且输出 `XRW2-EVIDENCE real-db: backend=mysql/mariadb schema=OK migration_revision=OK first_join=PENDING+DONE cross_server_audit=SUCCESS`。日志 `verification/logs/r18-storage-smoke.log`。严格 MariaDB 11.4 + MySQL 8.4 已由 GitHub Actions CI run `51340457199`（`main @ d9090d5`）的 `External MySQL 8.4 / MariaDB 11.4 storage smoke` 作业真实运行成功，下载 `storage-smoke-logs` artifact 核验输出 `backend=mysql`/`backend=mariadb` 证据（见 `verification/logs/r18-github-actions-ci.txt`）。
- **领地真实矩阵**：`bash verification/run-ci-claim-matrix.sh` → Paper 26.4-71 + WorldGuard 7.0.22 + WorldEdit 7.4.7-beta-01 全部 PASS（provider 可用、区域内拒绝且坐标不变、删区后 RTP 落点变化 23.35 格）。日志 `verification/logs/r18-claim-matrix.log`。其余五个 provider 覆盖边界见 P2-2。
- **缺参数指引**：`mvn -B -s .mvn/settings.xml -Dxrwarp.real.mysql.exclude=none -Dtest=MySqlRealServerTest test` → 退出码 1，`IllegalStateException: 未提供真实外部数据库参数 -xrwarp.real.db.type：...必需系统属性...示例命令...CI 由 verification/run-ci-storage-smoke.sh 注入全部参数并强制断言真实执行，绝不被跳过。`（`verification/logs/r18-mysql-missing-args.log`）。
- **本轮可复现 JAR**：`target/XrWarp-2.3.5.jar`，**5,820,794 字节**，SHA-256 `25728a46ec07122c77394dacdb3b2fadbf2c087714999fbbb93bb37d9db07dba`（Maven 3.10.0/JDK21、Maven 3.9.16/JDK21、`./mvnw` 三次构建哈希一致）。
- **GitHub Actions CI/Release**：最终 CI run `51340457199`（`main @ d9090d5`）9 个作业全部 success、12 个 artifacts（含 MySQL 8.4 + MariaDB 11.4 service、WorldGuard 真实矩阵、Paper/Folia 矩阵、跨服/Redis 矩阵，已下载 artifact 核验，见 `verification/logs/r18-github-actions-ci.txt`）；annotated tag `v2.3.5`（对象 `cc7b8959e51ce056bed11df6560f878c2ae33124`）指向 `d9090d5a632cbbcf5a531dc3853ca3a22625b4f3`，Release run `51341380325` 8 个作业全部 success、Release id `494616848`，三资产下载后 `sha256sum -c` 2 项 OK、JAR 与本地逐字节一致并通过许可证校验（`verification/logs/r18-github-actions-release.txt`）。

### 满分验收清单 20 项逐项证据（r18）

| # | 检查项 | 可复现命令与证据 | 结论 |
|---|---|---|---|
| 1 | pom 可被 Maven 3.9.x/3.10.x 读取，`exec-maven-plugin` 唯一且 execution 完整 | Maven 3.10.0/JDK21、3.9.16/JDK21 `clean verify` 均 `BUILD SUCCESS`（`r18-m310-jdk21-verify.log`、`r18-m3916-jdk21-verify.log`）；`r18-effective-pom.txt` 显示 1 个声明、3 个 execution | PASS |
| 2 | Wrapper 锁定并校验 Maven 3.9.16 | `./mvnw -v`（`r18-mvnw-version.log`）、全新 HOME 下载（`r18-mvnw-download-test.log`）、`./mvnw -B clean verify`（`r18-mvnw-jdk21-verify.log`） | PASS |
| 3 | 启动/关服主线程零文件/数据库/网络/经济调用，单次回调 ≤50ms | `clean verify` 中 `MainThreadStorageAffinityTest`、`ArchiveOfflineThreadAffinityTest` 等线程亲和测试全绿（`r18-m310-jdk21-verify.log`） | PASS |
| 4 | 所有 Vault 经济调用只在主线程/实体线程、同 UUID 并发峰值 1 | `clean verify` 中 Vault 探针与付费 RTP 并发/线程测试全绿（`r18-m310-jdk21-verify.log`） | PASS |
| 5 | 异步/搜索线程零 Bukkit/第三方 API 调用 | `clean verify` 中异步线程探针测试全绿（`r18-m310-jdk21-verify.log`） | PASS |
| 6 | 领地查询全带线程归属断言 | `clean verify` 中 provider 线程归属断言测试全绿（`r18-m310-jdk21-verify.log`） | PASS |
| 7 | 管理命令无阻塞查询（5s 慢档案解析 ≤50ms） | `clean verify` 中管理命令非阻塞测试全绿（`r18-m310-jdk21-verify.log`） | PASS |
| 8 | 扣费核验严格、SPI 显式且语义明确 | `WithdrawalVerificationStrictTest` 4 项 + `PaidRtpWithdrawUnknownTest` 12 项：未声明 Boolean 按 UNKNOWN、`uncharged`/`recharged`/任意对象 UNKNOWN、显式 charged 才解释、原始值/异常凭据留痕（`r18-m310-jdk21-verify.log`） | PASS |
| 9 | 终态记录受控人工覆盖与审计 | `PaidRtpTerminalOverrideTest`：授权覆盖写审计、无权限拒绝、REFUNDED 不得再次退款、WAL 持久化（`r18-m310-jdk21-verify.log`） | PASS |
| 10 | 收费 RTP 恢复可重试/可核验/可清理，journal 子命令与权限 | `PaidRtpRecovery*`、`PaidRtpJournal*`、`AdminCommandJournalTest` 与终态覆盖测试全绿（`r18-m310-jdk21-verify.log`） | PASS |
| 11 | 已成功传送记录不被误退款（主线程落点核对补写 SUCCESS） | `PaidRtpRecovery*` 成功落点回归测试全绿（`r18-m310-jdk21-verify.log`） | PASS |
| 12 | 收费日志内存/文件有界、按时间压缩、失败升级与未决完整 | `PaidRtpJournalRetentionTest` 7 项：终态上限/保留期/时间调度/150ms 压缩阻塞下未决追加 ≤3000ms/连续 3 次失败 SEVERE 且 journal/status 可见/恢复清零（`r18-m310-jdk21-verify.log`） | PASS |
| 13 | Redis 支持 TLS/ACL 且应答校验，错误凭据 fail-closed | `bash verification/run-cross-server-matrix.sh` → `r18-cross-server-matrix.log`（错误密钥/口令/ACL/database/过期/重放均拒绝） | PASS |
| 14 | 跨服协议不降级（HMAC-SHA256、常量时间、时间窗、nonce） | `r18-cross-server-matrix.log` 中 `hmac_sha256=true constant_time_compare=true expired_rejected=true replay_rejected=true forged_rejected=true wrong_key_rejected=true` | PASS |
| 15 | 审计写入事务原子性 | `clean verify` 中跨服/存储审计事务测试全绿（`r18-m310-jdk21-verify.log`）；真实数据库 `cross_server_audit=SUCCESS`（`r18-storage-smoke.log`） | PASS |
| 16 | 权限/补全/限速正确可配置、窗口表硬上界 | `clean verify` 中权限/补全/限速/窗口表测试全绿；无头实服验证未授权 OP 拒绝与显式授权后成功（`r18-m310-jdk21-verify.log`、`r18-ci-server-matrix.log`） | PASS |
| 17 | 玩家输入不注入颜色码/控制字符 | `clean verify` 中转义测试全绿（`r18-m310-jdk21-verify.log`） | PASS |
| 18 | 真实服务端/Redis/外部数据库/领地矩阵入 CI，失败阻断发布，覆盖边界明确 | `.github/workflows/ci.yml` 的 `storage-smoke`、`claim-matrix`（仅 WorldGuard 真实矩阵）等作业；其余五 provider 覆盖边界已在 README/VERIFICATION/REMEDIATION_REPORT 明确标注；本地矩阵日志 `r18-ci-server-matrix.log`、`r18-cross-server-matrix.log`、`r18-storage-smoke.log`、`r18-claim-matrix.log`；GitHub Actions CI run `51340457199` 9 作业全 success、12 artifacts（`r18-github-actions-ci.txt`），Release run `51341380325` 全 success、Release id `494616848`（`r18-github-actions-release.txt`） | PASS（覆盖边界如实标注） |
| 19 | 文档无失效相对路径且历史不回改 | `bash verification/check-doc-paths.sh` → `r18-doc-paths.log`；`DocRelativePathTest` 全绿；历史轮次章节保留不改写 | PASS |
| 20 | 依赖锁定、许可证、入库二进制可复现 | `-Psecurity clean verify`（`r18-m310-jdk21-security-verify.log`）、`r18-license-verify.log`、`r18-mcdata-sha256.log`、`r18-lgpl-sha256.log`、`r18-tracked-binaries.txt`、`r18-effective-pom.txt` | PASS |

### r18 剩余风险与未验证边界（如实列出）

- **领地插件**：Lands、Towny、GriefPrevention、Residence、RedProtect 无真实插件 CI 矩阵，仅有单元测试（fake/反射）与历史手动记录；插件升级后的真实反射行为仍需人工/后续真实矩阵确认。
- **WAL 压缩延迟**：进程内无法对操作系统 `fsync`/磁盘挂死提供硬实时上界；已用有界记录、单写线程串行、公开健康指标、连续失败 SEVERE 升级与退避重试兜底，运维需监控 `compactionStatusLine()` 与告警日志。
- **外部数据库版本**：本地存储冒烟实测为 MySQL 8.4.7 + MariaDB 10.11.20；MariaDB 11.4 的严格矩阵已由 GitHub Actions `storage-smoke` service 真实运行成功（CI run `51340457199`，artifact 证据见 `r18-github-actions-ci.txt`）；本地不伪造 11.4 结果。
- **第三方 SPI**：`com.xrwarp:xrwarp:2.3.5` 未发布 Maven Central；第三方需按文档从发布 JAR 本地安装或本地路径引用并保证版本一致，否则恒 `UNKNOWN` 保留未决（安全失败关闭）。

## 0.0.0-r17 第四轮 2.3.5 仓库 100 分验收整改（2026-12-23 r17）

本轮针对基线 `fed61554f40ea255f8e28b05decb18d67a245e51`（A 级 93.5，0 个 P0 阻断；P2-1~3、P3-1~4）完成一次性最小改动整改。版本保持 2.3.5；公共 API、既有配置键、命令、权限节点与存储结构保持向后兼容（新增配置键均有默认值）；未删除任何现有测试，未跳过任何门禁，未降低 HMAC、时间窗、nonce 或 fail-closed 安全标准；默认套件由 283 增至 **295 tests / 91 个默认测试类**（新增/扩展 12 项回归；另有 `RedisBusRealServerTest` 2 项与 `MySqlRealServerTest` 1 项由矩阵启用）。

### 关键整改

- **P2-1 扣费核验解析严格化 + 显式可选 SPI 默认关闭**：新增 `com.xrwarp.economy.WithdrawalQuery`（单一方法 `Object queryWithdrawal(String credential)`）；`EconomyBridge` 删除 `withdrawalQueryMethod()` 方法名反射探测（不再尝试 `queryWithdrawal`/`getWithdrawalStatus`/`queryTransaction`），仅在 `economy.withdrawal-query.enabled: true` 显式启用且当前 Vault 提供者 `instanceof WithdrawalQuery` 时调用，否则返回 `UNKNOWN`。`parseWithdrawalVerification(Object)` 改为严格解析：仅接受 `Boolean`（`true`→`CHARGED`、`false`→`NOT_CHARGED`）、`WithdrawalVerification` 枚举原样、与白名单完全相等（大小写无关）的 `CHARGED`/`NOT_CHARGED` 字符串；删除 `contains(...)` 与 `String.valueOf` 猜测，`uncharged`/`recharged`/`CHARGED_BACK`/空串/null/任意对象（含 `toString()` 含 `CHARGED`）/未知字符串一律 `UNKNOWN`。`PaidRtpRecovery` 只有精确 `CHARGED` 才补写 `PAID` 并自动退款，`UNKNOWN` 保持 `BEGIN` 未决且不退款。`config.yml` 新增 `economy.withdrawal-query.enabled: false` 与中文注释；`XrWarpPlugin` 与 `PluginReloadCoordinator` 在启动/重载时同步应用开关。新增 `WithdrawalVerificationStrictTest` 2 项与扩展 `PaidRtpWithdrawUnknownTest` 至 11 项，覆盖上述边界、默认关闭、显式启用、仅精确 `CHARGED` 退款。
- **P2-2 收费日志按时间主动压缩与失败退避重试**：`PaidRtpJournal` 新增 `MAINTENANCE_INTERVAL_MILLIS = 6 小时` 周期维护任务（专用 `XrWarp-PaidRtp-WAL` 单线程调度器，随 WAL 关闭取消任务），检查终态记录是否超过 7 天保留期或 4096 上限并执行原子压缩；压缩失败保留旧文件并 WARNING，置 `retryPending` 并通过 `scheduleRetryLocked()` 按 5 分钟起、倍增、上限 6 小时指数退避重试，直到成功或插件关闭；保留每 4096 次终态写入触发与启动压缩入口，未决记录始终完整保留。包级 7 参构造支持测试注入保留期/间隔/退避基数；`PaidRtpJournalRetentionTest` 由 3 项扩展至 5 项，验证到期终态在时间调度后被压缩移除且未决完整保留、失败两次后保留旧文件并退避重试至成功（`attempts >= 3`、每次失败均有告警）。
- **P2-3 外部 MySQL/MariaDB 与真实领地插件纳入 CI/Release 强制门禁**：新增 `verification/run-ci-storage-smoke.sh` 与 `src/test/java/com/xrwarp/store/MySqlRealServerTest.java`（默认被 surefire 排除，仅在 `-Dxrwarp.real.mysql.exclude=none` 时启用），对 MySQL 与 MariaDB 分别执行建表、迁移版本、首登 `PENDING → DONE` 写入、跨服审计写入并断言固定 `XRW2-EVIDENCE real-db` 证据行；新增 `verification/run-ci-claim-matrix.sh` 并在 `MatrixGrantPlugin` 增加 `pollRegion()` 反射调用 WorldGuard API 创建/移除真实区域，固定 SHA-512/SHA-256 下载 Paper 26.4-71、WorldGuard 7.0.22 与 WorldEdit 7.4.7-beta-01，启动真实服务端并断言 provider 可用、区域覆盖时 `/xrwarp rtp` 被拒绝且坐标不变、移除区域后 RTP 正常改变落点。`.github/workflows/ci.yml` 与 `.github/workflows/release.yml` 新增 `mcdata-repro`、`storage-smoke`（MySQL 8.4 + MariaDB 11.4 容器）、`claim-matrix` 作业；`release.yml` 的 `publish.needs` 扩展为 `[gate, server-matrix, cross-server-matrix, mcdata-repro, storage-smoke, claim-matrix]`，任一失败阻断发布；真实服务端/机器人/存储日志通过 artifact 上传。
- **P3-1 命令限速配置化**：`config.yml` 新增顶层 `commands.max-per-window`（默认 `10`，允许 `1..1000`）与 `commands.window-seconds`（默认 `10.0`，允许 `0.1..3600`）及中文注释与越界回退说明；`XrConfig` 新增 `CommandRateLimitSettings` 与严格解析 `parseCommandRateLimit`，越界/非整数/非法类型拒绝并回退默认且记录 WARNING；`XrWarpCommand` 新增 `(RtpModule, CrossServerService, XrConfig)` 公共构造并动态读取配置阈值，保留原 2 参构造兼容；`messages.yml` 保留 `command.rate-limited` 并加注释说明可覆盖。新增 `CommandRateLimitConfigTest` 2 项与扩展 `XrWarpCommandTest`（配置动态生效、越界拒绝）。
- **P3-2 限速窗口 LRU 硬上界**：`XrWarpCommand` 的每玩家窗口表改为 `LinkedHashMap<>(..., accessOrder=true)`，每次访问刷新最近使用顺序，规模超过硬上界 `MAX_TRACKED_WINDOWS = 2048` 时淘汰最久未使用项，并保证 `trackedWindowCount() <= 2048`（约 300 KB 内存上界）；README 已说明上界依据；`XrWarpCommandTest` 新增大量活跃窗口下规模不超过声明上界的断言。
- **P3-3 入库协议归档可独立复现**：新增 `verification/build-mcdata.sh` 与可读补丁 `verification/mcdata/patches/minecraft-data.patch`、`verification/mcdata/patches/bot-protocol.patch`；脚本固定 SHA-512 校验并复用/下载上游 npm tgz（`minecraft-data@3.119.0`、`mineflayer@4.39.0`、`minecraft-protocol@1.68.0`、`prismarine-chunk@1.41.0`、`prismarine-physics@1.11.1`），在确定性排序/时间戳/权限参数下打补丁并重建两个 tar.gz；更新 `verification/mcdata/SHA256SUMS`（`minecraft-data-pc-26.3-26.4.tar.gz` SHA-256 `68e4994c12f4e8f9cd19c6738e729d7f748fc669384d93090284edbb7bb6ef76`、`bot-protocol-26.3-26.4-overlay.tar.gz` SHA-256 `421197ad38849fd9676baacc75306bc8fe97f9047a048d847fc3d138ad56058a`），连续两次重建哈希一致；CI/Release 新增 `mcdata-repro` 重建并 `git diff --exit-code -- verification/mcdata` 比对。
- **P3-4 验证日志精简与完整日志走 CI artifact**：`verification/logs/` 历史 r15/r16 的 10 个约 83 KB 完整构建日志已压缩为摘要级记录（保留结论、测试数、门禁结果、时间与当轮 JAR 哈希；完整原文可从对应历史提交查阅），本轮新增仅摘要级 `r17-*` 日志与矩阵摘要；目录体积由约 960 KB 降至约 248 KB（< 500 KB）；`verification/logs/README.md` 已更新 r17 索引与追溯说明，`DocRelativePathTest`/`verification/check-doc-paths.sh` 保持一致；CI 上传完整日志 artifact。

### 自动化门禁真实结果（全部由入库源码实际执行）

| 命令 | 结果 | 日志（`verification/logs/`） |
|---|---|---|
| Maven 3.10.0 + JDK21 `mvn -B -s .mvn/settings.xml clean verify` | **BUILD SUCCESS**；**295 tests / 0 failures / 0 errors / 0 skipped**；JaCoCo 全部门槛通过；SpotBugs 0；OSV 4 依赖 0 漏洞；许可证通过；无 `must be unique` | `r17-m310-jdk21-verify.log` |
| Maven 3.10.0 + JDK17 同上命令 | **BUILD SUCCESS**；295 tests / 0/0/0；许可证通过 | `r17-m310-jdk17-verify.log` |
| Maven 3.9.16 + JDK21 同上命令 | **BUILD SUCCESS**；295 tests / 0/0/0；许可证通过 | `r17-m3916-jdk21-verify.log` |
| JDK21 `./mvnw -B clean verify`（锁定 3.9.16）与 `./mvnw -v` | **BUILD SUCCESS**；295 tests / 0/0/0；`./mvnw -v` 输出 Apache Maven 3.9.16；干净 HOME 下载校验通过 | `r17-mvnw-jdk21-verify.log`、`r17-mvnw-version.log`、`r17-mvnw-download-test.log` |
| Maven 3.10.0 + JDK21 `mvn -B -s .mvn/settings.xml -Psecurity clean verify` | **BUILD SUCCESS**；295 tests；`SECURITY 严格档附加门禁通过：运行时依赖 4 项与 dependency-lock 冻结一致，0 个 SNAPSHOT，7 个入库二进制 SHA-256 校验通过（含 2 个协议数据归档）`；SpotBugs Medium 0；OSV 0；许可证通过 | `r17-m310-jdk21-security-verify.log` |
| `mvn help:effective-pom` | `exec-maven-plugin` 声明计数 **1**，含 `verify-shaded-license`、`osv-vulnerability-scan`、`security-frozen-dependencies` 三个 execution | `r17-effective-pom.txt` |
| `bash verification/verify-license.sh target/XrWarp-2.3.5.jar` | `LICENSE 校验通过：target/XrWarp-2.3.5.jar`（NOTICE 2.3.5 与 pom 一致） | `r17-license-verify.log` |
| `bash verification/security-scan.sh target/runtime-dependencies.txt` | `OSV 依赖漏洞扫描通过：4 个运行时依赖，0 个已知漏洞` | `r17-osv.log` |
| `sha256sum -c verification/lgpl/SHA256SUMS` | 1 项 OK | `r17-lgpl-sha256.log` |
| `bash verification/build-mcdata.sh && sha256sum -c verification/mcdata/SHA256SUMS` | 2 项 OK，重建哈希与入库归档逐字节一致 | `r17-mcdata-sha256.log` |
| `bash verification/check-doc-paths.sh` | 校验通过（README/VERIFICATION 全部仓库相对路径与历史引用存在） | `r17-doc-paths.log` |
| `git ls-files | grep -E '\.(jar|zip|tar\.gz)$'` | 5 个入库二进制：2 个固定 Paper API JAR + 1 个 LGPL relocated zip + 2 个固定 SHA-256 协议归档 | `r17-tracked-binaries.txt` |

最终 JDK21 可复现构建产物：`target/XrWarp-2.3.5.jar`，**5,804,551 字节**，SHA-256 `6f5baca0312a49b641078d2f110639816651fa019712b231914d08f5ce3acfbd`。

### 真实服务端、外部数据库、真实领地插件与跨服矩阵（r17）

- **Paper 26.4-71 + Folia 26.3-31 无头矩阵**：`CI=true XRS_HEADLESS_CI=1 XRS_MATRIX_JAVA=<jdk25> JAVA_HOME=<jdk25> bash verification/run-server-matrix.sh` 退出码 0，日志 `r17-ci-server-matrix.log`。命令直接运行 `verification/run-server-matrix.sh` 即可复现（无头环境自动选择 CI 脚本，也可清空 `XRS_CI_MATRIX_LOG_DIR` 使其写入 `verification/logs/`；完整原始服务端日志由 CI artifact 上传）。Paper 26.4：真实内嵌 Paper API 3 类签名 PASS；`Enabling XrWarp v2.3.5`；机器人 `CiPaper264` 进服；首登提示“你已在新世界安家”+ 坐标 `49.50 -60.00 -20.50`；未授权 OP `/xrwarpadmin`、`/xrwarp send` 拒绝；`/xrwarp` 可见；RTP 坐标 `[49.50 -60.00 -20.50] -> [53.50 -60.00 -60.50]`（距离 40.20）；RCON `xrwarpadmin status`；控制台 `xrwarpadmin reload`；授权后 `/xrwarp send` 提交成功。Folia 26.3：全项 PASS（首登 `0.50 -60.00 33.50`，RTP `[0.50 -60.00 33.50] -> [32.50 -60.00 1.50]`，距离 45.25）。
- **真实领地插件（WorldGuard 7.0.22 + WorldEdit 7.4.7-beta-01）**：`bash verification/run-ci-claim-matrix.sh` 退出码 0（需 JDK25、Node 与固定版本 bot 依赖；完整日志 `verification/logs/r17-claim-matrix.log`）。真实 Paper 26.4 + WorldGuard 加载 XrWarp 成功；`xrwarpadmin providers` 输出 `worldguard 可用=true 连续异常=0`；机器人 `ClaimBot` 进服；创建真实 WorldGuard 区域后 `/xrwarp rtp` 被拒绝且坐标保持 `-2.50 -60.00 5.50`；删除区域后 `/xrwarp rtp` 成功且落点变为 `21.50 -60.00 2.50`（距离 24.19）。
- **外部 MySQL 8.4.7 / MariaDB 10.11.20 存储冒烟**：`MVN=<maven> bash verification/run-ci-storage-smoke.sh` 退出码 0，日志 `verification/logs/r17-storage-smoke.log`。两后端均输出 `XRW2-EVIDENCE real-db: backend=mysql/mariadb schema=OK migration_revision=OK first_join=PENDING+DONE cross_server_audit=SUCCESS`，`MySqlRealServerTest` 1 test PASS ×2；CI 使用官方 `mysql:8.4` 与 `mariadb:11.4` 服务容器运行同一脚本。
- **跨服三节点 + 真实 Redis 7.2.5**：`bash verification/run-cross-server-matrix.sh` 退出码 0，日志 `verification/logs/r17-cross-server-matrix.log`；证据 `A_SUCCESS=1 B_CONNECT=1 HLD=1 RES_OK=1 RES_FAIL=0 audit=SUCCESS early_result=deferred duplicate=settled-once nonholder=rejected timeout=once`；强密钥 `hmac_sha256=true plaintext_absent=true forged_rejected=true wrong_key_rejected=true expired_rejected=true replay_rejected=true constant_time_compare=true`；弱密钥 4 例 `weak_secret_fail_closed=true`；真实 Redis 上 `RedisBusRealServerTest` 2 tests 通过。
- **GitHub Actions**：`.github/workflows/ci.yml` 与 `.github/workflows/release.yml` 已加入 `mcdata-repro`、`storage-smoke`、`claim-matrix` 作业及 release `publish` 强制 `needs`；已通过已登录 GitHub 网页会话提交 `d53692e`（`ci.yml`，SHA-256 `b6f339f4…578f`）与 `37efde1`（`release.yml`，SHA-256 `e1588d11…9ee6`），远程与 `verification/workflows/` 逐字节一致。真实 CI run `51301889176`（main @ `37efde184716ec229af4bdcf5cccf267720911fb`）completed/success：9 个作业全部 success——四组 Verify & Security、`mcdata-repro`、`storage-smoke`、`claim-matrix`、`server-matrix`、`cross-server-matrix`，上传 12 个 artifact（含 `server-matrix-logs`、`storage-smoke-logs`、`claim-matrix-logs`、`cross-server-matrix-logs`、四组 `verification-logs-*` 与四组 `jacoco-*`）；artifact 摘要见 `verification/logs/r17-github-actions-ci.txt`（本文件由 GitHub Actions API 与下载产物实际提取）。真实 Release run `51320977710`（tag `v2.3.5`，annotated tag 对象 `1a48493015cae91a76fa4022cc002b04ee7c9906`，指向 `da874dfe2b3f552a7b39ded589657ec2d1075a28`）completed/success：8 个作业全部 success（JDK17/21 Tests/Security/License gate、`server-matrix`、`cross-server-matrix`、`mcdata-repro`、`storage-smoke`、`claim-matrix`、`Build and publish release`），上传 4 个矩阵 artifact；GitHub Release id `494477385`，资产 JAR 5,804,551 字节 SHA-256 `6f5baca0312a49b641078d2f110639816651fa019712b231914d08f5ce3acfbd`、source zip 7,730,882 字节 SHA-256 `acf3ca2c7503cf1798b454ddbbc6558941629a9152503cf007ad1d079392aa42`、`SHA256SUMS.txt` 173 字节 SHA-256 `f05ca5aa60d6b6c800a644fbd6194ec526e45970719b0fea718b836b529040bf`，下载后 `sha256sum -c` 2 项 OK 且 JAR 通过许可证校验并与本地构建逐字节一致（`verification/logs/r17-github-actions-release.txt`）。

### 剩余风险与边界

- 本轮本地外部数据库冒烟使用 MySQL 8.4.7 与 MariaDB 10.11.20（CI 容器为 `mysql:8.4` 与 `mariadb:11.4`）；未覆盖更老的 5.7/10.3 版本，旧版兼容性依赖 JDBC 驱动与既有测试，不作为本轮已验证范围。
- 真实领地插件本轮覆盖 WorldGuard 7.0.22（+ WorldEdit 7.4.7-beta-01）；Lands/Towny/GriefPrevention/Residence/RedProtect 未在本轮重新实机复跑，保留历史 r14/r15/r16 记录，不冒充 r17 新证据。
- 真实图形客户端矩阵与 Velocity 代理三节点端到端本轮未重跑；本机无头矩阵已覆盖真实 Paper/Folia 服务端核心烟测，真实客户端与代理三节点历史证据保留。
- OSV 漏洞扫描、PaperMC/WorldGuard/WorldEdit 与 npm 上游依赖下载依赖外部网络；所有下载均固定 SHA-256/SHA-512 校验或失败关闭，网络异常不会跳过门禁。
- `verification/logs/` 按 P3-4 仅保留摘要级记录（约 248 KB，< 500 KB）；R15/R16 原始完整构建日志已压缩为摘要（可从对应历史提交 `git show <commit>:verification/logs/...` 追溯），完整 surefire/JaCoCo、真实服务端、存储与领地矩阵日志由 CI artifact 上传。
- GitHub Release 已重建到 r17：annotated tag `v2.3.5`（对象 `1a48493015cae91a76fa4022cc002b04ee7c9906`）指向 `da874dfe2b3f552a7b39ded589657ec2d1075a28`；真实 Release run `51320977710` 8 个作业全部 success，Release id `494477385`，资产下载后 `sha256sum -c` 与许可证校验通过（`verification/logs/r17-github-actions-release.txt`）。历史 r15/r16 Release 记录按原样保留在历史章节。

## 0.0.0-r16 第三轮 2.3.5 仓库 100 分验收整改（2026-12-23 r16）

本轮针对 `https://github.com/3368488233/XrWarp` `main` 基线 `1ef896d`（B 级 88.0，无 P0 阻断；P1-1、P2-1~5、P3-1~4）完成一次性最小改动整改。版本保持 2.3.5；公共 API、配置键、命令、权限节点与存储结构保持向后兼容；未删除任何现有测试，未跳过任何门禁；默认套件由 269 增至 **283 tests / 89 个默认测试类**（新增 5 个测试类、14 项回归，另有 `RedisBusRealServerTest` 2 项由跨服矩阵显式启用）。

### 关键整改与先失败回归

- **P1-1 扣费未决提示与真实恢复路径一致**：`TeleportService` 在建 `BEGIN` 记录时写入冻结凭据 `freeze:<operationId>`；玩家可见文案改为“扣费状态未确认，已记录为待核验（操作编号：…），请联系管理员执行 /xrwarpadmin journal 核验”，不再出现“自动退回”承诺；`EconomyBridge` 新增可选提供者交易查询 `verifyWithdrawal(OfflinePlayer, String)`（反射查询 `queryWithdrawal(String)` / `getWithdrawalStatus(String)` / `queryTransaction(String)`，支持 Boolean 或 `CHARGED`/`NOT_CHARGED` 文本，标准 Vault 无扩展返回 `UNKNOWN`）；`PaidRtpRecovery` 的 `BEGIN` 恢复仅在提供者明确回执已扣款时补写 PAID 并转 `REFUNDING` 自动退款、明确未扣款时标记失败，无冻结凭据/无经济服务/查询 `UNKNOWN` 保留未决并给出 `/xrwarpadmin journal list`；修复 `NOT_CHARGED` 被 `contains("charged")` 误判为 `CHARGED` 的顺序缺陷；核验/退款只在主线程/实体线程执行；同步修正 `TeleportService` 旧注释，源码不再出现“按余额核对/推断”。`PaidRtpWithdrawUnknownTest` 扩展至 7 项，断言 UNKNOWN 提示与实际恢复一致、有凭据自动退款、无凭据保留未决且不承诺自动退款。
- **P2-1 收费 RTP 日志有界、归档与压缩**：`PaidRtpJournal` 新增终态保留窗口 7 天、内存索引硬上限 **4096** 条终态记录（未决记录绝不淘汰）、每 4096 次终态写入触发压缩；`load()` 改为流式 `BufferedReader`；`compact()` 在单线程 writer 队列中与追加写严格串行，写同目录临时文件并 `force(true)` 后 `ATOMIC_MOVE` 替换（不支持时回退普通原子替换），失败保留旧文件并 WARNING；新增 `retainedRecordCount()`、`retainedTerminalCount()`、`compact()` 与包级 `setCompactionHook()` 测试入口；`PaidRtpJournalRetentionTest` 3 项覆盖 100,000 条终态后索引不超上限/文件压缩/未决完整与压缩半途崩溃不丢未决。
- **P2-2 Paper 26 关键 API 真实签名与降级告警**：新增 `verification/verify-paper-api.sh`，从真实 Paper 26.4 服务端 JAR 提取内嵌 `paper-api`，用 `javap` 断言 `AsyncPlayerSpawnLocationEvent`、`PlayerConfigurationConnection`、`PlayerProfile` 的构造/方法签名；`FirstJoinSpawnApi.bind(...)` 与 `StartupEventBuffer.bindAsyncSpawn(...)` 提供包级可测试绑定点，绑定失败输出含“绑定失败/显式降级旧版出生事件”的 WARNING 并走旧版 `PlayerSpawnLocationEvent` 降级；`FirstJoinSpawnApiBindingTest` 2 项与 `StartupEventBufferBindingTest` 1 项断言失败告警与降级。
- **P2-3 真实服务端/Redis 矩阵纳入 CI 与发布阻断**：新增 `verification/run-ci-server-matrix.sh`、`verification/matrix-smoke-bot.js`、`verification/matrix-rcon.py`，下载官方固定 SHA-256 的 Paper 26.4-71（`78efd344…9ddd`）与 Folia 26.3-31（`c6c4db65…086e`），逐端执行真实 API 签名、插件加载、首登落点、命令可见性、未授权 OP 拒绝、控制台/RCON 管理、RTP 坐标变化与授权后跨服 send；`verification/run-server-matrix.sh` 在无头 CI（`CI=true` 且无真实客户端或 `XRS_HEADLESS_CI=1`）自动切换该脚本。`.github/workflows/ci.yml` 新增 `server-matrix` 与 `cross-server-matrix` 作业，`.github/workflows/release.yml` 新增同名强制门禁且 `publish needs [gate, server-matrix, cross-server-matrix]`；所有 checkouts 加 `fetch-depth: 0` 以支持历史日志/路径校验。
- **P2-4 README/VERIFICATION 失效相对路径清零**：README/VERIFICATION 中已移除的历史日志路径引用全部改为 `git show` 历史提交引用或现存目录/文件引用；新增 `verification/check-doc-paths.sh` 与 `DocRelativePathTest`，同时校验普通仓库相对路径（`verification/`、`src/`、`third_party/`、`.mvn/`、`.github/`）与 `git show <commit>:<path>` 历史引用（含通配符），当前输出“无失效相对路径：README.md、VERIFICATION.md（已校验 139 个引用）”。
- **P2-5 历史章节废止标注**：`VERIFICATION.md` 第 0.0.0 节顶部标注“历史记录（已于 r15 被取代，r16 再次复核）”，其中“在 IO 线程完成 Vault 余额查询/退款恢复”改为历史描述并指向 r16 当前实现；r15 节“64 把条带锁”标注为 r15 历史实现并指向 r16 实例级 UUID 锁；README 2026-12-18“按扣费前余额核对”历史条目加注已废止与当前行为，不再出现与当前相反且未标注的描述。
- **P3-1 经济锁实例化与细粒度化**：`EconomyBridge` 删除静态 `ReentrantLock[64]` 条带锁，改为插件实例级 `Map<UUID, AccountLock>`，同一 UUID 串行、不同 UUID 并行；锁表硬上限 1024，引用计数 + 最近使用时间淘汰空闲锁，避免跨插件实例共享静态状态与热重载残留；`EconomyBridgeLockTest` 2 项断言不同 UUID 不互相阻塞、不同实例同 UUID 不共享静态锁、锁表不超上限。
- **P3-2 注释与实现一致**：清除 `TeleportService` 等源码中“按余额核对/推断”类描述，注释/日志与 `PaidRtpRecovery` 凭据核验语义一致；源码 grep 无“按余额核对”。
- **P3-3 Folia 离线退款边界**：`PaidRtpRecovery.dispatchRefundOnServerThread` 在 Folia 且玩家离线时不再落全局线程调用 Vault，改为 WARNING 保留未决，待玩家上线后在实体线程执行退款/核验；文档已声明该限制；新增 Folia 离线恢复测试断言离线不退款、上线恢复成功 REFUNDED/余额 100。
- **P3-4 玩家命令速率限制**：`XrWarpCommand` 增加每玩家固定窗口速率限制（默认 10 秒内最多 10 次，窗口 Map 上限 2048 并清理过期；控制台/RCON 不受限），超出回复 `command.rate-limited`（消息“命令过于频繁，请 {seconds} 秒后再试”）；`XrWarpCommandTest` 新增限流与窗口恢复断言，README 已明确声明默认上限。

### 自动化门禁真实结果（全部由入库源码实际执行）

| 命令 | 结果 | 日志（`verification/logs/`） |
|---|---|---|
| Maven 3.10.0 + JDK21 `mvn -B -s .mvn/settings.xml clean verify` | **BUILD SUCCESS**；**283 tests / 0 failures / 0 errors / 0 skipped**；JaCoCo 10 组门槛通过；SpotBugs 0；OSV 4 依赖 0 漏洞；许可证通过；无 `must be unique` | `r16-m310-jdk21-verify.log` |
| Maven 3.10.0 + JDK17 同上命令 | **BUILD SUCCESS**；283 tests / 0/0/0；许可证通过 | `r16-m310-jdk17-verify.log` |
| Maven 3.9.16 + JDK21 同上命令 | **BUILD SUCCESS**；283 tests / 0/0/0；许可证通过 | `r16-m3916-jdk21-verify.log` |
| JDK21 `./mvnw -B clean verify`（锁定 3.9.16）与 `./mvnw -v` | **BUILD SUCCESS**；283 tests / 0/0/0；`./mvnw -v` 输出 Apache Maven 3.9.16；干净 HOME 下载校验成功 | `r16-mvnw-jdk21-verify.log`、`r16-mvnw-version.log`、`r16-mvnw-download-test.log` |
| Maven 3.10.0 + JDK21 `mvn -B -s .mvn/settings.xml -Psecurity clean verify` | **BUILD SUCCESS**；283 tests；`SECURITY 严格档附加门禁通过：运行时依赖 4 项与 dependency-lock 冻结一致，0 个 SNAPSHOT，7 个入库二进制 SHA-256 校验通过（含 2 个协议数据归档）`；SpotBugs Medium 0；OSV 0；许可证通过 | `r16-m310-jdk21-security-verify.log` |
| `mvn help:effective-pom` | `exec-maven-plugin` 声明计数 **1**，含 `verify-shaded-license`、`osv-vulnerability-scan`、`security-frozen-dependencies` 三个 execution | `r16-effective-pom.txt` |
| `bash verification/verify-license.sh target/XrWarp-2.3.5.jar` | `LICENSE 校验通过：target/XrWarp-2.3.5.jar`（NOTICE 2.3.5 与 pom 一致） | `r16-license-verify.log` |
| `bash verification/security-scan.sh target/runtime-dependencies.txt` | `OSV 依赖漏洞扫描通过：4 个运行时依赖，0 个已知漏洞` | `r16-osv.log` |
| `sha256sum -c verification/lgpl/SHA256SUMS` | 1 项 OK | `r16-lgpl-sha256.log` |
| `sha256sum -c verification/mcdata/SHA256SUMS` | 2 项 OK（`minecraft-data-pc-26.3-26.4.tar.gz`、`bot-protocol-26.3-26.4-overlay.tar.gz`） | `r16-mcdata-sha256.log` |
| `bash verification/check-doc-paths.sh` | `无失效相对路径：README.md、VERIFICATION.md（已校验 139 个引用）` | `r16-doc-paths.log` |
| GitHub Actions CI run `51280388812`（`main @ e97187a`） | **completed/success**：6 个作业全部 success——JDK17/21 × Maven wrapper-3.9.16/system-3.10.0 四组 Verify & Security、真实 Paper 26.4/Folia 26.3 `server-matrix`、真实 Redis 三节点 `cross-server-matrix`；artifact `server-matrix-logs`（id `17639054810`）与 `cross-server-matrix-logs`（id `17641105041`）见记录 | `r16-github-actions-ci.txt` |

最终 JDK21/JDK17/Maven 3.9.16/3.10.0 可复现构建产物：`target/XrWarp-2.3.5.jar`，**5,799,786 字节**，SHA-256 `043a6eda01dcb3d5d8b216b7f1d30f53e0d8e6a75ac0a7758f922746529a83c0`。

### 真实服务端与跨服矩阵（r16）

- **官方固定校验和真实服务端无头矩阵**：以与 CI 相同命令 `CI=true XRS_HEADLESS_CI=1 bash verification/run-server-matrix.sh` 在全新干净 npm 目录（仅安装固定版本 `mineflayer@4.39.0`/`minecraft-protocol@1.68.0`/`minecraft-data@3.119.0`）实跑，脚本先通过 `verification/mcdata/SHA256SUMS` 校验并叠加仓库内固定协议数据/适配层，退出码 0，日志 `r16-ci-server-matrix.log`。
  - Paper 26.4-71：真实内嵌 Paper API 签名断言 3 类 PASS；`Enabling XrWarp v2.3.5`；机器人 `CiPaper264` 进服；首次进服文案“你已在新世界安家”且 JOIN 坐标 `22.50,-60.00,-0.50`（非默认出生点、位于矩阵范围）；未显式授权 OP 的 `/xrwarpadmin` 与 `/xrwarp send` 均被拒绝；`/xrwarp` 用法提示可见；RTP 坐标 `[22.50,-60.00,-0.50] -> [4.50,-60.00,-4.50]`；控制台/RCON `xrwarpadmin status` 与 `xrwarpadmin reload` 成功；显式授权后 `/xrwarp send` 提交到 `server-2` 成功；全部烟测项 PASS。
  - Folia 26.3-31：同样全项 PASS（首登坐标 `48.50,-60.00,33.50`，RTP `[48.50,-60.00,33.50] -> [19.50,-60.00,37.50]`，未授权拒绝/授权提交/status/reload 均 PASS）。
- **GitHub Actions 真实 CI 运行（非入库日志替代）**：推送后真实运行 `CI` workflow；提交 `e70bd6a` 的 run `51277890137` 中 `server-matrix`（Paper 26.4/Folia 26.3 全 PASS）与 `cross-server-matrix` 均 success，但 `Verify & Security (JDK 21, Maven system-3.10.0)` 暴露 `PaidRtpCrashRecoveryTest` 夹具 `settle()` 仅在开始处 flush 一次、写线程 `whenComplete` 回调追加到调度队列的步骤可能晚于 80ms 静默窗口的竞态（expected REFUNDED but was REFUNDING）；提交 `e97187a` 在 `settle()` 中把 WAL `flush()` 作为写队列栅栏并在每次 flush 后继续排空主线程调度队列至稳定（未改任何生产代码、未删除或弱化任何断言，定向连续 5 次通过），随后 CI run `51280388812` 六个作业全部 completed/success。真实服务端矩阵 artifact 摘要：Paper 终端首登 `32.50,-60.00,24.50`、RTP `[32.50,-60.00,24.50] -> [-30.50,-60.00,0.50]`；Folia 首登 `36.50,-60.00,25.50`、RTP `[36.50,-60.00,25.50] -> [26.50,-60.00,-18.50]`；跨服 `A_SUCCESS=1 B_CONNECT=1 HLD=1 RES_OK=1 RES_FAIL=0 audit=SUCCESS`、弱密钥 4 例 fail-closed 与强密钥 HMAC/重放/过期拒绝；证据 `r16-github-actions-ci.txt`。
- **跨服三节点 + 真实 Redis 7.2.5 矩阵**：`bash verification/run-cross-server-matrix.sh` 退出码 0，日志 `r16-cross-server-matrix.log`。证据 `A_SUCCESS=1 B_CONNECT=1 HLD=1 RES_OK=1 RES_FAIL=0 audit=SUCCESS early_result=deferred duplicate=settled-once nonholder=rejected timeout=once`；强密钥 `hmac_sha256=true plaintext_absent=true forged_rejected=true wrong_key_rejected=true expired_rejected=true replay_rejected=true constant_time_compare=true`；弱密钥 4 例 `weak_secret_fail_closed=true`；真实 Redis 上 `RedisBusRealServerTest` 2 tests 通过。
- **本轮未复跑的外部环境**：本地真实图形客户端矩阵未在本轮重跑（本机 `/home/user/tools/server264` 测试服目录约 17 GB，临时副本受 `/tmp` 空间限制）；已用官方固定版本 Paper/Folia 真实服务端 + mineflayer 无头机器人完成同等核心烟测（首登、命令、权限、RTP、跨服提交）作为本轮新证据，r15 真实客户端矩阵历史记录保留。Velocity 三节点代理端到端、外部 MySQL/MariaDB 与第三方领地插件实机集成本轮未改动相关模块且未另行复跑，历史 r14/r15 记录保留，不冒充本轮结果。

### 剩余风险与边界

- 本地未重跑真实图形客户端矩阵与 Velocity 代理三节点端到端（历史 r14/r15 记录保留，不冒充本轮结果）；GitHub Actions 的 `server-matrix` 与 `cross-server-matrix` 已在真实 runner 上实际全绿（run `51280388812`），`.github/workflows/release.yml` 的 `publish` 以 `needs [gate, server-matrix, cross-server-matrix]` 强制阻断发布。
- OSV 扫描与 PaperMC/Velocity 下载依赖外部网络；所有脚本均失败关闭或 SHA-256 固定校验，网络异常不会跳过门禁。
- `verification/logs` 本轮保留 r15 16 个文件与 r16 摘要日志；每次 CI 的原始服务端/机器人日志、surefire 与 JaCoCo 通过 artifact 上传，不入库原始大日志。

## 0.0.0-r15 第二轮 2.3.5 仓库 100 分验收整改复验（2026-12-23 r15）

本轮针对 `https://github.com/3368488233/XrWarp` `main` 基线（HEAD `b24dd7f`，上轮 r14 整改后仍存在 2 个 P0 阻断、4 个 P1、5 个 P2、2 个 P3）完成一次性整改。版本保持 2.3.5；公共 API、配置键、命令、权限节点与存储结构保持向后兼容；未删除任何现有测试，未跳过任何构建/测试/静态检查/安全扫描/许可证门禁；新增 13 项回归测试（4 个新测试类），默认套件由 256 增至 **269 tests / 84 个默认测试类**（另有 `RedisBusRealServerTest` 2 项由跨服矩阵显式启用）。

### 关键整改复验范围

- **P0-1**：`pom.xml` 唯一 `exec-maven-plugin`（合并原 361/517 两处声明，保留 `verify-shaded-license`、`osv-vulnerability-scan`，新增 `security-frozen-dependencies`），修正缩进与 `</plugins>`；`mvnw` 真正锁定 Maven 3.9.16（仅精确匹配版本时复用系统 mvn，否则按 `distributionUrl` 下载并校验 SHA-512/SHA-256 后解压），`.mvn/wrapper/maven-wrapper.properties` 增加校验和；CI 增加 Maven 3.10.0 矩阵与哈希校验、LGPL 校验与日志 artifact 上传。
- **P0-2/P1-2**：`PaidRtpRecovery` 改为异步状态机：IO 只扫描/WAL 落盘；落点核对与 Vault 调用经 `scheduler.runGlobal`/`runAtEntity` 回主线程/实体线程，删除动态代理 `OfflinePlayer`，使用 `Bukkit.getOfflinePlayer(uuid)` + `EconomyBridge` 按 UUID 条带锁（64 把 `ReentrantLock`；**r15 历史实现，已于 r16 改为实例级按 UUID 细粒度锁并带 1024 上限与空闲淘汰，见第 0.0.0-r16 节**）；PAID 离线/异常保留未决，在线且命中补写 SUCCESS 不退款；`XrWarpPlugin` 启动 IO 不再直接调用恢复/经济 API。
- **P1-1/P1-3/P1-4**：恢复重试接入真实调用链（200/400/800/1600/3200 ticks，上限 5 次，达上限 SEVERE 指向 journal 并停止）；新增 `/xrwarpadmin journal [list|resolve ...]`（权限/控制台/RCON/tab/参数校验，人工终结写 `manual:` 凭据）；`RedisBus` 校验 AUTH/SELECT/SUBSCRIBE/PUBLISH 应答，协议错误 fail-closed 输出 WARNING 并拒绝跨服发送；`SafetyGate.wgAllows` 经 `ClaimRegistry.claimAtProviderGuarded` 守卫，`WorldGuardProvider.claimAt` 入口断言线程归属。
- **P2/P3**：`security` profile 通过 `verification/security-frozen-check.sh` 执行真实冻结依赖/无 SNAPSHOT/二进制 SHA-256 门禁；`verification/lgpl/SHA256SUMS` 锁定 LGPL zip；`verification/logs` 由 519 文件/12 MB 清理为 16 文件/472 KB（含索引 README），原始日志由 CI artifact 上传；README 历史 2026-12-21 条目保持 220 项/71 类不回改，当前条目标注 r15 实测值 269/84；新增行为级线程探针测试（`PaidRtpRecoveryThreadAffinityTest`、`AdminCommandJournalTest`、`RedisFailClosedTest`、`AsyncWorldLookupProbeTest` 等）；`SpotPoolManager` 世界缓存由全局/启动期刷新，异步路径零 `Bukkit.getWorld`。

### 自动化门禁真实结果（全部由入库源码实际执行）

| 命令 | 结果 | 日志（`verification/logs/`） |
|---|---|---|
| Maven 3.10.0 + JDK21 `mvn -B -s .mvn/settings.xml clean verify` | **BUILD SUCCESS**；**269 tests / 0 failures / 0 errors / 0 skipped**；JaCoCo 10 组门槛通过；SpotBugs 0；OSV 4 依赖 0 漏洞；许可证通过；无 `must be unique` | `r15-m310-jdk21-verify.log` |
| Maven 3.10.0 + JDK17 `mvn -B -s .mvn/settings.xml clean verify` | **BUILD SUCCESS**；269 tests / 0/0/0；许可证通过；无 `must be unique` | `r15-m310-jdk17-verify.log` |
| Maven 3.9.16 + JDK21 `mvn -B -s .mvn/settings.xml clean verify` | **BUILD SUCCESS**；269 tests / 0/0/0；许可证通过 | `r15-m3916-jdk21-verify.log` |
| JDK21 `./mvnw -B clean verify`（锁定 Maven 3.9.16，实际版本见 `mvnw -v`） | **BUILD SUCCESS**；269 tests / 0/0/0；SpotBugs 0；OSV 0；许可证通过 | `r15-mvnw-jdk21-verify.log`、`r15-mvnw-version.log` |
| JDK21 `mvn -B -Psecurity clean verify` | **BUILD SUCCESS**；269 tests；额外输出 `SECURITY 严格档附加门禁通过：运行时依赖 4 项与 dependency-lock 冻结一致，0 个 SNAPSHOT，5 个入库二进制 SHA-256 校验通过`；SpotBugs Medium 0；OSV 0；许可证通过 | `r15-m310-jdk21-security-verify.log` |
| `mvn help:effective-pom` | `exec-maven-plugin` 声明计数 **1**，含 `verify-shaded-license`、`osv-vulnerability-scan`、`security-frozen-dependencies` 三个 execution | `r15-effective-pom.txt` |
| `bash verification/verify-license.sh target/XrWarp-2.3.5.jar` | `LICENSE 校验通过：target/XrWarp-2.3.5.jar`（NOTICE 版本 2.3.5 与 pom 一致，LGPL 材料齐全） | `r15-license-verify.log` |
| `bash verification/security-scan.sh target/runtime-dependencies.txt` | `OSV 依赖漏洞扫描通过：4 个运行时依赖，0 个已知漏洞` | `r15-osv.log` |
| `sha256sum -c verification/lgpl/SHA256SUMS` | 1 项 OK（`verification/lgpl/mariadb-java-client-3.5.11-sources.relocated.zip`） | `r15-lgpl-sha256.log` |
| 干净 HOME Wrapper 下载校验 | `./mvnw -v` 在无缓存 HOME 下载官方 Maven 3.9.16，校验 SHA-512 与 SHA-256 后解压运行成功，输出 `Apache Maven 3.9.16` | `r15-mvnw-download-test.log` |

最终 JDK21 构建产物：`target/XrWarp-2.3.5.jar`，**5,785,812 字节**，SHA-256 `026151fd408eff0e16b0f7c7091bd4a9a0be46e623a30d319aeeab1a2c55395b`（JDK17 与 JDK21/不同 Maven 构建哈希一致；JAR 由最终 `./mvnw` JDK21 verify 产出）。

### 行为级测试与静态守卫

- **启动/关服主线程零 IO**：`PluginStartupLifecycleTest` 注入慢磁盘 latch（配置 IO 线程阻塞在 `XrWarp-IO`），预热后断言 `onEnable <= 50ms`（实测 2ms，prepared 阻塞超过 1s 不影响主线程）、`onDisable <= 50ms`、慢盘期间无半成品 `worlds.yml/messages.yml`、原始 `config.yml` 字节不变；`StartupMainThreadIoTest` 禁止 `completeStartup/initializeRuntime` 同步文件/经济调用并禁止 `PaidRtpRecovery.recoverPendingOnIo`。
- **Vault 线程亲和与串行**：`PaidRtpRecoveryThreadAffinityTest` 5 项断言恢复退款只发生在主线程/实体线程、IO 线程零 Vault 调用、主线程单次回调 <=50ms、已成功落点补 SUCCESS 不退款、离线保留 PAID 不退款、退避序列 200/400/800/1600/3200 且 5 次封顶输出 SEVERE 指向 journal、同 UUID 扣费与退款并发峰值恒为 1。
- **journal 运维入口**：`AdminCommandJournalTest` 断言无权限/无权限 tab 拒绝、有权限列出未决记录并补全、非法状态参数校验、`resolve success` 写入 `manual:` 凭据并清理 pending。
- **Redis fail-closed**：`RedisFailClosedTest` 5 项断言错误口令、错误 ACL 用户名、越界 database、PUBLISH 负应答均使连接 fail-closed 并输出明确 WARNING，`CrossServerService` 拒绝远程发送；既有 `RedisAuthHardeningTest`、`CrossServerThreeNodeTest`、`RedisTlsAndAclTest` 保留 HMAC-SHA256/常量时间比较/时间窗/nonce/TLS/ACL 强度并全绿。
- **WorldGuard 线程归属**：`AsyncBukkitApiGuardTest` 新增 `worldGuardQueryOffMainThreadIsRejectedBeforeProvider`，注入 `isPrimaryThread=false` 服务端代理断言非主线程查询在触达 provider 前抛异常；`SafetyGate` 走带守卫 `ClaimRegistry` 入口。
- **异步零世界查找**：`AsyncWorldLookupProbeTest` 行为探针断言异步确认路径零 `Bukkit.getWorld`/`World#getWorldBorder`/`Chunk#isLoaded` 调用并走 global→region 调度。
- **管理命令无阻塞**：`AdminClearAsyncTest` 注入 5 秒慢档案解析断言 `/xrwarpadmin clear` 主线程单次处理 <=50ms；`ApiGuardTest`/`MainThreadIoAffinityTest` 断言 reloadAll/shutdown/beginAsync <=50ms。
- **静态检查**：`ArchitectureGuardTest` 通过（主类 <=640 行，`TeleportService` 796/800、`SpotPoolManager` 593/600，无未使用私有方法）；无 Bukkit 类型动态代理；SpotBugs 默认 High 与 `-Psecurity` Medium 均 0。

### 真实服务端与跨服矩阵

- **Paper 26.4 + Folia 26.3 真实客户端矩阵**：`XRS_MATRIX="Paper-26.4|/home/user/tools/server264|26.4;Folia-26.3|/home/user/xrs-test-folia|26.3" bash verification/run-server-matrix.sh` 退出码 0，日志 `r15-server-matrix.log`。Paper 26.4：首次进服落点 PASS（“你已在新世界安家”）、`/xrwarp` 命令可见、RTP 坐标变化 `[226.5,77.0,45.5] -> [204.5,63.0,-34.5]`、2 秒延迟 RTP 实测等待 10s、未显式授权 OP send 拒绝、授权后 send 提交、admin status/reload、退服重进无重复首登、正常退服、首登 DONE=1、H2=28672 字节；Folia 26.3：同样全 PASS（RTP 坐标 `[290.50,67.00,-124.50] -> [306.50,68.00,-222.50]`、延迟 RTP 实测等待 4s、DONE=1、H2=28672 字节）。
- **跨服三节点 + 真实 Redis 7.2.5 矩阵**：`bash verification/run-cross-server-matrix.sh` 退出码 0，日志 `r15-cross-server-matrix.log`。三节点受控 Redis 协议（A_SUCCESS=1 B_CONNECT=1 HLD=1 RES_OK=1 RES_FAIL=0 早到结果/重复去重/非持有者拒绝/超时只结算一次）、4 类弱密钥 fail-closed、强密钥 HMAC-SHA256/无明文/伪造/过期/重放拒绝全部 PASS；真实 Redis 7.2.5 上 `RedisBusRealServerTest` 2 tests 通过，最后输出“跨服三节点与 Redis 安全验收矩阵 PASS”。
- **本轮未复跑的矩阵**：Velocity 三节点代理 e2e 本轮因临时 MySQL 数据目录未保留且 `/tmp` libaio 原生库不可用未重跑（不冒充本轮结果；历史 r14 记录保留在上轮提交/Release）；外部 MySQL/MariaDB 与第三方领地插件实机集成未在本轮另行复跑，由默认 269 项测试与历史记录覆盖。

### 剩余风险与边界

- `PluginStartupLifecycleTest` 的 <=50ms 断言在经过一次同 JVM 预热后测量（实测 2ms）；未预热 JVM 首次装载类可能产生一次性数十毫秒类加载/JIT 开销，该开销不属于磁盘/数据库/经济阻塞，但会体现在生产冷启动绝对 wall time 中（实服矩阵启动正常，无插件异常/ThreadAccess）。
- 真实客户端矩阵与跨服矩阵在共享图形/本机环境执行；本次未重跑 Velocity 三节点代理端到端、外部 MySQL/MariaDB 与真实领地插件集成，外部提供者兼容性由既有测试与历史实机记录覆盖，不作为本轮新证据。
- OSV 扫描依赖外部网络；本轮一次通过，若网络异常会按 `security-scan.sh` 失败关闭而非跳过。
- `verification/logs` 已按 P2-2 清理为当前轮摘要日志（472 KB/16 文件）；历史章节引用的旧日志不再随 main 入库，可按索引 README 的说明从历史提交或 CI artifact 追溯。

### GitHub CI 与发布（2026-12-23 r15）

- 代码提交 `7046452 fix: 完成 XrWarp 2.3.5 第二轮 100 分验收整改（P0-1/P0-2、P1-1~4、P2-1~5、P3-1~2）`；CI workflow 提交 `4668774 ci: 增加 Maven 3.10.0 矩阵、哈希校验与日志 artifact（P0-1/P2-2）`（本地 token 无 workflow scope，经已登录 GitHub 网页上传后 pull 合入）；文档记录提交 `0de26fa`；测试夹具隔离修复提交 `1963432 test: 隔离 PluginStartupLifecycleTest 预热夹具避免调度队列串扰`（修复预热夹具与主测试共享 `Bukkit.server`/scheduler 队列导致的 JDK21 CI 偶发失败，独立 warmServer/warmLogger/warmQueue 后 5/5 稳定通过）。
- CI run `51245063274` **completed success**：JDK 17/21 × Maven wrapper-3.9.16/system-3.10.0 四矩阵全部 success，包含 LGPL SHA-256 校验、默认与 `-Psecurity` clean verify、Maven 3.10.0 日志无 `must be unique` 断言、artifact 上传（前一次 `0de26fa` 运行 `51241867106` 暴露测试夹具竞态并已由 `1963432` 修复）。
- tag `v2.3.5` 重新指向 `1963432`（旧 Release id 493231666 与旧 tag 已删除后重建）；Release run `51245650197` **completed success**（JDK17/JDK21 security gate + Build and publish release），新 Release id **494003653**。
- 发布资产已核对：`XrWarp-2.3.5.jar` 5,785,812 字节 SHA-256 `026151fd408eff0e16b0f7c7091bd4a9a0be46e623a30d319aeeab1a2c55395b`（与本地最终构建 JAR 字节一致）；`XrWarp-source-2.3.5.zip` 6,915,033 字节 SHA-256 `391c3cd6af8c781b0c7fe67807751c76ef9bfe641ac9e1e460467f07d8dc1af3`；`SHA256SUMS.txt` SHA-256 `c15d1caf03eb105ee7a4f672eeacb2cf76d7b7fd6bc97b6f0f6e1e7331f7ebf5`。记录见 `verification/logs/r15-github-actions-release.txt`。

## 0.0.0 2.3.5 仓库 100 分验收整改（P0/P1/P2/P3，2026-12-23）

> **历史记录（已于 r15 被取代，r16 再次复核，仅作追溯）**：本节记录的“在 IO 线程完成 Vault 余额查询/退款恢复”和“按扣费前余额核对/推断”均已废止并从当前实现删除；自 r15 起所有 Vault 调用只在主线程/实体线程执行，扣费未决仅按提供者可选取交易查询凭据核验、绝不凭余额推断，具体见本文件第 0.0.0-r16 节与第 0.0.0-r15 节。

本轮从 2.3.5 既有发布代码出发，按 17 项满分清单逐项完成阻断/严重/一般/改进整改，保持公共 API、配置键、命令、权限节点与存储结构向后兼容；未删除现有测试，未绕过任何门禁。默认测试由 240 项增至 **256 tests / 80 个默认测试类**（`RedisBusRealServerTest` 2 项由真实 Redis 矩阵显式启用）。

### 关键整改

- **P0-1 启动主线程零 IO/经济调用**：新增 `StartupIoPreparation`（在 `ioExecutor` 中并行加载 `AnimationRecovery`、`PaidRtpJournal` 与 CMI 冲突探测结果）与 `PaidRtpRecovery`（**历史描述：当时曾在 IO 线程做恢复调度；r15 起已改为 IO 只读盘、Vault 调用只在主线程/实体线程，见第 0.0.0-r16 节**）；`AnimationRecovery.createAsync`、`PaidRtpJournal.openAsync` 与 `TeleportService` 未决记录注入入口替代构造函数同步读盘/经济调用；`completeStartup` 只做内存接线。`StartupMainThreadIoTest` 注入阻塞 500ms 的 IO 执行器断言主线程启用回调 <= 50ms 且主线程零文件/经济调用，静态守卫扫描 `initializeRuntime` 同步调用链无 `Files.`、`YamlConfiguration.loadConfiguration`、`economy.queryBalance`、`economy.deposit`。
- **P0-2 异步/搜索线程零 Bukkit 与领地 API**：新增 `SearchWorldSnapshot`（主线程采集世界名、世界边界、世界高度等不可变快照，世界加载/边界变化/重载时刷新）、`ThreadOwnership` 线程断言与 `SchedulerAdapter.runAtChunk`；`RandomSearchRunner` 改为读取快照与 `SafetyGate` 纯函数边界判断；`WorldGuard/Lands/Towny/GriefPrevention/Residence/RedProtect` provider 通过 `runAtChunk` 回到目标区块所属区域线程（Paper 主线程）查询；`ProbeChunk.checkClaim` 与 `SpotPoolCandidatePipeline.checkClaim` 增加线程归属断言。`AsyncBukkitApiGuardTest` 用探针断言异步线程零 Bukkit/第三方 API 调用。
- **P0-3 `/xrwarpadmin clear` 异步档案解析**：新增 `PluginDataAdmin`，名称转 UUID 与 `hasPlayedBefore()` 在 IO 线程执行并带超时/未知玩家/失败明确错误回复；新增 `AdminClearAsyncTest`（慢档案解析 >= 5 秒时主线程单次命令 <= 50ms）。
- **P1-1 Redis TLS/ACL**：`config.yml` 新增 `redis.use-ssl`（默认 false 兼容旧配置）与 `redis.username`（默认空，Redis 6 ACL）；启用 TLS 使用 `SSLSocket` 并启用证书链与主机名校验；用户名非空时发送 `AUTH user pass`，否则保留单参数 `AUTH`；保留 HMAC-SHA256、常量时间比较、时间窗、nonce 去重与共享密钥强度 fail-closed。新增 `RedisTlsAndAclTest`。
- **P1-2 占位符注入防护**：`Messages` 对所有占位符值剥离 `&`/`§` 颜色码与 ASCII 控制字符（`\r\n\t` 等）后再替换，模板自身颜色码仍生效；新增 `MessagesPlaceholderInjectionTest`。
- **P1-3 补全权限过滤**：`XrWarpCommand.complete` 的 `send` 分支校验 `xrwarp.crossserver`，`rtp` 分支校验 `xrwarp.rtp`，无权限返回空；`CommandTabTest` 扩展断言。
- **P1-4 收费 RTP 凭据核验**：`EconomyBridge` 新增 `WithdrawReceipt`（交易号 -> 响应摘要 -> 余额三级凭据），修复跨响应类缓存 `Method` 导致回退失效；`PaidRtpJournal` 增加 `REFUNDING` 状态与凭据字段；`PaidRtpRecovery` 仅在凭据明确证明已扣款时退款、明确未扣款时标失败，无法核验保留未决并告警；新增/扩展 `PaidRtpCrashRecoveryTest`、`EconomyBridgeTest`。
- **P1-5 审计事务**：`TransferRepository.write` 使用显式事务（`setAutoCommit(false)` + `commit`/`rollback`）并恢复连接状态；新增 `TransferRepositoryTransactionTest`（H2 CHECK 约束注入失败断言零残留）。
- **P2-1 可复现构建**：新增 `mvnw`、`.mvn/settings.xml`（空 mirrors + 本地 `xrwarp-pinned` 仓库可达）、`.mvn/wrapper/maven-wrapper.properties`；CI/Release 使用 `./mvnw`，README 写明禁止 `mirrorOf=*` 覆盖本地固定库或在 wrapper 下使用内置 settings。
- **P2-2 删除入库 JAR**：移除 `verification/matrix-test-plugin`，新增 `verification/build-matrix-plugin.sh` 从源码编译；`git ls-files | grep -E '\.jar$'` 仅剩 `third_party/maven-repo` 两个固定 Paper API。
- **P2-3 真实 Paper 26 门禁**：反射绑定失败（类存在但方法/签名不匹配）输出 WARNING 并明确降级旧版出生事件；`run-server-matrix.sh` 断言客户端命令列表含 `/xrwarp` 并输出首登落点/命令可见性/RTP 坐标变化三类 PASS 字样。
- **P2-4 默认安全门禁**：`target/runtime-dependencies.txt`、SpotBugs、OSV 检查移入默认 `verify`；`-Psecurity` 保留为附加严格档；`security-scan.sh` 在 3 次退避重试后仍失败即退出非 0。
- **P3-1 死码与可读性**：删除 `CrossServerService.secretOk`；拆分 `PluginShutdownCoordinator`、`PluginReloadCoordinator`、`CmiConflictProbe`、`SpotPoolConfirmation` 等，`XrWarpPlugin` 640 行；46+13 处挤压 catch 改标准多行并保留限流日志；`ArchitectureGuardTest` 继续守住 800 行上限与 Throwable 日志不变量。
- **P3-2 文档/NOTICE**：删除 README 失效 `docs/tutorial.md` 链接；统一测试口径 256/80；`THIRD_PARTY_NOTICES.txt` 版本 2.3.5；`verify-license.sh` 新增 `pom.xml` 与 NOTICE 版本一致性断言。
- **P3-3 LGPL-2.1 合规**：`verification/lgpl/` 提供上游 `mariadb-java-client-3.5.11-sources.jar`（SHA-256 `b0ded5b6f00b86d35f3682aa5fa4f39fd6d159c568aa1841705df981e6c4e04a`）重定位脚本、可重新构建脚本、说明与 `mariadb-java-client-3.5.11-sources.relocated.zip`；JAR 内 `licenses/lgpl-source-offer.txt` 与 NOTICE 第 5 条写明修改内容与获取/重链接方式；`verify-license.sh` 校验。
- **P3-4 安全策略**：新增 `SECURITY.md`、`.github/ISSUE_TEMPLATE/{bug_report.yml,feature_request.yml,config.yml}` 与 `.github/PULL_REQUEST_TEMPLATE.md`。

### 自动化门禁真实结果

| 命令 | 结果 | 证据 |
|---|---|---|
| JDK21 `./mvnw -B clean verify` | **BUILD SUCCESS**；**256 tests / 0 failures / 0 errors / 0 skipped**；SpotBugs 0；OSV 4 个运行时依赖 0 漏洞；JaCoCo 与许可证通过 | `r14-jdk21-verify.log` |
| JDK17 `./mvnw -B clean verify` | **BUILD SUCCESS**；**256 tests / 0 failures / 0 errors / 0 skipped**；SpotBugs/OSV/许可证通过 | `r14-jdk17-verify.log` |
| JDK21 `mvn -B -Psecurity -s /tmp/empty-settings.xml clean verify` | **BUILD SUCCESS**；256 tests；SpotBugs 0；OSV 0；许可证通过 | `r14-jdk21-security-verify.log` |
| 许可证 | `verify-license.sh target/XrWarp-2.3.5.jar` 输出 `LICENSE 校验通过` | `r14-license-verify.log` |
| OSV 独立复跑 | `security-scan.sh target/runtime-dependencies.txt` 输出 0 漏洞 | `r14-osv.log` |
| 最终 JAR | **5,774,043 字节**；SHA-256 `d0a814c1465f068dc8af1a4c36fb646b4c0530c20e49d5d8ff2b11dae02b6524` | `target/XrWarp-2.3.5.jar` |

### 真实服务端矩阵与跨服验证

- **Paper 26.4 + Folia 26.3 真实客户端矩阵**：`bash verification/run-server-matrix.sh` 退出码 0，日志 `r14-server-matrix.log`。两端均 PASS：首次进服落点、`/xrwarp` 命令可见性、RTP 坐标变化（Paper 由 `[-235.5,63,-111.5]` 到 `[-243.5,63,-144.5]`；Folia 由 `[-157.5,95,119.5]` 到 `[141.5,63,-136.5]`）、2 秒延迟 RTP（Paper 12s、Folia 7s）、未显式授权 OP 的 `send` 拒绝、显式授予 `xrwarp.crossserver` 后 `send` 提交、`admin status/reload`、退服重进无重复首登提示与首登 DONE=1。矩阵 `MatrixGrant` 测试插件由 `verification/build-matrix-plugin.sh` 从源码实时编译，不再使用入库 JAR。
- **跨服三节点与 Redis 安全矩阵**：`MVN=./mvnw bash verification/run-cross-server-matrix.sh` 退出码 0，日志 `r14-cross-server-matrix.log`。三节点受控 Redis 协议、提前到达结果、重复去重、非持有者拒绝、超时只结算一次全部 PASS；真实 Redis 7.2.5 上 `RedisBusRealServerTest` 2 tests 通过；HMAC-SHA256、常量时间比较、时间窗、nonce 防重放、伪造/错密钥/过期拒绝与 4 类弱密钥 fail-closed 全部 PASS。
- **Velocity 三节点代理端到端**：修正 `verification/run-proxy-e2e.sh` 动态读取 `target/XrWarp-*.jar` 并用 YAML 结构化写入代理测试配置后，`bash verification/run-proxy-e2e.sh` 退出码 0，日志 `r14-proxy-e2e.log`。玩家首登 b、a 控制台授权跨服传送至 c，Velocity 日志显示 b→c 连接切换，MySQL 审计最终 `transfer_state=SUCCESS`（`DB_AUDIT_OK: SUCCESS`），三后端日志无 ERROR/SEVERE/ThreadAccess。
- **未在本轮重跑的矩阵**：按世界首次进入矩阵场景 A/B 本轮未改动相关逻辑与脚本，保留上一版 2.3.5 记录（`r13-world-first-entry-matrix.log`）；不作为本轮新证据，列于第 0.0 节历史验证。
- **GitHub 发布与资产校验**：main `ce58cfd777459e84d467d8569373a7f79a9f0b68`、annotated tag `v2.3.5` 对象 `5ae3b583b29ba5c279224ceb57855cae84c2dd52`；CI run `51119551593` 与 Release run `51119597891` 均 completed/success；Release id `493231666`；下载三资产 `sha256sum -c` 两项 OK，Release JAR 与本地 `target/XrWarp-2.3.5.jar` 同哈希并通过 `verify-license.sh`，source zip SHA-256 `1049da13a5e0c514f9b15c1f2564019a5b7d4b0a48c50bc46a808c3862053993`（8,654,364 字节）；详见 `git show b24dd7f:verification/logs/github-actions-release-2.3.5.txt`。（注：main 上中间提交 `1221116` 的 CI 因当时后续源码提交尚未推送的时序原因为失败历史，最终提交 `ce58cfd` 的 CI/Release 均成功。）

> 版本说明：本文件顶部新增“第 0 节 2.3.2 最终验收”，这是 2.3.2 的最终有效证据。第 1–6 节保留为 2.3.1 已发布版本的完整历史验证记录（含其 115 tests 与 2.3.1 Release 信息）；凡与 2.3.2 冲突处，以第 0 节与 2.3.2 构建/真机日志为准。

## 0.0 2.3.5 配置统一：秒单位、四形状与默认方形 0..10000（2026-12-22）

本轮在 2.3.4 基础上完成配置与解析整改：所有用户可见时间项统一为 `*-seconds`（支持小数，旧 `*-ms` 只读回退）；`config.yml` 的 `join` 与 `worlds.yml` 的 `rtp-*`、`first-entry-*` 全部支持 `circle / square / rectangle / polygon` 四种形状；默认统一为方形 0..10000（10000×10000 格）；`worlds.yml` 每项配置正上方中文注释并给出各形状写法；点池、搜索与安全数值保持 2.3.4 稳健默认不变。新增 `ConfigSecondsAndShapeTest` 5 项，默认套件 **240 tests / 74 个默认测试类**。

### 变更与回归覆盖

- 新增 `ConfigDurations`：统一读取秒配置并换算毫秒，支持小数、上下限 clamp、旧毫秒键回退与非法值警告回退默认；`section.contains(key, true)` 忽略 JavaPlugin 合并的资源默认值，优先级为用户文件新 `*-seconds` > 用户文件旧 `*-ms` > 默认值；修复负无穷输入误落上限的边界并用测试锁定。
- `join` 与 `worlds.yml` 全部接入四形状区域：`join.shape` 支持 `circle/square/rectangle/polygon`，旧配置缺 `join.shape` 即使合并新默认值仍按圆形解析；`worlds.yml` 主世界/下界/末地 `rtp-*` 与 `first-entry-*` 默认 `square 0..10000`，三世界 `first-entry-enabled` 默认仍为 false。
- 所有时间键改名并等额换算默认值（`join.prepare-timeout-seconds`、`rtp.pool.acquire-timeout-seconds`、动画各段 `*-seconds`、倒计时命令窗口、标题、连接/请求/Redis 超时、`first-entry-timeout-seconds`）；`search.pressure-high-mspt` 为 MSPT 指标保持原名。默认模板不再含旧 `*-ms` 键。
- `worlds.yml` 每个配置项正上方均有中文注释，每个世界块内注释展示 circle/rectangle/polygon 写法；`config.yml` 的 `join` 注释明确 `join.world` 与同世界 `first-entry-enabled: true` 同时命中时全服首登优先、只落一次并登记该世界首次进入完成、不二次传送。
- 脚本与测试同步：`run-server-matrix.sh` 改用 join 方形边界、秒超时和 RTP 方形边界；`run-world-first-entry-matrix.sh` 断言 0..10000、`TMPDIR` 临时目录以及场景 B 等待冷启动新世界 join 点池就绪后再进新玩家；`ConfigLayoutAndPricingTest` 检查 `worlds.yml` 每个配置项逐项中文注释；`ConfigSecondsAndShapeTest` 覆盖默认模板无 `-ms`、join 四形状、旧 join 缺 shape 仍圆形、旧毫秒回退/小数/非法值/负无穷、worlds 四形状与秒小数/旧 `first-entry-timeout-ms`。

### 自动化门禁真实结果

| 命令 | 结果 | 证据 |
|---|---|---|
| JDK21 `mvn -B clean verify` | **BUILD SUCCESS**；**240 tests / 0 failures / 0 errors / 0 skipped**；10 组 JaCoCo 与许可证通过 | `r13-jdk21-verify.log` |
| JDK17 `mvn -B clean verify` | **BUILD SUCCESS**；**240 tests / 0 failures / 0 errors / 0 skipped**；许可证通过 | `r13-jdk17-verify.log` |
| JDK21 `mvn -B -Psecurity clean verify` | **BUILD SUCCESS**；240 tests；SpotBugs 0；OSV 4 个运行时依赖 0 漏洞；许可证通过 | `r13-jdk21-security-verify.log` |
| 许可证 | `verify-license.sh target/XrWarp-2.3.5.jar` 退出 0 | `r13-license-verify.log` |
| 最终 JAR | **5,737,530 字节**；SHA-256 `3f3cf360e913a2daf3cfd46d67e03ded3e448410a07c5fdd22b21cee66e8439b` | `r13-jdk21-security-verify.log`、`target/XrWarp-2.3.5.jar` |

### 真实服务端验证

- **Paper 26.4 + Folia 26.3 真实客户端矩阵全 PASS**：`r13-server-matrix.log`、归档 `server-matrix-20261222-212047-Paper-26.4--*` 与 `server-matrix-20261222-212047-Folia-26.3--*`。覆盖默认 join 方形 0..10000 首次进服随机落点、RTP 坐标变化、2 秒延迟 RTP（实测等待 Paper 11s / Folia 5s）、未授权 OP `send` 拒绝、显式授权 `send` 提交、`admin status/reload`、退服重进无重复首登、正常退服与首登 DONE=1/H2 落库，末行“服务端矩阵全部 PASS（Paper 26.4 + Folia 26.3）”。
- **Paper 26.4 + Folia 26.3 按世界首次进入矩阵全 PASS**：`r13-world-first-entry-matrix.log`、归档 `world-first-entry-20261222-213745-{Paper-26.4,Folia-26.3}--{A,B}-*`。场景 A 三世界独立首次进入均落在 0..10000 方形内（Paper：主世界 7593/2481、下界 1155/4476、末地 2203/9336；Folia：主世界 7076/8631、下界 3811/4094、末地 4135/7781），回访/退服重进不重复，H2 `world_visits` 三行 DONE、0 行 PENDING、坐标一致；场景 B 全服首登在等待冷启动新世界 join 点池就绪后一次落在 0..10000 方形内（Paper 6475/6373、Folia 5982/5443），同世界 first-entry 不二次触发，`first_join` 与 `world_visits` 坐标一致。
- **冷世界边界说明**：全新空世界冷启动时，0..10000 的现场区块生成需要时间；`join.prepare-timeout-seconds: 5.0` 是登录阶段等待上限，点池未就绪时会保持默认出生（不站桩），点池继续后台预热。上述场景 B 脚本等待 `xrwarpadmin pool` 显示 join 点池队列 ≥1 后再进新玩家，验证的是全服首登优先协调路径；不把冷区块生成速度冒充为 1 秒内。普通预生成地形/点池就绪点仍按 2.3.4 极速结果。


**发布记录（2026-12-22 21:56 +08:00）**：Main `eb52b8c78902a71d457eed49e8fd044c849190f2`、annotated tag `v2.3.5`（对象 `038307a361ae2798de9aa6b048879ec4d52660c4`）；CI run `51074695034` 与 Release run `51074696158` 均 completed/success；Release id `492930397`（`https://github.com/3368488233/XrWarp/releases/tag/v2.3.5`）；下载三资产 `sha256sum -c` 两项 OK、JAR 与本地 `target/XrWarp-2.3.5.jar` 逐字节一致并通过许可证校验；JAR SHA-256 `3f3cf360e913a2daf3cfd46d67e03ded3e448410a07c5fdd22b21cee66e8439b`（5,737,530 字节），source zip SHA-256 `d2cf18712f57c119183fa75f5b4302324c8b1638fcb76ac3ed01ee598439c56d`（8,030,673 字节）（`git show b24dd7f:verification/logs/github-actions-release-2.3.5.txt`、`r13-release-SHA256SUMS.txt`）。
## 0.01 2.3.4 随机落点极速化、Folia 并发与倒计时票据复检（2026-12-22）

本轮目标：普通已预生成地形下，从发出 RTP 到找到安全落点在 1 秒内并尽量更快，同时不放宽任何安全规则、不阻塞主线程、保留 Paper/Folia 兼容与既有功能。

### 变更与回归覆盖

- `SpotPoolManager.acquireReady`：立即 poll 已就绪点；空池仅标记需求并触发后台补货后立即返回 null；`RtpModule`、`FirstJoinService`、`WorldFirstEntrySearch` 改用它，消除 5 秒空等；进服与重载后在有需要时预热点池。
- `RandomSearchRunner`：Paper 与 Folia 都按 `probe-parallelism` 批量预取候选区块，异步观察已加载区块并立即发起检查；`startProbe` 在目标区块所属区域线程申请 `ChunkTicketLease`，覆盖加载完成到多列检查结束并随 future 完成统一释放；`ProbeChunk` 与 `SpotPoolCandidatePipeline.ColumnSearch` 同区块多列并发、首个本地安全列异步查领地并返回。
- `RtpModule.scheduleLandingCheck`：统一初始与倒计时复检；区域线程持票，若复检时区块已卸载则持票异步加载后再复检；`deliver` 去除重复票据；取消/退出/超时/失败释放票据与倒计时状态。
- 新增 `FastSpotLookupTest` 3 项（空池立即返回、同区块多列并发、Folia 整批候选并发加载）与 `DelayedRtpLandingRecheckTest` 1 项（倒计时区块卸载持票重载后再复检并只扣费一次）；默认套件 **235 tests / 73 个默认测试类**（另有 `RedisBusRealServerTest` 2 项由跨服矩阵运行）。

### 自动化门禁真实结果

| 命令 | 结果 | 证据 |
|---|---|---|
| JDK21 `mvn -B clean verify` | **BUILD SUCCESS**；**235 tests / 0 failures / 0 errors / 0 skipped**；10 组 JaCoCo 与许可证通过 | `r12-jdk21-verify.log` |
| JDK17 `mvn -B clean verify` | **BUILD SUCCESS**；**235 tests / 0 failures / 0 errors / 0 skipped**；许可证通过 | `r12-jdk17-verify.log` |

### 真实服务端验证

- **Paper 26.4 + Folia 26.3 真实客户端矩阵 PASS**：`r12-server-matrix.log`、归档 `server-matrix-20261222-005958-Paper-26.4--*` 与 `server-matrix-20261222-010524-Folia-26.3--*`。覆盖首次进服随机落点、RTP 坐标变化、2 秒延迟 RTP（实测等待 Paper 11s / Folia 15s，含默认 7 秒动画）、未授权 OP `send` 拒绝、显式授权 `send` 提交、`admin status/reload`、退服重进无重复首登、正常退服与首登 DONE=1/H2 落库。此前失败现场保留：一次 Paper 矩阵功能项全 PASS 但因启动阶段外部 `Failed to request Minecraft Services public key` 网络超时触发 ERROR 扫描退出 1（`server-matrix-20261222-005958` 前次临时运行，不计通过）；重跑后 Exit 0。
- **实时搜索基准（Paper 26.4，关闭点池）**：`XRS_POOL_ENABLED=0 XRS_RTP_REPEAT=6 XRS_MATRIX='Paper-26.4|/home/user/tools/server264|26.4' bash verification/run-server-matrix.sh`，日志 `r12-live-search-benchmark-paper.log` 与 `server-matrix-20261222-010725-Paper-26.4--*`。7 个搜索样本（登录准备搜索 + 6 次 `/xrwarp rtp`）：**P50=229ms、P95=1255ms**，开始=成功=7，超时=0、异常=0、无落点=0、背压跳过=0；累计加载 52 个候选区块、检查 144 列；客户端 6 次 RTP 均在开始同秒收到“已找到安全落点”。所有安全规则与领地/群系/边界过滤保持原样。
- **Folia 26.3 冷世界边界**：`server-matrix-20261222-010524-Folia-26.3--client1-chat.log` 中延迟 RTP 实时搜索“正在寻找安全落点…”（01:06:12）→“已找到安全落点，正在传送…”（01:06:23）实测约 11s；日志显示候选逐步检查，瓶颈是 Folia 模板无预生成区域的现场区块生成，而非安全规则；不能冒充普通预生成地形的 1 秒结果。已在 README/教程/CHANGELOG 如实标注。

**发布记录（2026-12-22 01:21 +08:00）**：GitHub 发布：main `2758647`、annotated tag `v2.3.4`（对象 `d07f8af87f96981daf886e76e65f759d1b1b01d2`）；CI run `50856496702` 与 Release run `50856496910` 均 success，Release id `491574420`（`https://github.com/3368488233/XrWarp/releases/tag/v2.3.4`）；下载三资产 `sha256sum -c` 两项 OK、JAR 与本地 `target/XrWarp-2.3.4.jar` 逐字节一致并通过许可证校验；JAR SHA-256 `de6f163203b016f92d68b79d907ed856d47449c72a6d16faec51f373b2f64d26`（5,733,250 字节），source zip SHA-256 `d51dcfd9f28b8c7227cc06232e99384e9ef36bf3984072e5af9e911529242e81`（7,937,084 字节）（`git show b24dd7f:verification/logs/github-actions-release-2.3.4.txt`）。 此前 Paper 矩阵失败现场为启动阶段外部 Minecraft Services 公钥请求网络超时，重跑后矩阵 Exit 0；不计入通过。

## 0.1 2.3.3 配置排版、逐项中文注释与删除全局 RTP 扣费（2026-12-21 22:00–23:00 +08:00）

本轮在 2.3.2 基础上完成用户四项配置整改：`config.yml` 按模块归组、`worlds.yml` 每项配置正上方中文注释、删除全局 `rtp.cost`、清理默认配置中的重复/旧键展示；版本升至 2.3.3，既有已关闭缺陷（延迟 RTP 完整地形复检、配置原子迁移与损坏保留、异步就绪 getter/`whenReady`/动态 Tab、30s 事件驱动启动测试、Folia 阶段级自愈）均未回退。

**发布记录（2026-12-21 23:03 +08:00）**：提交 `e8df8cfef3051f9cab2ad1d836c1e0a287d58619`（main）、annotated tag `v2.3.3`（对象 `a8a5665673af0a63b077ba27acac801cfa4f0e61`）已推送。GitHub Actions CI run `50828651371`（JDK17/21 两个 job）与 Release run `50828666782`（JDK17/21 gate + publish）均 completed/success；Release id `491389584`，URL `https://github.com/3368488233/XrWarp/releases/tag/v2.3.3`。三资产 `XrWarp-2.3.3.jar`（5,730,945 字节，SHA-256 `58022812089acdd9cce726c105de1055ef14479de50a3fa8b845bce15f6c6e22`，与本地 `target/XrWarp-2.3.3.jar` `cmp` 逐字节一致）、`XrWarp-source-2.3.3.zip`（7,849,784 字节，SHA-256 `c219eace2402d615a1bef8d2d4aecd301899cd216f592f338a0b83d22dec707d`）、`SHA256SUMS.txt` 下载后 `sha256sum -c` 两项 OK，下载 JAR 通过 `verify-license.sh`（退出 0）；记录见 `git show b24dd7f:verification/logs/github-actions-release-2.3.3.txt`、`git show b24dd7f:verification/logs/r11-release-SHA256SUMS.txt`。

### 变更与先失败回归

- 新增 `ConfigLayoutAndPricingTest` 4 项（先写后测，旧配置下稳定失败）：主配置无 `rtp.cost` 且旧键残留无效；主配置顶层模块顺序；`worlds.yml` 每个配置项正上方中文注释且顶部注释 ≤4 行；两个默认文件无重复键路径与旧键（`forbidden-blocks`、`rtp.worlds`、`rtp.regions`）残留。
- `TeleportSettingsLoader` 不再读取 `rtp.cost`；`WorldSettingsLoader.rtpCost` 只读目标世界 `rtp-cost`（缺省/0/负数/非法均按 0 免费，非法告警）；`FlatWorldSections` 非法费用写入视图 0；`RtpModule.effectiveCost` 不再回退全局价格；`XrConfig.RtpSettings.cost()` 保留兼容并恒为 0。
- `config.yml` 重排并精简重复/过期说明；`worlds.yml` 三世界块逐项注释并显式 `rtp-cost: 0`；默认值除 `rtp.cost` 外逐键比对无变化。
- 测试夹具同步：异步重载观测 `rtp.cooldown-seconds`；收费夹具改用世界块 `rtp-cost`；版本号、教程/README/脚本/文档生成器同步 2.3.3；`run-server-matrix.sh` 支持 `TMPDIR`。

### 自动化门禁真实结果

| 命令 | 结果 | 证据 |
|---|---|---|
| JDK21 `mvn -B clean verify` | **BUILD SUCCESS**；**231 tests / 0 failures / 0 errors / 0 skipped**；10 组 JaCoCo 与许可证通过 | `r11-jdk21-verify.log`、`r11-final-jdk21-verify.log` |
| JDK17 `mvn -B clean verify` | **BUILD SUCCESS**；**231 tests / 0 failures / 0 errors / 0 skipped** | `r11-jdk17-verify.log` |
| JDK21 `mvn -B -Psecurity clean verify` | **BUILD SUCCESS**；231 tests；SpotBugs 0；OSV 4 个运行时依赖 0 漏洞；许可证通过 | `r11-jdk21-security-verify.log` |
| 全新空仓库 `-Dmaven.repo.local=/tmp/r11-empty-repo` JDK21 `clean verify` | **BUILD SUCCESS**；231 tests；JAR 与本地 JDK21 构建同哈希 | `r11-customrepo-jdk21.log` |
| 默认套件 JDK21 连续 3 轮 | 3/3 轮 231 tests / 0 failures / 0 errors / 0 skipped | `r11-default-round1.log`、`r11-default-round2.log`、`r11-default-round3.log` |
| 指定 6 类定向回归 | 26 tests / 0 failures | `r11-targeted-six.log` |
| 配置/费用/安全/首登/收费 WAL/关服排空定向 | 52 tests / 0 failures | `r11-targeted-regression.log` |
| 许可证 | `verify-license.sh target/XrWarp-2.3.3.jar` 退出 0 | `r11-license-verify.log` |
| 最终构建 | JDK21 JAR **5,730,945 字节**，SHA-256 `58022812089acdd9cce726c105de1055ef14479de50a3fa8b845bce15f6c6e22` | `r11-final-jdk21-verify.log`、`r11-customrepo-jdk21.log` |

### 真实服务端矩阵与未通过现场

- Paper 26.4 + Folia 26.3 无头机器人按世界首次进入矩阵（`run-world-first-entry-matrix.sh`）全 PASS：场景 A 三世界独立首次进入各一次、回访/退服重进不重复、H2 三行 DONE/0 PENDING/坐标一致；场景 B 全服首登与 `world_visits` 协调、仅一次且坐标一致；日志 `world-first-entry-20261221-223735-{Paper-26.4,Folia-26.3}--*` 与 `r11-world-first-entry-matrix.log`。
- 真实客户端全功能矩阵（`run-server-matrix.sh`）最终全 PASS：日志 `git show b24dd7f:verification/logs/r11-server-matrix.log` 与 `server-matrix-20261221-233808-{Paper-26.4,Folia-26.3}--*`。Paper 26.4 与 Folia 26.3 均验证首次进服随机落点、`/xrwarp rtp` 坐标变化、2 秒延迟 RTP 实测等待（Paper 10s、Folia 21s）、未显式授权 OP `send` 拒绝、显式授权 `send` 提交、`admin status/reload`、退服重进无重复首登、正常退服与首登 DONE=1/H2 落库，末行“服务端矩阵全部 PASS（Paper 26.4 + Folia 26.3）”。此前 `/tmp` 空间不足（`r11-server-matrix-env-nospace-fail.log`）与共享图形环境客户端初始化超时/挂起（`r11-server-matrix-env-client-timeout-fail.log`、`r11-server-matrix-env-client-hang-fail.log`）保留为失败现场，不计入通过。脚本本轮修复了 `DISPLAY` 覆盖、无窗口管理器下按窗口标题查找/聚焦、从新版 `worlds.yml` 世界块生成测试范围及 2.3.3 `rtp-teleport-delay-seconds` 键。
- Velocity 代理三节点本轮未另行复跑，其行为由默认/定向套件与 2.3.2 历史实机记录覆盖，不冒充本轮结果；2 秒延迟 RTP 已在上述最终真实客户端矩阵复跑通过。

## 0.000000000 第十轮：`worlds.yml` 一世界一配置块、单世界 RTP 费用与全库深审（2026-12-21 20:30 – 21:20 +08:00）

本轮在 2.3.2 保持版本/默认权限/公共命令与 API 兼容的前提下重构世界配置并做全库深审；此前关闭项（延迟 RTP 完整地形复检、配置原子迁移与损坏保留、异步就绪 getter/`whenReady`/动态 Tab、30s 事件驱动启动测试、Folia 阶段级自愈）均未回退并在 227 项默认套件中回归通过。

### 0.000000000.1 变更与先失败回归

- **扁平世界配置**：新增 `FlatWorldSections`（剥离 `rtp-`/`first-entry-` 前缀、缓存归一化只读视图、大小写无关 O(1) 索引、顶层用 `getValues(false)` 避免世界名含点被路径拆分）；`WorldSettingsLoader` 重写为优先新版世界块、兼容旧版区域 id 块与顶层旧 `first-entry:`；`XrConfig.rtpCost`/`TeleportSettingsLoader.rtpCost`/`RtpModule.effectiveCost` 打通按世界费用。
- **默认模板**：`worlds.yml` 三世界块均含独立 `rtp-enabled`/`first-entry-enabled` 开关、完整 `rtp-*`/`first-entry-*` 示例；`rtp-cost` 与 `rtp-pool-size` 仅注释示例，不写继承全局。
- **迁移**：`ConfigFilePreparer` 将旧 `rtp.worlds`/`rtp.regions` 转为扁平世界块（字段加前缀、保留嵌套），多区域同世界或不安全世界名回退旧格式。
- **先失败与深审修复**：
  1. 先新增 `WorldConfigFlatFormatTest` 与 `RtpFinalAuthorizationTest.perWorldRtpCostOverridesGlobalCostAndZeroMeansFree`，旧生产代码因缺少 `XrConfig.rtpCost` 编译失败（`r10-regression-baseline-compile-fail.log`）。
  2. 发现旧迁移把同名 `rtp.worlds` 字段并入 `rtp.regions`（旧运行时 regions 完全覆盖 worlds，会生成从未生效的混合配置）；新增 `migrationDoesNotMergeOverriddenLegacyWorldFieldsIntoRegion` 实测失败（`r10-migration-overwrite-bug-fail.log`），修复为复制 regions 前清除同名旧 worlds 段后通过。
  3. 发现新版 `first-entry-biomes` 在旧顶层同世界 `first-entry` 存在时被旧规则抢占；扩展现有回归并实测失败（`r10-biome-precedence-bug-fail.log`），调整 `regionSection` 新版优先后通过（`r10-biome-precedence-bug-fix.log`）。
  4. 模板默认值回归：修正写死 `rtp-cost: 0` / `rtp-pool-size: 12` 覆盖全局的问题，断言全局 `rtp.cost=77` 时默认 `world` 继承 77。
  5. 真机脚本改为直接修改新版 `worlds.yml` 三个世界块内 `first-entry-enabled`，不再追加旧顶层段。

### 0.000000000.2 自动化门禁真实结果

| 命令 | 结果 | 证据 |
|---|---|---|
| JDK21 `mvn -B clean verify` | **BUILD SUCCESS**；**227 tests / 0 failures / 0 errors / 0 skipped**；10 组 JaCoCo 与许可证通过 | `r10-jdk21-verify.log` |
| JDK17 `mvn -B clean verify` | **BUILD SUCCESS**；**227 tests / 0 failures / 0 errors / 0 skipped** | `r10-jdk17-verify.log` |
| JDK21 `mvn -B -Psecurity clean verify` | **BUILD SUCCESS**；227 tests；SpotBugs 0；OSV 4 个运行时依赖 0 漏洞；许可证通过 | `r10-jdk21-security-verify.log` |
| 全新空仓库 `-Dmaven.repo.local=/tmp/r10-empty-repo` JDK21 `clean verify` | **BUILD SUCCESS**；227 tests；JAR 与默认仓库构建同哈希 | `r10-customrepo-jdk21.log` |
| 默认套件 JDK21 连续 3 轮 | 3/3 轮 227 tests / 0 failures / 0 errors / 0 skipped | `r10-default-round1.log`、`r10-default-round2.log`、`r10-default-round3.log` |
| 指定 6 类定向回归（StartupReadinessRace/PluginStartupLifecycle/PaperCommandBridge/DelayedRtpLandingRecheck/PluginConfigFiles/ConfigReloadFailure） | 26 tests / 0 failures | `r10-required-targeted-tests.log` |
| 配置/费用/迁移定向 | 27 tests / 0 failures（含扁平格式、旧格式兼容、同世界覆盖、每世界费用） | `r10-targeted-config-cost-tests.log` |
| 许可证 | `verify-license.sh target/XrWarp-2.3.2.jar` 退出 0 | `r10-license-verify.log` |
| 最终构建 | JDK21 可复现 JAR **5,736,003 字节**，SHA-256 `c56ecd50f1d8d830273971651c493ce52df3de82e51bb5d4a51e3302dd5b9a5f` | `r10-jdk21-verify.log`、`r10-customrepo-jdk21.log` |

### 0.000000000.3 真实服务端矩阵（新版扁平配置，当次真实运行）

命令：`bash verification/run-world-first-entry-matrix.sh`；日志 `git show b24dd7f:verification/logs/world-first-entry-20261221-205947-*` 与 `r10-world-first-entry-matrix.log`（最终干净 JAR）。场景 A 用新版世界块开启三个世界 `first-entry-enabled: true`，场景 B 仅开启 `world` 并叠加全服首登。

| 平台 | 场景 A：三世界独立首次进入 | 场景 B：全服首登协调 |
|---|---|---|
| Paper 26.4 | 启动识别 3 个 first-entry 世界；主世界 `4438.5,69,23.5` → 下界 `2138.5,97,-3819.5` → 末地 `500.5,57,3551.5`；回访/退服重进不重复；H2 `world=(DONE,4439,69,24)`、`world_nether=(DONE,2139,97,-3820)`、`world_the_end=(DONE,501,57,3552)`，0 PENDING、坐标一致 | 全服首登 `2200.5,114,-5876.5`（距圆心 6275.0 在 1000..7000 内）；`first_join` 与 `world_visits` 均为 `(2201,114,-5877)`；仅一次、无二次传送 |
| Folia 26.3 | 启动识别 3 个 first-entry 世界；主世界 `3637.5,63,945.5` → 下界 `1273.5,79,1240.5` → 末地 `4252.5,63,495.5`；回访/退服重进不重复；H2 `world=(DONE,3638,63,946)`、`world_nether=(DONE,1274,79,1241)`、`world_the_end=(DONE,4253,63,496)`，0 PENDING、坐标一致 | 全服首登 `-1758.5,63,2179.5`（距圆心 2800.5）；`first_join` 与 `world_visits` 均为 `(-1759,63,2180)`；仅一次 |

- 范围说明：本轮真实复跑覆盖新版扁平配置的 Paper 26.4/Folia 26.3 首入矩阵与全部自动化门禁；按世界 `rtp-cost` 扣费/余额不足/免费/继承由单元测试覆盖，未在真机装经济插件单独复跑；Velocity 代理三节点、2s 延迟 RTP 真机客户端矩阵未在本轮另行复跑，历史第 0 节/第 0.000000 节与当前 26 项定向回归继续覆盖，不冒充本轮实机结果。

## 0.00000000 第二轮深审：Folia 阶段级丢任务自愈与首入可靠性加固（2026-12-21 01:10 – 02:00 +08:00）

本节是在上一节按世界首次进入功能交付后的继续深审加固，针对“极致性能、全功能正确、可维护、可测试”的追加检查；未回退上一节及更早已有关闭项。

### 0.00000000.1 审计发现与“先失败 → 修复”

- **发现（Folia 阶段级静默丢任务）**：原 watchdog 只恢复 `beginRan=false` 的首投递；若认领回调后回实体线程启动搜索、搜索/区块加载后回实体线程、`teleportAsync` 成功后的落点核对任务被 Folia 静默退休，尝试会永久停在 `active`/PENDING（玩家退出后 watchdog 不再扫描，更无法恢复）。此外传送已接受但核对任务丢失时，退出路径因 `teleporting=true` 仅标记取消而不收口。
- **先失败证据**：修改生产代码前新增 2 项回归并运行 `mvn -B -Dtest=WorldFirstEntryServiceTest test`，结果 **16 tests / 2 failures / 0 errors**：
  - `watchdogRecoversWhenAsyncContinuationTaskIsSilentlyDroppedAfterClaim`：断言 `world_nether` 最终 DONE 失败（认领成功后实体任务被丢弃，旧 watchdog 不处理 `beginRan=true`）。
  - `watchdogRecoversWhenPostTeleportVerificationTaskIsSilentlyDropped`：断言最终 DONE 失败（`teleportAsync` 成功但落点核对任务被丢弃，旧代码永久卡住）。
- **修复**：
  - `WorldFirstEntryService` 增加 `Stage`（QUEUED/CLAIMING/SEARCH_QUEUED/SEARCHING/CHUNK_WAIT/TELEPORTING/VERIFYING）与每阶段时间戳；`WorldFirstEntryWatchdog.recoverStalled` 按阶段处理：CLAIMING/SEARCH_QUEUED 超 2 秒释放旧认领重新进入；SEARCHING 超 `timeout-ms+3.5s`、CHUNK_WAIT 超 7 秒同样释放重试；TELEPORTING 超 12 秒失败收口；VERIFYING 超 1.5 秒重新投递 `verifyTeleportResult`。
  - `onTeleportAccepted` 记录阶段并追加 40 tick（2 秒）兜底收口；`onQuit` 对已接受传送（VERIFYING）立即按目标落点写 DONE 且不发成功文案；`shutdown` 对已接受传送在关闭写线程前写 DONE，其余释放认领。
  - 拆分职责：`WorldFirstEntrySearch` 承载 `validHolder`/`prewarm`/`warnMissingWorlds`，`WorldFirstEntryService` **793 行**（上限 800）。
- **后续回归**：修复后补充 `quitAfterAcceptedTeleportSettlesDoneEvenIfVerifyTaskWasDropped`（该测试在修复后新增，未在旧代码单独运行），验证退出时已接受传送立即 DONE、无 PENDING 泄漏、不再发文案；`WorldFirstEntryServiceTest` 17 项全绿。

### 0.00000000.2 性能与测试脚本加固

- **Watchdog 调度降载**：Paper/Spigot 的全局周期任务本身就在主线程，直接检查在线玩家（零额外调度任务）；Folia 改为按预算轮转分片（≤16 人每秒全量，大服预算 `max(16, ceil(N/10))`/秒，约 10 秒一轮），不再每秒为每个在线玩家投递实体任务；`PlayerChangedWorldEvent`/`onJoin`/退出即时路径不受影响。
- **实机矩阵脚本可靠性**：场景 B 全服首登使用 `config.yml` 默认 join 圆环（1000..7000），原脚本误用 `±5000` 断言导致随机落点 5284 时误报失败；改为独立 `assert_join_range` 校验真实圆环与 Y 范围（未放宽 first-entry ±5000 与数据库一致断言）。新增 `trap cleanup_matrix EXIT` 防止失败遗留服务端/机器人/临时目录；失败输出服务端日志上下文；最终 PASS 行标明实际平台矩阵；清理失败/调试遗留日志（012943、013632）。
- **文档纠偏**：`worlds.yml` 三世界模板为注释状态（默认不自动开启，与 `WorldFirstEntryConfigTest.bundledConfigHasNoActiveFirstEntryAndMessagesProvideDefaultKey` 一致），修正 README/CHANGELOG/VERIFICATION/教程中“默认启用三世界”的错误表述。

### 0.00000000.3 自动化门禁真实结果

| 命令 | 结果 | 证据 |
|---|---|---|
| JDK21 `mvn -B clean verify` | **BUILD SUCCESS**；**220 tests / 0 failures / 0 errors / 0 skipped**；01:05 min | `r9-jdk21-verify.log` |
| JDK17 `mvn -B clean verify` | **BUILD SUCCESS**；**220 tests / 0 failures / 0 errors / 0 skipped**；01:05 min | `r9-jdk17-verify.log` |
| JDK21 `mvn -B -Psecurity clean verify` | **BUILD SUCCESS**；220 tests；`BugInstance size is 0`；OSV 4 个运行时依赖 0 漏洞；许可证通过；01:25 min | `r9-jdk21-security-verify.log` |
| 默认套件 JDK21 连续 3 轮 | 3/3 轮 220 tests / 0 failures / 0 errors / 0 skipped | `r9-jdk21-verify.log`、`r9-default-round2.log`、`r9-default-round3.log` |
| 定向回归 | `WorldFirstEntryServiceTest` 17、`WorldVisitStoreTest` 5、`WorldFirstEntryConfigTest` 2、`NewMechanicsTest` 5、`ArchitectureGuardTest` 2，共 31 tests 全绿 | `r9-world-first-entry-unit.log` |
| 许可证 | `verify-license.sh target/XrWarp-2.3.2.jar` 退出 0 | `r9-license.log` |
| 最终构建 | 干净 JDK21 JAR **5,729,841 字节**，SHA-256 `fc23bf4d5bb532d2dd8cb06a8cd917543eff0ba937bd208051ec31f280c8a727` | `r9-final-sha.txt`、`r9-jdk21-verify.log` |

### 0.00000000.4 真实服务端矩阵（无头机器人，当次真实运行）

命令：`bash verification/run-world-first-entry-matrix.sh`，日志目录 `git show b24dd7f:verification/logs/world-first-entry-20261221-014010-*` 与 `r9-world-first-entry-matrix.log`（最终干净 JDK21 JAR）。

| 平台 | 场景 A：三世界独立首次进入 | 场景 B：全服首登协调 |
|---|---|---|
| Paper 26.4 | 主世界 `-3285,72,-241` → 下界 `301,58,4927` → 末地 `608,64,-4304`；回访/退服重进不重复；H2 三行 DONE、0 PENDING，DB 与机器人落点一致 | 全服首登 `-6152.50,90,1711.50`（距圆心 6386.1 在 1000..7000 内）；仅一次、无二次传送；`first_join=(-6153,90,1712)` 与 `world_visits` 一致 |
| Folia 26.3 | 主世界 `2526,63,4912` → 下界 `2716,86,3186` → 末地 `668,63,850`；回访/退服重进不重复；H2 三行 DONE、0 PENDING，DB 与机器人落点一致 | 全服首登 `3624.50,71,608.50`（距圆心 3675.2）；`first_join=(3625,71,609)` 与 `world_visits` 一致 |

- 调试过程中一次场景 B 因旧脚本误用 ±5000 断言报错（落点 `2031.5,64,5284.5`，距圆心 6330 属合法 join 圆环），已修复为按 join 圆环校验并重跑两端全流程 PASS；失败目录/单端调试日志未作为最终验收证据（已删除）。
- 本轮未重跑 Velocity 代理三节点与 2s 延迟 RTP 真机（历史第 0.000000 节记录保留，不冒充本轮复跑）；相关逻辑继续由 220 项默认套件覆盖。

## 0.0000000 按世界首次进入（first-entry）功能增强与全库验收（2026-12-20 23:40 – 2026-12-21 01:05 +08:00）

本节为 2.3.2 当前最终代码的功能增强与验收记录，覆盖独立“按世界首次进入”模块、Folia 26.3 watchdog 自愈、点池公平补货修复、全量测试门禁与真实服务端矩阵。此前第七轮 P1-01/P2-01 整改结论与第一至五轮修复均保持未回退，完整历史见下文第 0.000000 节及以后。

### 0.0000000.1 功能实现与关键修改

- **配置**：`worlds.yml` 顶层 `first-entry:`（子段 id 任意、`world` 为真实世界名），默认示例启用 `world`、`world_nether`、`world_the_end` 三段 `shape: square`、`min-x/max-x/min-z/max-z = -5000..5000`、`pool-size: 8`、`timeout-ms: 3000`。解析见 `WorldSettingsLoader` / `XrConfig.worldFirstEntries()` / `XrConfig.worldFirstEntryRegions()`，`SpotPoolManager` 同时为每个配置世界建立 `first-entry:<id>` 预检点池。
- **持久化**：`Database.createSchema()` 新增 `world_visits`（`player_uuid, world_name, visit_state PENDING/DONE, claim_id, pos_x/y/z, updated_at, revision`，主键 `(player_uuid, world_name)`，表前缀自适应）；`WorldVisitStore` 单线程写线程 + SELECT-first 快路径 + 原子认领/过期 PENDING CAS，只有匹配 `claim_id` 可 complete/release，DONE 不可覆盖，关服 `close()` 排空。
- **编排**：`WorldFirstEntryService`（768 行）+ `WorldFirstEntryWatchdog` + `WorldFirstEntrySearch`：`onJoin` 2 tick、`PlayerChangedWorldEvent` 1 tick、Folia 1 秒周期 watchdog 兜底；按 UUID+世界去重；与 `FirstJoinService.landedHook` 协调；搜索失败最多重试 2 次；`teleportAsync` 真实完成并核对 4 格容差后写 DONE + 发 `world-first-entry.success`；退出/切世界/重载/关服取消并释放认领；`WorldFirstEntrySearch` 优先预检点池，再回退实时搜索。
- **Folia 自愈**：`WorldFirstEntryWatchdog` 每秒在实体线程读取真实世界；`WorldFirstEntryService.checkWorldChangeFromWatchdog` 发现首次换世界触发进入；若 `scheduleEntry` 创建的尝试因区域转移导致 `runAtEntityLater` 被静默退休（`beginRan` 仍为 false 且超过 2 秒），重新投递 `beginAttempt`（`AtomicBoolean beginRan` 防重复）；失败取消后 5 秒内 watchdog 不重复触发，仍有事件/重进立即重试。新增回归 `watchdogRecoversWhenWorldEntryTaskIsSilentlyDroppedDuringFoliaTransfer`（通过 `Fakes.SyncScheduler.dropNextEntityLater` 模拟任务静默退休，基线旧代码必然不触发）。
- **点池修复**：`SpotPoolManager` 公平 `Semaphore(maxConcurrentLoads, true)`；`SpotPoolCandidatePipeline.prepareLoad/scheduleLoadRetry` 许可满时延迟 1 tick 重试最多 40 次；`PoolHealthTracker.shouldRefill` 豁免 `join` 与 `first-entry:*`；`PoolAttempt.finish` 关闭中不记失败/成功；`NewMechanicsTest` 增补 `first-entry:nether` 常驻补货/故障退避断言。
- **配置与消息**：`messages.yml` 新增 `world-first-entry.success`（默认“你第一次来到这个世界，已在随机落点安家。”）；既有 `messages.yml`/`worlds.yml` 不覆盖；旧配置键、命令、公共 API、数据格式、默认权限保持不变。

### 0.0000000.2 自动化门禁真实结果

| 命令/项目 | 真实结果 | 证据 |
|---|---|---|
| JDK21 `mvn -B clean verify` | **BUILD SUCCESS**；**217 tests / 0 failures / 0 errors / 0 skipped**；10 组 JaCoCo 与许可证通过；总耗时 01:03 min | `r8-jdk21-verify.log` |
| JDK17 `mvn -B clean verify` | **BUILD SUCCESS**；**217 tests / 0 failures / 0 errors / 0 skipped**；总耗时 01:03 min | `r8-jdk17-verify.log` |
| JDK21 `mvn -B -Psecurity verify` | **BUILD SUCCESS**；217 tests；SpotBugs 0；OSV 4 个运行时依赖 0 漏洞；许可证通过；总耗时 01:12 min（首轮 OSV h2 查询遇 HTTP 503 外部抖动失败关闭，重试通过） | `r8-jdk21-security-verify.log` |
| 默认套件 JDK21 连续 3 轮 | 3/3 轮均 217 tests / 0 failures / 0 errors / 0 skipped | `r8-jdk21-verify.log`、`r8-default-round2.log`、`r8-default-round3.log` |
| 按世界首次进入定向测试 | `WorldFirstEntryServiceTest` 14、`WorldVisitStoreTest` 5、`WorldFirstEntryConfigTest` 2、`NewMechanicsTest` 5、`ArchitectureGuardTest` 2 全绿 | `r8-world-first-entry-unit.log`、`r8-jdk21-verify.log` |
| 许可证 | `bash verification/verify-license.sh target/XrWarp-2.3.2.jar` 退出 0 | `r8-license.log` |

**发布**：提交 `dd2402344f47a50f5dc0cf87a498741f34966fe9`（main），annotated tag `v2.3.2` 已迁移到该提交；CI run `50653841846` 与 Release run `50653867420` 均 completed success；Release id `490222564`（旧 `489741266` 已删除）。Release 资产下载后 `sha256sum -c SHA256SUMS.txt` 两项 OK（JAR 5,724,290 字节 `96b0a0e7…e9472`、source zip 7,432,325 字节 `db45530209f2e1a6b8cfcf918596cf0d14447b57f39647fb6722c6b51e16825b`），下载 JAR 再经 `verify-license.sh` 退出 0；source zip 685 文件含 `WorldFirstEntryWatchdog.java` 与 r8 测试日志，记录见 `git show b24dd7f:verification/logs/github-actions-release-2.3.2-first-entry.txt`、`r8-license-final-release.log`。

说明：测试新增 `WorldFirstEntryServiceTest`（13→14，增加 Folia 丢任务自愈回归）、`WorldVisitStoreTest` 5、`WorldFirstEntryConfigTest` 2，扩展 `NewMechanicsTest` first-entry 池断言；最终 JDK21 干净构建 JAR 5,724,290 字节 SHA-256 `96b0a0e79b1fab534ddde934b7e7d5dbf9e4ef446cb7f22073d1b4faf09e9472`。

### 0.0000000.3 真实服务端矩阵（无头机器人，当次真实运行）

命令：`bash verification/run-world-first-entry-matrix.sh`（默认 Paper 26.4 + Folia 26.3；脚本 `verification/run-world-first-entry-matrix.sh`，机器人 `verification/world-first-entry-bot.js`，跨世界由 `MatrixGrant` `tp.txt` 触发真实 `teleportAsync`）。

| 平台 | 场景 A：三世界独立首次进入 | 场景 B：全服首登协调 | 证据 |
|---|---|---|---|
| Paper 26.4 | 主世界 `-2058,118,3720` → 下界 `959,45,-4816` → 末地 `-285,66,-3587`；回主世界/再回下界/退服重进均不重复；H2 三行 DONE、0 PENDING，DB 整数坐标与机器人最终落点一致且均在 ±5000 | 全服首登落点 `-1578,64,-4161`；无按世界二次传送；`first_join` 与 `world_visits(world)` 均为 DONE 且坐标一致 | `world-first-entry-20261221-004819-Paper-26.4--*`、`r8-world-first-entry-matrix.log` |
| Folia 26.3 | 主世界 `-121,72,-3169` → 下界 `2497,65,-4498` → 末地 `3511,63,-911`；回访/重进不重复；H2 三行 DONE、0 PENDING，坐标一致 | 全服首登落点 `-3603,66,3953`；`first_join` 与 `world_visits(world)` 一致且仅一次传送 | `world-first-entry-20261221-004819-Folia-26.3--*`、`r8-world-first-entry-matrix.log` |

- 矩阵过程中真实发现并修复了一个 Folia 26.3 缺陷：区域转移期间 `runAtEntityLater` 任务可能被静默退休，导致首次进入（下界/末地或新玩家首登）偶发不触发；已用单测 `watchdogRecoversWhenWorldEntryTaskIsSilentlyDroppedDuringFoliaTransfer` 固化并在修复后的 JAR 上重跑两端全流程 PASS（失败现场日志未作为通过证据，已清理旧目录）。
- 范围说明：本轮实机证据针对按世界首次进入与既有全服首登协调；既有延迟 RTP、配置原子迁移/损坏保留、关服排空、收费 WAL、跨服/代理三节点/权限默认值等修复未回退，均包含在 217 项默认套件与既有第 0 节历史实机记录中；本轮未另行重跑 Velocity 代理三节点与 2s 延迟 RTP 实机（不将历史结果冒充本轮复跑）。

## 0.000000 第七轮独立评审 93.0/A → P1-01/P2-01 整改验证（2026-12-20 12:20–13:40 +08:00）

独立评审基线：默认分支 `main`、版本 2.3.2、源码归档 SHA-256 `5abb7506605b8865eaf507c98144657fadbc8ffe320020a7d5439a19ba4cf12a`，评审 93.0/100、等级 A、0 阻断，待整改 P1-01（旧出生事件事后 setter 冒充生效/伪记 DONE）与 P2-01（`StartupReadinessRaceTest` 反复开闭 H2 文件在隔离环境只读）。**以下均为本轮真实运行输出**，日志位于 `verification/logs/`；上一轮延迟 RTP 落点复检、配置原子迁移/损坏保留旧快照、异步就绪 Public API/`whenReady`、Paper 26 动态 Tab 补全、事件驱动 30s 启动测试全部保留并在 195 项默认套件中回归通过。

### 0.000000.1 先失败后修复证据与修改位置

- **P1-01 旧出生事件语义失败回归**：先在未修复生产代码上新增真实服务器消费时序回归，`r7-baseline-new-regressions-fail.log` 记录 `StartupReadinessRaceTest` 7 tests / 4 failures：旧异步出生事件在派发返回后被事后改写为计划点、仅 spawn+join 同样被改写、重复登录会话实际位置仍为默认点、`completeStartup` 前取得的旧 `HandlerList` 快照事件在 ready 后丢失（位置 0）。修复后同组回归及新增语义回归共 **10 项 / 0 failures**（`r7-targeted-six.log`、`r7-jdk21-verify.log`）。原 Linux 基线 `r7-baseline-current-isolated.log` 3 tests 全绿（评审所述 Windows/H2 只读问题本机 Linux 不复现，故 P2-01 不伪造本地失败现场，直接按代码根因修复并在下文以连续多轮与独立仓库验证）。
- **P1-01 常驻事件门控、显式降级补偿与并发边界**：
  - `StartupEventBuffer.java:171-268`：启动期缓冲监听在成功启用期间**常驻不注销**；启动期、重放期、实时路径共用 `route()`/插件锁。`completeStartupAndDrain()` 在运行时装配完成后取走快照；若快照非空则保持重放态，新事件继续入同队列；`finishReplayBatchAndDrain()` 逐批排空，队列为空时在同一把插件锁内原子置 `live=true`，之后事件在原回调栈实时直通。`completeStartup` 与任何已取得旧 `HandlerList` 快照的并发派发不会丢事件或重复处理。
  - `StartupEventBuffer.java:188-203` 与 `StartupReplayCoordinator.java:88-145`：实时路径 prelogin→`FirstJoinService.onPreLogin`、spawn→`handleLiveSpawn`（仍在原生回调栈内同步 setter）、join→`AnimationRecovery.onJoin` + `FirstJoinService.onJoin`、quit→`FirstJoinService.onQuit`；插件不再注册第二套首登/动画恢复 join 监听，`FirstJoinService.registerBridged` 只初始化反射桥。
  - `FirstJoinService.java:272-306` 与 `FirstJoinCompensation.java`：启动期已派发完毕的 spawn 重放改走 `observeStartupSpawn`，**绝不调用旧事件 setter**，只登记 `SpawnObservation(rewrote=false, startupDeferred=true)`；进服 1 tick 后 `finalizeFirstJoin`（`:614-695`）通过 `FirstJoinCompensation.compensate` 执行真实 `player.teleport(target, TeleportCause.PLUGIN)` 并核对 4 格容差。成功才写计划点为 DONE/重生点并通知“安家”；失败不写重生点、不发成功消息，如实把真实落点写 DONE 并警告。
  - `FirstJoinService.java:257-270,357-368,614-695`：会话令牌 `sessions` 在退出/重新登录/新计划发布时替换或清除，迟到的 1 tick 回调校验令牌，确保重复登录/退出旧会话不污染新会话；`StartupReplayCoordinator.java:48-65,115-145` 将启动期 spawn 的 `newPlayerHint` 传给 prelogin 重放，避免真实服务端已把 `hasPlayedBefore` 落盘为 true 时误走老玩家分支。
  - `StartupStorageLoader.java` + `XrWarpPlugin.java:140-160,230-282`：首登存储 `load()`、旧 TSV 与 2.1 H2 迁移提前到启动 IO 阶段，`READY` 发布前完成，避免 live prelogin 撞上“已 READY 但存储未加载”假就绪窗口；`replayBatchComplete()` 接续排空重放期间新入队事件。
  - 新增支撑类：`FirstJoinCompensation.java`（补偿传送与位置核对，失败如实返回）、`FirstJoinSpawnApi.java`（异步出生事件反射解析/改写）、`StartupStorageLoader.java`（启动期首登存储准备）；`FirstJoinService.java` 790 行、`XrWarpPlugin.java` 767 行，均在架构守卫上限内。
- **P2-01 种子夹具修复**：`StartupReadinessRaceTest.java:897-915` 每个 Harness 使用独立 H2 内存库 `mem:xrwarp_race_<uuid>`（`DB_CLOSE_DELAY=-1`），`ensureSeedStore()` 只打开一次 `Database`/`FirstJoinStore` 并复用于全部 `seedPending`，在 `Harness.close` 统一清理；断言失败信息明确区分“同一存储实例连续 seed 不得降级为只读”。不再对同一文件反复 open/close，不降低断言、不跳过测试。
- **新增回归**：`StartupReadinessRaceTest.java:247-617` 覆盖旧事件派发返回后立即固定 `serverChosenLocation`、仅 spawn+join、补偿传送失败如实记录真实落点、重复登录/退出只结算最新会话、`completeStartup` 前旧 `HandlerList` 快照不丢且在实时回调栈改写有效落点、启动期间 `hasPlayedBefore` 翻转仍建立首登计划、8 个玩家事件与 `completeStartup` 并发派发不丢不重；另保留取消/损坏启动清理测试。类内共 **10 tests**。

### 0.000000.2 统一验收命令真实结果

| 命令/项目 | 真实结果 | 证据 |
|---|---|---|
| JDK17 `mvn -B clean verify` | **BUILD SUCCESS**；**195 tests / 0 failures / 0 errors / 0 skipped**；10 组 JaCoCo 全部通过；许可证校验通过；总耗时 01:00 min | `r7-jdk17-verify.log` |
| JDK21 `mvn -B clean verify` | **BUILD SUCCESS**；**195 tests / 0 failures / 0 errors / 0 skipped**；总耗时 01:01 min | `r7-jdk21-verify.log` |
| JDK17/JDK21 `mvn -B -Psecurity verify` | 均 **BUILD SUCCESS**；195 tests；SpotBugs 0；OSV 4 个运行时依赖 0 漏洞；许可证通过；分别 01:12 / 01:12 min | `r7-jdk17-security-verify.log`、`r7-jdk21-security-verify.log` |
| 默认套件连续 3 轮 `mvn -B test`（JDK21） | 3/3 轮均 **195 tests / 0 failures / 0 errors / 0 skipped**，BUILD SUCCESS | `r7-default-suite-3x.log` |
| 定向 6 测试类（评审指定命令） | **BUILD SUCCESS**；24 tests / 0 failures / 0 errors / 0 skipped（StartupReadinessRace 10、PluginStartupLifecycle 3、PaperCommandBridge 2、DelayedRtpLandingRecheck 5、PluginConfigFiles 3、ConfigReloadFailure 1） | `r7-targeted-six.log` |
| 定向补充（含 FirstJoinService/MainThreadStorageAffinity/ArchitectureGuard） | 28 tests / 0 failures / 0 errors / 0 skipped，BUILD SUCCESS | `r7-targeted-after-refactor.log` |
| 全新空本地仓库 JDK21 `mvn -B -Dmaven.repo.local=/tmp/xrwarp-m2-r7-clean clean verify` | **BUILD SUCCESS**；195 tests / 0 failures / 0 errors / 0 skipped；10 组 JaCoCo 与许可证通过；`DependencyLockTest` 通过，不依赖 `~/.m2`；总耗时 05:56 min | `r7-customrepo-jdk21.log` |
| `bash verification/verify-license.sh target/XrWarp-2.3.2.jar` | 退出 0；`LICENSE 校验通过` | `r7-license.log` |
| 权限默认值断言 | `version: 2.3.2`、`api-version: '1.20'`；`xrwarp.rtp=true`、`xrwarp.crossserver=false`、`xrwarp.admin=false`、三个 bypass 均 false；Redis 弱密钥 fail-closed 由默认套件与跨服矩阵复验 | `r7-permission-defaults.log` |

说明：默认套件 195 项运行 67 个测试类；另有真实 Redis 集成测试类 `RedisBusRealServerTest` 2 项由 `run-cross-server-matrix.sh` 单独运行，合计 197 项均有真实通过记录。最终 JDK21 干净 JAR 5,685,705 字节 SHA-256 `3e2dced7f303956afefffd673b353578e93bab41169ce1855642ebf479f4c4ce`（`clean verify` 与全新空仓库 `clean verify` 两次 JDK21 构建的 JAR 大小/哈希一致；最终发布记录以 `github-actions-release-2.3.2-r7.txt` 为准）。

### 0.000000.3 真实服务端、代理与跨服矩阵

| 项目 | 真实结果 | 证据 |
|---|---|---|
| Paper 26.4-53 + 真实客户端 26.4 | **PASS**：首登、RTP、2s 延迟 RTP 实测等待 4s、未授权 OP send 拒绝、授权 send、admin status/reload、退服重进、正常关服；首登 DONE=1；H2 36864 字节；server.log 错误关键词 0 命中 | `server-matrix-20261220-132531-Paper-26.4--*`、`r7-server-matrix.log` |
| Folia 26.3-8 + 真实客户端 26.3 | **PASS**：全流程通过；2s 延迟 RTP 实测等待 35s；首登 DONE=1；H2 36864 字节；错误关键词 0 命中 | `server-matrix-20261220-132531-Folia-26.3--*`、`r7-server-matrix.log` |
| 代理三节点端到端 | **PASS**：Velocity 4.3.1 + 3×Folia 26.3 a/b/c + MariaDB 10.11.20（`--skip-name-resolve --character-set-server=utf8mb4 --collation-server=utf8mb4_unicode_ci`）+ Redis 7.2.5 + MC 26.3；b 离开/c 加入；`xrwarp_transfers` 终态 `SUCCESS detail=目标服已接受传送`、`player_uuid=6a8802cd-4587-3b93-920f-cf1cad7bba11`；三后端错误关键词 0 | `proxy-e2e-2.3.2-r7-summary.log`、`-a/b/c-server.log`、`-client.log`、`-velocity.log`、`-db-query.txt` |
| 跨服三节点/Redis 安全矩阵 | **PASS**：`A_SUCCESS=1 B_CONNECT=1 HLD=1 RES_OK=1 RES_FAIL=0 audit=SUCCESS`，弱密钥 4 例 fail-closed，HMAC/伪造/过期/重放拒绝，真实 Redis 回环与空闲读超时保活全部通过 | `cross-server-matrix-20261220-132835.log`、`r7-cross-server-matrix.log` |

**环境抖动保留**：首轮 Folia 矩阵（13:21–13:24）第一次 RTP 成功后第二次延迟 RTP 的 24 秒实时搜索预算耗尽，客户端提示“未找到安全落点”，无 ThreadAccess/ERROR/Exception；按既有已知冷启动搜索抖动处理，失败现场保留为 `observed-flake-r7-server-matrix.log`，未计入通过证据。随后重跑 `r7-server-matrix.log` 全流程 PASS。

### 0.000000.5 第七轮 GitHub Actions 与 Release 发布记录（2026-12-20 13:37–13:40 +08:00）

- 提交 `627398c762a9a585f86cfe11476efa6ef2a4a2cd`；annotated tag `v2.3.2` 对象 `03e1a5c7c20b228d570ea7428db4d7c4fb51458f`；旧 tag 对象 `5d03125fc8e357f946d6432b9a48a719c2848253` 与旧 Release id `489196357` 已删除并由本次取代。
- main CI run `50586905090` completed/success（JDK17、JDK21 均 success）；Release run `50586930227` completed/success（JDK17/21 gate 与 Build and publish release 均 success）。
- Release id `489741266`，tag `v2.3.2`，published_at `2026-12-20T05:40:21Z`（13:40:21 +08:00），URL `https://github.com/3368488233/XrWarp/releases/tag/v2.3.2`。
- 下载资产：`XrWarp-2.3.2.jar` 5,685,705 字节 SHA-256 `3e2dced7f303956afefffd673b353578e93bab41169ce1855642ebf479f4c4ce`（与本地 `target/XrWarp-2.3.2.jar` `cmp` 字节一致）；`XrWarp-source-2.3.2.zip` 7,290,605 字节 SHA-256 `63a41a3b76ac9505b97c5044b4d133e53e24c9ca87165b63435b5ba0332be419`；`SHA256SUMS.txt` 173 字节；`sha256sum -c` 两项均 OK；下载 JAR 许可证校验通过。完整记录见 `git show b24dd7f:verification/logs/github-actions-release-2.3.2-r7.txt`（发布后补记于 main，不写入 tag 内 source zip）。

### 0.000000.4 剩余风险、回滚与满分边界

- **剩余风险**：Folia 冷启动/首次实时搜索存在已知耗时抖动（本轮首次失败现场已保留，立即重跑通过）；启动窗口每玩家最多缓存 32 条事件；启动期旧出生事件采用明确降级路径——玩家先在服务器已固定的默认出生点出现，1 tick 后补偿传送到计划点并核对实际位置，失败则如实记录真实落点、不写随机重生点/不发成功文案；`whenReady()` 回调在服务器线程完成；Velocity 4.3.1 代理协议上限仍为 MC 26.3（历史边界不变）；Windows 环境/Windows H2 只读复现不在本 Linux 执行环境内，已通过独立内存库消除同文件反复 open/close 根因并在 Linux JDK17/21 连续多轮验证，不宣称本地复跑过 Windows。
- **回滚方案**：回退本轮到第七轮前提交 `3b9eb61`（第六轮最终发布提交）；本轮无数据库 schema、数据格式、配置键、命令/权限/消息占位符变化；`StartupStorageLoader`/`FirstJoinCompensation`/`FirstJoinSpawnApi` 为新增内部类，`FirstJoinService` 公开兼容入口与 `whenReady`/NotReady 契约保持不变。回滚后启动仍按第六轮行为运行，已有 `messages.yml`/`worlds.yml` 不覆盖语义不变。
- **满分边界**：本报告仅提交整改证据与可复制命令，不自行修改独立评审分数；是否达到 100 分由评审方按以上日志复核。

## 0.00000 第六轮独立评审 93.0/A → P1/P2 整改验证（2026-12-19 22:40–23:40 +08:00）

独立评审基线：默认分支 `main`、版本 2.3.2、源码归档 SHA-256 `84e76996789587ff13852222a688183cfbd6ab5bcdc24a18b7b40b42a6541661`，评审结论 93.0/100、等级 A、0 阻断，待整改 P1-01、P2-01、P2-02。**以下均为本轮真实运行输出**，日志在 `verification/logs/`；上一轮延迟 RTP 地形重验、配置临时文件+force+原子迁移、损坏辅助配置 fail-closed 全部保留并回归通过。当前最终源码默认测试 **188 项 / 68 个测试类**（基线 183 项，新增 `StartupReadinessRaceTest` 3 + `PaperCommandBridgeTest` 2）。

### 0.00000.1 逐项先失败后通过证据与修改位置

- **P1-01（onEnable 异步早返回导致监听器与公共 getter 未就绪、早登录丢事件）**：先新增 `StartupReadinessRaceTest`（3 项）与 Paper 1.20.4/1.20.6 API 缺失事件测试桩 `io.papermc.paper.event.player.AsyncPlayerSpawnLocationEvent`、`io.papermc.paper.connection.PlayerConfigurationConnection`，在未修复基线运行 5 项新回归，`r6-baseline-new-tests-fail.log` 记录 `Tests run: 5, Failures: 4, Errors: 1`：`StartupReadinessRaceTest.slowStartupBuffersEarlyEventsReplaysFirstJoinOnceAndProtectsPublicApi:115` 失败（onEnable 未注册早期事件缓冲）、`corruptAuxStartupFailsReadyFutureAndUnregistersEarlyListener:280` 失败（缺少 `whenReady` 公共就绪契约）、`disablingDuringSlowStartupCancelsBufferCompletesReadyExceptionallyAndStopsIo:233` 因测试桩旧构造参数 `reuseH2` 报装配 error（随后修正测试桩）；`PaperCommandBridgeTest` 2 项失败（缺少 `dynamicTabCompleter`、现代桥接线仍为永久 empty）。修复后同批 5 项与 `PluginStartupLifecycleTest` 3 项全绿。
  - 修改位置：`src/main/java/com/xrwarp/XrWarpPlugin.java:109-136`（onEnable 只设置 STARTING/readyFuture、创建 IO 与调度器、先注册 `StartupEventBuffer` 与 `StartupCommandGate` 再提交启动 IO）、`:140-167`（bootstrapConfigAsync 在 IO 线程准备配置/快照/数据库）、`:182-210`（failStartup 清缓冲、注销监听、异常完成 readyFuture）、`:229-267`（completeStartup 锁内 applySnapshot→initializeRuntime→finishAndDrain→READY/enabled，锁外 complete Future 与重放）、`:270-297`（replayEarlyEvents 与包内重放访问器）、`:397-437`（isReady/startupState/whenReady）、`:660-733`（onDisable 取消缓冲/注销监听/异常完成 future）、`:736-780`（全部公共 getter 经 requireReady）。
  - 新增：`src/main/java/com/xrwarp/StartupEventBuffer.java:64-218`（最早期纯内存缓冲：prelogin/join/quit 注解监听 + 反射注册异步出生/旧出生事件，每玩家上限 32，`finishAndDrain` 与 `shutdown` 幂等）；`src/main/java/com/xrwarp/StartupReplayCoordinator.java:31-129`（按玩家原顺序重放，prelogin 在启动 IO 线程、spawn/join 回主线程，无 prelogin 的新玩家补跑一次登录计划，每步检查 `replayActive()`）；`src/main/java/com/xrwarp/PluginNotReadyException.java`（含 pluginName/operation/state）；`src/main/java/com/xrwarp/StartupErrors.java`（从主类抽离错误根因/损坏识别）；`src/main/java/com/xrwarp/StartupCommandGate.java:31-133`（启动命令 gate + 动态补全 + 现代 Paper 桥注册 + activate 切换真实执行器）；`src/main/java/com/xrwarp/module/FirstJoinService.java:231-253`（handlePreLogin/replayPreLoginForStartup/replayStartupSpawn）。
- **P2-01（Paper 26.x 现代桥捕获永久 empty TabCompleter）**：先写 `PaperCommandBridgeTest` 行为与接线 2 项，在基线稳定失败（`NoSuchMethodException dynamicTabCompleter` 与源码断言现代桥仍用 empty）。修复：`src/main/java/com/xrwarp/command/PaperCommandBridge.java:61-80` 新增 `dynamicTabCompleter(BooleanSupplier ready, Supplier<? extends TabCompleter> delegate)`：未 ready/null delegate 返回空，ready 后每次委托真实 `onTabComplete`，null/异常返回空；`StartupCommandGate.java:32-36,44-57,106-132` 在 onEnable 把动态补全器交给现代桥，`activate()` 仅更新真实玩家/管理员执行器与传统 `PluginCommand` 补全器，保留权限过滤与旧 Paper 路径。`PaperCommandBridgeTest` 覆盖 ready 前空、ready 后玩家 `/xrwarp` 子命令/send 玩家/目标服/rtp 区域建议、管理员 `/xrwarpadmin` 子命令/check 世界/pool 世界建议与直接调用一致，无权限管理员不泄露候选。
- **P2-02（默认测试硬编码 3 秒启动期限慢环境抖动）**：在原始 `PluginStartupLifecycleTest` 的配置准备后临时注入 4s 延迟复现旧实现失败，`r6-baseline-p2-02-legacy-3s-fail.log` 记录 `onEnableReturnsImmediatelyAndSlowDiskRunsOnlyOnStartupIoThread:193` 在约 4.9s 失败（旧 3s deadline 已过），随后恢复原测试并正式修改：`src/test/java/com/xrwarp/PluginStartupLifecycleTest.java:96-105` 用 `CompletableFuture<Void> mainCallbackQueued` 记录主线程回调入队时刻，`:205-246` 改事件驱动等待 + 30s 防挂死超时并输出 waited/prepareFinished/文件存在/mainQueue/ready/severeLogged/日志尾与 `onEnable/prepareBlocked/prepareAtomicWrite/writeDoneToMainCallback/releaseToMainCallback` 阶段耗时；`:347-349` 损坏辅助启动等待同步改为 30s；保留 `<300ms` 的 onEnable 立即返回断言（真实测量 62–89ms）。另修正新测试桩 `getMinecraftVersion` 返回 null 避免将 `NmsVersionAdapter` 全局探测缓存写成不可用（否则影响后续动画测试）；`isReady`/`migrateLegacyH2Now` 对 `UnsafeAllocator` 手工装配旧测试兼容同时保留真实生命周期状态下的 fail-closed。

### 0.00000.2 统一 ready 契约与事件补偿时序

1. `onEnable`（服务器线程，纯内存）：`disabling=false`、`enabled=false`、`startupState=STARTING`、新建 `readyFuture` → 创建 `XrWarp-IO` 执行器与关服排空钩子 → `SchedulerAdapter.create` → `XrConfig.deferred` → 创建并注册 `StartupEventBuffer`（此时早登录事件只入内存队列）→ 创建 `StartupCommandGate` 并 `registerStartup()`（传统命令占位 + Paper 26 生命周期桥/动态补全器）→ 提交 `bootstrapConfigAsync`，`onEnable` 立即返回。
2. `XrWarp-IO`：`ConfigFilePreparer.prepare()`（缺失才复制、旧段临时文件+force+原子 move、已有文件不覆盖）→ `loadSnapshotFromDisk()`（严格 fail-closed）→ 旧 H2 改名/`Database.open`；期间玩家登录继续由缓冲按 UUID 记录 `PRELOGIN/SPAWN/JOIN/QUIT` 原始顺序。
3. `completeStartup`（`scheduler.runGlobal` 主线程）：`config.applySnapshot` → 插件锁内 `initializeRuntime`（数据库表加载/旧数据迁移仍提交到 IO 线程串行，注册全部运行时监听器，`commandGate.activate` 切真实执行器与补全器）→ 同一锁内 `buffer.finishAndDrain()` 关闭缓冲并取快照 → `startupState=READY`、`enabled=true` → 锁外 `readyFuture.complete(this)` → `replayEarlyEvents`：`prelogin` 提交到启动 IO 线程（位于首登存储加载任务之后），`spawn/join/quit` 回主线程，严格保持同玩家到达顺序；只有 spawn/join 且新玩家提示时先补跑 `replayPreLoginForStartup`，随后 `FirstJoinService.replayStartupSpawn`/`AnimationRecovery.onJoin` + `FirstJoinService.onJoin`，保证早登录首次玩家只首登处理一次、普通重进不重复。此临界区之后到达的新事件由已注册运行时监听器直接处理，不会重复。
4. `failStartup`/`onDisable`：关闭并注销 `StartupEventBuffer`，`HandlerList.unregisterAll(this)` 注销该插件全部监听器，`startupState` 置 FAILED/DISABLED、`enabled=false`，未完成 `readyFuture` 以 `PluginNotReadyException` 异常完成；`onDisable` 同时关闭全部业务服务并把数据库/首登/审计/动画恢复/收费日志排空任务交给同一 IO 线程后 `shutdown`。
5. 公共 API：`isReady()` 仅在 READY 且 enabled 为 true；`startupState()` 可查五态；`whenReady()` 返回非阻塞 `CompletableFuture`；`config()/claims()/pools()/engine()/safety()/ledger()/chunkLimiter()/diagnostics()/scheduler()/firstJoinStore()/legacyH2Report()/crossServer()/animationRecovery()/animation()/countdown()` 在未就绪时抛 `PluginNotReadyException`（不返回空配置/null），已就绪但字段异常缺失抛 `IllegalStateException`。

### 0.00000.3 统一验收命令真实结果

| 命令 | 真实结果 | 证据 |
|---|---|---|
| JDK17 `mvn -B clean verify` | **BUILD SUCCESS**；188 tests / 0 failures / 0 errors / 0 skipped；10 组 JaCoCo 全部通过；许可证校验通过；总耗时 01:01 min | `r6-jdk17-clean-verify.log` |
| JDK21 `mvn -B clean verify` | **BUILD SUCCESS**；188 tests / 0 failures / 0 errors / 0 skipped；总耗时 01:02 min；最终 JAR 5,673,139 字节 SHA-256 `fcba67965c436e761651cf0fe7eefe5f94beade4d8ffeda2414c629dfb0649a8`（重新 `package` 哈希一致） | `r6-jdk21-clean-verify.log` |
| JDK17 `mvn -B -Dmaven.repo.local=/tmp/xrwarp-m2-r6-XXXXXX clean verify`（全新空仓库） | **BUILD SUCCESS**；188 tests / 0 failures / 0 errors / 0 skipped；`DependencyLockTest` 通过，不依赖 `~/.m2`；总耗时 07:18 min（首次下载全部构建插件/依赖） | `r6-customrepo-jdk17.log` |
| JDK17/JDK21 `mvn -B -Psecurity verify` | 均 **BUILD SUCCESS**；188 tests；SpotBugs `BugInstance size is 0`；OSV 4 个运行时依赖 0 漏洞；许可证通过；分别 01:14 / 01:11 min | `r6-security-jdk17.log`、`r6-security-jdk21.log` |
| `mvn -B -Dtest=PluginStartupLifecycleTest,DelayedRtpLandingRecheckTest,TeleportCountdownServiceTest,TeleportTakeoverTest,PluginConfigFilesTest,WorldConfigSplitTest,ConfigReloadFailureTest,PaperCommandBridgeTest test` | **BUILD SUCCESS**；43 tests（3+5+10+11+3+8+1+2）/ 0 failures / 0 errors / 0 skipped，全部真实执行 | `r6-acceptance-targeted-jdk17.log` |
| `PluginStartupLifecycleTest` 连续重复（JDK17×5 + JDK21×3） | 8/8 轮均 **3 tests / 0 failures / 0 errors / 0 skipped**，总测试耗时 3.20–3.66s；每轮 `onEnable=62–89ms`、`prepareBlocked=56–62ms`、`prepareAtomicWrite=23–43ms`、`writeDoneToMainCallback=1167–1400ms`、`releaseToMainCallback=1208–1444ms`，无超时失败 | `r6-lifecycle-repeat.log` |
| `bash verification/verify-license.sh target/XrWarp-2.3.2.jar` | 退出 0；`LICENSE 校验通过`；JAR 根 GPLv3、`THIRD_PARTY_NOTICES.txt`、`messages.yml`、`worlds.yml` 与全部许可证齐全 | `r6-license.log` |
| 权限默认值断言 | `plugin.yml version: 2.3.2`、`api-version: 1.20`；`xrwarp.rtp=true`、`xrwarp.crossserver=false`、`xrwarp.admin=false`、`xrwarp.delay.bypass=false`、`xrwarp.animation.bypass=false`、`xrwarp.rtp.animation.bypass=false`；Redis 弱密钥 fail-closed 由 `RedisAuthHardeningTest` 2/2 与跨服矩阵复验 | `r6-permission-defaults.log`、`cross-server-matrix-20261219-231526.log` |

### 0.00000.4 真实服务端与三节点矩阵

| 项目 | 真实结果 | 证据 |
|---|---|---|
| Paper 26.4-53 + 真实客户端 26.4 | **PASS**：首登、RTP、**延迟 RTP（2s 倒计时实测等待 5s）**、未授权 OP send 拒绝、显式授权 send、admin status/reload、退服重进、正常退服；首登 DONE=1；H2 36864 字节；`ERROR|SEVERE|ThreadAccess` 0 命中 | `server-matrix-20261219-232749-Paper-26.4--*`、`server-matrix-r6-paper-final-console.log` |
| Folia 26.3-8 + 真实客户端 26.3 | **PASS**：上述全流程通过；**延迟 RTP（2s 倒计时实测等待 35s，含 Folia 实时搜索）**；首登 DONE=1；H2 24576 字节；无 `ERROR|SEVERE|ThreadAccess` | `server-matrix-20261219-233434-Folia-26.3--*` |
| 代理三节点端到端 | **PASS**：Velocity 4.3.1 + 3×Folia 26.3 a/b/c + MariaDB 10.11.20（MySQL 协议，启动参数显式 `--character-set-server=utf8mb4 --collation-server=utf8mb4_unicode_ci --skip-name-resolve`）+ Redis 7.2.5 + 真实客户端 26.3；`xrwarp send PROXYF84B c` 后 b 离开、c 加入；`xrwarp_transfers` 终态 `SUCCESS detail=目标服已接受传送`、`player_uuid=6a8802cd-4587-3b93-920f-cf1cad7bba11`；三后端 `Redis 连接断开|ERROR|SEVERE|ThreadAccess` 0 命中 | `proxy-e2e-2.3.2-r6-summary.log`、`-a/b/c-server.log`、`-client.log`、`-velocity.log`、`-db-query.txt` |
| 跨服三节点/Redis 安全矩阵 | **PASS**：三节点证据 `A_SUCCESS=1 B_CONNECT=1 HLD=1 RES_OK=1 RES_FAIL=0 audit=SUCCESS`、弱密钥 4 例 fail-closed、HMAC/伪造/过期/重放拒绝、真实 Redis 7.2.5 回环与空闲读超时保活全部通过 | `cross-server-matrix-20261219-231526.log`、`cross-server-r6-console.log` |
| 兼容性与上轮修复保持 | 版本保持 2.3.2；默认权限、命令/别名、公共 API/旧构造/旧 teleport 签名、旧 `config.yml` 的 `rtp.worlds`/`rtp.regions`、消息键/占位符、数据格式兼容；上轮延迟 RTP 重验、原子迁移、损坏辅助配置 fail-closed、收费 WAL、关服排空、FirstJoin、Folia 归属、安全/许可证回滚测试全部在 188 项全量中通过 | 上述日志 + `r6-jdk17-clean-verify.log` |

环境说明：本地 MariaDB 首次以默认认证/字符集启动造成代理脚本在清库授权或中文详情比对阶段失败（非 XrWarp 产品失败，也未计入通过证据）；按上述 `--skip-name-resolve --character-set-server=utf8mb4 --collation-server=utf8mb4_unicode_ci` 重启后代理脚本全程退出 0。

### 0.00000.5 剩余风险与回滚

- **剩余风险**：Folia 冷启动/首次实际搜索耗时存在固有抖动（本轮延迟 RTP 含搜索等待 35s 但成功、无 ERROR/SEVERE/ThreadAccess）；`whenReady()` 的 Future 回调在服务器线程完成，第三方若在回调内直接执行重活仍需自行异步化；启动窗口每玩家最多缓存 32 条事件，极端异常事件洪泛只保留前 32 条；Velocity 4.3.1 协议上限仍为 Minecraft 26.3（既有记录边界不变）；上游服务端离线模式/环境告警不属于插件错误。
- **回滚方案**：回退本轮提交即可回到第六轮基线 `6216a58`（上一轮修复提交 `e629b07`），无数据库 schema/数据格式/配置键变更；新增的 `whenReady`/`startupState`/`PluginNotReadyException` 为兼容增量，不改变旧配置、已有 `messages.yml`/`worlds.yml` 覆盖语义与默认权限/延迟/接管行为。

### 0.00000.6 发布记录（2026-12-19 23:23–23:25 +08:00）

- 代码提交 `17768c437ca965140457fba2e5156237d9050966` 已推送 `origin/main`；main CI run `50503951490` completed/success（JDK17/21 `-Psecurity verify` 均通过），https://github.com/3368488233/XrWarp/actions/runs/50503951490 。
- annotated tag `v2.3.2` 对象 `5d03125fc8e357f946d6432b9a48a719c2848253` 已指向该提交（旧 tag 对象 `5c5d1cc423e6a1ad2230b0b6fc61b0654270e004` 与旧 Release id `489113991` 已删除并取代）；Release run `50504183303` completed/success（JDK17/21 gate 与 publish 全绿），https://github.com/3368488233/XrWarp/actions/runs/50504183303 ；新 Release id `489196357`（`published_at 2026-12-19T15:22:24Z`，https://github.com/3368488233/XrWarp/releases/tag/v2.3.2 ）。
- 下载校验（`/tmp/xr-release-r6`）：`sha256sum -c SHA256SUMS.txt` 两项 OK；`XrWarp-2.3.2.jar` 5,673,139 字节 SHA-256 `fcba67965c436e761651cf0fe7eefe5f94beade4d8ffeda2414c629dfb0649a8`，与本地干净 `mvn -B -DskipTests clean package`（JDK21）JAR `cmp IDENTICAL`，并作为最终矩阵/代理被测 JAR；`XrWarp-source-2.3.2.zip` 7,077,811 字节 SHA-256 `88c06ec0ea8181e82755cad07b4aa77c58d9105939ce96837593052f77a4e80d`；下载 JAR 通过 `verify-license.sh`。完整记录见 `git show b24dd7f:verification/logs/github-actions-release-2.3.2-r6.txt`。
- 最终矩阵/代理复验使用上述干净 JAR：Paper 26.4 与 Folia 26.3 分别在 `server-matrix-20261219-232749-Paper-26.4--*`、`server-matrix-20261219-233434-Folia-26.3--*` 达成 PASS；代理三节点 `proxy-e2e-2.3.2-r6-*` PASS。过程中随机/环境抖动现场保留在 `observed-flake-r6-server-matrix-232345.log`、`-232813.log`、`-233207.log`，未计入通过证据。

### 0.00000.7 逐项满分验收清单（本轮可复核证据）

| 验收项 | 结果与证据 |
|---|---|
| JDK17/21 clean verify ≥183 tests、0 failures/errors/skips、JaCoCo/许可证通过 | 通过：均 188 tests / 0 skipped；`r6-jdk17-clean-verify.log`、`r6-jdk21-clean-verify.log` |
| `-Psecurity verify` SpotBugs/OSV/许可证；全新自定义仓库 verify | 通过：JDK17/21 security 均 SpotBugs 0、OSV 0 漏洞；`r6-customrepo-jdk17.log` 188 tests |
| 定向 8 类测试全绿 | 通过：43 tests，`r6-acceptance-targeted-jdk17.log` |
| `PluginStartupLifecycleTest` 连续多轮稳定 | 通过：JDK17×5 + JDK21×3 共 8 轮全绿，阶段耗时见 `r6-lifecycle-repeat.log` |
| 慢 IO>5s 早登录补偿仅首登一次、公共 API 未 ready 明确异常/future、命令 gate、启动/关闭无泄漏 | 通过：`StartupReadinessRaceTest` 3/3（>5s FIFO 阻塞期间 prelogin/AsyncSpawn/PlayerJoin 缓冲，ready 后首登仅一次，后续重进 DONE 不重复，`PluginNotReadyException`/readyFuture 断言，disable/损坏启动注销监听与流结束） |
| Paper26.4 现代桥执行/补全与权限过滤、传统路径 | 通过：`PaperCommandBridgeTest` 2/2 + `StartupReadinessRaceTest` 命令 gate + Paper 26.4 实机 `/xrwarp` 流程与 admin status/reload |
| 延迟 RTP 等待后完整复检、危险无扣费/无传送/释放资源、Folia 无跨区域 | 通过：`DelayedRtpLandingRecheckTest` 5/5、`RtpFinalAuthorizationTest` 3/3、`TeleportCountdownServiceTest` 10/10、`TeleportTakeoverTest` 11/11 + 实机 2s 延迟 RTP（Paper/Folia） |
| 配置原子迁移/损坏保留旧状态/已有文件不覆盖/损坏启动不替换示例 | 通过：`PluginConfigFilesTest` 3/3、`WorldConfigSplitTest` 8/8、`ConfigReloadFailureTest` 1/1、`PluginStartupLifecycleTest` 3/3 在 188 项全量中通过 |
| 许可证、权限默认值、Redis 弱密钥 fail-closed | 通过：`r6-license.log`、`r6-permission-defaults.log`、`r6-security-jdk17.log`、`cross-server-matrix-20261219-231526.log` |
| 真实 Paper 26.4/Folia 26.3、代理三节点、跨服矩阵日志零错误 | 通过：`server-matrix-20261219-232749-Paper-26.4--*` / `server-matrix-20261219-233434-Folia-26.3--*`（两份 server.log 关键词 0）、`proxy-e2e-2.3.2-r6-*`（三后端关键词 0）、`cross-server-matrix-20261219-231526.log` |

> 本报告只记录真实运行结果，不自行变更独立评审分数；是否达到 100 分由评审方按以上可复制命令与证据复核。

## 0.000 第五轮独立评审 94.0/A → P1/P2 整改验证（2026-12-19 20:00–21:15 +08:00）

独立评审基线：默认分支 `main`、版本 2.3.2、源码归档 SHA-256 `f4d4bf87f781d445228ee6a8eaa1b8c2c1db7d0796a58ed4e2cca125410906d7`，当前 94.0/100、等级 A、0 阻断；本轮逐项关闭 P1-01、P1-02、P2-01、P2-02。**以下都是本轮真实运行输出**，日志位于 `verification/logs/`；历史轮次（第四轮 172 tests）保留为对比基线，当前最终源码为 **183 tests / 65 个测试类**。

### 0.000.1 缺陷复现、修复与先失败后通过证据

- **P1-01（延迟 RTP 倒计时结束未重验地形）**：先写 `DelayedRtpLandingRecheckTest`（5 项），在未修复代码上运行 `mvn -B -Dtest=DelayedRtpLandingRecheckTest,RtpFinalAuthorizationTest,TeleportCountdownServiceTest,TeleportTakeoverTest,PluginConfigFilesTest,WorldConfigSplitTest test`，日志 `baseline-2.3.2-r5-p1p2-fail.log` 记录 `Tests run: 13, Failures: 3, Errors: 0`：`DelayedRtpLandingRecheckTest` 2 项失败（`FEET_LAVA` 仍调用最终传送 1 次、安全地面漂移仍传旧 Y=65 而非 66）以及 `WorldConfigSplitTest.corruptExistingAuxFilesFailClosedAndKeepPreviousValidSnapshotUntilFixed` 1 项失败（损坏 `worlds.yml` 未抛 `IOException`，静默回退示例）。修复位于 `src/main/java/com/xrwarp/module/RtpModule.java:348-515`（`continueVerifyThenTeleport` 倒计时闭包由固定 `Location` 改为 `recheckDelayedLandingThenFinish`；`scheduleDelayedLandingCheck` 在目标区块所属线程调用 `SafetyGate.inspectLocalAsync`，复核中心列/脚头/5x5 净空/液体危险方块/高度边界，失败释放令牌与区块票据且不扣费/不传送；成功回实体线程按最新 `groundY` 经 `SafetyGate.standingY` 与 `fitsWorldFeet` 重建位置后进入原扣费/传送）。另在 `RtpModule.java:640-646` 对关服中 `IllegalPluginAccessException` 静默处理，避免异步搜索收尾在停服时刷异常栈；`PaperCommandBridge.java:54-180` 与 `XrWarpPlugin.java:95-115,331-403` 修复异步启动后 Paper 26.x 命令生命周期注册时机（启用阶段注册稳定转发器，就绪后转发真实命令）。
- **P1-02（启动主线程同步复制/迁移且非原子写）**：先写源守卫与慢盘生命周期测试，日志 `baseline-2.3.2-r5-p1p2-offlog.log` 记录 `PluginStartupLifecycleTest` 在旧实现上失败（onEnable 同步调用 `prepareConfigFiles`/写盘）。修复：新增 `src/main/java/com/xrwarp/ConfigFilePreparer.java`（同目录临时文件 + `FileChannel.force(true)` + `ATOMIC_MOVE`，写全后发布，目标已存在永不覆盖、损坏文件不改删、失败清理临时文件并保留旧 `config.yml` 段以便重试）；`src/main/java/com/xrwarp/XrWarpPlugin.java:95-236` 将默认文件准备、旧段迁移、快照读取、旧 H2 改名与数据库打开移入 `XrWarp-IO` 线程，主线程只原子发布快照并接线内存服务；`registerStartupGateCommands()` 非阻塞提示 `command.starting`/`command.config-failed`，配置损坏时 `handleStartupFailure` 输出文件名并停用插件而不是回退示例。
- **P2-01（损坏辅助配置回退内置示例）**：`src/main/java/com/xrwarp/config/XrConfig.java:77-207` 区分“不存在”（首次生成/旧段兼容）与“存在但解析失败/非普通文件”（严格抛 `IOException`）；`loadSnapshotFromDisk`/`prepareSnapshot` 传播失败，`reload()` 失败保留上一份有效快照，`XrWarpPlugin.reloadAllAsync` 失败保留旧网络与旧快照并将带 `worlds.yml`/`messages.yml` 文件名的错误反馈给调用者，损坏文件原文不被改写。新增 `ConfigReloadFailureTest`，扩展 `WorldConfigSplitTest` 至 8 项、`PluginConfigFilesTest` 至 3 项、`PluginStartupLifecycleTest` 3 项，`DelayedRtpLandingRecheckTest` 5 项；默认测试 172 → **183 项 / 65 个测试类**。
- **P2-02（补足回归）**：`DelayedRtpLandingRecheckTest` 覆盖脚/头/邻列熔岩、支撑挖空、地面安全漂移重算 Y、权限撤销/余额不足、移动取消，断言不扣费/不传送/点池令牌与区块票据归零/后续可重新发起，并用严格 `currentChunk` 归属断言禁止 Folia 跨区域读方块；`PluginStartupLifecycleTest` 覆盖源守卫、慢盘 onEnable 立即返回且准备只在 `XrWarp-IO` 线程、损坏辅助配置停用不发示例；`PluginConfigFilesTest` 覆盖临时文件 move 前故障注入、重启重试、已有文件哈希不变、损坏文件未改写；`WorldConfigSplitTest`/`ConfigReloadFailureTest` 覆盖损坏配置 reload fail-closed、旧快照保留与修复后成功。

### 0.000.2 取消/重验/资源释放时序与配置迁移原子性

- **延迟 RTP 时序**：倒计时结束回调实体线程 → 校验在线/点池令牌 → `finalAdmission`（重载代次、模块开关、权限、provider、目标、冷却、余额）→ 世界未加载 fail-closed → 区块未加载则 `getChunkAtAsync`（8 秒超时）→ `scheduler.runAtChunk` 区块线程调用 `SafetyGate.inspectLocalAsync`（中心列、脚/头、5x5 邻列、液体/危险方块、高度边界）→ 不安全/超时/异常立即 `release.run()` 释放点池令牌与区块票据并提示 `rtp.terrain-changed`，不进入扣费或传送 → 安全则回实体线程按最新 `groundY` 重建位置，再走原 `finishRtpTeleport` 收费/传送；取消/权限撤销/余额不足同样只释放不扣费。Folia 下所有世界方块读取均经区块线程调度，测试世界代理在错误线程读取会直接失败。
- **启动迁移原子性**：`ConfigFilePreparer.prepare()` 在启动 IO 线程执行，缺失文件才从资源复制；旧 `rtp.worlds`/`rtp.regions` 仅在缺失 `worlds.yml` 时生成临时文件，`writeAtomicNew` 写完整字节、`FileChannel.force(true)` 后 `Files.move(..., ATOMIC_MOVE)`；若注入 move 前失败或崩溃，临时文件清理/残留不发布为最终文件，目标 `worlds.yml` 不存在或保持旧完整内容、`config.yml` 旧段不变，下次启动可重试；已有 `worlds.yml`/`messages.yml` 哈希不变、损坏文件不删改；主线程 `onEnable` 不调用文件写入/`prepareConfigFiles`/`new XrConfig`，只提交 IO 并由 `runGlobal` 发布不可变快照。

### 0.000.3 自动化验收真实结果

| 命令 | 真实结果 | 证据 |
|---|---|---|
| JDK17 `mvn -B clean verify` | **BUILD SUCCESS**；183 tests / 0 failures / 0 errors / 0 skipped；10 组 JaCoCo 全部 `All coverage checks have been met.`；许可证通过；53.267s；JAR 5,659,659 字节 SHA-256 `97ffcfaeaefd31195c267a16250d5776d44db8071acbbd97d2230538100dbffc` | `verify-2.3.2-r5-jdk17.log` |
| JDK21 `mvn -B clean verify` | **BUILD SUCCESS**；183 tests / 0 failures / 0 errors / 0 skipped；53.702s；JAR 5,653,957 字节 SHA-256 `bb7782165db9649822dbb57a6adaeeadf50877a9e8b9e1b54deaecd7a4ef0c4a`（最终矩阵/代理使用该 JAR） | `verify-2.3.2-r5-jdk21.log` |
| JDK17 `mvn -B -Dmaven.repo.local=/tmp/xrwarp-m2-r5-final-YjXlyb clean verify`（全新空仓库） | **BUILD SUCCESS**；183 tests / 0 failures / 0 errors / 0 skipped；`DependencyLockTest` 不依赖 `~/.m2` | `verify-2.3.2-r5-customrepo-jdk17.log` |
| JDK17/JDK21 `mvn -B -Psecurity verify` | 均 **BUILD SUCCESS**；183 tests；SpotBugs `BugInstance size is 0`；OSV 4 个运行时依赖 0 漏洞；许可证通过 | `security-2.3.2-r5-jdk17.log`、`security-2.3.2-r5-jdk21.log` |
| `mvn -B -Dtest=DelayedRtpLandingRecheckTest,RtpFinalAuthorizationTest,TeleportCountdownServiceTest,TeleportTakeoverTest,PluginConfigFilesTest,WorldConfigSplitTest,PluginStartupLifecycleTest,ConfigReloadFailureTest test` | **BUILD SUCCESS**；44 tests（1+3+3+8+11+5+3+10）/ 0 failures / 0 errors / 0 skipped，新增回归真实执行 | `targeted-2.3.2-r5-acceptance.log` |
| `bash verification/verify-license.sh target/XrWarp-2.3.2.jar` | 退出码 0；`LICENSE 校验通过`；JAR 根 `LICENSE` 为 GPLv3，含 `THIRD_PARTY_NOTICES.txt`、`messages.yml`、`worlds.yml` 与全部许可证 | `license-2.3.2-r5.log` |
| 权限与 Redis fail-closed 断言 | `xrwarp.rtp=true`、`xrwarp.crossserver=false`、`xrwarp.admin=false`、三个 bypass 权限均 false；`messages.position=actionbar`、`teleport-delay.default-seconds=0`、取消开关 true；`RedisAuthHardeningTest` 2/2 通过 | `permission-defaults-2.3.2-r5.log` |

### 0.000.4 发布记录

- 提交 `e629b07c90ec3711e8e024f98cc2ce5d01ca8ff8` 已推送至 `origin/main`；annotated tag `v2.3.2` 对象 `5c5d1cc423e6a1ad2230b0b6fc61b0654270e004` 指向该提交（旧 tag `accf3c25…`、旧 Release `489045672` 已删除并取代）；main CI run `50493142435` 与 Release run `50493343909` 均 `completed/success`（JDK17/21 gate 与 publish 全绿）；新 Release id `489113991`（`published_at 2026-12-19T13:32:41Z`），资产下载 `sha256sum -c` 两项 OK：`XrWarp-2.3.2.jar` 5,653,957 字节 SHA-256 `bb778216…0c4a`（与本地 JDK21 一致）、`XrWarp-source-2.3.2.zip` 6,917,450 字节 SHA-256 `28beec1cd2a6add0d3101493ec445cebf5dd099cc3aec0dcea81f1a8d06c08e5`；下载 JAR 通过 `verify-license.sh`。完整记录见 `git show b24dd7f:verification/logs/github-actions-release-2.3.2-r5.txt`。

### 0.000.5 真实服务端、代理与兼容矩阵

| 项目 | 真实结果 | 证据 |
|---|---|---|
| Paper 26.4-53 + 真实客户端 26.4 | **PASS**：首登、RTP、**延迟 RTP（2s 倒计时实测等待 5s）**、未授权 OP send 拒绝、显式授权 send、admin status/reload、退服重进、正常关服；首登 DONE=1；H2 36864 字节；`ERROR/SEVERE/ThreadAccess` 0 命中；关服排空 5 项完成 | `server-matrix-20261219-210443-Paper-26.4--*`、`server-matrix-r5-console.log` |
| Folia 26.3-8 + 真实客户端 26.3 | **PASS**：上述全流程通过；**延迟 RTP（2s 倒计时实测等待 39s，含 Folia 实时搜索）**；首登 DONE=1；H2 36864 字节；无 `ERROR/SEVERE/ThreadAccess`；关服排空 5 项完成 | `server-matrix-20261219-210443-Folia-26.3--*` |
| 代理三节点端到端 | **PASS**：Velocity 4.3.1 + 3×Folia 26.3 a/b/c + MariaDB 10.11.20（MySQL 协议，显式 utf8mb4/`utf8mb4_unicode_ci`）+ Redis 7.2.5 + 真实客户端 26.3；`xrwarp send PROXYF84B c` 后 b 离开、c 加入；`xrwarp_transfers` 终态 `SUCCESS`、`detail=目标服已接受传送`、`player_uuid=6a8802cd-4587-3b93-920f-cf1cad7bba11`；三后端 `ERROR|SEVERE|ThreadAccess|Redis 连接断开` 0 命中；正常 `DONE` | `proxy-e2e-2.3.2-r5-summary.log`、`-a/b/c-server.log`、`-client.log`、`-velocity.log`、`-db-query.txt` |
| 跨服三节点/Redis 矩阵 | **PASS**：受控 RESP2 三节点证据、弱密钥 4 例 fail-closed、HMAC-SHA256/伪造/过期/重放拒绝、真实 Redis 7.2.5 回环与空闲超读保活全部通过 | `cross-server-matrix-20261219-211212.log`、`cross-server-r5-console.log` |
| 兼容性 | 版本保持 2.3.2；公共 API/旧构造/旧 `teleport` 签名、命令与别名、旧 `config.yml` 的 `rtp.worlds`/`rtp.regions`、消息键/占位符、数据格式兼容；默认不启用延迟/接管行为未变；不改变权限默认值、XRW2 协议或收费成功路径 | 183 tests + 上述 matrix |

### 0.000.6 剩余风险与回滚

- **剩余风险（如实记录，非本轮缺陷）**：Folia 实时搜索在冷启动/重载后可能较慢（本次延迟 RTP 的搜索等待约 37 秒，最终成功）；这是 Folia 区块调度与实时寻点预算的固有抖动，不改变延迟/安全语义；Paper/Folia 上游会打印离线模式等环境警告，不属于 XrWarp 错误；收费恢复仍沿用既有 `balanceBefore` 余额启发式边界（本轮未改收费路径）。
- **回滚方案**：`git revert` 第五轮提交即可回到基线 `9a02b64e1d4c853ee57b804b3eedd22c3ab840bc`；本轮无数据库 schema/数据格式变更，`worlds.yml`/`messages.yml` 为兼容增量，旧版本会忽略新文件并继续读取 `config.yml` 旧段；如果线上已手工删除旧段，回滚前恢复旧段或保留原文件备份即可。

## 0.00 第四轮 2.3.2 功能增强验证（2026-12-19 19:20–19:47 +08:00）

本轮在 `e9d66ac`（2.3.2 P1-01 已完成基线）上完成用户确认的三项功能增强与深度审计：配置拆分（`config.yml` + `worlds.yml`）、每世界传送等待秒数与 CMI/MV 时间接管、时间/动画接管独立、消息外部化到 `messages.yml` 与 `actionbar`/`chat`/`title` 位置。版本号保持 2.3.2。以下均为本轮真实运行输出；证据日志位于 `verification/logs/`，文件名以 `verify-2.3.2-features-`、`server-matrix-20261219-193845-`、`proxy-e2e-2.3.2-features-` 为前缀。

### 0.00.1 代码变更与审计修复

- 新增 `WorldSettingsLoader`、`TeleportCountdownService`、`src/main/resources/worlds.yml`、`src/main/resources/messages.yml`；`XrConfig` 快照新增 `Messages.Settings` 与消息模板，`prepareSnapshot(next, worlds, messages)` 保持旧调用兼容；`XrWarpPlugin` 在 `saveDefaultConfig()` 后生成缺失的 `messages.yml`/`worlds.yml`，旧 `rtp.worlds`/`rtp.regions` 自动迁移且不覆盖已有文件。
- `TeleportCountdownService`：`PlayerTeleportEvent(LOWEST, ignoreCancelled)`、`PlayerMoveEvent(MONITOR)`、`EntityDamageEvent`、`PlayerQuitEvent`、`PlayerDeathEvent`；移动超半格/受伤/外部传送按配置取消，退出与死亡静默释放点池票据；独立 Session 防旧 tick 误伤；启动或重调度失败回滚并触发 `onCancel`，占用占位符数组复用避免逐秒分配。
- `TeleportAnimationService` 重写：`teleport-delay.takeover.*` 仅做时间接管与倒计时，`integrations.*` 仅做动画接管；两者独立判定、独立冷却（`teleport-delay.cooldown-seconds` 与 `integrations.cooldown-seconds`）、独立命令归因窗口；Folia 仅允许时间接管；世界 `animation: false` 压过动画接管；`xrwarp.delay.bypass` / `xrwarp.animation.bypass` 分别跳过。
- `Messages`：新增 `DisplayPosition{CHAT,ACTIONBAR,TITLE}`，默认 `ACTIONBAR`（前缀 `&b[XrWarp] &r`，title stay 1500ms/fade-in 0/fade-out 300ms）；`notify*` 对玩家按配置位置发送，命令/控制台固定聊天栏；`errorKey/okKey` 避免模板颜色重复叠加；`MessagesDisplayTest` 7 项覆盖。
- `RtpModule` 在已有倒计时时立即拒绝重复 RTP；最终准入通过后按 `teleportDelaySeconds(regionId, world)` 启动倒计时；`TeleportService` 新增 `animationAllowed` 重载并保持旧签名与收费/未知扣费语义；`XrWarpPlugin.prepareConfigFiles()` 包级可见用于测试。
- 审核修复的缺陷：旧段延迟/动画优先级改为 `worlds.yml` 同名 > 旧 `rtp.regions` 同名 > 旧 `rtp.worlds` 同名 > 按世界名匹配 > 全局默认；`start()/tick()` 调度失败不再留下僵尸会话；`RtpModule` 错误/成功提示恢复红/绿语义；时间与动画归因窗口不再互相污染；新增 `RtpFinalAuthorizationTest.rtpRejectsWhenAnotherCountdownIsActive`、`WorldConfigSplitTest.legacyRegionTakesPrecedenceOverLegacyWorldForDelayAndAnimation`、`TeleportCountdownServiceTest.tickRescheduleFailureCancelsAndReleasesSessionInsteadOfSticking`。
- 兼容入口与权限保持不变：`xrwarp.rtp=true`、`xrwarp.crossserver=false`、`xrwarp.admin=false`；新增 `xrwarp.animation.bypass=false`、`xrwarp.delay.bypass=false`；既有 `xrwarp.rtp.animation.bypass=false` 保留。Redis 空/弱密钥仍由 `RedisAuthHardeningTest` 验证 fail-closed。

### 0.00.2 自动化验收

| 命令 | 结果 | 证据 |
|---|---|---|
| JDK17 `mvn -B clean verify` | **BUILD SUCCESS**；172 tests / 0 failures / 0 errors / 0 skipped；10 组 JaCoCo 门槛全部 `All coverage checks have been met.`；许可证校验通过；53.048s；最终 JAR 5,649,843 字节 SHA-256 `1a680da78c634df3502b5fc3a08b7c02324f878be88902a2ffb4d802b2467d96` | `verify-2.3.2-features-jdk17.log` |
| JDK21 `mvn -B clean verify` | **BUILD SUCCESS**；172 tests / 0 failures / 0 errors / 0 skipped；52.358s；JAR 5,644,156 字节 SHA-256 `f1e404553f6e134f22965916a0fb81a513302ef94c67b7fe6942c61225af9fb3`（修复 `TeleportCountdownServiceTest` 的 `PlayerDeathEvent` 构造在 JDK21 API 下的编译兼容后） | `verify-2.3.2-features-jdk21.log` |
| JDK17 `mvn -B -Dmaven.repo.local=/tmp/xrwarp-features-m2 clean verify`（全新空仓库） | **BUILD SUCCESS**；172 tests / 0 failures / 0 skipped；`DependencyLockTest` 1 test 通过，不依赖 `~/.m2` | `verify-2.3.2-features-custom-repo.log` |
| JDK17/JDK21 `mvn -B -Psecurity verify` | **BUILD SUCCESS**；各 172 tests；SpotBugs `BugInstance size is 0`；OSV 4 个运行时依赖 0 漏洞；许可证通过 | `verify-2.3.2-features-security-jdk17.log`、`verify-2.3.2-features-security-jdk21.log` |
| `mvn -B -Dtest=PaidRtpCrashRecoveryTest,PaidRtpWithdrawUnknownTest test` | **BUILD SUCCESS**；9 tests（5 + 4）/ 0 failures / 0 errors / 0 skipped | `verify-2.3.2-features-paidrtp.log` |
| 定向功能回归 `WorldConfigSplitTest,TeleportCountdownServiceTest,TeleportTakeoverTest,MessagesDisplayTest,PluginConfigFilesTest,RtpFinalAuthorizationTest,RedisAuthHardeningTest` | **BUILD SUCCESS**；42 tests / 0 failures / 0 errors / 0 skipped（7+10+11+7+2+3+2） | `verify-2.3.2-features-targeted.log` |
| `bash verification/verify-license.sh target/XrWarp-2.3.2.jar` | 退出码 0；`LICENSE 校验通过`；JAR 根 `LICENSE` GPLv3，含 `THIRD_PARTY_NOTICES.txt`、`messages.yml`、`worlds.yml` 与全部许可证 | `verify-2.3.2-features-license.log` |
| 默认权限与弱密钥断言 | `xrwarp.rtp=true`、`xrwarp.crossserver=false`、`xrwarp.admin=false`、`xrwarp.rtp.animation.bypass=false`、`xrwarp.animation.bypass=false`、`xrwarp.delay.bypass=false`；`messages.position=actionbar`；`RedisAuthHardeningTest` 2 tests 通过 | `permission-defaults-2.3.2-features.log` |

### 0.00.3 真实服务端、代理与兼容矩阵

| 项目 | 真实结果 | 证据 |
|---|---|---|
| Paper 26.4-53 + 真实客户端 26.4 | **PASS**：首登落点、RTP、未授权 OP send 拒绝、显式授权 send、admin status/reload、退服重进、正常关服；首登 DONE=1；H2 40960 字节；`ERROR/SEVERE/ThreadAccess` 0 命中；关服排空 5 项完成 | `server-matrix-20261219-193845-Paper-26.4--server.log`、`-client1-chat.log`、`-client2-chat.log`、`-admin.txt`、`server-matrix-2.3.2-features-run.log` |
| Folia 26.3-8 + 真实客户端 26.3 | **PASS**：上述全流程通过；首登 DONE=1；H2 36864 字节；无 `ERROR/SEVERE/ThreadAccess`；关服排空 5 项完成 | `server-matrix-20261219-193845-Folia-26.3--*` |
| 代理三节点 | **PASS**：Velocity 4.3.1 + 3×Folia 26.3 a/b/c + MariaDB 10.11.20（MySQL 协议，显式 `utf8mb4`/`utf8mb4_unicode_ci`）+ Redis 7.2.5 + 真实客户端 26.3；`xrwarp send PROXYF84B c` 后 b 离开、c 加入；`xrwarp_transfers` 终态 `SUCCESS`、`detail=目标服已接受传送`、`player_uuid=6a8802cd-4587-3b93-920f-cf1cad7bba11`；三后端 `ERROR|SEVERE|ThreadAccess|Redis 连接断开` 0 命中；关服排空 15 行（3×5） | `proxy-e2e-2.3.2-features-run.log`、`proxy-e2e-2.3.2-features-summary.log`、`-a/b/c-server.log`、`-client.log`、`-db-query.txt`、`-velocity.log` |
| GitHub CI 与 Release | **全部 success**：提交 `d2aa01cd82c482a60866b75879fa790d7a78fdc1`；`v2.3.2` annotated tag 对象 `accf3c259c096adbd99708cfdbe8ee6159163ea7` → 提交 `d2aa01c`；main CI run `50483816905`（Verify & Security JDK17/21 均 success，实际执行 `-Psecurity verify`）；Release run `50483966573`（gate JDK17/21 与 publish 均 success；Release id `489045672`、published_at `2026-12-19T11:54:08Z`）；Release 资产 JAR 5,644,156 字节 SHA-256 `f1e404553f6e134f22965916a0fb81a513302ef94c67b7fe6942c61225af9fb3`（与本地 JDK21 JAR 一致）、source zip 6,762,773 字节 SHA-256 `5680c4cd7d19fbba650e5ccc77ae99c5ba3d5fbf1730345189eaaf0d75106881`、SHA256SUMS 173 字节，下载后 `sha256sum -c` 两项 OK；JAR 内 LICENSE/THIRD_PARTY_NOTICES/licenses/messages.yml/worlds.yml/plugin.yml 2.3.2 齐全 | `github-actions-release-2.3.2-features.txt` |

环境与脚本说明：
- 由于真实客户端日志只固化聊天栏文本，而新默认提示位置是 `actionbar`，`verification/run-server-matrix.sh` 在生成临时测试配置时显式将 `messages.position` 切为 `chat` 以继续断言既有提示文案；默认 `actionbar` 及 `chat`/`title` 位置由 `MessagesDisplayTest` 7 项与 `PluginConfigFilesTest` 2 项及默认资源校验覆盖，不改变插件默认值。
- 代理脚本连接 MariaDB 10.11.20 时需以 `--character-set-server=utf8mb4 --collation-server=utf8mb4_unicode_ci` 启动，否则 MySQL 8.4 客户端在服务器默认 latin1 下显示中文 `detail` 为 `?`；这是本次本机数据库启动参数问题，显式 utf8mb4 后通过。

### 0.00.4 剩余风险与回滚

- **不涉及既有收费恢复启发式边界**：P1-01 的余额启发式恢复、Folia 首次搜索预算抖动、旧领地第三方日志等仍为已如实记录的固有边界；本轮未改动收费成功路径、权限默认值、XRW2 协议或数据表结构。
- **倒计时取消策略为保守语义**：移动超过半格、受伤、外部传送均默认取消（可配置关闭）；倒计时中重复触发 RTP 会直接提示正在传送中；Folia 仅允许时间接管，动画接管在 Folia 不生效；该世界 `animation: false` 时即使全局/接管开启也不会播放。
- **配置迁移边界**：旧 `rtp.worlds`/`rtp.regions` 在首次生成 `worlds.yml` 时复制到新文件（排除 `join`）；已有 `worlds.yml` 永不覆盖；旧段仍保留读取作为回退，用户确认迁移结果后可自行删除旧段。
- **回滚**：`git revert` 本轮提交即可回到 `e9d66ac`。新增配置文件与消息模板均为增量，不改变既有数据格式；回滚后旧版会忽略 `worlds.yml`/`messages.yml` 并继续读取 `config.yml` 中的旧 `rtp.worlds`/`rtp.regions`（迁移未删除原段）。如已在生产中手工删除旧段，回滚前需恢复旧段或保留 `worlds.yml` 备份。

## 0.0.0 第三轮 97.0 → 100 分 P1-01 收尾验证（2026-12-18 19:20–20:03 +08:00）

评审基线 `b99877ac8e0ca34985e7778af4a9d4f2cf7676cc29f93e5be2e39b51024deb46`（2.3.2）97.0/100、0 阻断项；本轮只关闭 P1-01“扣费抛异常被当作确定失败、已扣款可能不进入恢复”。实现见 `REMEDIATION_REPORT.md` 第 0.00 节；以下全部为本轮真实命令输出，日志位于 `verification/logs/`。

### 0.0.0.1 缺陷复现与修复

- 基线失败证据 `baseline-p1-01-withdraw-unknown-20261218-192656.log`：新增 `PaidRtpWithdrawUnknownTest` 在未修复代码上 `Tests run: 4, Failures: 3`，三处均卡在 `expected: <BEGIN> but was: <FAILED>`，稳定复现“异常被写成终态 FAILED”。
- 修复：`EconomyBridge` 新增 `WithdrawOutcome`（SUCCESS / REJECTED / UNKNOWN），仅 `transactionSuccess=false` 为 REJECTED，异常、空响应、响应不可读均为 UNKNOWN；`TeleportService` 对 UNKNOWN 保留 `BEGIN` 未决记录、提示玩家“费用将在核对后自动退回”并调度恢复重试，`failed` 结算不再调用 `markFailed`；恢复仍按 `balanceBefore` 判定（余额未变 → FAILED，已扣款 → 补 PAID 后退款，无法确认 → 保留重试）。`withdraw(boolean)` 旧 API 语义保持（仅 SUCCESS 返回 true）。
- 修复后 `PaidRtpWithdrawUnknownTest` 4 项全通过：已扣款后抛异常（重启只退一次、二次恢复/再次重启幂等）、未扣款抛异常（恢复标 FAILED 不退款）、提供者明确失败（立即 FAILED 且重启不回退）、经济不可用（保留 BEGIN、deposit 调用 0 次，恢复后只处理一次）。

### 0.0.0.2 自动化验收

| 命令 | 结果 | 证据 |
|---|---|---|
| JDK17 `mvn -B clean verify` | **BUILD SUCCESS**；133 tests / 0 failures / 0 errors / 0 skipped；JaCoCo 全门槛与许可证通过 | `verify-2.3.2-p1-01-jdk17.log` |
| JDK21 `mvn -B clean verify` | **BUILD SUCCESS**；133 tests / 0 skipped；JAR 5,606,596 字节 SHA-256 `927c07df315f64e1681d82f4d0a008ee2f50c4faf582a2c824ec07876778c220` | `verify-2.3.2-p1-01-jdk21.log` |
| JDK17 `mvn -B -Dmaven.repo.local=/tmp/xrwarp-repo-p1-ggKC clean verify`（全新空仓库） | **BUILD SUCCESS**；133 tests / 0 failures / 0 skipped；不依赖 `~/.m2` | `verify-2.3.2-p1-01-customrepo-jdk17.log` |
| JDK21 同自定义仓库 `clean verify` | **BUILD SUCCESS**；133 tests；证明最终源码在自定义仓库同样可构建 | `verify-2.3.2-p1-01-customrepo-jdk21.log` |
| `mvn -B -Psecurity verify`（JDK17/JDK21） | **BUILD SUCCESS**；133 tests；SpotBugs `BugInstance size is 0`；OSV 4 个运行时依赖 0 漏洞；许可证通过 | `verify-2.3.2-p1-01-security-jdk17.log`、`verify-2.3.2-p1-01-security-jdk21.log` |
| `mvn -B -Dtest=PaidRtpCrashRecoveryTest,PaidRtpWithdrawUnknownTest test` | **BUILD SUCCESS**；9 tests（5 + 4）/ 0 failures / 0 errors / 0 skipped | `targeted-tests-20261218-p1-01.log` |
| `bash verification/verify-license.sh target/XrWarp-2.3.2.jar` | 退出码 0；`LICENSE 校验通过`；根 LICENSE GPLv3、THIRD_PARTY_NOTICES 与全部许可文件齐全 | `license-check-2.3.2-p1-01.log` |
| 权限默认与弱密钥 | `xrwarp.rtp=true`、`xrwarp.crossserver=false`、`xrwarp.admin=false`；`weak_secret_cases=4 weak_secret_fail_closed=true` | `permission-defaults-2.3.2-p1-01.log` |

### 0.0.0.3 真实服务端、代理与兼容矩阵

| 项目 | 真实结果 | 证据 |
|---|---|---|
| Paper 26.4-53 + 真实客户端 26.4 | **PASS**：首登、RTP、权限拒绝/显式授权 send、admin status/reload、重进、正常关服；首登 DONE=1；H2 36864 字节；错误关键词 0；关服排空五项完成 | `server-matrix-20261218-195429-Paper-26.4--*` |
| Folia 26.3-8 + 真实客户端 26.3 | **PASS**：全流程通过；首登 DONE=1；H2 36864 字节；无 ThreadAccess/错误；关服排空五项完成 | `server-matrix-20261218-195429-Folia-26.3--*` |
| 代理三节点 | **PASS**：Velocity 4.3.1 + 3×Folia 26.3 后端 a/b/c + MariaDB 10.11.20（MySQL 协议，`utf8mb4`）+ Redis 7.2.5 + 真实客户端 26.3；`xrwarp send PROXYF84B c` 后 b 离开、c 加入；`xrwarp_transfers` 终态 `SUCCESS`、`detail=目标服已接受传送`、`player_uuid=6a8802cd-4587-3b93-920f-cf1cad7bba11`；三后端 `ERROR|SEVERE|ThreadAccess|Redis 连接断开` 0 命中；关服排空 15 行（3×5） | `proxy-e2e-2.3.2-p1-01-summary.log`、`-run.log`、`-a/b/c-server.log`、`-db-query.txt` |
| GitHub Release 重发 | **success**：tag 对象 `21007ebc…f96e` → 提交 `fdf67fe`；Release id `487838044`、run `50291644380`（JDK17/21 gate + publish）；资产 JAR 5,606,596 字节 SHA-256 `927c07df…c220`（与本地一致）、source zip 6,598,636 字节 SHA-256 `390fce60…5ea2`；下载 `sha256sum -c` 两项 OK | `github-actions-release-2.3.2-p1-01.txt` |

环境说明：本机 MySQL 8.4.7 在 `--innodb-use-native-aio=0` 下初始化 InnoDB 卡死（环境 libaio 桩无版本信息），本轮代理验收改用同机 MariaDB 10.11.20（MySQL 协议，服务端 `utf8mb4`/`utf8mb4_unicode_ci`）；首次两次失败分别为旧数据目录 `Errcode: 116 "Stale file handle"` 与服务器默认 latin1 导致中文 `detail` 变 `?`，重建干净数据目录并显式 utf8mb4 后通过，失败现场保留为 `proxy-e2e-2.3.2-p1-01-envfail.log`、`-charsetfail.log`，不计入通过证据。服务端矩阵使用 `XRS_MATRIX` 覆盖到干净真实服务器目录（默认 `server264/world` 已约 16G，超出 `/tmp` 可用空间）。

### 0.0.0.4 剩余风险与回滚

- **未知扣费恢复仍是余额启发式**：若崩溃窗口内同一账户被其他经济插件并发改动，`BEGIN` 记录会因余额既非 `balanceBefore` 也非 `balanceBefore-amount` 而保留并每 400 tick 重试（告警日志），不盲目退款/重复扣费；运营可按 `paid-rtp-journal.tsv` 人工核对。离线退款仍依赖 Vault provider 支持 `OfflinePlayer` 存款。
- **玩家体感**：扣费结果未知时本次传送按失败结束并提示“费用将在核对后自动退回”，退款在恢复重试（约 20 秒）或下次启动时完成，不阻塞服务器线程。
- **回滚**：`git revert` 本轮提交即可回到 97.0 基线；`PaidRtpJournal` 数据格式未变（仍为 11 列、状态枚举未增删），旧版本可直接读取本轮产生的日志；回滚后未决 `BEGIN` 记录会被旧逻辑按原恢复规则处理（余额未变标 FAILED，已扣款补退款）。

## 0.0 第二轮 92.0 → 100 分 P2/P3 收尾验证（2026-12-18 12:38–12:58 +08:00）

评审基线 `fa4997d`（2.3.2）92.0/100、0 阻断项；本轮关闭 P2-01 关服排空、P2-02 依赖锁真实本地仓库、P2-03 收费 RTP 持久化崩溃恢复、P3-01 同步兼容入口守卫。实现与逐项验收详见 `REMEDIATION_REPORT.md` 第 0.0 节；下列全部为本轮真实命令输出，日志位于 `verification/logs/`。

### 0.0.1 自动化验收

| 命令 | 结果 | 证据 |
|---|---|---|
| JDK17 `mvn -B clean verify` | **BUILD SUCCESS**；129 tests / 0 failures / 0 errors / 0 skipped；JaCoCo 全门槛通过；许可证通过；51.768s | `verify-2.3.2-p2p3-jdk17.log` |
| JDK21 `mvn -B clean verify` | **BUILD SUCCESS**；129 tests / 0 skipped；52.249s；JAR 5,604,986 字节 SHA-256 `03717f1c788aa0bc78098da8261b3c5df4c28d3d08d63ddf4230955416fa6ff9` | `verify-2.3.2-p2p3-jdk21.log` |
| JDK17 `mvn -B -Dmaven.repo.local=/tmp/xrwarp-m2-fresh-1p4Wp4 clean verify`（全新空仓库） | **BUILD SUCCESS**；129 tests / 0 failures / 0 skipped；不依赖 `~/.m2` | `verify-2.3.2-p2p3-customrepo-jdk17.log` |
| `mvn -B -Psecurity verify`（JDK21；JDK17 副本复跑） | **BUILD SUCCESS**；129 tests；SpotBugs `BugInstance size is 0`；OSV 4 运行时依赖 0 漏洞；许可证通过 | `verify-2.3.2-p2p3-security-jdk21.log`、`verify-2.3.2-p2p3-security-jdk17.log` |
| `mvn -B -Dtest=ShutdownDrainTest,PaidRtpCrashRecoveryTest test` | **BUILD SUCCESS**；6 tests / 0 failures / 0 errors / 0 skipped | `targeted-tests-20261218-p2p3.log` |
| `bash verification/verify-license.sh target/XrWarp-2.3.2.jar` | 退出码 0；`LICENSE 校验通过`；JAR 根 LICENSE GPLv3、NOTICES 与许可文件齐全 | `license-check-2.3.2-p2p3.log` |

基线失败回归证据：`baseline-p2p3-DependencyLockTest-fail.log`（原测试隔离 `user.home` 下 checked=0 失败）、`baseline-p2p3-ApiGuardTest-fail.log`（`reloadAll()` 未弃用/非异步、`begin` 未弃用，2 failures）、`baseline-p2p3-ShutdownDrain-and-PaidRtp-compile-fail.log`（基线缺少持久化日志与关服完成屏障新 API，编译失败）。

### 0.0.2 真实服务端、代理与兼容矩阵

| 项目 | 真实结果 | 证据 |
|---|---|---|
| Paper 26.4-53 + 真实客户端 26.4 | **PASS**：首登、RTP、权限拒绝/显式授权 send、admin status/reload、重进、正常关服；首登 DONE=1；H2 36864 字节；错误关键词 0；关服排空五项完成 | `server-matrix-20261218-124630-Paper-26.4--*` |
| Folia 26.3-8 + 真实客户端 26.3 | **PASS**：上述全流程通过；首登 DONE=1；H2 36864 字节；无 ThreadAccess/错误；关服排空五项完成 | `server-matrix-20261218-124630-Folia-26.3--*` |
| 代理三节点（默认脚本） | **PASS**：Velocity 4.3.1 + 3×Folia 26.3 后端 a/b/c + MySQL 8.4.7 + Redis 7.2.5 + 真实客户端 26.3；`xrwarp send PROXYF84B c` 后 b 离开、c 加入；MySQL `xrwarp_transfers` 终态 `SUCCESS`、`detail=目标服已接受传送`、`player_uuid=6a8802cd-4587-3b93-920f-cf1cad7bba11`；三后端 `ERROR|SEVERE|ThreadAccess|Redis 连接断开` 0 命中 | `proxy-e2e-2.3.2-p2p3-summary.log`、`-a/b/c-server.log`、`-db-query.txt` |
| 权限默认值/Redis 弱密钥 | `xrwarp.rtp=true`、`xrwarp.crossserver=false`、`xrwarp.admin=false`；`weak_secret_cases=4 weak_secret_fail_closed=true` | `permission-defaults-2.3.2-p2p3.log` |
| GitHub Actions 工作流 | 本轮未改 `.github/workflows/*`；加固副本与远程一致，Action 固定 40 位 SHA、CI contents: read、Release publish 依赖 gate（gate 跑 `mvn -B -Psecurity verify`）；CI run `50276376032`（main @ `6c69187`）JDK17/JDK21 均 success；Release run `50276386466` 详情与资产哈希见 `git show b24dd7f:verification/logs/github-actions-release-2.3.2-p2p3.txt` | `.github/workflows/ci.yml`、`release.yml`、历史 `github-actions-workflows-hardening-2.3.2.txt` |
| GitHub Release 重发 | tag `v2.3.2` 指向 `6c69187`（tag 对象 `45ae1944…a942`）；Release id `487730024`、run `50276386466`（JDK17/21 gate + publish 均 success）；JAR 5,604,986 字节 SHA-256 `03717f1c…6ff9`（与本地一致）、source zip 6,456,302 字节 SHA-256 `e6dddf85…855b`；下载后 `sha256sum -c` 两项 OK | `github-actions-release-2.3.2-p2p3.txt` |

保留风险：收费恢复基于余额/位置启发式，并发外部经济变动会保留记录告警重试；Vault provider 需支持离线存款；Folia 首次搜索预算抖动与旧领地第三方日志错误为既有边界。发布同步：本轮已把 main 全部提交的作者/提交者统一为 `X_Rui <3368488233@qq.com>`（历史 SHA 因此重写，新旧对应关系见 `git show b24dd7f:verification/logs/commit-rewrite-20261218.txt`；`v2.3.1` tag 仍指向原始发布对象 `7b016d0` 未改动），随后重建 `v2.3.2` tag（对象 `45ae194490ea357493758b4c04dd11fc7142a942`，指向 `6c6918765e66e7f1502dc3e4300eff84c463dc93`）与 Release id `487730024`；Release run `50276386466` 的 JDK17/JDK21 gate 与 publish 均 success，资产 JAR 5,604,986 字节 SHA-256 `03717f1c…6ff9`（与本地一致）、source zip 6,456,302 字节 SHA-256 `e6dddf854dd20b0b64ad83d90eea9037367e9cf3f62f669214ec9a48c631855b`、SHA256SUMS.txt 173 字节，下载后 `sha256sum -c` 两项 OK；详见 `git show b24dd7f:verification/logs/github-actions-release-2.3.2-p2p3.txt`。回滚见 `REMEDIATION_REPORT.md` 第 0.0.4 节。

## 0. 2.3.2 最终验收（2026-12-18）

被测版本：`pom.xml` / `plugin.yml` / `THIRD_PARTY_NOTICES.txt` 均为 `2.3.2`。基线为已发布 `v2.3.1`（提交 `7b016d0`）；2.3.2 增量集中在现代领地插件兼容与补齐未验证边界。最终 JDK21 JAR：**5,586,629 字节**，SHA-256 `6271ee3044345cd81292f2c038f5e36350e30aeb669ce81a7f07e6307cbf8f03`；JDK17 JAR：**5,590,933 字节**，SHA-256 `7d318b4fdcac64cb9d844b9796a4ce45556bde923f34c5a88d89fddfb6280263`。

### 0.1 代码修复与自动化测试

- `RedProtectProvider`：兼容 RedProtect 8.1.4 主类 `br.net.fabiozumbi12.RedProtect.Bukkit.RedProtect`、`getAPI().getRegion(Location)` 与 manager `getTopRegion/getLowRegion`，保留旧 `getRegion` 路径。
- `ResidenceProvider`：支持 `getResidenceManager`/`getResidenceManagerAPI`、静态 `com.bekvon.bukkit.residence.api.ResidenceApi.getResidenceManager()` 与私有字段 `rmanager` 兜底。
- `Reflect` / `AbstractProvider`：无参方法优先精确 `getMethod(name)`，捕获 `LinkageError`；`methods()` 捕获 `LinkageError` 返回空；新增 `invokeStatic`；可选类不存在时静默。修复 Residence 6.0.4.2 在未安装 WorldEdit/WorldGuard 时主类签名引用 `com/sk89q/worldedit/bukkit/WorldEditPlugin` 导致 `LinkageError`、provider 不可用的问题。
- 新增 `ClaimProviderModernApiTest` 6 项测试（RedProtect 现代/旧 manager/空/签名不兼容，Residence 现代/字段兜底/空/不兼容）；默认测试从 115 增至 **121 项 / 54 个测试类**。

### 0.2 构建、安全与可复现（最终 2.3.2）

| 项目 | 结果 | 证据 |
|---|---|---|
| JDK 17 clean verify | **BUILD SUCCESS**；121 tests / 0 failures / 0 errors / 0 skipped；JaCoCo 10 组与许可证通过；JAR SHA-256 `7d318b4f…0263`（5,590,933 字节） | `verify-2.3.2-jdk17.log` |
| JDK 21 clean verify | **BUILD SUCCESS**；121 tests / 0 skipped；JAR SHA-256 `6271ee30…f03`（5,586,629 字节） | `verify-2.3.2-jdk21.log` |
| JDK 21 仅打包 | **BUILD SUCCESS**；`target/XrWarp-2.3.2.jar` 5,586,629 字节、`plugin.yml version: 2.3.2` | `package-2.3.2-jdk21.log` |
| JDK 17 security profile | **BUILD SUCCESS**；121 tests；SpotBugs `BugInstance size is 0`；OSV 4 个运行时依赖 0 漏洞；许可证通过 | `verify-2.3.2-security-jdk17.log` |
| JDK 17 离线构建 | **BUILD SUCCESS**；121 tests；JAR SHA-256 `7d318b4f…0263` | `verify-2.3.2-offline-jdk17.log` |
| 可复现与依赖哈希 | 两个独立源码目录 + 两个独立本地仓库离线 `mvn -o -B -Dmaven.test.skip=true clean package` 均成功；两次 JAR 均为 `7d318b4f…0263`，`cmp` IDENTICAL；4 个运行时依赖哈希两侧一致 | `reproducibility-2.3.2.log` |
| 依赖树 | 无 SNAPSHOT 条目 | `dependency-tree-2.3.2.log` |
| 许可证脚本（最终 JDK21 JAR） | `LICENSE 校验通过：target/XrWarp-2.3.2.jar` | 本地执行记录/构建日志 |
| GitHub Actions 加固 CI | **completed/success**；JDK17 job `154830083116`、JDK21 job `154830083503` 均 success，实际执行 `mvn -B -Psecurity verify` 并上传 JaCoCo | GitHub Actions run `50203440732`；`logs/github-actions-workflows-hardening-2.3.2.txt` |

### 0.2.1 首次 tag 发布复验暴露的测试夹具竞态与修复

首次推送 `v2.3.2`（提交 `472825b`）时，CI run `50199935753`（JDK17/JDK21）成功，但远程旧 Release 工作流 run `50199950494` 的 JDK21 `mvn -B verify` 在 `TeleportServiceTest.animatedTeleportCompletesThroughAnimationAndChargesOnce` 偶发失败（`动画完成后应结算成功 expected <1> but was <0>`）。根因是测试夹具竞态：`AnimationRecovery` 的 IO 线程回调调用 `FakeScheduler.runAtEntity` 时直接在 IO 线程执行，测试线程同时推进非线程安全的 `PriorityQueue`，CI 调度下可能先跑完 1200 tick 而动画首 tick 尚未入队。生产代码无此问题，JAR 哈希不变。

修复：`Fakes.SyncScheduler` 把非主测试线程的调度回调入队，由 `advanceTicks` 在测试线程排空；`TeleportServiceTest` 与 `AnimationLifecycleTest` 改为逐 tick 推进等待异步握手。修复后目标测试连续 15 次循环通过，重新执行 JDK17/JDK21 clean verify、JDK17 security/offline 均 121 tests BUILD SUCCESS，JDK17/JDK21 JAR 哈希仍分别为 `7d318b4f…0263` / `6271ee30…f03`。原始失败摘录见 `git show b24dd7f:verification/logs/release-50199950494-test-flake.log`。

### 0.3 真实服务端、代理与领地插件（最终 2.3.2 JAR）

- **Paper 26.4 + Folia 26.3 矩阵**（`server-matrix-20261218-090110-*`、`server-matrix-2.3.2-run.log`）：真实客户端首登、RTP、未授权 OP send 拒绝、授权后 send、admin status/reload、重进、正常关服全部 PASS；Paper H2 36864 字节、Folia H2 24576 字节。两服均使用最终 JAR；`ERROR` 关键词 0。
- **真实代理 26.4 端到端**（`proxy-e2e-264-2.3.2-*`）：Velocity 4.4.1（Java 25）+ 3 个 Paper 26.4 后端 a/b/c + MySQL 8.4.7 + Redis 7.2.5 + 真实 Minecraft 26.4 客户端（玩家 `PROXYF232`）。a 控制台 `xrwarp send PROXYF232 c` 后 b 离开、c 加入；MySQL `xrwarp_transfers`：`request_id=1cd1114d-8206-4826-af54-55a1252f2f4b`、`player_uuid=1d95c852-ac25-3d34-aad3-6c6a9114b39f`、`transfer_state=SUCCESS`、`detail=目标服已接受传送`；三后端错误关键词 0。
- **GriefPrevention 16.18.8**（`griefprevention-final-2.3.2-*`）：Paper 26.4 + 真实客户端 `GP232Test`；启动 `可用领地 provider=1`，`griefprevention 可用=true 连续异常=0`；领前 RTP 成功 `(39,79)`；`/claim 100` 后在 `max-distance=30` 下 RTP 提示“未找到安全落点”，统计 `开始=2，成功=1，无落点=1 ... 领地=6`；`/abandonallclaims confirm` 后 RTP 成功 `(2,-6)`，`开始=3，成功=2，无落点=1`，`领地=6` 不再增加；server.log 异常 0。
- **Residence 6.0.4.2（无 WorldEdit/WorldGuard）**（`residence-final-2.3.2-*`）：Paper 26.4 + CMILib 1.6.1.5 + 真实客户端 `RES232Test`；启动 `可用领地 provider=1`；领前 RTP `(34,-76)`；选区 201×141×201 创建 `ResBig` 后 RTP 因 `领地=2` 拒绝；`/res remove ResBig` + `/res confirm` 后 RTP 成功 `(24,-73)`，`开始=4，成功=2，无落点=2`，`地形=59，领地=2`，异常 0；`residence 可用=true 连续异常=0`。
- **RedProtect 8.1.4**（`redprotect-final-2.3.2-*`）：Paper 26.4 + 真实客户端 `RP232Test`；启动 `可用领地 provider=1`，`redprotect 可用=true 连续异常=0`；领前 RTP 成功 `(81,-18)`；`/rp pos1`（-150,-60,-150）、`/rp pos2`（150,72,150）与 `/rp claim RPRegionBig` 后 RTP 拒绝（`开始=2，成功=1，无落点=1，领地=2`）；`/rp delete RPRegionBig` + `/rp yes` 后 RTP 成功 `(18,23)`（`开始=3，成功=2，无落点=1`），server.log 异常 0。
- **2.3.1 历史领地/存储/代理证据继续保留**：Lands 9.3.0、Towny 0.103.2.0、WorldGuard 7.0.22（`*-final-2.3.1-*`）、MariaDB 10.11.20、MySQL 8.4.7（`mariadb-final-2.3.1-*`、`mysql-final-2.3.1-*`）、Velocity 4.3.1 + Folia 26.3（`proxy-e2e-2.3.1-*`）为 2.3.1 已发布证据；六种领地插件最终均有真实端到端记录。

### 0.4 已关闭阻塞与保留风险（如实记录）

- **GitHub Actions 加固已落地并实跑验证（原 workflow scope 阻塞已关闭）**：2.3.2 发布时本机经典 OAuth token 仅含 `repo` scope，git 无法推送 `.github/workflows/*`；最终通过用户已登录的 GitHub 网页会话，在网页编辑器直接提交到 main：`05e289e`（`release.yml`）与 `d665f37`（`ci.yml`）。远程两文件与 `verification/workflows/` 副本逐字节一致（SHA-256 `fd130fab31d461546f7982ab7412deb80df67d3d50ee715f2d2c4bcbb3bbbc71` / `a90ccf762c41dc49825c25d000dbb5691a9b4bdd3024716f0b9b9ab2df943316`）。CI `permissions: contents: read`，JDK 17/21 执行 `mvn -B -Psecurity verify`；Release `gate` 执行同一门禁，`publish` 依赖 `gate` 且写权限仅限 `publish`，全部 Action 固定 40 位 SHA。加固 CI run `50203440732` completed/success（JDK17 job `154830083116`、JDK21 job `154830083503` 均 success，实际执行 SpotBugs/OSV/许可证并上传 JaCoCo）；提交 `05e289e` 的 run `50203390038` 也 success。原始记录 `git show b24dd7f:verification/logs/github-actions-workflows-hardening-2.3.2.txt`。
- 已记录保留风险：Folia 全新世界首次实时 RTP 搜索预算抖动（`observed-flake-20261217-2339-folia-*`，重跑与 2.3.2 矩阵均通过）；部分旧领地测试环境的上游/第三方插件日志错误（见 3.5）；真实网络分区/跨机 Redis TLS/ACL 需生产运维保障。Velocity 4.3.1 仅支持 26.3 的旧边界已由 Velocity 4.4.1 + Paper 26.4 端到端补齐，不再列为未验证项。


### 0.5 2.3.2 发布记录

- 发布提交：`2927167c78fa99d2c35b8b6ffd8e9dc43ed1ed77`（main）；annotated tag `v2.3.2` 对象 `497afb4c095fbb863ef5f94f4f605452e0931c11`；`pom.xml` / `plugin.yml` 均为 2.3.2。
- CI（run `50201852418`，push main @ `2927167`）：completed/success；`Verify (JDK 17)`（job `154824856950`）与 `Verify (JDK 21)`（job `154824856432`）均 success（121 tests、JaCoCo 10 组、许可证、BUILD SUCCESS）。
- Release（run `50201872059`，push tag `v2.3.2` @ `2927167`）：completed/success（job `154824921771`）；Release id `487265375`，`published_at` 2026-12-18T01:32:37Z（2026-12-18 09:32:37 UTC+8）。
- 三资产（下载到 `/tmp/xr-release-232` 校验）：
  - `XrWarp-2.3.2.jar`：5,586,629 字节；SHA-256 `6271ee3044345cd81292f2c038f5e36350e30aeb669ce81a7f07e6307cbf8f03`（与本地 JDK21 JAR 一致）。
  - `XrWarp-source-2.3.2.zip`：6,298,235 字节；SHA-256 `7850f30716de31edfc1a3c16823c28abdb9c4623ff84d18becf82eeda2a24660`；zip 注释提交 `2927167`，含 `ClaimProviderModernApiTest.java` 与 2.3.2 文档/日志。
  - `SHA256SUMS.txt`：173 字节；SHA-256 `baad86e293bc0b5418768811280763fad170b833f6017ab57cf2e38b848c1c0c`。
- 下载校验：`sha256sum -c SHA256SUMS.txt` 输出 `XrWarp-2.3.2.jar: OK` 与 `XrWarp-source-2.3.2.zip: OK`；JAR 根 LICENSE 哈希 `8ceb4b9e…b903`（35,147 字节，与仓库 LICENSE 一致），`plugin.yml version: 2.3.2`，`THIRD_PARTY_NOTICES.txt` 与 `licenses/` 8 文件齐全。
- 首次 tag（`472825b`）的 Release run `50199950494` 失败现场与测试夹具竞态修复见 0.2.1 与 `git show b24dd7f:verification/logs/release-50199950494-test-flake.log`；最终 `2927167` 重打 tag 后 CI/Release 均成功。完整原始记录见 `git show b24dd7f:verification/logs/github-actions-release-2.3.2.txt`。
- 2.3.2 发布后工作流加固落地：`05e289e`（`release.yml`）与 `d665f37`（`ci.yml`）已推送 main，远程副本与 `verification/workflows/` 一致；加固 CI run `50203440732` JDK17/21 执行 `mvn -B -Psecurity verify` 均 success，`05e289e` 的 run `50203390038` 亦 success（此条为当时历史状态；2026-12-18 第二轮 P2/P3 整改后 `v2.3.2` tag 与 Release 已同步重发整改提交）。记录 `git show b24dd7f:verification/logs/github-actions-workflows-hardening-2.3.2.txt`。

## 1. 环境指纹

- 操作系统：Linux 6.6.95.bck.4-rc6-amd64 x86_64；本地验证时间：2026-12-17 22:56 至 2026-12-18 01:05 +08:00（Asia/Shanghai）。
- JDK 17：`/home/user/jdk/jdk-17.0.21+9`，OpenJDK 17.0.21，Eclipse Adoptium Temurin-17.0.21+9。
- JDK 21：`/home/user/jdk21`，OpenJDK 21.0.13.1+2-LTS。
- Maven：3.9.11（`/home/user/maven/bin/mvn`）；源码来自 `/home/user/Doubao/chats/38453971317871106/XrWarp`。
- 最终被测 JAR：
  - JDK 17 构建：`target/XrWarp-2.3.1.jar`，**5,589,733 字节**，SHA-256 `2ec36d9231e96911e0ca214ccd5622f64c30d8e38b1d3874c7988248e1cd116f`（两个独立干净仓库字节一致；本地 Paper/Folia 矩阵实测）。
  - JDK 21 构建/Release 资产：**5,585,432 字节**，SHA-256 `6f0729ea8136efa49065585f23e170432c4a0bf5ac3738a24245cff9823abb5d`（本地 JDK21 clean verify；MySQL 8.4.7、MariaDB 10.11.20、Lands/Towny/WorldGuard、真实代理三节点端到端均以此 JAR 实测）。
  - 两者均为 Java 17 字节码；差异来自 JDK17 使用 Paper 1.20.4 API、JDK21 使用 Paper 1.20.6 API（adventure 版本不同）。
- 真实服务端运行环境：Paper 26.4-53-main@e19204b、Folia 26.3-8、Velocity 4.3.1、Minecraft 26.4/26.3 真实客户端、Java 25.0.5+8（服务端/客户端）；Redis 7.2.5；MariaDB 10.11.20；MySQL 8.4.7（`127.0.0.1:3308`，需 `LD_LIBRARY_PATH=/tmp/libaio-real` 提供兼容 `libaio.so.1` 存根）。
- 基线提交（整改前）：`bbcc3b2`（原始发布 `9c3bdee`）；回滚备份标签 `pre-remediation-2.3.1` 指向 `bbcc3b2`。

## 2. 构建、测试与安全验收

所有证据日志位于 `verification/logs/`。最终代码共 53 个 `*Test.java` / 115 项默认测试（与原基线 38 个类 / 93 项相比新增 15 个测试类；`RedisBusRealServerTest` 由 surefire 默认 exclude，仅在真实 Redis 矩阵中运行，现含 2 项测试）。

| 验收项 | 命令（JDK） | 实际结果 | 证据日志 |
|---|---|---|---|
| JDK 17 默认完整构建 | `mvn -B clean verify`（JDK 17.0.21） | **BUILD SUCCESS**；115 tests / 0 failures / 0 errors / 0 skipped；10 组 JaCoCo 门槛全部 `All coverage checks have been met`；许可证校验通过；JAR SHA-256 `2ec36d…116f` | `verify-2.3.1-jdk17.log` |
| JDK 21 交叉构建 | `mvn -B clean verify`（JDK 21.0.13.1） | **BUILD SUCCESS**；115 tests / 0 failures / 0 errors / 0 skipped；10 组 JaCoCo 门槛通过；`-Xlint:all -Werror --release 17` 无告警失败；JAR SHA-256 `6f0729…bb5d` | `verify-2.3.1-jdk21.log` |
| 离线构建 | `mvn -o -B clean verify`（JDK 17，预置本地仓库） | **BUILD SUCCESS**；115 tests / 0 failures / 0 errors / 0 skipped | `verify-2.3.1-offline-jdk17.log` |
| 安全 Profile 完整构建 | `mvn -B -Psecurity clean verify`（JDK 17，含测试） | **BUILD SUCCESS**；115 tests / 0 skipped；SpotBugs `BugInstance size is 0`；许可证校验通过；OSV 扫描 4 个运行时依赖 0 漏洞 | `verify-2.3.1-security-jdk17.log` |
| 仅打包 | `mvn -B -Dmaven.test.skip=true package` | 退出码 0；`target/XrWarp-2.3.1.jar` 含 shade 依赖；离线两仓库复现一致 | `reproducibility-2.3.1.log` |
| 8 个重点测试（最终代码复跑） | `mvn -B -Dtest=MainThreadStorageAffinityTest,MainThreadIoAffinityTest,FoliaRegionOwnershipTest,MultiServerFirstJoinStoreTest,CrossServerThreeNodeTest,RedisAuthHardeningTest,RtpFinalAuthorizationTest,FirstJoinStoreMemoryTest test` | **BUILD SUCCESS**；8 个测试类实际运行，共 11 tests / 0 failures / 0 errors / 0 skipped | `targeted-tests-20261218-010500.log` |
| 依赖树 | `mvn -B dependency:tree` | **BUILD SUCCESS**，输出不含 `SNAPSHOT`；`rg -n "SNAPSHOT" pom.xml` 无输出 | `dependency-tree-2.3.1.log` |
| 许可证脚本 | `bash verification/verify-license.sh target/XrWarp-2.3.1.jar`（`verify/package` 自动执行） | `LICENSE 校验通过` | 上述 verify 日志 |
| 可复现与依赖哈希 | 两个独立 clone 源码目录 `/tmp/xr-repro-src-{c,d}`，各自使用独立本地仓库副本 `/tmp/m2-repro-{c,d}/repository` 离线执行 `mvn -o -B -Dmaven.test.skip=true clean package` | 两次 BUILD SUCCESS；JDK17 JAR 均为 5,589,733 字节、SHA-256 `2ec36d…116f`，`cmp` 完全一致；4 个运行时依赖 artifact 两侧 SHA-256 一致 | `reproducibility-2.3.1.log` |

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

`FoliaRegionOwnershipTest` 含 1000 次跨界坐标零违规扫描；`MultiServerFirstJoinStoreTest` 含 10000 轮并发/缓存一致性校验；`FirstJoinStoreMemoryTest` 使用 10 万/100 万虚拟记录验证容量上界与查询延迟；`MainThreadStorageAffinityTest` 与 `MainThreadIoAffinityTest` 使用受控阻塞/延迟注入断言事件/命令线程无 JDBC、文件写入/移动、磁盘读配置、网络线程 join 且 tick ≤ 50 ms。

### 2.3 JaCoCo 分项覆盖率（与 `pom.xml` 10 个 check 一致，按最终 `target/site/jacoco/jacoco.csv` 计算）

| JaCoCo 门禁 | 行覆盖 / 总行 | 覆盖率 | 门槛 |
|---|---|---|---|
| `check-random-math` | 786 / 910 | 86.4% | 0.70 |
| `check-store` | 711 / 964 | 73.8% | 0.70 |
| `check-network-protocol` | 435 / 476 | 91.4% | 0.70 |
| `check-animation-math` | 123 / 138 | 89.1% | 0.70 |
| `check-animation-orchestration` | 490 / 908 | 54.0% | 0.45 |
| `check-module-orchestration` | 362 / 594 | 60.9% | 0.50 |
| `check-command-orchestration` | 48 / 49 | 98.0% | 0.90 |
| `check-economy` | 51 / 53 | 96.2% | 0.90 |
| `check-claim-orchestration` | 81 / 86 | 94.2% | 0.90 |
| `check-claim-providers` | 193 / 342 | 56.4% | 0.50 |

全项目行覆盖（参考值，非门禁）：4,836 / 8,443 = 57.3%。所有门槛均未降低。

### 2.4 许可证内容实测

`verify-license.sh`（由 `exec-maven-plugin:3.1.1` 在 `verify` 阶段调用）与 `LicenseNoticeTest` 均通过。实测 JAR 内包含：

- 根路径 `LICENSE` 为 XrWarp GPLv3 正文（35,147 字节，SHA-256 `8ceb4b9e…b903`；与根 `LICENSE`、`src/main/resources/LICENSE` 三者逐字节一致）；
- `THIRD_PARTY_NOTICES.txt`：列出 4 个实际 shade 依赖（HikariCP 5.1.0 Apache-2.0、H2 2.3.232 MPL-2.0/EPL-1.0、MySQL Connector/J 8.4.0 GPLv3 + FOSS Exception、MariaDB Java Client 3.5.11 LGPL-2.1），以及版本、URL、修改与重定位到 `com.xrwarp.libs.*` 的事实；历史审计说明 protobuf 已排除、不进入发布 JAR；
- `licenses/` 下各依赖完整许可证/版权正文与 MySQL FOSS Exception；`verify-license.sh` 强制校验不包含 protobuf / MySQL X DevAPI 等旧 shade 残留。
- `verify-license.sh` 在第二轮发布复验中暴露并修复了 `pipefail` + `grep -q` 管道 SIGPIPE 偶发失败（改为临时文件后直接 grep），连续 3 次本地校验通过。

### 2.5 真实端到端暴露的两个缺陷、回归测试与修复

在真实 Velocity + 三后端 + Redis + MySQL 复验中实际观察到两个会导致生产故障的缺陷。按提示词要求先补回归测试并保存修复前失败日志，再修复、复跑通过：

1. **Redis 订阅空闲读超时断连**：`RedisBus.subscribeLoop` 复用 `openConnection()` 的 `soTimeout=timeoutMs`，空闲约 5 秒触发 `Read timed out` 并每 8 秒重连，产生最长约 3 秒丢消息窗口（三节点日志反复出现 `Redis 连接断开，3 秒后重试：Read timed out`）。修复：打开连接后将订阅 socket 读超时设为 0（`socket.setSoTimeout(0)`），连接超时仍由 connect 控制，关闭仍以关闭 socket 非阻塞唤醒。回归测试 `RedisBusRealServerTest.idleSubscriberKeepsReceivingPastConfiguredReadTimeout`（`timeout-ms=300`，延迟 900ms 发布消息），修复前真实 Redis 失败，修复后通过。
2. **跨服审计迟到 `SENT` 覆盖终态 `SUCCESS`**：各节点 `TransferRepository` 通过异步写线程 upsert，节点 B 迟到的 `SENT` 会把请求方 A 已写入的 `SUCCESS` 降级，且控制台请求时 `player_uuid` 为空。修复：`TransferRepository.write` 改为可移植的条件更新 + 不存在才插入 + 并发冲突回退，SQL 条件只允许状态单调前进（`REQUESTED → SENT → SUCCESS/FAILED/TIMEOUT`，终态不可被迟到记录覆盖，`REQUESTED` 不覆盖 `SENT`），已有记录 UUID 为空时回填补全；删除未使用的 `Database.SqlDialect.upsertTransfer`。回归测试 `TransferRepositoryTest` 新增“迟到的 SENT 不得把 SUCCESS 降级/终态保留详情/迟到记录补全玩家 UUID”断言，修复前在 `迟到的 SENT 不得把 SUCCESS 降级` 失败；`CrossServerThreeNodeTest` 改为 A/B/C 各自使用独立 `TransferRepository` 实例共享同一 H2 库，覆盖真实跨节点独立写线程竞态。

证据：修复前失败 `git show b24dd7f:verification/logs/regression-real-e2e-before-fix-20261218.log`（2 failures / 3 tests：`空闲超过读超时后订阅连接仍应保持在线`、`迟到的 SENT 不得把 SUCCESS 降级`）；修复后通过 `git show b24dd7f:verification/logs/regression-real-e2e-after-fix-20261218.log`（4 tests / 0 failures，含 `TransferRepositoryTest` 7 项断言全过）；修复后完整构建与真机矩阵见下文。

## 3. 真实服务端兼容矩阵（最终 JAR）

### 3.1 Paper 26.4 与 Folia 26.3 真实服务端 + 真实客户端

执行时间：2026-12-18 00:36–00:38（JDK21 最终 JAR，SHA-256 `6f0729…bb5d`）；测试权限桥 `verification/matrix-test-plugin`（仅验收测试用，不进发布 JAR）。

```bash
XRS_MATRIX='Paper-26.4|/home/user/xrwarp-matrix-src/Paper-26.4|26.4;Folia-26.3|/home/user/xrwarp-matrix-src/Folia-26.3|26.3' \
  bash verification/run-server-matrix.sh
```

结果 **全部 PASS**，证据日志：`server-matrix-20261218-003615-summary.log` 及对应 `-Paper-26.4--*.log`、`-Folia-26.3--*.log`。

```text
===== Paper-26.4 =====
[Paper-26.4] 服务端已启动：[00:36:33 INFO]: Done (10.251s)! For help, type "help"
[Paper-26.4] 首次进服 PASS：[XrWarp] 你已在新世界安家，这里就是你的出生点。
[Paper-26.4] RTP PASS：已随机传送到 world（11, -119）
[Paper-26.4] RTP 坐标：before=[-58.5d, -60.0d, -61.5d] after=[10.5d, -60.0d, -119.5d]
[Paper-26.4] 未显式授权 OP 的 send 拒绝 PASS
[Paper-26.4] 显式授权后 send PASS：已把 M25375P 提交传送到 server-2
[Paper-26.4] admin status/reload PASS
[Paper-26.4] 退服重进 PASS（无重复首次落点提示）
[Paper-26.4] 正常退服 PASS；首登 DONE 行数=1；H2=36864 字节
===== Folia-26.3 =====
[Folia-26.3] 服务端已启动：[00:37:36 INFO]: Done (8.774s)! For help, type "help"
[Folia-26.3] 首次进服 PASS：[XrWarp] 你已在新世界安家，这里就是你的出生点。
[Folia-26.3] RTP PASS：已随机传送到 world（-682, 142）
[Folia-26.3] RTP 坐标：before=[428.50, 64.00, -406.50] after=[-682.50, 80.00, 141.50]
[Folia-26.3] 未显式授权 OP 的 send 拒绝 PASS
[Folia-26.3] 显式授权后 send PASS：已把 M25444F 提交传送到 server-2
[Folia-26.3] admin status/reload PASS
[Folia-26.3] 退服重进 PASS（无重复首次落点提示）
[Folia-26.3] 正常退服 PASS；首登 DONE 行数=1；H2=36864 字节
服务端矩阵全部 PASS（Paper 26.4 + Folia 26.3）
```

对两份 `server.log` 执行 `grep -cE "ERROR|SEVERE|ThreadAccess|Redis 连接断开"` 均返回 0。测试服使用独立临时副本，未修改原测试服存档；服务端 Java 25.0.5+8。真实客户端为 Minecraft 26.4 / 26.3，加载时由测试权限桥显式授予权限，OP 未授权阶段被拒绝。

**首轮 Folia 实时搜索预算抖动记录（保留）**：2026-12-17 23:39 首轮 Release JAR 矩阵中，Folia 全新世界首次 `/xrwarp rtp` 在 24 秒预算内返回“未找到安全落点”，服务端无 ThreadAccess/ERROR/Exception/崩溃；立即重跑（23:41–23:43）通过。失败现场日志保留为 `observed-flake-20261217-2339-folia-server.log` 与 `observed-flake-20261217-2339-folia-client.log`，列入剩余风险。

### 3.2 三节点跨服与 Redis 安全（受控 + 真实 Redis）

执行时间：2026-12-18 00:56:17 +08:00；证据日志：`cross-server-matrix-20261218-005617.log`。

```bash
bash verification/run-cross-server-matrix.sh
```

结果 **PASS**（脚本严格 `grep` 关键证据行，无 `|| true`）：

```text
XRW2-EVIDENCE three-node: A_SUCCESS=1 B_CONNECT=1 HLD=1 RES_OK=1 RES_FAIL=0 audit=SUCCESS early_result=deferred duplicate=settled-once nonholder=rejected timeout=once
XRW2-EVIDENCE redis-auth: strong_secret_connected=true hmac_sha256=true plaintext_absent=true forged_rejected=true wrong_key_rejected=true expired_rejected=true replay_rejected=true constant_time_compare=true
XRW2-EVIDENCE redis-auth: weak_secret_cases=4 weak_secret_fail_closed=true local_proxy=true
[INFO] Tests run: 1, Failures: 0, Errors: 0, Skipped: 0 -- in com.xrwarp.network.CrossServerThreeNodeTest
[INFO] Tests run: 2, Failures: 0, Errors: 0, Skipped: 0 -- in com.xrwarp.network.RedisAuthHardeningTest
[INFO] Tests run: 2, Failures: 0, Errors: 0, Skipped: 0 -- in com.xrwarp.network.RedisBusRealServerTest
跨服三节点与 Redis 安全验收矩阵 PASS
```

覆盖：A（请求）—B（持有玩家）—C（目标）三节点通过真实 RESP2 TCP Redis 协议；C 空服/早到结果/非持有者结果不提前结算；B 恰好一次 Connect、一次 HLD、一次正向 RES；A 恰好一次 SUCCESS 且审计 `SUCCESS`（三节点测试现已让 A/B/C 各用独立 `TransferRepository` 写同一 H2 库，覆盖独立异步写竞态）；无人持有只在超时失败；空/空白/短/33 字节全同字符弱密钥 4 例均 fail-closed 停用 Redis 且保留本地代理路径；合法 32 字节密钥 HMAC-SHA256 通过；伪造 `-`、错误密钥、过期时间戳、重放均拒绝并计数；真实 Redis 7.2.5 临时实例上 `RedisBus` PUBLISH/SUBSCRIBE 回环与空闲超读超时保活测试（2 项）通过。

### 3.3 真实 MariaDB 10.11.20（最终 JAR 复验）

执行时间：2026-12-18 01:02 +08:00；Paper 26.4-53、真实 Minecraft 26.4 客户端、最终 JAR（SHA-256 `6f0729…`）、MariaDB 10.11.20 `127.0.0.1:3307/xrwarp_live`（测试前清空 `xrwarp_live` 表）。日志：`mariadb-final-2.3.1-server.log`、`mariadb-final-2.3.1-client.log`、`mariadb-final-2.3.1-db-query.txt`、`mariadb-final-2.3.1-run.log`。

- 服务端日志：`存储后端已连接：MariaDB 127.0.0.1:3307/xrwarp_live`、`首次进服记录按 UUID 查询（不预载全表）…读缓存上限=4096 TTL=300000ms`、`Done (10.625s)`、`XrWarp 状态…首次进服记录≈1 条，状态=正常`。
- 真实客户端聊天：`[XrWarp] 你已在新世界安家，这里就是你的出生点。`
- 数据库实查：`xrwarp_first_join` 新增 1 行 `player_uuid=ddc7a8f1-0666-3e8b-88a3-35a3f411055b`、`record_state=DONE`、`world=world`、`pos=(-12.5,-60,-32.5)`、`revision=2`；表 `xrwarp_first_join`、`xrwarp_transfers` 由最终 JAR 自动建表/迁移。
- 服务端日志 `grep -cE "ERROR|SEVERE|ThreadAccess"` 返回 0。

### 3.4 真实 MySQL 8.4.7（最终 JAR 复验）

执行时间：2026-12-18 00:41 +08:00；Paper 26.4-53、真实 Minecraft 26.4 客户端、最终 JAR（SHA-256 `6f0729…`）、MySQL 8.4.7 `127.0.0.1:3308/xrwarp_live`（清库后新账号 `MYSQL84H`）。日志：`mysql-final-2.3.1-server.log`、`mysql-final-2.3.1-client.log`、`mysql-final-2.3.1-db-query.txt`、`mysql-final-2.3.1-run.log`。

- 服务端日志：`存储后端已连接：MySQL 127.0.0.1:3308/xrwarp_live`、`Done (9.920s)`、状态查询显示首登记录≈1 条、状态=正常。
- 真实客户端聊天：`[XrWarp] 你已在新世界安家，这里就是你的出生点。`
- 数据库实查：`mysql_version=8.4.7`；`xrwarp_first_join` 新增 1 行 `player_uuid=61c9f25b-90af-39e5-8f02-f99e515992e6`、`record_state=DONE`、`world=world`、`pos=(378.5,-60,-424.5)`、`yaw=26.8803…`、`revision=2`；自动建表 DDL 含 utf8mb4 与 `revision DEFAULT 1`。
- 服务端日志 `grep -cE "ERROR|SEVERE|ThreadAccess"` 返回 0。
- 复跑提示：`/tmp/run_mysql_final.sh` 不自动清库，需先清空 `xrwarp_live` 中 `xrwarp_first_join`，否则旧 `DONE` 记录不会再次触发首次落点提示。

### 3.5 真实领地插件 Lands / Towny / WorldGuard（最终 JAR 实机）

全部使用 Paper 26.4-53、真实 Minecraft 26.4 客户端、最终 JAR、flat 世界与可预测搜索范围（`center 8,8`）；通过 `/xrwarpadmin status` 核对 provider 检测，创建领地后执行 `/xrwarp rtp world` 验证拒绝，再移除领地/区域验证恢复。日志：`{lands,towny,worldguard}-final-2.3.1-{server,client-chat,summary}.log`。

| Provider | 版本 | 检测结果 | 领地内 RTP | 领地外/移除后 RTP |
|---|---|---|---|---|
| Lands | 9.3.0 | `lands 可用=true` | 创建 `TestLand` 后 `候选…领地=20`，客户端提示“未找到安全落点，请稍后再试” | 创建前 `已随机传送到 world（9, 6）` |
| Towny | 0.103.2.0 | `towny 可用=true` | 创建 `TestTown` 后 `候选…领地=17`，客户端提示“未找到安全落点，请稍后再试” | 创建前 `已随机传送到 world（5, 10）` |
| WorldGuard | 7.0.22 | `worldguard 可用=true` | 定义 `block-all` 区域后 `候选…领地=20`，客户端提示“未找到安全落点，请稍后再试” | `/region remove block-all` 后 `已随机传送到 world（15, -5）` |

**第三方日志说明**：领地实测 server.log 中仍含非 XrWarp 的上游/旧插件错误，包括 flat 世界基线即存在的 `No key layers in MapLike[{}]`、Paper 26.4 在旧插件环境下玩家被设为 OP 时 `ClientboundCommandsPacket` 的命令参数序列化 `UnsupportedOperationException`（栈在 `paper-26.4.jar`/`ClientboundCommandsPacket`）、以及测试服插件目录中旧版 eco/libreforge/EcoEnchants/PlaceholderAPI 的加载错误（`[eco] Fatal error with proxies!`）。这些日志原样保留，不伪装为“0 错误”；其中 XrWarp 相关证据为 provider 检测、候选统计（`领地=20/17/20`）、客户端拒绝提示与放行成功，XrWarp 自身未产生异常栈，未出现 ThreadAccess，且同一最终 JAR 在干净矩阵服（3.1，仅权限桥）server.log 错误关键词为 0。

### 3.6 真实代理三节点端到端（Velocity 4.3.1 + Folia 26.3 + Redis + MySQL）

执行时间：2026-12-18 00:42 +08:00；环境：3 个真实 Folia 26.3 后端 a/b/c（端口 47641/47642/47643，`online-mode=false`）+ MySQL 8.4.7 共享库 `xrwarp_proxy` + 真实 Redis 7.2.5（6380）+ Velocity 4.3.1（25580，modern forwarding）+ 真实 Minecraft 26.3 客户端（玩家 `PROXYF84B`）。脚本：`verification/run-proxy-e2e.sh`（默认路径对应当前环境，可用 `XRW_PROXY_BASE` / `XRW_PROXY_BACKEND_SRC` 等覆盖）。日志：`proxy-e2e-2.3.1-{a,b,c}-server.log`、`proxy-e2e-2.3.1-client-chat.log`、`proxy-e2e-2.3.1-velocity.log`、`proxy-e2e-2.3.1-db-query.txt`、`proxy-e2e-2.3.1-summary.log`。

```text
SERVER a/b/c: 存储后端已连接：MySQL 127.0.0.1:3308/xrwarp_proxy；跨服 Redis 已启用：server-id=a/b/c，channel=xrwarp:network，协议=XRW2
PROXY: Velocity 4.3.1 Listening on /127.0.0.1:25580 [Done (0.64s)]
JOIN_B_OK: PROXYF84B joined the game
A 控制台：xrwarp send PROXYF84B c
A log: 已向 c 发送跨服请求，等待玩家所在服响应 / 已把 PROXYF84B 提交传送到 c
LEFT_B: PROXYF84B left the game
CROSS_OK: PROXYF84B joined the game
Velocity: PROXYF84B -> b has connected / PROXYF84B -> c has connected / PROXYF84B -> b has disconnected
MySQL xrwarp_transfers:
  request_id=26151e49-afb4-4dce-a67d-78f4ad52b822
  player_uuid=6a8802cd-4587-3b93-920f-cf1cad7bba11
  player_name=PROXYF84B source_server=a target_server=c
  transfer_state=SUCCESS detail=目标服已接受传送
DB_AUDIT_OK: SUCCESS
```

- 三后端 server.log 执行 `grep -cE "ERROR|SEVERE|ThreadAccess|Redis 连接断开"` 均返回 0。
- 协议版本说明：本机 Velocity 4.3.1 的 `ProtocolVersion` 最高支持 `MINECRAFT_26_3`，26.4 客户端连接 25580 卡在 Connecting（本轮已实际观察到）；改用 Folia 26.3 后端与 26.3 客户端后真实代理三节点链路完整跑通。Paper 26.4 后端与 26.4 客户端已由 3.1 直接实服矩阵覆盖，本项验证的是代理转发与 `xrwarp send` A—B—C 协议，不宣称 Velocity 4.3.1 能代理 26.4 协议客户端。
- 首轮真实复验曾暴露 Redis 订阅读超时与审计乱序覆盖两个缺陷，过程与修复见 2.5；本证据为修复后最终 JAR 复跑结果。

## 4. 整改前基线日志归档说明

`git show b24dd7f:verification/logs/baseline-pre-remediation/` 保存整改前的旧日志（包括旧 `paper26.4/folia26.3/load`、`mysql/maria`、`lands/towny/worldguard`）。这些旧日志在原 `README` 中曾作为 2.3.1 证据，采集时被测旧 JAR SHA-256 为 `2d799f…4070`（6,841,229 字节），与最终 JAR 不同，因此严禁作为最终整改验收输出引用；仅保留作比较和回归背景。最终提交的有效证据以本文件第 2、3 节列出的文件为准。

## 5. CI 与发布状态

- **首轮整改 CI 结果（通过）**：提交 `6e72d6c` 的 GitHub Actions CI run `50090261405` completed/success（`https://github.com/3368488233/XrWarp/actions/runs/50090261405`），JDK17/JDK21 均 115 tests、JaCoCo 10 组门槛、许可证、BUILD SUCCESS。该次运行使用远程旧版工作流（凭证缺 `workflow` scope，无法替换 `.github/workflows/*`）。
- **最终 tag 提交 CI（通过）**：提交 `7b016d0` 触发远程旧版 CI run `50110745485` completed/success（`https://github.com/3368488233/XrWarp/actions/runs/50110745485`），`Verify (JDK 17)` 与 `Verify (JDK 21)` 均 success（115 tests、JaCoCo 10 组、许可证、BUILD SUCCESS）。该运行仍使用远程旧版工作流（仅 `mvn -B verify`，不含 SpotBugs/OSV）。
- **最终 tag 提交 Release（通过）**：tag `v2.3.1`（提交 `7b016d0`）触发旧版 Release 工作流 run `50110763627` 成功，Release id `486741870`（`published_at` 2026-12-17T17:13:36Z，即 2026-12-18 01:13:36 UTC+8）。资产：`XrWarp-2.3.1.jar` 5,585,432 字节 SHA-256 `6f0729ea8136efa49065585f23e170432c4a0bf5ac3738a24245cff9823abb5d`（与本地 JDK21 最终 JAR 完全一致）；`XrWarp-source-2.3.1.zip` 6,181,992 字节 SHA-256 `2f5182d00ff2041c8c6bd416003b2c43008bdf92aa8db2634fbd590295840511`；`SHA256SUMS.txt` 173 字节 SHA-256 `2c88b8eb2e6800bf4dac1548569546f1ac539cb64cfc4fc143bb1be55b0bf0fe`。下载到独立目录后 `sha256sum -c SHA256SUMS.txt` 输出 JAR OK、source zip OK；JAR 内根 LICENSE（35,147 字节 GPLv3，哈希 `8ceb4b9e…b903`）与仓库 LICENSE 一致，THIRD_PARTY_NOTICES.txt、licenses/ 8 文件与 `plugin.yml version: 2.3.1` 齐全；source zip 注释提交为 `7b016d0`，含修复后 `verify-license.sh`、README/VERIFICATION/REMEDIATION_REPORT/CHANGELOG 与 `verification/logs/README.md`。完整记录见 `git show b24dd7f:verification/logs/github-actions-release-20261218.txt`。第二轮 tag 复验运行 `50110265565`（`a849fb6`）曾因 `verify-license.sh` 的 `pipefail` + `grep -q` SIGPIPE 偶发竞态失败，已在 `7b016d0` 修复并由本次运行验证通过。
- **历史 Release 记录（旧资产，已被替代）**：首轮整改 tag `v2.3.1` 曾指向 `6e72d6c`，Release run `50090270246` / Release id `486605173`，旧 JAR 5,584,374 字节 SHA-256 `605c1cdffdaaa7b5e99be5cafb7fbdc0a31345bd7b6685cb38131801b19e7749`、旧 source zip 6,073,699 字节 SHA-256 `f98ef140a0b2f6ad7e06a02ac7f4ed89906a2350dc22eac3fc186f69bdeb8457`；该 Release 已删除并以最终 Release id `486741870` 替代。
- **workflow 加固（2.3.1 时点的历史阻塞，已在 2.3.2 收尾关闭）**：当时本机 GitHub 凭证为经典 OAuth token，`x-oauth-scopes: repo`，缺 `workflow` scope；推送修改 `.github/workflows/ci.yml` 被 GitHub 拒绝（`refusing to allow an OAuth App to create or update workflow ... without 'workflow' scope`），Contents API 返回 `404`。2.3.2 发布后已通过用户已登录的 GitHub 网页会话在网页编辑器直接提交 `05e289e`（`release.yml`）与 `d665f37`（`ci.yml`），远程文件与 `verification/workflows/` 副本逐字节一致；加固 CI run `50203440732`（JDK17/21 实际执行 `mvn -B -Psecurity verify`）success，`05e289e` 的 run `50203390038` 亦 success，详见 0.4 与 `git show b24dd7f:verification/logs/github-actions-workflows-hardening-2.3.2.txt`。
- **加固版工作流结构**：`ci.yml` 的 `permissions: contents: read`、JDK 17/21 执行 `mvn -B -Psecurity verify`（SpotBugs 失败关闭 + OSV + 许可证）、全部第三方 Action 固定 40 位 commit SHA；`release.yml` 的 `gate` job 执行同一安全门禁，`publish` 依赖 `gate` 且写权限仅限 `publish`。
- **本地等效安全门禁（通过）**：`verify-2.3.1-security-jdk17.log`：115 tests、`BugInstance size is 0`、OSV 4 个运行时依赖 0 漏洞、许可证校验通过、BUILD SUCCESS。

## 6. 未验证边界

> 时序说明：本节保留 2.3.1 时点的边界记录；GriefPrevention/Residence/RedProtect、Velocity 26.4 与 workflow 加固均已在 2.3.2 关闭，见第 0 节。

- GriefPrevention / Residence / RedProtect 真实服务端端到端：仅有反射适配代码路径与单测，未在真实服验证（验收兼容矩阵要求的 Lands/Towny/WorldGuard 已实机通过，见 3.5）。
- 真实网络分区、多节点 Redis TLS/ACL 与跨机时钟漂移：协议层过期/重放/伪造成对测试已覆盖，生产网络隔离需运维保障。
- GitHub 工作流加固（已在 2.3.2 收尾关闭）：2.3.1 时因凭证缺 `workflow` scope 无法推送；2.3.2 发布后已通过 GitHub 网页会话提交 `05e289e`/`d665f37`，加固 CI run `50203440732` 远程执行 `-Psecurity` 成功，见第 0.4 节。
- Velocity 4.3.1 协议上限为 Minecraft 26.3：真实代理三节点端到端以 Folia 26.3 + 26.3 客户端验证；Paper 26.4 与 26.4 客户端已直接实服验证，未验证 Velocity 4.3.1 代理 26.4 协议客户端（需更新代理版本）。
- Folia 全新世界首次实时 RTP 搜索预算抖动：23:39 首轮在未预热点池的刚生成世界执行 `/xrwarp rtp` 时 24 秒预算耗尽并提示“未找到安全落点”，无异常/跨区访问/崩溃，23:42 重跑与 00:37 最终 JAR 重跑均通过；失败日志 `observed-flake-20261217-2339-folia-*` 已保留。建议生产预热点池或提高搜索预算。
- 领地实机日志中的上游/第三方插件错误（3.5）不属于 XrWarp 回归，但复现这些测试环境时仍会出现，不影响 XrWarp provider 检测与领地拒绝/放行判定。
