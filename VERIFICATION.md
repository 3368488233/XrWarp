# 验证记录

本文件只记录仓库内能找到证据、且可以按给出命令复验的结论。没有留存证据的项目明确标为“尚未验证”，不把口头结论或本地临时环境当成验证结果。

## 1. 本地构建与测试

环境：Linux，Maven 3.9.16，离线本地仓库；JDK 17 使用 `1.20.4-R0.1-SNAPSHOT` 编译 API（Java 17 类文件），JDK 21 使用默认 `1.20.6-R0.1-SNAPSHOT` 编译 API；两者均输出 Java 17 字节码并把所有测试跑在对应 JDK 上。CI 配置（JDK 17/21 矩阵）位于 `.github/workflows/ci.yml`，在 `ubuntu-latest` 上用 Maven Central 与 PaperMC 仓库执行同一 `mvn -B verify`。

2.3.1 本地复验（2026-12-17，完整输出归档于 `verification/logs/verify-2.3.1-jdk17.log`、`verify-2.3.1-jdk21.log`）：两个 JDK 均执行 `mvn -o -B clean verify`，结果均为 27 个测试类、60 个 JUnit 5 测试全部通过，4 个 JaCoCo 门槛全部通过，`BUILD SUCCESS`。

| 命令 | 结果 |
| --- | --- |
| `JAVA_HOME=<jdk17> mvn -o -B clean verify` | 27 个测试类、60 个 JUnit 5 测试全部通过；4 个 JaCoCo 门槛全部通过；`BUILD SUCCESS`（`verify-2.3.1-jdk17.log`） |
| `JAVA_HOME=<jdk21> mvn -o -B clean verify` | 27 个测试类、60 个 JUnit 5 测试全部通过；4 个 JaCoCo 门槛全部通过；`BUILD SUCCESS`（`verify-2.3.1-jdk21.log`） |
| `mvn -o -B verify -Djacoco.line.minimum=0.99` | 在 `check-random-math` 触发 `Coverage checks have not been met` 并失败，证明覆盖率阈值在 `verify` 阶段真实生效（2.3.0 阶段验证结论，门槛配置未变） |

交付的 `XrWarp-2.3.1.jar`（`target/XrWarp-2.3.1.jar`，6.6 MB）SHA-256 为：

```text
f44d260a66ac1688a504050e84cbc61963e25a9629a370368fc648fe7847d8f6
```

该文件就是第 4 节 Paper 26.4 与 Folia 26.3 实机日志使用的同一二进制。最终 JDK 17/21 重新 `clean verify` 产出的 jar 与交付 jar 的全部 3306 个 zip 条目内容逐一 SHA-256 相同，仅 zip 时间戳不同（重建文件 SHA-256 为 `9a53181a648f8019fd912752bb1405e099e711305cfcc131d954107eda194169`），因此交付目录保留实机测试过的 `f44d…` 二进制。

2.3.1 的 GitHub Actions CI 记录：运行 `49975366191`（提交 `3598744`，<https://github.com/3368488233/XrWarp/actions/runs/49975366191>）中 `Verify (JDK 17)`（42s）与 `Verify (JDK 21)`（1m0s）均 success；该提交包含全部 2.3.x 源码、测试、文档与实机日志，后续仅更新本记录的 CI 编号，不改变构建内容。2.2.0 历史 CI 记录：运行 `49841574815`（提交 `dc69ead`，<https://github.com/3368488233/XrWarp/actions/runs/49841574815>）中 `Verify (JDK 17)` 与 `Verify (JDK 21)` 均 success。

## 2. JaCoCo 覆盖率门槛与实测

`pom.xml` 在 `verify` 阶段配置 4 个 JaCoCo `check` 执行，`jacoco.line.minimum` 默认 `0.60`（可通过 `-Djacoco.line.minimum=` 覆盖以验证门禁）。统计范围是各领域可在单测内执行的核心/数学层，不把依赖 Bukkit/Redis 的编排层或网络 I/O 包装类混入分母：

| 门槛执行 ID | 统计类 | 行覆盖 | 结果 |
| --- | --- | --- | --- |
| `check-random-math` | `RegionSpec*`、`BiomeRules`、`SpotPool*`、`PoolSpot`、`BadSpotLedger`、`SafetyGate`、`ColumnSampler`、`SearchDiagnostics*`、`ChunkLoadLimiter`、`PoolHealthTracker*` | 692 / 787 = 87.9% | 通过 ≥60% |
| `check-store` | `com.xrwarp.store.*` | 258 / 338 = 76.3% | 通过 ≥60% |
| `check-network-protocol` | `CrossServerService`（含内部类） | 292 / 343 = 85.1% | 通过 ≥60% |
| `check-animation-math` | `AnimationMath`、`AnimationRecoveryStore*`、`camera.CameraPlanner*` | 118 / 129 = 91.5% | 通过 ≥60% |

报告生成于 `target/site/jacoco/`（`verify` 阶段自动生成，不纳入仓库）。整包行覆盖约 30.7%，低覆盖部分主要是依赖服务端生命周期的 `RtpAnimationService`、PacketEvents 相机、`XrConfig` 编排读取与 RedisBus；这些由阶段三拆分后的职责边界和阶段四实机日志继续覆盖，不虚报为已覆盖。

## 3. 阶段三拆分结果

重构提交 `5dcc94e` 在测试保护下拆分两个超大类，业务逻辑、命令与权限不变，单类均 ≤ 800 行：

- `RtpAnimationService` 1655 → 798 行；计算机辅助职责拆到 `AnimationPolicyEvaluator`、`AnimationCameraController`、`AnimationWatchdog`、`AnimationStateRecovery`，并提取 `AnimationSession`、`AnimationColumns`、`AnimationPhase`、`AnimationAbortMode`。
- `XrConfig` 882 → 329 行；网络与传送配置加载拆到 `NetworkSettingsLoader`、`TeleportSettingsLoader`，配置快照语义不变；新增 `ConfigSnapshotTest` 守护。
- 其余大文件：`SpotPoolManager` 800 行、`RandomEngine` 716 行、`RtpModule` 484 行；2.3.0 为把点池单次尝试与区块加载回调从管理器拆出，新增 `PoolAttempt`（77 行）与 `PoolChunkLoader`（35 行），并新增 `ChunkLoadLimiter`（130 行）、`SearchDiagnostics`（117 行）、`PoolHealthTracker`（106 行）、`ColumnSampler`（39 行）。

## 4. 阶段四实机证据（XrWarp 2.3.1，Paper 26.4 与 Folia 26.3）

原始日志已脱敏归档到 `verification/logs/`：绝对路径替换为 `<server264>`/`<folia>`/`<home>`，回环地址替换为 `<loopback>` 且端口替换为 `<port>`，玩家 UUID 替换为 `<uuid>`；未包含密码、令牌或外部网络地址。测试账号名保留以便对照。归档日期 2026-12-17，日志时间均为 UTC+8。被测 jar 为第 1 节列出的 `XrWarp-2.3.1.jar`（SHA-256 `f44d260a…`）。服务端均使用 Java 25 运行，插件字节码为 Java 17。

### Paper 26.4-53

环境：Paper 26.4-53-main@e19204b（Java 25 运行）、插件 XrWarp 2.3.1、PacketEvents 2.15.1、H2 文件库。为排除第三方旧命令节点对 Paper 26.x 命令树的干扰，本轮使用仅加载 XrWarp + PacketEvents 的干净测试服；测试配置为仓库默认 `config.yml` 加上 `cross-server.enabled: true`、`cross-server.allowed-servers: [server-2]`，以及测试用额外区域 `nether_test`（`world_nether`）与 `end_test`（`world_the_end`），`data/` 为全新目录。证据：`verification/logs/paper26.4-2.3.1-server.log`、`paper26.4-2.3.1-client-chat.log`、`paper26.4-2.3.1-rcon-send.txt`。

- **启动**：`Done (37.686s)!`；XrWarp 加载启用、H2 连接成功（首次进服记录 0 条）、预检点池启用 `[nether_test, world, join, end_test]`、跨服启用；XrWarp 无异常堆栈。日志中 PacketEvents 15.1 的 GitHub 版本检查 403 属于其他组件的异步更新检查。
- **空闲后新账号首登（2.3.1 join 池修复验证）**：服务端 12:04:59 启动，空闲超过 2 分钟（超过 `spot-ttl-seconds: 90` 且超过需求窗口 60 秒）后，12:07:25 新账号 `R23FinalPaper` 登录直接落在 `([minecraft:overworld]3928.5, 66.0, 4109.5)`，12:07:26 客户端聊天收到 `[XrWarp] 你已在新世界安家，这里就是你的出生点。`；没有回退默认出生点。
- **Paper 26.x 命令树（2.3.1 修复验证）**：12:07:32 通过 RCON 执行 `op R23FinalPaper`；控制台未出现 `UnsupportedOperationException: Invalid argument type: string()`。随后玩家端实际执行 `/xrwarpadmin doctor`、`/xrwarpadmin rtpstats`、`/xrwarpadmin check ...`、`/xrwarp rtp`、`/xw rtp`，服务端日志均有 `issued server command` 且客户端正常收到输出。
- **管理命令**：`/xrwarpadmin doctor` 输出 `版本：2.3.1，服务端：26.4.build.53-alpha`，维度界限 `下界=5..120，末地=30..200`，区域 `nether_test：world_nether（NETHER）`、`end_test：world_the_end（THE_END）`，最后输出 `未发现配置或运行异常`；`/xrwarpadmin rtpstats` 输出累计计数与背压状态；`check world 0 64` 输出 `可落点，地面 Y=69，脚 Y=70.0`；`check world_nether 0 0 5 120` 输出 `不可落点：没有实心可站立地面`；`check world_nether -86 73 5 120` 输出 `可落点，地面 Y=31，脚 Y=32.0`；`check world_the_end 100 0 30 200` 输出 `可落点，地面 Y=58，脚 Y=59.0`。
- **主世界 `/xrwarp rtp`**：12:08:41 发出，12:09:02 客户端聊天收到 `[XrWarp] 已随机传送到 world（-1741, 3293）`；12:09:20 RCON `data get entity R23FinalPaper Pos` 返回 `[-1741.5d, 65.0d, 3292.5d]`，与聊天坐标一致。
- **冷却**：12:09:26 在冷却期内执行 `/xw rtp`，客户端收到 `[XrWarp] 冷却中，还需 6 秒`。
- **别名 `/xw rtp`**：12:09:41 执行，12:10:05 客户端收到 `[XrWarp] 已随机传送到 world（867, -1679）`；12:10:17 RCON `Pos` 返回 `[866.5d, 67.0d, -1679.5d]`。
- **退服重进**：12:10:18 左右通过 RCON `kick` 断开并重启真实客户端；12:10:45 服务端登录行为 `R23FinalPaper[/<loopback>:<port>] logged in with entity id 918 at ([minecraft:overworld]866.5, 67.0, -1679.5)`，与上一次 RTP 落点一致；客户端仅显示“加入了游戏”，未再次收到首登欢迎语。
- **下界 `/xrwarp rtp nether_test`**：12:10:57 发出；客户端先收到 `正在寻找安全落点，请稍候…`（12:11:02）与 `已找到安全落点，正在传送…`（12:11:16），随后收到 `[XrWarp] 已随机传送到 world_nether（-86, 73）`；RCON `Pos` 返回 `[-86.5d, 32.0d, 72.5d]`、`Dimension` 返回 `"minecraft:the_nether"`；12:11:39 `check world_nether -86 73 5 120` 验证脚位 Y=32.0 为可落点。下界无开阔天空，按设计走即时直传回退，无动画。
- **末地 `/xrwarp rtp end_test`**：12:11:57 发出，12:12:00 客户端收到 `[XrWarp] 已随机传送到 world_the_end（69, -8）`；RCON `Dimension` 返回 `"minecraft:the_end"`，`Pos` 查询落地时为 `[66.0295…d, 61.0d, -6.0976…d]`（聊天坐标为取整后的 69,-8；随后玩家在末地被末影人击退产生位置漂移，Health 18.33，非传送偏差）。
- **跨服 send**：RCON `xrwarp send R23FinalPaper server-2` 后服务端 12:11:42 出现 `[XrWarp] 已把 R23FinalPaper 提交传送到 server-2`；`forbidden` 返回 `目标服不在 cross-server.allowed-servers 中`；`server-1` 返回 `目标服不能是本服`（见 `paper26.4-2.3.1-rcon-send.txt`）。
- **正常停服**：12:13:11 RCON `stop`，服务端完成区块与 RegionFile I/O 收尾；全程 XrWarp 异常堆栈 0 条。

### Folia 26.3-8

环境：Folia 26.3-8-ver/26.3.x@7337820（Java 25 运行）、插件 XrWarp 2.3.1、H2 文件库；测试世界为 superflat，测试配置临时调整 `search.min-y: -64`、`join.min-y: -64`，并启用 `cross-server.enabled: true`、`cross-server.allowed-servers: [server-2]`；`data/` 为全新目录。证据：`verification/logs/folia26.3-2.3.1-server.log`、`folia26.3-2.3.1-client-chat.log`、`folia26.3-2.3.1-rcon-send.txt`。

- **启动**：`Done (15.846s)!`；XrWarp 启用、H2 连接成功（首次进服记录 0 条）、点池启用 `[world, join]`、跨服启用；XrWarp 无异常堆栈。
- **新账号首登**：账号 `R23FinalFolia` 12:15:09 登录行为 `([minecraft:overworld]4513.5, -60.0, -745.5)`，客户端收到 `[XrWarp] 你已在新世界安家，这里就是你的出生点。`（同一轮较早前还验证了另一个新账号 `FJTestR21` 首登落在 `1240.5, -60.0, 3536.5` 并收到欢迎语，见服务端日志 12:14:30 行）。
- **管理命令**：`/xrwarpadmin doctor` 输出 `版本：2.3.1，服务端：26.3.build.8-stable`、`点池：运行中`、区域 `join`/`world` 有效高度 `-64..200`、`未发现配置或运行异常`；`/xrwarpadmin rtpstats` 正常输出；`check world 0 -60` 在未加载区块处返回 `不可落点：区块未加载`；玩家当前位置 `check world -6055 -3194` 返回 `可落点，地面 Y=-61，脚 Y=-60.0`。
- **`/xrwarp rtp`**：12:15:51 发出，12:15:53 客户端收到 `[XrWarp] 已随机传送到 world（-3530, -4477）`；`rtpstats` 搜索计数为 0，说明由点池直出。
- **别名 `/xw rtp` 与退服重进**：12:16:30 执行 `/xw rtp`，12:16:31 客户端收到 `[XrWarp] 已随机传送到 world（-6055, -3194）`；随后 RCON `kick` 并重启真实客户端，12:17:26 登录行为 `R23FinalFolia[/<loopback>:<port>] logged in with entity id 161 at ([minecraft:overworld]-6055.5, -60.0, -3194.5)`，与最后落点一致且未再次出现首登欢迎语。
- **跨服 send**：RCON `xrwarp send R23FinalFolia server-2` 后服务端 12:16:45 出现 `[XrWarp] 已把 R23FinalFolia 提交传送到 server-2`；`forbidden` 返回 `目标服不在 cross-server.allowed-servers 中`；`server-1` 返回 `目标服不能是本服`（见 `folia26.3-2.3.1-rcon-send.txt`）。
- **区域线程与区块票据**：Folia 路径下实时搜索/点池补货与预检均未出现跨区域线程异常或 `Asynchronous chunk load` 类异常；`check` 在未加载区块处按 `SafetyGate` 规则返回“区块未加载”，在已加载落点返回可落点。

### 第三方插件同服诊断（非最终验收证据）

`verification/logs/paper26.4-2.3.1-thirdparty-diagnostic.log` 记录的是同一测试服上同时加载 CMI 9.8.12.2、CMILib 1.6.1.5、LuckPerms 5.5.71、Vault 1.7.3-b131、Multiverse-Core 5.9.0-pre、PacketEvents 2.15.1 时的 2.3.1 诊断轮次。该轮中玩家执行 `op` 时控制台出现 `java.lang.UnsupportedOperationException: Invalid argument type: string()`（堆栈位于 Paper `ClientboundCommandsPacket.createEntry`）。把上述第三方插件移出后，仅保留 XrWarp（以及单独保留 PacketEvents 的最终轮）执行相同 `op` 与玩家命令全部不再出现该异常，证明该异常来自第三方插件的旧 `plugin.yml` 命令节点而非 XrWarp 的现代命令节点；该日志仅作诊断说明，不作为最终功能验收证据（最终证据以第 4 节干净环境日志为准）。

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
- **与 CMI/LuckPerms/Multiverse 等第三方旧命令插件同服的 Paper 26.4 完整验收**：现有诊断日志显示这些第三方插件自身的旧命令节点会触发 `Invalid argument type: string()`；XrWarp 在干净环境（仅 XrWarp + PacketEvents）下已实测无该异常，但未在“这些第三方插件全部保留且其命令树本身正常”的组合下重新归档全流程日志。
- **Folia 真实代理/跨服落点闭环**与 Paper 相同，未安装代理；Folia 2.3.1 的测试世界为 superflat，测试配置临时把 `search.min-y`/`join.min-y` 改为 `-64`，仓库默认配置未改动。
