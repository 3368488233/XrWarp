# XrWarp 2.3.5

XrWarp 是面向 Paper / Folia 的进服落点与随机传送插件：首次进服把玩家直接安置到安全落点；`/xrwarp rtp` 在维度、领地与安全规则约束下异步寻点并传送；`/xrwarp send` 通过代理插件消息与 Redis 协调跨服传送。项目以 GNU GPLv3 发布，发布 JAR 内嵌完整第三方声明与许可证正文。

2.3.5 配置统一更新：**所有面向用户的时间配置统一改为 `*-seconds`**（支持 `0.8`、`1.1`、`1.2`、`2.4` 等小数，旧 `*-ms` 仍只读兼容且默认模板不再展示）；`join`、`worlds.yml` 的 `rtp-*` 与 `first-entry-*` 全部支持 `circle / square / rectangle / polygon` 四种形状，**默认统一为方形 `0..10000`（10000×10000 格）**；`worlds.yml` 每个配置项正上方都有中文注释，并在每个世界块内用注释完整展示圆形、矩形、多边形写法；`config.yml` 的 `join` 注释明确 `join.world: world` 与同世界 `first-entry-enabled: true` 同时命中时**全服首登优先、只落一次、不二次传送**；三个世界 `first-entry-enabled` 默认仍为 `false`。点池、搜索与安全数值保持 2.3.4 稳健默认不变。新增 `ConfigSecondsAndShapeTest` 5 项并加强配置注释守卫；本轮 r15 整改后默认套件 **269 tests / 84 个默认测试类**（2.3.5 配置统一当时为 256 tests / 80 个默认测试类）。

2026-12-23 第四轮 100 分整改（r17，P2-1~3、P3-1~4）：`EconomyBridge` 删除按方法名反射探测，改为显式可选取 `WithdrawalQuery` SPI（默认关闭），核验结果只接受 Boolean、枚举和白名单完整字符串（`CHARGED`/`NOT_CHARGED`/`UNKNOWN`，大小写无关），其余一律 `UNKNOWN` 并保留未决；`PaidRtpJournal` 新增每 6 小时时间调度压缩与失败指数退避重试（5 分钟起、上限 6 小时），专用 WAL 写线程串行执行；`XrWarpCommand` 限速窗口改为 `commands.max-per-window` / `commands.window-seconds` 配置（默认 10 次/10 秒，范围校验）且窗口表改为 LRU 硬上界 2048；CI 与 Release 新增 `mcdata-repro`、`storage-smoke`（MySQL 8.4 + MariaDB 11.4）与 `claim-matrix`（真实 Paper 26.4 + WorldGuard 7.0.22）强制门禁；`verification/build-mcdata.sh` 可从上游包与仓库补丁逐字节重建协议归档；`verification/logs` 精简为摘要级记录（完整日志走 CI artifact）。默认套件 **295 tests / 91 个默认测试类**（另有 `RedisBusRealServerTest` 2 项与 `MySqlRealServerTest` 1 项由矩阵启用）。已重建 `v2.3.5` tag/Release 到 r17（annotated tag 对象 `1a484930…`，Release run `51320977710` 8 作业全 success，Release id `494477385`，三资产下载校验通过）。本地实跑 JDK17/JDK21、Maven 3.9.16/3.10.0、`./mvnw`、`-Psecurity`、外部 MySQL/MariaDB、真实 Paper+WorldGuard、Paper 26.4/Folia 26.3 无头矩阵与真实 Redis 三节点全部通过，详见 [VERIFICATION.md](VERIFICATION.md) 第 0.0.0-r17 节与 `verification/logs/README.md`。

2026-12-23 第五轮 100 分整改（r18，P2-1、P2-2、P3-1~4）：收费 RTP 终态记录新增受控人工覆盖 `/xrwarpadmin journal override <操作编号> <success|refunded|failed> <核验说明>`（仅 `xrwarp.admin`/控制台/RCON，写审计日志含操作者、时间、原状态、新状态与说明及 WAL `override:` 凭据，拒绝已 REFUNDED 再次退款）；`EconomyBridge` 将 `Boolean` 返回值降级为显式语义声明，新增配置 `economy.withdrawal-query.boolean-means: unknown|charged`（默认 `unknown`，缺省/非法均按 UNKNOWN 保留未决），自动终结前通过 `verifyWithdrawalDetailed` 把原始返回值、提供者标识、调用时间写入 WAL 核验凭据；`WithdrawalQuery` SPI 文档补齐第三方类加载器可见性、`com.xrwarp:xrwarp:2.3.5` provided 坐标与版本策略；`PaidRtpJournal` 抽取 `PaidRtpJournalCodec`/`CompactionMonitor` 并新增压缩延迟上界评估与回归测试（150ms 注入压缩下未决追加 <=3000ms 完成），连续 3 次压缩失败升级 SEVERE 并在 `/xrwarpadmin status`/`journal` 暴露失败计数与最近失败时间；`MySqlRealServerTest` 缺参数改为含必需系统属性清单与示例命令的 `IllegalStateException` 指引并新增提示内容测试。领地真实矩阵覆盖边界已明确：CI/Release 的真实插件矩阵当前仅 Paper 26.4 + WorldGuard 7.0.22（+ WorldEdit 7.4.7-beta-01），Lands/Towny/GriefPrevention/Residence/RedProtect 当前仅单元测试（fake/反射）覆盖，历史手动实机记录保留但不构成当前 CI 门禁。默认套件 **302 tests / 93 个默认测试类**（另有 `RedisBusRealServerTest` 2 项与 `MySqlRealServerTest` 1 项由矩阵启用）。GitHub Actions CI run `51340457199`（`main @ d9090d5`）9 个作业全部 success（四组 Verify & Security、`mcdata-repro`、真实 `MySQL 8.4 / MariaDB 11.4 storage-smoke`、WorldGuard `claim-matrix`、Paper/Folia `server-matrix`、跨服/Redis `cross-server-matrix`），12 个 artifacts 与下载核验证据见 `verification/logs/r18-github-actions-ci.txt`；Release run `51341380325` 8 个作业全部 success，Release id `494616848`，`v2.3.5` 三资产下载校验通过（JAR 5,820,794 字节 SHA-256 `25728a46…7dba`、source zip 7,782,493 字节 SHA-256 `eb0007ac…9b93`、`SHA256SUMS.txt` 173 字节），证据见 `verification/logs/r18-github-actions-release.txt`。详细命令、20 项清单证据与剩余风险见 [VERIFICATION.md](VERIFICATION.md) 第 0.0.0-r18 节与 [REMEDIATION_REPORT.md](REMEDIATION_REPORT.md) 第 0.0.0-r18 节。

2026-12-23 第六轮整改（r19，消除 r18 剩余边界）：收费 RTP WAL 为调用方提供硬超时上界——`PaidRtpJournal` 新增 `DEFAULT_WRITE_TIMEOUT_MILLIS = 5000`，`enqueueAppend`/`flush`/`compact` 全部经 `CompletableFuture.orTimeout` 在 5000ms 有界完成；写超时后日志置 `available=false` 进入 fail-closed，后续收费状态写入/压缩立即以 `IOException` 拒绝且不改内存状态，首次超时输出中文 `SEVERE` 告警、后续计数告警，`compactionStatusLine()` 追加写入超时次数/最近超时时间/上界；`PaidRtpJournalRetentionTest` 以 200ms 超时和阻塞压缩钩子模拟磁盘挂死断言调用方约 150–2000ms 内得到 `TimeoutException`、日志 fail-closed、后续写入被拒且状态行可见（JVM 无法强制取消内核 `fsync` 线程，但 daemon 写线程与所有调用方业务 Future 均有界且不可再写入）。真实领地矩阵脚本 `verification/run-ci-claim-matrix.sh` 默认 `all` 覆盖 WorldGuard 7.0.22、Towny 0.103.2.0、GriefPrevention 16.18.8、Residence 6.0.4.2（+CMILib 1.6.1.5）、RedProtect 8.1.4 五个公开插件，并支持 Lands 9.3.0 付费授权插件（`XRS_LANDS_JAR`/本地已授权 JAR，SHA-512 固定校验；公开 CI 无授权 JAR 时明确 `SKIP provider=lands reason=licensed_jar_unavailable` 写入 `skipped.txt`/summary，不冒充执行，本地已授权实跑 PASS）；新增 `verification/run-ci-vault-matrix.sh` 真实 Vault 1.7.3 + EssentialsX 2.22.1 与独立 PluginClassLoader 第三方 SPI 提供者（`depend: [Vault, XrWarp]`）四场景矩阵（EssentialsX 扣费/余额不足；SPI true→自动退款 `REFUNDED`；SPI `NOT_CHARGED`→`FAILED` 不退款；SPI 未知→保留 `BEGIN` 未决），并修复第三方提供者晚于 XrWarp 注册 Vault 经济服务时未被识别的问题（`XrWarpPlugin` 监听 `ServiceRegisterEvent` 并在 `completeStartup` 重试 `economy.reload()`，无需手工 reload）；`run-ci-claim-matrix.sh` 默认全量入口自动执行 Vault 矩阵，现有 CI/Release `claim-matrix` 作业无需改 workflow 即覆盖第三方 Vault 提供者真实矩阵；SPI 新增公共 JitPack Maven 仓库发布配置 `jitpack.yml`（JDK17，`./mvnw -B -DskipTests -Dexec.skip=true install` 发布原始 POM），公共坐标为 `com.github.3368488233:XrWarp:2.3.5-r19`（仓库 `https://jitpack.io`），已用干净本地仓库的外部消费者工程编译 `WithdrawalQuery` 实现通过；本地新增 MariaDB 11.4.14 实例实测存储冒烟 PASS（tar.gz SHA-256 `6fa13ea11d07a53ae4795c8c3736dc5aa99c2ef22ece754cff07363dc1faba0d`，`SELECT VERSION()` = `11.4.14-MariaDB`）。默认套件 **303 tests / 93 个默认测试类**（新增 WAL 写超时回归 1 项）；最终可复现 JAR 5,823,499 字节 SHA-256 `e0e1aaae03f58d2f9cb179f739acadf2a70c7d06043b73f66fad975f2af58e17`。GitHub Actions 真实 CI run `51374635823`（`main @ 0e7e205`）attempt 2 全部 9 作业 success（attempt 1 仅 Folia 机器人命令树包解析偶发异常，同提交本地重跑与 rerun 均 PASS，如实记录于 `verification/logs/r19-github-actions-ci.txt`）；Release run `51377373754`（tag `v2.3.5`）8 作业全部 success，Release id `494866776`，三资产下载 `sha256sum -c` 与许可证校验通过（`verification/logs/r19-github-actions-release.txt`）；JitPack 公共 tag `2.3.5-r19`（commit `0e7e205`）构建成功，POM `paper-api` 为 `provided`，JAR 可下载，干净本地 Maven 仓库外部消费者 `provided` 依赖编译 `WithdrawalQuery` 实现 `BUILD SUCCESS`；旧 tag `v2.3.5` 在 JitPack 缓存 r18 失败构建且未登录 JitPack 无法清除，故公共坐标使用 `2.3.5-r19` 并在 `VERIFICATION.md` 如实记录。证据见 [VERIFICATION.md](VERIFICATION.md) 第 0.0.0-r19 节与 `verification/logs/README.md`。

2026-12-24 第七轮 100 分整改（r20，P2-1~4、P3-1~3）：**终态人工覆盖资金语义显式化**——`/xrwarpadmin journal override` 明确为“只修正记录状态与审计，不执行任何扣费或退款；如需退款请由管理员在 economy 侧手工完成”，`messages.yml` 的 `journal-overridden`/`journal-override-usage`/`command.admin-usage`、`AdminCommand` 成功提示与 README/VERIFICATION 使用统一措辞，新增测试断言提示含“只修正记录状态”“不执行任何扣费或退款”；**防重复退款两步绕过**——WAL 升级 16 列并持久化 `everRefunded` 标记，当前 `REFUNDED` 或曾进入 `REFUNDED`（含 `REFUNDED -> FAILED -> REFUNDED` 两步）再覆盖为 `REFUNDED` 一律拒绝并写含原因的 WARNING 审计，旧 11/12/15 列 WAL 无错加载、缺失标记按未退款处理并保留原始状态；**JitPack 公共坐标统一**——`config.yml` 注释与 `WithdrawalQuery` Javadoc 统一为 `com.github.3368488233:XrWarp:2.3.5-r19` 并注明版本同步与 Release 资产 JAR 本地 `install-file` 回退，新增全仓坐标一致性测试；**WAL 超时可配置与受控恢复**——新增 `economy.paid-journal.write-timeout-seconds`（整数 1~120，默认 5，越界/非法回退并告警）与 `/xrwarpadmin journal resume`（仅 `xrwarp.admin`/控制台/RCON；解除 fail-closed、保留全部未决记录并写入含操作者/时间/未决数的审计日志，不自动无限重试）；**架构拆分**——`PaidRtpJournal` 拆出状态机/存储/健康观测/压缩调度/终态索引 5 个同包类，主类降至 637 行（≤640），未放宽 `ArchitectureGuardTest` 800 行阈值；**服务端矩阵有限重试与失败分类**——新增 `classification` 脚本仅将机器人协议/环境异常分类为退出码 75（CI/Release 最多 2 次尝试），插件断言失败退出 1 永不重试且重试耗尽仍阻断发布；**Lands 覆盖边界**——文档明确“公开 CI 不覆盖、需授权 JAR 手工/私有 CI 门禁”，公开 CI 保持诚实 `SKIP provider=lands reason=licensed_jar_unavailable`，私有门禁以 `XRS_REQUIRE_LANDS=1` 缺失即失败，本地授权矩阵六插件全 PASS。默认套件 **313 tests / 97 个默认测试类**（新增 4 个测试类并扩展 `PaidRtpTerminalOverrideTest`，共 +10 项）。本轮本地实跑 Maven 3.10.0 JDK21/JDK17、Maven 3.9.16 JDK21、`./mvnw`（锁定 3.9.16）、`-Psecurity`、真实 Paper 26.4/Folia 26.3 服务端矩阵、六领地插件+Vault 四场景矩阵、MySQL 8.4/MariaDB 11.4 存储冒烟、Redis 三节点矩阵与 Lands 边界验证全部通过，最终可复现 JAR 5,835,791 字节 SHA-256 `3692a92e356d0792867028e9351dd19a66e31a38ee5d4076802111b9da6d8dc6`；远端 GitHub Actions CI run `51493381097`（head `83f9860`）attempt 1 全绿、最终文档树 run `51496062678`（head `185110c`）attempt 2 全绿；最终 tag `v2.3.5`（对象 `739239f` → `185110c`）Release run `51498268251` attempt 3 全绿并发布新 Release id `495569010`（JAR 5,835,791 字节 SHA-256 `3692a92e…8dc6`、source zip 7,892,187 字节 SHA-256 `9e3697b6…3659`，三资产下载校验通过）；详见 [VERIFICATION.md](VERIFICATION.md) 第 0.0.0-r20 节与 `verification/logs/README.md`。

2.3.4 随机落点极速化更新：实时搜索不再在空点池上白等 5 秒，`SpotPoolManager.acquireReady` 立即取点/触发后台补货，空池直接进入实时搜索；Paper 与 Folia 均按 `search.probe-parallelism`（默认 4）批量预加载候选区块并异步观察，谁先加载完成谁先检查；同区块多列从串行改为并发检查，第一列通过即查领地并返回；Folia 的区块票据改在目标区域线程申请并覆盖加载完成到多列检查结束的全窗口，修正倒计时复检时目标区块被卸载误判“地形变化”的问题。新增 `FastSpotLookupTest` 3 项与延迟复检区块重载回归 1 项，默认套件 **235 tests / 73 个默认测试类**；Paper 26.4 预生成世界关闭点池实测 7 个搜索样本 P50 **229ms**、P95 1255ms（登录准备搜索+6 次 RTP，6 次 RTP 均在开始同秒找到落点，无超时/异常）；Paper 26.4 + Folia 26.3 真实客户端矩阵全 PASS（`git show b24dd7f:verification/logs/r12-*`）。普通预生成世界以 1 秒内为目标；Folia 冷世界现场生成新区块仍受物理区块生成耗时限制（实测延迟 RTP 实时搜索约 11s，建议预生成或开启点池预热），安全规则未放宽。 GitHub 发布：main `2758647`、annotated tag `v2.3.4`（对象 `d07f8af87f96981daf886e76e65f759d1b1b01d2`）；CI run `50856496702` 与 Release run `50856496910` 均 success，Release id `491574420`（`https://github.com/3368488233/XrWarp/releases/tag/v2.3.4`）；下载三资产 `sha256sum -c` 两项 OK、JAR 与本地 `target/XrWarp-2.3.4.jar` 逐字节一致并通过许可证校验；JAR SHA-256 `de6f163203b016f92d68b79d907ed856d47449c72a6d16faec51f373b2f64d26`（5,733,250 字节），source zip SHA-256 `d51dcfd9f28b8c7227cc06232e99384e9ef36bf3984072e5af9e911529242e81`（7,937,084 字节）（`git show b24dd7f:verification/logs/github-actions-release-2.3.4.txt`）。


2.3.3 配置可读性与单世界定价更新：`config.yml` 按“模块开关 → 首次进服 → RTP/搜索/安全 → 第三方接管 → 经济/消息 → 存储/跨服”重新归组，删除全局 `rtp.cost` 与旧键重复说明；`worlds.yml` 每个配置项正上方都有逐项中文注释，三个默认世界块显式写出 `rtp-cost: 0`；费用只读取目标世界自己的 `rtp-cost`（不写或 0 免费，正数收费，负数/非法值按 0 并告警，旧 `rtp.cost` 忽略且旧配置键保持只读兼容）。新增 `ConfigLayoutAndPricingTest` 4 项回归覆盖无全局价格、主配置分组顺序、逐项注释、重复键/旧键清理；默认测试 **231 项 / 72 个默认测试类**。 已发布：main 提交 `e8df8cf`、tag `v2.3.3`，CI run `50828651371` 与 Release run `50828666782` 全绿，Release id `491389584`（`https://github.com/3368488233/XrWarp/releases/tag/v2.3.3`）；发布 JAR 5,730,945 字节 SHA-256 `58022812089acdd9cce726c105de1055ef14479de50a3fa8b845bce15f6c6e22`，下载后 `sha256sum -c` 两项 OK 且与本地逐字节一致。

2.3.2 在 2.3.1 整改基础上补齐现代领地插件 API 兼容（RedProtect 8.x、Residence 6.x 无 WorldEdit/WorldGuard 软依赖时的 `LinkageError`）与全部未验证边界：GriefPrevention 16.18.8、Residence 6.0.4.2、RedProtect 8.1.4 均在真实 Paper 26.4 + 客户端完成“provider 可用、领地内拒绝、移除后放行”；Velocity 4.4.1 + 三个 Paper 26.4 后端 + MySQL 8.4.7 + Redis 7.2.5 + 26.4 客户端代理三节点端到端跑通；默认测试增至 121 项（54 个测试类）。CI/Release 加固工作流已通过已登录 GitHub 网页会话落地到远程 main（提交 `05e289e`、`d665f37`，与 `verification/workflows/` 逐字节一致）：CI 只读并在 JDK 17/21 实际执行 `mvn -B -Psecurity verify`（SpotBugs、OSV、许可证），Release `publish` 依赖独立 `gate` 且写权限仅限 `publish`；加固 CI run `50203440732` 两个 job 均 success，详见 `git show b24dd7f:verification/logs/github-actions-workflows-hardening-2.3.2.txt`。完整证据见 [VERIFICATION.md](VERIFICATION.md)，逐项验收与变更清单见 [REMEDIATION_REPORT.md](REMEDIATION_REPORT.md)，版本说明见 [CHANGELOG.md](CHANGELOG.md)。

2026-12-21 第十轮（世界配置重构 + 全库深审）：`worlds.yml` 改为“一世界一配置块”（顶层 key 即真实世界名，`rtp-*`、`first-entry-*`、`rtp-cost` 全部写在该世界块下，复制整块改世界名即可新增世界），并支持按世界单独配置 `/xrwarp rtp` 费用（2.3.2 时为 `0` 免费、不写/负数继承全局 `rtp.cost`；2.3.3 起删除全局价格，只按该世界 `rtp-cost` 执行）；旧版 `worlds.yml` 与旧 `config.yml` 旧段保持兼容，旧段首次迁移自动生成新格式且多区域同世界时回退旧格式不丢区域。默认测试 **227 项 / 71 个默认测试类**（另有 `RedisBusRealServerTest` 2 项由跨服矩阵运行）；先失败回归抓出并修复旧迁移错误合并 `rtp.worlds` 与同名 `rtp.regions`、新版 `first-entry-biomes` 被旧同世界配置抢占两处真实缺陷；JDK17/JDK21 `mvn -B clean verify`、全新空 Maven 仓库 verify、JDK21 `-Psecurity verify`（SpotBugs 0、OSV 4 依赖 0 漏洞）、默认套件 3 轮、指定 6 类 26 tests、许可证全部通过；Paper 26.4 + Folia 26.3 新版扁平配置真实首入矩阵场景 A/B 全 PASS（日志 `git show b24dd7f:verification/logs/r10-*`、`world-first-entry-20261221-205947-*`）；最终 JDK21 可复现 JAR **5,736,003 字节**，SHA-256 `c56ecd50f1d8d830273971651c493ce52df3de82e51bb5d4a51e3302dd5b9a5f`。

2026-12-21 第二轮深审最终结果：默认测试 **220 项 / 71 个测试类**（修复前新增回归 16 项中 2 项稳定失败 → 修复后 17 项全绿）；JDK17/JDK21 `mvn -B clean verify` 均 **220 tests / 0 failures / 0 errors / 0 skipped**；JDK21 `-Psecurity verify` SpotBugs 0、OSV 4 个运行时依赖 0 漏洞；默认套件 JDK21 连续 3 轮全绿；许可证通过；最终干净 JAR 5,729,841 字节 SHA-256 `fc23bf4d5bb532d2dd8cb06a8cd917543eff0ba937bd208051ec31f280c8a727`；Paper 26.4 + Folia 26.3 实机矩阵 `world-first-entry-20261221-014010-*` 场景 A/B 全 PASS。

2026-12-21 按世界首次进入功能增强与全库验收：新增独立 `first-entry` 模块（三世界各自一次性随机落点、`world_visits` 持久化、与全服首登协调）、Folia 26.3 区域转移丢任务 watchdog 自愈、点池公平补货修复；默认测试 **217 项 / 71 个测试类**（另有真实 Redis 集成测试由矩阵脚本运行），JDK17/JDK21 `mvn -B clean verify`、JDK21 `-Psecurity verify`（SpotBugs 0、OSV 0 漏洞）、默认套件连续 3 轮、许可证、Paper 26.4 + Folia 26.3 无头机器人矩阵（场景 A 三世界/场景 B 首登协调）全部通过；最终 JDK21 干净 JAR 5,724,290 字节 SHA-256 `96b0a0e79b1fab534ddde934b7e7d5dbf9e4ef446cb7f22073d1b4faf09e9472`，证据见 `VERIFICATION.md` 第 0.0000000 节与 `git show b24dd7f:verification/logs/r8-*`、`git show b24dd7f:verification/logs/world-first-entry-20261221-004819-*`。已发布：提交 `dd24023`，tag `v2.3.2`，Release id `490222564`，CI run `50653841846` 与 Release run `50653867420` 均 success；下载后 `sha256sum -c` 两项 OK、许可证通过，source zip SHA-256 `db45530209f2e1a6b8cfcf918596cf0d14447b57f39647fb6722c6b51e16825b`（记录见 `git show b24dd7f:verification/logs/github-actions-release-2.3.2-first-entry.txt`）。
2026-12-21 第二轮深审加固：继续审查发现 Folia 丢任务自愈只覆盖首投递，认领回调、认领后启动搜索、搜索/区块加载后的实体回调与传送成功后的落点核对被静默退休时仍会永久卡在 active/PENDING（退出后尤其无法恢复）；新增阶段状态机（QUEUED/CLAIMING/SEARCH_QUEUED/SEARCHING/CHUNK_WAIT/TELEPORTING/VERIFYING）、按阶段超时恢复/补核对、传送成功 2 秒兜底与退出/关服收口，并先写 3 项稳定失败回归再修复；Folia watchdog 改为预算轮转分片、Paper 直接主线程检查消除每玩家每秒调度任务；修正 `worlds.yml` 默认注释模板的文档表述、矩阵场景 B 的 join 圆环断言、失败自动清理与服务端日志诊断。默认测试 **220 项 / 71 个测试类**。

2026-12-20 第七轮针对独立评审 93.0/A 关闭 P1-01/P2-01：启动事件缓冲改为常驻门控，启动/重放/实时共用同一队列与插件锁，消除 `completeStartup` 与旧 `HandlerList` 快照并发的丢事件窗口；启动期已派发完毕的旧出生事件绝不再事后 setter 冒充生效，而是明确登记进服后补偿传送并核对实际位置，成功才写计划点 DONE/重生点，失败如实记录真实落点、不写随机重生点/不发成功文案；首登存储加载与旧数据迁移提前到启动 IO 阶段；启动竞态测试夹具改用每 Harness 独立 H2 内存库与单实例 `seedStore`，不再反复开闭同一文件。`StartupReadinessRaceTest` 3 → 10 项，默认测试 **195 项 / 67 个测试类**（另有真实 Redis 集成 2 项由跨服矩阵运行）；JDK17/21 clean verify、security verify、默认套件连续 3 轮、评审指定定向 6 类 24 tests、全新空仓库 verify、许可证、Paper 26.4/Folia 26.3（含 2s 延迟 RTP 实测等待 4s/35s）、Velocity 三节点代理与跨服矩阵全部通过，证据见 [VERIFICATION.md](VERIFICATION.md) 第 0.000000 节与 `git show b24dd7f:verification/logs/r7-*`。

2026-12-19 第六轮针对独立评审 93.0/A 关闭异步启动就绪与 Paper 26.x 补全缺陷：`onEnable` 在最早期注册纯内存启动事件缓冲与命令 gate，配置/数据库完全就绪后才发布运行时服务；早登录的 prelogin/异步出生/进服事件在就绪后按原顺序补偿且首次进服只处理一次；`isReady()`、`startupState()`、`whenReady()` 提供统一可查询就绪契约，未就绪调用公共 getter 抛 `PluginNotReadyException` 而非返回空配置/null；Paper 26.x 现代命令桥改用稳定动态 `TabCompleter`（未就绪为空，就绪后与真实玩家/管理员命令一致并保留权限过滤）；`PluginStartupLifecycleTest` 改为事件驱动 Future + 30s 防挂死超时并记录各阶段耗时。默认测试 **188 项 / 68 个测试类**；JDK17/21 clean verify、全新空仓库 verify、security、许可证、Paper 26.4/Folia 26.3（含 2s 延迟 RTP 实测等待 5s/35s）、Velocity 三节点代理与跨服矩阵全部通过；最终干净 JAR 5,673,139 字节 SHA-256 `fcba67965c436e761651cf0fe7eefe5f94beade4d8ffeda2414c629dfb0649a8`，Release id `489196357`（Run `50504183303`，下载 `sha256sum -c` 两项 OK）。完整证据见 [VERIFICATION.md](VERIFICATION.md) 第 0.00000 节与 `git show b24dd7f:verification/logs/r6-*`。

2026-12-18 第三轮针对独立评审 97.0/100 关闭 P1-01：`EconomyBridge` 新增 `WithdrawOutcome`（SUCCESS / REJECTED / UNKNOWN），`TeleportService` 在 Vault 扣费抛异常或响应不可读时不再写终态 `FAILED`，而是保留 `BEGIN` 未决记录，由启动/重试恢复按扣费前余额核对（余额未变 → FAILED；已扣款 → 补 PAID 后退款；无法确认 → 保留重试）。（**历史说明：该“按扣费前余额核对”为 2.3.2 当时实现，已于 r15/r16 废止；当前实现只通过提供者可选取交易查询凭据核验并写入冻结凭据，绝不按余额推断，无法核验时保留未决并给出操作编号与 `/xrwarpadmin journal` 入口，见 `VERIFICATION.md` 第 0.0.0-r16 节。**）新增 `PaidRtpWithdrawUnknownTest` 4 项回归（基线 3 项稳定失败），默认测试 **133 项 / 57 个测试类**；JDK17/JDK21 clean verify、空/自定义仓库 verify、`-Psecurity verify`、Paper 26.4/Folia 26.3 矩阵与代理三节点均通过，证据见 `VERIFICATION.md` 第 0.0.0 节。最终 JAR 5,606,596 字节 SHA-256 `927c07df315f64e1681d82f4d0a008ee2f50c4faf582a2c824ec07876778c220`。本轮已把 `v2.3.2` annotated tag（对象 `21007ebc…f96e`）迁移到修复提交 `fdf67fe` 并重发 GitHub Release id `487838044`（run `50291644380`，JDK17/21 gate + publish success）；Release 资产 JAR 5,606,596 字节 SHA-256 `927c07df…c220` 与本地逐字节一致、source zip 6,598,636 字节 SHA-256 `390fce60…5ea2`，下载后 `sha256sum -c` 两项 OK（证据 `git show b24dd7f:verification/logs/github-actions-release-2.3.2-p1-01.txt`）。

2026-12-18 第二轮针对独立评审 92.0/100 完成 P2/P3 收尾整改：P2-01 关服 IO 排空（非 daemon 线程 + 可观测 drain future + 关闭钩子）、P2-02 依赖锁改用 Maven 实际本地仓库并按 JDK/Paper 变体分组、P2-03 收费 RTP 持久化 WAL 与崩溃恢复、P3-01 `reloadAll()`/`AnimationRecovery.begin()` 兼容入口弃用并转异步守卫。新增 3 个测试类 8 项回归测试，默认测试 **129 项 / 56 个测试类**；JDK17/JDK21 clean verify、全新自定义仓库 verify、`-Psecurity verify`、Paper 26.4/Folia 26.3 矩阵与代理三节点均通过，证据见 `VERIFICATION.md` 第 0.0 节。该轮最终 JDK21 JAR（5,604,986 字节）SHA-256 `03717f1c788aa0bc78098da8261b3c5df4c28d3d08d63ddf4230955416fa6ff9`；本轮已将既有 `v2.3.2` tag 与 GitHub Release 同步迁移到第二轮整改提交并重新发布（发布提交 `6c69187`，作者 `X_Rui <3368488233@qq.com>`；tag 对象 `45ae1944…a942`，Release id `487730024`，run `50276386466`），Release 资产 JAR/source zip/SHA256SUMS 下载后 `sha256sum -c` 全部 OK，JAR 与本地最终 JAR 哈希完全一致（详见 `VERIFICATION.md` 第 0.0.2 节与 `git show b24dd7f:verification/logs/github-actions-release-2.3.2-p2p3.txt`）。


2026-12-19 第四轮功能增强（版本保持 2.3.2）：

- 配置拆分为主配置 `config.yml`、世界配置 `worlds.yml`（按世界一段，类似 Multiverse）与消息配置 `messages.yml`；旧 `config.yml` 的 `rtp.worlds` / `rtp.regions` 保持读取，首次生成 `worlds.yml` 时自动迁移（排除 `join` 段、去重并记录迁移数量），不覆盖已有文件。
- 每个世界可单独设置传送前等待秒数（`worlds.yml` 的 `teleport-delay-seconds`，`0` 立即传送），未写时继承 `config.yml` 的 `teleport-delay.default-seconds`；倒计时按秒显示，支持移动、受伤、外部传送、退出与死亡取消策略，以及独立 `teleport-delay.cooldown-seconds` 冷却。
- 第三方接管拆分为**时间接管**（`teleport-delay.takeover.*`，仅负责倒计时）与**动画接管**（`integrations.*`，仅负责过场动画），可独立开关、独立冷却与独立命令归因窗口；覆盖 CMI、Multiverse 与通用插件传送事件，并保留 `xrwarp.animation.bypass` / `xrwarp.delay.bypass` 权限绕过。
- 玩家提示可按 `messages.position` 选择 `actionbar`（默认，物品栏上方）、`chat`（聊天栏）或 `title`（屏幕中央）；`messages.yml` 外部化全部玩家/管理文案，支持颜色码与既有占位符，缺失键回退内置中文默认。默认权限值保持不变：`xrwarp.rtp: true`、`xrwarp.crossserver: false`、`xrwarp.admin: false`；Redis 空/弱密钥仍 fail-closed。
- 默认测试增至 **172 项 / 62 个测试类**（含 `WorldConfigSplitTest`、`TeleportCountdownServiceTest`、`TeleportTakeoverTest`、`MessagesDisplayTest`、`PluginConfigFilesTest` 等）；2026-12-19 在 JDK 17/21 执行 `mvn -B clean verify`、全新自定义 Maven 仓库 verify、JDK 17/21 `-Psecurity verify`、定向收费 RTP 回归、许可证校验、Paper 26.4 + Folia 26.3 真实服务端矩阵与 Velocity 三节点代理端到端全部通过，证据见 `VERIFICATION.md` 第 0.00 节与 `git show b24dd7f:verification/logs/verify-2.3.2-features-*`、`server-matrix-20261219-193845-*`、`proxy-e2e-2.3.2-features-*`。最终 JDK 17 本地构建 JAR 5,649,843 字节 SHA-256 `1a680da78c634df3502b5fc3a08b7c02324f878be88902a2ffb4d802b2467d96`；`v2.3.2` tag（对象 `accf3c25…3ea7`）已迁到功能提交 `d2aa01c`，main CI run `50483816905`（JDK17/21 均 success）与 Release run `50483966573`（JDK17/21 gate + publish 均 success；Release id `489045672`）通过，Release 资产 JAR 5,644,156 字节 SHA-256 `f1e404553f6e134f22965916a0fb81a513302ef94c67b7fe6942c61225af9fb3`（与本地 JDK21 构建一致）、source zip 6,762,773 字节 SHA-256 `5680c4cd7d19fbba650e5ccc77ae99c5ba3d5fbf1730345189eaaf0d75106881`，下载 `sha256sum -c` 两项 OK（证据 `git show b24dd7f:verification/logs/github-actions-release-2.3.2-features.txt`）。

2026-12-19 第五轮针对独立评审 94.0/100 关闭 P1-01/P1-02/P2-01/P2-02：延迟 RTP 倒计时结束会在目标区块线程重验完整地形安全（失败释放令牌/票据且不扣费、不传送）；配置准备/旧段迁移移出 `onEnable` 主线程并改为临时文件 + `force(true)` + `ATOMIC_MOVE` 原子发布；损坏 `worlds.yml`/`messages.yml` fail-closed 保留上一份有效快照且不改写原文件。默认测试 **183 项 / 65 个测试类**；JDK17/JDK21 clean verify、全新自定义仓库 verify、`-Psecurity verify`、定向 44 tests、许可证、Paper 26.4 + Folia 26.3（含 2s 延迟 RTP 实测）与 Velocity 三节点代理全部通过；最终 JDK21 JAR 5,653,957 字节 SHA-256 `bb7782165db9649822dbb57a6adaeeadf50877a9e8b9e1b54deaecd7a4ef0c4a`，证据见 `VERIFICATION.md` 第 0.000 节与 `REMEDIATION_REPORT.md` 第 0.0000 节；CI run `50493142435` 与 Release run `50493343909` 全绿，Release id `489113991`（`v2.3.2`，下载 `sha256sum -c` 两项 OK）。

## 随机落点极速化（2.3.4）

- 点池空时 `acquireReady` 不等待，直接走实时搜索；点池有就绪点则毫秒级取点。
- Paper/Folia 都按 `probe-parallelism` 并行预取候选；同区块多列并发检查、异步领地确认，首个安全列立即返回。
- Folia 区域线程持票 + 未加载区块持票异步重载后完整复检，避免倒计时或冷世界被误判为地形变化；退出/超时/取消统一释放票据。
- 在 Paper 26.4 已预生成世界实测：实时搜索 P50 229ms，6 次 RTP 均同秒找到落点；Folia 冷世界首次生成区块约 11s，属于区块生成上限。真实日志见 `git show b24dd7f:verification/logs/server-matrix-20261222-010725-Paper-26.4--admin.txt`、`server-matrix-20261222-005958-*`、`server-matrix-20261222-010524-*`。

## 配置排版（2.3.3）

- `config.yml` 按功能模块归组：`modules` → `join` → `rtp` → `search` → `safety` → `worldguard` → `claims` → `teleport-delay` → `integrations` → `economy` → `messages` → `storage` → `cross-server` → `redis`；不再把 RTP 动画、点池和接管配置打散，也不再在默认文件中重复展示只在代码中只读兼容的旧键（`rtp.worlds`、`rtp.regions`、`safety.forbidden-blocks` 等）。
- `worlds.yml` 顶部只保留三行总说明，每个世界的每一个配置项正上方都有独立中文注释；三个默认世界块都显式写出 `rtp-cost: 0`，复制整块改顶层世界名即可新增世界。
- `ConfigLayoutAndPricingTest` 自动守住：主配置无全局 `rtp.cost` 且旧配置残留无效、顶层模块顺序、`worlds.yml` 逐项注释、两个默认文件无重复键路径与旧键残留。

## 按世界首次进入（first-entry）

- 在 `worlds.yml` 每个世界块内用 `first-entry-enabled: true` 开启，并用 `first-entry-*` 配置该世界一次性首次进入随机落点（主世界、下界、末地默认模板都已写好 `0..10000`，即 10000×10000，默认 `false` 不自动开启）；支持 `shape: square`（默认 0..10000）与 `min-x/max-x/min-z/max-z`，也支持 `circle`/`rectangle`/`polygon`，每个世界块内均有完整注释示例、`min-y/max-y`、群系过滤 `first-entry-biomes`/`first-entry-biome-weights`、`first-entry-pool-size`、`first-entry-timeout-seconds`（秒，支持小数）、`first-entry-send-message`。旧版顶层 `first-entry:` 仍可读取，但同一世界新版世界块配置优先且不混用。
- 每名玩家在每个世界只触发一次，按 `(player_uuid, world_name)` 持久化到新表 `world_visits`（`PENDING → DONE`，真实传送并核对落点成功才写 DONE）；老玩家首次去下界/末地同样触发，未配置世界零行为变化；失败/退出/切世界/重载/关服释放认领可重试；不设置床或重生点。
- 与全服首登同世界协调只执行一次；Folia 26.3 增加真实世界 watchdog 与**分阶段丢任务自愈**（认领/搜索/区块加载/传送后核对任一阶段实体任务被静默退休都会恢复或补做核对，不会永久卡住；传送成功后核对任务丢失另有 2 秒兜底与退出收口）；Folia 守护按预算轮转分片、Paper 直接在主线程检查，避免每玩家每秒一个调度任务；点池预检修复多区域公平补货、first-entry/join 池 demand-only 常驻补货、关服取消不计系统失败退避。
- 真实矩阵（无头机器人驱动）：Paper 26.4 与 Folia 26.3 三世界独立首次进入、回访/退服重进不重复、H2 三行 DONE/0 PENDING、实际落点与 DB 一致；场景 B 全服首登与 `world_visits` 坐标一致；矩阵脚本直接修改新版 `worlds.yml` 世界块中的 `first-entry-enabled` 开关，场景 B 按 `config.yml` 默认 join 方形 0..10000 校验，失败自动清理服务端/机器人/临时目录。日志见 `git show b24dd7f:verification/logs/r10-*`。
- 当前默认测试 **303 项 / 93 个测试类**（含 P0/P1/P2/P3 线程亲和、恢复重试与 journal、Redis 应答 fail-closed、WorldGuard 线程守卫、Redis TLS/ACL、颜色转义、事务回滚等回归；另有 `RedisBusRealServerTest` 2 项与 `MySqlRealServerTest` 1 项由矩阵启用；JDK17/JDK21、Maven 3.9.16/3.10.0、`./mvnw` 与 `-Psecurity` 全绿），详见 [VERIFICATION.md](VERIFICATION.md) 顶部当前门禁记录与 [CHANGELOG.md](CHANGELOG.md) 顶部条目。


## 构建

要求：JDK 17 或 JDK 21；支持 Maven 3.9.x（含 3.9.16 验收基线）与 Maven 3.10.x（含 3.10.0 及以上稳定版）直接执行 `mvn -B clean verify`。仓库提供 Maven Wrapper `./mvnw`，**锁定 Maven 3.9.16**：仅当系统 mvn 版本精确等于 3.9.16 时复用，否则按 `.mvn/wrapper/maven-wrapper.properties` 下载官方发行包（Maven Central 429 时退避重试，仍失败则按序尝试 Apache 官方 `archive.apache.org`/`dlcdn.apache.org` 镜像，任何来源下载后都校验 SHA-512 与 SHA-256 才解压）并强制使用 `.mvn/settings.xml` 空镜像配置。默认产出 `target/XrWarp-2.3.5.jar`（Java 17 字节码，约 5.7 MB）。

> **镜像约束**：`pom.xml` 通过本地 `file://${project.basedir}/third_party/maven-repo`（仓库 id `xrwarp-pinned`）解析固定 Paper API。若在 `~/.m2/settings.xml` 使用 `<mirrorOf>*</mirrorOf>`，必须排除 `xrwarp-pinned`（例如 `<mirrorOf>*,!xrwarp-pinned</mirrorOf>`），否则全局镜像会拦截该本地仓库并导致构建失败；`./mvnw` 已自动改用无镜像的 `.mvn/settings.xml` 规避此问题。

```bash
# 默认完整构建（302 项测试、JaCoCo 门槛、SpotBugs、OSV 漏洞扫描与许可证校验）
./mvnw -B clean verify

# JDK 21 交叉验证（--release 17，-Xlint:all -Werror）
JAVA_HOME=/path/to/jdk21 mvn -B clean verify

# 仅打包（仍执行许可证校验）
mvn -B -Dmaven.test.skip=true package

# 预置离线仓库后离线构建
mvn -o -B clean verify

# 安全门禁：SpotBugs 失败关闭 + OSV 运行时依赖漏洞扫描 + 许可证校验
mvn -B -Psecurity clean verify
```

2.3.5 本轮 r15 整改门禁记录（2026-12-23，第二轮仓库 100 分整改：P0-1 重复 exec 插件/Wrapper 锁版本、P0-2 经济线程亲和、P1-1~4、P2-1~5、P3-1~2）：默认 **269 tests / 84 个默认测试类**（另有 `RedisBusRealServerTest` 2 项由跨服矩阵启用）；Maven 3.10.0 + JDK21/JDK17 `mvn -B -s .mvn/settings.xml clean verify` 均 269 tests / 0 failures / 0 errors / 0 skipped、BUILD SUCCESS、无 `must be unique`；Maven 3.9.16 + JDK21 同命令 BUILD SUCCESS；`./mvnw -B clean verify`（实际版本锁定 Maven 3.9.16）BUILD SUCCESS；`mvn -B -Psecurity clean verify` 额外执行冻结依赖集合/禁止 SNAPSHOT/5 个入库二进制 SHA-256 校验且 SpotBugs Medium=0；JaCoCo、许可证校验、OSV 4 个运行时依赖 0 漏洞通过；`help:effective-pom` 中 `exec-maven-plugin` 仅 1 次声明并含 `verify-shaded-license`、`osv-vulnerability-scan`、`security-frozen-dependencies` 3 个 execution；Paper 26.4 + Folia 26.3 真实客户端矩阵全 PASS（首登落点/命令可见性/RTP 坐标变化/2 秒延迟 RTP/未授权 OP send 拒绝与授权提交/admin status/reload/退服重进/首登 DONE=1）；跨服三节点 + 真实 Redis 7.2.5 矩阵 PASS（含错误口令/错误 ACL 用户/越界 database/PUBLISH 应答 fail-closed）；JDK21 最终 JAR **5,785,812 字节**，SHA-256 `026151fd408eff0e16b0f7c7091bd4a9a0be46e623a30d319aeeab1a2c55395b`（日志 `git show 1ef896d:verification/logs/r15-*`）。详见 `VERIFICATION.md` 第 0.0.0-r15 节。

2.3.5 本轮 r16 整改门禁记录（2026-12-23，第三轮 100 分整改：P1-1、P2-1~5、P3-1~4）：默认 **283 tests / 89 个默认测试类**（新增 5 类 14 项回归；另有 `RedisBusRealServerTest` 2 项由跨服矩阵启用）；Maven 3.10.0 + JDK21/JDK17 `mvn -B -s .mvn/settings.xml clean verify`、Maven 3.9.16 + JDK21 同命令、JDK21 `./mvnw -B clean verify`（锁定 3.9.16）均 283 tests / 0 failures / 0 errors / 0 skipped、BUILD SUCCESS、无 `must be unique`；`-Psecurity` 额外输出“SECURITY 严格档附加门禁通过：运行时依赖 4 项与 dependency-lock 冻结一致，0 个 SNAPSHOT，7 个入库二进制 SHA-256 校验通过（含 2 个协议数据归档）”，SpotBugs Medium=0、OSV 4 依赖 0 漏洞、许可证通过；`help:effective-pom` 中 `exec-maven-plugin` 仅 1 次声明含 3 个 execution；`bash verification/check-doc-paths.sh` 输出“无失效相对路径：README.md、VERIFICATION.md（已校验 139 个引用）”；官方固定 SHA-256 的 Paper 26.4-71 + Folia 26.3-31 真实服务端无头矩阵全 PASS（真实 Paper API 签名断言/插件加载/首登落点/命令可见性/未授权 OP 拒绝/控制台 RCON status+reload/RTP 坐标变化/授权 send 提交），跨服三节点 + 真实 Redis 7.2.5 矩阵 PASS；GitHub Actions 真实 CI run `51280388812`（main @ `e97187a`）6 个作业全部 success（JDK17/21 × wrapper/system 四组 Verify & Security、真实 Paper/Folia `server-matrix`、真实 Redis `cross-server-matrix`），详见 `verification/logs/r16-github-actions-ci.txt`；仓库内固定并校验 SHA-256 的 `verification/mcdata/minecraft-data-pc-26.3-26.4.tar.gz` 与 `bot-protocol-26.3-26.4-overlay.tar.gz` 在运行前叠加到固定版本 mineflayer 依赖目录（干净 npm 安装实测全 PASS）；最终可复现 JAR **5,799,786 字节**，SHA-256 `043a6eda01dcb3d5d8b216b7f1d30f53e0d8e6a75ac0a7758f922746529a83c0`（日志索引见 `verification/logs/README.md`）。详见 `VERIFICATION.md` 第 0.0.0-r16 节。

2.3.5 本轮 r17 整改门禁记录（2026-12-23，第四轮 100 分整改：P2-1、P2-2、P2-3、P3-1~4）：默认 **295 tests / 91 个默认测试类**（新增/扩展共 12 项回归；另有 `RedisBusRealServerTest` 2 项与 `MySqlRealServerTest` 1 项由矩阵启用）；Maven 3.10.0 + JDK21/JDK17 `mvn -B -s .mvn/settings.xml clean verify`、Maven 3.9.16 + JDK21 同命令、JDK21 `./mvnw -B clean verify`（锁定 3.9.16）均 295 tests / 0 failures / 0 errors / 0 skipped、BUILD SUCCESS、无 `must be unique`；`-Psecurity` 输出“SECURITY 严格档附加门禁通过：运行时依赖 4 项与 dependency-lock 冻结一致，0 个 SNAPSHOT，7 个入库二进制 SHA-256 校验通过（含 2 个协议数据归档）”，SpotBugs Medium=0、OSV 4 依赖 0 漏洞、许可证通过；`help:effective-pom` 中 `exec-maven-plugin` 仅 1 次声明含 3 个 execution；`bash verification/build-mcdata.sh && sha256sum -c verification/mcdata/SHA256SUMS` 逐字节重建一致（2 项 OK）；官方固定 SHA-256 的 Paper 26.4-71 + Folia 26.3-31 真实服务端无头矩阵全 PASS；真实 Paper 26.4 + WorldGuard 7.0.22 领地查询冒烟 PASS（区域覆盖拒绝、删除后放行）；真实 MySQL 8.4.7 与 MariaDB 10.11.20 存储冒烟 PASS（建表/迁移/首登/跨服审计）；跨服三节点 + 真实 Redis 7.2.5 矩阵 PASS；GitHub Actions 真实 CI run `51301889176`（main @ `37efde1`，workflow 提交 `d53692e`/`37efde1`）9 个作业全部 success（JDK17/21 × Maven wrapper-3.9.16/system-3.10.0 四组 Verify & Security、`mcdata-repro`、`storage-smoke`、`claim-matrix`、`server-matrix`、`cross-server-matrix`），上传 12 个 artifact，详见 `verification/logs/r17-github-actions-ci.txt`；真实 Release run `51320977710`（tag `v2.3.5` → `da874df`）8 个作业全部 success、Release id `494477385`，JAR/source zip 下载校验通过，详见 `verification/logs/r17-github-actions-release.txt`；最终可复现 JAR **5,804,551 字节**，SHA-256 `6f5baca0312a49b641078d2f110639816651fa019712b231914d08f5ce3acfbd`（日志索引见 `verification/logs/README.md`）。详见 `VERIFICATION.md` 第 0.0.0-r17 节。

2.3.5 r15 GitHub 发布记录（历史，保留原提交/tag/Release 证据）

2.3.5 r15 GitHub 发布已完成（2026-12-23）：代码提交 `7046452`（P0-1/P0-2、P1-1~4、P2-1~5、P3-1~2）、CI workflow 提交 `4668774`、文档/日志记录提交 `0de26fa`、测试夹具隔离修复提交 `1963432`（tag `v2.3.5` 指向 `1963432...`）；CI run `51245063274` success（JDK17/21 × Maven wrapper-3.9.16/system-3.10.0 四矩阵全绿）；Release run `51245650197` success（JDK17/JDK21 security gate + Build and publish release），Release id `494003653`；资产：`XrWarp-2.3.5.jar` 5,785,812 字节 SHA-256 `026151fd408eff0e16b0f7c7091bd4a9a0be46e623a30d319aeeab1a2c55395b`，`XrWarp-source-2.3.5.zip` 6,915,033 字节 SHA-256 `391c3cd6af8c781b0c7fe67807751c76ef9bfe641ac9e1e460467f07d8dc1af3`，`SHA256SUMS.txt` SHA-256 `c15d1caf03eb105ee7a4f672eeacb2cf76d7b7fd6bc97b6f0f6e1e7331f7ebf5`（日志 `verification/logs/r15-github-actions-release.txt`）。

> 日志归档说明：自 r15 起 `verification/logs/` 仅保留摘要级门禁/矩阵记录（结论、测试数、门禁结果与产物哈希）；r17 按 P3-4 将历史 r15/r16 的完整构建日志进一步压缩为摘要（原完整日志可从历史提交 `git show <commit>:verification/logs/...` 查阅），当前目录约 248 KB（< 500 KB）。每次 CI 的完整构建、surefire/JaCoCo、真实服务端/机器人、存储冒烟与领地矩阵日志全部通过 GitHub Actions artifact 上传，不入库大日志；历史章节中的 `r14-*`、`r13-*`、`r12-*` 等旧日志引用可在对应历史提交 `git show <commit>:verification/logs/...` 查阅，不再随 main 重复入库。

**上一轮 2.3.5 GitHub 发布记录（历史，对应 r14；已由本轮 r15 重建 Release 取代）**：Main `ce58cfd777459e84d467d8569373a7f79a9f0b68`、annotated tag `v2.3.5`（对象 `5ae3b583b29ba5c279224ceb57855cae84c2dd52`）；CI run `51119551593` 与 Release run `51119597891` 均 completed/success；Release id `493231666`（`https://github.com/3368488233/XrWarp/releases/tag/v2.3.5`）；下载三资产 `sha256sum -c` 两项 OK、JAR 与本地 `target/XrWarp-2.3.5.jar` 逐字节一致并通过许可证校验；JAR SHA-256 `d0a814c1465f068dc8af1a4c36fb646b4c0530c20e49d5d8ff2b11dae02b6524`（5,774,043 字节），source zip SHA-256 `1049da13a5e0c514f9b15c1f2564019a5b7d4b0a48c50bc46a808c3862053993`（8,654,364 字节）（`git show b24dd7f:verification/logs/github-actions-release-2.3.5.txt`、`r14-release-SHA256SUMS.txt`）。

2.3.4 本地门禁记录：默认 **235 tests / 73 个默认测试类**；JDK17/JDK21 `mvn -B clean verify` 均 235 tests 全绿（`git show b24dd7f:verification/logs/r12-jdk17-verify.log`、`r12-jdk21-verify.log`）；Paper 26.4 + Folia 26.3 真实客户端矩阵全 PASS（`r12-server-matrix.log`、`server-matrix-20261222-005958-*`、`server-matrix-20261222-010524-*`），Paper 预生成世界关闭点池 7 个搜索样本 P50 229ms、P95 1255ms（`server-matrix-20261222-010725-*`）；Folia 冷世界实时搜索约 11s 受区块生成限制。

2.3.3 最终实机/门禁记录：默认 **231 tests / 72 个默认测试类**；JDK17/JDK21 `clean verify`、JDK21 `-Psecurity`（SpotBugs 0、OSV 4 依赖 0 漏洞）、全新空仓库 verify（JAR 同哈希）、默认套件连续 3 轮、指定 6 类 26 tests 与定向回归 52 tests、许可证全部通过；Paper 26.4 + Folia 26.3 新版扁平配置真实首入矩阵场景 A/B 全 PASS（`git show b24dd7f:verification/logs/r11-*`、`world-first-entry-20261221-223735-*`）。真实客户端全功能矩阵最终全 PASS（Paper 26.4 + Folia 26.3：首登、RTP、2 秒延迟 RTP 实测 10s/21s、权限拒绝与授权 `send`、`admin status/reload`、退服重进、DONE=1/H2，日志 `r11-server-matrix.log` 与 `server-matrix-20261221-233808-*`；早期环境失败现场保留不计入通过）；Velocity 代理三节点未在本轮另行复跑，不冒充本轮结果。最终 JDK21 JAR **5,730,945 字节**，SHA-256 `58022812089acdd9cce726c105de1055ef14479de50a3fa8b845bce15f6c6e22`（JDK21 干净构建与全新空仓库构建一致）。

可复现构建：`pom.xml` 固定 `<project.build.outputTimestamp>2026-12-17T00:00:00Z</project.build.outputTimestamp>`。同一 JDK 与独立干净源码/本地仓库下构建的 JAR 字节级一致；2.3.2 首轮发布实测：JDK17 JAR `7d318b4f…0263`（5,590,933 字节）、JDK21 Release 资产 `6271ee30…f03`（5,586,629 字节）；2026-12-18 P2/P3 第二轮整改后 JAR 为 `03717f1c788aa0bc78098da8261b3c5df4c28d3d08d63ddf4230955416fa6ff9`（5,604,986 字节）；第三轮 P1-01 整改后最终 JAR 为 `927c07df315f64e1681d82f4d0a008ee2f50c4faf582a2c824ec07876778c220`（5,606,596 字节，Java 17 字节码）；2026-12-19 第四轮功能增强后 JDK 17 最终 JAR 为 `1a680da78c634df3502b5fc3a08b7c02324f878be88902a2ffb4d802b2467d96`（5,649,843 字节），通过 172 项测试、安全门禁、Paper/Folia 矩阵与代理三节点；2026-12-19 第五轮 P1/P2 整改后 JDK21 最终 JAR 为 `bb7782165db9649822dbb57a6adaeeadf50877a9e8b9e1b54deaecd7a4ef0c4a`（5,653,957 字节），通过 183 项测试、安全门禁、Paper/Folia 矩阵与代理三节点；第六轮异步就绪整改后 JDK21 JAR 为 `fcba67965c436e761651cf0fe7eefe5f94beade4d8ffeda2414c629dfb0649a8`（5,673,139 字节），通过 188 项测试、JDK17/21 安全门禁、全新空仓库 verify、Paper 26.4/Folia 26.3 矩阵与代理三节点；2026-12-20 第七轮 P1/P2 整改后 JDK21 JAR 为 `3e2dced7f303956afefffd673b353578e93bab41169ce1855642ebf479f4c4ce`（5,685,705 字节），通过 195 项测试、JDK17/21 clean/security verify、连续 3 轮默认套件、定向 6 类 24 tests、全新空仓库 verify、许可证、Paper/Folia 矩阵与代理三节点。2026-12-21 按世界首次进入功能增强后 JDK21 JAR 为 `96b0a0e79b1fab534ddde934b7e7d5dbf9e4ef446cb7f22073d1b4faf09e9472`（5,724,290 字节），通过 217 项测试、JDK17/21 clean verify、JDK21 security verify（首轮 OSV 外部 503 失败关闭后重试通过）、默认套件连续 3 轮、许可证、Paper 26.4 + Folia 26.3 按世界首次进入真实矩阵。2026-12-21 第二轮深审后 JDK21 最终 JAR 为 `fc23bf4d5bb532d2dd8cb06a8cd917543eff0ba937bd208051ec31f280c8a727`（5,729,841 字节），通过 220 项测试、JDK17/JDK21 clean verify、JDK21 security verify（SpotBugs 0、OSV 4 依赖 0 漏洞）、默认套件连续 3 轮、许可证与 Paper 26.4 + Folia 26.3 场景 A/B 真实矩阵（日志 `world-first-entry-20261221-014010-*`、`r9-*`）。

依赖锁定：`verification/dependency-lock.properties` 记录编译/测试依赖坐标与 SHA-256（共 68 个 dep 条目）及 `variant.<paperVersion>` 变体分组（`1.20.4-R0.1-pinned176` 58 项、`1.20.6-R0.1-pinned127` 60 项）；surefire 将 Maven 实际 `settings.localRepository` 注入 `xrwarp.localRepo`，`DependencyLockTest` 按当前 JDK/Paper 变体校验真实本地仓库 JAR 哈希，不再硬编码 `~/.m2`。任何依赖变更必须显式运行 `bash verification/update-dependency-lock.sh` 并提交锁文件 diff。Paper API 使用本地固定别名 `1.20.4-R0.1-pinned176` / `1.20.6-R0.1-pinned127`，映射到上游 timestamped 快照并记录 JAR/POM 哈希；`pom.xml` 与依赖树中不存在 `SNAPSHOT`。本地预置仓库位于 `third_party/maven-repo`。

## 安装

1. 将 `target/XrWarp-2.3.5.jar` 放入服务端 `plugins/`，启动一次生成 `plugins/XrWarp/config.yml`、`worlds.yml` 与 `messages.yml`（已有文件不会被覆盖）。
2. 默认存储为本地 H2；多服部署请把所有节点切换到同一 MySQL/MariaDB 数据库。
3. 按需开启 `modules.rtp` / `modules.join`、`rtp.animation`、`cross-server` 与 `redis`。
4. 如需跨服，必须同时安装兼容代理（BungeeCord/Velocity 兼容插件消息通道，默认 `BungeeCord`）并配置 Redis；所有节点必须使用相同的 `redis.channel` 与 32 字节以上随机 `redis.shared-secret`。

## 权限

`plugin.yml` 默认值：

| 权限节点 | 默认 | 说明 |
|---|---|---|
| `xrwarp.rtp` | `true` | 允许 `/xrwarp rtp` |
| `xrwarp.crossserver` | `false` | 允许 `/xrwarp send`；玩家（含 OP）必须由权限插件显式授予 |
| `xrwarp.admin` | `false` | 允许 `/xrwarpadmin`；玩家（含 OP）必须由权限插件显式授予 |
| `xrwarp.rtp.animation.bypass` | `false` | 跳过 XrWarp 自身 RTP 动画，直接传送 |
| `xrwarp.animation.bypass` | `false` | 跳过第三方插件传送的动画接管，保留原插件传送 |
| `xrwarp.delay.bypass` | `false` | 跳过第三方插件传送的等待倒计时接管 |

控制台/RCON 保留管理语义：控制台和远程控制台无需权限节点即可执行 `/xrwarpadmin` 与 `/xrwarp send`；玩家命令有每玩家固定窗口速率限制，阈值与窗口由 `config.yml` 的 `commands.max-per-window`（默认 `10`，范围 `1..1000`）与 `commands.window-seconds`（默认 `10.0`，范围 `0.1..3600`）控制，非法/越界值会被拒绝并回退默认值；超出回复 `command.rate-limited`（可在 `messages.yml` 覆盖“命令过于频繁，请 {seconds} 秒后再试”），控制台/RCON 不受限。限速窗口表使用按访问顺序的 `LinkedHashMap` LRU 淘汰，硬上界固定为 **2048** 条玩家窗口（约 300 KB 内存），不随伪造 UUID 或在线玩家规模无限增长。普通 OP 不再默认拥有管理与跨服权限。示例（LuckPerms 语法）：

```text
lp user <player> permission set xrwarp.crossserver true
lp user <player> permission set xrwarp.admin true
```

升级提示：旧版依赖 `default: op` 的服主升级后必须显式授予上述权限；这是修复 P0-05 的预期行为。

## 首次进服与多服存储

`modules.join: true` 时，从未进服玩家的逻辑分两阶段：

- **异步登录阶段**：按 UUID 查询共享数据库（MySQL/MariaDB/H2）。无记录时生成落点计划，并以条件写持久化 `PENDING`；持久化成功后才允许该计划进入同步出生事件。若数据库读取/写入失败，按失败关闭（fail-closed）保留服务端默认出生，绝不重新随机。
- **同步出生事件**：`PlayerSpawnLocationEvent` 只读内存中的已持久化计划并改写落点，**不执行任何 JDBC**，不阻塞实体/事件线程。
- **多服一致**：判定以共享数据库按 UUID 查询为准；本地缓存为有界 LRU + TTL（默认容量 4096、TTL 300000 ms），跨服以数据库条件写防止 `DONE` 被新 `PENDING` 覆盖。并发首登只有一个计划生效；若最终落点失败，不写 DONE，后续可重试。
- 首次落点写入新位置后，重进不再重复随机；`/xrwarpadmin clear <玩家>` 通过异步执行器删除记录并在主线程回调结果。

`/xrwarpadmin migrate` 同样在专用异步执行器执行旧 H2 读取和导入，不在命令线程做数据库/文件 I/O。旧版 2.1.0 H2 数据文件会被自动导出并迁移，迁移前生成备份。

## 随机传送、动画与线程模型

- `/xrwarp rtp [世界或区域]` 与别名 `/xw rtp [世界或区域]`：先检查模块、权限、领地 provider 要求、冷却与费用；异步寻点结束后在最终扣费/传送前重新执行完整准入检查（权限、模块开关、provider、战斗、坐骑、死亡、费用/余额）。任何一项失败都不传送、不扣费，并释放点池票据；重载会使旧搜索提交失效。
- 预检采样把 5×5 邻域安全检查拆分为按区块所属区域线程执行的独立任务，结果汇总后继续；Folia 下不会由中心区块任务跨区域读取其他区块方块。取消、超时、卸载均幂等完成 Future 并释放票据；Paper 单区域路径执行同一套完整检查。
- 动画恢复表由专用异步 I/O 线程持久化，确认成功后再回调推进状态；删除同样异步并保证顺序；崩溃时可从最新已确认记录恢复。
- `/xrwarpadmin reload` 在异步线程读取配置并完成网络/存储关闭与重建，再在主线程原子替换快照；命令/实体线程不执行配置读盘、`Files.write/move` 或网络线程 `join`/`awaitTermination`。关服回收采用有界交接，不阻塞事件循环。
- 动画能力通过集中式版本适配器探测；不支持的环境关闭动画并回退普通传送，不改变既有传送语义。
- **收费 RTP 扣费未决、严格 SPI 核验与终态人工覆盖（r17/r18）**：扣费前先写入可核验冻结凭据 `freeze:<操作编号>`；若提供者抛异常或响应不可读，玩家收到“已记录为待核验（操作编号：…），请联系管理员执行 /xrwarpadmin journal 核验”提示，**不再承诺自动退款**。提供者扩展接口为显式可选 SPI `com.xrwarp.economy.WithdrawalQuery#queryWithdrawal(String)`，必须在 `config.yml` 的 `economy.withdrawal-query.enabled: true`（默认 `false`）显式启用且提供者实现该接口，否则返回 `UNKNOWN` 并保留未决。核验结果只接受 `Boolean`、`WithdrawalVerification` 枚举（`CHARGED`/`NOT_CHARGED`/`UNKNOWN`）及严格等于白名单字符串（大小写无关）的文本，无子串匹配或任意对象猜测。**r18 起 `Boolean` 返回值必须显式声明语义**：`economy.withdrawal-query.boolean-means: unknown|charged` 默认 `unknown`（缺省/非法值等同未声明），未声明时 `Boolean.TRUE/FALSE` 一律按 `UNKNOWN` 保留未决；仅显式 `charged` 时 `true`→`CHARGED`、`false`→`NOT_CHARGED`。自动终结（`FAILED`/`PAID`）前必须先把 `WithdrawalCheck` 的原始返回值、提供者标识、调用时间通过 `PaidRtpJournal.recordVerificationEvidence` 写入 WAL 核验凭据，留痕落盘失败则不终结；`UNKNOWN` 有原始值也先留痕再保留未决。终态记录可由授权管理员受控覆盖：`/xrwarpadmin journal override <操作编号> <success|refunded|failed> <核验说明>`（`xrwarp.admin`、控制台/RCON；Tab 补全同样受权限过滤），写入插件审计日志与 WAL `override:<操作者>:<时间>:<原状态>-><新状态>:<说明>` 凭据，保留原核验凭据，并**拒绝把已 REFUNDED 记录再次覆盖为 REFUNDED**；无权限玩家调用被拒绝。只有精确 `CHARGED` 才补写 `PAID` 并进入自动退款，精确 `NOT_CHARGED` 才标记失败；无凭据/无经济服务/`UNKNOWN` 保留未决并给出 `/xrwarpadmin journal list` 入口。所有 Vault 查询/扣费/退款只在主线程/实体线程执行；Folia 下玩家离线时不落全局线程调用 Vault，保留未决待玩家上线后在实体线程核验/退款（P3-3 文档声明）。 **r20 终态覆盖资金语义（重要）**：`/xrwarpadmin journal override` **只修正记录状态与审计，不执行任何扣费或退款；如需退款请由管理员在 economy 侧手工完成**。该语义同时写入成功提示、`journal-override-usage`、`command.admin-usage` 与 `messages.yml`，并有测试断言提示文本包含“只修正记录状态”“不执行任何扣费或退款”。**r20 防重复退款**：WAL 第 16 列持久化 `everRefunded` 曾进入 `REFUNDED` 标记，任何曾为 `REFUNDED`（包括先覆盖为 `FAILED` 再覆盖回 `REFUNDED` 两步）的记录再次覆盖为 `REFUNDED` 均被拒绝并写审计日志（含拒绝原因），旧 11/12/15 列 WAL 仍可无错加载、缺失标记按未退款处理并保留原始状态。
- **第三方 `WithdrawalQuery` SPI 类加载器可见性、公共 Maven 坐标与晚注册提供者（r18/r19）**：第三方 Vault 经济提供者必须在其 `plugin.yml` 声明 `depend: [XrWarp]`（或 `softdepend: [XrWarp]` 且保证 XrWarp 先启用），并在编译期以 `provided` 依赖引用公共 JitPack 坐标 `com.github.3368488233:XrWarp:2.3.5-r19`（在 `pom.xml` 添加仓库 `https://jitpack.io`；`jitpack.yml` 固定 JDK17 并发布原始 POM，仓库与消费端编译均已实测；旧 JitPack tag `v2.3.5` 缓存了 r18 旧失败构建，公共坐标以 JitPack tag `2.3.5-r19` 为准，依赖版本必须与服务器实际运行的 XrWarp 版本一致，升级插件时同步更新提供者编译版本）。提供者必须直接实现 XrWarp 类加载器加载的 `com.xrwarp.economy.WithdrawalQuery`，**不得把接口源码复制到自身 JAR**；若类加载器不可见或复制了同名接口，`instanceof` 检查失败，核验恒为 `UNKNOWN`，未决记录一律保留、不自动退款或终结，也不会绕过人工 journal 入口。若提供者 `depend: [XrWarp]` 因而在 XrWarp 之后启用并注册 Vault 经济服务，XrWarp 通过 `ServiceRegisterEvent` 监听与 `completeStartup` 重试自动识别并加载经济提供者，无需手工 `/xrwarpadmin reload`（真实 Vault 提供者矩阵已覆盖）。`config.yml` 的 `economy.withdrawal-query` 注释已同步写明该要求与后果。
- **收费 RTP 日志有界、时间调度压缩、调用方硬超时上界与失败升级（r17/r18/r19）**：`PaidRtpJournal` 内存索引硬上限 4096 条终态记录、终态保留窗口 7 天；除每 4096 次终态写入触发外，每 **6 小时** 定时维护调度在专用 `XrWarp-PaidRtp-WAL` 单线程 IO 队列串行执行，检查终态是否超过保留期或上限并“写临时文件 + fsync + 原子替换”压缩 TSV；压缩失败保留旧文件并输出 WARNING，按指数退避（5 分钟起，上限 6 小时）重试直到成功或关闭；未决记录永不淘汰。**r18 补充**：TSV 编解码与压缩健康监控抽到 `PaidRtpJournalCodec`/`CompactionMonitor`（行为不变，保持类体 <800 行架构门禁）；连续 3 次压缩失败升级为 `SEVERE` 告警（`COMPACTION_SEVERE_FAILURE_THRESHOLD=3`），`CompactionHealth` 与 `compactionStatusLine()` 暴露连续失败/总失败/最近失败时间/最近成功时间/最近耗时/是否已升级，并在 `/xrwarpadmin status` 与 `/xrwarpadmin journal list` 可见。**追加延迟评估**：单写线程保证未决状态追加顺序与不丢失；压缩数据量有界（≤4096 终态 + 未决记录 P），排队延迟模型 `L ≤ Q×T_append + D_compact`，其中 `D_compact = T_serialize(N)+T_fsync(temp)+T_atomic_move`；测试注入 150ms 压缩阻塞并通过 `markPaid` future 断言未决落盘完成耗时 `<= COMPACTION_APPEND_TEST_BOUND_MILLIS = 3000ms`。**r19 调用方硬上界**：新增 `DEFAULT_WRITE_TIMEOUT_MILLIS = 5000`（包级构造可注入），`enqueueAppend`/`flush`/`compact` 返回的 Future 全部经 `CompletableFuture.orTimeout(writeTimeoutMillis, MILLISECONDS)` 提供 5000ms 硬超时；任一超时触发 `onWriteTimeout` 将 `available` 置 false 进入 fail-closed、首次输出中文 `SEVERE` 告警并计数后续 WARNING，之后 `begin`/`recordVerificationEvidence`/`resolveManually`/`overrideTerminal`/`transition`/`enqueueAppend`/`flush`/`compact` 均立即失败且不修改内存状态，`compactionStatusLine()` 追加 `写入超时=N，最近写入超时时间=...，写入超时可接受上界=5000` 可观测；回归测试 `stalledWalWriteTimesOutAtHardBoundAndFailsClosed` 以 200ms 超时 + 阻塞压缩钩子断言调用方 150–2000ms 内获得 `TimeoutException` 且日志 fail-closed、后续写入被拒、状态行可见。JVM 无法强制取消操作系统内核中的 `fsync` 线程，但该线程为 daemon，所有调用方业务 Future 与后续写入均有界并失败关闭，实际压缩耗时通过 `compactionHealth().lastDurationMillis()`/`lastSuccessAt()` 可观测。 **r20 可配置超时与受控恢复**：`config.yml` 新增 `economy.paid-journal.write-timeout-seconds`（整数秒 1~120，默认 5；越界/非法回退默认 5 并输出配置 WARNING），生产启动经 `PaidRtpJournal.openOnIo(..., writeTimeoutMillis)` 注入；fail-closed 后新增 `/xrwarpadmin journal resume`（仅 `xrwarp.admin`/控制台/RCON），磁盘恢复后重新置 `available=true` 并写入含操作者/时间/原状态/未决记录数的人工恢复审计日志；未决记录完整保留，不提供自动无限重试。**r20 架构拆分**：`PaidRtpJournal` 状态机/磁盘存储/健康观测/压缩调度/终态索引分别拆到 `PaidRtpJournalStateMachine`、`PaidRtpJournalStorage`、`PaidRtpJournalHealth`、`PaidRtpJournalCompactionScheduler`、`PaidRtpJournalTerminalIndex`，`PaidRtpJournal.java` 行数 **637（≤640）**，`ArchitectureGuardTest` 阈值未放宽。
- **外部数据库冒烟缺参数指引（r18，P3-3）**：`MySqlRealServerTest` 在显式 `-Dxrwarp.real.mysql.exclude=none` 但缺少 `XRWARP_REAL_MYSQL_*`/`xrwarp.real.mysql.*` 参数时，改为抛出包含必需/可选系统属性清单、完整示例命令与 CI 强制真实执行说明的 `IllegalStateException`（不再是裸 `AssertionError`）；新增 `MySqlRealServerTestMessageTest` 固定提示内容。CI/Release `storage-smoke` 始终以 `-Dxrwarp.real.mysql.exclude=none` 并注入真实数据库参数运行，缺参数即失败阻断，绝不被跳过。
- **经济锁边界（r16）**：`EconomyBridge` 使用插件实例级 `UUID -> 锁` 细粒度锁（上限 1024，空闲引用计数淘汰），不再跨插件实例共享静态条带锁；同一 UUID 的扣费/查询/退款并发峰值恒为 1，不同 UUID 互不阻塞；第三方 Vault 调用仍在该 UUID 锁内执行，热重载不残留静态锁状态（P3-1）。

## 异步启动就绪契约与第三方 API

- **启动阶段**：`onEnable` 只在服务器线程做纯内存初始化，按顺序设置 `startupState=STARTING`、创建 `whenReady()` 返回的 `CompletableFuture`、创建专用 IO 执行器与调度器、注册最早期 `StartupEventBuffer`（纯内存事件缓冲，不读盘）和 `StartupCommandGate`（非阻塞命令占位 + Paper 26.x 生命周期桥），随后把默认配置复制/旧段原子迁移、快照读取与数据库打开提交到 `XrWarp-IO` 线程。主线程不 sleep/join 磁盘；完成经调度器回主线程 `completeStartup`，在同一插件锁内发布不可变快照、注册全部运行时监听器、关闭缓冲并切到 `READY`。
- **状态与可查询 Future**：`plugin.startupState()` 返回 `NEW / STARTING / READY / FAILED / DISABLED`；`plugin.isReady()` 仅在完整快照已发布且运行时服务接线完成后为 `true`；`plugin.whenReady()` 返回 `CompletableFuture<XrWarpPlugin>`，成功时完成当前插件实例，启动损坏或停用取消时以 `PluginNotReadyException` 异常完成。`whenReady()` 不阻塞调用线程；回调线程执行完 Future 通知，第三方插件可自行切换到主线程再访问 Bukkit 世界。
- **公共 getter 规则**：`config()`、`claims()`、`pools()`、`engine()`、`safety()`、`ledger()`、`chunkLimiter()`、`diagnostics()`、`scheduler()`、`firstJoinStore()`、`legacyH2Report()`、`crossServer()`、`animationRecovery()`、`animation()`、`countdown()` 在 `isReady()` 为 false 时统一抛 `PluginNotReadyException`（含操作名与当前状态），绝不返回空配置或 null 冒充可用；已就绪但内部服务意外缺失时抛 `IllegalStateException`。第三方在 `onEnable` 之后应使用 `plugin.whenReady().thenAccept(...)` 或在确认 `isReady()` 后访问，并在调用线程遵守 Bukkit/Folia 线程归属。
- **早登录事件补偿**：启动窗口内提前到达的 `AsyncPlayerPreLoginEvent`、`AsyncPlayerSpawnLocationEvent`（旧版回退 `PlayerSpawnLocationEvent`）、`PlayerJoinEvent`、`PlayerQuitEvent` 由最早期缓冲按玩家和到达顺序保存（每玩家上限 32 条）。`completeStartup` 在运行时监听器全部注册后于同一插件锁内 `finishAndDrain()`，之后的新事件直接走运行时监听器，不会重复。重放按原顺序执行：prelogin 在启动 IO 线程（位于首登存储加载之后）补跑，出生/进服回主线程；仅有出生/进服且 `isNewPlayer`/`hasPlayedBefore` 提示为新玩家时先补跑一次登录计划，保证首次进服落点与记录只处理一次，重进玩家不被重复随机。启动失败/停用取消会清空缓冲、关闭监听与 readyFuture（不保留半初始化服务或线程）。
- **命令与补全**：未就绪时 `/xrwarp` 与 `/xrwarpadmin` 返回 `command.starting` 或 `command.config-failed` 明确提示，不执行依赖配置的逻辑；就绪后传统 `PluginCommand` 与 Paper 26.x 现代桥均转发真实执行器。现代桥注册稳定的 `PaperCommandBridge.dynamicTabCompleter`：未就绪返回空列表，就绪后动态委托真实玩家/管理员命令的 `onTabComplete`，子命令、world/区域、玩家、目标服建议与权限过滤同直接调用一致，权限不足不泄露候选。旧 Paper 版本完全走传统命令路径。

## 世界配置、传送等待与消息提示

`config.yml` 保留模块、存储、跨服、随机传送、搜索、安全、动画与接管公共选项；`worlds.yml` 采用“一世界一配置块”：顶层 key 就是真实世界名，该世界的 `rtp-*`（随机传送）、`first-entry-*`（按世界首次进入）与 `rtp-cost`（单世界随机传送费用）全部写在下面，要新增世界只需复制整块改世界名；`messages.yml` 保存所有可编辑文案和占位符。旧版 `worlds.yml`（区域 id 顶层块 + 顶层 `first-entry:`）继续只读兼容，不会被改写。

```yaml
# config.yml
messages:
  position: actionbar # actionbar（默认）/ chat / title
  prefix: "&b[XrWarp] &r"
teleport-delay:
  default-seconds: 0
  cancel-on-move: true
  cancel-on-damage: true
  command-window-seconds: 3.0
  cooldown-seconds: 3
  takeover:
    cmi:
      enabled: false # 时间接管：仅倒计时，不接管动画
    multiverse:
      enabled: false
    other:
      enabled: false
rtp:
  animation:
    enabled: true # 动画接管总闸在 integrations.*，与时间接管独立
```

```yaml
# worlds.yml（一世界一配置块；复制整块改顶层世界名即可新增世界）
world:
  rtp-enabled: true                  # 本世界随机传送开关
  rtp-shape: square                  # circle / square / rectangle / polygon
  rtp-min-x: 0                       # 方形/矩形；0..10000 = 10000×10000
  rtp-max-x: 10000
  rtp-min-z: 0
  rtp-max-z: 10000
  # 圆形写法：改 rtp-shape: circle，取消注释并忽略上面的方形边界
  # rtp-center-x: 0
  # rtp-center-z: 0
  # rtp-min-distance: 1000
  # rtp-max-distance: 7000
  # 多边形写法：改 rtp-shape: polygon，取消注释（每行 "x,z"，至少 3 个）
  # rtp-polygon: ["0,0", "10000,0", "10000,10000", "0,10000"]
  rtp-min-y: 30
  rtp-max-y: 200
  # rtp-pool-size: 12                # 不写跟随 config.yml 的 rtp.pool.target-size
  rtp-teleport-delay-seconds: 0      # 0 立即传送；不写跟随全局默认
  rtp-animation: true                # false 单独关闭该世界动画；不写跟随全局总闸
  rtp-cost: 0                        # 单世界费用；0 或不写免费，正数收费，不存在全局默认价格

  first-entry-enabled: false         # 本世界“首次进入”独立开关
  first-entry-shape: square          # 同样支持 circle / square / rectangle / polygon
  first-entry-min-x: 0               # 方形/矩形；默认 0..10000 = 10000×10000
  first-entry-max-x: 10000
  first-entry-min-z: 0
  first-entry-max-z: 10000
  first-entry-min-y: 30
  first-entry-max-y: 200
  first-entry-pool-size: 8
  first-entry-timeout-seconds: 3.0   # 秒，支持 0.5..15.0 小数（旧 -ms 只读兼容）
  first-entry-send-message: true
```

- **倒计时规则**：RTP 最终准入通过后，命中正延时才启动倒计时；倒计时中重复触发会提示“你正在传送中，请稍候”并拒绝；移动（超过半格）、受伤、外部传送默认取消，退出与死亡静默释放点池票据并提供相应消息文案；`xrwarp.delay.bypass` 可跳过等待。
- **接管边界**：`integrations.*` 只控制动画接管，`teleport-delay.takeover.*` 只控制时间接管，两者独立冷却、独立命令归因窗口、可任意组合。Folia 只允许时间接管（不同区域线程无法安全介入动画），该世界 `rtp-animation: false` 时即使开启动画接管也不会播放。
- **单世界费用**：`rtp-cost` 写在对应世界块内，只影响该世界的 `/xrwarp rtp`；不写或 `0` 表示该世界免费，正数才收费，负数/非法值按 `0` 并告警；2.3.3 已删除 `config.yml` 的全局 `rtp.cost`，残留旧键也会被忽略。预检余额、最终准入、实际扣费与失败退款全部按该世界价格一致执行。
- **兼容迁移**：首次生成 `worlds.yml` 时，旧 `config.yml` 的 `rtp.worlds` / `rtp.regions` 会迁移为“一世界一配置块”（字段自动加 `rtp-` 前缀）；若多个区域指向同一世界或世界名不适合作为顶层 key，则回退旧版格式保留全部区域不丢失。同名 id 旧字段以 `rtp.regions` 完全覆盖 `rtp.worlds`，迁移不会再合并两组字段。运行时解析优先级为 `worlds.yml` 同名 > 旧 `rtp.regions` 同名 > 旧 `rtp.worlds` 同名 > 按世界名匹配 > 全局默认；旧配置键、命令、别名、消息占位符与数据格式保持兼容。
- **消息位置**：玩家提示默认 `actionbar`（类似 CMI 随机传送提示位置），可改为 `chat`（聊天栏）或 `title`（屏幕中央）；命令与后台管理输出始终走聊天栏/控制台。`messages.yml` 缺失键回退内置中文文本，支持 `&` 颜色码与既有占位符。

## 跨服传送与 Redis 安全

启用条件：`cross-server.enabled: true`，且目标服在 `allowed-servers` 中（空列表表示仅校验目标服名格式）。各节点必须使用唯一 `server-id`、一致的 Redis 频道与共享密钥。

- **结果协议**：请求方 A 发布 `REQ`；只有真正持有玩家的服 B 才向代理发送一次 `Connect` 并发布正向结果；目标服 C 本地没有该玩家时**不发布失败回包**，不抢先结算；重复/非持有者结果不会提前结算；无人持有只在超时后失败一次。审计记录最终真实结果（成功为 `SUCCESS`）；跨节点审计写入采用可移植的原子条件更新，状态只允许前进（`REQUESTED → SENT → SUCCESS/FAILED/TIMEOUT`），迟到的 `SENT` 不会把 `SUCCESS` 降级，并保留/回填玩家 UUID。
- **Redis 订阅连接**：订阅 socket 不设置读超时（连接超时仍由 `timeout-seconds` 控制），避免空闲超过读取超时后周期性断线重连造成跨服消息丢失窗口；关闭通过关闭 socket 非阻塞唤醒。
- **Redis 认证**：合法 `shared-secret` 至少 32 字节随机值，不能包含 `|` 或换行；所有消息使用 `XRW2` + HMAC-SHA256 签名并用 `MessageDigest.isEqual` 常量时间比较。共享密钥绝不出现在消息中。错误密钥、过期时间戳、重放消息都会拒绝并计数。
- **弱/空密钥失败关闭**：当 `redis.enabled=true` 且密钥为空、过短、含非法字符时，Redis 协调被停用并记录告警，绝不退化为空密钥继续接收跨服消息。旧配置升级时请先配置强密钥再启用多服。
- **网络前置**：Redis 仍应部署在受信任内网或启用 TLS/访问控制；插件签名不能替代网络隔离。建议使用 Redis ACL 限制频道与来源。

配置示例（所有节点一致，仅 `server-id` 不同）：

```yaml
storage:
  type: mysql # 或 mariadb
  sql:
    host: 127.0.0.1
    port: 3306
    database: minecraft
    username: xrwarp
    password: ""

cross-server:
  enabled: true
  server-id: lobby
  proxy-channel: BungeeCord
  allowed-servers: [survival, event]
  request-cooldown-seconds: 5
  request-timeout-seconds: 5.0

redis:
  enabled: true
  host: 127.0.0.1
  port: 6379
  channel: xrwarp:network
  shared-secret: "<32 字节以上随机密钥，所有节点相同>"
```

升级兼容性：配置键、命令与别名、消息占位符和表结构保持兼容；旧配置里空 `shared-secret` 不会再以不安全方式启用 Redis，这是唯一有意的行为收紧。首次进服数据格式新增 revision 字段，旧 H2/MySQL/MariaDB 数据可在启动时自动升级；回滚步骤见 `REMEDIATION_REPORT.md`。

## 数据库与兼容性

- 存储后端：H2 2.3.232、MySQL Connector/J 8.4.0、MariaDB Java Client 3.5.11，连接池 HikariCP 5.1.0。核心表保持既有前缀与字段兼容，`xrwarp_first_join` 增加 `revision` 列用于乐观并发控制。
- 已实测服务端：Paper 26.4-53（Minecraft 26.4，Java 25 运行）、Folia 26.3-8（Minecraft 26.3，Java 25 运行），真实客户端完成首登、RTP、权限拒绝/显式授权后 send、`xrwarpadmin status/reload`、重进、正常关服。
- 数据库：最终 JAR（2.3.2 SHA-256 `6271ee…`）在代理三节点端到端中复用 MySQL 8.4.7 共享库 `xrwarp_proxy`，`xrwarp_transfers` 实查终态 `SUCCESS`（日志 `proxy-e2e-264-2.3.2-db-query.txt`）；2.3.1 最终 JAR 已在真实 MariaDB 10.11.20 与 MySQL 8.4.7 + Paper 26.4 + 真实客户端上复验首登 `DONE`（日志 `mariadb-final-2.3.1-*`、`mysql-final-2.3.1-*`）。
- 领地接入：Lands、Towny、WorldGuard、GriefPrevention、Residence、RedProtect 通过反射接入；没有可用 provider 且 `claims.require-provider: true` 时随机传送与首次进服均拒绝随机。**当前真实插件矩阵覆盖（r19）**：`verification/run-ci-claim-matrix.sh` 默认 `all` 在真实 Paper 26.4-71 上逐一验证 **WorldGuard 7.0.22（+WorldEdit 7.4.7-beta-01）、Towny 0.103.2.0、GriefPrevention 16.18.8、Residence 6.0.4.2（+CMILib 1.6.1.5）、RedProtect 8.1.4** 五个公开插件（固定 SHA-256/SHA-512 下载），每项断言真实插件加载、provider 可用、领地覆盖全部落点时 `/xrwarp rtp` 被拒绝且坐标不变、删除领地后 RTP 成功且落点变化；CI/Release 的 `claim-matrix` 作业直接执行该脚本并覆盖这五个公开 provider。**Lands 9.3.0 为付费授权插件**：脚本优先使用 `XRS_LANDS_JAR` 或本地已授权 JAR（固定 SHA-512 `bde7ee19…f4684a` 校验），有授权时作为第六个 provider 实跑同样断言；**Lands 覆盖边界（公开 CI 不覆盖、需授权 JAR 手工/私有 CI 门禁）**：Lands 9.3.0 为付费授权插件，授权 JAR 因商业许可不能在公开仓库/公开 CI 分发；公开 CI 保持诚实 `SKIP provider=lands reason=licensed_jar_unavailable` 写入 `skipped.txt`/summary，绝不伪装成 PASS。手工或私有 CI 门禁必须使用合法授权 JAR 并设置 `XRS_REQUIRE_LANDS=1`（缺失或 SHA-512 不匹配直接失败阻断），可执行命令：
  `XRS_CLAIM_PROVIDERS=lands XRS_RUN_VAULT_MATRIX=0 XRS_REQUIRE_LANDS=1 XRS_LANDS_JAR=/secure/Lands-9.3.0.jar XRS_CLAIM_LIBRARIES_SEED=/secure/lands-libraries XRS_XRWARP_JAR=target/XrWarp-2.3.5.jar XRS_BOT_MODULES=/opt/xrwarp-bot/node_modules XRS_JAVA_BIN=/opt/jdk-25/bin/java bash verification/run-ci-claim-matrix.sh`
  （`XRS_LANDS_JAR` 会强制 SHA-512 `bde7ee19…f4684a` 校验，矩阵断言真实插件加载、provider 可用、领地覆盖拒绝、删领地后放行并改变落点）。r19 本地使用已授权 Lands 9.3.0 实跑全部六个 provider 均为 PASS（日志 `verification/logs/r19-claim-matrix.log`）；公开 CI 五插件 WorldGuard/Towny/GriefPrevention/Residence/RedProtect 强制 PASS，Lands 公开 CI SKIP 为明确外部许可边界。
- 代理：BungeeCord/Velocity 兼容的插件消息路径已通过单测与真实代理端到端验证。2.3.2 最终 JAR 在 Velocity 4.4.1（Java 25）+ 三个 Paper 26.4 后端 a/b/c + MySQL 8.4.7 + Redis 7.2.5 + Minecraft 26.4 真实客户端上跑通：玩家登录 b，a 控制台 `xrwarp send <玩家> c`，b 离开、c 加入，MySQL `xrwarp_transfers` 终态 `SUCCESS` 且保留玩家 UUID `1d95c852-ac25-3d34-aad3-6c6a9114b39f`（日志 `proxy-e2e-264-2.3.2-*`，脚本 `verification/run-proxy-e2e.sh`）。2.3.1 历史记录保留 Velocity 4.3.1 + Folia 26.3 + 26.3 客户端（`proxy-e2e-2.3.1-*`）；Velocity 4.3.1 协议最高支持 26.3，26.4 需使用 Velocity 4.4.1。
- 构建环境：已验证 JDK 17.0.21+9（Eclipse Adoptium）、JDK 21.0.13+2、Maven 3.9.16、Linux x86_64；2.3.2 首轮本地 JDK17/JDK21 clean verify（121 tests）、JDK17 security profile、离线与可复现构建通过；2026-12-18 第二轮 129 tests 与第三轮 133 tests 的 JDK17/JDK21 clean verify、全新自定义仓库 verify、JDK17/JDK21 security profile、Paper/Folia 矩阵与真实代理三节点全部通过（日志 `verify-2.3.2-p2p3-*`、`verify-2.3.2-p1-01-*`、`server-matrix-20261218-124630-*`、`server-matrix-20261218-195429-*`、`proxy-e2e-2.3.2-p2p3-*`、`proxy-e2e-2.3.2-p1-01-*`）。2.3.1 发布记录：tag `v2.3.1` 指向 `7b016d0`，GitHub Actions CI run 50110745485 与 Release run 50110763627 / Release id 486741870 成功（记录见 `git show b24dd7f:verification/logs/github-actions-release-20261218.txt`）；2.3.2 Release 记录见 `VERIFICATION.md` 第 0 节与 `REMEDIATION_REPORT.md`。

## 许可证与第三方声明

XrWarp 以 **GNU General Public License v3.0** 发布，完整正文见根目录 `LICENSE`、`src/main/resources/LICENSE`，发布 JAR 内路径 `LICENSE`。

- 发布 JAR 同时包含 `THIRD_PARTY_NOTICES.txt` 以及 `licenses/` 下每个 shade 依赖的完整许可证/版权文件（HikariCP、H2、MySQL Connector/J、MariaDB Java Client，以及历史审计所需的 MySQL FOSS Exception 说明）。
- 仅实际进入发布 JAR 的 4 个运行时依赖被 shade 并重定位到 `com.xrwarp.libs.*`；旧版曾打包的 Gson、protobuf-java、org.json、Jedis、commons-pool2 已移除或通过排除规则排除，其中 Gson 仅保留为 Paper API 编译/测试依赖，不进入发布 JAR。
- `verification/verify-license.sh` 在每次 `verify/package` 阶段校验 JAR 根 `LICENSE` 为 GPLv3 正文、三处 GPLv3 正文一致、第三方声明与许可文件齐全且不含被排除依赖；`LicenseNoticeTest` 同步校验 shade 依赖声明，缺失任一项都会使构建失败。
- 兼容性复核结论（工程复核，非法律意见）：MySQL Connector/J 采用 GPLv3 + Universal FOSS Exception，可在 GPLv3 项目中分发；MariaDB Java Client 为 LGPL-2.1，未修改分发并附完整声明；H2 为 MPL-2.0/EPL-1.0 双许可；HikariCP 为 Apache-2.0；均与本项目 GPLv3 分发兼容。若需商用合规最终确认，请由法务复核 `THIRD_PARTY_NOTICES.txt`。

## CI 真实服务端与跨服矩阵（r16）

- CI（`.github/workflows/ci.yml`）与 Release（`.github/workflows/release.yml`）新增强制作业：`server-matrix` 使用官方固定版本 **Paper 26.4-71**（SHA-256 `78efd344…9ddd`）与 **Folia 26.3-31**（SHA-256 `c6c4db65…086e`），先执行真实 Paper 26.x 内嵌 paper-api 的 `AsyncPlayerSpawnLocationEvent` / `PlayerConfigurationConnection` / `PlayerProfile` 签名断言，再由无头机器人逐端验证插件加载、首次进服落点、`/xrwarp` 命令可见性、RTP 坐标变化、未显式授权 OP 的 `/xrwarpadmin` 与 `/xrwarp send` 拒绝、控制台/RCON 管理与显式授权后 `send` 提交；`cross-server-matrix` 安装真实 `redis-server` 并执行三节点跨服协议、弱密钥/错误口令/错误 ACL/越界 database/重放 fail-closed 与真实 Redis 回环。由于 npm 发布的 `mineflayer@4.39.0`/`minecraft-protocol@1.68.0`/`minecraft-data@3.119.0` 尚未内置 26.3/26.4 协议，`server-matrix` 每次按仓库 `verification/mcdata/SHA256SUMS` 校验后将固定协议数据与适配层叠加到机器人依赖目录。Release 的 `publish` 依赖 `gate`、`server-matrix`、`cross-server-matrix`，任一矩阵失败即阻断发布（P2-2/P2-3）。
- 本地完整真实客户端矩阵仍可运行 `bash verification/run-server-matrix.sh`；在无头 CI 环境（`CI=true` 且无真实客户端目录，或设置 `XRS_HEADLESS_CI=1`）会自动切换到 `verification/run-ci-server-matrix.sh`。

### r17 新增自动化门禁（P2-3 / P3-3 / P3-4）

- `mcdata-repro`：运行 `bash verification/build-mcdata.sh` 从固定 SHA-512 的上游 npm tgz 包与仓库内可读补丁（`verification/mcdata/patches/`）重建两个协议归档，执行 `sha256sum -c verification/mcdata/SHA256SUMS` 并 `git diff --exit-code -- verification/mcdata`，任何字节差异阻断构建。
- `storage-smoke`：CI/Release 启动 MySQL 8.4 与 MariaDB 11.4 服务容器（端口 3306/3307），运行 `verification/run-ci-storage-smoke.sh` → `MySqlRealServerTest`，对两种外部数据库分别断言建表、迁移版本、首登 `PENDING+DONE` 写入与跨服审计写入（`XRW2-EVIDENCE real-db: backend=... schema=OK migration_revision=OK first_join=PENDING+DONE cross_server_audit=SUCCESS`），失败即退出非 0。
- `claim-matrix`：CI/Release 在 JDK 25 + 固定版本机器人依赖下启动真实 Paper 26.4-71、WorldGuard 7.0.22 与 WorldEdit 7.4.7-beta-01（均按固定 SHA-256/SHA-512 校验），运行 `verification/run-ci-claim-matrix.sh`：`xrwarpadmin providers` 断言 `worldguard 可用=true`，区域覆盖时 `/xrwarp rtp` 被拒绝且坐标不变，删除区域后 RTP 正常传送并改变落点。
- `release.yml` 的 `publish` 的 `needs` 扩展为 `[gate, server-matrix, cross-server-matrix, mcdata-repro, storage-smoke, claim-matrix]`，任一失败阻断发布；CI 与 Release 均把完整存储冒烟/领地矩阵/构建日志通过 artifact 上传，仓库 `verification/logs/` 只保留摘要级记录。

## 验证与证据

完整命令、输出摘要与环境指纹见 [VERIFICATION.md](VERIFICATION.md)；以下为常用入口：

```bash
# 功能增强与收费 RTP 定向回归
mvn -B -Dtest=WorldConfigSplitTest,TeleportCountdownServiceTest,TeleportTakeoverTest,MessagesDisplayTest,PluginConfigFilesTest,PaidRtpCrashRecoveryTest,PaidRtpWithdrawUnknownTest test

# 8 个新增/重点回归测试
mvn -B -Dtest=MainThreadStorageAffinityTest,MainThreadIoAffinityTest,FoliaRegionOwnershipTest,MultiServerFirstJoinStoreTest,CrossServerThreeNodeTest,RedisAuthHardeningTest,RtpFinalAuthorizationTest,FirstJoinStoreMemoryTest test

# 真实 Paper 26.4 / Folia 26.3 矩阵（需预先准备测试服与真实客户端）
XRS_MATRIX='Paper-26.4|/path/Paper-26.4|26.4;Folia-26.3|/path/Folia-26.3|26.3' \
  bash verification/run-server-matrix.sh

# 三节点受控 Redis + 真实 Redis 冒烟
bash verification/run-cross-server-matrix.sh

# 许可证与安全门禁
bash verification/verify-license.sh target/XrWarp-2.3.5.jar
mvn -B -Psecurity verify
```

实时证据归档在 `verification/logs/`，其中 `baseline-pre-remediation/` 保存整改前 2.3.1 的 MySQL 8.4.7、Lands/Towny/WorldGuard 与长时压测历史日志，仅供兼容性背景参考；2.3.2 首轮验收证据以 `VERIFICATION.md` 第 0 节为准；2026-12-18 P2/P3 第二轮验收证据（`verify-2.3.2-p2p3-*`、`verify-2.3.2-p2p3-customrepo-jdk17.log`、`targeted-tests-20261218-p2p3.log`、`baseline-p2p3-*`、`server-matrix-20261218-124630-*`、`proxy-e2e-2.3.2-p2p3-*`、`permission-defaults-2.3.2-p2p3.log`）以 `VERIFICATION.md` 第 0.0 节与 `REMEDIATION_REPORT.md` 第 0.0 节为准；`*-final-2.3.1-*` 等为 2.3.1 已发布历史证据。

## 目录结构

- `src/main/java/com/xrwarp/`：命令、模块编排、随机/点池、存储、网络、动画、领地 provider、调度适配。
- `src/main/resources/`：`config.yml`、`worlds.yml`、`messages.yml`、`plugin.yml`、`LICENSE`、`THIRD_PARTY_NOTICES.txt`、`licenses/`。
- `src/test/java/`：默认 surefire 93 个测试类 / 303 项测试（另有 `RedisBusRealServerTest` 2 项与 `MySqlRealServerTest` 1 项由矩阵脚本执行），覆盖线程/存储亲和、Folia 所有权、多服首登、跨服三节点、Redis 安全与应答 fail-closed、最终授权、内存上界、许可证与依赖锁、现代领地插件 API 兼容、关服排空、收费 RTP 崩溃恢复/退避重试/journal、扣费异常未知状态、配置拆分与迁移、传送倒计时、时间/动画独立接管、消息位置与同步兼容入口守卫。
- `verification/`：许可证校验、安全扫描脚本、依赖锁更新、Paper/Folia 矩阵脚本、跨服矩阵脚本、真实代理三节点脚本 `run-proxy-e2e.sh`、测试权限桥 `matrix-test-plugin/`、日志归档。
- `third_party/maven-repo/`：固定 Paper API 与构建所需离线依赖仓库。
