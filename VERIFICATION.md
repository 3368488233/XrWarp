# 验证记录

本文件只记录仓库内能找到证据、且可以按给出命令复验的结论。没有留存证据的项目明确标为“尚未验证”，不把口头结论或本地临时环境当成验证结果。

## 1. 本地构建与测试

环境：Linux，Maven 3.9.16，离线本地仓库；JDK 17 使用 `1.20.4-R0.1-SNAPSHOT` 编译 API（Java 17 类文件），JDK 21 使用默认 `1.20.6-R0.1-SNAPSHOT` 编译 API；两者均输出 Java 17 字节码并把所有测试跑在对应 JDK 上。CI 配置（JDK 17/21 矩阵）位于 `.github/workflows/ci.yml`，在 `ubuntu-latest` 上用 Maven Central 与 PaperMC 仓库执行同一 `mvn -B verify`。2026-12-16 的 GitHub Actions 运行 `49841574815`（提交 `dc69ead`，<https://github.com/3368488233/XrWarp/actions/runs/49841574815>）中 `Verify (JDK 17)` 与 `Verify (JDK 21)` 两个任务均为 success。CI 首次运行时 JDK 17 任务曾遇到 Maven Central 429 限流（重跑后消失）以及测试执行顺序下 `ChunkTicketLeaseTest` 直接动态代理 `World` 触发 Paper 1.20.4 API `Registry` 静态初始化 NPE；后者已由提交 `dc69ead` 修复（代理前先调用 `BukkitBootstrap.install()`），本地 JDK 17/21 复验均为 42 测试全过。

| 命令 | 结果 |
| --- | --- |
| `JAVA_HOME=<jdk17> mvn -o -B verify` | 23 个测试类、42 个 JUnit 5 测试全部通过；4 个 JaCoCo 门槛全部通过；`BUILD SUCCESS` |
| `JAVA_HOME=<jdk21> mvn -o -B verify` | 23 个测试类、42 个 JUnit 5 测试全部通过；4 个 JaCoCo 门槛全部通过；`BUILD SUCCESS` |
| `mvn -o -B verify -Djacoco.line.minimum=0.99` | 在 `check-random-math` 触发 `Coverage checks have not been met` 并失败，证明覆盖率阈值在 `verify` 阶段真实生效 |

测试从旧 `tools/` 下的 15 个 `main` 方法断言程序迁移为 `src/test/java` 的 15 个 JUnit 5 测试类，原有断言与 `check` 语义保留；另新增 8 个测试类、27 个测试方法（合计 23 个测试类、42 个测试方法）：

- `CrossServerServiceProtocolTest`（8）：伪造密钥、过期/未来时间戳、非白名单 target、串线/不匹配 RES、160 笔 pending 并发重复结算、协议信封与 secret 校验、send 参数/权限/冷却/生命周期、非法启动配置。
- `CrossServerBukkitPathTest`（4）：假 Bukkit Server 门面下的启用/重载/停用注册生命周期、本地玩家提交成功与全部失败结算、远程结果回报、自目标请求、超时与限流/去重表裁剪。
- `SpotPoolConcurrencyTest`（3）：并发取点唯一交付、并发 offer/acquire 唤醒、shutdown 收尾。
- `BadSpotLedgerTtlTest`（2）：TTL 过期清理、清理节流、`ttl<=0`、脏标记持久化、8 线程并发 mark/isBad 与落盘重读。
- `InMemoryStorageTest`（4）：H2 内存库真实驱动下 `FirstJoinStore` / `TransferRepository`、旧 TSV 迁移不覆盖已有 UUID、非法 `mem:` 名称与 null 设置。
- `SafetyGateBoundaryTest`（4）：世界边界为 0/NaN/越界、负 min-y、headroom=0/负数、区块未加载、WorldGuard allow/block 列表边界。
- `ConfigSnapshotTest`（1）：配置快照加载结果与旧默认值迁移语义。
- `ChunkTicketLeaseTest`（1）：Folia 区块票据租约重复 close 只释放一次、未持有/null 为安全 no-op。

## 2. JaCoCo 覆盖率门槛与实测

`pom.xml` 在 `verify` 阶段配置 4 个 JaCoCo `check` 执行，`jacoco.line.minimum` 默认 `0.60`（可通过 `-Djacoco.line.minimum=` 覆盖以验证门禁）。统计范围是各领域可在单测内执行的核心/数学层，不把依赖 Bukkit/Redis 的编排层或网络 I/O 包装类混入分母：

| 门槛执行 ID | 统计类 | 行覆盖 | 结果 |
| --- | --- | --- | --- |
| `check-random-math` | `RegionSpec*`、`BiomeRules`、`SpotPool*`、`PoolSpot`、`BadSpotLedger`、`SafetyGate` | 412 / 502 = 82.1% | 通过 ≥60% |
| `check-store` | `com.xrwarp.store.*` | 258 / 338 = 76.3% | 通过 ≥60% |
| `check-network-protocol` | `CrossServerService`（含内部类） | 293 / 343 = 85.4% | 通过 ≥60% |
| `check-animation-math` | `AnimationMath`、`AnimationRecoveryStore*`、`camera.CameraPlanner*` | 123 / 134 = 91.8% | 通过 ≥60% |

报告生成于 `target/site/jacoco/`（`verify` 阶段自动生成，不纳入仓库）。整包行覆盖约 27%，低覆盖部分主要是依赖服务端生命周期的 `RtpAnimationService`、PacketEvents 相机、`XrConfig` 编排读取与 RedisBus；这些由阶段三拆分后的职责边界和阶段四实机日志继续覆盖，不虚报为已覆盖。

## 3. 阶段三拆分结果

重构提交 `5dcc94e` 在测试保护下拆分两个超大类，业务逻辑、命令与权限不变，单类均 ≤ 800 行：

- `RtpAnimationService` 1655 → 798 行；计算机辅助职责拆到 `AnimationPolicyEvaluator`、`AnimationCameraController`、`AnimationWatchdog`、`AnimationStateRecovery`，并提取 `AnimationSession`、`AnimationColumns`、`AnimationPhase`、`AnimationAbortMode`。
- `XrConfig` 882 → 329 行；网络与传送配置加载拆到 `NetworkSettingsLoader`、`TeleportSettingsLoader`，配置快照语义不变；新增 `ConfigSnapshotTest` 守护。
- 其余大文件：`SpotPoolManager` 794 行、`RandomEngine` 543 行、`RtpModule` 462 行。

## 4. 阶段四实机证据（Paper 26.4 与 Folia 26.3）

原始日志已脱敏归档到 `verification/logs/`：绝对路径替换为 `<server264>`/`<folia>`/`<home>`，回环地址替换为 `<loopback>`，玩家 UUID 替换为 `<uuid>`，客户端端口替换为 `<port>`；未包含密码、令牌或外部网络地址。测试账号名保留以便对照。归档时间 2026-12-16（UTC+8），被测 jar 为代码提交 `60d9b15` 的 JDK 21 `verify` 产物；之后 `dc69ead` 仅修复测试源码，未改动插件运行代码。

### Paper 26.4-53

环境：Paper 26.4-53-main@e19204b（Java 25 运行）、插件 XrWarp 2.2.0、CMI 9.8.12.2、CMILib 1.6.1.5、LuckPerms 5.5.71、Vault 1.7.3-b131、PacketEvents 2.15.1、H2 文件库。测试配置为仓库默认 `config.yml` 加上 `cross-server.enabled: true`、`cross-server.allowed-servers: [server-2]`。证据：`verification/logs/paper26.4-server.log`、`paper26.4-client-chat.log`、`paper26.4-rcon-send.txt`、`paper26.4-alias-excerpt.log`。

- 启动：`Done (31.771s)!`；XrWarp 加载启用、H2 连接成功（载入 2 条首次进服记录）、跨服启用、预检点池启用；本插件无异常堆栈。日志中 PacketEvents 的 GitHub 版本检查 403 与 CMI 出生配置提示属于其他组件。
- 首登新账号 `Stage4PaperFinal`：`23:49:24` 登录行直接落在 `([minecraft:overworld]3874.5, 63.0, -3135.5)`（距中心约 4985 格），客户端聊天 `23:49:25` 收到 `[XrWarp] 你已在新世界安家，这里就是你的出生点。`
- `/xrwarp rtp`：`23:49:48` 发出，`23:50:07` 客户端聊天收到 `[XrWarp] 已随机传送到 world（1005, 6217）`；随后 `data get entity Stage4PaperFinal Pos` 为 `[1004.5d, 67.0d, 6216.5d]`，与聊天坐标一致（该 RCON 查询输出未单独归档，但可由重进登录行相互印证）。
- 退服重进：`23:50:29` 断开，`23:50:49` 重进登录行为 `([minecraft:overworld]1004.5, 67.0, 6216.5)`，与 RTP 落点一致，且未再次收到首次进服欢迎语。
- 跨服 send：RCON `xrwarp send Stage4PaperFinal server-2` 后服务端日志 `23:51:06` 出现 `[XrWarp] 已把 Stage4PaperFinal 提交传送到 server-2`；`forbidden` 返回 `目标服不在 cross-server.allowed-servers 中`；`server-1` 返回 `目标服不能是本服`（见 `paper26.4-rcon-send.txt`）。
- 别名 `/xw rtp`：较早同环境测试轮次（仅缺少后续 Folia ticket 修复，Paper 路径相同）`23:22:39` 执行 `/xw rtp`，`23:22:55` 客户端收到 `[XrWarp] 已随机传送到 world（-2444, 162）`；摘录见 `paper26.4-alias-excerpt.log`。

### Folia 26.3-8

环境：Folia 26.3-8-ver/26.3.x@7337820（Java 25 运行）、插件 XrWarp 2.2.0、H2 文件库；测试世界为 superflat，因此测试配置临时调整 `search.min-y: -64`、`join.min-y: -64`，并启用 `cross-server.enabled: true`、`cross-server.allowed-servers: [server-2]`；在点池验证后用 `xrwarpadmin reload` 临时设 `pool.enabled: false` 测实时搜索回退。证据：`verification/logs/folia26.3-server.log`、`folia26.3-client-chat.log`、`folia26.3-rcon-send.txt`。

- 启动：`Done (12.828s)!`；XrWarp 启用、H2 连接成功（首次进服记录 0 条）、跨服启用、点池启用 `[world, join]`，无 XrWarp 异常。
- 新账号首登 `Stage4Folia2`：`23:44:39` 登录行直接落在 `([minecraft:overworld]-206.5, -60.0, -6397.5)`（距中心约 6400 格，位于配置的 1000~7000 环形区间）。
- `/xrwarp rtp`（点池路径）：`23:45:07` 发出；`23:45:24` 断开，`23:45:41` 重进登录行为 `([minecraft:overworld]-3664.5, -60.0, -1472.5)`，即 RTP 安全落点（该轮客户端聊天日志在第二次启动时被覆盖，落点以服务端重进登录行为准）。
- 跨服 send：服务端日志 `23:45:52` 出现 `[XrWarp] 已把 Stage4Folia2 提交传送到 server-2`；`forbidden` 与 `server-1` 两条拒绝消息同 Paper（见 `folia26.3-rcon-send.txt`）。
- 点池关闭 + reload 后实时搜索回退：`23:46:21` `/xrwarp rtp`；客户端聊天日志 `23:46:22` 依次收到 `正在寻找安全落点，请稍候…`、`已找到安全落点，正在传送…`、`已随机传送到 world（-2362, 692）`。
- 说明：Folia 实机过程中发现并修复了候选区块在异步加载完成到区域线程检查之间被卸载的竞态（提交 `60d9b15`，`ChunkTicketLease` 在检查/传送完成前持有 Folia 插件区块票据）；修复后同一环境点池不再大量报地形失败，且实时搜索回退路径也复用同一租约。

### 已知实机限制（不是本插件逻辑缺陷）

- Folia 测试机上由旧版 2.1.0 生成的 `plugins/XrWarp/data` 使用旧 shade 重定位后的 H2 类名，当前按硬约束“H2 不重定位”的 jar 打开会报 H2 错误 90030 / ClassNotFound；该旧数据目录已另行备份，本轮 Folia 验证改用全新 data 目录。旧 2.1.0 H2 数据升级到 2.2 需要先导出或使用兼容旧重定位的版本，不能直接覆盖 jar 后沿用旧 data。
- Paper 26.4 测试日志中 PacketEvents 2.15.1 在启动时访问 GitHub API 获取最新版本返回 403，属外部网络限流/访问限制，不影响插件本身加载与包相机可用性。
- Folia 的 `search.min-y`/`join.min-y` 临时改为 `-64` 仅用于 superflat 测试世界；仓库默认配置未改动。

## 5. 现有 Paper 21 实机截图归档

以下截图来自上一版交付，已复制归档到 `verification/paper21/`，作为既有实机证据引用（不是本轮 JDK 17/21 单测产物）：

- `verification/paper21/paper21-firstjoin.png`：Paper 21 首次进服落点。
- `verification/paper21/paper21-rejoin.png`：退服重进位置保持。
- `verification/paper21/paper21-rtp.png`：`/xrwarp rtp` 传送落点。
- `verification/paper21/paper21-cross-ok.png`：跨服 send 成功后提交代理。
- `verification/paper21/paper21-cross-denied.png`：非白名单/拒绝路径。

## 6. 尚未验证 / 证据缺口

- **BungeeCord/Velocity 真实代理闭环**：仓库内没有代理端到端日志；已验证的是本地插件消息提交、Redis 协议请求/结果/拒绝/超时路径（单测）以及 Paper 21 / Paper 26.4 / Folia 26.3 的本服提交与拒绝路径。
- **真实 MySQL/MariaDB 服务端、真实 Lands/Towny/WorldGuard 等领地插件**：未留存实机日志；SQL 方言和过滤逻辑由单元测试覆盖。
