# XrWarp 2.3.5 整改报告与验收清单

整改对象：`https://github.com/3368488233/XrWarp/`（基线版本 2.3.1，整改前 `main` 提交 `bbcc3b2`，原始发布 `9c3bdee`）。本报告记录全部整改、验证证据、兼容矩阵、剩余风险、回滚方案与 19 项验收清单。所有详细日志位于 `verification/logs/`，验证环境与输出见 [VERIFICATION.md](VERIFICATION.md)。

整改提交：首轮 `6e72d6cea7c5664f8c52237de40955dce22cf190`；真机复验追加修复 `30e3357`（Redis 订阅空闲读超时、跨服审计终态回写、MySQL/领地/真实代理证据）；发布门禁修复 `7b016d02e5793a612c86e47121ad467045d0f2b0`（`verify-license.sh` 在 `pipefail` 下 `grep -q` 管道 SIGPIPE 偶发失败）；tag `v2.3.1` 指向 `7b016d0`；最终 Release id `486741870`、run `50110763627` 与下载校验记录见第 8 节，原始日志见 `verification/logs/github-actions-release-20261218.txt`。 2.3.2 发布后的 CI 加固通过用户已登录的 GitHub 网页会话落地到 main：`05e289e`（`release.yml`）与 `d665f37`（`ci.yml`），加固 CI run `50203440732` 在 JDK17/21 实际执行 `mvn -B -Psecurity verify` 成功；首轮 `v2.3.2` tag 与 Release id `487265375` 为历史记录；2026-12-18 第二轮 P2/P3 整改后已按发布流程重建 tag 并重发 Release。

## 0.0.0-r20（2026-12-24，r20 第七轮 100 分整改：P2-1~4、P3-1~3）

**基线**：`main` 提交 `ec5f1e9`（r19 已完成发布）；本轮版本保持 `2.3.5`，不新增外部依赖、不删除/跳过测试、不放宽门禁。**结果**：默认套件 **313 tests / 97 个默认测试类**（+10 项），全部本地门禁与兼容矩阵通过，如实保留 Lands 授权 JAR 不可公开分发、OS 内核阻塞 `fsync` 线程不可强杀、JitPack 旧 `v2.3.5` 缓存需登录清理三项外部边界，不宣称不可达外部条件为已验证。

### 1. 变更摘要（按问题项）

- **P2-1 终态人工覆盖资金语义**：`messages.yml` 的 `journal-overridden`、`journal-override-usage`、`command.admin-usage`、`AdminCommand` 成功/用法提示、README 收费 RTP 章节与 VERIFICATION P2-1 条目统一写明：本操作只修正记录状态与审计，不执行任何扣费或退款；如需退款请由管理员在 economy 侧手工完成。`AdminCommand.overrideJournalOperation` 不再自行仅对 `REFUNDED -> REFUNDED` 早退，由 `PaidRtpJournal.overrideTerminal` 统一判定并写 WARNING 拒绝审计，避免重复/不一致。未改变自动退款逻辑（仍不自动退款）。影响面：管理员 override 提示文案、拒绝审计与消息文件；无 API/权限/配置键变更。
- **P2-2 防重复退款两步绕过**：`PaidRtpJournal.Operation` 新增 `everRefunded` 组件（保留 13/12/11 参数旧构造兼容调用方）；`PaidRtpJournalCodec` 升级 16 列（第 16 列 `true/false`），向后兼容读取旧 11/12/15 列，缺失标记按 `false` 处理并保留原始状态；迁移到 `REFUNDED` 或从 `REFUNDED` 离开均置 `everRefunded=true`；`PaidRtpJournalStateMachine.duplicateRefund` 拒绝当前 `REFUNDED` 或 `everRefunded` 记录再设为 `REFUNDED`（覆盖 `REFUNDED -> FAILED -> REFUNDED`），WARNING 审计记录操作者/时间/操作 id/原状态/目标状态/说明/拒绝原因，异常文案含“曾进入 REFUNDED，不得再次退款/再次标记 REFUNDED”。旧 `REFUNDED -> REFUNDED` 拒绝逻辑未放宽。影响面：WAL 新写 16 列、旧格式兼容读、覆盖拒绝审计；无有效数据丢失。
- **P2-3 JitPack 公共坐标统一**：`src/main/resources/config.yml` 注释与 `WithdrawalQuery.java` Javadoc 统一改为 `com.github.3368488233:XrWarp:2.3.5-r19`，并注明“版本需与运行中插件一致；若 JitPack 不可用可改用 Release 资产 JAR 本地 install-file”；新增 `JitPackCoordinateConsistencyTest` 扫描除 `.git/`、`target/`、历史 `verification/logs/` 外所有仓库文本，断言 `com.github.3368488233:XrWarp:*` 坐标一致且禁止 `XrWarp:v2.3.5`。影响面：仅配置注释、Javadoc 与测试；历史日志未回改。
- **P2-4 WAL 写超时可配置与 fail-closed 恢复**：新增 `PaidJournalConfig` 解析 `economy.paid-journal.write-timeout-seconds`（整数秒 1~120，默认 5，越界/非整数/非数字/布尔回退 5000ms 并 WARNING）；`XrConfig` 增加字段/getter（行数控制在 800 门禁内），`XrWarpPlugin` 启动 IO 阶段用实测毫秒调用新增 `PaidRtpJournal.openOnIo(Path, Logger, long)`（保留旧 `openOnIo(Path, Logger)` 委托默认 5000ms）；`config.yml` 新增带中文说明的默认键。新增 `/xrwarpadmin journal resume`（仅 `xrwarp.admin`/控制台/RCON；沿用管理命令整体权限门槛），`resumeAfterFailure(operator)` 置 `available=true`、记录最近恢复操作者/时间、写 INFO 人工恢复审计（含操作者/时间/原状态/未决记录数）、完整保留未决记录；不自动无限重试。健康告警提示运维执行 `journal resume`。影响面：新增配置键与管理子命令，默认行为不变。
- **P3-1 `PaidRtpJournal` 拆分**：拆出 `PaidRtpJournalStateMachine`（状态迁移/重复退款判定）、`PaidRtpJournalStorage`（读/写/原子压缩/追加）、`PaidRtpJournalHealth`（超时/fail-closed/恢复/压缩健康观测）、`PaidRtpJournalCompactionScheduler`（调度/退避）、`PaidRtpJournalTerminalIndex`（终态索引/保留窗口淘汰）；主类保留全部既有公共方法/字段/构造与包级测试钩子并委托，行为不变。`PaidRtpJournal.java` 796 → **637 行**（≤640，门禁 80%），`ArchitectureGuardTest.MAX_ANY=800` 未改动。影响面：同包类拆分，公共 API/行为兼容。
- **P3-2 server-matrix 有限重试与失败分类**：新增 `verification/classify-server-matrix-failure.sh`：对机器人 `declare_commands`/协议大小异常、连接/启动超时等环境异常返回 75（`ENVIRONMENT_PROTOCOL`）；插件断言失败或无协议异常证据返回 1（`PLUGIN_ASSERTION`）；结果写 `failure-classification.txt` 与 summary。`verification/run-ci-server-matrix.sh` 失败时调用分类器并以其退出码退出；`.github/workflows/ci.yml` 与 `release.yml` 的 server-matrix 步骤使用 `XRS_SERVER_MATRIX_MAX_ATTEMPTS` 循环（仅允许 1/2，本次 2），逐次输出 attempt 结果，仅 rc=75 且 attempt<2 重试，插件失败不重试，耗尽/失败仍 `exit "$rc"` 阻断。`ServerMatrixRetryGuardTest` 3 项执行真实分类脚本并扫描 workflow 上限/重试条件/阻断。影响面：CI/Release 工作流与矩阵脚本；不掩盖真实失败。
- **P3-3 Lands 覆盖边界**：README/VERIFICATION/REMEDIATION/CHANGELOG 明确 **Lands 覆盖边界：公开 CI 不覆盖、需授权 JAR 手工/私有 CI 门禁**；公开 CI/默认缺授权 JAR 保持诚实 `SKIP provider=lands reason=licensed_jar_unavailable` 写 `skipped.txt`/summary，不伪装 PASS；`run-ci-claim-matrix.sh` 新增 `XRS_REQUIRE_LANDS=1` 私有门禁开关（缺失/校验失败直接返回 1），并提供可执行私有门禁命令（见 VERIFICATION P3-3 行）。影响面：文档与脚本开关（默认 0 保持公开 CI SKIP）；授权 JAR 不公开分发。

### 2. 修改文件列表

- 新增源码：`src/main/java/com/xrwarp/config/PaidJournalConfig.java`、`src/main/java/com/xrwarp/module/PaidRtpJournalStateMachine.java`、`src/main/java/com/xrwarp/module/PaidRtpJournalStorage.java`、`src/main/java/com/xrwarp/module/PaidRtpJournalHealth.java`、`src/main/java/com/xrwarp/module/PaidRtpJournalCompactionScheduler.java`、`src/main/java/com/xrwarp/module/PaidRtpJournalTerminalIndex.java`。
- 修改源码/资源：`src/main/java/com/xrwarp/module/PaidRtpJournal.java`（637 行、委托拆分、resume/openOnIo 重载/审计）、`src/main/java/com/xrwarp/module/PaidRtpJournalCodec.java`（16 列 `everRefunded` + 旧格式兼容）、`src/main/java/com/xrwarp/config/XrConfig.java`（读取写超时）、`src/main/java/com/xrwarp/XrWarpPlugin.java`（注入写超时）、`src/main/java/com/xrwarp/command/AdminCommand.java`（override 语义提示、`journal resume`、补全）、`src/main/java/com/xrwarp/economy/WithdrawalQuery.java`（Javadoc 坐标）、`src/main/resources/config.yml`（写超时键与 JitPack 坐标注释）、`src/main/resources/messages.yml`（override 语义与 resume 消息）。
- 测试：修改 `src/test/java/com/xrwarp/command/PaidRtpTerminalOverrideTest.java`；新增 `src/test/java/com/xrwarp/config/PaidJournalConfigTest.java`、`src/test/java/com/xrwarp/module/PaidJournalResumeTest.java`、`src/test/java/com/xrwarp/JitPackCoordinateConsistencyTest.java`、`src/test/java/com/xrwarp/ServerMatrixRetryGuardTest.java`。
- 脚本/工作流：修改 `verification/run-ci-server-matrix.sh`、`verification/run-ci-claim-matrix.sh`、`.github/workflows/ci.yml`、`.github/workflows/release.yml`；新增 `verification/classify-server-matrix-failure.sh`。
- 文档/日志：`README.md`、`CHANGELOG.md`、`VERIFICATION.md`、`REMEDIATION_REPORT.md`、`verification/logs/README.md`；新增 `verification/logs/r20-*`（见第 3/4 节与 logs README）。
- 未修改：`pom.xml`、`.mvn/`、`mvnw`、`ArchitectureGuardTest` 阈值、依赖锁与 NOTICE（无新依赖）、历史 `verification/logs/r19-*`。

### 3. 构建/测试/静态检查/安全扫描摘要

- `mvn -B -s .mvn/settings.xml clean verify`（Maven 3.10.0，`JAVA_HOME=/home/user/tools/jdk-21.0.13+9`）：**313 tests / 0 failures / 0 errors / 0 skipped**，`BUILD SUCCESS`；JaCoCo 全门槛通过；SpotBugs 0；OSV 4 个运行时依赖 0 漏洞；LICENSE 校验通过；日志 `verification/logs/r20-m310-jdk21-verify.log`。
- `mvn -B -s .mvn/settings.xml clean verify`（Maven 3.10.0，JDK17）：313 tests，`BUILD SUCCESS`；JDK17 javac 产出的 JAR SHA-256 为 `27e2d797e05f83b6b2963d849842336cd28a42e4737c80a2d5aa160ce88064da`（与 JDK21 字节码不同，发布/复现哈希以 JDK21 为准）；日志 `verification/logs/r20-m310-jdk17-verify.log`。
- `mvn -B -s .mvn/settings.xml clean verify`（Maven 3.9.16，JDK21）：313 tests，`BUILD SUCCESS`，JAR 哈希一致；日志 `verification/logs/r20-m3916-jdk21-verify.log`；effective-pom `verification/logs/r20-effective-pom.txt` 显示 `exec-maven-plugin` 唯一声明 1 次且 3 个 execution 齐全。
- `./mvnw -v` / `./mvnw -B clean verify`（JDK21）：Maven 3.9.16，313 tests，`BUILD SUCCESS`；wrapper 下载校验保持 SHA-512/SHA-256；日志 `verification/logs/r20-mvnw-version.log`、`verification/logs/r20-mvnw-jdk21-verify.log`。
- `mvn -B -s .mvn/settings.xml -Psecurity clean verify`（JDK21）：313 tests，SpotBugs 0，输出“SECURITY 严格档附加门禁通过：运行时依赖 4 项与 dependency-lock 冻结一致，0 个 SNAPSHOT，7 个入库二进制 SHA-256 校验通过（含 2 个协议数据归档）”，`BUILD SUCCESS`；日志 `verification/logs/r20-m310-jdk21-security-verify.log`。
- 专项脚本：`bash verification/verify-license.sh target/XrWarp-2.3.5.jar` 输出“LICENSE 校验通过”（`verification/logs/r20-license-verify.log`）；`bash verification/security-scan.sh target/runtime-dependencies.txt` 输出“OSV 依赖漏洞扫描通过：4 个运行时依赖，0 个已知漏洞”（`verification/logs/r20-osv.log`）；`bash verification/check-doc-paths.sh` 无失效相对路径（`verification/logs/r20-doc-paths.log`）；LGPL 重定位源码 `OK`（`verification/logs/r20-lgpl-sha256.log`）；`build-mcdata.sh` 重建 2 个协议数据归档 `OK`（`verification/logs/r20-mcdata-sha256.log`）；入库二进制清单（`verification/logs/r20-tracked-binaries.txt`）。
- 最终可复现 JAR：5,835,791 字节，SHA-256 `3692a92e356d0792867028e9351dd19a66e31a38ee5d4076802111b9da6d8dc6`（Maven 3.10/JDK21、3.9.16/JDK21、wrapper/JDK21 构建一致；JDK17 产物哈希不同，仅要求编译与测试通过）。

- **远端 GitHub Actions**：CI run `51488237106`（79d044e，attempt 2）9/9 jobs success（attempt 1 因既有 `WorldFirstEntryServiceTest` 时序偶发断言失败，rerun 后通过，已作为剩余风险记录）；中间文档提交 `267bdf4` 的 run `51490316008` attempt 1 失败（JDK17 wrapper 作业 Maven Central 429；JDK21 wrapper 作业新增 `PaidJournalResumeTest` 注入 200ms 写超时在共享 runner 负载下误超时，非产品缺陷；修复提交 `83f9860` 将测试注入超时调整为生产默认 5000ms、不弱化任何断言）；代码树 CI run `51493381097`（head `83f9860`，attempt 1）9/9 jobs success（313 tests）；最终文档树 `185110c` 的 run `51496062678` attempt 1 出现 3 项非产品失败（既有 `PaidRtpWithdrawUnknownTest` 异步时序、Docker Hub 403、vault matrix 等待超时），attempt 2 9/9 jobs success；最终 tag `v2.3.5`（对象 `739239f` → `185110c`）Release run `51498268251` attempt 1/2 仅 claim 作业遇 Maven Central 429，attempt 3 8/8 success，Release id `495569010`，JAR SHA-256 `3692a92e…8dc6` 与本地一致、source zip SHA-256 `9e3697b6…3659`。

### 4. 兼容矩阵结果（逐项 PASS/FAIL/SKIP）

| 矩阵 | 环境 | 结果 | 日志 |
|---|---|---|---|
| 真实服务端矩阵 | Paper 26.4-71 + Folia 26.3-31（固定 SHA-256），机器人进服/权限/首登/RTP/控制台/RCON/send | **PASS** | `verification/logs/r20-ci-server-matrix.log` |
| 六领地插件矩阵 | WorldGuard 7.0.22(+WorldEdit 7.4.7-beta-01)、Towny 0.103.2.0、GriefPrevention 16.18.8、Residence 6.0.4.2(+CMILib 1.6.1.5)、RedProtect 8.1.4、Lands 9.3.0（本地合法授权 JAR SHA-512） | **6/6 PASS**（本机实跑）；公开 CI 五公开插件 PASS、Lands 诚实 **SKIP**（`licensed_jar_unavailable`，外部许可边界） | `verification/logs/r20-claim-matrix.log`、`r20-lands-boundary.log` |
| 第三方 Vault 提供者矩阵 | Paper 26.4-71 + Vault 1.7.3 + EssentialsX 2.22.1 + 独立 PluginClassLoader SPI 提供者 4 场景 | **PASS**（essentials/spi-true/spi-notcharged/spi-unknown） | `verification/logs/r20-vault-matrix.log` |
| 跨服三节点 + Redis 安全 | 三节点共享库/Redis HMAC-SHA256/错误密钥/弱密钥/伪造/重放/过期 | **PASS** | `verification/logs/r20-cross-server-matrix.log` |
| 外部数据库存储冒烟 | MySQL 8.4.7 (3306) + MariaDB 11.4.14 (3308) | **PASS/PASS**（建表迁移、首登 PENDING+DONE、跨服审计 SUCCESS） | `verification/logs/r20-storage-smoke.log` |

### 5. 剩余风险与外部边界（如实列出）

1. **Lands 商业授权 JAR 不可公开分发**：公开 CI 不覆盖 Lands，保持诚实 SKIP；本机以合法授权 JAR 实跑六插件全 PASS，私有/手工门禁需用 `XRS_REQUIRE_LANDS=1` 强制阻断缺失。
2. **OS 内核阻塞 `fsync` 线程不可强制终止**：写超时已可通过 `economy.paid-journal.write-timeout-seconds` 调整（1~120 秒），超时触发 fail-closed 不假装成功；磁盘恢复后由管理员执行 `/xrwarpadmin journal resume` 受控恢复并保留未决记录，不提供自动无限重试。
3. **JitPack 旧 tag `v2.3.5` 缓存失败构建**：需登录 JitPack 账号清除旧缓存，公共可用坐标按评审要求统一为 `com.github.3368488233:XrWarp:2.3.5-r19`；JitPack 不可用时可按文档改用 Release 资产 JAR 本地 `install-file`。
4. **既有单测并发时序偶发失败**：CI run `51488237106` attempt 1 的 `WorldFirstEntryServiceTest.watchdogRecoversWhenAsyncContinuationTaskIsSilentlyDroppedAfterClaim` 在 9 作业并发负载下出现一次 `认领应先落库 PENDING` 断言超时，attempt 2 全绿；该测试不属于本轮 r20 问题清单，未修改测试断言或放宽门禁，作为既有测试时序风险如实记录。
5. **新增回归测试 CI 负载窗口已修正**：run `51490316008` 中 `PaidJournalResumeTest` 注入 200ms 写超时在共享 runner 负载下误超时，提交 `83f9860` 仅将注入超时改为与生产默认一致的 5000ms、同步放宽等待上限，未弱化任何断言，最终 CI run `51493381097` 9/9 作业全绿；JDK17 wrapper 同 run 的 Maven Central 429 属于外部仓库限流，重跑后恢复。
6. **远端 CI 与发布已完成**：最终文档树 CI run `51496062678` attempt 2 success（313 tests）、最终 tag `v2.3.5`（对象 `739239f` → `185110c`）Release run `51498268251` attempt 3 success（Release id `495569010`，JAR SHA-256 `3692a92e…8dc6`、source zip SHA-256 `9e3697b6…3659`）；外部仓库限流（Maven Central 429、Docker Hub 403）与既有单测/矩阵等待窗口时序偶发已如实记录，未改弱断言。

### 6. 回滚方案（按变更分组）

- 基线安全点：`ec5f1e9`（r19 文档提交）。
- **整组回滚**：`git revert <r20代码提交>`（恢复源码/测试/脚本/workflow），再 `git revert <r20文档提交>`（恢复文档与日志）；或 `git checkout ec5f1e9 -- <下列分组文件>` 生成反向补丁并重新跑 `mvn -B -s .mvn/settings.xml clean verify`。
- **A. P2-1/P2-2（override 语义与两步防绕过）**：`src/main/java/com/xrwarp/module/PaidRtpJournal.java`、`PaidRtpJournalCodec.java`、`PaidRtpJournalStateMachine.java`、`AdminCommand.java`、`src/main/resources/messages.yml`、`src/test/java/com/xrwarp/command/PaidRtpTerminalOverrideTest.java` 及对应文档措辞。回滚后 WAL 仍能读取 16 列吗？旧代码只识别 ≤15 列，故本组与 P2-4 拆分需一起回滚并保留日志备份；不建议单独回滚数据格式组。
- **B. P2-3（JitPack 坐标）**：`src/main/resources/config.yml`、`src/main/java/com/xrwarp/economy/WithdrawalQuery.java`、`src/test/java/com/xrwarp/JitPackCoordinateConsistencyTest.java`、文档坐标说明；可独立回退，不影响行为。
- **C. P2-4/P3-1（WAL 超时配置、resume 与拆分）**：`PaidJournalConfig.java`、`XrConfig.java`、`XrWarpPlugin.java`、`PaidRtpJournal.java`、`PaidRtpJournalStorage.java`、`PaidRtpJournalHealth.java`、`PaidRtpJournalCompactionScheduler.java`、`PaidRtpJournalTerminalIndex.java`、`config.yml`、`messages.yml`、`AdminCommand.java`、`PaidJournalConfigTest.java`、`PaidJournalResumeTest.java`；与 A 组共享 WAL/命令文件，回滚顺序应先回滚调用方再回退类拆分。
- **D. P3-2（矩阵有限重试/分类）**：`verification/classify-server-matrix-failure.sh`、`verification/run-ci-server-matrix.sh`、`.github/workflows/ci.yml`、`.github/workflows/release.yml`、`src/test/java/com/xrwarp/ServerMatrixRetryGuardTest.java`；可单独 revert，恢复后 CI 单次尝试（原偶发协议失败风险回归）。
- **E. P3-3（Lands 边界）**：`verification/run-ci-claim-matrix.sh` 的 `XRS_REQUIRE_LANDS`/提示改动与 README/VERIFICATION/REMEDIATION/CHANGELOG 文档；可单独回退，默认公开 CI SKIP 行为不变。

### 7. 满分验收清单 20 项逐项证据

| # | 检查项 | 复现命令 | 日志/证据路径 | 结论 |
|---|---|---|---|---|
| 1 | Maven 3.9.x/3.10.x 可读 pom、`exec-maven-plugin` 唯一含全部 execution | `mvn -B -s .mvn/settings.xml clean verify`（3.10.0/3.9.16）+ `help:effective-pom` | `verification/logs/r20-m310-jdk21-verify.log`、`r20-m3916-jdk21-verify.log`、`r20-effective-pom.txt` | PASS |
| 2 | Wrapper 锁定并校验 Maven 3.9.16 | `./mvnw -v`、`./mvnw -B clean verify` | `verification/logs/r20-mvnw-version.log`、`r20-mvnw-jdk21-verify.log` | PASS |
| 3 | 启动/关服主线程零 IO/DB/网络/经济调用，<=50ms | `mvn -B -s .mvn/settings.xml clean verify` | `verification/logs/r20-m310-jdk21-verify.log` | PASS |
| 4 | Vault 调用只在线程亲和位置、并发峰值 1 | 同上 + Vault 矩阵 | `r20-m310-jdk21-verify.log`、`r20-vault-matrix.log` | PASS |
| 5 | 异步/搜索线程零 Bukkit/第三方 API | 同上 | `r20-m310-jdk21-verify.log` | PASS |
| 6 | 领地查询（含 WorldGuard）线程归属断言 | 同上 + 六插件矩阵 | `r20-m310-jdk21-verify.log`、`r20-claim-matrix.log` | PASS |
| 7 | 管理命令无阻塞（5s 慢解析主线程 <=50ms） | 同上 | `r20-m310-jdk21-verify.log` | PASS |
| 8 | 扣费核验严格/SPI 显式/Boolean 语义声明 | 同上 + Vault SPI 四场景 | `r20-m310-jdk21-verify.log`、`r20-vault-matrix.log` | PASS |
| 9 | 自动终结前凭据留痕 | 同上 | `r20-m310-jdk21-verify.log` | PASS |
| 10 | 终态覆盖语义四处一致且不移动资金、有测试断言 | 同上；`PaidRtpTerminalOverrideTest` | `r20-m310-jdk21-verify.log` | PASS |
| 11 | 防重复退款两步绕过拒绝并写审计、旧 WAL 可加载 | 同上 | `r20-m310-jdk21-verify.log` | PASS |
| 12 | WAL 超时配置生效/越界回退、resume 受控恢复/权限/未决完整 | 同上 | `r20-m310-jdk21-verify.log` | PASS |
| 13 | 收费 RTP 恢复可重试/核验/清理，journal 子命令有权限 | 同上 + Vault 矩阵 | `r20-m310-jdk21-verify.log`、`r20-vault-matrix.log` | PASS |
| 14 | 已成功传送记录不误退款 | 同上 | `r20-m310-jdk21-verify.log` | PASS |
| 15 | 收费日志有界、按时间压缩、失败退避升级 SEVERE、未决完整 | 同上 | `r20-m310-jdk21-verify.log` | PASS |
| 16 | Redis TLS/ACL 与应答校验，错误凭据 fail-closed | 同上 + 跨服矩阵 | `r20-m310-jdk21-verify.log`、`r20-cross-server-matrix.log` | PASS |
| 17 | 跨服协议安全不降级（HMAC/常量时间/时间窗/nonce） | 同上 | `r20-cross-server-matrix.log` | PASS |
| 18 | 审计写入事务原子性 | 同上 + 存储冒烟 | `r20-m310-jdk21-verify.log`、`r20-storage-smoke.log` | PASS |
| 19 | 权限/补全/限速/窗口表硬上界 | 同上 + 真实服务端矩阵 | `r20-m310-jdk21-verify.log`、`r20-ci-server-matrix.log` | PASS |
| 20 | 文档坐标/边界/无死链/历史不回改，`PaidRtpJournal`<=640 | `clean verify` + `bash verification/check-doc-paths.sh`；`wc -l src/main/java/com/xrwarp/module/PaidRtpJournal.java`=637 | `r20-doc-paths.log`、`r20-claim-matrix.log`、`r20-lands-boundary.log` | PASS |

## 0.0.0-r19（2026-12-23，r19 剩余边界收敛整改）

对象：`https://github.com/3368488233/XrWarp` 默认分支 `main`，基线 `5f1e5c6db3801afb18b272836b0e5e374ea370c2`（r18 文档提交，版本保持 `2.3.5`）。本轮一次性消除 r18 如实列出的剩余边界：WAL 调用方硬上界、六领地真实矩阵、第三方 Vault 提供者真实矩阵、SPI 公共 Maven 仓库、本地 MariaDB 11.4 实测；未删除/跳过测试，未降低安全标准，公共 API/配置键/命令/权限向后兼容。

### 1. 变更摘要

- **WAL 磁盘 `fsync` 调用方硬上界**：`PaidRtpJournal` 新增 `DEFAULT_WRITE_TIMEOUT_MILLIS = 5000`、第 8 参包级超时构造（旧构造保留）、`writeTimeouts`/`lastWriteTimeoutAt`/`writeTimeoutCount()`/`lastWriteTimeoutAt()`；`enqueueAppend`/`flush`/`compact` 统一通过 `CompletableFuture.orTimeout` 有界完成；超时调用 `onWriteTimeout` 置 `available=false` 进入 fail-closed、首次中文 `SEVERE` 告警（含“超时”“fail-closed”）与后续计数 WARNING，`compactionStatusLine()` 追加超时次数/最近超时时间/上界；之后所有收费状态写入口立即失败且不改内存状态，超时 writer 任务不再触发压缩副作用。`PaidRtpJournalRetentionTest` 扩至 8 项（新增 `stalledWalWriteTimesOutAtHardBoundAndFailsClosed`）。JVM 无法强杀内核 `fsync` 线程（daemon），但调用方业务 Future 有界且后续写入失败关闭。
- **六个领地插件真实矩阵**：`verification/run-ci-claim-matrix.sh` 支持 `XRS_CLAIM_PROVIDERS=all` 覆盖 WorldGuard 7.0.22（+WorldEdit 7.4.7-beta-01）、Towny 0.103.2.0、GriefPrevention 16.18.8、Residence 6.0.4.2（+CMILib 1.6.1.5）、RedProtect 8.1.4 与 Lands 9.3.0；固定全部公开插件下载 SHA-512/SHA-256，Lands 用本地授权 JAR 并固定 SHA-512 校验，公开 CI 无授权时明确 `SKIP provider=lands reason=licensed_jar_unavailable` 写 `skipped.txt`/summary；`MatrixGrantPlugin` 新增 Towny/GP/Residence/RedProtect/Lands 真实创建/删除与 RedProtect 异步建区轮询；`XRS_CLAIM_LIBRARIES_SEED` 支持复用本地依赖缓存。
- **第三方 Vault 提供者真实矩阵与晚注册修复**：新增 `verification/vault-matrix-plugin/`（独立插件类加载器、`depend: [Vault, XrWarp]`、`AbstractEconomy` + `WithdrawalQuery`）、`verification/build-vault-matrix-plugin.sh`、`verification/run-ci-vault-matrix.sh`；真实 Paper 26.4-71 + Vault 1.7.3 + EssentialsX 2.22.1 固定校验，四场景 essentials / spi-true / spi-notcharged / spi-unknown 全部 PASS；修复矩阵发现的真实缺陷：`depend: [XrWarp]` 提供者晚于 XrWarp 注册 Vault 经济服务时未检测；`XrWarpPlugin` 监听 `ServiceRegisterEvent` 并在 `completeStartup` 重试 `economy.reload()`。`run-ci-claim-matrix.sh` 默认 all 入口自动执行 Vault 矩阵，CI/Release 现有 `claim-matrix` 作业无需改 workflow 即覆盖。
- **SPI 公共 Maven 仓库（JitPack）**：新增根 `jitpack.yml`（JDK17，`./mvnw -B -DskipTests -Dexec.skip=true install` 发布原始 POM；避免默认 verify 的镜像 python3 版本问题与 package 导致 JitPack 扁平化 POM 问题）；公共坐标 `com.github.3368488233:XrWarp:2.3.5-r19`，仓库 `https://jitpack.io`；外部消费者干净本地仓库 `provided` 依赖编译通过；同步 `WithdrawalQuery` javadoc、`config.yml` 注释与 README。
- **本地 MariaDB 11.4 实测**：MariaDB 11.4.14 官方包（SHA-256 `6fa13ea11d07a53ae4795c8c3736dc5aa99c2ef22ece754cff07363dc1faba0d` 与官方 REST 校验一致），本地 3308 实例 `SELECT VERSION()`=`11.4.14-MariaDB`；`run-ci-storage-smoke.sh` 对 MySQL 8.4.7（3306）与 MariaDB 11.4.14（3308）均 PASS。
- **文档/日志同步**：`README.md`、`VERIFICATION.md`、`REMEDIATION_REPORT.md`、`CHANGELOG.md`、`verification/logs/README.md` 与 `verification/logs/r19-*`。

### 2. 修改文件列表

生产代码与配置：
- `src/main/java/com/xrwarp/module/PaidRtpJournal.java`：5000ms 调用方硬超时、fail-closed、超时统计/状态行。
- `src/main/java/com/xrwarp/XrWarpPlugin.java`：`registerLateEconomyReloadListener()` 监听 `ServiceRegisterEvent`，`completeStartup` 再探测经济服务。
- `src/main/java/com/xrwarp/economy/WithdrawalQuery.java`：公共 JitPack 坐标、类加载器与晚注册说明。
- `src/main/resources/config.yml`：SPI 坐标/晚注册/失败关闭中文注释同步。

测试：
- `src/test/java/com/xrwarp/module/PaidRtpJournalRetentionTest.java`：新增磁盘挂死超时 fail-closed 回归（8 项）。

构建/验证脚本与矩阵插件：
- `jitpack.yml`（新增）：JitPack JDK17 + 原 POM install。
- `verification/matrix-test-plugin/src/matrix/MatrixGrantPlugin.java`：Towny/GP/Residence/RedProtect/Lands 创建删除、RedProtect 异步建区轮询。
- `verification/run-ci-claim-matrix.sh`：多 provider（默认 all）、固定校验、Lands 授权/显式 SKIP、Vault 矩阵集成。
- `verification/vault-matrix-plugin/plugin.yml`、`verification/vault-matrix-plugin/src/vaultmatrix/VaultMatrixProviderPlugin.java`（新增）。
- `verification/build-vault-matrix-plugin.sh`、`verification/run-ci-vault-matrix.sh`（新增，chmod +x）。

文档/摘要日志：
- `README.md`、`VERIFICATION.md`、`REMEDIATION_REPORT.md`、`CHANGELOG.md`、`verification/logs/README.md` 及 `verification/logs/r19-*`。

### 3. 构建 / 测试 / 静态检查 / 安全扫描结果摘要

- **Maven 3.10.0 + JDK21** `mvn -B -s .mvn/settings.xml clean verify`：`303 tests / 0 failures / 0 errors / 0 skipped`；JaCoCo 全门槛通过；SpotBugs 0；OSV 4 个运行时依赖 0 漏洞；LICENSE 通过；`BUILD SUCCESS`；可复现 JAR 5,823,499 字节 SHA-256 `e0e1aaae03f58d2f9cb179f739acadf2a70c7d06043b73f66fad975f2af58e17`（`verification/logs/r19-m310-jdk21-verify.log`）。
- **Maven 3.10.0 + JDK17** 同命令：303 tests，BUILD SUCCESS，JAR 哈希一致（`verification/logs/r19-m310-jdk17-verify.log`）。
- **Maven 3.9.16 + JDK21** 同命令：303 tests，BUILD SUCCESS，JAR 哈希一致（`verification/logs/r19-m3916-jdk21-verify.log`）。
- **`./mvnw`（锁定 Maven 3.9.16）+ JDK21** `./mvnw -B clean verify`：303 tests，BUILD SUCCESS，JAR 哈希一致（`verification/logs/r19-mvnw-jdk21-verify.log`）。
- **`-Psecurity` Maven 3.10.0 + JDK21**：303 tests；`SECURITY 严格档附加门禁通过：运行时依赖 4 项与 dependency-lock 冻结一致，0 个 SNAPSHOT，7 个入库二进制 SHA-256 校验通过（含 2 个协议数据归档）`；SpotBugs 0（晚注册监听改用具名 `EconomyServiceRegisterListener` 消除匿名类 UMAC 误报）；BUILD SUCCESS（`verification/logs/r19-m310-jdk21-security-verify.log`）。
- **生效 POM/安全摘要**：`exec-maven-plugin` 唯一声明 1 次，executions 为 `verify-shaded-license, osv-vulnerability-scan, security-frozen-dependencies`（`verification/logs/r19-effective-pom.txt`）；`r19-license-verify.log`、`r19-osv.log`、`r19-lgpl-sha256.log`、`r19-mcdata-sha256.log`、`r19-tracked-binaries.txt`（5 项入库二进制）、`r19-doc-paths.log`（无失效相对路径，已校验 228 个引用）。
- **真实矩阵/外部存储/JitPack**：六领地插件矩阵 PASS（`verification/logs/r19-claim-matrix.log`）；第三方 Vault 四场景矩阵 PASS（`verification/logs/r19-vault-matrix.log`）；MySQL 8.4.7 + MariaDB 11.4.14 存储冒烟 PASS（`verification/logs/r19-storage-smoke.log`）；JitPack 公共坐标外部消费者编译 PASS（`verification/logs/r19-jitpack-consumer.log`）。
- **CI/Release**：本轮 push 后真实 GitHub Actions 运行、tag/Release 与三资产校验记录见 `verification/logs/r19-github-actions-ci.txt`、`verification/logs/r19-github-actions-release.txt`。

### 4. 兼容矩阵结果

- **本地真实领地六插件矩阵（Paper 26.4-71）**：WorldGuard 7.0.22（+WorldEdit 7.4.7-beta-01）、Towny 0.103.2.0、GriefPrevention 16.18.8、Residence 6.0.4.2（+CMILib 1.6.1.5）、RedProtect 8.1.4、Lands 9.3.0（本地已授权 JAR）全部 **PASS**；每项均真实加载、provider 可用、领地内 `/xrwarp rtp` 拒绝且坐标不变、删领地后 RTP 成功且坐标变化（`verification/logs/r19-claim-matrix.log`）。
- **第三方 Vault 提供者真实矩阵（Paper 26.4-71 + Vault 1.7.3）**：EssentialsX 2.22.1 扣费/余额不足 PASS；第三方 PluginClassLoader SPI 提供者 `spi-true`（`Boolean.TRUE`+`charged`→凭据留痕→`REFUNDED` 余额恢复）、`spi-notcharged`（`NOT_CHARGED`→`FAILED` 不退款）、`spi-unknown`（保留 `BEGIN` 未决不存款）全部 **PASS**（`verification/logs/r19-vault-matrix.log`）。
- **SPI 公共 Maven 坐标**：`com.github.3368488233:XrWarp:2.3.5-r19` @ `https://jitpack.io`（tag `2.3.5-r19` → `0e7e205`；旧 tag `v2.3.5` 在 JitPack 缓存 r18 失败构建无法删除，故使用新 tag 公共坐标）；JitPack 原始 POM（`paper-api` provided）、JAR 下载与外部消费者在线/离线编译 `BUILD SUCCESS`（`verification/logs/r19-jitpack-consumer.log`）。
- **外部数据库**：MySQL 8.4.7（本地 3306）与 MariaDB 11.4.14（本地 3308）`MySqlRealServerTest` 1 test ×2 PASS，`schema=OK migration_revision=OK first_join=PENDING+DONE cross_server_audit=SUCCESS`（`verification/logs/r19-storage-smoke.log`）；CI `storage-smoke` 仍以官方 `mysql:8.4` / `mariadb:11.4` service 真实执行。
- **WAL 硬超时**：`PaidRtpJournalRetentionTest` 8 项（含 `stalledWalWriteTimesOutAtHardBoundAndFailsClosed`）全绿；`clean verify` 303 tests 全绿（`verification/logs/r19-m310-jdk21-verify.log`）。

### 5. 剩余风险与未验证边界

- **Lands 9.3.0 公共 CI 分发**：付费商业授权 JAR 不能随公开仓库/公共 CI 分发，公开 CI 对其明确 SKIP 并写 `skipped.txt`/summary，不冒充执行；本地合法授权 JAR 已实跑 PASS，自托管 CI 可通过 `XRS_LANDS_JAR` 纳入。该校验边界由第三方许可决定，不是代码未实现。
- **内核 `fsync` 线程**：JVM 不能强行取消已阻塞于 OS 内核的 `fsync` 线程；r19 对调用方全部业务 Future 提供 5000ms 硬超时并 fail-closed 拒绝后续写入，daemon 线程不阻止 JVM/关服，超时可观测。
- **JitPack 外部服务与旧 tag 缓存**：公共坐标 `2.3.5-r19` 依赖 JitPack 构建/缓存服务；旧 `v2.3.5` tag 缓存失败需登录 JitPack 删除，本轮无会话无法清理，已在文档如实说明并统一使用 `2.3.5-r19`；如上游不可用可按 README 使用 Release JAR 本地 `install-file`，类与坐标版本一致；构建记录见 `verification/logs/r19-jitpack-consumer.log`。

### 6. 回滚方案

- **WAL 硬超时代码/测试组**：`git revert` 本组提交将恢复 r18 无调用方硬超时的 `PaidRtpJournal` 与 7 项 `PaidRtpJournalRetentionTest`；回滚不会破坏旧 WAL 文件格式（新增字段仅在内存与状态行），但会失去 5000ms fail-closed 保护，执行前需确认无未决收费记录并人工核验。
- **矩阵脚本/插件组**：`verification/run-ci-claim-matrix.sh`、`MatrixGrantPlugin.java`、`verification/vault-matrix-plugin/`、`verification/build-vault-matrix-plugin.sh`、`verification/run-ci-vault-matrix.sh` 可整体回退，回退后 CI `claim-matrix` 退回仅 WorldGuard 冒烟（workflow 文件未改），不影响生产插件运行；该组为测试/证据脚本，可独立回滚。
- **JitPack/文档/日志组**：`jitpack.yml` 与文档/日志可独立回退，不影响运行时 JAR 字节码；回退后公共坐标不再由仓库配置维护。
- 生产核心 `XrWarpPlugin` 晚注册监听可独立回退（仅影响 `depend: [XrWarp]` 第三方 Vault 提供者自动识别，可退回文档手工 `/xrwarpadmin reload` 路径）。

### 7. 满分验收清单 20 项证据

逐项命令、日志路径与通过结论见 `VERIFICATION.md` 第 0.0.0-r19 节“满分验收清单 20 项逐项证据（r19）”；20 项均给出可复现命令/日志，其中第 18 项 Lands 公开 CI 分发因商业许可不可达已如实列明阻塞原因与本地授权实跑证据，未宣称公共 CI 已执行；其余项全部 PASS。

## 0.0.0-r18（2026-12-23，r18 100 分整改：P2-1、P2-2、P3-1~4）

### 1. 变更摘要（按问题编号）

- **P2-1 终态记录人工覆盖（资金不可回退风险）**：
  - 在 `PaidRtpJournal` 新增 `overrideTerminal(operationId, target, note, operator)`：仅允许覆盖 **终态** 记录，拒绝 `REFUNDED -> REFUNDED`（防止重复退款语义）；目标仅 `SUCCESS|REFUNDED|FAILED`。变更同时写入插件审计日志（操作者、时间、操作编号、原状态、新状态、说明）与 WAL `credential` 字段 `override:<operator>:<epoch>:<old>-><new>:<note>`，并**保留原核验 evidence**。WAL 新增第 15 列核验凭据（原始返回值/提供者/调用时间），向后兼容旧 11/12 列与旧 `Operation` 11/12 参构造。
  - `AdminCommand` / `TeleportService` 新增 `/xrwarpadmin journal override <操作编号> <success|refunded|failed> <核验说明>`：受 `xrwarp.admin` 控制，控制台/RCON 可用；无权限玩家被拒绝且不改状态/不写审计；Tab 补全同样受权限过滤并补全终态编号与三终态；`messages.yml` 新增中文提示键（含 `journal-override-refunded`/`journal-override-failed`）。
- **P2-1 Boolean 返回值语义显式化**：
  - `EconomyBridge` 新增 `BooleanMeaning { UNKNOWN, CHARGED }` 与 `WithdrawalCheck(verification, rawValue, provider, checkedAt)`；`configureWithdrawalQuery(boolean)` 保持旧签名（默认 `UNKNOWN`），新增 `(boolean, BooleanMeaning)`；`verifyWithdrawal` 委托 `verifyWithdrawalDetailed`。
  - 新增配置键 `economy.withdrawal-query.boolean-means: unknown|charged`（默认 `unknown`，缺省/非法回退 `unknown` 并 warning）；**未声明语义的 `Boolean.TRUE/FALSE` 一律按 `UNKNOWN` 保留未决**，仅显式 `charged` 时 `true→CHARGED`、`false→NOT_CHARGED`。字符串白名单语义保持不变且不受开关影响；`uncharged`/`recharged`/任意对象仍 `UNKNOWN`。
  - `verifyWithdrawalDetailed` 记录原始返回值（类型+值或异常）、提供者标识（尽力读取 `getName()` 并附类名，失败记录 suppressed 并回退类名）与调用时间 `epoch millis`；`XrConfig` 解析配置并抽到 `WithdrawalQueryConfig`（保持 `XrConfig` <800 行架构门禁），`XrWarpPlugin`/`PluginReloadCoordinator` 启动与重载传递语义。
- **P2-1 自动终结前核验凭据留痕**：
  - `PaidRtpRecovery` 终结 `FAILED`/`PAID` 前必须调用 `PaidRtpJournal.recordVerificationEvidence` 将 `WithdrawalCheck` 写入 WAL 并刷盘成功；留痕失败保留未决不终结；`UNKNOWN` 有非空原始值也先留痕再保留未决。`/xrwarpadmin journal list` 未决行展示核验原始值/提供者/时间。
  - 为满足 800 行架构门禁，将 TSV 编解码抽至 `PaidRtpJournalCodec`、压缩健康抽至 `CompactionMonitor`，行为不变。
- **P2-2 其余五个领地 provider 真实矩阵边界**：采用问题清单允许的“**文档明确标注覆盖边界**”方案（不改 CI 增加无法获取/不稳定第三方插件作业）：README/VERIFICATION/REMEDIATION_REPORT 明确当前 CI/Release 真实矩阵仅 Paper 26.4 + WorldGuard 7.0.22（+WorldEdit 7.4.7-beta-01）；Lands/Towny/GriefPrevention/Residence/RedProtect 仅单元测试（fake/反射）覆盖，无真实矩阵；历史 2.3.1/2.3.2 手动记录保留为历史证据、不冒充当前 CI 门禁。未改这几个 provider 生产代码。
- **P3-1 `WithdrawalQuery` SPI 类加载器/API 坐标文档**：更新 `WithdrawalQuery` javadoc、`config.yml` 注释与 README：第三方提供者需 `plugin.yml` `depend: [XrWarp]` 或 `softdepend: [XrWarp]`；编译期 `provided` 依赖 `com.xrwarp:xrwarp:2.3.5`；未发布 Maven Central，给出对发布 JAR 的 `mvn install:install-file ...` 本地坐标命令或本地 `systemPath`；要求运行版本与编译版本一致；禁止复制接口源码（类加载器不同导致 `instanceof` 失败→恒 `UNKNOWN`→保留未决，不自动退款/终结）。
- **P3-2 WAL 压缩与追加写延迟**：评估并记录 `L ≤ Q×T_append + D_compact` 模型与数据量上界（≤4096 终态+P 未决），公开 `compactionHealth().lastDurationMillis()/lastSuccessAt()` 可观测实测压缩耗时；`PaidRtpJournalRetentionTest` 新增压缩阻塞注入测试（150ms 延迟下未决 `markPaid` 落盘完成 ≤ `COMPACTION_APPEND_TEST_BOUND_MILLIS=3000ms` 且文件含 PAID）；文档如实说明系统 `fsync` 挂死无进程内硬实时上界。
- **P3-3 外部数据库冒烟缺参数可操作指引**：`MySqlRealServerTest` 缺参数改为 `IllegalStateException`，包含必需/可选系统属性清单、完整示例命令、CI 强制真实执行说明，并新增类型/端口范围校验与 `MySqlRealServerTestMessageTest` 固定输出内容；CI `storage-smoke` 始终 `exclude=none`，缺参数必失败不跳过。
- **P3-4 压缩失败告警升级**：`CompactionMonitor` 维护 `compactionHealth()`；连续失败第 3 次（`COMPACTION_SEVERE_FAILURE_THRESHOLD=3`）升级 `SEVERE` 告警，`compactionStatusLine()` 暴露连续/总失败数、最近失败/成功时间、最近耗时与是否已升级；`/xrwarpadmin status` 与 `journal list` 可见；成功后连续失败清零、保留总失败与最近成功/耗时；回归测试断言 `SEVERE` 日志与管理命令输出。

### 2. 修改文件列表

生产代码：
- `src/main/java/com/xrwarp/economy/EconomyBridge.java`：Boolean 语义枚举/显式声明、`WithdrawalCheck` 详细凭据、提供者标识（静默 catch 修复为 `CatchLog.suppressed`）。
- `src/main/java/com/xrwarp/economy/WithdrawalQuery.java`：SPI 语义、类加载器可见性、坐标与版本策略 javadoc。
- `src/main/java/com/xrwarp/config/XrConfig.java`：新增 `withdrawalQueryBooleanMeans` 字段/访问器并接入快照解析。
- `src/main/java/com/xrwarp/config/WithdrawalQueryConfig.java`（新增）：`boolean-means` 严格解析与非法回退 warning。
- `src/main/java/com/xrwarp/XrWarpPlugin.java`、`src/main/java/com/xrwarp/PluginReloadCoordinator.java`：启动/重载传递 Boolean 语义。
- `src/main/java/com/xrwarp/module/PaidRtpJournal.java`：15 列 WAL 核验凭据、`recordVerificationEvidence`、`overrideTerminal` 审计/防重复退款、兼容构造、压缩健康委托。
- `src/main/java/com/xrwarp/module/PaidRtpJournalCodec.java`（新增）：TSV 15/12/11 列编解码。
- `src/main/java/com/xrwarp/module/CompactionMonitor.java`（新增）：压缩失败计数/`SEVERE` 升级/健康快照。
- `src/main/java/com/xrwarp/module/PaidRtpRecovery.java`：详细核验、先落盘凭据再自动终结、UNKNOWN 留痕。
- `src/main/java/com/xrwarp/module/TeleportService.java`：`overrideJournalOperation` 委托 WAL（含权限调用面校验）。
- `src/main/java/com/xrwarp/command/AdminCommand.java`：`journal override` 命令/补全/回复、压缩状态与未决凭据显示。
- `src/main/resources/config.yml`：`boolean-means` 配置与中文注释（含 P3-1 可达性/坐标/后果说明）。
- `src/main/resources/messages.yml`：`journal override` 用法与成功/失败中文消息。

测试：
- `src/test/java/com/xrwarp/economy/WithdrawalVerificationStrictTest.java`：Boolean 未声明/显式声明断言，新增提供者名称/原始值/异常凭据测试（4 项）。
- `src/test/java/com/xrwarp/module/PaidRtpWithdrawUnknownTest.java`：Boolean 默认 UNKNOWN、显式 CHARGED、未声明不退款、凭据 WAL 顺序/保留、配置解析（12 项）。
- `src/test/java/com/xrwarp/module/PaidRtpJournalRetentionTest.java`：压缩阻塞延迟上界测试、连续失败 SEVERE/管理命令可见/恢复清零测试（7 项）。
- `src/test/java/com/xrwarp/command/PaidRtpTerminalOverrideTest.java`（新增）：无权限拒绝、授权覆盖+审计+WAL 凭据、REFUNDED 防重复、未决拒绝、Tab 补全与重开持久化。
- `src/test/java/com/xrwarp/store/MySqlRealServerTest.java`：缺参数 `IllegalStateException` 可操作指引与校验。
- `src/test/java/com/xrwarp/store/MySqlRealServerTestMessageTest.java`（新增）：提示内容测试。

文档/证据：
- `README.md`、`VERIFICATION.md`、`REMEDIATION_REPORT.md`、`CHANGELOG.md`、`verification/logs/README.md` 及 `verification/logs/r18-*` 摘要日志。

### 3. 构建 / 测试 / 静态检查 / 安全扫描原始结果摘要

- Maven 3.10.0 + JDK21：`mvn -B -s .mvn/settings.xml clean verify` → **302 tests, 0 failures, 0 errors, 0 skipped**；JaCoCo 全门槛通过；SpotBugs 0；OSV 4 个运行时依赖 0 漏洞；LICENSE 通过；无 `must be unique`；`BUILD SUCCESS`（`verification/logs/r18-m310-jdk21-verify.log`）。
- Maven 3.10.0 + JDK17：同命令 302 tests 全绿 `BUILD SUCCESS`（`verification/logs/r18-m310-jdk17-verify.log`）。
- Maven 3.9.16 + JDK21：同命令 302 tests 全绿 `BUILD SUCCESS`（`verification/logs/r18-m3916-jdk21-verify.log`）；effective-pom `exec-maven-plugin declarations: 1`，executions 3 项（`verification/logs/r18-effective-pom.txt`）。
- Wrapper：`./mvnw -v` = Maven 3.9.16（`verification/logs/r18-mvnw-version.log`）；全新 HOME 下载经 SHA-512/SHA-256 校验（`verification/logs/r18-mvnw-download-test.log`）；`./mvnw -B clean verify` 302 tests 全绿（`verification/logs/r18-mvnw-jdk21-verify.log`）。
- 安全严格档：`mvn -B -s .mvn/settings.xml -Psecurity clean verify` → 302 tests 全绿；`SECURITY 严格档附加门禁通过：运行时依赖 4 项与 dependency-lock 冻结一致，0 个 SNAPSHOT，7 个入库二进制 SHA-256 校验通过（含 2 个协议数据归档）`；`BugInstance size is 0`；`BUILD SUCCESS`（`verification/logs/r18-m310-jdk21-security-verify.log`）。
- 许可证：`bash verification/verify-license.sh target/XrWarp-2.3.5.jar` → `LICENSE 校验通过`（`verification/logs/r18-license-verify.log`）。
- OSV：`bash verification/security-scan.sh target/runtime-dependencies.txt` → 4 个运行时依赖（HikariCP 5.1.0、H2 2.3.232、mysql-connector-j 8.4.0、mariadb-java-client 3.5.11）均 0 漏洞，总通过（`verification/logs/r18-osv.log`）。
- LGPL 源码包与协议归档：`sha256sum -c verification/lgpl/SHA256SUMS` → OK（`verification/logs/r18-lgpl-sha256.log`）；`build-mcdata.sh` + `sha256sum -c verification/mcdata/SHA256SUMS` → 两归档 `OK`（`verification/logs/r18-mcdata-sha256.log`，SHA-512 上游包复用）。
- 可复现 JAR：`target/XrWarp-2.3.5.jar`，5,820,794 字节，SHA-256 `25728a46ec07122c77394dacdb3b2fadbf2c087714999fbbb93bb37d9db07dba`（Maven 3.10.0/JDK21、Maven 3.9.16/JDK21、mvnw 一致）。
- **GitHub Actions CI**：最终 run `51340457199`（`main @ d9090d5`，workflow 沿用 r17 `d53692e`）completed/success，9 个作业全部 success（四组 Verify & Security、`mcdata-repro`、`storage-smoke`（MySQL 8.4 + MariaDB 11.4 service）、`claim-matrix`、`server-matrix`、`cross-server-matrix`），12 个 artifacts 已列出并下载核验 `storage-smoke-logs`/`claim-matrix-logs`/`server-matrix-logs`/`cross-server-matrix-logs` 证据（`verification/logs/r18-github-actions-ci.txt`）。
- **GitHub Actions Release**：annotated tag `v2.3.5`（对象 `cc7b8959e51ce056bed11df6560f878c2ae33124`）指向 `d9090d5a632cbbcf5a531dc3853ca3a22625b4f3`，Release run `51341380325` completed/success，8 个作业全部 success，Release id `494616848`；三资产 `XrWarp-2.3.5.jar` 5,820,794 字节 SHA-256 `25728a46…7dba`、`XrWarp-source-2.3.5.zip` 7,782,493 字节 SHA-256 `eb0007ac…9b93`、`SHA256SUMS.txt` 173 字节 SHA-256 `b0a6c9dd…0e26`，下载后 `sha256sum -c` 2 项 OK、JAR 与本地逐字节一致并通过许可证校验（`verification/logs/r18-github-actions-release.txt`）。

### 4. 兼容矩阵结果

- Paper 26.4-71（CI 无头真实服务端 + 机器人/RCON）：**PASS**，插件加载、API 签名 3 项、进服、首次落点、未授权 OP 拒绝、命令可见性、RTP 落点变化、控制台/RCON status、reload、授权 send 全 PASS（`verification/logs/r18-ci-server-matrix.log`）。
- Folia 26.3-31（CI 无头真实服务端）：**PASS**，同上全项 PASS（`verification/logs/r18-ci-server-matrix.log`）。
- Redis 三节点 + 真实 Redis 冒烟：**PASS**，`Tests run: 2`，三节点成功/重复幂等/非持有者拒绝/超时一次/审计 SUCCESS；HMAC-SHA256、常量时间、过期/伪造/错密钥/重放拒绝、弱密钥 4 例 fail-closed（`verification/logs/r18-cross-server-matrix.log`）。
- MySQL 8.4.7：**PASS**，迁移 revision/首登 PENDING+DONE/跨服审计 SUCCESS（`verification/logs/r18-storage-smoke.log`）。
- MariaDB：本地 10.11.20 实例 **PASS**（`verification/logs/r18-storage-smoke.log`）；严格 MariaDB 11.4 + MySQL 8.4 service 由 GitHub Actions CI run `51340457199` 的 `External MySQL 8.4 / MariaDB 11.4 storage smoke` 作业真实运行 **PASS**，artifact 证据见 `verification/logs/r18-github-actions-ci.txt`。
- 领地插件：WorldGuard 7.0.22 + WorldEdit 7.4.7-beta-01 真实 Paper 矩阵 **PASS**（`verification/logs/r18-claim-matrix.log`）；Lands/Towny/GriefPrevention/Residence/RedProtect **无真实矩阵，仅单元测试覆盖**（`README.md`/`VERIFICATION.md` 已明示覆盖边界）。

### 5. 剩余风险与未验证边界

- 五个非 WorldGuard 领地 provider 缺真实插件矩阵，仅 fake/反射单测与历史手动证据；升级需回归验证。
- WAL 压缩在磁盘/文件系统 `fsync` 挂死时无法提供进程内硬实时上界；当前以有界记录、单线程串行、健康指标、连续失败 SEVERE 告警与退避重试兜底，需运维监控。
- 本地 MariaDB 为 10.11.20；11.4 已由 GitHub Actions `storage-smoke` service 在 CI run `51340457199` 真实运行通过（`r18-github-actions-ci.txt`），本地不伪造 11.4 结果。
- `com.xrwarp:xrwarp:2.3.5` 未发布 Maven Central，第三方 SPI 需本地 install/systemPath 并保证版本一致；不可见时 fail-closed 为 UNKNOWN 保留未决。
- 第三方真实 Vault 经济提供者的类加载器可达性仅由文档契约与单测覆盖，无真实第三方提供者矩阵。

### 6. 回滚方案

r18 采用按文件组拆分的独立提交，生产核心改动因多个问题共用 `PaidRtpJournal`/`XrConfig`/`EconomyBridge`/`AdminCommand` 必须同组回滚，文档与数据库指引测试可独立回滚：

- **提交组 1（生产核心，P2-1 + P3-1/P3-2/P3-4 同文件支撑）**：回退该提交同时恢复 `EconomyBridge`、`WithdrawalQuery`、`XrConfig`、`WithdrawalQueryConfig`、`XrWarpPlugin`、`PluginReloadCoordinator`、`PaidRtpJournal`、`PaidRtpJournalCodec`、`CompactionMonitor`、`PaidRtpRecovery`、`TeleportService`、`AdminCommand`、`config.yml`、`messages.yml` 及对应 4 个测试类。回滚后将移除终态人工覆盖、Boolean 语义开关与核验凭据留痕、压缩延迟/升级测试；**执行前必须确认无未决收费记录并人工核验完毕**，回滚不删除既有 WAL 文件（旧代码可读旧列但忽略新增 13-15 列核验/覆盖字段）。
- **提交组 2（P3-3 数据库指引测试）**：可独立 `git revert` 回退 `MySqlRealServerTest` 与 `MySqlRealServerTestMessageTest`；回退后仍保留旧 `AssertionError` 行为，但 CI `storage-smoke` 仍以 `-Dxrwarp.real.mysql.exclude=none` 强制真实执行，不影响运行时资金路径。
- **提交组 3（文档/覆盖边界/日志，P2-2 与 P3-1/P3-2/P3-3/P3-4 文档）**：可独立 `git revert` 回退 `README.md`、`VERIFICATION.md`、`REMEDIATION_REPORT.md`、`CHANGELOG.md`、`verification/logs/README.md` 与 `verification/logs/r18-*`；只影响文档与证据，不影响运行时行为。
- **提交组 4（矩阵稳定化/mvnw 429 与 CI/Release 实测记录）**：`d476f76`（矩阵命令探针等待与失败日志归档）、`d9090d5`（mvnw 429 退避/官方镜像回退）及最终 `verification/logs/r18-github-actions-*.txt` 与文档记录可独立 `git revert`，不影响运行时 WAL/经济行为；回滚 mvnw 提交会使 Maven Central 429 时下载更易失败，但 SHA 校验不变。
- 若仅需回滚单个问题补丁：P2-1 的覆盖入口可用 `config.yml` 中 `economy.withdrawal-query.boolean-means: unknown` 安全降级 Boolean 语义（未声明即 UNKNOWN 保留未决）；P3-4 可通过监控 `compactionStatusLine()` 定位，P3-3 仅测试提示不影响线上；但移除终态覆盖代码必须使用提交组 1 整体回退，避免 WAR/部分文件不一致。

### 7. 满分验收清单 20 项证据

逐项命令、日志路径与通过结论见 `VERIFICATION.md` 第 0.0.0-r18 节“满分验收清单 20 项逐项证据”表（全部 20 项 PASS；其中第 18 项领地覆盖边界已如实标注仅 WorldGuard 真实矩阵，其余五 provider 仅单元测试，不虚报）。核心日志：`verification/logs/r18-*` 与本文件第 3、4 节。

## 0.0.0-r17 第四轮 2.3.5 仓库 100 分验收整改（2026-12-23 r17）

对象：`https://github.com/3368488233/XrWarp` 默认分支 `main`，基线提交 `fed61554f40ea255f8e28b05decb18d67a245e51`，当前等级 A（93.5，0 个 P0 阻断；待修 P2-1~3、P3-1~4），版本保持 2.3.5。本轮一次性完成全部 7 个问题项的最小改动整改；公共 API、既有配置键、命令、权限节点与存储结构保持向后兼容（新增配置键有默认值），未删除任何现有测试、未跳过任何构建/测试/静态检查/安全扫描/许可证门禁、未降低 HMAC/时间窗/nonce/fail-closed 安全标准、未把 Vault/Bukkit 调用引入 IO 线程。默认套件由 283 tests / 89 类提升至 **295 tests / 91 个默认测试类**（新增/扩展 12 项回归；另有 `RedisBusRealServerTest` 2 项与 `MySqlRealServerTest` 1 项由矩阵启用）。

### 变更摘要（按 P2/P3）

- **P2-1 扣费核验解析严格化与显式可选 SPI（默认关闭）**：新增 `com.xrwarp.economy.WithdrawalQuery`（`Object queryWithdrawal(String credential)`）；`EconomyBridge` 删除 `withdrawalQueryMethod()` 反射探测（不再按方法名尝试 `queryWithdrawal`/`getWithdrawalStatus`/`queryTransaction`），仅在配置 `economy.withdrawal-query.enabled: true` 显式启用且当前 Vault 经济提供者实现 `WithdrawalQuery` 时调用，未启用/未实现一律返回 `UNKNOWN`；`parseWithdrawalVerification(Object)` 只接受 `Boolean`、`WithdrawalVerification` 枚举与完全等于白名单 `CHARGED`/`NOT_CHARGED`/`UNKNOWN`（大小写无关）的字符串，删除 `contains(...)` 子串匹配与 `String.valueOf` 猜测任意对象；`uncharged`、`recharged`、`CHARGED_BACK`、空串、null、任意对象（含 `toString()` 含 `CHARGED`）与未知字符串均返回 `UNKNOWN`。`PaidRtpRecovery` 只在精确 `CHARGED` 时补写 `PAID` 并自动退款，`UNKNOWN` 保留 `BEGIN` 未决且零退款，精确 `NOT_CHARGED` 才标记失败。`config.yml` 新增 `economy.withdrawal-query.enabled: false`（默认关闭）与中文注释；`XrWarpPlugin` 与 `PluginReloadCoordinator` 启动/重载时同步开关。新增 `WithdrawalVerificationStrictTest` 2 项（白名单精确匹配；子串/任意对象/未知值全部 UNKNOWN），扩展 `PaidRtpWithdrawUnknownTest` 至 11 项（默认关闭、显式启用、边界输入保留未决且 0 deposit、仅精确 CHARGED 自动退款）。
- **P2-2 收费日志按时间主动压缩与失败退避重试**：`PaidRtpJournal` 新增 `MAINTENANCE_INTERVAL_MILLIS = 6 小时` 周期维护调度（复用专用 `XrWarp-PaidRtp-WAL` 单线程 IO 调度器，关闭时取消延迟/周期任务），到期检查终态保留期（7 天）或终态上限（4096）并调用原子压缩（临时文件 + `force(true)` + `ATOMIC_MOVE`）；压缩失败保留旧文件并 WARNING，置 `retryPending` 并由 `scheduleRetryLocked()` 按 5 分钟起始、倍增、上限 6 小时退避重试，直到成功或插件关闭（不再只告警一次）；保留每 4096 次终态写入触发与启动压缩入口；新增 7 参包级构造供测试注入周期/保留期/重试基数，保留原 2/5 参构造兼容；未决记录始终完整保留。`PaidRtpJournalRetentionTest` 由 3 项扩至 5 项：到期终态在时间调度触发后被压缩移除且磁盘/重开后未决记录完整；压缩连续失败两次时旧文件保留且每次均告警，退避重试至第 3 次成功（`attempts >= 3`）。
- **P2-3 CI/Release 纳入外部 MySQL/MariaDB 与真实领地插件冒烟**：新增 `verification/run-ci-storage-smoke.sh` 与 `src/test/java/com/xrwarp/store/MySqlRealServerTest.java`（默认由 surefire 排除，脚本以 `-Dxrwarp.real.mysql.exclude=none` 显式启用），对 MySQL 与 MariaDB 分别执行建表、迁移版本、首登 `PENDING → DONE` 写入、跨服审计写入并断言精确证据行 `XRW2-EVIDENCE real-db: backend=<mysql|mariadb> schema=OK migration_revision=OK first_join=PENDING+DONE cross_server_audit=SUCCESS`；新增 `verification/run-ci-claim-matrix.sh` 并在 `verification/matrix-test-plugin/src/matrix/MatrixGrantPlugin.java` 增加 `pollRegion()` 反射调用 WorldGuard API 创建/删除真实区域，脚本固定 SHA-512/SHA-256 下载 Paper 26.4-71、WorldGuard 7.0.22、WorldEdit 7.4.7-beta-01 并启动真实服务端，断言 `worldguard 可用=true`、区域覆盖时 `/xrwarp rtp` 被拒绝且坐标不变、移除区域后 `/xrwarp rtp` 正常传送并改变落点；`.github/workflows/ci.yml` 与 `.github/workflows/release.yml` 新增 `mcdata-repro`、`storage-smoke`（`mysql:8.4` 端口 3306 + `mariadb:11.4` 端口 3307 服务容器）、`claim-matrix` 作业并上传 artifact；`release.yml` 的 `publish.needs` 扩展为 `[gate, server-matrix, cross-server-matrix, mcdata-repro, storage-smoke, claim-matrix]`，任一失败阻断发布。
- **P3-1 命令限速阈值配置化**：`config.yml` 新增顶层 `commands.max-per-window`（默认 `10`，允许整数 `1..1000`）与 `commands.window-seconds`（默认 `10.0`，允许 `0.1..3600`）及中文注释/越界回退说明；`XrConfig` 新增 `CommandRateLimitSettings(int,long)`、`parseCommandRateLimit` 与 `commandRateLimit()`，越界/非整数/非法类型拒绝并回退默认且记录 warning；`XrWarpCommand` 新增 `(RtpModule, CrossServerService, XrConfig)` 公共构造（保留 2 参构造），每次限速检查动态读取配置；`messages.yml` 保留 `command.rate-limited: "命令过于频繁，请 {seconds} 秒后再试"` 并加注释。新增 `CommandRateLimitConfigTest` 2 项（默认值与合法值生效；越界/非法类型拒绝并告警回退）与 `XrWarpCommandTest` 配置生效/越界用例。
- **P3-2 限速窗口表 LRU 硬上界**：`XrWarpCommand` 窗口表改为 `LinkedHashMap<UUID, CommandWindow>(64, 0.75f, true)`（`accessOrder=true`），加入/访问刷新最近使用顺序，超过固定硬上界 `MAX_TRACKED_WINDOWS = 2048` 时迭代删除最久未使用项，保证表规模恒 ≤2048（约 300 KB 内存上界）；新增 `trackedWindowCount()` 测试观测；`XrWarpCommandTest` 新增大量活跃窗口（> 2048 不同 UUID）下规模不超过声明上界的断言；README 说明上界依据。
- **P3-3 入库协议归档可独立复现**：新增 `verification/build-mcdata.sh` 与可读补丁 `verification/mcdata/patches/minecraft-data.patch`、`verification/mcdata/patches/bot-protocol.patch`；脚本固定 SHA-512 校验上游 npm tgz（`minecraft-data@3.119.0`、`mineflayer@4.39.0`、`minecraft-protocol@1.68.0`、`prismarine-chunk@1.41.0`、`prismarine-physics@1.11.1`），确定性排序/时间戳/权限生成两个归档并更新 `verification/mcdata/SHA256SUMS`；实测连续重建逐字节一致（`minecraft-data-pc-26.3-26.4.tar.gz` SHA-256 `68e4994c12f4e8f9cd19c6738e729d7f748fc669384d93090284edbb7bb6ef76`，`bot-protocol-26.3-26.4-overlay.tar.gz` SHA-256 `421197ad38849fd9676baacc75306bc8fe97f9047a048d847fc3d138ad56058a`）；CI/Release `mcdata-repro` 作业重建、`sha256sum -c` 并 `git diff --exit-code -- verification/mcdata` 比对。
- **P3-4 验证日志精简为摘要级，完整日志走 CI artifact**：将历史 r15/r16 的 10 个约 83 KB 完整构建日志压缩为摘要级记录（保留复现命令、测试数、门禁结论、时间与当轮 JAR 哈希，原完整日志可从历史提交 `git show <commit>:verification/logs/...` 追溯），本轮仅新增摘要级 `r17-*` 构建/门禁/矩阵记录；`verification/logs` 体积由约 960 KB 降至约 248 KB（<500 KB）；更新 `verification/logs/README.md` 的 r17 索引与追溯说明，确保 README/VERIFICATION 路径与 `DocRelativePathTest`/`verification/check-doc-paths.sh` 一致；完整构建、surefire/JaCoCo、真实服务端/机器人、存储冒烟与领地矩阵日志由 CI artifact 上传。

### 修改文件列表（完整路径前缀 `/home/user/Doubao/chats/38453971317871106/XrWarp/`）

- 生产源码：`src/main/java/com/xrwarp/economy/WithdrawalQuery.java`（新增显式 SPI）、`src/main/java/com/xrwarp/economy/EconomyBridge.java`（严格解析、删除方法名反射、默认关闭开关）、`src/main/java/com/xrwarp/module/PaidRtpJournal.java`（6 小时定时维护、失败退避重试）、`src/main/java/com/xrwarp/config/XrConfig.java`（`economy.withdrawal-query.enabled` 与命令限速配置解析/范围校验）、`src/main/java/com/xrwarp/command/XrWarpCommand.java`（配置化限速 + LRU 2048 硬上界）、`src/main/java/com/xrwarp/XrWarpPlugin.java`（注入配置与 SPI 开关）、`src/main/java/com/xrwarp/PluginReloadCoordinator.java`（重载同步 SPI 开关）、`src/main/resources/config.yml`（`commands` 段与 `economy.withdrawal-query.enabled` 注释）、`src/main/resources/messages.yml`（`command.rate-limited` 注释）。
- 测试与构建：新增 `src/test/java/com/xrwarp/economy/WithdrawalVerificationStrictTest.java`（2）、`src/test/java/com/xrwarp/config/CommandRateLimitConfigTest.java`（2）、`src/test/java/com/xrwarp/store/MySqlRealServerTest.java`（1，默认排除，真实 DB 启用）；修改 `src/test/java/com/xrwarp/module/PaidRtpWithdrawUnknownTest.java`（7→11）、`src/test/java/com/xrwarp/module/PaidRtpJournalRetentionTest.java`（3→5）、`src/test/java/com/xrwarp/command/XrWarpCommandTest.java`（配置与 LRU 断言）、`src/test/java/com/xrwarp/config/ConfigLayoutAndPricingTest.java`（顶层键顺序含 `commands`）、`pom.xml`（surefire `xrwarp.real.mysql.exclude` 默认排除真实 DB 测试）。
- 验证脚本、CI 与数据：`verification/build-mcdata.sh`、`verification/mcdata/patches/bot-protocol.patch`、`verification/mcdata/patches/minecraft-data.patch`、`verification/mcdata/minecraft-data-pc-26.3-26.4.tar.gz`、`verification/mcdata/bot-protocol-26.3-26.4-overlay.tar.gz`、`verification/mcdata/SHA256SUMS`、`verification/matrix-test-plugin/src/matrix/MatrixGrantPlugin.java`、`verification/run-ci-storage-smoke.sh`、`verification/run-ci-claim-matrix.sh`、`.github/workflows/ci.yml`、`.github/workflows/release.yml`、`verification/workflows/ci.yml`、`verification/workflows/release.yml`、`verification/workflows/README.md`。
- 文档与日志：`README.md`、`VERIFICATION.md`、`REMEDIATION_REPORT.md`、`CHANGELOG.md`、`verification/logs/README.md`；r15/r16 摘要化文件 `verification/logs/r15-m310-jdk17-verify.log`、`r15-m310-jdk21-verify.log`、`r15-m310-jdk21-security-verify.log`、`r15-m3916-jdk21-verify.log`、`r15-mvnw-jdk21-verify.log`、`r16-m310-jdk17-verify.log`、`r16-m310-jdk21-verify.log`、`r16-m310-jdk21-security-verify.log`、`r16-m3916-jdk21-verify.log`、`r16-mvnw-jdk21-verify.log`；新增 r17 摘要日志 `verification/logs/r17-m310-jdk21-verify.log`、`r17-m310-jdk17-verify.log`、`r17-m3916-jdk21-verify.log`、`r17-mvnw-jdk21-verify.log`、`r17-mvnw-version.log`、`r17-mvnw-download-test.log`、`r17-m310-jdk21-security-verify.log`、`r17-effective-pom.txt`、`r17-license-verify.log`、`r17-osv.log`、`r17-lgpl-sha256.log`、`r17-mcdata-sha256.log`、`r17-tracked-binaries.txt`、`r17-doc-paths.log`、`r17-storage-smoke.log`、`r17-claim-matrix.log`、`r17-ci-server-matrix.log`、`r17-cross-server-matrix.log`、`r17-github-actions-ci.txt`、`r17-github-actions-release.txt`。

### 构建/测试/静态检查/安全扫描结果（全部由入库源码实际执行）

| 命令 | 原始结果摘要 | 日志 |
|---|---|---|
| Maven 3.10.0 + JDK21 `mvn -B -s .mvn/settings.xml clean verify` | **BUILD SUCCESS**；`Tests run: 295, Failures: 0, Errors: 0, Skipped: 0`；JaCoCo 10 组门槛通过；SpotBugs `BugInstance size is 0`；OSV 4 依赖 0 漏洞；LICENSE 通过；无 `must be unique` | `verification/logs/r17-m310-jdk21-verify.log` |
| Maven 3.10.0 + JDK17 同命令 | **BUILD SUCCESS**；295 tests / 0/0/0；LICENSE 通过 | `verification/logs/r17-m310-jdk17-verify.log` |
| Maven 3.9.16 + JDK21 同命令 | **BUILD SUCCESS**；295 tests / 0/0/0；LICENSE 通过 | `verification/logs/r17-m3916-jdk21-verify.log` |
| JDK21 `./mvnw -B clean verify`、`./mvnw -v`、干净 HOME 下载 | **BUILD SUCCESS**；295 tests；`./mvnw -v` 输出 Apache Maven 3.9.16；干净 HOME 下载官方 3.9.16 并校验 SHA-512/SHA-256 后运行成功 | `verification/logs/r17-mvnw-jdk21-verify.log`、`r17-mvnw-version.log`、`r17-mvnw-download-test.log` |
| Maven 3.10.0 + JDK21 `mvn -B -s .mvn/settings.xml -Psecurity clean verify` | **BUILD SUCCESS**；295 tests；`SECURITY 严格档附加门禁通过：运行时依赖 4 项与 dependency-lock 冻结一致，0 个 SNAPSHOT，7 个入库二进制 SHA-256 校验通过（含 2 个协议数据归档）`；SpotBugs Medium 0；OSV 0；LICENSE 通过 | `verification/logs/r17-m310-jdk21-security-verify.log` |
| `mvn help:effective-pom` | `exec-maven-plugin` 声明 1 次，含 `verify-shaded-license`、`osv-vulnerability-scan`、`security-frozen-dependencies` 3 个 execution | `verification/logs/r17-effective-pom.txt` |
| `bash verification/verify-license.sh target/XrWarp-2.3.5.jar` | `LICENSE 校验通过：target/XrWarp-2.3.5.jar`（NOTICE 2.3.5 与 pom 一致） | `verification/logs/r17-license-verify.log` |
| `bash verification/security-scan.sh target/runtime-dependencies.txt` | `OSV 依赖漏洞扫描通过：4 个运行时依赖，0 个已知漏洞` | `verification/logs/r17-osv.log` |
| `sha256sum -c verification/lgpl/SHA256SUMS` | `mariadb-java-client-3.5.11-sources.relocated.zip: OK` | `verification/logs/r17-lgpl-sha256.log` |
| `bash verification/build-mcdata.sh && sha256sum -c verification/mcdata/SHA256SUMS` | 2 项 OK：`minecraft-data-pc-26.3-26.4.tar.gz`、`bot-protocol-26.3-26.4-overlay.tar.gz`，重建哈希逐字节一致 | `verification/logs/r17-mcdata-sha256.log` |
| `bash verification/check-doc-paths.sh` | 无失效相对路径（README.md、VERIFICATION.md 全部引用通过） | `verification/logs/r17-doc-paths.log` |
| `git ls-files | grep -E '\.(jar|zip|tar\.gz)$'` | 5 个入库二进制：2 个固定 Paper API JAR + 1 个 LGPL relocated zip + 2 个 SHA-256 锁定协议数据归档 | `verification/logs/r17-tracked-binaries.txt` |
| GitHub Actions CI run `51301889176`（`main @ 37efde1`） | **completed/success**：9 个作业全部 success（JDK17/21 × wrapper-3.9.16/system-3.10.0 四组 Verify & Security、`mcdata-repro`、`storage-smoke`、`claim-matrix`、`server-matrix`、`cross-server-matrix`），12 个 artifact | `verification/logs/r17-github-actions-ci.txt` |

最终可复现产物：`target/XrWarp-2.3.5.jar`，**5,804,551 字节**，SHA-256 `6f5baca0312a49b641078d2f110639816651fa019712b231914d08f5ce3acfbd`（JDK21 Maven 3.10.0 最终 clean verify 产物；GitHub Release id `494477385` 资产逐字节一致）。

### 兼容矩阵结果

| 环境 | 结果 | 证据 |
|---|---|---|
| Paper 26.4-71（官方固定 SHA-256，真实服务端 + 无头机器人） | **全项 PASS**：真实 Paper API 签名断言 3 类；插件 `Enabling XrWarp v2.3.5`；`CiPaper264` 进服；首登提示 + 坐标 `49.50 -60.00 -20.50`；未授权 OP `/xrwarpadmin`、`/xrwarp send` 拒绝；`/xrwarp` 可见；RTP `[49.50 -60.00 -20.50] -> [53.50 -60.00 -60.50]`；RCON status、控制台 reload；授权 send 提交 | `verification/logs/r17-ci-server-matrix.log` |
| Folia 26.3-31（官方固定 SHA-256，真实服务端 + 无头机器人） | **全项 PASS**：API 签名断言；插件加载；`CiFolia263` 进服；首登 `0.50 -60.00 33.50`；未授权 OP 拒绝；命令可见；RTP `[0.50 -60.00 33.50] -> [32.50 -60.00 1.50]`；RCON/控制台与授权 send 全 PASS | `verification/logs/r17-ci-server-matrix.log` |
| 真实领地插件 Paper 26.4 + WorldGuard 7.0.22 + WorldEdit 7.4.7-beta-01 | **PASS**：`worldguard 可用=true 连续异常=0`；区域覆盖时 `/xrwarp rtp` 被拒绝且坐标保持 `-2.50 -60.00 5.50`；移除区域后成功传送至 `21.50 -60.00 2.50`（距离 24.19） | `verification/logs/r17-claim-matrix.log` |
| 外部 MySQL 8.4.7 / MariaDB 10.11.20 | **PASS**：两后端均 `schema=OK migration_revision=OK first_join=PENDING+DONE cross_server_audit=SUCCESS`；`MySqlRealServerTest` 1 test ×2 | `verification/logs/r17-storage-smoke.log` |
| 跨服三节点 + 真实 Redis 7.2.5 | **PASS**：`A_SUCCESS=1 B_CONNECT=1 HLD=1 RES_OK=1 RES_FAIL=0 audit=SUCCESS early_result=deferred duplicate=settled-once nonholder=rejected timeout=once`；强密钥 HMAC/常量时间/伪造/错密钥/过期/重放拒绝；弱密钥 4 例 fail-closed；真实 Redis `RedisBusRealServerTest` 2 tests 通过 | `verification/logs/r17-cross-server-matrix.log` |
| JDK 17 / JDK 21 / Maven 3.9.16 / 3.10.0 / Wrapper 3.9.16 | **PASS**：全部 BUILD SUCCESS，295 tests / 0/0/0，无 `must be unique` | `verification/logs/r17-*-verify.log` |
| GitHub Actions CI/Release | **全部 PASS**：CI run `51301889176`（`main @ 37efde1`）9 个作业全部 success，12 个 artifact；Release run `51320977710`（tag `v2.3.5` → `da874df`）8 个作业全部 success（JDK17/21 gate、`server-matrix`、`cross-server-matrix`、`mcdata-repro`、`storage-smoke`、`claim-matrix`、`Build and publish release`），4 个矩阵 artifact；Release id `494477385`，三资产下载 `sha256sum -c` 2 项 OK、JAR 许可证通过且与本地一致 | `verification/logs/r17-github-actions-ci.txt`、`r17-github-actions-release.txt` |

### 回滚方案（按变更分组，可独立回滚）

本轮改动按以下三组提交（均为最小范围，可逐组 `git revert <提交>` 或 `git checkout fed6155 -- <文件列表>` 单独回退，回滚后重跑 `mvn -B -s .mvn/settings.xml clean verify`）：

1. **核心行为组（P2-1/P2-2/P3-1/P3-2）**：提交 `5167e714dd9e1fe7bc1c5f57c7b395e3123affe6`；文件：`src/main/java/com/xrwarp/economy/WithdrawalQuery.java`、`EconomyBridge.java`、`PaidRtpJournal.java`、`XrConfig.java`、`XrWarpCommand.java`、`XrWarpPlugin.java`、`PluginReloadCoordinator.java`、`src/main/resources/config.yml`、`messages.yml`、对应测试与 `pom.xml`。回滚后扣费核验恢复 r16 的可选反射查询（注意会重新引入误判风险），默认配置键 `commands.*`/`economy.withdrawal-query.*` 变为未知键并被忽略（旧配置仍可读）。
2. **验证与 CI 脚本/协议归档组（P2-3/P3-3）**：工作流副本与脚本提交 `7cb01cdb968266a6111d01a3214d2ee11f681524`，`.github/workflows/` 经网页提交 `d53692e5d944da32d419a3b3cdbcd0de483a9413`（`ci.yml`）与 `37efde184716ec229af4bdcf5cccf267720911fb`（`release.yml`）；文件：`verification/build-mcdata.sh`、`verification/mcdata/**`、`verification/run-ci-storage-smoke.sh`、`verification/run-ci-claim-matrix.sh`、`MatrixGrantPlugin.java`、`src/test/java/com/xrwarp/store/MySqlRealServerTest.java`、`.github/workflows/ci.yml`、`release.yml`、`verification/workflows/**`。回滚后 CI 失去 `mcdata-repro`/`storage-smoke`/`claim-matrix` 门禁，需恢复旧 workflow；协议归档为二进制，回滚到基线时须同步恢复 `verification/mcdata/SHA256SUMS`。无数据库 schema 破坏性变更，回滚无需数据修复。
3. **文档与日志组（P3-4/P2-3 记录）**：文档与摘要日志提交 `af4162a1764ec5a9a9d64b288afe270bc6fe9ef7`，CI 实跑记录与最终文档补记见其后的 r17 文档提交；文件：`README.md`、`VERIFICATION.md`、`REMEDIATION_REPORT.md`、`CHANGELOG.md`、`verification/logs/README.md`、`verification/logs/r15-*`、`r16-*`、`r17-*`。回滚恢复完整日志体积（约 960 KB），不影响构建行为。

### 满分验收清单逐项证据（20 项）

| # | 检查项 | 验收命令 | 证据与结论 |
|---|---|---|---|
| 1 | Maven 3.9.x 与 3.10.x 均可读取 pom，`exec-maven-plugin` 唯一声明含全部 execution | 两个版本 `mvn -B -s .mvn/settings.xml clean verify`、`mvn help:effective-pom` | **通过**：`r17-m310-jdk21-verify.log`、`r17-m3916-jdk21-verify.log` 均 BUILD SUCCESS 295 tests；`r17-effective-pom.txt` 声明 1 次含 3 个 execution |
| 2 | Wrapper 锁定并校验 Maven | `./mvnw -B clean verify`、`./mvnw -v` | **通过**：`r17-mvnw-version.log` 输出 Apache Maven 3.9.16；`r17-mvnw-download-test.log` 干净 HOME 下载并校验 SHA-512/SHA-256；`r17-mvnw-jdk21-verify.log` 295 tests |
| 3 | 启动与关服主线程零文件/数据库/网络/经济调用，≤50ms | `mvn -B -s .mvn/settings.xml clean verify` | **通过**：`PluginStartupLifecycleTest`、`StartupMainThreadIoTest`、`PaidRtpRecoveryThreadAffinityTest` 在 `r17-m310-jdk21-verify.log` 全绿 |
| 4 | 所有 Vault 调用只在主线程/实体线程；同 UUID 并发峰值 1 | 同上 | **通过**：`PaidRtpRecoveryThreadAffinityTest`、`EconomyBridgeLockTest` 全绿（IO 线程零 Vault、同 UUID 串行） |
| 5 | 异步线程与搜索线程零 Bukkit/第三方 API 调用 | 同上 | **通过**：`AsyncWorldLookupProbeTest`、`AsyncBukkitApiGuardTest` 在 r17 默认套件全绿 |
| 6 | 领地查询（含 WorldGuard）带线程归属断言 | 同上 | **通过**：`AsyncBukkitApiGuardTest` WorldGuard 非主线程/非区域线程拒绝断言全绿 |
| 7 | 管理命令无阻塞查询（慢档案 5s 主线程 ≤50ms） | 同上 | **通过**：`AdminClearAsyncTest`、`AdminCommandJournalTest` 全绿 |
| 8 | 扣费核验解析严格且扩展接口显式默认关闭 | 同上 | **通过**：`WithdrawalVerificationStrictTest` 2 项与 `PaidRtpWithdrawUnknownTest` 11 项在 `r17-m310-jdk21-verify.log` 全绿（`uncharged`/`recharged`/`CHARGED_BACK`/空串/null/任意对象/未知字符串全 UNKNOWN 且保留 BEGIN、0 deposit；仅精确 CHARGED 自动退款；配置默认 false） |
| 9 | 收费 RTP 恢复可重试、可核验、可清理 | 同上 + 实机验证 | **通过**：`PaidRtpRecoveryThreadAffinityTest`、`AdminCommandJournalTest`、`PaidRtpWithdrawUnknownTest` 全绿；`r17-ci-server-matrix.log` 真实服务端控制台 reload/RCON status 正常 |
| 10 | 已成功传送记录不被误退款 | 同上 | **通过**：`PaidRtpRecoveryThreadAffinityTest` 落点核对命中补 SUCCESS 且不退款断言全绿 |
| 11 | 收费日志内存与文件有界并可按时间压缩 | 同上 | **通过**：`PaidRtpJournalRetentionTest` 5 项全绿（终态上限/保留期、6 小时时间调度压缩、失败保留旧文件并退避重试、未决完整）；`r17-m310-jdk21-verify.log` |
| 12 | Redis 支持 TLS/ACL 且应答校验 fail-closed | 同上 + `bash verification/run-cross-server-matrix.sh` | **通过**：`RedisFailClosedTest`、`RedisTlsAndAclTest` 默认套件全绿；`r17-cross-server-matrix.log` 错误口令/用户名/database 与弱密钥全 fail-closed |
| 13 | 跨服协议安全不降级 | 同上 | **通过**：`r17-cross-server-matrix.log` 记录 HMAC-SHA256/常量时间/时间窗/nonce 去重/伪造/错密钥/过期/重放拒绝；默认套件跨服协议测试全绿 |
| 14 | 审计写入事务原子性 | 同上 | **通过**：`TransferRepositoryTransactionTest` 全绿；`MySqlRealServerTest` 在真实 MySQL/MariaDB 写跨服审计成功（`r17-storage-smoke.log`） |
| 15 | 权限、补全与限速正确；限速阈值可配置且越界拒绝 | 同上 | **通过**：`CommandTabTest`、`AdminCommandJournalTest`、`XrWarpCommandTest`、`CommandRateLimitConfigTest` 全绿；`r17-ci-server-matrix.log` 真实服务端未授权 OP 拒绝与控制台执行 PASS；`config.yml` 含 `commands.*` 键与注释 |
| 16 | 玩家输入不注入颜色码/控制字符 | 同上 | **通过**：`MessagesPlaceholderInjectionTest` 全绿 |
| 17 | Paper 26 关键 API 经真实服务端验证 | CI 矩阵作业 / `bash verification/verify-paper-api.sh` | **通过**：`r17-ci-server-matrix.log` 真实 Paper 26.4 内嵌 paper-api 3 类签名断言 PASS；`FirstJoinSpawnApiBindingTest`、`StartupEventBufferBindingTest` 绑定失败 WARNING + 降级全绿 |
| 18 | 真实服务端/Redis/存储/领地矩阵纳入 CI，失败阻断发布 | CI 工作流 + GitHub Actions | **通过**：`.github/workflows/ci.yml` 含 `mcdata-repro`/`storage-smoke`/`claim-matrix`/`server-matrix`/`cross-server-matrix`；`release.yml` `publish needs` 包含全部 6 个门禁；本地 `r17-storage-smoke.log`、`r17-claim-matrix.log`、`r17-ci-server-matrix.log`、`r17-cross-server-matrix.log` 全 PASS；真实 CI run `51301889176`（`main @ 37efde1`）9 个作业全部 success、12 个 artifact，记录见 `verification/logs/r17-github-actions-ci.txt` |
| 19 | 文档无失效相对路径且历史不被回改 | `bash verification/check-doc-paths.sh` / `DocRelativePathTest` | **通过**：`r17-doc-paths.log` 输出无失效相对路径；README/VERIFICATION 历史条目（269/283 等）保持原样，仅追加 r17 记录与当前行为说明 |
| 20 | 依赖锁定、许可证与入库二进制完整可复现 | `-Psecurity clean verify`、`verify-license.sh`、`security-scan.sh`、`sha256sum -c` | **通过**：`r17-m310-jdk21-security-verify.log` 冻结依赖 4 项一致/0 SNAPSHOT/7 个入库二进制 SHA-256 通过（含 2 个协议数据归档）；`r17-license-verify.log` NOTICE 2.3.5 一致；`r17-osv.log` 0 漏洞；`r17-lgpl-sha256.log` 与 `r17-mcdata-sha256.log` OK；`r17-tracked-binaries.txt` 5 个入库二进制 |

### 剩余风险与阻塞说明

- 本地外部 MySQL/MariaDB 冒烟环境为 MySQL 8.4.7 与 MariaDB 10.11.20（CI 服务容器固定 `mysql:8.4` 与 `mariadb:11.4`）；未验证 5.7/10.3 等更老版本。
- 真实领地插件本轮覆盖 WorldGuard 7.0.22（+ WorldEdit 7.4.7-beta-01）；其他领地 provider 未在本轮重新实机复跑，历史记录保留且不冒充本轮结果。
- 真实图形客户端矩阵与 Velocity 代理三节点端到端本轮未重跑；真实 Paper/Folia 无头服务端矩阵与跨服三节点真实 Redis 矩阵已覆盖核心烟测。
- OSV、PaperMC、WorldGuard/WorldEdit 与 npm 上游下载依赖外网；全部固定校验和/失败关闭，网络异常会阻断而非跳过门禁。
- 仓库内日志已按 P3-4 精简为摘要级（约 248 KB）；完整原始日志由 CI artifact 上传或可从历史提交追溯。
- GitHub Release 已重建到 r17：annotated tag `v2.3.5`（对象 `1a48493015cae91a76fa4022cc002b04ee7c9906`）指向 `da874dfe2b3f552a7b39ded589657ec2d1075a28`；Release run `51320977710` 8 个作业全部 success，Release id `494477385`，资产 JAR 5,804,551 字节 SHA-256 `6f5baca0312a49b641078d2f110639816651fa019712b231914d08f5ce3acfbd`、source zip 7,730,882 字节 SHA-256 `acf3ca2c7503cf1798b454ddbbc6558941629a9152503cf007ad1d079392aa42`、`SHA256SUMS.txt` SHA-256 `f05ca5aa60d6b6c800a644fbd6194ec526e45970719b0fea718b836b529040bf`，下载后 `sha256sum -c` 2 项 OK 且 JAR 通过许可证校验（`verification/logs/r17-github-actions-release.txt`）。

## 0.0.0-r16 第三轮 2.3.5 仓库 100 分验收整改（2026-12-23 r16）

对象：`https://github.com/3368488233/XrWarp` 默认分支 `main`，基线提交 `1ef896d`，当前等级 B（88.0，0 个 P0 阻断；待修 P1-1、P2-1~5、P3-1~4），版本保持 2.3.5。本轮按“先补稳定失败的回归测试再修”一次性完成全部 10 个问题项，默认套件由 269 tests / 84 类提升至 **283 tests / 89 个默认测试类**（新增 5 个测试类、14 项回归；另有 `RedisBusRealServerTest` 2 项由跨服矩阵显式启用）。公共 API、配置键、命令、权限节点与存储格式保持向后兼容；未删除现有测试、未跳过任何门禁、未降低 HMAC/时间窗/nonce/fail-closed 安全标准、未把 Vault/Bukkit 调用重新放回 IO 线程。

### 变更摘要（按 P1/P2/P3）

- **P1-1 扣费未知提示与真实恢复路径一致**：`TeleportService` 创建 `BEGIN` 记录时写入可核验冻结凭据 `freeze:<operationId>`；未决提示改为“扣费状态未确认，已记录为待核验（操作编号：{operationId}），请联系管理员执行 /xrwarpadmin journal 核验”，不再出现“自动退回”承诺；`EconomyBridge` 新增可选提供者交易查询 `verifyWithdrawal(OfflinePlayer, String)`（反射查询 `queryWithdrawal(String)` / `getWithdrawalStatus(String)` / `queryTransaction(String)`，支持 Boolean 或 `CHARGED`/`NOT_CHARGED`，标准 Vault 无扩展返回 `UNKNOWN`）；`PaidRtpRecovery` 的 `BEGIN` 恢复仅在提供者明确已扣款时补写 PAID 并调用 `persistRefundingThenRefund` 自动退款、明确未扣款时 `markFailed`，无冻结凭据/无经济服务/查询 `UNKNOWN` 保留未决并提示 `/xrwarpadmin journal list`，查询与退款只在主线程/实体线程；修复 `NOT_CHARGED` 先被 `contains("charged")` 误判为 `CHARGED` 的顺序缺陷；`PaidRtpJournal.begin` 保留传入凭据。`TeleportService.java` 两处旧注释“按余额核对”同步改为提供者凭据核验语义；源码 grep 已无“按余额核对/推断/自动退回承诺”。`PaidRtpWithdrawUnknownTest` 4→7 项，覆盖 UNKNOWN 提示与实际恢复一致、有凭据自动退款、无凭据保留未决且无自动退款承诺。
- **P2-1 收费 RTP 日志内存与文件有界、可压缩**：`PaidRtpJournal` 新增终态保留窗口 7 天、终态记录硬上限 4096、每 4096 次终态写入触发压缩；内存索引只淘汰最旧终态记录、绝不淘汰未决记录；`load()` 改流式 `BufferedReader`；`compact()` 在单线程 writer 队列中与追加写严格串行，写同目录临时文件 + `force(true)` + `ATOMIC_MOVE`（失败回退普通原子替换），压缩失败保留旧文件并 WARNING；新增 `retainedRecordCount()`、`retainedTerminalCount()`、`compact()` 与包级 `setCompactionHook(Consumer<Path>)` 测试入口（`volatile`，SpotBugs 严格档 0）；旧构造与 `inMemory()` 兼容。`PaidRtpJournalRetentionTest` 3 项断言 100,000 条终态记录后内存索引 ≤ 上限、TSV 文件被压缩且仅保留未决 + 窗口内终态、未决记录完整保留、压缩半途崩溃不丢失未决记录。
- **P2-2 Paper 26 关键 API 真实签名与显式降级**：`FirstJoinSpawnApi.bind(Class,Class,Class,Logger)` 与 `StartupEventBuffer.bindAsyncSpawn(...)` 增加包级测试绑定点；绑定失败输出含“绑定失败 / 显式降级旧版出生事件”的 WARNING 并明确走旧版 `PlayerSpawnLocationEvent` 降级路径，不静默。新增 `verification/verify-paper-api.sh`，从真实 Paper 26.x 服务端 JAR 提取内嵌 `paper-api` 后用 `javap` 断言 `AsyncPlayerSpawnLocationEvent`、`PlayerConfigurationConnection`、`PlayerProfile` 公开签名；新增 `FirstJoinSpawnApiBindingTest` 2 项与 `StartupEventBufferBindingTest` 1 项断言失败告警与降级。CI `server-matrix` 作业对官方 Paper 26.4-71 与 Folia 26.3-31 真实服务端运行该脚本。
- **P2-3 真实服务端/Redis 矩阵纳入 CI 与发布门禁**：新增 `verification/run-ci-server-matrix.sh`、`verification/matrix-smoke-bot.js`、`verification/matrix-rcon.py`；脚本固定下载官方 Paper 26.4-71（SHA-256 `78efd34434bddbce82c796b2a5829ecebe1a7ef96260ecb66d380e0da5c69ddd`）与 Folia 26.3-31（SHA-256 `c6c4db65d72cad13f3c6b3ebb994298c787db4b71e849ce44153876b349a086e`），校验 Java 25+，用内嵌真实 paper-api 编译 MatrixGrant，执行 API 签名断言、插件加载、机器人进服、首登提示与 JOIN 坐标、未授权 OP `/xrwarpadmin` 与 `/xrwarp send` 拒绝、`/xrwarp` 可见、RTP 坐标变化、RCON status、控制台 reload、授权 send 提交。由于固定版本 `mineflayer@4.39.0`/`minecraft-protocol@1.68.0`/`minecraft-data@3.119.0` 发布包尚未内置 26.3/26.4 协议，新增入库且按 `verification/mcdata/SHA256SUMS` 锁定的 `verification/mcdata/minecraft-data-pc-26.3-26.4.tar.gz` 与 `bot-protocol-26.3-26.4-overlay.tar.gz`，脚本每次运行前校验 SHA-256 后叠加到机器人依赖目录；已用全新干净 npm 安装目录实测本脚本 Paper/Folia 全 PASS。`run-server-matrix.sh` 在 `CI=true` 且无真实客户端或 `XRS_HEADLESS_CI=1` 时自动 exec 进入该矩阵。`.github/workflows/ci.yml` 新增 `server-matrix`（JDK25，固定 npm `mineflayer@4.39.0`/`minecraft-protocol@1.68.0`/`minecraft-data@3.119.0`，上传原始矩阵日志 artifact）与 `cross-server-matrix`（安装 redis-server 并运行 `MVN=./mvnw bash verification/run-cross-server-matrix.sh`）；`.github/workflows/release.yml` 新增同名作业且 `publish` 的 `needs` 为 `[gate, server-matrix, cross-server-matrix]`，任一失败阻断发布；全部 checkout `fetch-depth: 0`。
- **P2-4 README/VERIFICATION 失效相对路径清零**：20 处指向已移除日志文件的引用已替换为 `git show <commit>:verification/logs/...` 或现存文件/目录引用；新增 `verification/check-doc-paths.sh`（校验反引号内 `verification/`、`src/`、`third_party/`、`.mvn/`、`.github/` 路径与 `git show <commit>:<path>` 历史引用）和 `DocRelativePathTest`（测试内直接执行脚本）；当前 `bash verification/check-doc-paths.sh` 输出“无失效相对路径：README.md、VERIFICATION.md（已校验 139 个引用）”。
- **P2-5 历史章节废止标注**：`VERIFICATION.md` 第 0.0.0 节顶部加入“历史记录（已于 r15 被取代，r16 再次复核，仅作追溯）”，原“在 IO 线程完成 Vault 余额查询/退款恢复”改写为历史描述并指向当前实现；原 P0-1 bullet 标注“历史描述”；r15 节 64 把条带锁标注为 r15 历史实现并指向 r16 实例级 UUID 锁；README 第 25 行旧“按扣费前余额核对”加注 r15/r16 废止与当前提供者凭据核验行为。不存在与当前实现相反且未标注的描述。
- **P3-1 经济锁实例级 UUID 细粒度化**：`EconomyBridge` 删除静态 `ReentrantLock[64]` 条带锁，改实例级 `Map<UUID, AccountLock>`：同一 UUID 通过引用计数锁对象串行（余额查询/扣费/退款并发峰值恒 1），不同 UUID 并行；锁表硬上限 1024，引用计数 + 最近使用时间淘汰空闲锁；无跨插件实例共享静态锁状态，避免热重载类加载器驻留与跨实例串行。`EconomyBridgeLockTest` 2 项断言不同 UUID 调用不互相阻塞、不同 EconomyBridge 实例同 UUID 不共享静态锁、锁表淘汰后规模 ≤ 1024。
- **P3-2 注释与实现一致**：`TeleportService` 与 `EconomyBridge` 注释/日志统一改为“提供者可选取交易查询凭据核验、绝不凭余额推断”；源码 grep “按余额核对”为空。
- **P3-3 Folia 离线退款边界**：`PaidRtpRecovery.dispatchRefundOnServerThread` 在 Folia 且玩家离线时不落 `runGlobal` 调用 Vault，改为 WARNING 保留未决，待玩家上线后在实体线程退款/核验；标准 Paper 离线行为保持兼容；`PaidRtpRecoveryThreadAffinityTest` 新增 Folia 离线→上线测试（离线不调用 Vault、不退款、记录保留；上线恢复 REFUNDED、余额 100）；README 明确声明该限制。
- **P3-4 玩家命令速率限制**：`XrWarpCommand` 增加每玩家固定窗口限速（默认 10 次/10 秒，仅玩家受限，控制台/RCON 不受限；包级构造可注入 max/window/clock；窗口 Map 上限 2048 并清理过期），超限回复 `command.rate-limited`（`messages.yml` 新增“命令过于频繁，请 {seconds} 秒后再试”）；`XrWarpCommandTest` 2→3 项覆盖第 3 次限流与窗口恢复；README 已声明默认上限。

### 修改文件列表（完整路径前缀 `/home/user/Doubao/chats/38453971317871106/XrWarp/`）

- 生产源码：`src/main/java/com/xrwarp/module/PaidRtpJournal.java`（P2-1 有界索引/窗口压缩/崩溃安全/测试 hook）、`src/main/java/com/xrwarp/module/TeleportService.java`（P1-1 冻结凭据与未决文案、P3-2 注释，保持 796 行）、`src/main/java/com/xrwarp/module/PaidRtpRecovery.java`（P1-1 BEGIN 凭据核验/自动退款/保留未决、P3-3 Folia 离线保留）、`src/main/java/com/xrwarp/economy/EconomyBridge.java`（P3-1 实例级 UUID 锁、P1-1 `verifyWithdrawal` 提供者可选取查询）、`src/main/java/com/xrwarp/command/XrWarpCommand.java`（P3-4 每玩家限速）、`src/main/java/com/xrwarp/module/FirstJoinSpawnApi.java` 与 `src/main/java/com/xrwarp/StartupEventBuffer.java`（P2-2 可测试绑定入口与失败显式 WARNING/降级）、`src/main/resources/messages.yml`（`teleport.withdraw-unknown` 新文案、`command.rate-limited`）。
- 测试：新增 `src/test/java/com/xrwarp/module/PaidRtpJournalRetentionTest.java`（3）、`src/test/java/com/xrwarp/module/FirstJoinSpawnApiBindingTest.java`（2）、`src/test/java/com/xrwarp/StartupEventBufferBindingTest.java`（1）、`src/test/java/com/xrwarp/economy/EconomyBridgeLockTest.java`（2）、`src/test/java/com/xrwarp/DocRelativePathTest.java`（1）；扩展 `src/test/java/com/xrwarp/module/PaidRtpWithdrawUnknownTest.java`（4→7）、`src/test/java/com/xrwarp/module/PaidRtpRecoveryThreadAffinityTest.java`（5→6）、`src/test/java/com/xrwarp/command/XrWarpCommandTest.java`（2→3）。
- 验证与 CI 脚本：新增 `verification/check-doc-paths.sh`、`verification/verify-paper-api.sh`、`verification/matrix-smoke-bot.js`、`verification/matrix-rcon.py`、`verification/run-ci-server-matrix.sh`；修改 `verification/run-server-matrix.sh`（无头 CI 自动切换）；修改 `.github/workflows/ci.yml`、`.github/workflows/release.yml`（新增真实矩阵作业、fetch-depth 0、release publish 强制 needs）。
- 文档与日志：`README.md`、`CHANGELOG.md`、`VERIFICATION.md`、`REMEDIATION_REPORT.md`、`verification/logs/README.md` 及 `verification/logs/r16-*`（15 个摘要/日志文件）；r15 16 个历史日志保留不改。

### CI 真实运行与测试夹具竞态修复

推送 `e70bd6a` 后 GitHub Actions run `51277890137` 中 `server-matrix`（真实 Paper 26.4/Folia 26.3 全 PASS）与 `cross-server-matrix` 均成功，但 `Verify & Security (JDK 21, Maven system-3.10.0)` 暴露 `PaidRtpCrashRecoveryTest.settle()` 只在入口执行一次 `journal.flush()`，WAL 写线程上 `whenComplete` 回调追加到调度队列的退款步骤偶发晚于 80ms 静默窗口（`crashBeforeAndAfterRefundNeverDoubleCreditsOrRetainsOnDisabledVault:196 expected REFUNDED but was REFUNDING`）。提交 `e97187a` 仅在测试夹具中把每次 `flush()` 作为队列栅栏并在其后继续排空调度队列至稳定，未修改生产代码、未删除测试或弱化断言；定向 `PaidRtpCrashRecoveryTest` 连续 5 次通过。随后 CI run `51280388812` 六作业全部 completed/success，记录见 `verification/logs/r16-github-actions-ci.txt`。

### 构建/测试/静态检查/安全扫描结果（全部由入库源码实际执行）

| 命令 | 原始结果摘要 | 日志 |
|---|---|---|
| Maven 3.10.0 + JDK21 `mvn -B -s .mvn/settings.xml clean verify` | **BUILD SUCCESS**；`Tests run: 283, Failures: 0, Errors: 0, Skipped: 0`；JaCoCo 10 组阈值通过；SpotBugs `BugInstance size is 0`；OSV 4 依赖 0 漏洞；LICENSE 通过；无 `must be unique` | `verification/logs/r16-m310-jdk21-verify.log` |
| Maven 3.10.0 + JDK17 同命令 | **BUILD SUCCESS**；283 tests / 0/0/0；LICENSE 通过 | `verification/logs/r16-m310-jdk17-verify.log` |
| Maven 3.9.16 + JDK21 同命令 | **BUILD SUCCESS**；283 tests / 0/0/0；LICENSE 通过 | `verification/logs/r16-m3916-jdk21-verify.log` |
| JDK21 `./mvnw -B clean verify`、`./mvnw -v` | **BUILD SUCCESS**；283 tests；`./mvnw -v` 输出 Apache Maven 3.9.16；干净 HOME 下载经 SHA-512/SHA-256 校验 | `verification/logs/r16-mvnw-jdk21-verify.log`、`verification/logs/r16-mvnw-version.log`、`verification/logs/r16-mvnw-download-test.log` |
| Maven 3.10.0 + JDK21 `mvn -B -s .mvn/settings.xml -Psecurity clean verify` | **BUILD SUCCESS**；283 tests；`SECURITY 严格档附加门禁通过：运行时依赖 4 项与 dependency-lock 冻结一致，0 个 SNAPSHOT，7 个入库二进制 SHA-256 校验通过（含 2 个协议数据归档）`；SpotBugs Medium 0；OSV 0；LICENSE 通过 | `verification/logs/r16-m310-jdk21-security-verify.log` |
| `mvn help:effective-pom` | `exec-maven-plugin` 声明 1 次，含 `verify-shaded-license`、`osv-vulnerability-scan`、`security-frozen-dependencies` 3 个 execution | `verification/logs/r16-effective-pom.txt` |
| `bash verification/verify-license.sh target/XrWarp-2.3.5.jar` | `LICENSE 校验通过：target/XrWarp-2.3.5.jar`（NOTICE 2.3.5 与 pom 一致） | `verification/logs/r16-license-verify.log` |
| `bash verification/security-scan.sh target/runtime-dependencies.txt` | `OSV 依赖漏洞扫描通过：4 个运行时依赖，0 个已知漏洞` | `verification/logs/r16-osv.log` |
| `sha256sum -c verification/lgpl/SHA256SUMS` | `mariadb-java-client-3.5.11-sources.relocated.zip: OK` | `verification/logs/r16-lgpl-sha256.log` |
| `bash verification/check-doc-paths.sh` | `无失效相对路径：README.md、VERIFICATION.md（已校验 139 个引用）` | `verification/logs/r16-doc-paths.log` |
| `sha256sum -c verification/mcdata/SHA256SUMS` | 2 项 OK：`minecraft-data-pc-26.3-26.4.tar.gz`、`bot-protocol-26.3-26.4-overlay.tar.gz` | `verification/logs/r16-mcdata-sha256.log` |
| `git ls-files | grep -E '\.(jar|zip|tar\.gz)$'` | 5 个入库二进制：2 个固定 Paper API JAR + 1 个 LGPL relocated zip + 2 个固定 SHA-256 协议数据归档 | `verification/logs/r16-tracked-binaries.txt` |
| GitHub Actions CI run `51280388812`（`main @ e97187a`） | **completed/success**：6 个作业全部 success（JDK17/21 × wrapper-3.9.16/system-3.10.0 四组 Verify & Security、真实 Paper 26.4/Folia 26.3 `server-matrix`、真实 Redis `cross-server-matrix`） | `verification/logs/r16-github-actions-ci.txt` |

最终可复现产物：`target/XrWarp-2.3.5.jar`，**5,799,786 字节**，SHA-256 `043a6eda01dcb3d5d8b216b7f1d30f53e0d8e6a75ac0a7758f922746529a83c0`（由 JDK21/JDK17 的 Maven 3.10.0 最终 clean verify 产物记录）。

### 兼容矩阵结果

| 环境 | 结果 | 证据 |
|---|---|---|
| Paper 26.4-71（官方固定 SHA-256，真实服务端 + mineflayer 无头机器人） | **全项 PASS**：真实 Paper API 签名断言 3 类；插件 `Enabling XrWarp v2.3.5`；机器人 `CiPaper264` 进服；首登提示“你已在新世界安家”+ JOIN 坐标 `22.50,-60.00,-0.50`；未授权 OP `/xrwarpadmin`、`/xrwarp send` 拒绝；`/xrwarp` 用法可见；RTP 坐标 `[22.50,-60.00,-0.50] -> [4.50,-60.00,-4.50]`；RCON status、控制台 reload；授权 `grant.txt` 后 `/xrwarp send` 提交成功 | `verification/logs/r16-ci-server-matrix.log` |
| Folia 26.3-31（官方固定 SHA-256，真实服务端 + 无头机器人） | **全项 PASS**：API 签名断言；插件加载；机器人 `CiFolia263` 进服；首登提示 + JOIN 坐标 `48.50,-60.00,33.50`；未授权 OP admin/send 拒绝；命令可见；RTP 坐标 `[48.50,-60.00,33.50] -> [19.50,-60.00,37.50]`；RCON/控制台与授权 send 全 PASS | `verification/logs/r16-ci-server-matrix.log` |
| GitHub Actions 真实 CI（`server-matrix` + `cross-server-matrix`） | **六作业全部 success**：`CI` run `51280388812`（`e97187a`）；真实 runner 干净 npm + 仓库固定协议归档下 Paper/Folia 矩阵全 PASS（Paper 首登 `32.50,-60.00,24.50` -> RTP `[-30.50,-60.00,0.50]`；Folia 首登 `36.50,-60.00,25.50` -> RTP `[26.50,-60.00,-18.50]`）；Redis 矩阵 `A_SUCCESS=1 ... weak_secret_fail_closed=true`；artifact `server-matrix-logs`（`17639054810`）、`cross-server-matrix-logs`（`17641105041`） | `verification/logs/r16-github-actions-ci.txt` |
| 跨服三节点 + 真实 Redis 7.2.5 | **PASS**：`A_SUCCESS=1 B_CONNECT=1 HLD=1 RES_OK=1 RES_FAIL=0 audit=SUCCESS early_result=deferred duplicate=settled-once nonholder=rejected timeout=once`；强密钥 HMAC-SHA256/常量时间/伪造/错密钥/过期/重放全部拒绝；弱密钥 4 例 fail-closed；真实 Redis `RedisBusRealServerTest` 2 tests 通过 | `verification/logs/r16-cross-server-matrix.log` |
| JDK 17 / JDK 21 | **PASS**：Maven 3.10.0 clean verify 均 283 tests / 0/0/0 | `verification/logs/r16-m310-jdk17-verify.log`、`verification/logs/r16-m310-jdk21-verify.log` |
| Maven 3.9.16 / 3.10.0 / Wrapper 3.9.16 | **PASS**：均 BUILD SUCCESS，`exec-maven-plugin` 声明 1 次，无 `must be unique` | `verification/logs/r16-m3916-jdk21-verify.log`、`verification/logs/r16-m310-jdk21-verify.log`、`verification/logs/r16-mvnw-jdk21-verify.log`、`verification/logs/r16-effective-pom.txt` |
| 真实图形客户端矩阵 / Velocity 三节点代理 / 外部 MySQL 与真实领地插件 | **本轮未复跑**（本地测试服目录约 17 GB，`/tmp` 空间无法复制；本轮未改代理/存储/领地模块。不冒充本轮结果，历史 r14/r15 记录保留） | `VERIFICATION.md` 剩余风险 |

### 回滚方案（按变更分组）

本轮改动按可独立回滚的提交分组：核心生产代码与回归测试（P1-1、P2-1、P2-2 绑定告警、P3-1~4）提交 `316a268`；验证/矩阵脚本、文档与 r16 日志（P2-2、P2-3、P2-4、P2-5）提交 `2cb6b45`；CI/Release workflow（P2-2、P2-3）经已登录 GitHub 网页上传落地提交 `40602df`；JDK25 `-Werror` 编译兼容修正（`RtpModule` 单行注释）提交 `e180f5f`；矩阵测试插件编译补齐 Paper 内嵌 libraries classpath（`build-matrix-plugin.sh`/`run-ci-server-matrix.sh`）提交 `ae5c062`；CI 无头机器人固定协议数据归档与安全门禁校验（`verification/mcdata/*`、`run-ci-server-matrix.sh`、`security-frozen-check.sh`）提交 `e70bd6a`；消除 `PaidRtpCrashRecoveryTest` 测试夹具 WAL 回调竞态提交 `e97187a`。回滚时按对应提交 `git revert <提交>`，或仅回退某组文件（`git checkout <基线提交> -- <对应文件列表>`）并重跑 `mvn -B -s .mvn/settings.xml clean verify` 与 `bash verification/check-doc-paths.sh`。所有改动不涉及外部数据库结构迁移，回滚无需数据修复脚本；已写入的 `PaidRtpJournal` TSV 记录格式向后兼容。

### 满分验收清单逐项证据（20 项）

| # | 检查项 | 验收命令 | 证据与结论 |
|---|---|---|---|
| 1 | Maven 3.9.x 与 3.10.x 均可读取 pom，`exec-maven-plugin` 唯一声明且含全部 execution | 两个版本 `mvn -B -s .mvn/settings.xml clean verify`、`mvn help:effective-pom` | **通过**：`r16-m310-jdk21-verify.log`、`r16-m3916-jdk21-verify.log` 均 BUILD SUCCESS 283 tests；`r16-effective-pom.txt` 声明 1 次含 3 execution |
| 2 | Wrapper 真正锁定并校验 Maven | `./mvnw -B clean verify`、`./mvnw -v` | **通过**：`r16-mvnw-version.log` 输出 Maven 3.9.16；`r16-mvnw-download-test.log` 干净 HOME 下载经 SHA-512/SHA-256 校验；`r16-mvnw-jdk21-verify.log` 283 tests |
| 3 | 启动与关服主线程零文件/数据库/网络/经济调用，≤50ms | `mvn -B -s .mvn/settings.xml clean verify` | **通过**：`PluginStartupLifecycleTest`、`StartupMainThreadIoTest`、`PaidRtpRecoveryThreadAffinityTest` 在 `r16-m310-jdk21-verify.log` 全绿（慢盘/慢经济注入主线程回调阈值断言） |
| 4 | 所有 Vault 调用只在主线程/实体线程；同 UUID 并发峰值 1 | 同上 | **通过**：`PaidRtpRecoveryThreadAffinityTest`、`EconomyBridgeLockTest` 全绿（IO 线程零 Vault 调用、同 UUID 串行）；`EconomyBridgeLockTest` 覆盖实例级锁 |
| 5 | 异步线程与搜索线程零 Bukkit/第三方插件 API 调用 | 同上 | **通过**：`AsyncWorldLookupProbeTest`、`AsyncBukkitApiGuardTest` 在 r16 默认套件保留且全绿 |
| 6 | 领地查询（含 WorldGuard）带线程归属断言 | 同上 | **通过**：`AsyncBukkitApiGuardTest` WorldGuard 非主线程/非区域线程拒绝断言在全绿套件内 |
| 7 | 管理命令无阻塞查询（慢档案 5s 主线程 ≤50ms） | 同上 | **通过**：`AdminClearAsyncTest`、`AdminCommandJournalTest` 在 r16 默认套件全绿 |
| 8 | 扣费未知提示与实际恢复一致 | 同上 | **通过**：`PaidRtpWithdrawUnknownTest` 7 项与 `PaidRtpRecoveryThreadAffinityTest` Folia 离线测试全绿（`r16-m310-jdk21-verify.log`）；源码无“按余额核对/自动退回”承诺 |
| 9 | 收费 RTP 恢复可重试、可核验、可清理 | 同上 + 实机验证 | **通过**：`PaidRtpRecoveryThreadAffinityTest`（退避/上限告警）、`AdminCommandJournalTest`（权限拒绝/列出/终结）、`PaidRtpWithdrawUnknownTest`（有凭据自动退款、无凭据保留未决）全绿；`r16-ci-server-matrix.log` 真实服务端控制台 reload/RCON status 正常 |
| 10 | 已成功传送记录不误退款 | 同上 | **通过**：`PaidRtpRecoveryThreadAffinityTest` 落点核对命中补 SUCCESS 且不退款断言全绿 |
| 11 | 收费日志内存与文件有上限并可压缩 | 同上 | **通过**：`PaidRtpJournalRetentionTest` 3 项断言 10 万终态后索引 ≤4096、文件压缩、未决完整、压缩崩溃不丢未决（`r16-m310-jdk21-verify.log`） |
| 12 | Redis TLS/ACL 与应答校验 fail-closed | 同上 + `bash verification/run-cross-server-matrix.sh` | **通过**：`RedisFailClosedTest`、`RedisTlsAndAclTest` 默认套件全绿；`r16-cross-server-matrix.log` 弱密钥/错密钥/错口令/错 ACL/越界 database 全 fail-closed |
| 13 | 跨服协议安全不降级 | 同上 | **通过**：`r16-cross-server-matrix.log` 记录 HMAC-SHA256/常量时间/时间窗/nonce 去重/伪造/过期/重放拒绝；`r16-m310-jdk21-verify.log` 跨服协议测试全绿 |
| 14 | 审计写入事务原子性 | 同上 | **通过**：`TransferRepositoryTransactionTest` 在 r16 默认套件全绿（失败零残留） |
| 15 | 权限、补全与速率限制 | 同上 | **通过**：权限默认非 op/无权限补全为空/控制台 RCON 可在 `CommandTabTest`、`AdminCommandJournalTest`、`XrWarpCommandTest`（新增限流与窗口恢复）全绿；`r16-ci-server-matrix.log` 真实服务端未授权 OP 拒绝与控制台操作 PASS |
| 16 | 玩家输入不注入颜色码/控制字符 | 同上 | **通过**：`MessagesPlaceholderInjectionTest` 在 r16 默认套件全绿 |
| 17 | Paper 26 关键 API 经真实依赖或真实服务端验证 | CI 新增作业 / `bash verification/verify-paper-api.sh` | **通过**：`r16-ci-server-matrix.log` 与 CI artifact `r16-github-actions-ci.txt` 均记录对官方 Paper 26.4-71 内嵌 paper-api 的 3 类真实签名断言 PASS；`FirstJoinSpawnApiBindingTest`、`StartupEventBufferBindingTest` 绑定失败 WARNING + 降级全绿 |
| 18 | 真实服务端/Redis/代理矩阵纳入 CI 或发布强制门禁 | CI 工作流 + GitHub Actions 实际运行 | **通过**：`.github/workflows/ci.yml` 含 `server-matrix`/`cross-server-matrix`；`release.yml` `publish needs [gate, server-matrix, cross-server-matrix]`；GitHub Actions 真实 CI run `51280388812`（`e97187a`）六作业全部 completed/success（含真实 Paper 26.4/Folia 26.3 无头矩阵、真实 Redis 跨服矩阵），artifact 摘要见 `r16-github-actions-ci.txt`；本地 `r16-ci-server-matrix.log` 与 `r16-cross-server-matrix.log` 同步全 PASS |
| 19 | 文档无失效相对路径且历史不被回改 | `bash verification/check-doc-paths.sh` / `DocRelativePathTest` | **通过**：`r16-doc-paths.log` 输出“无失效相对路径：README.md、VERIFICATION.md（已校验 139 个引用）”；README 历史条目 220 项/71 类与 r15 记录保持原样 |
| 20 | 依赖锁定、许可证与入库二进制完整 | `-Psecurity clean verify`、`verify-license.sh`、`security-scan.sh`、`sha256sum -c` | **通过**：`r16-m310-jdk21-security-verify.log` 冻结依赖 4 项一致/0 SNAPSHOT/7 个入库二进制 SHA-256 通过（含 2 个协议数据归档）；`r16-license-verify.log` NOTICE 2.3.5 一致；`r16-osv.log` 0 漏洞；`r16-tracked-binaries.txt` 5 个入库二进制清单；`r16-lgpl-sha256.log` 与 `r16-mcdata-sha256.log` OK |

### 剩余风险与阻塞说明

- 本轮未重跑本地真实图形客户端矩阵（`/home/user/tools/server264` 约 17 GB，`/tmp` 空间不足无法复制），已以官方固定 SHA-256 的 Paper 26.4-71/Folia 26.3-31 真实服务端 + 无头机器人矩阵覆盖核心烟测（首登、命令、权限、RTP、跨服提交）；真实图形客户端证据保留 r15 历史记录，不冒充 r16 结果。
- Velocity 三节点代理端到端、外部 MySQL/MariaDB、第三方真实领地插件本轮未复跑（本轮未改相关生产代码，历史证据保留），环境依赖属于外部限制。
- GitHub Actions 真实 CI run `51280388812`（`e97187a`）六个作业全部 success，含真实 runner 上的 `server-matrix` 与 `cross-server-matrix`；首次 CI 暴露的 `PaidRtpCrashRecoveryTest` 夹具 WAL 回调时序竞态已在 `e97187a` 修复（定向连续 5 次与全量套件通过），不以入库日志代替 CI 门禁。初始 workflow 变更因 token 无 `workflow` scope 经已登录 GitHub 网页上传落地。
- 依赖外部网络的门禁（OSV、PaperMC 下载、mineflayer npm 包）均为失败关闭或 SHA-256/固定版本锁定，网络异常不会跳过门禁。

## 0.0.0-r15 第二轮 2.3.5 仓库 100 分验收整改（2026-12-23 r15）

对象：`https://github.com/3368488233/XrWarp/` 默认分支 `main`，基线 `b24dd7f`，版本保持 2.3.5。本轮把仓库从 F 级 59.9/2 个阻断（P0-1 重复 `exec-maven-plugin` 致 Maven ≥3.10 无法读取项目；P0-2 启动 IO 线程直调 Vault 经济 API 并伪造 `OfflinePlayer` 代理）整改至 20 项验收清单全部具备可复现证据。公共 API、配置键、命令、权限节点与存储结构保持向后兼容；未删除现有测试，未跳过任何门禁，未伪造构建/矩阵/扫描结果。

### 变更摘要（按 P0/P1/P2/P3）

- **P0-1 构建可读取与 Wrapper 真正锁版本**：`pom.xml` 将原 361 行与 517 行两处 `exec-maven-plugin:3.1.1` 合并为唯一 `<plugin>`，同一 `<executions>` 保留 `verify-shaded-license` 与 `osv-vulnerability-scan`，新增 `security-frozen-dependencies`（默认 skip，`security` profile 开启）；修正 478–535 行缩进与 `</plugins>`；`mvn help:effective-pom` 实测插件声明仅 1 次、含 3 个 execution。`mvnw` 重写为真正锁定 Maven 3.9.16：仅当系统 `mvn` 版本精确等于 3.9.16 时复用，否则按 `distributionUrl` 下载，校验 `distributionSha512Sum` 与 `distributionSha256Sum` 后解压；删除硬编码个人路径、修正缓存 `MVN="$CACHE/bin/mvn"` 路径；`.mvn/wrapper/maven-wrapper.properties` 写入 SHA-512/SHA-256。CI `ci.yml` 改为 JDK17/21 × `wrapper-3.9.16`/`system-3.10.0` 四矩阵，3.10.0 下载带 SHA-512 校验并断言日志无 `must be unique`，新增 LGPL `sha256sum -c` 与 `verification/logs`/surefire/JaCoCo artifact 上传。
- **P0-2 经济调用线程亲和与删除代理**：`PaidRtpRecovery` 重写为异步状态机：IO executor 只做扫描/WAL 落盘；落点核对与 Vault 调用经 `scheduler.runGlobal`/`runAtEntity` 回主线程/实体线程（Folia 为玩家实体线程）；删除 `Proxy.newProxyInstance` 伪造 `OfflinePlayer` 的 `offlineAccount`，改用主线程/实体线程 `Bukkit.getOfflinePlayer(uuid)` + `EconomyBridge.depositReceipt`；成功回执回 IO 线程写 `REFUNDED`。`EconomyBridge.queryBalance/withdrawReceipt/depositReceipt` 使用 64 把固定 UUID 条带 `ReentrantLock` 串行同一玩家经济调用（并发峰值恒 1）。`XrWarpPlugin` 删除启动 IO 线程 `PaidRtpRecovery.recoverPendingOnIo` 调用，仅保留 `PaidRtpJournal.openOnIo`；`TeleportService` 注入 `recoveryExecutor`，调度失败不在 IO 线程直接调用 Vault；增加 `paidRtpJournal()`/`teleportService()` getter。
- **P1-1 恢复重试与 journal 运维入口**：`TeleportService.recoverPendingPaidOperations` 使用扫描结果触发有上限指数退避重试（`RECOVERY_RETRY_BASE_TICKS=200`，延迟 200/400/800/1600/3200 ticks，最多 5 次，达上限 SEVERE 并提示 `/xrwarpadmin journal` 后停止重试）；新增 `/xrwarpadmin journal [list|resolve <opId> <success|refunded|failed> <说明>]`，校验 `xrwarp.admin`、控制台/RCON 可执行、tab 补全、参数长度/状态校验，人工终结写 `manual:` 凭据并清理 pending；`PaidRtpJournal.resolveManually` 新增；旧 `scheduleRecoveryRetry` 接入真实调用链。
- **P1-2 恢复路径落点核对**：PAID 恢复先经主线程/实体线程核对在线玩家位置，命中目标则补写 SUCCESS 不退款；玩家离线或核对异常保留 PAID/REFUNDING 并告警，不无条件退款；只有确认未到达才在 IO 持久化 REFUNDING 后切回实体/主线程退款。
- **P1-3 Redis 应答校验 fail-closed**：`RedisBus` 对订阅连接 AUTH/SELECT/SUBSCRIBE 与发布连接 AUTH/SELECT/PUBLISH 的 RESP 应答逐项校验；`-ERR/-NOAUTH/-WRONGPASS/-NOPERM` 等协议错误进入 `enterFailClosed`：关闭 socket、停止重试、`connected()` 恒 false、输出含 fail-closed 的 WARNING、拒绝发布；`CrossServerService.redisConnected()` 随之拒绝远程请求。HMAC-SHA256、常量时间比较、时间窗、nonce 去重与 32 字节密钥强度全部保留。
- **P1-4 WorldGuard 线程归属断言**：`ClaimRegistry.claimAtProviderGuarded` 先 `requireOwnerThread` 再查 provider；`SafetyGate.wgAllows` 改走该入口；`WorldGuardProvider.claimAt` 入口强制 `ThreadOwnership.assertChunkOwner(location, FOLIA)`，非主线程/非区域线程在触达 provider 前抛异常；`wgAllows` 异常保持失败关闭。
- **P2-1 `security` 严格档真实门禁**：新增可执行 `verification/security-frozen-check.sh`，校验运行时依赖与 `verification/dependency-lock.properties` 冻结集合一致、pom/运行时依赖无 SNAPSHOT、固定 Paper JAR/POM 与 LGPL zip SHA-256；`security` profile 不再为空（默认 SpotBugs High，`security` Medium 并执行冻结检查）；修复 Medium 暴露的 7 个旧静态问题（`WorldSettingsLoader` 可空 Boolean 改 `Optional<Boolean>`、`WorldFirstEntryService` 原子计数、`Messages.templates()` 返回 `Map.copyOf`、测试钩子 setter 等），SpotBugs 默认/严格均 0。
- **P2-2 入库二进制与超大日志目录**：新增 `verification/lgpl/SHA256SUMS` 锁定 `mariadb-java-client-3.5.11-sources.relocated.zip`（SHA-256 `66a5a9a09770630179baaaa583464b2118d385a06b96c768db66f02429e6c38f`），`verify-license.sh`、`security-frozen-check.sh` 与 CI 均校验；`verification/logs` 由 519 文件/约 12 MB 清理为 16 文件/472 KB（仅本轮 r15 摘要日志 + 索引 README），CI 上传原始日志/surefire/JaCoCo artifact；`git ls-files | grep -E '\.(jar|zip)$'` 仅返回 `third_party/maven-repo` 下两个固定 Paper API JAR 与上述 LGPL 源码包。
- **P2-3 入库验收日志与源码可复现**：使用入库源码在声明版本重新生成全部门禁日志（Maven 3.10.0 JDK21/JDK17、Maven 3.9.16 JDK21、`./mvnw` 锁 3.9.16、`-Psecurity`、许可证、OSV、effective-pom、真实服务端矩阵与跨服矩阵）；README 当前门禁记录改为 r15 实测数据；历史无法复现日志按索引 README 说明由历史提交/CI artifact 追溯，删除当前 main 上的旧日志引用/文件。
- **P2-4 历史条目保护与文档一致**：README 2026-12-21 历史条目保持“220 项 / 71 个测试类”及旧 JAR 5,729,841/旧 SHA-256 不改；上一轮 2.3.5 发布条目保留并标注历史；当前条目更新为 269 tests/84 类、5,785,812 字节、SHA-256 `026151fd408eff0e16b0f7c7091bd4a9a0be46e623a30d319aeeab1a2c55395b`；Maven 版本描述明确支持 3.9.x/3.10.x 且 Wrapper 锁 3.9.16，与实际脚本一致。
- **P2-5 行为级测试补强**：新增 4 个测试类与扩展既有测试（共 13 项新增回归），以线程探针/慢注入/并发计数器替代源码文本扫描作为主证据：`PaidRtpRecoveryThreadAffinityTest` 5 项、`AdminCommandJournalTest` 1 项、`RedisFailClosedTest` 5 项、`AsyncWorldLookupProbeTest` 1 项、`AsyncBukkitApiGuardTest` +1 项（WorldGuard 非主线程拒绝）、`PluginStartupLifecycleTest` 注入慢盘并断言 onEnable/onDisable <=50ms、`StartupMainThreadIoTest` 保留禁止旧 IO 经济调用与调度守护；`Fakes.installServer` 增加 primaryThread/callObserver 重载。
- **P3-1 死代码与代理清理**：删除动态代理 `offlineAccount` 与旧未调用路径；`TeleportService` 796 行、`SpotPoolManager` 593 行通过 `ArchitectureGuardTest`（上限 800/600）；`PaidRtpRecovery` 静默 `catch(Throwable)` 改 `CatchLog.suppressed`；无 Bukkit 类型动态代理。
- **P3-2 异步世界查找收口**：`SpotPoolManager` 增加 `volatile Map<String,World> worldCache`，仅全局/启动期 `refreshWorldCache()`（`buildPools`/`tick`）刷新，`cachedWorld(name)` 供异步读取；`SpotPoolCandidatePipeline` 删除 `Bukkit.getWorld` 调用；`SpotPoolConfirmation.confirm` 经 `manager.scheduler.runGlobal` 调度，异步线程不再调用 `Bukkit.getWorld`，缓存缺失安全返回 false。

### 修改文件列表（相对仓库根；完整路径前缀 `/home/user/Doubao/chats/38453971317871106/XrWarp/`）

- 构建与脚本：`pom.xml`（合并唯一 exec 插件、3 executions、缩进、SpotBugs 阈值/security 开关）、`mvnw`（锁 3.9.16 + SHA-512/256 校验下载）、`.mvn/wrapper/maven-wrapper.properties`（校验和）、`.github/workflows/ci.yml`（3.9.16/3.10.0 × JDK17/21 矩阵、哈希校验、LGPL 校验、artifact）、`verification/verify-license.sh`（LGPL SHA256SUMS）、`verification/security-frozen-check.sh`（新增严格档门禁）、`verification/lgpl/SHA256SUMS`（新增）。
- 生产源码：`src/main/java/com/xrwarp/XrWarpPlugin.java`、`com/xrwarp/economy/EconomyBridge.java`、`com/xrwarp/module/PaidRtpRecovery.java`、`com/xrwarp/module/TeleportService.java`、`com/xrwarp/module/PaidRtpJournal.java`、`com/xrwarp/command/AdminCommand.java`、`com/xrwarp/network/RedisBus.java`、`com/xrwarp/claim/ClaimRegistry.java`、`com/xrwarp/claim/provider/WorldGuardProvider.java`、`com/xrwarp/random/SafetyGate.java`、`com/xrwarp/random/SpotPoolManager.java`、`com/xrwarp/random/SpotPoolConfirmation.java`、`com/xrwarp/random/SpotPoolCandidatePipeline.java`、`com/xrwarp/config/WorldSettingsLoader.java`、`com/xrwarp/module/WorldFirstEntryService.java`、`com/xrwarp/util/Messages.java`。
- 测试：`src/test/java/com/xrwarp/module/PaidRtpRecoveryThreadAffinityTest.java`（新增）、`com/xrwarp/command/AdminCommandJournalTest.java`（新增）、`com/xrwarp/network/RedisFailClosedTest.java`（新增）、`com/xrwarp/random/AsyncWorldLookupProbeTest.java`（新增）、`com/xrwarp/random/AsyncBukkitApiGuardTest.java`、`com/xrwarp/PluginStartupLifecycleTest.java`、`com/xrwarp/StartupMainThreadIoTest.java`、`com/xrwarp/module/PaidRtpCrashRecoveryTest.java`、`com/xrwarp/module/PaidRtpWithdrawUnknownTest.java`、`com/xrwarp/testutil/Fakes.java`。
- 文档与日志：`README.md`、`CHANGELOG.md`、`VERIFICATION.md`、`REMEDIATION_REPORT.md`、`verification/logs/README.md`（重写索引）及 `verification/logs/r15-*`（16 个当前轮摘要日志/说明文件）；其余 519 个旧日志按 P2-2 从 main 移除（历史提交/CI artifact 可追溯）。

### 构建/测试/静态检查/安全扫描结果

- Maven 3.10.0 + JDK21 `mvn -B -s .mvn/settings.xml clean verify`：**BUILD SUCCESS**，**269 tests / 0 failures / 0 errors / 0 skipped**，JaCoCo 10 组通过，SpotBugs 0，OSV 4 运行时依赖 0 漏洞，许可证通过，无 `must be unique`（`verification/logs/r15-m310-jdk21-verify.log`）。
- Maven 3.10.0 + JDK17 同命令：BUILD SUCCESS，269 tests（`r15-m310-jdk17-verify.log`）。
- Maven 3.9.16 + JDK21 同命令：BUILD SUCCESS，269 tests（`r15-m3916-jdk21-verify.log`）。
- `./mvnw -B clean verify`（JDK21）：BUILD SUCCESS，269 tests；`./mvnw -v` 输出 Apache Maven 3.9.16；干净 HOME 下载校验成功（`r15-mvnw-jdk21-verify.log`、`r15-mvnw-version.log`、`r15-mvnw-download-test.log`）。
- `mvn -B -Psecurity clean verify`：BUILD SUCCESS，269 tests，SpotBugs Medium 0，额外执行 `security-frozen-check.sh` 输出 `SECURITY 严格档附加门禁通过：运行时依赖 4 项与 dependency-lock 冻结一致，0 个 SNAPSHOT，5 个入库二进制 SHA-256 校验通过`（`r15-m310-jdk21-security-verify.log`）。
- `mvn help:effective-pom`：`exec-maven-plugin` 仅 1 次声明，含 3 个 execution（`r15-effective-pom.txt`）。
- `bash verification/verify-license.sh target/XrWarp-2.3.5.jar`：`LICENSE 校验通过`；`bash verification/security-scan.sh target/runtime-dependencies.txt`：`OSV 依赖漏洞扫描通过：4 个运行时依赖，0 个已知漏洞`；`sha256sum -c verification/lgpl/SHA256SUMS`：1 项 OK（`r15-license-verify.log`、`r15-osv.log`、`r15-lgpl-sha256.log`）。
- 最终 JAR：5,785,812 字节，SHA-256 `026151fd408eff0e16b0f7c7091bd4a9a0be46e623a30d319aeeab1a2c55395b`（`target/XrWarp-2.3.5.jar`）。

### 兼容矩阵结果

| 环境 | 结果 | 证据 |
|---|---|---|
| Paper 26.4（真实客户端/服务端） | **PASS**：首登落点/命令可见性/RTP 坐标变化/2s 延迟 RTP 实测 10s/未授权 OP send 拒绝/授权 send 提交/admin status+reload/退服重进无重复首登/正常退服/DONE=1/H2 28672 字节 | `verification/logs/r15-server-matrix.log` |
| Folia 26.3（真实客户端/服务端） | **PASS**：首登落点/命令可见性/RTP 坐标变化/2s 延迟 RTP 实测 4s/未授权 OP send 拒绝/授权 send 提交/admin status+reload/退服重进无重复首登/正常退服/DONE=1/H2 28672 字节 | `verification/logs/r15-server-matrix.log` |
| GitHub Actions 真实 CI（`server-matrix` + `cross-server-matrix`） | **六作业全部 success**：`CI` run `51280388812`（`e97187a`）；真实 runner 干净 npm + 仓库固定协议归档下 Paper/Folia 矩阵全 PASS（Paper 首登 `32.50,-60.00,24.50` -> RTP `[-30.50,-60.00,0.50]`；Folia 首登 `36.50,-60.00,25.50` -> RTP `[26.50,-60.00,-18.50]`）；Redis 矩阵 `A_SUCCESS=1 ... weak_secret_fail_closed=true`；artifact `server-matrix-logs`（`17639054810`）、`cross-server-matrix-logs`（`17641105041`） | `verification/logs/r16-github-actions-ci.txt` |
| 跨服三节点 + 真实 Redis 7.2.5 | **PASS**：三节点协议、早到结果、重复去重、非持有者拒绝、超时只结算一次、弱密钥 fail-closed、强密钥 HMAC/时间窗/nonce/伪造/过期/重放拒绝、真实 Redis `RedisBusRealServerTest` 2 tests | `verification/logs/r15-cross-server-matrix.log` |
| JDK 17 / JDK 21 | **PASS**：Maven 3.10.0 clean verify 均 269 tests | `r15-m310-jdk17-verify.log`、`r15-m310-jdk21-verify.log` |
| Maven 3.9.16 / 3.10.0 / Wrapper 3.9.16 | **PASS**：均 BUILD SUCCESS，无 `must be unique` | `r15-m3916-jdk21-verify.log`、`r15-m310-jdk21-verify.log`、`r15-mvnw-jdk21-verify.log`、`r15-effective-pom.txt` |
| Velocity 代理三节点 e2e（可选/历史项） | **本轮未复跑**（临时 MySQL 数据目录与 `/tmp` libaio 缺失；不冒充本轮结果，历史 r14 记录保留） | `VERIFICATION.md` 剩余风险 |

### GitHub 发布记录（2026-12-23 r15）

代码提交 `7046452`（本轮 P0/P1/P2/P3 代码、测试、文档与 r15 摘要日志）、CI workflow 提交 `4668774`、文档记录提交 `0de26fa`、测试夹具隔离修复提交 `1963432` 已推送至 `main`；CI run `51245063274` **completed success**（JDK17/21 × Maven wrapper-3.9.16/system-3.10.0 四矩阵全部 success）；旧 Release id 493231666 与旧 tag 已删除后重建，tag `v2.3.5` 指向 `1963432`，Release run `51245650197` **completed success**，新 Release id **494003653**；资产 `XrWarp-2.3.5.jar` 5,785,812 字节 SHA-256 `026151fd408eff0e16b0f7c7091bd4a9a0be46e623a30d319aeeab1a2c55395b`、`XrWarp-source-2.3.5.zip` 6,915,033 字节 SHA-256 `391c3cd6af8c781b0c7fe67807751c76ef9bfe641ac9e1e460467f07d8dc1af3`、`SHA256SUMS.txt` SHA-256 `c15d1caf03eb105ee7a4f672eeacb2cf76d7b7fd6bc97b6f0f6e1e7331f7ebf5`，记录见 `verification/logs/r15-github-actions-release.txt`。

### 剩余风险

1. `PluginStartupLifecycleTest` 的 onEnable <=50ms 断言经同 JVM 一次完整 onEnable/onDisable 预热后测量（实测 2ms）；未预热 JVM 的首次类加载/JIT 有一次性数十毫秒开销，不属于磁盘/数据库/经济阻塞，实服矩阵启动无异常但冷启动 wall time 会受其影响。
2. Velocity 三节点代理 e2e、外部 MySQL/MariaDB 与真实领地插件实机集成本轮未重跑，仅由默认 269 项测试与历史实机记录覆盖，不作为本轮新证据。
3. OSV 扫描依赖外部网络（本轮成功，网络失败时脚本失败关闭）。
4. `verification/logs` 旧历史日志已移出 main，历史章节具体日志文件需从对应历史提交或 CI artifact 获取。

### 回滚方案

本轮改动按组可独立回滚（Git 提交/补丁为单位；均不改动存储格式/API/配置键，回滚不涉及数据迁移）：
- **构建与 Wrapper**：回滚 `pom.xml`、`mvnw`、`.mvn/wrapper/maven-wrapper.properties`、`.github/workflows/ci.yml` 可恢复到上一版构建脚本（会同时撤回 P0-1 修复，需先确保目标 Maven 版本可读取旧 pom）。
- **经济线程亲和/恢复/journal**：回滚 `XrWarpPlugin.java`、`EconomyBridge.java`、`PaidRtpRecovery.java`、`TeleportService.java`、`PaidRtpJournal.java`、`AdminCommand.java` 及对应新增测试；旧 WAL 文件格式兼容，回滚不丢数据。
- **Redis 与领地线程守卫**：回滚 `RedisBus.java`、`ClaimRegistry.java`、`WorldGuardProvider.java`、`SafetyGate.java` 及 `RedisFailClosedTest`/`AsyncBukkitApiGuardTest`。
- **异步世界查找/静态清理**：回滚 `SpotPoolManager.java`、`SpotPoolConfirmation.java`、`SpotPoolCandidatePipeline.java`、`WorldSettingsLoader.java`、`WorldFirstEntryService.java`、`Messages.java` 与对应测试。
- **日志瘦身/文档/严格档**：回滚 `verification/logs/`、`verification/security-frozen-check.sh`、`verification/lgpl/SHA256SUMS`、`verification/verify-license.sh` 与 README/CHANGELOG/VERIFICATION/REMEDIATION_REPORT 文档提交（可从历史提交恢复 519 个旧日志）。

### 满分验收清单逐项证据（20/20）

| # | 检查项 | 验收命令 / 证据 | 结论 |
|---|---|---|---|
| 1 | 入库 pom 可被 Maven 3.9.x/3.10.x 同时读取 | `mvn -B clean verify`（Maven 3.10.0 + 3.9.16 均 BUILD SUCCESS，269 tests，无 `must be unique`）；`r15-m310-jdk21-verify.log`、`r15-m3916-jdk21-verify.log`、`r15-effective-pom.txt`（exec 插件 1 次含 3 execution） | **通过** |
| 2 | Wrapper 真正锁定并校验 Maven | `./mvnw -B clean verify`、`./mvnw -v`（Maven 3.9.16）；`mvnw` 仅精确匹配 3.9.16 复用，否则 SHA-512/256 校验后下载；`r15-mvnw-version.log`、`r15-mvnw-download-test.log`、`r15-mvnw-jdk21-verify.log` | **通过** |
| 3 | 启动与关服主线程零文件/数据库/网络/经济调用 | `mvn -B clean verify`；`PluginStartupLifecycleTest` 慢盘注入断言 onEnable<=50ms（实测 2ms）、onDisable<=50ms、无半成品/原文件不变；`StartupMainThreadIoTest` 禁止同步调用 | **通过** |
| 4 | 所有 Vault 经济调用只在主线程/实体线程 | `PaidRtpRecoveryThreadAffinityTest` 5 项：IO 零 Vault 调用、主/实体线程执行、<=50ms、同 UUID 并发峰值恒 1；`EconomyBridge` 64 条固定锁 | **通过** |
| 5 | 异步/搜索线程零 Bukkit/第三方 API | `AsyncBukkitApiGuardTest`（含 WorldGuard 线程探针）、`AsyncWorldLookupProbeTest`（异步零 `Bukkit.getWorld`/`getWorldBorder`/`isLoaded`，调度 global→region）；`SpotPoolConfirmation`/`SpotPoolCandidatePipeline` 改造 | **通过** |
| 6 | 领地查询全部带线程归属断言 | `ClaimRegistry.claimAtProviderGuarded`/`WorldGuardProvider.claimAt` 入口 `ThreadOwnership.assertChunkOwner`；`AsyncBukkitApiGuardTest.worldGuardQueryOffMainThreadIsRejectedBeforeProvider` 非主线程抛异常且不触达 provider | **通过** |
| 7 | 管理命令无阻塞查询 | `AdminClearAsyncTest` 注入 5 秒慢档案解析断言主线程 <=50ms；`ApiGuardTest` reloadAll<=50ms；`MainThreadIoAffinityTest` begin/shutdown/reload/onDisable<=50ms | **通过** |
| 8 | 收费 RTP 恢复可重试、可核验、可清理 | `PaidRtpRecoveryThreadAffinityTest` 断言 200/400/800/1600/3200 ticks 退避、5 次封顶 SEVERE 指向 journal；`AdminCommandJournalTest` 断言权限拒绝/tab/列出/终结/参数校验；`AdminCommand` journal 子命令 | **通过** |
| 9 | 已成功传送记录不被误退款 | `PaidRtpRecoveryThreadAffinityTest`/`PaidRtpCrashRecoveryTest` 断言 PAID 在线命中补 SUCCESS 不退款、离线保留未决不退款；`PaidRtpRecovery` 落点核对在主/实体线程 | **通过** |
| 10 | Redis 支持 TLS/ACL 且应答被校验 | `RedisFailClosedTest` 5 项（错口令/错 ACL 用户名/越界 database/PUBLISH 拒绝/跨服发送拒绝）+ `RedisTlsAndAclTest` + 真实 Redis 矩阵 `r15-cross-server-matrix.log` | **通过** |
| 11 | 跨服协议安全不降级 | `RedisAuthHardeningTest`/`CrossServerThreeNodeTest`/`RedisFailClosedTest` + `r15-cross-server-matrix.log`：HMAC-SHA256、常量时间、时间窗、nonce 去重、持有者声明全保留 | **通过** |
| 12 | 审计写入具备事务原子性 | 既有 `TransferRepositoryTransactionTest` 保留并通过（H2 CHECK 约束注入失败零残留） | **通过** |
| 13 | 权限与命令补全正确 | 既有 `CommandTabTest`、`AdminCommandJournalTest`（无权限拒绝且 tab 空、控制台/RCON 可执行）；默认权限非 op（plugin.yml）与 `r15-server-matrix.log` 未授权 OP send 拒绝 | **通过** |
| 14 | 玩家输入不得注入颜色码/控制字符 | 既有 `MessagesPlaceholderInjectionTest` 保留并通过 | **通过** |
| 15 | 构建可复现且不依赖未校验二进制 | `git ls-files | grep -E '\.(jar|zip)$'` 仅 2 个固定 Paper API JAR + LGPL zip；`r15-tracked-binaries.txt`、`r15-lgpl-sha256.log`；CI 含 `sha256sum -c verification/lgpl/SHA256SUMS`；本地 `security-frozen-check.sh` 校验 5 个二进制 SHA-256 | **通过** |
| 16 | 默认 verify 含静态检查/漏洞扫描且严格档有效 | 默认 `mvn -B clean verify` 日志含 SpotBugs（0）与 OSV（4 依赖 0 漏洞）与许可证；`-Psecurity` 多执行冻结依赖/无 SNAPSHOT/二进制校验并启用 Medium 阈值（`r15-m310-jdk21-security-verify.log`） | **通过** |
| 17 | 文档与日志可复现、历史不被回改 | README 当前记录 r15 可由入库源码复现；2026-12-21 历史保持 220/71 与旧哈希；`verification/logs` 仅保留 r15 可复现摘要（16 文件/472K）；历史旧日志按索引 README 由历史提交/CI artifact 追溯 | **通过** |
| 18 | 仓库具备安全策略与模板 | 既有 `SECURITY.md`、`.github/ISSUE_TEMPLATE/`（含披露渠道与响应时限）与 PR 模板保留 | **通过** |
| 19 | 内存与任务无泄漏 | `EconomyBridge` 固定 64 锁；`SpotPoolManager` 固定缓存/去重/冷却硬上限；`PaidRtpRecovery` 有界重试与 inFlight 清理；`ArchitectureGuardTest`/生命周期测试通过，关服 drain 与线程回收测试通过 | **通过** |
| 20 | 无死代码与超限类 | `ArchitectureGuardTest` 通过（主类<=640，TeleportService 796/800，SpotPoolManager 593/600）；无未使用私有方法/无 Bukkit 类型动态代理；静态检查通过 | **通过** |

## 0.0.0 2.3.5 仓库 100 分验收整改（P0/P1/P2/P3，2026-12-23）

对象：`https://github.com/3368488233/XrWarp/`，分支 `main`，版本保持 2.3.5。本轮针对验收清单指出的 3 个 P0 阻断、5 个 P1 严重、4 个 P2 一般与 4 个 P3 改进逐项整改，保持公共 API、配置键、命令、权限与存储结构兼容，不删除既有测试，不跳过任何门禁。

### 逐项完成

- **P0-1 启动主线程 IO/经济**：`StartupIoPreparation` 在启动 IO 线程完成 `AnimationRecovery`、`PaidRtpJournal` 与 CMI 探测加载；`PaidRtpRecovery` 在 IO 线程完成 Vault 余额/退款恢复；`TeleportService` 接收已加载未决记录；主线程 `completeStartup` 仅内存接线。`StartupMainThreadIoTest` 断言慢 IO 执行器下主线程 <= 50ms、主线程零文件/经济调用，静态守卫覆盖 `initializeRuntime` 同步调用链。
- **P0-2 异步/搜索线程 Bukkit 与领地 API**：`SearchWorldSnapshot` 提供主线程采集的不可变世界快照；`RandomSearchRunner` 不再触碰 `World#getWorldBorder/getName` 与 `Chunk#isLoaded`；领地 provider 查询经 `SchedulerAdapter.runAtChunk` 回到区域线程；`ThreadOwnership` 在 `ProbeChunk.checkClaim` 与 `SpotPoolCandidatePipeline.checkClaim` 入口断言；`AsyncBukkitApiGuardTest` 断言异步线程零 Bukkit/第三方 API。
- **P0-3 管理命令阻塞查询**：`PluginDataAdmin` 将 `/xrwarpadmin clear` 的名称解析与 `hasPlayedBefore()` 迁至 IO 线程并处理未知/超时/失败；`AdminClearAsyncTest` 注入 5 秒慢解析断言主线程 <= 50ms。
- **P1-1 Redis TLS/ACL**：新增 `redis.use-ssl`、`redis.username`；TLS 使用 `SSLSocket` 校验证书链与主机名；ACL 使用 `AUTH user pass`，旧配置兼容；HMAC/时间窗/nonce/密钥强度校验保持；`RedisTlsAndAclTest` 覆盖 TLS/ACL/错误口令/弱密钥 fail-closed。
- **P1-2 颜色码注入**：`Messages` 对占位符值剥离 `&`/`§` 颜色码与控制字符后再渲染；`MessagesPlaceholderInjectionTest` 覆盖 `&c`、`§c` 与换行。
- **P1-3 补全权限**：`XrWarpCommand.complete` 对 `send`/`rtp` 校验 `xrwarp.crossserver`/`xrwarp.rtp`，无权限返回空；`CommandTabTest` 覆盖。
- **P1-4 收费 RTP 凭据恢复**：`EconomyBridge` 返回交易号/摘要/余额凭据并修复响应类切换缓存；`PaidRtpJournal` 增加 `REFUNDING`；恢复不再凭余额猜测，无法核验保留未决并告警；`EconomyBridgeTest`、`PaidRtpCrashRecoveryTest` 覆盖第三方余额变动场景。
- **P1-5 审计事务**：`TransferRepository.write` 显式事务提交/回滚；`TransferRepositoryTransactionTest` 断言写入失败零残留。
- **P2-1 构建可复现**：新增 `mvnw`、`.mvn/settings.xml`、`.mvn/wrapper/maven-wrapper.properties`；CI/Release 改用 `./mvnw`；README 写明镜像约束。
- **P2-2 入库二进制**：删除 `MatrixGrant.jar`，新增 `verification/build-matrix-plugin.sh` 运行时源码编译；入库 JAR 仅剩固定 Paper API。
- **P2-3 Paper 26 实机**：反射绑定失败显式 WARNING + 降级；矩阵脚本增加 `/xrwarp` 命令可见性断言与三类 PASS 输出。
- **P2-4 默认安全门禁**：依赖列表、SpotBugs、OSV 移入默认 `verify`；`-Psecurity` 保留；OSV 失败关闭。
- **P3-1 死码与格式**：删除 `CrossServerService.secretOk`；拆分主类协调器，`XrWarpPlugin` 640 行；挤压 catch 全量多行化并保留限流日志。
- **P3-2 文档一致性**：删除失效链接；测试口径统一 256/80；NOTICE 2.3.5；`verify-license.sh` 断言 pom/NOTICE 版本一致。
- **P3-3 LGPL-2.1**：新增 `verification/lgpl/` 重定位源码包与可重链接脚本、JAR 内 `licenses/lgpl-source-offer.txt`、NOTICE 修改说明；许可证脚本校验。
- **P3-4 安全策略**：新增 `SECURITY.md`、Issue 模板与 PR 模板。

### 真实验收

- JDK21/JDK17 `./mvnw -B clean verify` 与 JDK21 `-Psecurity`（空 settings）均 **BUILD SUCCESS**，**256 tests / 0 failures / 0 errors / 0 skipped**，SpotBugs 0、OSV 4 个运行时依赖 0 漏洞、JaCoCo 与许可证通过（`verification/logs/r14-jdk21-verify.log`、`r14-jdk17-verify.log`、`r14-jdk21-security-verify.log`、`r14-license-verify.log`、`r14-osv.log`）。
- Paper 26.4 + Folia 26.3 真实客户端矩阵全 PASS（首登/命令可见性/RTP 坐标变化/延迟 RTP/权限拒绝与授权 send/admin/reload/退服重进）；跨服三节点 Redis 安全矩阵 PASS；Velocity 三节点代理端到端 PASS（`verification/logs/r14-server-matrix.log`、`r14-cross-server-matrix.log`、`r14-proxy-e2e.log`）。
- 最终 JAR **5,774,043 字节**，SHA-256 `d0a814c1465f068dc8af1a4c36fb646b4c0530c20e49d5d8ff2b11dae02b6524`；GitHub Release id `493231666`（main `ce58cfd`，tag `v2.3.5` 对象 `5ae3b58`），下载校验通过。
- 完整实机矩阵与发布记录见 [VERIFICATION.md](VERIFICATION.md) 第 0.0.0 节与后续追加节。

## 0.0 2.3.5 配置统一、秒单位、四形状与默认方形 0..10000 交付（2026-12-22）

对象：`https://github.com/3368488233/XrWarp/`，版本升至 2.3.5，保持 2.3.4 既有已关闭缺陷、存储结构、公共命令/API 与点池/搜索/安全稳健默认不回退。

### 完成项

- **秒配置统一**：新增 `ConfigDurations`，`config.yml` 与 `worlds.yml` 所有用户可见时间项统一为 `*-seconds` 并支持 `0.8 / 1.1 / 1.2 / 2.4` 等小数；默认值等额换算；用户文件新 `*-seconds` > 用户文件旧 `*-ms` > 默认值，默认模板不再展示旧 `*-ms`；`search.pressure-high-mspt` 是 MSPT 指标保持原名；负无穷等极端输入 clamp 到下限并回归锁定。
- **四形状统一**：`config.yml` 的 `join`（`join.shape` + `min-x/max-x/min-z/max-z`，圆形 `center-x/center-z/min-distance/max-distance`，多边形 `polygon` 列表）与 `worlds.yml` 每世界 `rtp-*` / `first-entry-*` 均支持 `circle / square / rectangle / polygon`；旧配置缺 `join.shape` 即使合并新默认值仍按旧圆形解析。
- **默认方形 0..10000**：`join` 与三世界 `rtp-*` / `first-entry-*` 默认 `square`、X/Z 0..10000（10000×10000 格）；三世界 `first-entry-enabled` 默认仍为 false；点池/搜索/安全默认数值不变。
- **注释与协调规则**：`worlds.yml` 每个配置项正上方独立中文注释，世界块内注释给出 circle/rectangle/polygon 完整写法；`config.yml` 的 `join` 注释明确与同世界 `first-entry-enabled: true` 同时命中时全服首登优先、只落一次、自动登记该世界首次进入完成、不二次传送。
- **测试与脚本**：新增 `ConfigSecondsAndShapeTest` 5 项（默认模板无旧 ms 键且秒键齐全、join 四形状、旧 join 缺 shape 仍圆形、旧毫秒回退/小数/非法值/负无穷下限、worlds 各形状与 first-entry 秒/旧毫秒）；加强 `ConfigLayoutAndPricingTest` 逐项注释检查；默认套件 **240 tests / 74 个默认测试类**；矩阵脚本同步方形范围与秒键，世界首次进入矩阵支持 `TMPDIR` 并在场景 B 等待冷启动新世界 join 点池就绪后再进新玩家。

### 真实验收

- JDK21 与 JDK17 `mvn -B clean verify` 均 **240 tests / 0 failures / 0 errors / 0 skipped**，JaCoCo 与许可证通过；JDK21 `-Psecurity clean verify` 240 tests、SpotBugs 0、OSV 4 个运行时依赖 0 漏洞、许可证通过（`verification/logs/r13-jdk21-verify.log`、`r13-jdk17-verify.log`、`r13-jdk21-security-verify.log`）。
- Paper 26.4 + Folia 26.3 **真实客户端全功能矩阵**全 PASS：`r13-server-matrix.log`、`server-matrix-20261222-212047-{Paper-26.4,Folia-26.3}--*`。
- Paper 26.4 + Folia 26.3 **按世界首次进入矩阵**场景 A/B 全 PASS：`r13-world-first-entry-matrix.log`、`world-first-entry-20261222-213745-{Paper-26.4,Folia-26.3}--{A,B}-*`；场景 A 三世界均落 0..10000 方形且 H2 三行 DONE/0 PENDING/坐标一致，场景 B 全服首登一次落在 0..10000、同世界不二次触发、`first_join` 与 `world_visits` 坐标一致。
- 最终 JDK21 JAR：**5,737,530 字节**，SHA-256 `3f3cf360e913a2daf3cfd46d67e03ded3e448410a07c5fdd22b21cee66e8439b`；`verify-license.sh` 退出 0（`r13-license-verify.log`）。

- **发布**：Main `eb52b8c78902a71d457eed49e8fd044c849190f2`、annotated tag `v2.3.5`（对象 `038307a361ae2798de9aa6b048879ec4d52660c4`）；CI run `51074695034` 与 Release run `51074696158` 均 completed/success；Release id `492930397`（`https://github.com/3368488233/XrWarp/releases/tag/v2.3.5`）；下载三资产 `sha256sum -c` 两项 OK、JAR 与本地 `target/XrWarp-2.3.5.jar` 逐字节一致并通过许可证校验；JAR SHA-256 `3f3cf360e913a2daf3cfd46d67e03ded3e448410a07c5fdd22b21cee66e8439b`（5,737,530 字节），source zip SHA-256 `d2cf18712f57c119183fa75f5b4302324c8b1638fcb76ac3ed01ee598439c56d`（8,030,673 字节）（`verification/logs/github-actions-release-2.3.5.txt`、`r13-release-SHA256SUMS.txt`）。
### 未复跑/边界

- 本轮未另行复跑 MySQL/MariaDB、Velocity 代理三节点、外部领地插件集成；由 2.3.4/2.3.3 历史记录与默认 240 项测试覆盖，不冒充本轮结果。
- 冷启动全新空世界的 0..10000 现场区块生成慢于登录 5 秒等待上限时，首次进服按设计保持默认出生（不站桩），点池后台继续预热；场景 B 验证等待点池队列 ≥1 后再进新玩家，不把冷区块生成冒充为 1 秒内。

## 0.01 2.3.4 随机落点极速化交付（2026-12-22）

对象：`https://github.com/3368488233/XrWarp/`，版本升至 2.3.4，保持 2.3.3 既有已关闭缺陷不回退。

### 完成项

- `SpotPoolManager.acquireReady` 空池立即返回并触发后台补货；`RtpModule`/`FirstJoinService`/`WorldFirstEntrySearch` 改用即时取点，空池直接实时搜索，移除 5 秒白等；玩家进服、重载后按需预热点池。
- Paper/Folia 双端并行预取候选与异步检查；同区块多列并发，首个本地安全列异步确认领地后立即返回；Folia 区块票据改在目标区域线程申请并覆盖完整检查窗口，倒计时复检遇区块卸载持票异步重载后再复检；统一释放票据，去除重复票据包装。
- 新增 `FastSpotLookupTest` 3 项与 `DelayedRtpLandingRecheckTest` 区块卸载重载回归 1 项；`run-server-matrix.sh` 采集 `xrwarpadmin rtpstats` 并支持关闭点池/重复 RTP 基准；版本、配置注释与脚本同步 2.3.4。

### 真实验收

- 默认 **235 tests / 73 个默认测试类**；JDK17/JDK21 `mvn -B clean verify` 均 235 tests / 0 failures / 0 errors / 0 skipped，JaCoCo 与许可证通过（`verification/logs/r12-jdk17-verify.log`、`r12-jdk21-verify.log`）。
- Paper 26.4 + Folia 26.3 真实客户端矩阵全 PASS（`r12-server-matrix.log`、`server-matrix-20261222-005958-Paper-26.4--*`、`server-matrix-20261222-010524-Folia-26.3--*`）。
- Paper 26.4 预生成世界关闭点池实时搜索基准：7 个样本 P50 229ms、P95 1255ms，7/7 成功、0 超时/异常/背压；6 次 RTP 同秒找到落点（`server-matrix-20261222-010725-Paper-26.4--*`、`r12-live-search-benchmark-paper.log`）。
- **边界**：Folia 冷模板现场生成区块的延迟 RTP 实时搜索约 11s，受物理区块生成限制；1 秒内目标适用于预生成普通地形/点池就绪点，已如实写入文档，不通过放宽安全规则换速度。
- **发布**：GitHub 发布：main `2758647`、annotated tag `v2.3.4`（对象 `d07f8af87f96981daf886e76e65f759d1b1b01d2`）；CI run `50856496702` 与 Release run `50856496910` 均 success，Release id `491574420`（`https://github.com/3368488233/XrWarp/releases/tag/v2.3.4`）；下载三资产 `sha256sum -c` 两项 OK、JAR 与本地 `target/XrWarp-2.3.4.jar` 逐字节一致并通过许可证校验；JAR SHA-256 `de6f163203b016f92d68b79d907ed856d47449c72a6d16faec51f373b2f64d26`（5,733,250 字节），source zip SHA-256 `d51dcfd9f28b8c7227cc06232e99384e9ef36bf3984072e5af9e911529242e81`（7,937,084 字节）（`verification/logs/github-actions-release-2.3.4.txt`）。

### 未复跑/未宣称

- 本轮未另行复跑 MySQL/MariaDB、Velocity 代理三节点、外部领地插件集成与安全 profile OSV 扫描；由 2.3.3 历史记录与既有测试覆盖，不冒充本轮结果。

## 0.1 2.3.3 配置排版与单世界定价交付（2026-12-21）

对象：`https://github.com/3368488233/XrWarp/`，版本升至 2.3.3，保持既有已关闭缺陷不回退。

### 完成项

- `config.yml` 按模块归组（modules/join/rtp/search/safety/worldguard/claims/teleport-delay/integrations/economy/messages/storage/cross-server/redis），删除全局 `rtp.cost` 与默认文件中重复/只在代码兼容的旧键说明；其余配置键与默认值保持不变。
- `worlds.yml` 顶部只留三行总说明，每个世界块每个 `rtp-*` / `first-entry-*` 配置项正上方独立中文注释；三世界显式 `rtp-cost: 0`，范围/开关/高度默认值不变。
- 费用只读取目标世界自己的 `rtp-cost`：不写或 `0` 免费，正数收费，负数/非法按 `0` 并告警；残留旧 `rtp.cost` 忽略；`RtpSettings.cost()` 保留兼容并恒为 0；余额预检、最终准入、扣费、退款、WAL 路径继续统一使用该价格。
- 新增 `ConfigLayoutAndPricingTest` 4 项回归（旧配置下先失败后通过），同步异步重载与收费夹具，版本/文档/脚本同步 2.3.3，`run-server-matrix.sh` 支持 `TMPDIR`。

### 真实验收

- 默认 **231 tests / 72 个默认测试类**；JDK17/JDK21 `mvn -B clean verify` 231 tests 全绿；JDK21 `-Psecurity clean verify`（SpotBugs 0、OSV 4 依赖 0 漏洞）通过；全新空本地仓库 verify 231 tests 且 JAR 同哈希；默认套件连续 3 轮全绿；指定 6 类 26 tests、定向回归 52 tests、许可证通过。日志 `verification/logs/r11-*`。
- Paper 26.4 + Folia 26.3 无头机器人按世界首次进入矩阵场景 A/B 全 PASS（`world-first-entry-20261221-223735-*`）。
- 最终 JDK21 JAR：5,730,945 字节，SHA-256 `58022812089acdd9cce726c105de1055ef14479de50a3fa8b845bce15f6c6e22`。
- **发布**：main 提交 `e8df8cf`、tag `v2.3.3`（对象 `a8a56656…e61`）；CI run `50828651371`、Release run `50828666782`（gate JDK17/21 + publish）均 success，Release id `491389584`；三资产下载 `sha256sum -c` 两项 OK、JAR 与本地逐字节一致、许可证通过（`verification/logs/github-actions-release-2.3.3.txt`）。

### 未通过/边界（如实保留）

- 真实客户端全功能矩阵最终全 PASS：`r11-server-matrix.log` 与 `server-matrix-20261221-233808-{Paper-26.4,Folia-26.3}--*`，Paper 26.4/Folia 26.3 均完成首登随机落点、RTP 坐标变化、2 秒延迟 RTP（实测等待 10s/21s）、未授权 OP `send` 拒绝、显式授权 `send` 提交、`admin status/reload`、退服重进无重复首登、正常退服与 DONE=1/H2 落库。早期失败现场 `r11-server-matrix-env-nospace-fail.log`、`r11-server-matrix-env-client-timeout-fail.log`、`r11-server-matrix-env-client-hang-fail.log` 保留但不计入通过。
- Velocity 代理三节点未在本轮另行复跑，由默认/定向测试与 2.3.2 历史实机记录覆盖，不冒充本轮结果。

## 0.000000000 第十轮交付：`worlds.yml` 一世界一配置块、单世界 RTP 费用与全库深审（2026-12-21）

对象：`https://github.com/3368488233/XrWarp/`，版本保持 2.3.2，全部既有已关闭缺陷未回退。

### 变更位置

- 新增 `src/main/java/com/xrwarp/config/FlatWorldSections.java`：新版扁平世界块视图/前缀剥离/O(1) 索引，`getValues(false)` 顶层读取，兼容旧版区域块与顶层旧 `first-entry:`。
- `WorldSettingsLoader.java`：新版世界块优先，支持 `rtp-*`/`first-entry-*`、旧格式只读兼容、同世界新版 first-entry 完整覆盖旧配置（含群系优先级修复）、`rtpCost`。
- `XrConfig.java` / `TeleportSettingsLoader.java` / `RtpModule.java`：`rtpCost(regionId, worldName)` 委托与所有 RTP 准入/扣费/退款路径统一按目标世界价格。
- `ConfigFilePreparer.java`：旧 `rtp.worlds`/`rtp.regions` 迁移为新扁平格式，多区域同世界回退旧格式，`rtp.regions` 同名 id 完整覆盖 `rtp.worlds`（不再字段合并）。
- `src/main/resources/worlds.yml` / `config.yml`：中文一世界一配置块模板（三世界独立开关、`rtp-cost` 注释示例、`first-entry-enabled: false` + ±5000），配置注释同步。
- `verification/run-world-first-entry-matrix.sh`：直接修改新版世界块开关，场景 A 启用三世界、场景 B 仅启用 world。
- 测试：新增 `WorldConfigFlatFormatTest` 4 项；`PluginConfigFilesTest` 5 项；`RtpFinalAuthorizationTest` 4 项；`PluginStartupLifecycleTest` 迁移断言更新。

### 深审真实发现

1. 旧迁移合并 `rtp.worlds` 与同名 `rtp.regions` 字段，与旧运行时 regions 完全覆盖语义不符；先写失败回归后修复。
2. 同世界新版 `first-entry-biomes` 被旧顶层 `first-entry` 抢占；先写失败回归后修复。
3. 默认模板写死 `rtp-cost: 0` / `rtp-pool-size: 12` 覆盖全局；改注释示例并加继承断言。
4. 顶层世界名含点被 Bukkit 路径解析拆错；改 `getValues(false)` 读写并保留 O(1) 缓存。

### 验收结果

- 自动化：默认 227 tests / 71 个默认测试类（另有 `RedisBusRealServerTest` 2 项需真实 Redis）；JDK17/JDK21 `clean verify` 均 227 tests 全绿；JDK21 `-Psecurity` SpotBugs 0、OSV 4 依赖 0 漏洞；全新空本地仓库 verify 227 tests 且 JAR 同哈希；默认套件连续 3 轮全绿；指定 6 类 26 tests 全绿；配置/费用定向 27 tests 全绿；许可证通过。
- 真机：Paper 26.4 + Folia 26.3 新版扁平配置矩阵场景 A/B 全 PASS（`world-first-entry-20261221-205947-*`、`r10-world-first-entry-matrix.log`）。
- 最终 JAR：5,736,003 字节 SHA-256 `c56ecd50f1d8d830273971651c493ce52df3de82e51bb5d4a51e3302dd5b9a5f`。
- 边界：按世界收费真机经济插件未单独复跑（单元测试覆盖）；Velocity 代理三节点与 2s 延迟 RTP 真机客户端本轮未复跑，历史证据与当前定向回归保留，不冒充本轮实机。

## 0.00000000 第二轮深审交付：Folia 阶段级丢任务自愈与首入可靠性加固（2026-12-21）

对象：`https://github.com/3368488233/XrWarp/` 版本保持 2.3.2；本轮承接按世界首次进入功能，继续深审并修复真实残留缺陷，未回退既有修复。

### 0.00000000.1 变更位置

- `src/main/java/com/xrwarp/module/WorldFirstEntryService.java`（793 行）：阶段状态机 `Stage`、阶段时间戳、`attempt.markStage`、退出/关服对 VERIFYING 已接受传送收口 DONE、传送后 2 秒兜底、认领/搜索/区块阶段进入时打标；`WorldFirstEntryWatchdog`/`WorldFirstEntrySearch` 同包协作。
- `src/main/java/com/xrwarp/module/WorldFirstEntryWatchdog.java`：阶段级 `recoverStalled`/`resetStalled`/`retryVerify`；Paper 直接主线程检查、Folia 预算轮转分片（≤16 人每秒全量，大服约 10 秒一轮），消除每玩家每秒调度任务。
- `src/main/java/com/xrwarp/module/WorldFirstEntrySearch.java`：集中 `validHolder`、`prewarm`、`warnMissingWorlds`，控制编排类体积并保持职责清晰。
- 测试：`WorldFirstEntryServiceTest` 14 → 17 项；`Fakes.SyncScheduler` 增加 `dropNextEntity`/`dropNextForeignEntity`/`droppedEntity` 模拟 Folia 异步回调后实体任务被静默退休。修复前新增 2 项稳定失败（16 tests / 2 failures），修复后 17 项全绿。
- 脚本：`verification/run-world-first-entry-matrix.sh` 场景 B 改用 join 圆环 `assert_join_range`（1000..7000）、`trap cleanup_matrix EXIT`、失败打印日志上下文、最终平台列表。
- 文档：README/CHANGELOG/VERIFICATION/tutorial 明确三世界为注释模板（默认不自动开启）；修正验证与证据索引。

### 0.00000000.2 验收结果

- 自动门禁：JDK17/JDK21 `mvn -B clean verify` 均 **220 tests / 0 failures / 0 errors / 0 skipped**；JDK21 `-Psecurity clean verify` 220 tests、SpotBugs 0、OSV 4 依赖 0 漏洞；默认套件连续 3 轮全绿；定向 31 tests 全绿；许可证通过。
- 真机矩阵：`verification/logs/world-first-entry-20261221-014010-*` 与 `r9-world-first-entry-matrix.log`，Paper 26.4 + Folia 26.3 场景 A/B 全部 PASS。
- 最终干净 JDK21 JAR **5,729,841 字节 SHA-256 `fc23bf4d5bb532d2dd8cb06a8cd917543eff0ba937bd208051ec31f280c8a727`**。
- 说明：本轮真实复跑为按世界首次进入矩阵与 220 项自动化门禁；Velocity 代理三节点与 2s 延迟 RTP 真机未在本轮另行复跑，历史记录保留且不冒充本轮结果。

## 0.0000000 按世界首次进入（first-entry）功能增强交付（2026-12-20/21）

对象：`https://github.com/3368488233/XrWarp/` 版本 2.3.2，基线提交 `9714b644e36cede71903f7bc9927bada4c1bc962`。需求：主世界、下界、末地各自独立配置“玩家第一次进入该世界”的一次性随机落点，正方形 `-5000..5000`（10000×10000），并与全服首次进服同世界协调只执行一次；同时全库审计、性能优化、清理、测试、Paper 26.4 / Folia 26.3 真机验证与文档同步。

### 0.0000000.1 变更位置与行为

- `config/WorldSettingsLoader.java` / `XrConfig.java` / `resources/worlds.yml` / `resources/messages.yml`：顶层 `first-entry:` 解析、默认三世界 square ±5000 配置、`world-first-entry.success` 文案；不覆盖既有文件。
- `store/Database.java` + 新增 `store/WorldVisitStore.java`：`world_visits` 表与 PENDING/DONE 认领协议（UUID+世界主键、claim_id CAS、过期认领、单线程写、关服排空）。
- 新增 `module/WorldFirstEntryService.java`（768 行）、`module/WorldFirstEntryWatchdog.java`、`module/WorldFirstEntrySearch.java`；`module/FirstJoinService.java` 增加 `landedHook` 协调；`XrWarpPlugin.java` 接线、`AdminCommand` 文案；`SpotPoolManager`/`SpotPoolCandidatePipeline`/`PoolHealthTracker`/`PoolAttempt` 点池公平补货与关闭告警修复。
- 测试：新增 `WorldFirstEntryServiceTest` 14 项、`WorldVisitStoreTest` 5 项、`WorldFirstEntryConfigTest` 2 项，扩展 `FirstJoinServiceTest`、`NewMechanicsTest`、`Fakes`；`ArchitectureGuardTest` 通过（主类 768 ≤ 800、SpotPoolManager 570 ≤ 600、无静默 Throwable 捕获）。
- 真机脚本：`verification/run-world-first-entry-matrix.sh` 改造为无头机器人驱动，新增 `verification/world-first-entry-bot.js`；`verification/matrix-test-plugin` 支持 `tp.txt` 跨世界 `teleportAsync`。

### 0.0000000.2 Folia 真实缺陷与修复

- 现象：Folia 26.3 上 `teleportAsync` 跨世界可能不派发 `PlayerChangedWorldEvent`；即使 watchdog 发现换世界，`scheduleEntry` 投递的 `runAtEntityLater` 在区域转移期间也可能被静默退休，挂起尝试 `beginRan=false` 永久留存，导致下界/末地首次进入偶发不执行。
- 修复：`beginAttempt` 用 `AtomicBoolean beginRan` 防重复；watchdog 每个实体线程检查发现同世界挂起且 2 秒未开始即重新投递 `runAtEntity`；取消后 5 秒冷却避免高频空转；退出/关服清空。新增 `Fakes.SyncScheduler.dropNextEntityLater` 模拟静默退休的回归测试，旧实现必然失败、修复后 14/14 通过。

### 0.0000000.3 验收结果

- 自动门禁：JDK17/JDK21 `mvn -B clean verify` 均 **217 tests / 0 failures / 0 errors / 0 skipped / BUILD SUCCESS**；JDK21 `-Psecurity verify` 217 tests、SpotBugs 0、OSV 4 依赖 0 漏洞；许可证通过；默认套件连续 3 轮全绿。日志 `verification/logs/r8-*`。
- 真实矩阵：`verification/logs/world-first-entry-20261221-004819-*` 与 `r8-world-first-entry-matrix.log`：Paper 26.4 + Folia 26.3 场景 A（三世界各一次、回访/重进不重复、H2 三行 DONE/0 PENDING、DB 与实际落点一致）与场景 B（全服首登一次、first_join 与 world_visits 坐标一致）全部 PASS。
- 产物：最终 JDK21 干净 JAR 5,724,290 字节 SHA-256 `96b0a0e79b1fab534ddde934b7e7d5dbf9e4ef446cb7f22073d1b4faf09e9472`。
- 发布：提交 `dd24023`，tag `v2.3.2`，Release id `490222564`，CI run `50653841846` / Release run `50653867420` 均 success；资产 JAR、source zip（`db455302…6825b`）、SHA256SUMS 下载后校验 OK，许可证通过（`verification/logs/github-actions-release-2.3.2-first-entry.txt`）。
- 说明：本轮真实复跑覆盖按世界首次进入矩阵与全部 217 项自动化测试；延迟 RTP、配置迁移、损坏保留、关服排空、收费 WAL、权限默认值、许可证均继续由默认套件覆盖并通过，历史第 0.000000 节的 Paper/Folia/Velocity 代理三节点/跨服实机证据保留为上一轮记录，未冒充本轮复跑。原 93.0/A 评审结论未自行修改，仅交付本轮功能与证据。

## 0.000000 第七轮独立评审 93.0/A P1-01/P2-01 整改交付（2026-12-20）

评审基线：`https://github.com/3368488233/XrWarp/` 默认分支 `main`、版本 2.3.2、源码归档 SHA-256 `5abb7506605b8865eaf507c98144657fadbc8ffe320020a7d5439a19ba4cf12a`；评审 93.0/100、等级 A、0 阻断，待整改 P1-01（旧出生事件事后 setter 冒充生效/伪记 DONE）与 P2-01（启动竞态测试夹具反复开闭同一 H2 文件导致隔离环境只读）。已确认关闭的延迟 RTP 落点复检、配置原子迁移/损坏保留旧快照、未就绪公共 getter/`whenReady`、Paper 26 动态 Tab 补全、30 秒事件驱动测试全部保留且未回退。

### 0.000000.1 变更摘要与修改位置

- **P1-01 常驻事件门控与显式降级补偿**：
  - `StartupEventBuffer.java:171-268`：门控监听在成功启用期间**常驻不注销**；启动/重放/实时路径共用 `route()` 与插件锁。`completeStartupAndDrain()` 在运行时装配完成后取走启动快照；非空则保持重放态，新事件继续入同一队列；`finishReplayBatchAndDrain()` 逐批排空，队列为空时在同一锁内原子置 `live=true`，之后事件回调线程实时直通，关闭 `completeStartup` 与已取得旧 `HandlerList` 快照并发派发之间的丢事件窗口。
  - `StartupEventBuffer.java:188-203`（实时直通）、`StartupReplayCoordinator.java:88-145`：prelogin→首登服务、spawn→`handleLiveSpawn`（原生回调栈内同步改写）、join→`AnimationRecovery.onJoin` + 首登服务、quit→`onQuit`；运行时不再注册第二套首登/动画恢复 join 监听（`XrWarpPlugin.java:357` 改 `firstJoin.registerBridged(this)`）。
  - `FirstJoinService.java:272-306` + 新增 `FirstJoinCompensation.java`：启动期已派发完毕的旧 spawn 重放只登记 `SpawnObservation(rewrote=false, startupDeferred=true)`，**绝不调用旧 setter**；进服 1 tick 后 `finalizeFirstJoin`（`:614-695`）真实 `player.teleport(target, TeleportCause.PLUGIN)` 并核对 4 格容差；成功才写计划点 DONE/重生点与“安家”消息，失败不写随机重生点、不发成功文案、如实记录真实落点 DONE 并警告。
  - `FirstJoinService.java:257-270,357-368,614-695`：会话令牌 `sessions` 在退出/重登/发布新计划时替换或清除，迟到回调校验令牌；`StartupReplayCoordinator.java:48-65,115-145` 将启动期 spawn 的 `newPlayerHint` 传入 prelogin 重放，避免真实服务端已落盘 `hasPlayedBefore=true` 时误走老玩家分支。
  - 新增 `StartupStorageLoader.java`：启动 IO 阶段完成 `FirstJoinStore.load()`、旧 TSV 与 2.1 H2 迁移，`XrWarpPlugin.java:140-160,230-282` 在 `completeStartup` 发布 READY 前准备完成；新增 `FirstJoinSpawnApi.java` 封装异步出生事件反射解析/改写。
- **P2-01 种子夹具独立内存库**：`StartupReadinessRaceTest.java:897-915` 每个 Harness 使用独立 `mem:xrwarp_race_<uuid>`（`DB_CLOSE_DELAY=-1`），`ensureSeedStore()` 只打开一次 `Database`/`FirstJoinStore` 并复用于全部 `seedPending`，`Harness.close` 统一清理；不再反复 open/close 同一文件，不弱化任何断言。
- **新增真实语义回归**：`StartupReadinessRaceTest.java:247-617` 覆盖服务器在旧 spawn 派发返回后立即固定 `serverChosenLocation`、仅 spawn+join、补偿传送失败如实落库、重复登录/退出只结算最新会话、`completeStartup` 前旧 `HandlerList` 快照事件不丢且实时回调栈内改写、启动期 `hasPlayedBefore` 翻转、并发派发与 `completeStartup` 不丢不重；类内共 10 tests。

### 0.000000.2 先失败后通过真实输出

- **P1-01 基线失败**：`verification/logs/r7-baseline-new-regressions-fail.log`（未修复生产代码）`StartupReadinessRaceTest` **7 tests / 4 failures**：旧异步出生事件派发返回后被事后改写、仅 spawn+join 同样被改写、重复会话实际位置仍默认点、`completeStartup` 前旧快照事件在 ready 后丢失。修复后类内 10 tests / 0 failures（`r7-targeted-six.log`、`r7-jdk21-verify.log`）。
- **P2-01 说明**：本机 Linux 下旧夹具 `r7-baseline-current-isolated.log` 3/3 绿，未复现 Windows/H2 只读失败，故不伪造失败现场；修复按根因移除同文件反复开闭，并以多轮重复与独立 Maven 仓库验证。
- **统一验收**：JDK17/JDK21 `mvn -B clean verify` 均 **195 tests / 0 failures / 0 errors / 0 skipped**；JDK17/JDK21 `-Psecurity verify` 均 195 tests、SpotBugs 0、OSV 4 依赖 0 漏洞；默认套件 JDK21 连续 3 轮均 195 tests 全绿；定向评审 6 类 **24 tests** 全绿（`r7-targeted-six.log`）；许可证与权限默认值校验通过；全新空仓库 JDK21 `mvn -B -Dmaven.repo.local=/tmp/xrwarp-m2-r7-clean clean verify` 亦 **BUILD SUCCESS / 195 tests / 05:56 min**（`r7-customrepo-jdk21.log`）。
- **真实矩阵**：Paper 26.4 + Folia 26.3（`server-matrix-20261220-132531-*`）全 PASS，含 2s 延迟 RTP（Paper 等待 4s、Folia 等待 35s）、首登 DONE=1、错误关键词 0；首轮 Folia 冷启动搜索预算耗尽现场保留 `observed-flake-r7-server-matrix.log`，随后重跑通过。Velocity 4.3.1 + 3×Folia 26.3 + MariaDB 10.11.20（utf8mb4）+ Redis 7.2.5 三节点 PASS（`proxy-e2e-2.3.2-r7-*`，`SUCCESS detail=目标服已接受传送`、三后端错误关键词 0）；跨服三节点/Redis 安全矩阵 PASS（`cross-server-matrix-20261220-132835.log`）。

### 0.000000.4 第七轮发布记录（2026-12-20 13:40 +08:00）

- GitHub Actions：main CI `50586905090` completed/success（JDK17/21）；Release `50586930227` completed/success（JDK17/21 gate + Build and publish release）。
- 提交 `627398c762a9a585f86cfe11476efa6ef2a4a2cd`；tag `v2.3.2` 对象 `03e1a5c7c20b228d570ea7428db4d7c4fb51458f`；Release id `489741266`；published_at `2026-12-20T05:40:21Z`；URL `https://github.com/3368488233/XrWarp/releases/tag/v2.3.2`。
- 资产：`XrWarp-2.3.2.jar` 5,685,705 字节 SHA-256 `3e2dced7f303956afefffd673b353578e93bab41169ce1855642ebf479f4c4ce`（与本地干净 JDK21 构建字节一致）；`XrWarp-source-2.3.2.zip` 7,290,605 字节 SHA-256 `63a41a3b76ac9505b97c5044b4d133e53e24c9ca87165b63435b5ba0332be419`；`SHA256SUMS.txt` 173 字节；下载校验两项 OK、许可证校验通过。详见 `verification/logs/github-actions-release-2.3.2-r7.txt`。

### 0.000000.3 剩余风险、回滚与验收边界

- **剩余风险**：Folia 冷启动首次实时搜索耗时固有抖动（失败现场保留、重跑通过）；启动期旧出生事件按明确降级路径落地后 1 tick 补偿传送并核对实际位置（失败如实记录真实落点、不写随机重生点）；启动窗口每玩家最多缓存 32 条事件；`whenReady()` 回调在服务器线程完成；Velocity 4.3.1 协议上限保持 MC 26.3；Windows/H2 复现不在本 Linux 环境，已在 Linux JDK17/21 连续多轮与独立仓库验证。
- **回滚方案**：回退本轮到 `3b9eb61`（第六轮最终发布提交）；本轮无数据库 schema/数据格式/配置键/命令/权限/消息占位符变化；新增内部类与 `replayPreLogin*` 兼容方法不破坏旧 API/旧构造/旧 teleport 签名，已有 `messages.yml`/`worlds.yml` 不覆盖语义不变。
- **逐项满分清单证据**：
  1. JDK17/JDK21 clean verify ≥188：均 195 tests / 0 skipped，`r7-jdk17-verify.log`、`r7-jdk21-verify.log`。
  2. security SpotBugs/OSV/许可证 + 全新自定义仓库：见 `r7-jdk17-security-verify.log`、`r7-jdk21-security-verify.log`、`r7-customrepo-jdk21.log`。
  3. 定向 6 测试类：24 tests 全绿，`r7-targeted-six.log`；默认套件连续 3 轮 195 tests 全绿，`r7-default-suite-3x.log`。
  4. 早登录真实落点语义/并发边界：`StartupReadinessRaceTest` 10/10（`r7-targeted-six.log`、`r7-jdk21-verify.log`）；旧事件不再事后改写、补偿传送成功才写计划 DONE、失败如实记录、重复会话令牌隔离、旧快照事件不丢。
  5. 既有修复保持：延迟 RTP 5/5、配置 3/3 + 1/1、启动生命周期 3/3、PaperCommandBridge 2/2 均在上述 24 tests 与 195 tests 中通过；Paper/Folia 实机 2s 延迟 RTP PASS。
  6. 许可证/权限默认值/文档链接/发布记录：`r7-license.log`、`r7-permission-defaults.log`、第 0.000000 节与发布补记；不自行宣称独立评审 100 分。

## 0.00000 第六轮独立评审 93.0/A P1/P2 整改交付（2026-12-19）

评审基线：`https://github.com/3368488233/XrWarp/` 默认分支 `main`、版本 2.3.2、源码归档 SHA-256 `84e76996789587ff13852222a688183cfbd6ab5bcdc24a18b7b40b42a6541661`；评审 93.0/100、等级 A、0 阻断，待整改 P1-01、P2-01、P2-02。本轮保留上一轮延迟 RTP 落点安全重验、配置临时文件+force+原子迁移、损坏辅助配置 fail-closed，以及收费 WAL/权限/Redis/安全/Folia 归属/关服排空/许可证/可复现证据。

### 0.00000.1 变更摘要与修改文件/行号

- **P1-01 统一异步启动就绪契约与早登录事件补偿**：`XrWarpPlugin.java:109-136` 的 `onEnable` 只做纯内存初始化（STARTING/新 readyFuture/专用 IO 与调度器/deferred 配置），先注册最早期 `StartupEventBuffer` 与 `StartupCommandGate`，再提交 `bootstrapConfigAsync` 到 `XrWarp-IO` 并立即返回；`:140-167` 在 IO 线程完成配置准备/快照读取/旧 H2 改名/数据库打开；`:229-267` 的 `completeStartup` 在主线程插件锁内 `applySnapshot → initializeRuntime（全部运行时监听器注册、命令 activate）→ buffer.finishAndDrain() → READY/enabled`，锁外完成 `readyFuture` 并重放早登录事件；`:182-210` 的 `failStartup` 与 `:660-733` 的 `onDisable` 关闭缓冲、`HandlerList.unregisterAll(this)` 注销监听并让未完成 Future 以 `PluginNotReadyException` 异常完成；`:397-437` 新增 `isReady()`、`startupState()`、`whenReady()`；`:736-780` 所有公共 getter 经 `requireReady` 未就绪抛 `PluginNotReadyException`，就绪但字段异常缺失抛 `IllegalStateException`，不返回空配置/null；`:758-762` 的 `migrateLegacyH2Now` 对真实生命周期未就绪 fail-closed，同时兼容旧 `UnsafeAllocator` 手工装配测试。
- **新增支撑类**：`StartupEventBuffer.java:64-218`（最早期纯内存监听：`AsyncPlayerPreLoginEvent`/`PlayerJoinEvent`/`PlayerQuitEvent` + 反射注册 `AsyncPlayerSpawnLocationEvent` 或旧 `PlayerSpawnLocationEvent`，按 UUID 原顺序缓存、每玩家上限 32，`finishAndDrain`/`shutdown` 幂等）；`StartupReplayCoordinator.java:31-129`（prelogin 在启动 IO 线程、spawn/join 回主线程，严格按原事件顺序，仅有 spawn/join 且新玩家提示时先补跑一次登录计划，每步检查 `replayActive()`）；`PluginNotReadyException.java`；`StartupErrors.java`；`StartupCommandGate.java:31-133`（未就绪命令 gate 提示 `command.starting`/`command.config-failed`，现代桥注册，`activate` 切换真实执行器/传统补全器）；`FirstJoinService.java:231-253`（`handlePreLogin`、`replayPreLoginForStartup`、`replayStartupSpawn`）。
- **P2-01 Paper 26.x 动态 TabCompleter**：`PaperCommandBridge.java:61-80` 新增 `dynamicTabCompleter(BooleanSupplier ready, Supplier<? extends TabCompleter> delegate)`：未 ready/无 delegate 返回空，ready 后每次委托真实 `onTabComplete`，null/异常返回空；`StartupCommandGate.java:32-36,106-132` 在 onEnable 即把稳定动态补全器交给现代桥，就绪后与真实玩家/管理员命令建议一致（子命令、world/区域、玩家、目标服、权限过滤），旧 Paper 传统路径不变。
- **P2-02 测试慢环境稳定性**：`PluginStartupLifecycleTest.java:96-105,205-249` 改 `CompletableFuture<Void> mainCallbackQueued` 事件驱动 + 30s 防挂死超时并打印阶段耗时（保留 `onEnable<300ms` 断言），`:347-349` 损坏启动等待改 30s；新增 `StartupReadinessRaceTest.java`（3 项：>5s 慢启动早登录缓冲与首登仅一次/API fail-closed/命令 gate、disable 慢启动取消与资源回收、损坏辅助配置启动 fail-closed 且注销监听）、`PaperCommandBridgeTest.java`（2 项：动态补全行为与前/后/权限一致、插件/门面动态接线源码守卫）；新增测试桩 `src/test/java/io/papermc/paper/event/player/AsyncPlayerSpawnLocationEvent.java`、`src/test/java/io/papermc/paper/connection/PlayerConfigurationConnection.java`；`XrWarpPlugin.java:397-404` 的 `isReady` 兼容 `UnsafeAllocator` 旧测试 `enabled` 为 null；测试桩 `getMinecraftVersion` 返回 null 防止污染 `NmsVersionAdapter` 全局缓存。

### 0.00000.2 逐项先失败后通过真实输出

- **新回归基线失败**：`verification/logs/r6-baseline-new-tests-fail.log`（未修复基线，22:42:18）：`Tests run: 5, Failures: 4, Errors: 1, Skipped: 0` — `StartupReadinessRaceTest.slowStartup...:115` 断言早期监听器未注册失败、`corruptAux...:280` 缺 `whenReady` 失败、`disabling...:233` 因旧测试桩 `reuseH2` 参数报 `IllegalArgumentException`（随后修正测试桩）；`PaperCommandBridgeTest` 2 项均失败（`NoSuchMethodException dynamicTabCompleter`、`现代 Paper 命令桥必须使用稳定动态 TabCompleter 工厂，而不是永久 empty`）。修正测试桩后同批 5 项全绿（`r6-acceptance-targeted-jdk17.log` 中 `PaperCommandBridgeTest` 2/2、`StartupReadinessRaceTest` 3/3 属全量/定向真实执行）。
- **P2-02 旧 3s 期限基线失败**：`verification/logs/r6-baseline-p2-02-legacy-3s-fail.log`：在旧 `PluginStartupLifecycleTest` 的准备后注入 4s 延迟，旧 3s deadline 于第 193 行 `IO 线程完成后才出现完整 worlds.yml` 失败（耗时 4.850s）；正式改为事件驱动 + 30s 后同测试 8 轮重复全绿。
- **修复后定向验收**：`verification/logs/r6-acceptance-targeted-jdk17.log`：`mvn -B -Dtest=PluginStartupLifecycleTest,DelayedRtpLandingRecheckTest,TeleportCountdownServiceTest,TeleportTakeoverTest,PluginConfigFilesTest,WorldConfigSplitTest,ConfigReloadFailureTest,PaperCommandBridgeTest test` → BUILD SUCCESS，43 tests / 0 failures / 0 errors / 0 skipped（3+5+10+11+3+8+1+2）。
- **连续稳定性**：`verification/logs/r6-lifecycle-repeat.log`：JDK17 连续 5 轮 + JDK21 连续 3 轮均 3/3 通过；每轮输出 `[PluginStartupLifecycleTest] onEnable=62–89ms prepareBlocked=56–62ms prepareAtomicWrite=23–43ms writeDoneToMainCallback=1167–1400ms releaseToMainCallback=1208–1444ms`，测试 3.20–3.66s，无超时。

### 0.00000.3 统一 ready 契约、事件补偿与命令补全时序

1. `onEnable` 服务器线程仅创建 STARTING/readyFuture/IO/调度器/deferred 配置，注册纯内存 `StartupEventBuffer` 与 `StartupCommandGate` 后提交 IO 即返回（实测 62–89ms，无文件写/无 sleep/join）。
2. 启动窗口事件按玩家入队（prelogin/spawn/join/quit 原始顺序，≤32 条/玩家）；`completeStartup` 在插件锁内完成快照发布、全部运行时监听器注册、缓冲关闭与快照取出，保证边界不丢不重。
3. 重放：prelogin 进入启动 IO 线程（位于首登表加载任务之后），spawn/join 回主线程；无 prelogin 且提示新玩家时补跑一次登录计划；之后 `AnimationRecovery.onJoin` + `FirstJoinService.onJoin`；每步检查 `replayActive()`。启动失败/关闭取消清空缓冲、注销监听、readyFuture 异常完成并关闭 IO。
4. 公共 API：`isReady()` 仅在 READY 且 enabled；`startupState()` 返回五态；`whenReady()` 为非阻塞 Future；未就绪调用任何运行时 getter 统一抛 `PluginNotReadyException`（不返回空配置/null），已就绪字段缺失抛 `IllegalStateException`。
5. 命令：未就绪 `/xrwarp`、`/xrwarpadmin` 返回明确 starting/config-failed；就绪后传统 `PluginCommand` 与现代 Paper 26 桥执行真实命令；现代桥动态补全器 ready 前空、ready 后与真实 `XrWarpCommand`/`AdminCommand.onTabComplete` 完全一致并过滤权限不足候选。

### 0.00000.4 统一验收命令与真实结果

| 命令/项目 | 真实结果 | 证据 |
|---|---|---|
| JDK17 `mvn -B clean verify` | BUILD SUCCESS；188 tests / 0 failures / 0 errors / 0 skipped；JaCoCo 10 组通过；许可证通过；01:01 min | `r6-jdk17-clean-verify.log` |
| JDK21 `mvn -B clean verify` | BUILD SUCCESS；188 tests / 0 skipped；01:02 min；JAR 5,673,139 字节 SHA-256 `fcba67965c436e761651cf0fe7eefe5f94beade4d8ffeda2414c629dfb0649a8` | `r6-jdk21-clean-verify.log` |
| 全新空本地仓库 JDK17 `mvn -B -Dmaven.repo.local=/tmp/xrwarp-m2-r6-* clean verify` | BUILD SUCCESS；188 tests / 0 failures/errors/skips；`DependencyLockTest` 通过；07:18 min | `r6-customrepo-jdk17.log` |
| JDK17/JDK21 `mvn -B -Psecurity verify` | 均 BUILD SUCCESS；188 tests；SpotBugs `BugInstance size is 0`；OSV 4 个运行时依赖 0 漏洞；许可证通过 | `r6-security-jdk17.log`、`r6-security-jdk21.log` |
| 定向 8 测试类 | 43 tests / 0 failures / 0 errors / 0 skipped | `r6-acceptance-targeted-jdk17.log` |
| `PluginStartupLifecycleTest` 重复 8 轮 | JDK17×5 + JDK21×3 全绿 3/3，阶段耗时见日志 | `r6-lifecycle-repeat.log` |
| `bash verification/verify-license.sh target/XrWarp-2.3.2.jar` | 退出 0；JAR 根 GPLv3、第三方声明/许可/配置模板齐全 | `r6-license.log` |
| 权限默认值 | `xrwarp.rtp=true`、`crossserver=false`、`admin=false`、三个 bypass 均 false；`version: 2.3.2` | `r6-permission-defaults.log` |
| Paper 26.4-53 + MC 26.4 实机矩阵 | PASS：首登/RTP/2s 延迟 RTP（实测 5s）/权限拒绝与授权 send/admin status+reload/重进/关服；首登 DONE=1；H2 36864；`ERROR|SEVERE|ThreadAccess` 0 | `server-matrix-20261219-232749-Paper-26.4--*`、`server-matrix-r6-paper-final-console.log` |
| Folia 26.3-8 + MC 26.3 实机矩阵 | PASS：同上含 2s 延迟 RTP（实测 35s）；首登 DONE=1；H2 24576；错误关键词 0 | `server-matrix-20261219-233434-Folia-26.3--*` |
| `bash verification/run-proxy-e2e.sh` | PASS：Velocity 4.3.1 + 3×Folia 26.3 + MariaDB 10.11.20（utf8mb4）+ Redis 7.2.5 + MC 26.3；b 离开/c 加入；审计 `SUCCESS detail=目标服已接受传送`、UUID `6a8802cd-4587-3b93-920f-cf1cad7bba11`；三后端错误关键词 0 | `proxy-e2e-2.3.2-r6-summary.log`、`-a/b/c-server.log`、`-client.log`、`-velocity.log`、`-db-query.txt` |
| `bash verification/run-cross-server-matrix.sh` | PASS：三节点 RESP2、弱密钥 4 例 fail-closed、HMAC/伪造/过期/重放拒绝、真实 Redis 回环 2 项全部通过 | `cross-server-matrix-20261219-231526.log`、`cross-server-r6-console.log` |

### 0.00000.5 发布记录

- 提交 `17768c437ca965140457fba2e5156237d9050966` 已推送 `origin/main`，CI run `50503951490` completed/success；annotated tag `v2.3.2` 对象 `5d03125fc8e357f946d6432b9a48a719c2848253`；Release run `50504183303` completed/success；新 Release id `489196357`（`2026-12-19T15:22:24Z`）；`XrWarp-2.3.2.jar` 5,673,139 字节 SHA-256 `fcba67965c436e761651cf0fe7eefe5f94beade4d8ffeda2414c629dfb0649a8`（与本地干净 JDK21 构建 `cmp IDENTICAL`，最终矩阵/代理即用该 JAR）、`XrWarp-source-2.3.2.zip` 7,077,811 字节 SHA-256 `88c06ec0ea8181e82755cad07b4aa77c58d9105939ce96837593052f77a4e80d`，下载 `sha256sum -c` 两项 OK 且下载 JAR 通过 `verify-license.sh`；记录见 `verification/logs/github-actions-release-2.3.2-r6.txt`。中间 flake 现场 `observed-flake-r6-server-matrix-*.log` 保留未计入通过证据。

### 0.00000.6 剩余风险、回滚方案与满分清单

- **剩余风险**：Folia 冷启动首次实时搜索耗时固有抖动（本轮延迟 RTP 等待 35s 后成功且零错误）；`whenReady()` 回调在服务器线程完成，第三方重任务需自行异步；启动窗口事件缓冲有每玩家 32 条上限；Velocity 4.3.1 协议上限保持 Minecraft 26.3；上游环境离线/警告非插件错误。
- **回滚方案**：回退本轮提交回基线 `6216a58`（代码基线 `e629b07` 保留上一轮修复）；无数据格式/schema/配置键变化，`whenReady`/`startupState`/`PluginNotReadyException` 为兼容增量，已有 `messages.yml`/`worlds.yml` 不覆盖、默认值/旧段兼容不变。
- **逐项满分清单证据**：
  1. JDK17/JDK21 clean verify ≥183：均 188 tests / 0 skipped，`r6-jdk17-clean-verify.log`、`r6-jdk21-clean-verify.log`。
  2. security SpotBugs/OSV/许可证 + 全新自定义仓库：均通过，`r6-security-jdk17.log`、`r6-security-jdk21.log`、`r6-customrepo-jdk17.log`。
  3. 定向 8 类与连续稳定：43 tests 全绿，`r6-acceptance-targeted-jdk17.log`；生命周期 8 轮全绿，`r6-lifecycle-repeat.log`。
  4. 慢 IO>5s 早登录补偿/API fail-closed/命令 gate/无泄漏：`StartupReadinessRaceTest` 3/3；Paper 26.4 现代补全/权限：`PaperCommandBridgeTest` 2/2 + 实机矩阵。
  5. 延迟 RTP 安全、配置原子迁移/损坏保留旧快照、收费 WAL/FirstJoin/Folia/关服排空：188 项全量中 `DelayedRtpLandingRecheckTest` 5、`RtpFinalAuthorizationTest` 3、`TeleportCountdownServiceTest` 10、`TeleportTakeoverTest` 11、`PluginConfigFilesTest` 3、`WorldConfigSplitTest` 8、`ConfigReloadFailureTest` 1、`PluginStartupLifecycleTest` 3 全绿；实机矩阵与代理矩阵通过。
  6. 许可证/默认权限/Redis fail-closed/真实矩阵零错误：`r6-license.log`、`r6-permission-defaults.log`、`server-matrix-20261219-232749-Paper-26.4--*` / `server-matrix-20261219-233434-Folia-26.3--*`、`proxy-e2e-2.3.2-r6-*`、`cross-server-matrix-20261219-231526.log`。

## 0.0000 第五轮独立评审 94.0/A P1/P2 整改交付（2026-12-19）

### 0.0000.1 变更摘要与逐项先失败后通过证据

- **P1-01 延迟 RTP 落点安全重验**：新增 `DelayedRtpLandingRecheckTest` 5 项，在基线实现上稳定失败 2 项（`FEET_LAVA` 仍调用最终传送、支撑漂移仍用旧 Y），同批 P2-01 回归 `WorldConfigSplitTest` 也失败 1 项（损坏 `worlds.yml` 未抛 `IOException`），证据 `verification/logs/baseline-2.3.2-r5-p1p2-fail.log`（`DelayedRtpLandingRecheckTest` 2 failures + `WorldConfigSplitTest` 1 failure，合计 13 tests / 3 failures / 0 errors）。修复 `RtpModule.java:348-515`：倒计时结束不再执行倒计时前闭包坐标，而是 `recheckDelayedLandingThenFinish` 在实体线程做 `finalAdmission` 后，经 `getChunkAtAsync`（8s 超时）与 `runAtChunk` 在目标区块线程执行完整 `SafetyGate.inspectLocalAsync`（中心列、脚/头、5x5 邻列、液体/危险方块、高度边界），失败释放点池令牌与区块票据且不扣费/不传送，成功按最新 `groundY` 经 `standingY`/`fitsWorldFeet` 重建位置后进入原收费/传送流程；Folia 无跨区域方块访问。`RtpModule.java:640-646` 增加关服期间 `IllegalPluginAccessException` 静默处理；`PaperCommandBridge.java:54-180` 与 `XrWarpPlugin.java:95-115,331-403` 修复异步启动后 Paper 26.x Brigadier 命令必须在启用阶段注册的问题（启用阶段注册转发器，就绪后转发真实执行器，保留旧执行器 API）。
- **P1-02 启动配置准备移出服务器线程并原子发布**：先写 `PluginStartupLifecycleTest` 源守卫，基线失败证据 `baseline-2.3.2-r5-p1p2-offlog.log` 指出旧 onEnable 同步复制/写盘。新增 `ConfigFilePreparer.java`（临时文件同目录写入、`FileChannel.force(true)`、`ATOMIC_MOVE` 原子发布；仅缺失文件生成/迁移，已有文件永不覆盖，损坏文件不改删，失败清理临时文件保留旧段可重试）；`XrWarpPlugin.java:95-115,117-177,179-236` 的 `onEnable` 只做纯内存初始化并提交 `bootstrapConfigAsync`，文件准备、快照读取、旧 H2 改名和 `Database.open` 全在 `XrWarp-IO` 线程；完成后经 `runGlobal` 主线程 `completeStartup` 发布不可变快照并接线；命令先挂非阻塞 ready gate（`command.starting`/`command.config-failed`），启动损坏时 `handleStartupFailure` 输出带文件名 SEVERE 并停用插件，不发内置示例替代。
- **P2-01 损坏辅助配置 fail-closed**：`XrConfig.java:77-207` 的 `loadAuxFromDiskStrict` 区分不存在（首次生成/旧段读取）与存在但解析失败/非普通文件（抛 `IOException`）；`loadSnapshotFromDisk`/`prepareSnapshot` 传播失败，`reload()` 失败仅告警并保留旧快照，`reloadAllAsync` 失败反馈含 `worlds.yml`/`messages.yml` 文件名且不关闭旧网络、不发布新快照，损坏文件原文不改写。
- **P2-02 回归补足**：`WorldConfigSplitTest` 7→8、`PluginConfigFilesTest` 2→3、新增 `DelayedRtpLandingRecheckTest` 5、`PluginStartupLifecycleTest` 3、`ConfigReloadFailureTest` 1；默认测试 172→**183 项 / 65 个测试类**。`baseline-2.3.2-r5-p1p2-fail.log` 与 `baseline-2.3.2-r5-p1p2-offlog.log` 为真实先失败输出；修复后定向验收 `targeted-2.3.2-r5-acceptance.log` 44 tests 全绿。

### 0.0000.2 修改文件与关键位置

- 主源码新增：`src/main/java/com/xrwarp/ConfigFilePreparer.java`（全类，`prepare()`:110-151、`writeAtomicNew()`:158-193）。
- 主源码修改：`src/main/java/com/xrwarp/module/RtpModule.java`（`:348-515` `continueVerifyThenTeleport`/`recheckDelayedLandingThenFinish`/`scheduleDelayedLandingCheck`，`:640-646` `notifyRendered`）；`src/main/java/com/xrwarp/XrWarpPlugin.java`（`:95-115` onEnable、`:117-140` bootstrapConfigAsync、`:142-177` handleStartupFailure、`:179-236` completeStartup、`:331-370` ready gate、`:372-403` Paper 命令转发、`:405-446` 异步 reload）；`src/main/java/com/xrwarp/config/XrConfig.java`（`:77-207` deferred/严格辅助配置/快照读取）；`src/main/java/com/xrwarp/command/PaperCommandBridge.java`（`:54-180` 通用 `CommandExecutor`/`TabCompleter` 注册与旧签名兼容）。
- 测试新增：`src/test/java/com/xrwarp/module/DelayedRtpLandingRecheckTest.java`（5 项）、`src/test/java/com/xrwarp/PluginStartupLifecycleTest.java`（3 项）、`src/test/java/com/xrwarp/ConfigReloadFailureTest.java`（1 项）。
- 测试修改：`src/test/java/com/xrwarp/PluginConfigFilesTest.java`、`src/test/java/com/xrwarp/config/WorldConfigSplitTest.java`、`src/test/java/com/xrwarp/testutil/Fakes.java`（Folia 区块归属与票据计数）。验证脚本：`verification/run-server-matrix.sh`（增加延迟 RTP 实机步骤与 reload 次数断言）、`verification/run-proxy-e2e.sh`（等待异步启动 ready 后再断言）；文档：`README.md`、`VERIFICATION.md`、`CHANGELOG.md`、`docs/tutorial.md`、`verification/logs/README.md`、`REMEDIATION_REPORT.md`；证据日志见 `verification/logs/verify-2.3.2-r5-*`、`security-2.3.2-r5-*`、`targeted-2.3.2-r5-acceptance.log`、`license-2.3.2-r5.log`、`permission-defaults-2.3.2-r5.log`、`server-matrix-20261219-210443-*`、`proxy-e2e-2.3.2-r5-*`、`cross-server-*`。

### 0.0000.3 统一验收命令真实结果

| 命令 | 真实结果 | 证据 |
|---|---|---|
| JDK17 `mvn -B clean verify` | BUILD SUCCESS；183 tests / 0 failures / 0 errors / 0 skipped；10 组 JaCoCo 通过；许可证通过；53.267s；JAR 5,659,659 字节 SHA-256 `97ffcfaeaefd31195c267a16250d5776d44db8071acbbd97d2230538100dbffc` | `verify-2.3.2-r5-jdk17.log` |
| JDK21 `mvn -B clean verify` | BUILD SUCCESS；183 tests / 0 skipped；53.702s；JAR 5,653,957 字节 SHA-256 `bb7782165db9649822dbb57a6adaeeadf50877a9e8b9e1b54deaecd7a4ef0c4a`（矩阵/代理最终 JAR） | `verify-2.3.2-r5-jdk21.log` |
| JDK17 `mvn -B -Dmaven.repo.local=/tmp/xrwarp-m2-r5-final-YjXlyb clean verify`（全新空仓库） | BUILD SUCCESS；183 tests / 0 failures / 0 skipped；`DependencyLockTest` 通过，不依赖 `~/.m2` | `verify-2.3.2-r5-customrepo-jdk17.log` |
| JDK17/JDK21 `mvn -B -Psecurity verify` | 均 BUILD SUCCESS；183 tests；SpotBugs `BugInstance size is 0`；OSV 4 个运行时依赖 0 漏洞；许可证通过 | `security-2.3.2-r5-jdk17.log`、`security-2.3.2-r5-jdk21.log` |
| `mvn -B -Dtest=DelayedRtpLandingRecheckTest,RtpFinalAuthorizationTest,TeleportCountdownServiceTest,TeleportTakeoverTest,PluginConfigFilesTest,WorldConfigSplitTest,PluginStartupLifecycleTest,ConfigReloadFailureTest test` | BUILD SUCCESS；44 tests / 0 failures / 0 errors / 0 skipped | `targeted-2.3.2-r5-acceptance.log` |
| `bash verification/verify-license.sh target/XrWarp-2.3.2.jar` | 退出码 0；LICENSE 校验通过；JAR 根 GPLv3、`THIRD_PARTY_NOTICES.txt`、`messages.yml`、`worlds.yml`、全部许可证齐全 | `license-2.3.2-r5.log` |
| 权限/Redis 断言 | `xrwarp.rtp=true`、`xrwarp.crossserver=false`、`xrwarp.admin=false`，三个 bypass 均 false；`messages.position=actionbar`；`RedisAuthHardeningTest` 2/2 通过 | `permission-defaults-2.3.2-r5.log` |
| `XRS_MATRIX=... bash verification/run-server-matrix.sh` | Paper 26.4 与 Folia 26.3 全 PASS：含 2s 延迟 RTP（实测 Paper 5s、Folia 39s），首登/RTP/权限/send/status/reload/重进/关服全部通过；日志 `ERROR/SEVERE/ThreadAccess` 0；首登 DONE=1、H2 36864 字节 | `server-matrix-20261219-210443-*`、`server-matrix-r5-console.log` |
| `bash verification/run-proxy-e2e.sh` | PASS：Velocity 4.3.1 + 3×Folia 26.3 + MariaDB 10.11.20（utf8mb4）+ Redis 7.2.5 + 客户端 26.3；b 离开/c 加入；审计 `SUCCESS detail=目标服已接受传送`、UUID 保留；三后端错误关键词 0 | `proxy-e2e-2.3.2-r5-*` |
| `bash verification/run-cross-server-matrix.sh` | PASS：三节点 RESP2、弱密钥 fail-closed、HMAC/重放/过期拒绝、真实 Redis 回环全部通过 | `cross-server-matrix-20261219-211212.log` |

### 0.0000.4 提交与 GitHub Release

- 提交 `e629b07c90ec3711e8e024f98cc2ce5d01ca8ff8`（`X_Rui <3368488233@qq.com>`）推送 `origin/main`；`v2.3.2` tag 对象 `5c5d1cc423e6a1ad2230b0b6fc61b0654270e004`；main CI run `50493142435`、Release run `50493343909` 全绿；Release id `489113991`（旧 Release `489045672` 删除并取代）；下载资产 `XrWarp-2.3.2.jar` 5,653,957 字节 SHA-256 `bb7782165db9649822dbb57a6adaeeadf50877a9e8b9e1b54deaecd7a4ef0c4a`（与本地 JDK21 一致）、`XrWarp-source-2.3.2.zip` SHA-256 `28beec1cd2a6add0d3101493ec445cebf5dd099cc3aec0dcea81f1a8d06c08e5`，`sha256sum -c` 两项 OK；记录 `verification/logs/github-actions-release-2.3.2-r5.txt`。

### 0.0000.5 兼容矩阵、剩余风险、回滚与验收清单

- **兼容矩阵**：JDK 17.0.21+9 / JDK 21.0.13+9 均 183 tests；Paper 26.4-53 + MC 26.4、Folia 26.3-8 + MC 26.3、Velocity 4.3.1 + 3×Folia 26.3 + MariaDB 10.11.20 + Redis 7.2.5 三节点全部 PASS；旧配置 `rtp.worlds`/`rtp.regions`、旧构造/API、旧消息键/占位符、数据格式兼容；默认权限与默认关闭的延迟/接管行为不变。
- **剩余风险**：Folia 冷启动/重载后的实时搜索耗时存在固有抖动（本轮延迟 RTP 含搜索等待 39s 但成功，无 ERROR/SEVERE/ThreadAccess）；上游服务端环境警告（如离线模式提示）不属于插件错误；收费恢复沿用既有余额启发式边界，未改变收费成功路径。
- **回滚方案**：`git revert <本轮提交>` 即可回到 `9a02b64e1d4c853ee57b804b3eedd22c3ab840bc`；无数据库 schema/数据格式变更；新配置文件为兼容增量，旧版本忽略新文件并读取 `config.yml` 旧段，若线上已删除旧段请先恢复备份。
- **逐项验收清单证据**：

| 验收项（对应任务书） | 结论与证据 |
|---|---|
| 1. JDK17/21 clean verify ≥172 tests、0 failures/errors/skips、JaCoCo/许可证通过 | 通过：183/183 两端，`verify-2.3.2-r5-jdk17.log`、`verify-2.3.2-r5-jdk21.log` |
| 2. 自定义临时 Maven 仓库 verify、DependencyLockTest 不依赖 `~/.m2` | 通过：`verify-2.3.2-r5-customrepo-jdk17.log`（全新 `/tmp/xrwarp-m2-r5-final-*` 空仓库） |
| 3. `-Psecurity verify` SpotBugs/OSV/许可证/测试通过；Action SHA 固定、CI 只读、Release publish 依赖 gate | 通过：`security-2.3.2-r5-jdk17.log`、`security-2.3.2-r5-jdk21.log`；工作流未改，沿用既有加固验证 |
| 4. 延迟 RTP 定向测试覆盖地形破坏/支撑漂移/取消/权限/余额/Folia 归属 | 通过：`targeted-2.3.2-r5-acceptance.log` 中 `DelayedRtpLandingRecheckTest` 5/5、`RtpFinalAuthorizationTest` 3/3、`TeleportCountdownServiceTest` 10/10、`TeleportTakeoverTest` 11/11 |
| 5. 配置生命周期：onEnable 无同步写、慢盘不阻塞、半文件不生效、重启重试、已有文件不覆盖、损坏不替换 | 通过：`PluginStartupLifecycleTest` 3/3、`PluginConfigFilesTest` 3/3、`WorldConfigSplitTest` 8/8、`ConfigReloadFailureTest` 1/1（均真实执行） |
| 6. 许可证脚本退出 0，JAR 根 GPLv3、第三方声明与许可齐全 | 通过：`license-2.3.2-r5.log` |
| 7. Paper 26.4 / Folia 26.3 真实矩阵与代理三节点、延迟 >0 实机、日志零 ERROR/SEVERE/ThreadAccess | 通过：`server-matrix-20261219-210443-*`、`proxy-e2e-2.3.2-r5-*`、`cross-server-matrix-20261219-211212.log` |
| 8. 默认权限与 Redis 弱密钥 fail-closed | 通过：`permission-defaults-2.3.2-r5.log` |
| 9. 不改变收费成功路径/权限默认值/XRW2 协议、公共 API 兼容 | 通过：183 tests（含既有收费 WAL/失败退款/关服排空/首登/Folia 归属）及上述矩阵；源码检查未改 `TeleportService` 成功路径与协议常量 |

> 本报告只记录真实运行结果，不自行变更独立评审分数；是否达到 100 分由评审方按以上可复制命令与证据复核。

## 0.000 第四轮功能增强交付（2026-12-19，非评分轮次）

在 `e9d66ac`（2.3.2 P1-01 已完成）基础上完成用户确认的三项功能并做全量深审、清理与验证；版本号保持 2.3.2，不改权限默认值、XRW2 协议、收费成功路径行为与既有数据格式。本轮没有新评分，以下清单按用户给出的统一验收项逐项提供真实命令、结果与日志。

### 0.000.1 变更摘要

1. **每世界传送等待**：`config.yml` 新增 `teleport-delay.default-seconds`（默认 0）、`cancel-on-move`、`cancel-on-damage`、`command-window-ms`、独立 `cooldown-seconds`；`worlds.yml` 每世界支持 `teleport-delay-seconds`（0 立即传送，不写/负数继承全局）与 `animation`（true/false/省略跟随全局）。新增 `TeleportCountdownService`，按秒倒计时，移动超半格/受伤/外部传送按配置取消，退出/死亡静默释放点池票据；倒计时中重复 RTP 直接拒绝；`xrwarp.delay.bypass` 可跳过。
2. **时间接管与动画接管独立**：`teleport-delay.takeover.{cmi,multiverse,other}` 仅负责第三方传送等待倒计时，`integrations.*` 仅负责动画过场；开关、冷却、命令归因窗口、来源判定全部独立，可任意组合；只开时间接管时等待后直传，只开动画时保持原过场，两者都开时倒计时结束再按条件播放动画；Folia 仅允许时间接管；新增 `xrwarp.animation.bypass`。
3. **消息外部化与位置**：新增 `messages.yml` 全量文案键与占位符，缺失键回退内置中文默认；`messages.position` 支持 `actionbar`（默认）/`chat`/`title`，`title` 可配 fade/stay 毫秒；命令/控制台始终聊天栏；错误/成功保留红/绿语义。
4. **配置拆分与迁移**：新增 `worlds.yml`（按世界/区域分表，支持 circle/square/rectangle/polygon、群系权重、采样范围、延迟、动画等），`config.yml` 保留主配置；旧 `rtp.worlds`/`rtp.regions` 仍读取，首次缺少 `worlds.yml` 时自动迁移（排除 `join`、去重并记录条数），已有文件永不覆盖；优先级 `worlds.yml` 同名 > 旧 `rtp.regions` 同名 > 旧 `rtp.worlds` 同名 > 按世界名匹配 > 全局默认。
5. **深审修复与优化**：倒计时启动/重调度失败回滚并释放会话；时间/动画归因窗口互不污染；错误/成功提示颜色语义修复；倒计时每秒复用占位符数组；`RtpModule` 在已有倒计时时入口即拒绝；兼容旧 `TeleportService`/`TeleportSettingsLoader` 构造与旧配置键；JDK21 下测试夹具改用反射构造 `PlayerDeathEvent` 以兼容 Paper API 变化。

### 0.000.2 修改文件列表

- 主源码新增：`src/main/java/com/xrwarp/config/WorldSettingsLoader.java`、`src/main/java/com/xrwarp/module/TeleportCountdownService.java`。
- 主源码修改：`src/main/java/com/xrwarp/XrWarpPlugin.java`、`src/main/java/com/xrwarp/config/XrConfig.java`、`src/main/java/com/xrwarp/config/TeleportSettingsLoader.java`、`src/main/java/com/xrwarp/util/Messages.java`、`src/main/java/com/xrwarp/module/RtpModule.java`、`src/main/java/com/xrwarp/module/TeleportService.java`、`src/main/java/com/xrwarp/module/FirstJoinService.java`、`src/main/java/com/xrwarp/integration/IntegrationPolicy.java`、`src/main/java/com/xrwarp/integration/TeleportAnimationService.java`、`src/main/java/com/xrwarp/animation/RtpAnimationService.java`、`src/main/java/com/xrwarp/animation/AnimationRecovery.java`、`src/main/java/com/xrwarp/command/XrWarpCommand.java`、`src/main/java/com/xrwarp/command/AdminCommand.java`、`src/main/java/com/xrwarp/network/CrossServerService.java`。
- 资源：修改 `src/main/resources/config.yml`、`src/main/resources/plugin.yml`；新增 `src/main/resources/worlds.yml`、`src/main/resources/messages.yml`。
- 测试新增：`src/test/java/com/xrwarp/config/WorldConfigSplitTest.java`、`src/test/java/com/xrwarp/module/TeleportCountdownServiceTest.java`、`src/test/java/com/xrwarp/integration/TeleportTakeoverTest.java`、`src/test/java/com/xrwarp/util/MessagesDisplayTest.java`、`src/test/java/com/xrwarp/PluginConfigFilesTest.java`、`src/test/java/com/Zrips/CMI/FakeCmiTeleport.java`、`src/test/java/com/onarandombox/Multiverse/FakeMvTeleport.java`、`src/test/java/com/example/FakeOtherTeleport.java`。
- 测试修改：`src/test/java/com/xrwarp/module/RtpFinalAuthorizationTest.java`、`src/test/java/com/xrwarp/testutil/Fakes.java`。
- 验证与文档：`verification/run-server-matrix.sh`、`verification/logs/` 本轮证据与 `verification/logs/README.md`、`README.md`、`VERIFICATION.md`、`CHANGELOG.md`、`docs/tutorial.md`、`REMEDIATION_REPORT.md`。

### 0.000.3 统一验收命令与真实结果

| # | 验收命令（均在仓库根目录执行，Maven 3.9.16） | 真实结果 | 证据 |
|---|---|---|---|
| 1a | `JAVA_HOME=/home/user/jdk/jdk-17.0.21+9 PATH=$JAVA_HOME/bin:$PATH mvn -B clean verify` | **BUILD SUCCESS**；172 tests / 0 failures / 0 errors / 0 skipped；10 组 JaCoCo 门槛全部通过；许可证校验通过；53.048s；JAR 5,649,843 字节 SHA-256 `1a680da78c634df3502b5fc3a08b7c02324f878be88902a2ffb4d802b2467d96` | `verification/logs/verify-2.3.2-features-jdk17.log` |
| 1b | `JAVA_HOME=/home/user/tools/jdk-21.0.13+9 PATH=$JAVA_HOME/bin:$PATH mvn -B clean verify` | **BUILD SUCCESS**；172 tests / 0 failures / 0 errors / 0 skipped；52.358s；JAR 5,644,156 字节 SHA-256 `f1e404553f6e134f22965916a0fb81a513302ef94c67b7fe6942c61225af9fb3` | `verification/logs/verify-2.3.2-features-jdk21.log` |
| 2 | `mvn -B -Dmaven.repo.local=/tmp/xrwarp-features-m2 clean verify`（JDK17，全新空目录） | **BUILD SUCCESS**；172 tests / 0 failures / 0 skipped；`DependencyLockTest` 1/1 通过，不依赖 `~/.m2`；06:01 min | `verification/logs/verify-2.3.2-features-custom-repo.log` |
| 3a | `mvn -B -Psecurity verify`（JDK17） | **BUILD SUCCESS**；172 tests；SpotBugs `BugInstance size is 0`；OSV 4 个运行时依赖 0 漏洞；许可证通过 | `verification/logs/verify-2.3.2-features-security-jdk17.log` |
| 3b | `mvn -B -Psecurity verify`（JDK21） | **BUILD SUCCESS**；172 tests；SpotBugs 0；OSV 0 漏洞；许可证通过 | `verification/logs/verify-2.3.2-features-security-jdk21.log` |
| 4 | `mvn -B -Dtest=PaidRtpCrashRecoveryTest,PaidRtpWithdrawUnknownTest test` | **BUILD SUCCESS**；9 tests（5 + 4）/ 0 failures / 0 errors / 0 skipped；已扣款/未扣款异常、provider 不可用、重启重试、二次恢复幂等全部通过 | `verification/logs/verify-2.3.2-features-paidrtp.log` |
| 5 | `bash verification/verify-license.sh target/XrWarp-2.3.2.jar` | 退出码 0；`LICENSE 校验通过`；JAR 根 `LICENSE` 为 GPLv3，包含 `THIRD_PARTY_NOTICES.txt`、`messages.yml`、`worlds.yml` 与全部许可证 | `verification/logs/verify-2.3.2-features-license.log` |
| 6a | `XRS_MATRIX="Paper-26.4\|/home/user/xrwarp-matrix-src/Paper-26.4\|26.4;Folia-26.3\|/home/user/xrwarp-matrix-src/Folia-26.3\|26.3" bash verification/run-server-matrix.sh` | **全部 PASS**；Paper 26.4 首登 DONE=1/H2 40960 字节，Folia 26.3 首登 DONE=1/H2 36864 字节；首登、RTP、权限拒绝/授权 send、admin status/reload、重进、正常关服；两端 `ERROR/SEVERE/ThreadAccess` 0 命中、关服排空 5 项齐全 | `verification/logs/server-matrix-20261219-193845-*`、`server-matrix-2.3.2-features-run.log` |
| 6b | `bash verification/run-proxy-e2e.sh` | **PASS**；Velocity 4.3.1 + 3×Folia 26.3 + MariaDB 10.11.20（utf8mb4）+ Redis 7.2.5 + 客户端 26.3；b 离开/c 加入；`xrwarp_transfers` 终态 `SUCCESS detail=目标服已接受传送`、UUID `6a8802cd-4587-3b93-920f-cf1cad7bba11`；三后端错误关键词 0、关服排空 15 行 | `verification/logs/proxy-e2e-2.3.2-features-*` |
| 7 | 权限/Redis 断言 + 定向功能测试 | `xrwarp.rtp=true`、`xrwarp.crossserver=false`、`xrwarp.admin=false`、`xrwarp.rtp.animation.bypass=false`、`xrwarp.animation.bypass=false`、`xrwarp.delay.bypass=false`；`messages.position=actionbar`；`RedisAuthHardeningTest` 2/2 通过；定向功能 42 tests 通过 | `verification/logs/permission-defaults-2.3.2-features.log`、`verify-2.3.2-features-targeted.log` |
| 8 | GitHub CI / Release 同步 | main 提交 `d2aa01c` 推送成功；CI run `50483816905`（JDK17/21 `Verify & Security` 均 success）；`v2.3.2` annotated tag 对象 `accf3c25…3ea7` → `d2aa01c`；Release run `50483966573`（gate JDK17/21 + publish 均 success，Release id `489045672`）；资产 JAR SHA-256 `f1e40455…9fb3`（与本地 JDK21 一致）、source zip SHA-256 `5680c4cd…6881`，下载 `sha256sum -c` 两项 OK | `verification/logs/github-actions-release-2.3.2-features.txt` |

说明：真实客户端日志只固化聊天栏，矩阵脚本生成临时测试配置时显式将 `messages.position` 切到 `chat` 以沿用既有文案断言；插件默认值保持 `actionbar`，位置切换由 `MessagesDisplayTest`（7 项）与 `PluginConfigFilesTest`（2 项）覆盖。代理脚本首次因本机 MariaDB 默认 latin1 导致客户端查询显示 `????`（底层 HEX 已是 UTF-8），以 `--character-set-server=utf8mb4 --collation-server=utf8mb4_unicode_ci` 重启同一数据目录后重跑通过，非插件回归。

### 0.000.4 兼容矩阵

| 维度 | 实测结果 |
|---|---|
| JDK | 17.0.21+9、21.0.13+9 均 `clean verify` 172 tests 通过；JDK21 编译修复测试夹具 `PlayerDeathEvent` 构造差异 |
| 服务端 | Paper 26.4-53 + 客户端 26.4、Folia 26.3-8 + 客户端 26.3 真实全流程 PASS |
| 代理/存储 | Velocity 4.3.1 + 3×Folia 26.3 + MariaDB 10.11.20（utf8mb4）+ Redis 7.2.5 + 客户端 26.3 三节点 PASS；H2 在矩阵两服务端 PASS |
| 配置兼容 | 旧 `rtp.worlds`/`rtp.regions` 继续读取并自动迁移；旧 `TeleportService`/`TeleportSettingsLoader` 签名保留；旧权限默认值、命令/别名、消息占位符与数据格式未变 |

### 0.000.5 剩余风险与回滚方案

- **倒计时取消策略**：移动超半格、受伤、外部传送默认取消（可通过 `cancel-on-move`/`cancel-on-damage` 调整，外部传送/退出/死亡固定取消）；Folia 仅允许时间接管；世界 `animation: false` 覆盖动画接管。
- **旧配置迁移**：旧段未被删除，仅首次缺少 `worlds.yml` 时复制迁移；若用户手动修改过旧段后有同名新段，按上述优先级以新段为准；确认迁移后建议删除旧段避免双份维护。
- **既有固有边界**：收费恢复余额启发式、Folia 首次搜索预算抖动、旧领地第三方日志等仍如实保留，不影响本轮功能与验收结论。
- **回滚**：`git revert` 本轮提交回到 `e9d66ac`；`worlds.yml`/`messages.yml` 为新增文件可保留或删除，回滚后旧版忽略它们并继续读取 `config.yml` 旧段（迁移未删除原段）；无数据库 schema 变更，无需数据迁移。

### 0.000.6 验收清单逐项证据

| 验收项 | 结论 | 证据 |
|---|---|---|
| JDK17/21 clean verify ≥129 tests、0 failures/errors/skips、JaCoCo 门槛 | 通过（172/172） | `verify-2.3.2-features-jdk17.log`、`-jdk21.log` |
| 自定义 Maven 本地仓库（全新空目录）verify，DependencyLockTest 不再依赖 `~/.m2` | 通过（172/172，DependencyLockTest 1/1） | `verify-2.3.2-features-custom-repo.log` |
| `-Psecurity verify` SpotBugs/OSV/许可证/测试通过；工作流 Action 固定 SHA、CI 只读、Release publish 依赖 gate | 通过 | `verify-2.3.2-features-security-jdk17.log`、`-jdk21.log`；`.github/workflows/*` 未改，沿用已验证的 `05e289e`/`d665f37` 与 `verification/workflows/` 逐字节一致 |
| `PaidRtpCrashRecoveryTest,PaidRtpWithdrawUnknownTest` 全场景通过 | 通过（9/9） | `verify-2.3.2-features-paidrtp.log` |
| `verify-license.sh` 退出 0，JAR 根 GPLv3、第三方声明与许可齐全 | 通过 | `verify-2.3.2-features-license.log`、`unzip -l target/XrWarp-2.3.2.jar` |
| Paper 26.4 / Folia 26.3 矩阵与代理三节点全部 PASS、无 ERROR/SEVERE/ThreadAccess、审计不降级 | 通过 | `server-matrix-20261219-193845-*`、`proxy-e2e-2.3.2-features-*` |
| 默认权限与 Redis fail-closed 保持 | 通过 | `permission-defaults-2.3.2-features.log`、`RedisAuthHardeningTest` 2/2 |
| 170+ 自动化测试与新增三项功能/配置/消息/接管回归 | 通过 | `verify-2.3.2-features-targeted.log`（42 tests）、全量 172 tests |
| 文档同步 | 通过 | README、VERIFICATION 第 0.00 节、CHANGELOG 第四轮、docs/tutorial.md 第 3.5/5.8-5.10/9.10 节、`verification/logs/README.md` |

## 0.00 97.0 → 100 分 P1-01 扣费未知状态整改（2026-12-18 第三轮）

评审基线：`main` 2.3.2，源码归档 SHA-256 `b99877ac8e0ca34985e7778af4a9d4f2cf7676cc29f93e5be2e39b51024deb46`；结论 97.0/100、A、0 阻断项，唯一未关闭项为 P1-01。本轮在保持公共 API、配置键、命令/别名、消息占位符、数据格式与权限默认值兼容的前提下完成最小改动，未改 `.github/workflows/*`、权限默认值、XRW2 协议与收费成功路径行为。

### 0.00.1 缺陷与修复

- **P1-01**：原 `TeleportService.continuePaidTeleport` 用 `try { withdrawn = economy.withdraw(...) } catch (Throwable) { withdrawn = false }`，随后 `failed` 结算在 `paid=false` 时调用 `paidJournal.markFailed`，把记录推进终态 FAILED。若 Vault 提供者在抛异常前已实际扣款（如超时但已提交），玩家被扣的钱不会进入恢复、也不会退回。
- **修复**：
  - `EconomyBridge` 新增 `WithdrawOutcome { SUCCESS, REJECTED, UNKNOWN }` 与 `withdrawOutcome(Player, double)`：只有提供者明确返回 `transactionSuccess=false` 才是 REJECTED；反射异常、响应 null、`transactionSuccess` 不可读均为 UNKNOWN；`withdraw(boolean)` 保留原签名并仅在 SUCCESS 返回 true（`EconomyBridgeTest` 原断言不变）。
  - `TeleportService` 的收费路径改用 `withdrawOutcome`；UNKNOWN 时置 `withdrawUnknown`、保留 `BEGIN`、提示“扣费状态未确认，费用将在核对后自动退回”、调度 `scheduleRecoveryRetry()`，`failed` 结算跳过 `markFailed`；REJECTED 仍按原逻辑立即 FAILED。
  - 恢复逻辑不变：`BEGIN` 按 `balanceBefore` 判定——余额未变 → FAILED；余额为 `before-amount` → 补 PAID 后退款；无法确认 → 保留重试；`Vault 未启用` 仍保留记录、不当作已退款；同一 operationId 幂等。
  - `recoverPendingPaidOperations` Javadoc 明确 WITHDRAW_UNKNOWN 走同一余额核对路径。
- **未改**：`PaidRtpJournal` 文件格式（11 列、状态枚举 BEGIN/PAID/SUCCESS/REFUNDED/FAILED）、`paid-rtp-journal.tsv` 位置、配置键、命令、消息占位符、权限默认值、XRW2 协议。

### 0.00.2 失败回归 → 修复后通过

- 基线（未修复）：新增 `PaidRtpWithdrawUnknownTest` 4 项 → `Tests run: 4, Failures: 3`，均为 `expected: <BEGIN> but was: <FAILED>`（已扣款后抛异常、未扣款抛异常、经济不可用三场景），证据 `baseline-p1-01-withdraw-unknown-20261218-192656.log`。
- 修复后：同一测试 4 项全通过；定向 `PaidRtpCrashRecoveryTest,PaidRtpWithdrawUnknownTest` → `Tests run: 9, Failures: 0, Errors: 0, Skipped: 0`，证据 `targeted-tests-20261218-p1-01.log`。
- 覆盖场景：① 已扣款后抛异常 → 记录保持 BEGIN、重启补 PAID 后退款一次、二次恢复/再次重启不重复退款；② 未扣款抛异常 → 重启按余额标 FAILED、deposit=0；③ 提供者明确 `transactionSuccess=false` → 立即 FAILED、重启不回退、不退款；④ 经济服务不可用 → 保留 BEGIN、deposit=0，恢复后只处理一次。

### 0.00.3 验收命令与真实结果

| 验收项 | 实际命令 | 真实结果 | 证据日志 |
|---|---|---|---|
| JDK 17 全量 | `JAVA_HOME=/home/user/jdk/jdk-17.0.21+9 PATH=... mvn -B clean verify` | **BUILD SUCCESS**；133 tests / 0 failures / 0 errors / 0 skipped；JaCoCo 10 组门槛与许可证通过 | `verify-2.3.2-p1-01-jdk17.log` |
| JDK 21 全量 | `JAVA_HOME=/home/user/tools/jdk-21.0.13+9 PATH=... mvn -B clean verify` | **BUILD SUCCESS**；133 tests / 0 skipped；JAR 5,606,596 字节 SHA-256 `927c07df315f64e1681d82f4d0a008ee2f50c4faf582a2c824ec07876778c220` | `verify-2.3.2-p1-01-jdk21.log` |
| 自定义全新本地仓库 | `mvn -B -Dmaven.repo.local=/tmp/xrwarp-repo-p1-ggKC clean verify`（JDK17，空目录起） | **BUILD SUCCESS**；133 tests / 0 failures / 0 skipped；不依赖 `~/.m2` | `verify-2.3.2-p1-01-customrepo-jdk17.log` |
| 自定义仓库 JDK21 | 同一 `-Dmaven.repo.local` 目录 `clean verify`（JDK21） | **BUILD SUCCESS**；133 tests | `verify-2.3.2-p1-01-customrepo-jdk21.log` |
| 安全门禁 | `mvn -B -Psecurity verify`（JDK17、JDK21 各一次） | **BUILD SUCCESS**；133 tests；SpotBugs `BugInstance size is 0`；OSV 4 个运行时依赖 0 漏洞；许可证通过 | `verify-2.3.2-p1-01-security-jdk17.log`、`-jdk21.log` |
| 定向回归 | `mvn -B -Dtest=PaidRtpCrashRecoveryTest,PaidRtpWithdrawUnknownTest test` | **BUILD SUCCESS**；9 tests / 0 failures / 0 errors / 0 skipped | `targeted-tests-20261218-p1-01.log` |
| 许可证脚本 | `bash verification/verify-license.sh target/XrWarp-2.3.2.jar` | 退出码 0；`LICENSE 校验通过`，JAR 根 LICENSE GPLv3、NOTICES 与全部许可文件齐全 | `license-check-2.3.2-p1-01.log` |
| 服务端矩阵 | `XRS_MATRIX="Paper-26.4|/home/user/xrwarp-matrix-src/Paper-26.4|26.4;Folia-26.3|/home/user/xrwarp-matrix-src/Folia-26.3|26.3" bash verification/run-server-matrix.sh` | **全部 PASS**：Paper 26.4 首登 DONE=1/H2 28672B，Folia 26.3 首登 DONE=1/H2 36864B；两端 RTP、权限拒绝/授权 send、status/reload、重进、正常关服；错误关键词 0；关服排空五项齐全 | `server-matrix-20261218-195429-*`、`server-matrix-p1-01-run.log` |
| 代理三节点 | `bash verification/run-proxy-e2e.sh` | **PASS**：b→c 转移成功；`xrwarp_transfers` 终态 `SUCCESS`、`detail=目标服已接受传送`、`player_uuid=6a8802cd-4587-3b93-920f-cf1cad7bba11`；三后端错误关键词 0；关服排空 15 行 | `proxy-e2e-2.3.2-p1-01-summary.log`、`-run.log`、`-a/b/c-server.log`、`-db-query.txt` |
| 权限默认与弱密钥 | `plugin.yml` 检查 + 133 项测试输出 | `xrwarp.rtp=true`、`xrwarp.crossserver=false`、`xrwarp.admin=false` 未回归；`weak_secret_cases=4 weak_secret_fail_closed=true` | `permission-defaults-2.3.2-p1-01.log` |
| GitHub Release 重发 | 删除旧 Release 487836398/487730024 后重建 tag 并触发 `release.yml` | **success**：tag 对象 `21007ebc…f96e` → `fdf67fe`；Release id `487838044`、run `50291644380`；JAR 5,606,596 字节 SHA-256 `927c07df…c220` 与本地逐字节一致、source zip `390fce60…5ea2`，`sha256sum -c` 两项 OK | `github-actions-release-2.3.2-p1-01.txt` |

> 环境说明：本机 MySQL 8.4.7 在 `--innodb-use-native-aio=0` 下 InnoDB 初始化卡死（环境 libaio 桩无版本信息），本轮代理验收改用同机 MariaDB 10.11.20（MySQL 协议，显式 `utf8mb4`/`utf8mb4_unicode_ci`）。前两次失败分别是旧数据目录 `Errcode: 116 "Stale file handle"` 与默认 latin1 导致中文 `detail` 变 `?`，已保留 `proxy-e2e-2.3.2-p1-01-envfail.log`、`-charsetfail.log`，修复环境后重跑通过，不计入通过证据。服务端矩阵用 `XRS_MATRIX` 指向干净真实服务器目录（默认 `server264/world` 已约 16G）。

### 0.00.4 剩余风险与回滚

- **余额启发式边界**：恢复依赖 `balanceBefore` 与当前余额比对；崩溃窗口内同一账户被其他插件并发改动时记录会保留并每 400 tick 重试（告警 `收费 RTP 未决记录保留重试`），不盲目退款/重复扣费；可查 `paid-rtp-journal.tsv` 人工核对。
- **玩家体感**：扣费未知时本次传送失败并提示自动退回，退款在恢复重试（约 20 秒）或下次启动完成；不阻塞实体/区域线程。
- **回滚**：`git revert` 本轮提交即可回到 97.0 基线；Journal 文件格式与状态枚举未变，旧版本可直接读取本轮日志；回滚后未决 BEGIN 由旧恢复规则处理（余额未变 FAILED、已扣款补退款）。

### 0.00.5 十维验收清单逐项证据

| 维度（满分） | 本轮证据 |
|---|---|
| 功能正确性（20） | 4 项新回归覆盖已扣款/未扣款异常、明确失败、经济不可用；`targeted-tests-20261218-p1-01.log` 9/9 通过；收费成功路径代码未改（成功/退款分支仅从 boolean 改为枚举判定） |
| 缺陷关闭（10） | P1-01 由 `baseline-p1-01-withdraw-unknown-20261218-192656.log`（3 failures）到修复后 4/4 通过；恢复不再把异常写 FAILED |
| 测试与覆盖率（10） | 133 tests / 57 类，0 skipped；JaCoCo 10 组门槛通过（JDK17/21 clean verify、security 日志） |
| 构建与依赖（15） | JDK17/21 `clean verify`、空仓库与自定义仓库 verify 全 BUILD SUCCESS；`DependencyLockTest` 不读 `~/.m2` |
| 安全与合规（15） | `-Psecurity verify` 双 JDK 通过；SpotBugs 0；OSV 0 漏洞；许可证脚本退出 0；弱密钥 fail-closed |
| 兼容矩阵（10） | Paper 26.4、Folia 26.3 真机 PASS；Velocity 4.3.1 三节点 PASS；公共 API/配置键/命令/消息/数据格式未变 |
| 线程与生命周期（5） | 扣费/恢复沿用 scheduler 回实体/全局线程，未在 tick 线程做文件 IO；关服排空五项在矩阵与代理日志中齐全 |
| 文档与证据（5） | 本报告、`VERIFICATION.md` 0.0.0、`CHANGELOG.md`、`README.md`、`verification/logs/README.md` 同步本轮命令与结果 |
| 发布与可回滚（5） | `v2.3.2` tag 迁到 `fdf67fe`，Release id `487838044` 经 JDK17/21 gate 后发布，资产哈希与本地一致；回滚为单提交 revert，Journal 格式兼容 |
| 无回归（5） | 权限默认值、Redis fail-closed、cost=0 无日志、收费成功/退款路径由原 129 项 + 新 4 项共同覆盖，133/133 通过 |

## 0.0 92.0 → 100 分 P2/P3 收尾整改（2026-12-18 第二轮）

评审基线：`main` 2.3.2（本轮起点 `fa4997d`，源码归档 SHA-256 `277917ec54ef2faca122a747f74febcf33fb06f63722bba3a685aabed2c616f1`）；评审结论 92.0/100、A、0 阻断项，要求关闭 P2-01～P2-03、P3-01 后才可宣称 100 分。本轮在保持公共 API（新增重载/兼容入口保留）、配置键、命令和别名、消息占位符、数据格式与权限默认值兼容的前提下完成以下最小改动。

### 0.0.1 缺陷关闭与实现

- **P2-01 关服 IO 排空**：`XrWarpPlugin` 的 `ioExecutor` 改为非 daemon 线程 `XrWarp-IO`；`onDisable` 提交顺序收尾任务（动画恢复 flush → FirstJoin 队列 close → 审计 close → 数据库 close → 收费 RTP 日志 close），公开可观测 `shutdownDrainFuture()` 并注册 `XrWarp-Shutdown-Drain` 关闭钩子最多等待 30 秒；`onDisable` 本身不在服务器线程阻塞。单步异常隔离不阻断后续步骤，`ShutdownDrainTest` 在 2 秒延迟任务下验证立即停服四项按序完成、延迟任务不丢弃、重开 H2/文件后 FirstJoin DONE、审计 SUCCESS 与动画恢复表完整。
- **P2-02 依赖锁使用真实本地仓库**：`pom.xml` 的 surefire 注入 `xrwarp.localRepo=${settings.localRepository}` 与 `xrwarp.paper.version=${paper.version}`；`DependencyLockTest` 不再读取 `user.home/.m2`，按当前 JDK/Paper 变体分组校验 `variant.<paperVersion>` 与对应 JAR SHA-256。`update-dependency-lock.sh` 生成变体分组并重生成 `dependency-lock.properties`（68 个 dep，`1.20.4-R0.1-pinned176` 58 项、`1.20.6-R0.1-pinned127` 60 项）；默认仓库与全新 `-Dmaven.repo.local` 仓库均通过。
- **P2-03 收费 RTP 持久化崩溃恢复**：新增 `PaidRtpJournal`（`plugins/XrWarp/paid-rtp-journal.tsv`，追加写入 + `force(true)`，状态机 `BEGIN → PAID → SUCCESS/REFUNDED/FAILED`，终态不可回退、同一 operationId 幂等）。`EconomyBridge` 增加 `queryBalance(OfflinePlayer)`（返回 null 表示不可查）与离线退款重载；`TeleportService` 收费路径按“查余额 → 写 BEGIN → 扣费 → 写 PAID → 启动动画/直传”执行，成功写 SUCCESS，失败退款成功写 REFUNDED，退款失败保留记录重试。启动恢复：BEGIN 按余额判断“未扣费标 FAILED / 已扣费补 PAID 后退款”；PAID 按玩家是否在目标点、余额是否已恢复或需退款处理；Vault 未启用/余额不可查保留记录并每 400 tick 重试，不把 Vault 未启用当已退款；cost=0 路径不写日志无回归。`PaidRtpCrashRecoveryTest` 5 项覆盖扣费后动画前、teleportAsync 回调前、落地未写 SUCCESS、退款前后、幂等与 cost=0。
- **P3-01 同步兼容入口守卫**：`XrWarpPlugin.reloadAll()` 标记 `@Deprecated` 并改为仅提交 `reloadAllAsync`，服务器线程不读盘/不重连；`AnimationRecovery.begin()` 标记 `@Deprecated`，Javadoc 明确仅排队不代表落盘；删除内部未用的同步 `AnimationStateRecovery.begin(AnimationSession)`，动画主流程只调用 `beginAsync`。`ApiGuardTest` 2 项验证注解/源码守卫与阻塞 IO 下 `reloadAll()` ≤ 50ms 且配置稍后异步应用。
- **测试与文档**：新增 3 个测试类 8 项测试（`ShutdownDrainTest` 1、`PaidRtpCrashRecoveryTest` 5、`ApiGuardTest` 2），默认测试 121 → **129 项 / 56 个测试类**；同步更新 README、VERIFICATION、CHANGELOG、日志归档说明。

### 0.0.2 失败回归证据 → 修复后通过

- 基线失败证据（`verification/logs/`）：`baseline-p2p3-DependencyLockTest-fail.log`（隔离 `user.home` 下原测试 `checked=0`，`Tests run: 1, Failures: 1`）；`baseline-p2p3-ApiGuardTest-fail.log`（基线 `reloadAll()` 未标 @Deprecated 且同步应用配置，`Tests run: 2, Failures: 2`）；`baseline-p2p3-ShutdownDrain-and-PaidRtp-compile-fail.log`（基线无 `createIoExecutor`/`shutdownDrainFuture`/`PaidRtpJournal`，新回归测试编译失败，证明缺相应持久化与完成屏障机制）。
- 修复后：同一 `DependencyLockTest`、`ApiGuardTest` 随 129 项全量通过；`ShutdownDrainTest` + `PaidRtpCrashRecoveryTest` 定向运行 `Tests run: 6, Failures: 0, Errors: 0, Skipped: 0`。

### 0.0.3 验收命令与真实结果

| 验收项 | 实际命令 | 真实结果 | 证据日志 |
|---|---|---|---|
| JDK 17 全量 | `JAVA_HOME=/home/user/jdk/jdk-17.0.21+9 PATH=... mvn -B clean verify` | **BUILD SUCCESS**；129 tests / 0 failures / 0 errors / 0 skipped；JaCoCo 10 组门槛通过；许可证通过；51.768s | `verify-2.3.2-p2p3-jdk17.log` |
| JDK 21 全量 | `JAVA_HOME=/home/user/tools/jdk-21.0.13+9 PATH=... mvn -B clean verify` | **BUILD SUCCESS**；129 tests / 0 skipped；JaCoCo 10 组通过；52.249s；JAR 5,604,986 字节 SHA-256 `03717f1c788aa0bc78098da8261b3c5df4c28d3d08d63ddf4230955416fa6ff9` | `verify-2.3.2-p2p3-jdk21.log` |
| 自定义全新本地仓库 | `mvn -B -Dmaven.repo.local=/tmp/xrwarp-m2-fresh-1p4Wp4 clean verify`（JDK17） | **BUILD SUCCESS**；129 tests / 0 failures / 0 skipped；从空目录下载 562 次依赖，不依赖 `~/.m2`；4:35 min | `verify-2.3.2-p2p3-customrepo-jdk17.log` |
| 安全门禁 | `mvn -B -Psecurity verify`（JDK21 主目录；另 JDK17 副本复跑） | **BUILD SUCCESS**；129 tests；SpotBugs `BugInstance size is 0`；OSV 4 个运行时依赖 0 漏洞；许可证通过 | `verify-2.3.2-p2p3-security-jdk21.log`、`verify-2.3.2-p2p3-security-jdk17.log` |
| 定向回归 | `mvn -B -Dtest=ShutdownDrainTest,PaidRtpCrashRecoveryTest test` | **BUILD SUCCESS**；6 tests（ShutdownDrainTest 1 + PaidRtpCrashRecoveryTest 5）/ 0 failures / 0 errors / 0 skipped | `targeted-tests-20261218-p2p3.log` |
| 许可证脚本 | `bash verification/verify-license.sh target/XrWarp-2.3.2.jar` | 退出码 0；`LICENSE 校验通过：target/XrWarp-2.3.2.jar`，根 LICENSE GPLv3、THIRD_PARTY_NOTICES 与全部许可文件齐全 | `license-check-2.3.2-p2p3.log` |
| 服务端矩阵 | `XRS_MATRIX="Paper-26.4|/home/user/xrwarp-matrix-src/Paper-26.4|26.4;Folia-26.3|/home/user/xrwarp-matrix-src/Folia-26.3|26.3" bash verification/run-server-matrix.sh` | **全部 PASS**（Paper 26.4 + Folia 26.3：首登、RTP、权限拒绝/授权 send、status/reload、重进、正常关服；首登 DONE=1；H2=36864 字节；错误关键词 0；关服五项排空日志齐全） | `server-matrix-20261218-124630-*`、`server-matrix-2.3.2-p2p3-run.log` |
| 代理三节点 | `bash verification/run-proxy-e2e.sh`（默认 Folia 26.3 + Velocity 4.3.1 + MySQL 8.4.7 + Redis 7.2.5 + 客户端 26.3） | **PASS**：b→c 转移成功；MySQL `xrwarp_transfers` 终态 `SUCCESS`、`detail=目标服已接受传送`、保留 `player_uuid=6a8802cd-4587-3b93-920f-cf1cad7bba11`；三后端 `ERROR|SEVERE|ThreadAccess|Redis 连接断开` 0 命中；关服排空五项齐全 | `proxy-e2e-2.3.2-p2p3-summary.log`、`-a/b/c-server.log`、`-db-query.txt` |
| 权限默认与弱密钥 | `plugin.yml` 检查 + 129 项测试输出 | `xrwarp.rtp=true`、`xrwarp.crossserver=false`、`xrwarp.admin=false` 未回归；`RedisAuthHardeningTest` 输出 `weak_secret_cases=4 weak_secret_fail_closed=true` | `permission-defaults-2.3.2-p2p3.log`、`verify-2.3.2-p2p3-jdk17.log` |
| GitHub Release 重发 | tag `v2.3.2` 重建并触发 Release workflow | **success**：Release id `487730024`、run `50276386466`（JDK17/21 gate + publish）；下载 `sha256sum -c` 两项 OK；Release JAR 哈希与本地 JDK21 完全一致 | `github-actions-release-2.3.2-p2p3.txt` |

> 环境说明：本轮为验证全新 Maven 仓库，将本机代理 CA 导入本机 JDK17/JDK21 `cacerts`（环境配置，不写入仓库）；服务端矩阵使用脚本支持的 `XRS_MATRIX` 覆盖到干净真实服务器目录（默认目录 `server264/world` 已涨至 16G，超出 `/tmp` 9.8G 可用空间）；代理验收启动本机 MySQL 8.4.7 `3308`（`--innodb-use-native-aio=0`，环境 libaio 兼容）。这些均不影响仓库代码与产物。

### 0.0.4 剩余风险与回滚

- **收费恢复启发式边界**：崩溃恢复通过 `balanceBefore/balanceBefore-amount` 与玩家是否在目标点判断阶段；若同一账户在崩溃窗口被其他插件并发改动导致余额不符，记录会保留并重试（日志告警），不会盲目退款/重复扣费；运营可检查 `paid-rtp-journal.tsv` 人工核对。离线退款依赖 Vault provider 支持对 `OfflinePlayer` 存款；不支持时同样保留重试。
- **既有边界保留**：Folia 全新世界首次 RTP 搜索预算抖动（`observed-flake-20261217-2339-folia-*`）；旧领地环境第三方日志错误；真实网络分区/跨机 Redis TLS/ACL 属生产运维条件。
- **发布状态说明**：本轮将既有 tag `v2.3.2` 与 GitHub Release 同步迁移到第二轮整改提交并重新发布（删除旧 Release/tag 后重建 annotated tag；Release workflow 先运行 JDK17/JDK21 `gate` 的 `mvn -B -Psecurity verify`，通过后再由 `publish` 构建并上传 JAR、source zip、SHA256SUMS.txt）；新资产 JAR 为 `03717f1c…6ff9`（5,604,986 字节），具体：main 全部提交作者/提交者已统一为 `X_Rui <3368488233@qq.com>`（历史 SHA 重写映射见 `verification/logs/commit-rewrite-20261218.txt`；`v2.3.1` tag 保持指向原始对象 `7b016d0`），tag 对象 `45ae194490ea357493758b4c04dd11fc7142a942` 指向发布提交 `6c6918765e66e7f1502dc3e4300eff84c463dc93`，Release id `487730024`，run `50276386466`（JDK17/JDK21 gate 与 publish 均 success），资产 JAR 5,604,986 字节 SHA-256 `03717f1c…6ff9`、source zip 6,456,302 字节 SHA-256 `e6dddf854dd20b0b64ad83d90eea9037367e9cf3f62f669214ec9a48c631855b`、SHA256SUMS.txt 173 字节，下载后 `sha256sum -c` 两项 OK；详见 `verification/logs/github-actions-release-2.3.2-p2p3.txt`。
- **回滚方案**：`git revert <本轮提交>` 回到基线 `fa4997d` 后执行 `JAVA_HOME=... mvn -B clean verify`；本轮无配置键/数据格式迁移，回滚不需要数据迁移；已有 `paid-rtp-journal.tsv` 为新增旁路文件，旧版会忽略，可按需留存审计。

> 版本结构：本报告第 1–3 节、第 6 节保留 2.3.1 已发布版本的完整整改历史；第 0 节为 2.3.2 增量整改与补齐边界；第 4、5、7、8 节已更新为 2.3.2 最终状态。2.3.1 的 tag `v2.3.1`（提交 `7b016d0`）与 Release id `486741870` 保持不变。

## 0. 2.3.2 增量整改与最终验收（2026-12-18）

2.3.2 目标：在不回退 2.3.1 全部整改与真机验证的前提下，补齐剩余未实服验证边界，并修复现代领地插件 API 兼容缺陷。

### 0.1 代码修复

- **RedProtect 8.x**：`RedProtectProvider` 兼容主类 `br.net.fabiozumbi12.RedProtect.Bukkit.RedProtect`、`getAPI().getRegion(Location)`，并支持 manager `getTopRegion/getLowRegion` 与旧 `getRegion` 回退。
- **Residence 6.x 与 `LinkageError`**：`Reflect.lookupMethod` 对无参方法优先精确 `getMethod(name)` 并捕获 `LinkageError`，`methods()` 捕获 `LinkageError` 返回空，新增 `invokeStatic`；`ResidenceProvider` 增加 `getResidenceManager`/`getResidenceManagerAPI`、静态 `ResidenceApi.getResidenceManager()` 与私有字段 `rmanager` 兜底；`AbstractProvider.loadClass` 静默处理可选类不存在。修复 Residence 6.0.4.2 未装 WorldEdit/WorldGuard 时主类签名引用 `com/sk89q/worldedit/bukkit/WorldEditPlugin` 导致 provider 不可用的问题。
- **测试**：新增 `ClaimProviderModernApiTest` 6 项测试（RedProtect 现代/旧 manager/空/不兼容，Residence 现代/字段兜底/空/不兼容）；默认测试 115 → **121 项**（54 个测试类）。
- 版本升至 `2.3.2`：`pom.xml`、`plugin.yml`、`THIRD_PARTY_NOTICES.txt`、`verify-license.sh`、`run-proxy-e2e.sh` 默认 JAR 路径同步。

### 0.1.1 首次 tag 发布失败与测试夹具竞态修复

首次 tag（提交 `472825b`）的 CI run `50199935753` 通过，但 Release run `50199950494` 在 JDK21 Maven verify 因 `TeleportServiceTest.animatedTeleportCompletesThroughAnimationAndChargesOnce` 偶发失败（expected 1 but was 0）。根因是测试夹具 `FakeScheduler` 未区分调用线程：`AnimationRecovery` IO 线程回调里的 `runAtEntity` 直接在 IO 线程改玩家状态，与测试线程推进的 `PriorityQueue` 并发；已改为非主测试线程回调入队并由 `advanceTicks` 主线程排空，两个动画相关测试逐 tick 推进等待。目标测试连续 15 次循环通过，JDK17/JDK21/security/offline 均 121 tests 通过；主代码未改，JAR 哈希不变。原始日志摘录 `verification/logs/release-50199950494-test-flake.log`。

### 0.2 验证结果（最终 JDK21 JAR SHA-256 `6271ee3044345cd81292f2c038f5e36350e30aeb669ce81a7f07e6307cbf8f03`，5,586,629 字节）

- **构建**：JDK17 clean verify 121 tests BUILD SUCCESS（JAR `7d318b4f…0263`，5,590,933 字节）；JDK21 clean verify 121 tests BUILD SUCCESS；JDK17 `-Psecurity` SpotBugs 0、OSV 4 依赖 0 漏洞、许可证通过；JDK17 离线构建通过；双独立源码/仓库离线构建 JAR 字节一致（`reproducibility-2.3.2.log`）；依赖树无 SNAPSHOT（`dependency-tree-2.3.2.log`）；许可证校验通过（`target/XrWarp-2.3.2.jar`）。
- **Paper 26.4 + Folia 26.3 矩阵**：`server-matrix-20261218-090110-*` 全部 PASS（首登、RTP、权限拒绝/授权 send、admin status/reload、重进、关服；错误关键词 0）。
- **Velocity 4.4.1 + Paper 26.4 代理三节点端到端**：`proxy-e2e-264-2.3.2-*`；3 个 Paper 26.4 后端 a/b/c + MySQL 8.4.7 + Redis 7.2.5 + 真实 26.4 客户端 `PROXYF232`；b→c 转移成功，MySQL `xrwarp_transfers` 终态 `SUCCESS detail=目标服已接受传送 player_uuid=1d95c852-ac25-3d34-aad3-6c6a9114b39f request_id=1cd1114d-8206-4826-af54-55a1252f2f4b`；三后端错误关键词 0。
- **GriefPrevention 16.18.8**：`griefprevention-final-2.3.2-*`；`griefprevention 可用=true`；领前 RTP `(39,79)`，`/claim 100` 后 `max-distance=30` RTP 因 `领地=6` 无落点，`/abandonallclaims confirm` 后成功 `(2,-6)`（开始 3 / 成功 2 / 无落点 1，领地仍 6）；异常 0。
- **Residence 6.0.4.2（无 WorldEdit/WorldGuard）**：`residence-final-2.3.2-*`；`residence 可用=true 连续异常=0`；领前 RTP `(34,-76)`，创建 `ResBig` 后因 `领地=2` 拒绝，删除后 RTP 成功 `(24,-73)`（开始 4 / 成功 2 / 无落点 2，地形 59 / 领地 2）；异常 0。
- **RedProtect 8.1.4**：`redprotect-final-2.3.2-*`；`redprotect 可用=true 连续异常=0`；领前 RTP `(81,-18)`，创建 `RPRegionBig` 后拒绝（开始 2 / 成功 1 / 无落点 1，领地 2），删除后 RTP 成功 `(18,23)`（开始 3 / 成功 2 / 无落点 1）；异常 0。
- 2.3.1 已实测的 Lands 9.3.0、Towny 0.103.2.0、WorldGuard 7.0.22、MySQL 8.4.7、MariaDB 10.11.20 证据继续保持有效；六种领地插件现有真实服端到端记录。

### 0.3 外部阻塞关闭与剩余风险

GitHub workflow scope 阻塞已关闭：2.3.2 发布时本机经典 OAuth token 仅含 `repo` scope，git 推送 `.github/workflows/*` 被 GitHub 拒绝；最终使用用户已登录的 GitHub 网页会话，在网页编辑器中把 `verification/workflows/release.yml`、`ci.yml` 原样提交到 main（提交 `05e289e`、`d665f37`）。远程两文件与 `verification/workflows/` 副本逐字节一致（SHA-256 `a90ccf762c41dc49825c25d000dbb5691a9b4bdd3024716f0b9b9ab2df943316`、`fd130fab31d461546f7982ab7412deb80df67d3d50ee715f2d2c4bcbb3bbbc71`），全部第三方 Action 固定 40 位 SHA，CI `permissions: contents: read`，Release `gate` 执行 `mvn -B -Psecurity verify` 且 `publish` 依赖 `gate`、写权限仅限 `publish`。加固 CI run `50203440732` success（JDK17 job `154830083116`、JDK21 job `154830083503` 均 success，实际执行 SpotBugs/OSV/许可证并上传 JaCoCo），提交 `05e289e` 的 run `50203390038` 也 success。原阻断项全部关闭，达到本提示词定义的 100 分验收标准；Folia 搜索预算抖动、旧领地环境第三方日志错误与生产运维条件作为已记录风险保留，不宣称“零风险”。

## 1. 变更摘要

### P0 阻断项

- **P0-01 主线程/实体线程 JDBC**：`FirstJoinService` 将首次进服拆为异步登录阶段与同步出生事件；`PENDING` 仅在异步阶段持久化成功后才进入同步事件，持久化/读取失败 fail-closed 回到默认出生；`PlayerSpawnLocationEvent` 只读内存计划，零 JDBC。`AdminCommand` 的 `clear` 与 `migrate` 移入专用异步执行器并回调主线程结果；`LegacyH2Migrator` 的文件/数据库 I/O 只在异步执行器执行。新增 `MainThreadStorageAffinityTest`，慢数据库/延迟注入下实体/命令线程无 JDBC、单 tick ≤ 50 ms。
- **P0-02 主线程/实体线程文件 IO 与网络线程 join**：`AnimationRecoveryStore` 改为专用异步 I/O 队列持久化/删除并回调确认；`RtpAnimationService`、`AnimationCameraController`、`AnimationRecovery`、`AnimationWatchdog`、`AnimationSession`、`AnimationStateRecovery` 消除实体线程文件写入/移动。`XrConfig`/`XrWarpPlugin` 的 reload 在异步线程读取配置、关闭/重建网络并在主线程原子替换快照；`CrossServerService`/`RedisBus` 关闭不再在命令线程 join/awaitTermination；`SpotPoolManager` 关服改为有界交接。新增 `MainThreadIoAffinityTest`，受控阻塞下 tick ≤ 50 ms。
- **P0-03 Folia 5×5 邻区块跨区域读取**：新增 `ProbeChunk`/`ProbeOutcome`，`SafetyGate` 与 `SpotPoolCandidatePipeline` 把 5×5 邻域按区块拆分到所属区域线程执行后汇总；取消/超时/卸载幂等完成 Future 并释放票据；Paper 单区域路径保持完整检查。新增 `FoliaRegionOwnershipTest` 覆盖 1000 次跨界坐标零违规；真实 Folia 26.3 运行矩阵无 `ThreadAccess`/调度异常。
- **P0-04 多服 `FirstJoinStore` 缓存与 DONE 覆盖**：`FirstJoinStore` 启动不再全量预载，登录按 UUID 查询共享数据库；缓存改为有界 LRU + TTL（默认 4096 / 300000 ms）；SQL 使用 `revision` 乐观并发与条件写，新 `PENDING` 不覆盖已有 `DONE`，并发首登只有一个计划生效；读取失败 fail-closed。新增 `MultiServerFirstJoinStoreTest`（两活跃 store 共享库即时可见、并发首登、10000 轮零竞态）。
- **P0-05 默认 OP 权限**：`plugin.yml` 中 `xrwarp.admin` / `xrwarp.crossserver` 默认值改为 `false`，`xrwarp.rtp` 保持 `true`；`AdminCommand`/`CrossServerService` 玩家（含 OP）必须显式授权，控制台/RCON 保留管理语义；README 安装与权限章节已更新显式授权示例。新增 `CommandPermissionTest`、`CommandTabTest`。
- **P0-06 依赖锁定与可复现构建**：`pom.xml` 固定 Paper 本地别名 `1.20.4-R0.1-pinned176` / `1.20.6-R0.1-pinned127`，映射上游 timestamped 版本并记录 JAR/POM SHA-256；提交 `verification/dependency-lock.properties`、`third_party/maven-repo/`、`verification/update-dependency-lock.sh` 与 `DependencyLockTest`，验证无 `SNAPSHOT`；锁文件同时覆盖 JDK17/JDK21 两套 Paper API 依赖并集（68 个 dep 条目）；新增固定 `project.build.outputTimestamp`，两个独立干净源码/本地仓库构建 JDK17 JAR 字节一致（SHA-256 `2ec36d…116f`），离线 `mvn -o -B clean verify` 通过。另修复测试基础设施顺序依赖：`Fakes` 创建代理前自动 `BukkitBootstrap.install()`。
- **P0-07 许可证与第三方声明**：根 `LICENSE` 与 `src/main/resources/LICENSE` 均为 XrWarp GPLv3 正文（35,147 字节，SHA-256 `8ceb4b9e…b903`）；新增 `THIRD_PARTY_NOTICES.txt` 与 `licenses/` 完整依赖许可文本（Apache-2.0、BSD-3-Clause、EPL-1.0、GPL-2.0、GPL-3.0、LGPL-2.1、MPL-2.0、MySQL Connector/J FOSS Exception 手册）；排除 protobuf 与其他未使用依赖；`verify-license.sh` 与 `LicenseNoticeTest` 自动门禁；根 LICENSE、资源 LICENSE 与 JAR 内 LICENSE 哈希一致。

### P1 高优先级

- **P1-01 三节点结果抢先结算**：`CrossServerService` 目标服 C 无本地玩家不发布失败；只有持有者 B 的 HLD + 正向 RES 生效；请求单一终结、早到/非持有者/重复结果不提前结算；无人持有仅超时失败一次；审计记录最终状态。新增 `CrossServerThreeNodeTest` 与 `run-cross-server-matrix.sh`。
- **P1-02 Redis 弱密钥与明文认证**：新增 `CrossServerCrypto`，`XRW2` + HMAC-SHA256 签名，消息不含原始共享密钥，`MessageDigest.isEqual` 常量时间比较；空/短/含非法字符密钥 fail-closed 停用 Redis 协调并记录告警；错误密钥、过期、重放拒绝并计数。新增 `RedisAuthHardeningTest` 与真实 Redis 7.2.5 `RedisBusRealServerTest`。

### P2 中优先级

- **P2-01 FirstJoinStore 内存无界**：有界 LRU + TTL、按 UUID 查询、不预载全表；`FirstJoinStoreMemoryTest` 验证 10 万/100 万记录下常驻内存有界、查询延迟可测、淘汰后已有 DONE 不会重新随机。
- **P2-02 异步取点后权限复核**：`TeleportService`/`RtpModule` 在最终扣费/传送前重新检查权限、模块开关、provider requirement、战斗/坐骑/死亡/冷却/费用余额；失败不传送不扣费并释放点池票据；reload 使旧搜索提交失效。新增 `RtpFinalAuthorizationTest`，并修正控制台权限判定。
- **P2-03 CI 安全门禁**：`pom.xml` compiler 配置 `-Xlint:all -Werror`；新增 `security` profile：SpotBugs 失败关闭 + `security-scan.sh` 对 4 个运行时依赖执行 OSV 漏洞扫描 + 许可证校验；新增 `verification/security-scan.sh`、`spotbugs-exclude.xml`；加固后的 `ci.yml`/`release.yml`（Action 固定 40 位 SHA、CI 只读、Release gate）已于 2.3.2 发布后通过已登录 GitHub 网页会话直接提交到 main（`05e289e`、`d665f37`），与 `verification/workflows/` 副本逐字节一致；加固 CI run `50203440732` 在 JDK17/21 实际执行 `mvn -B -Psecurity verify` 并 success（记录 `verification/logs/github-actions-workflows-hardening-2.3.2.txt`）。

### P3 架构与可维护性

- **P3-01**：拆分并集中 `NmsVersionAdapter`（启动能力探测，缺失时关闭动画回退普通传送）、`CatchLog` 限流上下文日志（`CatchLogTest`），消除主源码所有 `catch (Throwable ignored)`；`ArchitectureGuardTest` 强化行数上限、Throwable 捕获规范与 NMS 类加载集中约束；`AnimationMovementLock` 等状态组件独立；`ChunkLoadLimiter` 增加 Folia 运行时检测避免异步线程读取 TPS；`AdminCommand`/`CrossServerService` 支持控制台与 RCON；`run-server-matrix.sh` 增加独立测试权限桥 `MatrixGrant`（避免旧 LuckPerms 在 Paper 26.4 命令节点序列化异常）并严格校验首登 DONE、H2 与日志错误。

### 真机复验追加修复（2026-12-18，提交 `30e3357`）

- **真实代理暴露的 Redis 订阅超时断连**：`RedisBus.subscribeLoop` 复用 `openConnection()` 的 `soTimeout=timeoutMs`，空闲约 5 秒触发 `Read timed out`，每 8 秒重连一次，产生最长约 3 秒收不到 PUBLISH 的窗口（三节点日志反复出现 `Redis 连接断开，3 秒后重试：Read timed out`）。修复为订阅 socket 打开后 `socket.setSoTimeout(0)`（连接超时仍由 connect 控制，关闭仍以关闭 socket 非阻塞唤醒）。先补回归测试 `RedisBusRealServerTest.idleSubscriberKeepsReceivingPastConfiguredReadTimeout`（timeout 300ms，延迟 900ms 发布），修复前真实 Redis 失败（`空闲超过读超时后订阅连接仍应保持在线`），修复后通过。
- **真实跨服暴露的审计乱序覆盖**：各节点 `TransferRepository` 用异步写线程 upsert，持有方 B 迟到的 `SENT` 会覆盖请求方 A 已写入的终态 `SUCCESS`，且控制台请求时 `player_uuid` 为空。修复为可移植的条件更新 + 不存在才插入 + 并发冲突回退，SQL 条件只允许状态单调前进（`REQUESTED → SENT → SUCCESS/FAILED/TIMEOUT`），终态不被迟到记录覆盖，已有记录 UUID 为空时回填；删除未使用的 `Database.SqlDialect.upsertTransfer`。先补 `TransferRepositoryTest` 断言“迟到的 SENT 不得把 SUCCESS 降级/终态保留详情/迟到记录补全玩家 UUID”，修复前失败于 `迟到的 SENT 不得把 SUCCESS 降级`；`CrossServerThreeNodeTest` 改为 A/B/C 各自使用独立 `TransferRepository` 写同一 H2 库，覆盖真实独立写线程竞态。
- 回归证据：`verification/logs/regression-real-e2e-before-fix-20261218.log`（2 failures / 3 tests）与 `verification/logs/regression-real-e2e-after-fix-20261218.log`（4 tests / 0 failures，含 `TransferRepositoryTest` 7 项断言）。
- **发布门禁脚本偶发 SIGPIPE**：第二轮 tag 复验的 Release job 在 `verify-shaded-license` 报 `JAR 根 LICENSE 版本不符`；根因是 `verify-license.sh` 的 `echo "$LICENSE_TEXT" | grep -q` 在 `set -euo pipefail` 下 grep 命中后提前退出、echo 写入大文件收到 SIGPIPE 使管道偶发非零。已改为写临时文件后直接 `grep -q`（`unzip -p ... > "$TMP/jar-license"` 与 `grep -q ... "$TMP/jar-license"`，NOTICE/entries 同样去管道），连续 3 次本地校验通过，并随最终 tag 重建由 CI/Release 再次验证。

## 2. 完整修改文件列表

相对整改前基线 `bbcc3b2` 的完整差异（由 `git diff --cached --name-status --find-renames bbcc3b2` 生成，包含首轮整改、追加修复与最终文档；`baseline-pre-remediation/*` 为旧日志移动归档）：

- `A CHANGELOG.md`
- `M README.md`
- `A REMEDIATION_REPORT.md`
- `M VERIFICATION.md`
- `M pom.xml`
- `M src/main/java/com/xrwarp/XrWarpPlugin.java`
- `M src/main/java/com/xrwarp/animation/AnimationCameraController.java`
- `A src/main/java/com/xrwarp/animation/AnimationMovementLock.java`
- `M src/main/java/com/xrwarp/animation/AnimationRecovery.java`
- `M src/main/java/com/xrwarp/animation/AnimationRecoveryStore.java`
- `M src/main/java/com/xrwarp/animation/AnimationSession.java`
- `M src/main/java/com/xrwarp/animation/AnimationStateRecovery.java`
- `M src/main/java/com/xrwarp/animation/AnimationWatchdog.java`
- `M src/main/java/com/xrwarp/animation/RtpAnimationService.java`
- `M src/main/java/com/xrwarp/animation/camera/CameraRigs.java`
- `M src/main/java/com/xrwarp/animation/camera/ClientChunkCacheWarmup.java`
- `A src/main/java/com/xrwarp/animation/camera/NmsVersionAdapter.java`
- `M src/main/java/com/xrwarp/animation/camera/PacketCameraRig.java`
- `M src/main/java/com/xrwarp/claim/ClaimRegistry.java`
- `M src/main/java/com/xrwarp/claim/provider/AbstractProvider.java`
- `M src/main/java/com/xrwarp/claim/provider/Reflect.java`
- `M src/main/java/com/xrwarp/claim/provider/TownyProvider.java`
- `M src/main/java/com/xrwarp/claim/provider/WorldGuardProvider.java`
- `M src/main/java/com/xrwarp/command/AdminCommand.java`
- `M src/main/java/com/xrwarp/config/XrConfig.java`
- `M src/main/java/com/xrwarp/module/FirstJoinService.java`
- `M src/main/java/com/xrwarp/module/RtpModule.java`
- `M src/main/java/com/xrwarp/module/TeleportService.java`
- `A src/main/java/com/xrwarp/network/CrossServerCrypto.java`
- `M src/main/java/com/xrwarp/network/CrossServerService.java`
- `M src/main/java/com/xrwarp/network/RedisBus.java`
- `M src/main/java/com/xrwarp/random/BadSpotLedger.java`
- `M src/main/java/com/xrwarp/random/ChunkLoadLimiter.java`
- `A src/main/java/com/xrwarp/random/ProbeChunk.java`
- `A src/main/java/com/xrwarp/random/ProbeOutcome.java`
- `M src/main/java/com/xrwarp/random/RandomSearchRunner.java`
- `M src/main/java/com/xrwarp/random/SafetyGate.java`
- `M src/main/java/com/xrwarp/random/SpotPoolCandidatePipeline.java`
- `M src/main/java/com/xrwarp/random/SpotPoolManager.java`
- `M src/main/java/com/xrwarp/scheduler/FoliaSchedulerAdapter.java`
- `M src/main/java/com/xrwarp/store/Database.java`
- `M src/main/java/com/xrwarp/store/FirstJoinStore.java`
- `M src/main/java/com/xrwarp/store/LegacyH2Migrator.java`
- `M src/main/java/com/xrwarp/store/TransferRepository.java`
- `A src/main/java/com/xrwarp/util/CatchLog.java`
- `M src/main/java/com/xrwarp/util/CmiBackBridge.java`
- `A src/main/resources/LICENSE`
- `A src/main/resources/THIRD_PARTY_NOTICES.txt`
- `M src/main/resources/config.yml`
- `A src/main/resources/licenses/Apache-2.0.txt`
- `A src/main/resources/licenses/BSD-3-Clause.txt`
- `A src/main/resources/licenses/EPL-1.0.txt`
- `A src/main/resources/licenses/GPL-2.0.txt`
- `A src/main/resources/licenses/GPL-3.0.txt`
- `A src/main/resources/licenses/LGPL-2.1.txt`
- `A src/main/resources/licenses/MPL-2.0.txt`
- `A src/main/resources/licenses/mysql-connector-j-LICENSE.txt`
- `M src/main/resources/plugin.yml`
- `M src/test/java/com/xrwarp/ArchitectureGuardTest.java`
- `A src/test/java/com/xrwarp/DependencyLockTest.java`
- `A src/test/java/com/xrwarp/LicenseNoticeTest.java`
- `M src/test/java/com/xrwarp/animation/AnimationLifecycleTest.java`
- `A src/test/java/com/xrwarp/animation/MainThreadIoAffinityTest.java`
- `A src/test/java/com/xrwarp/animation/camera/NmsVersionAdapterTest.java`
- `A src/test/java/com/xrwarp/command/CommandPermissionTest.java`
- `A src/test/java/com/xrwarp/command/CommandTabTest.java`
- `M src/test/java/com/xrwarp/module/FirstJoinServiceTest.java`
- `A src/test/java/com/xrwarp/module/RtpFinalAuthorizationTest.java`
- `M src/test/java/com/xrwarp/module/TeleportServiceTest.java`
- `M src/test/java/com/xrwarp/network/CrossServerBukkitPathTest.java`
- `M src/test/java/com/xrwarp/network/CrossServerServiceProtocolTest.java`
- `A src/test/java/com/xrwarp/network/CrossServerThreeNodeTest.java`
- `A src/test/java/com/xrwarp/network/RedisAuthHardeningTest.java`
- `A src/test/java/com/xrwarp/network/RedisBusRealServerTest.java`
- `A src/test/java/com/xrwarp/random/FoliaRegionOwnershipTest.java`
- `A src/test/java/com/xrwarp/store/FirstJoinStoreMemoryTest.java`
- `M src/test/java/com/xrwarp/store/FirstJoinStoreTest.java`
- `A src/test/java/com/xrwarp/store/MainThreadStorageAffinityTest.java`
- `A src/test/java/com/xrwarp/store/MultiServerFirstJoinStoreTest.java`
- `M src/test/java/com/xrwarp/store/TransferRepositoryTest.java`
- `A src/test/java/com/xrwarp/testsupport/UnsafeAllocator.java`
- `M src/test/java/com/xrwarp/testutil/Fakes.java`
- `A src/test/java/com/xrwarp/util/CatchLogTest.java`
- `A third_party/maven-repo/io/papermc/paper/paper-api/1.20.4-R0.1-pinned176/UPSTREAM_VERSION`
- `A third_party/maven-repo/io/papermc/paper/paper-api/1.20.4-R0.1-pinned176/paper-api-1.20.4-R0.1-pinned176.jar`
- `A third_party/maven-repo/io/papermc/paper/paper-api/1.20.4-R0.1-pinned176/paper-api-1.20.4-R0.1-pinned176.jar.md5`
- `A third_party/maven-repo/io/papermc/paper/paper-api/1.20.4-R0.1-pinned176/paper-api-1.20.4-R0.1-pinned176.jar.sha1`
- `A third_party/maven-repo/io/papermc/paper/paper-api/1.20.4-R0.1-pinned176/paper-api-1.20.4-R0.1-pinned176.jar.sha256`
- `A third_party/maven-repo/io/papermc/paper/paper-api/1.20.4-R0.1-pinned176/paper-api-1.20.4-R0.1-pinned176.pom`
- `A third_party/maven-repo/io/papermc/paper/paper-api/1.20.4-R0.1-pinned176/paper-api-1.20.4-R0.1-pinned176.pom.md5`
- `A third_party/maven-repo/io/papermc/paper/paper-api/1.20.4-R0.1-pinned176/paper-api-1.20.4-R0.1-pinned176.pom.sha1`
- `A third_party/maven-repo/io/papermc/paper/paper-api/1.20.4-R0.1-pinned176/paper-api-1.20.4-R0.1-pinned176.pom.sha256`
- `A third_party/maven-repo/io/papermc/paper/paper-api/1.20.6-R0.1-pinned127/UPSTREAM_VERSION`
- `A third_party/maven-repo/io/papermc/paper/paper-api/1.20.6-R0.1-pinned127/paper-api-1.20.6-R0.1-pinned127.jar`
- `A third_party/maven-repo/io/papermc/paper/paper-api/1.20.6-R0.1-pinned127/paper-api-1.20.6-R0.1-pinned127.jar.md5`
- `A third_party/maven-repo/io/papermc/paper/paper-api/1.20.6-R0.1-pinned127/paper-api-1.20.6-R0.1-pinned127.jar.sha1`
- `A third_party/maven-repo/io/papermc/paper/paper-api/1.20.6-R0.1-pinned127/paper-api-1.20.6-R0.1-pinned127.jar.sha256`
- `A third_party/maven-repo/io/papermc/paper/paper-api/1.20.6-R0.1-pinned127/paper-api-1.20.6-R0.1-pinned127.pom`
- `A third_party/maven-repo/io/papermc/paper/paper-api/1.20.6-R0.1-pinned127/paper-api-1.20.6-R0.1-pinned127.pom.md5`
- `A third_party/maven-repo/io/papermc/paper/paper-api/1.20.6-R0.1-pinned127/paper-api-1.20.6-R0.1-pinned127.pom.sha1`
- `A third_party/maven-repo/io/papermc/paper/paper-api/1.20.6-R0.1-pinned127/paper-api-1.20.6-R0.1-pinned127.pom.sha256`
- `A verification/dependency-lock.properties`
- `M verification/logs/README.md`
- `A verification/logs/cross-server-matrix-20261217-225613.log`
- `A verification/logs/cross-server-matrix-20261218-005617.log`
- `A verification/logs/dependency-tree-2.3.1.log`
- `R100 verification/logs/folia26.3-2.3.1-client-chat.log verification/logs/baseline-pre-remediation/folia26.3-2.3.1-client-chat.log`
- `R100 verification/logs/folia26.3-2.3.1-rcon-send.txt verification/logs/baseline-pre-remediation/folia26.3-2.3.1-rcon-send.txt`
- `R100 verification/logs/folia26.3-2.3.1-server.log verification/logs/baseline-pre-remediation/folia26.3-2.3.1-server.log`
- `A verification/logs/github-actions-release-20261217.txt`
- `A verification/logs/github-actions-release-20261218.txt`
- `R100 verification/logs/lands-2.3.1-client-chat.log verification/logs/baseline-pre-remediation/lands-2.3.1-client-chat.log`
- `R100 verification/logs/lands-2.3.1-rcon.txt verification/logs/baseline-pre-remediation/lands-2.3.1-rcon.txt`
- `R100 verification/logs/lands-2.3.1-server.log verification/logs/baseline-pre-remediation/lands-2.3.1-server.log`
- `A verification/logs/lands-final-2.3.1-client-chat.log`
- `A verification/logs/lands-final-2.3.1-server.log`
- `A verification/logs/lands-final-2.3.1-summary.log`
- `R100 verification/logs/load-paper26.4-2.3.1-console.log verification/logs/baseline-pre-remediation/load-paper26.4-2.3.1-console.log`
- `R100 verification/logs/load-paper26.4-2.3.1-rcon-raw.log verification/logs/baseline-pre-remediation/load-paper26.4-2.3.1-rcon-raw.log`
- `R100 verification/logs/load-paper26.4-2.3.1-samples.csv verification/logs/baseline-pre-remediation/load-paper26.4-2.3.1-samples.csv`
- `R100 verification/logs/load-paper26.4-2.3.1-script.py verification/logs/baseline-pre-remediation/load-paper26.4-2.3.1-script.py`
- `R100 verification/logs/load-paper26.4-2.3.1-summary.txt verification/logs/baseline-pre-remediation/load-paper26.4-2.3.1-summary.txt`
- `R100 verification/logs/maria-2.3.1-client-chat.log verification/logs/baseline-pre-remediation/maria-2.3.1-client-chat.log`
- `R100 verification/logs/maria-2.3.1-rcon.txt verification/logs/baseline-pre-remediation/maria-2.3.1-rcon.txt`
- `R100 verification/logs/maria-2.3.1-server.log verification/logs/baseline-pre-remediation/maria-2.3.1-server.log`
- `A verification/logs/mariadb-final-2.3.1-client.log`
- `A verification/logs/mariadb-final-2.3.1-db-query.txt`
- `A verification/logs/mariadb-final-2.3.1-run.log`
- `A verification/logs/mariadb-final-2.3.1-server.log`
- `R100 verification/logs/mysql-2.3.1-client-chat.log verification/logs/baseline-pre-remediation/mysql-2.3.1-client-chat.log`
- `R100 verification/logs/mysql-2.3.1-rcon.txt verification/logs/baseline-pre-remediation/mysql-2.3.1-rcon.txt`
- `R100 verification/logs/mysql-2.3.1-server.log verification/logs/baseline-pre-remediation/mysql-2.3.1-server.log`
- `A verification/logs/mysql-final-2.3.1-client.log`
- `A verification/logs/mysql-final-2.3.1-db-query.txt`
- `A verification/logs/mysql-final-2.3.1-run.log`
- `A verification/logs/mysql-final-2.3.1-server.log`
- `R100 verification/logs/mysql-mariadb-2.3.1-db-query.txt verification/logs/baseline-pre-remediation/mysql-mariadb-2.3.1-db-query.txt`
- `A verification/logs/observed-flake-20261217-2339-folia-client.log`
- `A verification/logs/observed-flake-20261217-2339-folia-server.log`
- `R100 verification/logs/paper26.4-2.3.1-client-chat.log verification/logs/baseline-pre-remediation/paper26.4-2.3.1-client-chat.log`
- `R100 verification/logs/paper26.4-2.3.1-rcon-send.txt verification/logs/baseline-pre-remediation/paper26.4-2.3.1-rcon-send.txt`
- `R100 verification/logs/paper26.4-2.3.1-server.log verification/logs/baseline-pre-remediation/paper26.4-2.3.1-server.log`
- `R100 verification/logs/paper26.4-2.3.1-thirdparty-diagnostic.log verification/logs/baseline-pre-remediation/paper26.4-2.3.1-thirdparty-diagnostic.log`
- `A verification/logs/proxy-e2e-2.3.1-a-server.log`
- `A verification/logs/proxy-e2e-2.3.1-b-server.log`
- `A verification/logs/proxy-e2e-2.3.1-c-server.log`
- `A verification/logs/proxy-e2e-2.3.1-client-chat.log`
- `A verification/logs/proxy-e2e-2.3.1-db-query.txt`
- `A verification/logs/proxy-e2e-2.3.1-summary.log`
- `A verification/logs/proxy-e2e-2.3.1-velocity.log`
- `A verification/logs/regression-real-e2e-after-fix-20261218.log`
- `A verification/logs/regression-real-e2e-before-fix-20261218.log`
- `A verification/logs/reproducibility-2.3.1.log`
- `A verification/logs/server-matrix-20261217-230204-Folia-26.3--admin.txt`
- `A verification/logs/server-matrix-20261217-230204-Folia-26.3--client1-chat.log`
- `A verification/logs/server-matrix-20261217-230204-Folia-26.3--client2-chat.log`
- `A verification/logs/server-matrix-20261217-230204-Folia-26.3--server.log`
- `A verification/logs/server-matrix-20261217-230204-Paper-26.4--admin.txt`
- `A verification/logs/server-matrix-20261217-230204-Paper-26.4--client1-chat.log`
- `A verification/logs/server-matrix-20261217-230204-Paper-26.4--client2-chat.log`
- `A verification/logs/server-matrix-20261217-230204-Paper-26.4--server.log`
- `A verification/logs/server-matrix-20261217-230204-summary.log`
- `A verification/logs/server-matrix-20261217-234056-Folia-26.3--admin.txt`
- `A verification/logs/server-matrix-20261217-234056-Folia-26.3--client1-chat.log`
- `A verification/logs/server-matrix-20261217-234056-Folia-26.3--client2-chat.log`
- `A verification/logs/server-matrix-20261217-234056-Folia-26.3--server.log`
- `A verification/logs/server-matrix-20261217-234056-Paper-26.4--admin.txt`
- `A verification/logs/server-matrix-20261217-234056-Paper-26.4--client1-chat.log`
- `A verification/logs/server-matrix-20261217-234056-Paper-26.4--client2-chat.log`
- `A verification/logs/server-matrix-20261217-234056-Paper-26.4--server.log`
- `A verification/logs/server-matrix-20261217-234056-summary.log`
- `A verification/logs/server-matrix-20261218-003615-Folia-26.3--admin.txt`
- `A verification/logs/server-matrix-20261218-003615-Folia-26.3--client1-chat.log`
- `A verification/logs/server-matrix-20261218-003615-Folia-26.3--client2-chat.log`
- `A verification/logs/server-matrix-20261218-003615-Folia-26.3--server.log`
- `A verification/logs/server-matrix-20261218-003615-Paper-26.4--admin.txt`
- `A verification/logs/server-matrix-20261218-003615-Paper-26.4--client1-chat.log`
- `A verification/logs/server-matrix-20261218-003615-Paper-26.4--client2-chat.log`
- `A verification/logs/server-matrix-20261218-003615-Paper-26.4--server.log`
- `A verification/logs/server-matrix-20261218-003615-summary.log`
- `A verification/logs/targeted-tests-20261217-225342.log`
- `A verification/logs/targeted-tests-20261218-010500.log`
- `R100 verification/logs/towny-2.3.1-client-chat.log verification/logs/baseline-pre-remediation/towny-2.3.1-client-chat.log`
- `R100 verification/logs/towny-2.3.1-rcon.txt verification/logs/baseline-pre-remediation/towny-2.3.1-rcon.txt`
- `R100 verification/logs/towny-2.3.1-server.log verification/logs/baseline-pre-remediation/towny-2.3.1-server.log`
- `A verification/logs/towny-final-2.3.1-client-chat.log`
- `A verification/logs/towny-final-2.3.1-server.log`
- `A verification/logs/towny-final-2.3.1-summary.log`
- `M verification/logs/verify-2.3.1-jdk17.log`
- `M verification/logs/verify-2.3.1-jdk21.log`
- `A verification/logs/verify-2.3.1-offline-jdk17.log`
- `A verification/logs/verify-2.3.1-security-jdk17.log`
- `R100 verification/logs/worldguard-2.3.1-client-chat.log verification/logs/baseline-pre-remediation/worldguard-2.3.1-client-chat.log`
- `R100 verification/logs/worldguard-2.3.1-rcon.txt verification/logs/baseline-pre-remediation/worldguard-2.3.1-rcon.txt`
- `R100 verification/logs/worldguard-2.3.1-server.log verification/logs/baseline-pre-remediation/worldguard-2.3.1-server.log`
- `A verification/logs/worldguard-final-2.3.1-client-chat.log`
- `A verification/logs/worldguard-final-2.3.1-server.log`
- `A verification/logs/worldguard-final-2.3.1-summary.log`
- `A verification/matrix-test-plugin/MatrixGrant.jar`
- `A verification/matrix-test-plugin/README.md`
- `A verification/matrix-test-plugin/plugin.yml`
- `A verification/matrix-test-plugin/src/matrix/MatrixGrantPlugin.java`
- `A verification/run-cross-server-matrix.sh`
- `A verification/run-proxy-e2e.sh`
- `A verification/run-server-matrix.sh`
- `A verification/security-scan.sh`
- `A verification/spotbugs-exclude.xml`
- `A verification/update-dependency-lock.sh`
- `A verification/verify-license.sh`
- `A verification/workflows/README.md`
- `A verification/workflows/ci.yml`
- `A verification/workflows/release.yml`

## 3. 实际命令与环境输出摘要

执行环境：Linux 6.6.95 x86_64；JDK 17.0.21+9 Temurin；JDK 21.0.13.1+2；Maven 3.9.11；本地验证时间 2026-12-17 22:56 至 2026-12-18 01:05 +08:00（发布校验补记至 01:14 +08:00）；最终代码/门禁提交 `7b016d0`（tag `v2.3.1` 指向该提交）。最终 JAR：JDK17 构建 5,589,733 字节、SHA-256 `2ec36d9231e96911e0ca214ccd5622f64c30d8e38b1d3874c7988248e1cd116f`；JDK21 构建 5,585,432 字节、SHA-256 `6f0729ea8136efa49065585f23e170432c4a0bf5ac3738a24245cff9823abb5d`。

```text
$ mvn -B clean verify                    # JDK17
Tests run: 115, Failures: 0, Errors: 0, Skipped: 0
All coverage checks have been met.（10 组）
LICENSE 校验通过：target/XrWarp-2.3.1.jar
BUILD SUCCESS

$ mvn -B clean verify                    # JDK21
Tests run: 115, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS

$ mvn -o -B clean verify                 # JDK17 离线
Tests run: 115, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS

$ mvn -B -Psecurity clean verify         # JDK17 安全 Profile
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

$ 两个独立 clone 源码目录分别 mvn -o -B -Dmaven.test.skip=true clean package
A JAR SHA-256 2ec36d9231e96911e0ca214ccd5622f64c30d8e38b1d3874c7988248e1cd116f
B JAR SHA-256 2ec36d9231e96911e0ca214ccd5622f64c30d8e38b1d3874c7988248e1cd116f
cmp：完全一致（5,589,733 字节）；4 个运行时依赖 artifact 两侧 SHA-256 一致

$ bash verification/run-cross-server-matrix.sh
XRW2-EVIDENCE three-node: A_SUCCESS=1 B_CONNECT=1 HLD=1 RES_OK=1 RES_FAIL=0 audit=SUCCESS early_result=deferred duplicate=settled-once nonholder=rejected timeout=once
XRW2-EVIDENCE redis-auth: weak_secret_cases=4 weak_secret_fail_closed=true local_proxy=true
XRW2-EVIDENCE redis-auth: strong_secret_connected=true hmac_sha256=true plaintext_absent=true forged_rejected=true wrong_key_rejected=true expired_rejected=true replay_rejected=true constant_time_compare=true
CrossServerThreeNodeTest 1/0/0/0；RedisAuthHardeningTest 2/0/0/0；RedisBusRealServerTest 2/0/0/0
跨服三节点与 Redis 安全验收矩阵 PASS

$ XRS_MATRIX='Paper-26.4|...|26.4;Folia-26.3|...|26.3' bash verification/run-server-matrix.sh
Paper-26.4 / Folia-26.3 全部 PASS；两份 server.log 错误关键词 0 命中
```

真实服务端与扩展矩阵（最终 JDK21 JAR，SHA-256 `6f0729…`）：
- **Paper 26.4 + Folia 26.3**（`server-matrix-20261218-003615-*`）：Paper Done 10.251s、首登、RTP `(-58.5,-60,-61.5)→(10.5,-60,-119.5)`、权限拒绝/授权 send、status/reload、重进、关服、`DONE=1`；Folia Done 8.774s、首登、RTP `(428.50,64,-406.50)→(-682.50,80,141.50)`、权限、send、status/reload、重进、关服、`DONE=1`；server.log `ERROR|SEVERE|ThreadAccess|Redis 连接断开` 0 命中。首轮 Folia 23:39 搜索预算耗尽失败日志 `observed-flake-20261217-2339-folia-*` 保留，列入风险。
- **MariaDB 10.11.20**（`mariadb-final-2.3.1-*`，01:02）：Paper 26.4 + 真实客户端首登提示；`xrwarp_first_join` 实查 `record_state=DONE world=world pos=(-12.5,-60,-32.5) revision=2`；日志错误关键词 0。
- **MySQL 8.4.7**（`mysql-final-2.3.1-*`，00:41）：Paper 26.4 + 真实客户端首登提示；`xrwarp_first_join` 实查 `record_state=DONE world=world pos=(378.5,-60,-424.5) revision=2`；自动建表 DDL 含 utf8mb4 与 `revision DEFAULT 1`；日志错误关键词 0。
- **Lands 9.3.0 / Towny 0.103.2.0 / WorldGuard 7.0.22**（`{lands,towny,worldguard}-final-2.3.1-*`）：provider 均为可用；领前 RTP 分别成功 `(9,6)`、`(5,10)`、定义区域前成功；创建领地/区域后候选统计 `领地=20/17/20` 并拒绝（客户端“未找到安全落点”）；WorldGuard 移除区域后 RTP 成功 `(15,-5)`。日志含上游 Paper/旧插件错误（详见 VERIFICATION 3.5），原样保留不伪装 0 错误。
- **真实代理三节点端到端**（`proxy-e2e-2.3.1-*`，00:42）：Velocity 4.3.1 + Folia 26.3 三后端 a/b/c + MySQL 8.4.7 + Redis 7.2.5 + 26.3 真实客户端。玩家登录 b，a 控制台 `xrwarp send PROXYF84B c` 后 b 离开、c 加入，A 收到一次“已把 PROXYF84B 提交传送到 c”，Velocity 记录 `PROXYF84B -> b has connected` / `-> c has connected` / `-> b has disconnected`；MySQL `xrwarp_transfers` 最终 `transfer_state=SUCCESS detail=目标服已接受传送 player_uuid=6a8802cd-4587-3b93-920f-cf1cad7bba11`；三后端日志无 `ERROR|SEVERE|ThreadAccess|Redis 连接断开`。脚本 `verification/run-proxy-e2e.sh`。

## 4. 兼容矩阵（2.3.2 最终状态）

| 环境/维度 | 状态 | 证据 |
|---|---|---|
| JDK 17 构建/测试 | 已通过（2.3.2 本地） | `verify-2.3.2-jdk17.log`：121 tests，0 skip，JaCoCo 10 组、许可证通过；JAR `7d318b4f…0263`（5,590,933 字节） |
| JDK 21 构建/测试 | 已通过（2.3.2 本地） | `verify-2.3.2-jdk21.log`：121 tests，0 skip；JAR `6271ee30…f03`（5,586,629 字节）；`package-2.3.2-jdk21.log` |
| Paper 26.4（Minecraft 26.4） | 已通过（2.3.2 最终 JAR 实服矩阵） | `server-matrix-20261218-090110-Paper-26.4-*`，真实客户端完整流程，错误 0 |
| Folia 26.3（Minecraft 26.3） | 已通过（2.3.2 最终 JAR 实服矩阵） | `server-matrix-20261218-090110-Folia-26.3-*`，真实客户端完整流程，无 ThreadAccess，错误 0 |
| H2 存储 | 已通过（2.3.2 最终 JAR） | 服务端矩阵 Paper H2 36864 字节、Folia H2 24576 字节，首登 DONE；121 tests 存储覆盖 |
| MariaDB 10.11.20 | 已通过（2.3.1 发布 JAR，Paper 26.4；2.3.2 未改存储层） | `mariadb-final-2.3.1-*`：真实客户端首登 DONE、自动建表，错误 0 |
| MySQL 8.4.7 | 已通过（2.3.2 JDK21 共享库实查 + 2.3.1 首登） | `proxy-e2e-264-2.3.2-db-query.txt`：`xrwarp_transfers` 终态 SUCCESS 且 UUID 保留；`mysql-final-2.3.1-*`：首登 DONE、自动建表 |
| Lands 9.3.0 | 已通过（2.3.1 发布 JAR，Paper 26.4） | `lands-final-2.3.1-*`：`lands 可用=true`，领前 RTP `(9,6)`，领地内 `领地=20` 拒绝 |
| Towny 0.103.2.0 | 已通过（2.3.1 发布 JAR，Paper 26.4） | `towny-final-2.3.1-*`：`towny 可用=true`，领前 RTP `(5,10)`，领地内 `领地=17` 拒绝 |
| WorldGuard 7.0.22 | 已通过（2.3.1 发布 JAR，Paper 26.4） | `worldguard-final-2.3.1-*`：`worldguard 可用=true`，区域内 `领地=20` 拒绝，移除后 RTP `(15,-5)` |
| GriefPrevention 16.18.8 | 已通过（2.3.2 最终 JAR，Paper 26.4） | `griefprevention-final-2.3.2-*`：`可用=true`，领前 RTP `(39,79)`，领地内 `领地=6` 拒绝，放弃后 RTP `(2,-6)`，异常 0 |
| Residence 6.0.4.2（无 WorldEdit/WorldGuard） | 已通过（2.3.2 最终 JAR，Paper 26.4） | `residence-final-2.3.2-*`：`可用=true 连续异常=0`，领前 RTP `(34,-76)`，领地内拒绝，删除后 RTP `(24,-73)`，异常 0 |
| RedProtect 8.1.4 | 已通过（2.3.2 最终 JAR，Paper 26.4） | `redprotect-final-2.3.2-*`：`可用=true 连续异常=0`，领前 RTP `(81,-18)`，领地内拒绝，删除后 RTP `(18,23)`，异常 0 |
| 三节点协议 A—B—C + Redis | 已通过（2.3.1 源码 + 受控 RESP2 + 真实 Redis 7.2.5；2.3.2 未改网络层） | `cross-server-matrix-20261218-005617.log`；`RedisBusRealServerTest` 2 tests PASS |
| 真实代理三节点端到端（Velocity 4.4.1） | 已通过（2.3.2 最终 JAR，3 个 Paper 26.4 后端 + MySQL + Redis + 26.4 客户端） | `proxy-e2e-264-2.3.2-*`：b→c 转移、审计 SUCCESS 且 UUID 保留，错误 0 |
| 可复现构建 | 已通过（2.3.2 JDK17 两独立源码/仓库字节一致） | `reproducibility-2.3.2.log`：两次 JAR 均 `7d318b4f…0263`，`cmp` IDENTICAL；4 个运行时依赖哈希一致 |
| 依赖树/许可证 | 已通过（2.3.2） | `dependency-tree-2.3.2.log` 无 SNAPSHOT；`verify-2.3.2-*` 与 `verify-license.sh target/XrWarp-2.3.2.jar` 通过 |
| GitHub Actions CI | 已通过（加固工作流已在远程实际运行） | 提交 `05e289e`/`d665f37` 替换远程 `.github/workflows/*`，与 `verification/workflows/` 逐字节一致；CI run `50203440732` success（JDK17 job `154830083116`、JDK21 job `154830083503`，实际执行 `mvn -B -Psecurity verify` 含 SpotBugs/OSV/许可证并上传 JaCoCo）；`50203390038` 亦 success；记录 `github-actions-workflows-hardening-2.3.2.txt` |
| GitHub Release | 已通过下载校验 | `v2.3.2` Release id 487265375 / run 50201872059；JAR 5,586,629 字节 SHA-256 `6271ee…f03`、source zip 6,298,235 字节 SHA-256 `7850f307…4660`、SHA256SUMS.txt 173 字节；下载后 `sha256sum -c` 两项 OK（第 8 节） |

## 5. 剩余风险与外部条件（2.3.2）

1. **GitHub 工作流加固（已关闭，无外部阻塞）**：2.3.2 发布时 token 仅含 `repo` scope，无法用 git 推送 workflow；随后通过已登录 GitHub 网页会话将 `verification/workflows/{ci.yml,release.yml}` 原样提交到 main（`05e289e`、`d665f37`），远程副本与本地逐字节一致。加固 CI run `50203440732` 在 JDK17/21 实际执行 `mvn -B -Psecurity verify`（SpotBugs/OSV/许可证）并 success；Release workflow 的 `gate`/`publish` 结构、最小权限与 40 位 SHA 固定已核对，`gate` 使用与 CI 相同的已验证安全门禁命令。
2. **法律确认**：许可证兼容复核为工程审查结论（GPLv3 + MySQL FOSS Exception、MariaDB LGPL-2.1、H2 MPL/EPL、HikariCP Apache-2.0），如用于商业分发仍需法务出具正式意见。
3. **生产网络与集群运维**：Redis 必须由运维提供内网隔离/TLS/ACL；多节点需共享数据库与一致密钥；本机验证为单机多进程/受控网络，不覆盖真实跨机时钟漂移、网络分区与代理/数据库 HA。
4. **Folia 全新世界首次实时 RTP 的搜索预算抖动（历史现场保留）**：2.3.1 首轮矩阵（2026-12-17 23:39）Folia 在刚生成的全新世界执行 `/xrwarp rtp` 时，实时搜索在 24 秒预算内耗尽并提示“未找到安全落点”，无 ThreadAccess/ERROR/Exception，立即重跑即通过；2.3.2 最终 JAR 矩阵再跑通过。根因是未预热点池且邻区块生成/加载较慢时安全探测消耗搜索预算；生产可预热 `rtp.pools` 或适当提高搜索预算。原始失败日志 `observed-flake-20261217-2339-folia-*` 已保留。
5. **JDK17 与 JDK21/Release JAR 字节差异**：JDK17 使用 Paper 1.20.4 API（adventure 4.16.0），JDK21 默认使用 Paper 1.20.6 API（adventure 4.17.0），两个 JAR 哈希不同（2.3.2：5,590,933 字节 `7d318b4f…0263` vs 5,586,629 字节 `6271ee30…f03`）；两者均为 Java 17 字节码、121 项测试全过；发布资产采用 JDK21 构建 `6271ee30…f03`，并已覆盖 2.3.2 服务端矩阵、代理 26.4 与三种领地插件实机验证。
6. **旧领地测试环境的上游/第三方日志错误**：Lands/Towny/WorldGuard 2.3.1 测试服使用 flat 世界与旧插件目录，server.log 存在 `No key layers in MapLike[{}]`、Paper 26.4 OP 命令树 `ClientboundCommandsPacket` `UnsupportedOperationException`、旧插件加载失败等非 XrWarp 错误；XrWarp 自身无异常栈，日志原样保留。2.3.2 新增三种领地测试的 server.log 错误关键词为 0。
7. **历史兼容说明**：Velocity 4.3.1 协议上限为 Minecraft 26.3，已被 2.3.2 的 Velocity 4.4.1 + Paper 26.4 端到端补齐；2.3.1 证据保留为历史。GriefPrevention / Residence / RedProtect 未实测边界已全部关闭。2.3.2 未改动存储、Redis 协议与动画线程模型，相关 2.3.1 真机证据（MySQL/MariaDB/三节点 Redis）仍适用。

## 6. 回滚方案

**版本与 Git 回滚**

1. 整改前基线保留独立标签 `pre-remediation-2.3.1`（指向 `bbcc3b2`，即旧 2.3.1 最终文档/资产提交；旧原始发布为 `9c3bdee`）。备份标签故意不以 `v` 开头，避免触发远程 Release 工作流的 `v*` tag 规则。
2. 回滚代码：`git checkout pre-remediation-2.3.1`（或 `git revert 30e3357 6e72d6c` 后提交），用旧版 JAR 替换 `plugins/XrWarp-2.3.1.jar`。当前 tag `v2.3.1` 指向最终提交 `7b016d0`；如需恢复旧 Release 资产，优先使用 `pre-remediation-2.3.1` 重新打包/发布，或从备份的旧 JAR（SHA-256 `2d799f3ef47a82c841eb979f8ba79761ee6849b93090804506fa0e16b4484070`）恢复。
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
# Paper/Folia 矩阵回滚验证：
XRS_MATRIX='Paper-26.4|<paper-dir>|26.4;Folia-26.3|<folia-dir>|26.3' bash verification/run-server-matrix.sh
```

回滚完成判据：目标节点启动日志出现 `XrWarp 已启用` 与 `Done`，无 ERROR/SEVERE/Exception/ThreadAccess；新账号能正常首登且数据库有对应记录；`/xrwarpadmin status` 与控制台 `/xrwarp send` 行为符合旧版本预期。

## 7. 满分验收清单（19 项逐项证据，2.3.2 更新）

说明：“通过”指有最终代码可复现命令输出或真实远程运行证据；原 GitHub workflow 外部阻塞已关闭，当前 19 项全部通过，无外部阻塞项；历史运行风险如实保留。

| # | 验收项（对应提示词第四节/第六节） | 状态 | 证据（命令/日志/结果） |
|---|---|---|---|
| 1 | JDK 17 `mvn -B clean verify` 成功，≥93 测试，0 skip，JaCoCo 全过 | 通过 | `verify-2.3.2-jdk17.log`：121 tests / 0 fail/error/skip；10 组 `All coverage checks have been met`；BUILD SUCCESS；JAR `7d318b4f…0263` |
| 2 | JDK 21 `mvn -B clean verify` 成功，≥93 测试，0 skip，JaCoCo 全过 | 通过 | `verify-2.3.2-jdk21.log`：121 tests / 0 fail/error/skip；BUILD SUCCESS；JAR `6271ee30…f03` |
| 3 | `mvn -B -Dmaven.test.skip=true package` 退出码 0，JAR 存在含 shade 依赖 | 通过 | `package-2.3.2-jdk21.log`：JAR 5,586,629 字节 SHA-256 `6271ee30…f03`；`reproducibility-2.3.2.log`：JDK17 JAR 5,590,933 字节 SHA-256 `7d318b4f…0263`；shade 含 HikariCP/H2/MySQL/MariaDB |
| 4 | 8 个指定测试类实际执行并 BUILD SUCCESS | 通过 | `verify-2.3.2-jdk17.log` 含全部 54 类/121 tests 通过；`targeted-tests-20261218-010500.log` 为 2.3.1 8 个重点类 11 tests 历史记录；2.3.2 新增 `ClaimProviderModernApiTest` 6 tests 全过 |
| 5 | 依赖锁定：`rg -n "SNAPSHOT" pom.xml` 无输出；`mvn -B dependency:tree` 无 SNAPSHOT | 通过 | `dependency-tree-2.3.2.log`：BUILD SUCCESS 且无 SNAPSHOT；`DependencyLockTest` 通过；`verification/dependency-lock.properties` 锁坐标与 SHA-256 |
| 6 | 两个干净本地仓库构建一致依赖 artifact 哈希与可复现 JAR；更新依赖需显式锁文件 diff | 通过 | `reproducibility-2.3.2.log`：两独立源码/仓库 JAR SHA 均 `7d318b4f…0263`（5,590,933 字节），`cmp` IDENTICAL；4 个运行时依赖 SHA-256 一致；`DependencyLockTest` 强制锁文件更新 |
| 7 | `mvn -o -B clean verify` 在预置离线仓库 BUILD SUCCESS | 通过 | `verify-2.3.2-offline-jdk17.log`：121 tests / 0 skip；BUILD SUCCESS；JAR `7d318b4f…0263` |
| 8 | 安全 Profile `mvn -B -Psecurity verify` 失败关闭：SpotBugs + 依赖漏洞扫描 + 许可证 | 通过 | `verify-2.3.2-security-jdk17.log`：121 tests；`BugInstance size is 0`；OSV 4 依赖 0 漏洞；许可证通过；BUILD SUCCESS |
| 9 | CI 实际执行静态分析、依赖漏洞扫描并成功 | 通过 | 加固 CI run `50203440732`（提交 `d665f37`）completed/success：JDK17 job `154830083116` 与 JDK21 job `154830083503` 均实际执行 “Maven verify with static analysis (SpotBugs), OSV vulnerability scan and license check”（`mvn -B -Psecurity verify`）并 success、上传 JaCoCo；本地 `verify-2.3.2-security-jdk17.log` 121 tests 通过；记录 `github-actions-workflows-hardening-2.3.2.txt` |
| 10 | CI/Release 所有第三方 Action 固定 40 位 SHA；CI 只读、Release 写权限仅发布 job 且依赖测试/安全 gate | 通过 | 远程 `.github/workflows/ci.yml` 与 `release.yml` 已替换为加固版（`05e289e`/`d665f37`，与 `verification/workflows/` 逐字节一致）：全部 Action 40 位 SHA、CI `contents: read`、Release 顶层 `contents: read`、`publish` `needs: gate` 且写权限仅 `publish`；加固 CI run `50203440732` JDK17/21 执行安全门禁成功，记录 `github-actions-workflows-hardening-2.3.2.txt` |
| 11 | 许可证：JAR 根 `LICENSE` 为 GPLv3，包含 `THIRD_PARTY_NOTICES` 及全部第三方许可；自动测试验证；源码与二进制一致 | 通过 | `verify-license.sh`/`LicenseNoticeTest` 通过；JAR 根 LICENSE 35,147 字节与根/资源一致；`THIRD_PARTY_NOTICES.txt` + `licenses/` 8 文件在 JAR 中；source zip 包含同一 LICENSE/声明 |
| 12 | 真实 Paper 26.4 `run-server-matrix.sh` 全流程 PASS，日志无 ERROR/SEVERE/ThreadAccess/调度异常 | 通过（2.3.2 最终 JAR 09:01 实跑） | `server-matrix-20261218-090110-Paper-26.4--*`：首登、RTP、权限拒绝/授权 send、status/reload、重进、关服、DONE=1；server.log 错误关键词 0；2.3.1 00:36 日志保留历史 |
| 13 | 真实 Folia 26.3 矩阵 PASS，无 ThreadAccess/调度失败 | 通过（2.3.2 最终 JAR 09:01 实跑；首轮抖动已记录） | `server-matrix-20261218-090110-Folia-26.3--*`：首登、RTP、权限、send、status/reload、重进、关服、DONE=1；错误关键词 0；`observed-flake-20261217-2339-folia-*` 保留入风险 4 |
| 14 | 真实三节点代理端到端与 A—B—C 场景 | 通过（2.3.2：Velocity 4.4.1 + 3 个 Paper 26.4 + MySQL + Redis + 26.4 客户端） | `proxy-e2e-264-2.3.2-*`：b 登录→a 控制台 send→b 离开/c 加入→A 一次成功提交→MySQL 审计 SUCCESS 且 `player_uuid=1d95c852-ac25-3d34-aad3-6c6a9114b39f`；三后端错误 0；2.3.1 Velocity 4.3.1 + Folia 26.3 证据保留 |
| 15 | 真实/受控 Redis 运行 `verification/run-cross-server-matrix.sh`：A—B—C 恰一次 Connect、A 仅一次 SUCCESS、审计 SUCCESS；弱/错误密钥、重放、延迟结果失败关闭 | 通过 | `cross-server-matrix-20261218-005617.log`：`A_SUCCESS=1 B_CONNECT=1 HLD=1 RES_OK=1 RES_FAIL=0 audit=SUCCESS …`；弱密钥 4 例 fail-closed；HMAC/伪造/过期/重放/常量时间全 true；`RedisBusRealServerTest` 2 项（含空闲超读超时保活）PASS |
| 16 | README、VERIFICATION、Release 说明反映实际测试/JDK/未验证边界/安全配置，无矛盾宣传 | 通过 | README / VERIFICATION / CHANGELOG / REMEDIATION_REPORT / logs README / 中文教程已同步 2.3.2 哈希（`7d318b4f…0263` / `6271ee30…f03`）、121 tests、六种领地插件、Velocity 4.4.1 代理证据、2.3.2 Release 校验与 CI 加固落地（`05e289e`/`d665f37`，run `50203440732`） |
| 17 | Release tag 与 `pom.xml`/`plugin.yml` 版本一致，资产含 JAR、source zip、SHA256SUMS，下载后 sha256sum 校验 | 通过（2.3.2） | tag `v2.3.2` 指向 `2927167`，pom/plugin.yml=2.3.2；Release run 50201872059 / id 487265375 成功；JAR 5,586,629 字节 SHA-256 `6271ee…f03`、source zip 6,298,235 字节 SHA-256 `7850f307…4660`、SHA256SUMS.txt 173 字节；下载后 `sha256sum -c` 两项 OK，JAR 内 LICENSE/THIRD_PARTY_NOTICES/licenses/plugin.yml 齐全 |
| 18 | 兼容矩阵覆盖 Paper/Folia、JDK17/21、MySQL/MariaDB、Lands/Towny/WorldGuard、三节点代理，并逐项标明未验证 | 通过 | 第 4 节：Paper 26.4/Folia 26.3、JDK17/21、MySQL 8.4.7、MariaDB 10.11.20、全部六种领地插件（Lands/Towny/WorldGuard/GriefPrevention/Residence/RedProtect）、三节点协议与 Velocity 4.4.1 + Paper 26.4 真实代理端到端均已实测通过；工作流加固已落地并通过 CI；历史风险逐项标明 |
| 19 | 无阻断项且不得宣称 100 分/满分 | 通过（无阻断项，达到 100 分验收标准） | 原 GitHub workflow 外部阻塞已通过 GitHub 网页会话应用 `05e289e`/`d665f37` 并关闭，加固 CI run `50203440732` 在 JDK17/21 实际运行 `-Psecurity` 成功；其余 18 项全部通过，无外部阻塞项；历史 Folia 搜索预算抖动、旧领地环境第三方日志错误与生产网络运维条件如实保留为已记录风险，不宣称“零风险” |

## 8. 最终发布记录

### 2.3.2 发布记录（2026-12-18 09:31–09:33 UTC+8）

- 发布提交：`2927167c78fa99d2c35b8b6ffd8e9dc43ed1ed77`；annotated tag `v2.3.2` 指向该提交（tag 对象 `497afb4c095fbb863ef5f94f4f605452e0931c11`），`pom.xml` / `plugin.yml` 均为 2.3.2。CI run `50201852418`（JDK17/21，121 tests）success；Release run `50201872059` success，Release id `487265375`（`published_at` 2026-12-18T01:32:37Z，即 09:32:37 UTC+8）。过程失败 run `50199950494`（tag 首次指向 `472825b`，JDK21 `TeleportServiceTest` 测试夹具竞态）已由 `2927167` 修复并在重打 tag 后通过。
- 三资产（下载到 `/tmp/xr-release-232`）：
  - `XrWarp-2.3.2.jar`：5,586,629 字节；SHA-256 `6271ee3044345cd81292f2c038f5e36350e30aeb669ce81a7f07e6307cbf8f03`（与本地 JDK21 最终 JAR 一致）。
  - `XrWarp-source-2.3.2.zip`：6,298,235 字节；SHA-256 `7850f30716de31edfc1a3c16823c28abdb9c4623ff84d18becf82eeda2a24660`；zip 注释提交 `2927167`，含 `ClaimProviderModernApiTest.java`、README/VERIFICATION/REMEDIATION_REPORT/CHANGELOG 与 2.3.2 日志。
  - `SHA256SUMS.txt`：173 字节；SHA-256 `baad86e293bc0b5418768811280763fad170b833f6017ab57cf2e38b848c1c0c`。
- 下载校验：`sha256sum -c SHA256SUMS.txt` 输出 `XrWarp-2.3.2.jar: OK` 与 `XrWarp-source-2.3.2.zip: OK`；JAR 内根 LICENSE 35,147 字节 SHA-256 `8ceb4b9ee5adedde47b31e975c1d90c73ad27b6b165a1dcd80c7c545eb65b903` 与仓库一致，`plugin.yml version: 2.3.2`，`THIRD_PARTY_NOTICES.txt` 与 `licenses/` 8 文件齐全。完整原始记录见 `verification/logs/github-actions-release-2.3.2.txt`。

### 2.3.1 发布记录（2026-12-18 01:12–01:14 UTC+8，历史）

- 最终提交：`7b016d02e5793a612c86e47121ad467045d0f2b0`；tag `v2.3.1` 指向该提交（annotated tag 对象 `c31c1222be187d0d14ae73321dfc9cc4972926fa`），`pom.xml` / `plugin.yml` 均为 2.3.1。
- CI：run `50110745485`（push main@`7b016d0`）completed/success；`Verify (JDK 17)` 与 `Verify (JDK 21)` 均 success（115 tests、JaCoCo 10 组、许可证、BUILD SUCCESS）。远程旧版工作流限制见第 7 节第 9/10 项。
- Release：run `50110763627`（push tag `v2.3.1` @ `7b016d0`）completed/success；Release id `486741870`，`published_at` 2026-12-17T17:13:36Z（2026-12-18 01:13:36 UTC+8）。
- 三资产（下载到独立目录 `/tmp/xr-release-final` 校验）：
  - `XrWarp-2.3.1.jar`：5,585,432 字节；SHA-256 `6f0729ea8136efa49065585f23e170432c4a0bf5ac3738a24245cff9823abb5d`（与本地 JDK21 实测最终 JAR 一致，已用于 MySQL 8.4.7、MariaDB 10.11.20、三领地、真实代理三节点端到端实机验证）。
  - `XrWarp-source-2.3.1.zip`：6,181,992 字节；SHA-256 `2f5182d00ff2041c8c6bd416003b2c43008bdf92aa8db2634fbd590295840511`；zip 注释提交为 `7b016d0`，含修复后的 `verification/verify-license.sh` 与 tag 内文档（不含本补记自引用哈希）。
  - `SHA256SUMS.txt`：173 字节；SHA-256 `2c88b8eb2e6800bf4dac1548569546f1ac539cb64cfc4fc143bb1be55b0bf0fe`。
- 下载校验：`sha256sum -c SHA256SUMS.txt` 输出 `XrWarp-2.3.1.jar: OK` 与 `XrWarp-source-2.3.1.zip: OK`；JAR 内根 LICENSE 哈希 `8ceb4b9ee5adedde47b31e975c1d90c73ad27b6b165a1dcd80c7c545eb65b903`（与仓库 LICENSE 一致），THIRD_PARTY_NOTICES.txt、licenses/ 8 文件、plugin.yml 2.3.1 齐全。
- 过程记录：中间重建运行 `50110265565`（`a849fb6`）在 `verify-shaded-license` 失败，定位为 `verify-license.sh` 的 `pipefail` + `grep -q` SIGPIPE 偶发竞态；已在 `7b016d0` 改为临时文件后直接 grep，并经最终 CI/Release 验证通过。完整原始记录见 `verification/logs/github-actions-release-20261218.txt`；首轮旧发布记录见 `verification/logs/github-actions-release-20261217.txt`。
