# XrWarp 2.3.2

XrWarp 是面向 Paper / Folia 的进服落点与随机传送插件：首次进服把玩家直接安置到安全落点；`/xrwarp rtp` 在维度、领地与安全规则约束下异步寻点并传送；`/xrwarp send` 通过代理插件消息与 Redis 协调跨服传送。项目以 GNU GPLv3 发布，发布 JAR 内嵌完整第三方声明与许可证正文。

2.3.2 在 2.3.1 整改基础上补齐现代领地插件 API 兼容（RedProtect 8.x、Residence 6.x 无 WorldEdit/WorldGuard 软依赖时的 `LinkageError`）与全部未验证边界：GriefPrevention 16.18.8、Residence 6.0.4.2、RedProtect 8.1.4 均在真实 Paper 26.4 + 客户端完成“provider 可用、领地内拒绝、移除后放行”；Velocity 4.4.1 + 三个 Paper 26.4 后端 + MySQL 8.4.7 + Redis 7.2.5 + 26.4 客户端代理三节点端到端跑通；默认测试增至 121 项（54 个测试类）。CI/Release 加固工作流已通过已登录 GitHub 网页会话落地到远程 main（提交 `05e289e`、`d665f37`，与 `verification/workflows/` 逐字节一致）：CI 只读并在 JDK 17/21 实际执行 `mvn -B -Psecurity verify`（SpotBugs、OSV、许可证），Release `publish` 依赖独立 `gate` 且写权限仅限 `publish`；加固 CI run `50203440732` 两个 job 均 success，详见 `verification/logs/github-actions-workflows-hardening-2.3.2.txt`。完整证据见 [VERIFICATION.md](VERIFICATION.md)，逐项验收与变更清单见 [REMEDIATION_REPORT.md](REMEDIATION_REPORT.md)，版本说明见 [CHANGELOG.md](CHANGELOG.md)。

2026-12-18 第三轮针对独立评审 97.0/100 关闭 P1-01：`EconomyBridge` 新增 `WithdrawOutcome`（SUCCESS / REJECTED / UNKNOWN），`TeleportService` 在 Vault 扣费抛异常或响应不可读时不再写终态 `FAILED`，而是保留 `BEGIN` 未决记录，由启动/重试恢复按扣费前余额核对（余额未变 → FAILED；已扣款 → 补 PAID 后退款；无法确认 → 保留重试）。新增 `PaidRtpWithdrawUnknownTest` 4 项回归（基线 3 项稳定失败），默认测试 **133 项 / 57 个测试类**；JDK17/JDK21 clean verify、空/自定义仓库 verify、`-Psecurity verify`、Paper 26.4/Folia 26.3 矩阵与代理三节点均通过，证据见 `VERIFICATION.md` 第 0.0.0 节。最终 JAR 5,606,596 字节 SHA-256 `927c07df315f64e1681d82f4d0a008ee2f50c4faf582a2c824ec07876778c220`。本轮已把 `v2.3.2` annotated tag（对象 `21007ebc…f96e`）迁移到修复提交 `fdf67fe` 并重发 GitHub Release id `487838044`（run `50291644380`，JDK17/21 gate + publish success）；Release 资产 JAR 5,606,596 字节 SHA-256 `927c07df…c220` 与本地逐字节一致、source zip 6,598,636 字节 SHA-256 `390fce60…5ea2`，下载后 `sha256sum -c` 两项 OK（证据 `verification/logs/github-actions-release-2.3.2-p1-01.txt`）。

2026-12-18 第二轮针对独立评审 92.0/100 完成 P2/P3 收尾整改：P2-01 关服 IO 排空（非 daemon 线程 + 可观测 drain future + 关闭钩子）、P2-02 依赖锁改用 Maven 实际本地仓库并按 JDK/Paper 变体分组、P2-03 收费 RTP 持久化 WAL 与崩溃恢复、P3-01 `reloadAll()`/`AnimationRecovery.begin()` 兼容入口弃用并转异步守卫。新增 3 个测试类 8 项回归测试，默认测试 **129 项 / 56 个测试类**；JDK17/JDK21 clean verify、全新自定义仓库 verify、`-Psecurity verify`、Paper 26.4/Folia 26.3 矩阵与代理三节点均通过，证据见 `VERIFICATION.md` 第 0.0 节。该轮最终 JDK21 JAR（5,604,986 字节）SHA-256 `03717f1c788aa0bc78098da8261b3c5df4c28d3d08d63ddf4230955416fa6ff9`；本轮已将既有 `v2.3.2` tag 与 GitHub Release 同步迁移到第二轮整改提交并重新发布（发布提交 `6c69187`，作者 `X_Rui <3368488233@qq.com>`；tag 对象 `45ae1944…a942`，Release id `487730024`，run `50276386466`），Release 资产 JAR/source zip/SHA256SUMS 下载后 `sha256sum -c` 全部 OK，JAR 与本地最终 JAR 哈希完全一致（详见 `VERIFICATION.md` 第 0.0.2 节与 `verification/logs/github-actions-release-2.3.2-p2p3.txt`）。

## 构建

要求：Maven 3.9+；JDK 17 或 JDK 21。默认产出 `target/XrWarp-2.3.2.jar`（Java 17 字节码，约 5.6 MB）。

```bash
# 默认完整构建（133 项测试、10 组 JaCoCo 门槛、许可证校验）
mvn -B clean verify

# JDK 21 交叉验证（--release 17，-Xlint:all -Werror）
JAVA_HOME=/path/to/jdk21 mvn -B clean verify

# 仅打包（仍执行许可证校验）
mvn -B -Dmaven.test.skip=true package

# 预置离线仓库后离线构建
mvn -o -B clean verify

# 安全门禁：SpotBugs 失败关闭 + OSV 运行时依赖漏洞扫描 + 许可证校验
mvn -B -Psecurity clean verify
```

可复现构建：`pom.xml` 固定 `<project.build.outputTimestamp>2026-12-17T00:00:00Z</project.build.outputTimestamp>`。同一 JDK 与独立干净源码/本地仓库下构建的 JAR 字节级一致；2.3.2 首轮发布实测：JDK17 JAR `7d318b4f…0263`（5,590,933 字节）、JDK21 Release 资产 `6271ee30…f03`（5,586,629 字节）；2026-12-18 P2/P3 第二轮整改后 JAR 为 `03717f1c788aa0bc78098da8261b3c5df4c28d3d08d63ddf4230955416fa6ff9`（5,604,986 字节）；第三轮 P1-01 整改后最终 JAR 为 `927c07df315f64e1681d82f4d0a008ee2f50c4faf582a2c824ec07876778c220`（5,606,596 字节，Java 17 字节码），通过 133 项测试、安全门禁、Paper/Folia 矩阵与代理三节点。

依赖锁定：`verification/dependency-lock.properties` 记录编译/测试依赖坐标与 SHA-256（共 68 个 dep 条目）及 `variant.<paperVersion>` 变体分组（`1.20.4-R0.1-pinned176` 58 项、`1.20.6-R0.1-pinned127` 60 项）；surefire 将 Maven 实际 `settings.localRepository` 注入 `xrwarp.localRepo`，`DependencyLockTest` 按当前 JDK/Paper 变体校验真实本地仓库 JAR 哈希，不再硬编码 `~/.m2`。任何依赖变更必须显式运行 `bash verification/update-dependency-lock.sh` 并提交锁文件 diff。Paper API 使用本地固定别名 `1.20.4-R0.1-pinned176` / `1.20.6-R0.1-pinned127`，映射到上游 timestamped 快照并记录 JAR/POM 哈希；`pom.xml` 与依赖树中不存在 `SNAPSHOT`。本地预置仓库位于 `third_party/maven-repo`。

## 安装

1. 将 `target/XrWarp-2.3.2.jar` 放入服务端 `plugins/`，启动一次生成 `plugins/XrWarp/config.yml`。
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

控制台/RCON 保留管理语义：控制台和远程控制台无需权限节点即可执行 `/xrwarpadmin` 与 `/xrwarp send`。普通 OP 不再默认拥有管理与跨服权限。示例（LuckPerms 语法）：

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

## 跨服传送与 Redis 安全

启用条件：`cross-server.enabled: true`，且目标服在 `allowed-servers` 中（空列表表示仅校验目标服名格式）。各节点必须使用唯一 `server-id`、一致的 Redis 频道与共享密钥。

- **结果协议**：请求方 A 发布 `REQ`；只有真正持有玩家的服 B 才向代理发送一次 `Connect` 并发布正向结果；目标服 C 本地没有该玩家时**不发布失败回包**，不抢先结算；重复/非持有者结果不会提前结算；无人持有只在超时后失败一次。审计记录最终真实结果（成功为 `SUCCESS`）；跨节点审计写入采用可移植的原子条件更新，状态只允许前进（`REQUESTED → SENT → SUCCESS/FAILED/TIMEOUT`），迟到的 `SENT` 不会把 `SUCCESS` 降级，并保留/回填玩家 UUID。
- **Redis 订阅连接**：订阅 socket 不设置读超时（连接超时仍由 `timeout-ms` 控制），避免空闲超过读取超时后周期性断线重连造成跨服消息丢失窗口；关闭通过关闭 socket 非阻塞唤醒。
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
  request-timeout-ms: 5000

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
- 领地接入：Lands、Towny、WorldGuard、GriefPrevention、Residence、RedProtect 通过反射接入；没有可用 provider 且 `claims.require-provider: true` 时随机传送与首次进服均拒绝随机。2.3.1 已在真实 Paper 26.4 上实测 Lands 9.3.0、Towny 0.103.2.0、WorldGuard 7.0.22（日志 `{lands,towny,worldguard}-final-2.3.1-*`）；2.3.2 补齐剩余三种：GriefPrevention 16.18.8（`领地=6` 拒绝，`/abandonallclaims confirm` 后成功）、Residence 6.0.4.2（无 WorldEdit/WorldGuard，`领地=2` 拒绝，`/res remove` 后成功）、RedProtect 8.1.4（`领地=2` 拒绝，`/rp delete` 后成功），日志 `{griefprevention,residence,redprotect}-final-2.3.2-*`，均无查询异常。
- 代理：BungeeCord/Velocity 兼容的插件消息路径已通过单测与真实代理端到端验证。2.3.2 最终 JAR 在 Velocity 4.4.1（Java 25）+ 三个 Paper 26.4 后端 a/b/c + MySQL 8.4.7 + Redis 7.2.5 + Minecraft 26.4 真实客户端上跑通：玩家登录 b，a 控制台 `xrwarp send <玩家> c`，b 离开、c 加入，MySQL `xrwarp_transfers` 终态 `SUCCESS` 且保留玩家 UUID `1d95c852-ac25-3d34-aad3-6c6a9114b39f`（日志 `proxy-e2e-264-2.3.2-*`，脚本 `verification/run-proxy-e2e.sh`）。2.3.1 历史记录保留 Velocity 4.3.1 + Folia 26.3 + 26.3 客户端（`proxy-e2e-2.3.1-*`）；Velocity 4.3.1 协议最高支持 26.3，26.4 需使用 Velocity 4.4.1。
- 构建环境：已验证 JDK 17.0.21+9（Eclipse Adoptium）、JDK 21.0.13+2、Maven 3.9.16、Linux x86_64；2.3.2 首轮本地 JDK17/JDK21 clean verify（121 tests）、JDK17 security profile、离线与可复现构建通过；2026-12-18 第二轮 129 tests 与第三轮 133 tests 的 JDK17/JDK21 clean verify、全新自定义仓库 verify、JDK17/JDK21 security profile、Paper/Folia 矩阵与真实代理三节点全部通过（日志 `verify-2.3.2-p2p3-*`、`verify-2.3.2-p1-01-*`、`server-matrix-20261218-124630-*`、`server-matrix-20261218-195429-*`、`proxy-e2e-2.3.2-p2p3-*`、`proxy-e2e-2.3.2-p1-01-*`）。2.3.1 发布记录：tag `v2.3.1` 指向 `7b016d0`，GitHub Actions CI run 50110745485 与 Release run 50110763627 / Release id 486741870 成功（记录见 `verification/logs/github-actions-release-20261218.txt`）；2.3.2 Release 记录见 `VERIFICATION.md` 第 0 节与 `REMEDIATION_REPORT.md`。

## 许可证与第三方声明

XrWarp 以 **GNU General Public License v3.0** 发布，完整正文见根目录 `LICENSE`、`src/main/resources/LICENSE`，发布 JAR 内路径 `LICENSE`。

- 发布 JAR 同时包含 `THIRD_PARTY_NOTICES.txt` 以及 `licenses/` 下每个 shade 依赖的完整许可证/版权文件（HikariCP、H2、MySQL Connector/J、MariaDB Java Client，以及历史审计所需的 MySQL FOSS Exception 说明）。
- 仅实际进入发布 JAR 的 4 个运行时依赖被 shade 并重定位到 `com.xrwarp.libs.*`；旧版曾打包的 Gson、protobuf-java、org.json、Jedis、commons-pool2 已移除或通过排除规则排除，其中 Gson 仅保留为 Paper API 编译/测试依赖，不进入发布 JAR。
- `verification/verify-license.sh` 在每次 `verify/package` 阶段校验 JAR 根 `LICENSE` 为 GPLv3 正文、三处 GPLv3 正文一致、第三方声明与许可文件齐全且不含被排除依赖；`LicenseNoticeTest` 同步校验 shade 依赖声明，缺失任一项都会使构建失败。
- 兼容性复核结论（工程复核，非法律意见）：MySQL Connector/J 采用 GPLv3 + Universal FOSS Exception，可在 GPLv3 项目中分发；MariaDB Java Client 为 LGPL-2.1，未修改分发并附完整声明；H2 为 MPL-2.0/EPL-1.0 双许可；HikariCP 为 Apache-2.0；均与本项目 GPLv3 分发兼容。若需商用合规最终确认，请由法务复核 `THIRD_PARTY_NOTICES.txt`。

## 验证与证据

完整命令、输出摘要与环境指纹见 [VERIFICATION.md](VERIFICATION.md)；以下为常用入口：

```bash
# 8 个新增/重点回归测试
mvn -B -Dtest=MainThreadStorageAffinityTest,MainThreadIoAffinityTest,FoliaRegionOwnershipTest,MultiServerFirstJoinStoreTest,CrossServerThreeNodeTest,RedisAuthHardeningTest,RtpFinalAuthorizationTest,FirstJoinStoreMemoryTest test

# 真实 Paper 26.4 / Folia 26.3 矩阵（需预先准备测试服与真实客户端）
XRS_MATRIX='Paper-26.4|/path/Paper-26.4|26.4;Folia-26.3|/path/Folia-26.3|26.3' \
  bash verification/run-server-matrix.sh

# 三节点受控 Redis + 真实 Redis 冒烟
bash verification/run-cross-server-matrix.sh

# 许可证与安全门禁
bash verification/verify-license.sh target/XrWarp-2.3.2.jar
mvn -B -Psecurity verify
```

实时证据归档在 `verification/logs/`，其中 `baseline-pre-remediation/` 保存整改前 2.3.1 的 MySQL 8.4.7、Lands/Towny/WorldGuard 与长时压测历史日志，仅供兼容性背景参考；2.3.2 首轮验收证据以 `VERIFICATION.md` 第 0 节为准；2026-12-18 P2/P3 第二轮验收证据（`verify-2.3.2-p2p3-*`、`verify-2.3.2-p2p3-customrepo-jdk17.log`、`targeted-tests-20261218-p2p3.log`、`baseline-p2p3-*`、`server-matrix-20261218-124630-*`、`proxy-e2e-2.3.2-p2p3-*`、`permission-defaults-2.3.2-p2p3.log`）以 `VERIFICATION.md` 第 0.0 节与 `REMEDIATION_REPORT.md` 第 0.0 节为准；`*-final-2.3.1-*` 等为 2.3.1 已发布历史证据。

## 目录结构

- `src/main/java/com/xrwarp/`：命令、模块编排、随机/点池、存储、网络、动画、领地 provider、调度适配。
- `src/main/resources/`：`config.yml`、`plugin.yml`、`LICENSE`、`THIRD_PARTY_NOTICES.txt`、`licenses/`。
- `src/test/java/`：57 个测试类 / 133 项测试，覆盖线程/存储亲和、Folia 所有权、多服首登、跨服三节点、Redis 安全、最终授权、内存上界、许可证与依赖锁、现代领地插件 API 兼容、关服排空、收费 RTP 崩溃恢复、扣费异常未知状态与同步兼容入口守卫。
- `verification/`：许可证校验、安全扫描脚本、依赖锁更新、Paper/Folia 矩阵脚本、跨服矩阵脚本、真实代理三节点脚本 `run-proxy-e2e.sh`、测试权限桥 `matrix-test-plugin/`、日志归档。
- `third_party/maven-repo/`：固定 Paper API 与构建所需离线依赖仓库。
