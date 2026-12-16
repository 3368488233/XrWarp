# 验证记录

本文件只记录仓库内能找到证据、且可以按给出命令复验的结论。没有留存证据的项目明确标为“尚未验证”，不把口头结论或本地临时环境当成验证结果。

## 1. 本地构建与测试

环境：Linux，Maven 3.9.16，离线本地仓库；JDK 17 使用 `1.20.4-R0.1-SNAPSHOT` 编译 API（Java 17 类文件），JDK 21 使用默认 `1.20.6-R0.1-SNAPSHOT` 编译 API；两者均输出 Java 17 字节码并把所有测试跑在对应 JDK 上。

| 命令 | 结果 |
| --- | --- |
| `JAVA_HOME=<jdk17> mvn -o -B verify` | 40 个 JUnit 5 测试全部通过；4 个 JaCoCo 门槛全部通过；`BUILD SUCCESS` |
| `JAVA_HOME=<jdk21> mvn -o -B verify` | 40 个 JUnit 5 测试全部通过；4 个 JaCoCo 门槛全部通过；`BUILD SUCCESS` |
| `mvn -o -B verify -Djacoco.line.minimum=0.99` | 在 `check-random-math` 触发 `Coverage checks have not been met` 并失败，证明覆盖率阈值在 `verify` 阶段真实生效 |

测试由原 `tools/` 下 15 个 `main` 方法断言程序迁移为 `src/test/java` 的 15 个 JUnit 5 测试，原有断言和辅助 `check` 语义保留；另新增 25 个测试用例（共 20 个测试类、40 个测试方法）：

- `CrossServerServiceProtocolTest`（8）：伪造密钥、过期/未来时间戳、非白名单 target、串线/不匹配 RES、160 笔 pending 并发重复结算、协议信封与 secret 校验、send 参数/权限/冷却/生命周期、非法启动配置。
- `CrossServerBukkitPathTest`（4）：假 Bukkit Server 门面下的启用/重载/停用注册生命周期、本地玩家提交成功与全部失败结算、远程结果回报、自目标请求、超时与限流/去重表裁剪。
- `SpotPoolConcurrencyTest`（3）：并发取点唯一交付、并发 offer/acquire 唤醒、shutdown 收尾。
- `BadSpotLedgerTtlTest`（2）：TTL 过期清理、清理节流、`ttl<=0`、脏标记持久化、8 线程并发 mark/isBad 与落盘重读。
- `InMemoryStorageTest`（4）：H2 内存库真实驱动下 `FirstJoinStore` / `TransferRepository`、旧 TSV 迁移不覆盖已有 UUID、非法 `mem:` 名称与 null 设置。
- `SafetyGateBoundaryTest`（4）：世界边界为 0/NaN/越界、负 min-y、headroom=0/负数、区块未加载、WorldGuard allow/block 列表边界。

## 2. JaCoCo 覆盖率门槛与实测

`pom.xml` 在 `verify` 阶段配置 4 个 JaCoCo `check` 执行，`jacoco.line.minimum` 默认 `0.60`（可通过 `-Djacoco.line.minimum=` 覆盖以验证门禁）。统计范围是各领域可在单测内执行的核心/数学层，不把依赖 Bukkit/Redis 的编排层或网络 I/O 包装类混入分母：

| 门槛执行 ID | 统计类 | 行覆盖 | 结果 |
| --- | --- | --- | --- |
| `check-random-math` | `RegionSpec*`、`BiomeRules`、`SpotPool*`、`PoolSpot`、`BadSpotLedger`、`SafetyGate` | 412 / 502 = 82.1% | 通过 ≥60% |
| `check-store` | `com.xrwarp.store.*` | 258 / 338 = 76.3% | 通过 ≥60% |
| `check-network-protocol` | `CrossServerService`（含内部类） | 293 / 343 = 85.4% | 通过 ≥60% |
| `check-animation-math` | `AnimationMath`、`AnimationRecoveryStore*`、`camera.CameraPlanner*` | 123 / 134 = 91.8% | 通过 ≥60% |

报告生成于 `target/site/jacoco/`（`verify` 阶段自动生成，不纳入仓库）。整包行覆盖当前约 27%，低覆盖部分主要是依赖服务端生命周期的 `RtpAnimationService`、PacketEvents 相机、`XrConfig` 编排读取与 RedisBus；这些由阶段三拆分测试和阶段四实机日志继续覆盖，不虚报为已覆盖。

## 3. 现有 Paper 21 实机截图归档

以下截图来自上一版交付，已复制归档到 `verification/paper21/`，作为既有实机证据引用（不是本轮 JDK 17/21 单测产物）：

- `verification/paper21/paper21-firstjoin.png`：Paper 21 首次进服落点。
- `verification/paper21/paper21-rejoin.png`：退服重进位置保持。
- `verification/paper21/paper21-rtp.png`：`/xrwarp rtp` 传送落点。
- `verification/paper21/paper21-cross-ok.png`：跨服 send 成功后提交代理。
- `verification/paper21/paper21-cross-denied.png`：非白名单/拒绝路径。

## 4. 尚未验证 / 证据缺口

- **Paper 26.4 与 Folia 26.3 的启动、首登、`/xw rtp`、退服重进、跨服 send 成功/拒绝的完整日志尚未归档**：仓库内目前没有 `verification/logs/` 下的脱敏日志；阶段四补齐后本节会替换为实际日志引用。当前 README 的兼容矩阵对 26.4/Folia 只标注为“代码兼容范围”，不声称已有本轮实机日志。
- **BungeeCord/Velocity 真实代理闭环**：仓库内没有代理端到端录像/日志；已验证的是本地插件消息提交、Redis 协议请求/结果/拒绝/超时路径（单测）以及 Paper 21 截图。
- **GitHub Actions**：`.github/workflows/ci.yml` 与 `release.yml` 已加入仓库；CI 实际运行记录见后续更新。
