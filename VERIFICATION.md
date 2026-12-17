# 验证记录

本文件只记录仓库内能找到证据、且可以按给出命令复验的结论。没有留存证据的项目明确标为“尚未验证”，不把口头结论或本地临时环境当成验证结果。

## 1. 本地构建与测试

环境：Linux，Maven 3.9.16，离线本地仓库；JDK 17 使用 `1.20.4-R0.1-SNAPSHOT` 编译 API（Java 17 类文件），JDK 21 使用默认 `1.20.6-R0.1-SNAPSHOT` 编译 API；两者均输出 Java 17 字节码并把全部测试跑在对应 JDK 上。CI 配置（JDK 17/21 矩阵）位于 `.github/workflows/ci.yml`，在 `ubuntu-latest` 上用 Maven Central 与 PaperMC 仓库执行同一 `mvn -B verify`。

2.3.1 最终复验（2026-12-17，完整输出归档于 `verification/logs/verify-2.3.1-jdk17.log`、`verify-2.3.1-jdk21.log`）：两个 JDK 均执行 `mvn -o -B clean verify`，结果均为 **38 个测试类、93 个 JUnit 5 测试全部通过**，**10 个 JaCoCo 门槛全部通过**，`BUILD SUCCESS`。

| 命令 | 结果 |
| --- | --- |
| `JAVA_HOME=<jdk17> mvn -o -B clean verify` | 38 个测试类、93 个 JUnit 5 测试全部通过；10 个 JaCoCo 门槛全部通过；`BUILD SUCCESS`（`verify-2.3.1-jdk17.log`） |
| `JAVA_HOME=<jdk21> mvn -o -B clean verify` | 38 个测试类、93 个 JUnit 5 测试全部通过；10 个 JaCoCo 门槛全部通过；`BUILD SUCCESS`（`verify-2.3.1-jdk21.log`） |
| `mvn -o -B verify -Djacoco.line.minimum=0.99` | 在 `check-random-math` 触发 `Coverage checks have not been met` 并失败，证明覆盖率阈值在 `verify` 阶段真实生效（2.3.0 阶段验证，门槛配置未变） |

最终交付的 `XrWarp-2.3.1.jar`（JDK 21 `clean verify` 构建，`target/XrWarp-2.3.1.jar`，6,841,229 字节，3314 个 zip 条目，Java 17 字节码）SHA-256 为：

```text
2d799f3ef47a82c841eb979f8ba79761ee6849b93090804506fa0e16b4484070
```

JDK 17 使用 1.20.4 编译 API，产出的 jar 与 JDK 21 使用 1.20.6 编译 API 的 jar 在 API 引用上有差异（不逐字节相同），两者都以 Java 17 字节码构建并通过同一套 93 项测试与 10 个门禁；实机测试均运行在 Paper/Folia 1.20.6+ 兼容路径上。GitHub Release 工作流使用 JDK 21 重建并单独生成 `SHA256SUMS.txt`。

## 2. JaCoCo 覆盖率门槛与实测

`pom.xml` 在 `verify` 阶段配置 10 个 JaCoCo `check` 执行，`jacoco.line.minimum` 默认 `0.70`（可通过 `-Djacoco.line.minimum=` 覆盖以验证门禁）。统计范围是各领域可在单测内执行的核心/数学/编排层，不把依赖完整服务端生命周期的外壳类混入分母：

| 门槛执行 ID | 统计范围 | 行覆盖 | 门槛 | 结果 |
| --- | --- | --- | --- | --- |
| `check-random-math` | `RegionSpec*`、`BiomeRules`、`SpotPool*`、`PoolSpot`、`BadSpotLedger`、`SafetyGate`、`ColumnSampler`、`SearchDiagnostics*`、`ChunkLoadLimiter`、`PoolHealthTracker*` | 698 / 787 = 88.7% | ≥70% | 通过 |
| `check-store` | `com.xrwarp.store.*` | 499 / 650 = 76.8% | ≥70% | 通过 |
| `check-network-protocol` | `CrossServerService`（含内部类） | 292 / 343 = 85.1% | ≥70% | 通过 |
| `check-animation-math` | `AnimationMath`、`AnimationRecoveryStore*`、`camera.CameraPlanner*` | 118 / 129 = 91.5% | ≥70% | 通过 |
| `check-animation-orchestration` | `RtpAnimationService*`、`AnimationCameraController*`、`AnimationRecovery*`、`AnimationStateRecovery*` | 437 / 817 = 53.5% | ≥45% | 通过 |
| `check-module-orchestration` | `TeleportService*`、`FirstJoinService` | 337 / 570 = 59.1% | ≥50% | 通过 |
| `check-command-orchestration` | `XrWarpCommand*` | 48 / 49 = 98.0% | ≥90% | 通过 |
| `check-economy` | `com.xrwarp.economy.*` | 51 / 53 = 96.2% | ≥90% | 通过 |
| `check-claim-orchestration` | `ClaimRegistry*` | 81 / 86 = 94.2% | ≥90% | 通过 |
| `check-claim-providers` | `com.xrwarp.claim.provider.*` | 193 / 343 = 56.3% | ≥50% | 通过 |

报告生成于 `target/site/jacoco/`（`verify` 阶段自动生成，不纳入仓库）。整包行覆盖 3860 / 7344 = 52.6%，仍低于数学核心；低覆盖部分主要是依赖完整服务端生命周期的 PacketEvents 相机、`XrConfig` 等外壳与 RedisBus；编排层已从 0% 补到上表水平，未覆盖分支继续由实机日志兜底，不虚报为已覆盖。

## 3. 结构与测试补强结果

- **点池与随机搜索拆分**：`SpotPoolManager` 800 → 552 行，`RandomEngine` 716 → 312 行；单次候选尝试/区块加载回调拆出 `SpotPoolCandidatePipeline`（329 行）与 `RandomSearchRunner`（460 行），并新增 `ChunkLoadLimiter`、`SearchDiagnostics`、`PoolHealthTracker`、`ColumnSampler`、`PoolAttempt` 等小类。`ArchitectureGuardTest` 在测试阶段守卫单类 ≤800 行、`SpotPoolManager` ≤600、`RandomEngine` ≤400、`SpotPoolCandidatePipeline`/`RandomSearchRunner` ≤520。
- **动画与配置分层**：`RtpAnimationService` 1655 → 798 行；计算机辅助职责拆到 `AnimationPolicyEvaluator`、`AnimationCameraController`、`AnimationWatchdog`、`AnimationStateRecovery`，并提取 `AnimationSession`、`AnimationColumns`、`AnimationPhase`、`AnimationAbortMode`。`XrConfig` 882 → 388 行；网络与传送配置加载拆到 `NetworkSettingsLoader`、`TeleportSettingsLoader`，配置快照语义不变，`ConfigSnapshotTest` 守护。
- **旧 2.1.0 H2 自动迁移**：新增 `LegacyH2Migrator`（520 行）。启动时自动检测插件根目录/旧配置路径与目标路径上的 2.1.0 `xrwarp_anchor` H2 文件：若目标路径就是旧库先改名腾位；只读打开旧库并导出同格式 `<旧库>.export.tsv`；按 UUID 导入新表且已有 UUID 不覆盖；全部成功且无无效行才把旧文件改名为 `.migrated`；损坏库先尝试 H2 `Recover`，失败保留原文件并在日志给出带 `playedBefore` 细节的恢复指引。`/xrwarpadmin migrate` 可事后重跑迁移。`LegacyH2MigratorTest` 3 个用例覆盖迁移不覆盖已有 UUID、目标路径旧库先迁移、损坏文件保留并报告。
- **编排层测试**：新增 `AnimationCameraControllerTest`、`AnimationLifecycleTest`、`FirstJoinServiceTest`、`TeleportServiceTest`、`XrWarpCommandTest`、`EconomyBridgeTest`、`ClaimRegistryTest`、`ClaimProvidersFailClosedTest`、`WorldGuardProviderTest`、`ArchitectureGuardTest`、`LegacyH2MigratorTest` 等；覆盖动画策略判定/相机切换/中断恢复编排、命令分支与权限、经济扣费退款、领地注册表与 provider fail-closed、配置快照。全仓库共 38 个测试类、93 个测试方法。
- **点池容量压力分类修复**：压测中发现 `SpotPoolCandidatePipeline.checkClaim` 在 `SpotPool.offer` 因队列已满返回 `false` 时调用 `attempt.finish(Reason.OTHER)`，被 `PoolHealthTracker` 误判为“世界/调度器连续系统失败”并退避告警。修复为归入 `Reason.PRESSURE`（只计入队列压力，不触发系统故障退避），并在 `NewMechanicsTest` 增加 `PRESSURE` 不触发退避断言。

## 4. 实机证据（XrWarp 2.3.1，Paper 26.4 / Folia 26.3 / 真实数据库与领地插件）

原始日志已脱敏归档到 `verification/logs/`：绝对路径替换为 `<server264>`/`<folia>`/`<home>` 等，回环地址替换为 `<loopback>` 且端口替换为 `<port>`，玩家 UUID 替换为 `<uuid>`；未包含密码、令牌或外部网络地址。测试账号名保留以便对照。服务端均使用 Java 25 运行，插件字节码为 Java 17。说明：本轮实机日志来自 2.3.1 迭代构建（存储层、领地查询层与最终版本未变；WorldGuard 修复后的构建在抽出 `findLocationConstructor` 辅助方法前采集，最终代码行为等价并由 3 个单测覆盖；长时压测使用最终主代码 jar）。

### 4.1 Paper 26.4-53 与 Folia 26.3-8（既有基线）

- **Paper 26.4-53**（XrWarp + PacketEvents 2.15.1 + H2）：启动 `Done (37.686s)`；服务器空闲超过点有效期后，新账号 `R23FinalPaper` 首登直接落在 `3928.5, 66.0, 4109.5` 并收到首次进服提示；`op` 后无命令树异常；`doctor`、`rtpstats`、`check` 正常返回，`check world 0 64` 可落点地面 Y=69；`/xrwarp rtp` → `world（-1741, 3293）`（实体坐标 `-1741.5, 65.0, 3292.5`）；冷却提示“还需 6 秒”；`/xw rtp` → `world（867, -1679）`；退服重进登录坐标 `866.5, 67.0, -1679.5` 与落点一致且无重复首登提示；`/xrwarp rtp nether_test` → `world_nether（-86, 73）`（Y=32.0，Dimension `minecraft:the_nether`，无开阔天空按设计即时直传）；`/xrwarp rtp end_test` → `world_the_end（69, -8）`（Dimension `minecraft:the_end`，落地 Y=61.0）；`send server-2` 提交成功，`forbidden` 与 `server-1` 返回预期拒绝提示。证据：`paper26.4-2.3.1-server.log`、`paper26.4-2.3.1-client-chat.log`、`paper26.4-2.3.1-rcon-send.txt`。
- **Folia 26.3-8**（XrWarp + H2，superflat 测试世界临时 `min-y=-64`）：启动 `Done (15.846s)`；新账号 `R23FinalFolia` 首登落在 `4513.5, -60.0, -745.5` 并收到首登欢迎语；`doctor`、`rtpstats`、`check` 正常；`/xrwarp rtp` → `world（-3530, -4477）`（点池直出，`rtpstats` 搜索计数 0）；`/xw rtp` → `world（-6055, -3194）`；退服重进登录坐标 `-6055.5, -60.0, -3194.5` 与最后落点一致且无重复首登欢迎语；`send server-2` 提交成功，两条非法目标拒绝；全程无跨区域线程异常或异步区块加载异常。证据：`folia26.3-2.3.1-server.log`、`folia26.3-2.3.1-client-chat.log`、`folia26.3-2.3.1-rcon-send.txt`。

### 4.2 真实 MySQL 8.4.7 / MariaDB 10.11.5 闭环

证据：`verification/logs/mysql-2.3.1-*`、`maria-2.3.1-*`、`mysql-mariadb-2.3.1-db-query.txt`。Paper 26.4-53，真实 MC 26.4 客户端，两位全新账号分别连 25581（MySQL 8.4.7:3308，库 `xrwarp_live`）与 25582（MariaDB 10.11.5:3307）：

- 启动日志分别出现 `存储后端已连接：MySQL <loopback>:3308/xrwarp_live` 与 `...MariaDB <loopback>:3307/xrwarp_live`，自动建表 `xrwarp_first_join`、`xrwarp_transfers`，`Done (12.2s)` / `Done (19.7s)`。
- 新账号 `DBMysql03` 首登落点 `(262.5, -60.0, 13.5)` 并收到“你已在新世界安家，这里就是你的出生点。”；`xrwarp_first_join` 写入 `DONE / world / 262.5 / -60 / 13.5`。新账号 `DBMaria01` 首登 `(116.5, -60.0, -450.5)`，对应行 `DONE / world / 116.5 / -60 / -450.5`。
- 两位玩家在聊天栏执行 `/xrwarp send <玩家> server-2` 均收到“已把玩家提交传送到 server-2”；`forbidden` 返回“目标服不在 cross-server.allowed-servers 中”；`bad!` 返回“目标服名不合法”。`xrwarp_transfers` 两库均有 `SENT / server-1 → server-2` 审计行；MariaDB 的 `detail` 列 UTF-8 HEX 为 `E5B7B2E68F90E4BAA4E7BB99E4BBA3E79086`（“已提交给代理”），中文写入正确。
- 说明：这两轮实机使用 2.3.1 存储层未改动的构建；之后存储代码未变。

### 4.3 真实领地插件闭环（Paper 26.4）

证据：`verification/logs/lands-2.3.1-*`、`towny-2.3.1-*`、`worldguard-2.3.1-*`。三个隔离测试服均为 Paper 26.4-53 + 真实客户端；为让搜索集中在领地内，测试配置临时设置 `pool.enabled=false`、`claims.require-provider=true`、主世界 `center` 为目标领地中心、`min-y=-64..100`、`cooldown=0`，仓库默认配置未变。

- **Lands 9.3.0**：`/xrwarpadmin providers` 显示 `lands 可用=true`；新账号 `LandOp01` 首登 `(2.5, -60, 7.5)`，H2 首登记录 1 条；创建 `TestLand` 领地后把搜索中心移到领地内，`/xrwarp rtp world` 返回“未找到安全落点”，`rtpstats` 候选计数 `领地=19`、搜索 `无落点=1`，证明领地内候选被拒绝；创建领地前同一区域可正常落点。
- **Towny 0.103.2.0**（已有城镇 Haven 占 `world 0,-1` 区块）：`providers` 显示 `towny 可用=true`；`TownOp01` 首登落在默认出生点 `(7.5,-60,5.5)`（搜索中心在 Haven 领地内，候选全部被拒后回退默认出生点，未写首登锚点）；把 RTP 中心放在领地内执行 `/xrwarp rtp world` 返回“未找到安全落点”，`rtpstats` 候选 `领地=2`；把 RTP 中心移到城外 `(80,80)` 后 `/xrwarpadmin reload`，同一玩家 RTP 成功落到 `world（81, 76）`。
- **WorldGuard 7.0.22 + WorldEdit 7.4.7-beta-01**：`providers` 显示 `worldguard 可用=true`；创建覆盖 `(-50,-64,-50) → (50,100,50)` 的 cuboid 区域 `block-all`。中心 `(8,8)` 在区域内时 `/xrwarp rtp world` 返回“未找到安全落点”，`rtpstats` 候选 `领地=19`；中心移到区域外 `(80,80)` 并 reload 后 RTP 成功落到 `world（81, 84）`，`rtpstats` 搜索 `成功=1 / 无落点=1`、候选 `领地=19 / 落点=1`。
- **本轮实机发现并修复的兼容 Bug**：WorldEdit 7 的 `com.sk89q.worldedit.util.Location` 构造器第一参声明为 `Extent`（`World` 的父接口），旧代码用 `getConstructor(World.class, double, double, double)` 精确查找抛 `NoSuchMethodException`，随后回退到 WorldGuard 7 已删除的 Bukkit `Location` 重载又失败，导致安装 WorldGuard 时所有候选都被 fail-closed 拒绝，而 `providers` 仍显示“可用”。2.3.1 修复为按参数可赋值性解析构造器，并新增 `WorldGuardProviderTest` 3 个回归用例；修复后在真实 WorldGuard + WorldEdit 上完成“区域内拒绝 / 区域外成功”双向验证。

### 4.4 长时高负载压测（10 分钟 / 120 采样）

证据：`verification/logs/load-paper26.4-2.3.1-samples.csv`、`load-paper26.4-2.3.1-summary.txt`、`load-paper26.4-2.3.1-console.log`、`load-paper26.4-2.3.1-rcon-raw.log`、`load-paper26.4-2.3.1-script.py`。

Paper 26.4-53（Java 25，`-Xms512M -Xmx1G -XX:+UseG1GC -XX:+ParallelRefProcEnabled -XX:MaxGCPauseMillis=100`，view-distance=4，superflat，难度 peaceful；H2 文件库，跨服/Redis/领地 provider/动画关闭，点池启用 `target-size=4 / max-in-flight=12 / refill-interval=20t`）。脚本每 5 秒通过 RCON 执行 `xrwarpadmin pool scan world 200` 强制持续补货，每秒记录采样，共 120 个样本（t=0..595s）：

- TPS：全量 120 样本最小 19.9、平均 20.0；稳态 t≥60s 全程 20.0。
- MSPT `avg_5s`：全量 0.5..4.9 ms（平均 0.834，p95 1.3）；稳态 0.5..1.8 ms（平均 0.757，p95 1.1）。
- MSPT `max_1m`：全量最大 71.2 ms（启动首 60 秒内的区块生成尖峰）；稳态 6.8..46.9 ms，末值 16.6 ms。
- 内存 RSS：1016024 → 1456160 KB（稳态 1199832..1456160 KB）；线程 66..72（末值 68）；FD 179..309（末值 309，对应打开的 world 区域文件句柄与插件 socket，非持续泄漏）。
- 结束计数（`xrwarpadmin pool world`）：队列=12（目标 4，上限 12）、在途=12、入库=84、过期=72、背压=1344、队列丢弃=624、等待超时=0、坏点=0；搜索计数全 0（`scan` 直接走点池管线，不计入玩家实时搜索）。
- 结论：并发上限、全局背压与队列上限按设计拦截超额扫描负载；TPS 稳态 20.0、MSPT 平均 <1 ms，内存/线程/FD 无持续泄漏特征；服务端日志中“连续 N 次系统失败”告警 0 条，XrWarp 异常堆栈 0 条。首轮压测暴露的“队列满丢弃误记为 OTHER 系统失败”已按第 3 节修复，本记录全部为修复后干净重跑。

### 4.5 第三方插件同服诊断（非最终验收证据）

`verification/logs/paper26.4-2.3.1-thirdparty-diagnostic.log` 记录的是同一测试服上同时加载 CMI 9.8.12.2、CMILib 1.6.1.5、LuckPerms 5.5.71、Vault 1.7.3-b131、Multiverse-Core 5.9.0-pre、PacketEvents 2.15.1 时的诊断轮次。该轮中玩家执行 `op` 时控制台出现 `java.lang.UnsupportedOperationException: Invalid argument type: string()`（堆栈位于 Paper `ClientboundCommandsPacket.createEntry`）。把上述第三方插件移出后，仅保留 XrWarp（以及单独保留 PacketEvents 的最终轮）执行相同 `op` 与玩家命令全部不再出现该异常，证明该异常来自第三方插件的旧 `plugin.yml` 命令节点而非 XrWarp 的现代命令节点。

## 5. GitHub Release 与 CI 实跑

`.github/workflows/release.yml` 在推送 `v*` 标签时：解析 `pom.xml` 版本并校验标签一致 → JDK 21 `mvn -B verify` → `git archive` 生成 `XrWarp-source-<版本>.zip` 与 `XrWarp-<版本>.jar` → 输出 `SHA256SUMS.txt` → `gh release create` 上传三个文件。

- **v2.3.1 标签实跑成功**：标签 `v2.3.1` 指向提交 `9c3bdee`；Release 工作流运行 `50001364102`（<https://github.com/3368488233/XrWarp/actions/runs/50001364102>）状态 success（1m2s），完整执行了标签/版本校验、JDK 21 `mvn -B verify`、源码归档、SHA-256 与 `gh release create`；Release 页面 <https://github.com/3368488233/XrWarp/releases/tag/v2.3.1> 已生成三个资产并已下载校验 `sha256sum -c SHA256SUMS.txt` 通过：
  - `XrWarp-2.3.1.jar`（6,841,229 字节，SHA-256 `b97aaba97b08423ff5647c1fc1e3152dcb9e99299bb4f81e36d2218215051b41`）
  - `XrWarp-source-2.3.1.zip`（2,041,112 字节，SHA-256 `0d8eb42a3386a610f28d0bfde9bd6c5bc332024a7b7aeaf4a5fdc522f5f1dc5c`）
  - `SHA256SUMS.txt`
- Release 资产 jar 与第 1 节本地 JDK 21 `clean verify` jar 的 3314 个 zip 条目内容逐一 SHA-256 相同，仅 zip 时间戳不同；本地交付包与 Release 资产均以各自 `SHA256SUMS` 为准。
- main 分支提交 `9c3bdee` 的 CI 运行 `50001348528`（<https://github.com/3368488233/XrWarp/actions/runs/50001348528>）JDK 17/21 矩阵均 success（59s）；历史 CI 运行 `49975366191`（提交 `3598744`）与 `50001030039` 亦通过。

## 6. 现有 Paper 21 实机截图归档

以下截图来自上一版交付，已复制归档到 `verification/paper21/`，作为既有实机证据引用（不是本轮产物）：

- `verification/paper21/paper21-firstjoin.png`：Paper 21 首次进服落点。
- `verification/paper21/paper21-rejoin.png`：退服重进位置保持。
- `verification/paper21/paper21-rtp.png`：`/xrwarp rtp` 传送落点。
- `verification/paper21/paper21-cross-ok.png`：跨服 send 成功后提交代理。
- `verification/paper21/paper21-cross-denied.png`：非白名单/拒绝路径。

## 7. 尚未验证 / 证据缺口

- **BungeeCord/Velocity 真实代理闭环**：仓库内没有代理端到端日志；已验证的是本地插件消息提交、Redis 协议请求/结果/拒绝/超时路径（单测）以及 Paper 21 / Paper 26.4 / Folia 26.3 的本服提交与拒绝路径。
- **真实 GriefPrevention / Residence / RedProtect**：运行时查询未留存实机日志；Lands、Towny、WorldGuard 已在 Paper 26.4 实测（第 4.3 节）。
- **多台真实后端服共享 Redis**：未留存完整多服闭环日志；本地 fakeredis 远程请求/结果/超时路径已有测试与实机证据。
- **CMI/Multiverse 真实传送门路径**：只验证了命令传送、跨世界命令和第三方 `teleportAsync`；门方块与门事件场景未搭建，`portals` 开关与归因只做了纯函数测试。
- **`cross-world: skip` 的真实跨世界效果**：只做了配置解析测试，实服只跑过 `arrival` 与大跨度 `AUTO` 相机回退。
- **Folia 旧 2.1.0 H2 库**：由 `LegacyH2Migrator` 自动检测、导出与迁移，单测覆盖；严重损坏到 H2 `Recover` 也无法读取的旧库会保留原文件并给出人工恢复指引。
- **Folia 2.3.1 的 superflat 测试配置**：测试时临时把 `search.min-y`/`join.min-y` 改为 `-64`，仓库默认配置未改动。