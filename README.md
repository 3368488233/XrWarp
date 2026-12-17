# XrWarp 2.3.1

通用首次进服落点、随机传送与跨服传送插件。

- 版本：2.3.1
- 适配：Paper 1.20.6+、Paper 26.4、Folia 26.3
- 可选：CMI、Vault、Lands、Towny、WorldGuard、GriefPrevention、Residence、RedProtect、BungeeCord/Velocity、Redis
- 构建：JDK 21，Java 17 字节码
- 默认存储：H2 嵌入式文件数据库，装完即用
- 多服共享记录：MySQL 或 MariaDB

## 兼容矩阵与验证状态

| 运行环境 | 定位 | 仓库内证据 |
| --- | --- | --- |
| Paper 1.20.6+（含 26.4） | 正式兼容范围；JDK 21 默认用 1.20.6 API 构建，产物为 Java 17 字节码 | Paper 21 截图归档 `verification/paper21/`；Paper 26.4-53 + XrWarp 2.3.1 启动/首登/管理命令/RTP/重进/跨服 send 脱敏日志见 `verification/logs/paper26.4-2.3.1-*`（详见 `VERIFICATION.md`） |
| Folia 26.3 | 正式兼容范围，保持区域线程语义与 `teleportAsync` | Folia 26.3-8 + XrWarp 2.3.1 启动/首登/管理命令/RTP/别名/重进/跨服 send 脱敏日志见 `verification/logs/folia26.3-2.3.1-*`（详见 `VERIFICATION.md`） |
| JDK 17 / JDK 21 构建 | CI 矩阵；JDK 17 自动切换 Java 17 类文件的 1.20.x 编译 API，JDK 21 使用 1.20.6 API | 2.3.1 最终本地 `mvn -o -B clean verify` 在 JDK 17 与 JDK 21 均通过（38 个测试类 / 93 项 JUnit 5 单测，10 个 JaCoCo 门槛全部通过，日志见 `verification/logs/verify-2.3.1-jdk17.log`、`verify-2.3.1-jdk21.log`）；CI 记录见 `VERIFICATION.md` |
| 真实 MySQL 8.4.7 / MariaDB 10.11.5 | 存储后端正式兼容范围，多服共享记录核心路径 | Paper 26.4-53 + 真实客户端首登与跨服 send 审计闭环，自动建表与中文写入验证，日志见 `verification/logs/mysql-2.3.1-*`、`maria-2.3.1-*`、`mysql-mariadb-2.3.1-db-query.txt` |
| Lands 9.3.0 / Towny 0.103.2.0 / WorldGuard 7.0.22 + WorldEdit 7.4.7 | 领地过滤 provider 正式兼容范围 | Paper 26.4-53 三套隔离实服闭环（领地内拒绝 / 领地外成功双向验证），并修复 WorldEdit 7 `Extent` 构造器反射兼容 Bug，日志见 `verification/logs/{lands,towny,worldguard}-2.3.1-*` |
| 长时高负载（10 分钟 / 120 采样） | 点池并发上限、全局背压与容量丢弃 | Paper 26.4-53 每 5 秒强制 `pool scan world 200`，稳态 TPS 20.0、MSPT avg <1 ms、系统失败告警 0 条，证据见 `verification/logs/load-paper26.4-2.3.1-*` |

完整证据、覆盖率实测和尚未验证项统一记录在 `VERIFICATION.md`；只以该文件引用的仓库内证据为准。

## 功能

| 功能 | 说明 |
| --- | --- |
| `join` | 玩家第一次进服时，在登录阶段直接决定初始落点，不先落地再传送 |
| `rtp` | `/xrwarp rtp [世界或区域]` 随机传送到安全落点 |
| `rtp.animation` | 第一人称电影式 RTP 过场：升空、俯瞰、降落；默认开启，只影响 `/xrwarp rtp` |
| `storage` | H2（默认）/ MySQL / MariaDB，保存首次进服记录和跨服审计 |
| `cross-server` | `/xrwarp send <玩家> <目标服>`，通过 BungeeCord/Velocity 插件消息传送 |
| `redis` | 可选；跨服请求转发、结果回传和节点心跳 |
| `integrations` | 把 RTP 的升空/下降过场接到 CMI、Multiverse（含 Portals）和其他插件的传送上；逐项开关，默认全关 |
| 维度感知安全落点 | 按 `world.getEnvironment()` 区分主世界/下界/末地：主世界找地表并跳过草花雪层；下界跳过基岩顶逐格找洞穴地面；末地拒绝虚空并按边界交集收窄高度 |
| 双黑名单与净空 | `safety.unsafe-ground-blocks`（落脚）与 `safety.unsafe-body-blocks`（身体/头部）分开判定；5×5 邻域净空，栅栏/墙不能当地面，薄雪层不堵脚 |
| 全局区块加载背压 | 全服共享在途区块加载许可；按 TPS/MSPT 三档自动收缩并发上限，搜索超时/结束立刻归还许可 |
| 点池按需补货与退避 | `demand-only` 对其他区域只在实际取点需求窗口内补货；`join` 池始终按库存补货（保留故障退避），避免空闲后的新账号首登无点可用；连续失败指数退避，坏点按同区块阈值连续失败才拉黑，成功即清除 |
| 公开传送事件 | `XrWarpPreTeleportEvent`（可取消，取消不扣费/不冷却/不传送）与 `XrWarpPostTeleportEvent`（只读副本） |
| 冷却权限修正 | `rtp.cooldown-modifiers` 按权限以 `ADD` / `MULTIPLY` / `SET` 修正冷却，按 priority 稳定排序，结果限制在 0..86400 秒 |
| 管理诊断 | `/xrwarpadmin doctor` 只读自检、`/xrwarpadmin rtpstats` 搜索统计与耗时分布、`/xrwarpadmin check <世界> <x> <z> [minY maxY]` 异步检查坐标 |

固定入口、国家专门锚点、传送门守卫、GUI 不再提供。`join.world` 和 RTP 目标可以是任意已加载世界，不局限于某个国家世界。

## 首次进服规则

1. 只对从未进服的玩家生效，只落点一次。
2. 在登录阶段异步取点并完成领地/WorldGuard 校验，玩家进入世界时就在目标点。
3. 玩家之后用床、重生锚、CMI 等正常方式更换重生点，新重生点优先，插件不再覆盖。
4. 没有更换重生点时，退服重进回到退服前位置，不回到首次落点。
5. 死亡后如果没有新的床/重生锚，默认回到首次落点；有床则回床。
6. 首次进服和 RTP 共用同一套 Lands/Towny/WorldGuard/GriefPrevention/Residence/RedProtect 过滤；任意 provider 返回 claim 就拒绝。
7. 没有安全点、存储读取失败、`claims.require-provider: true` 且 provider 为 0 时，玩家按默认出生点进入；不会延迟传送，也不会先落地再搜索。

Paper 26.4 使用 `AsyncPlayerSpawnLocationEvent`（反射注册）在配置阶段改写出生位置；旧 `PlayerSpawnLocationEvent` 只作为兼容回退。

## 安装

1. 把 `XrWarp-2.3.1.jar` 放进 `plugins/`。
2. 启动服务端，生成 `plugins/XrWarp/config.yml`。
3. 按世界高度修改 `join.min-y`、`join.max-y`、`search.min-y`、`search.max-y`。
4. `/xrwarpadmin reload`，再 `/xrwarpadmin status`。
5. 用没有进过服的新账号做首登测试，核对聊天栏提示和 F3 坐标。

默认 H2 无需安装数据库。旧 2.0 的 `first-join.tsv` 会在首次启动时自动迁移到 SQL，并改名为 `first-join.tsv.migrated` 保留备份；SQL 里已存在的 UUID 不会被旧文件覆盖。

从 2.1.0 升级时，旧 `xrwarp_anchor` H2 库（如 `plugins/XrWarp/xrwarp.mv.db`）会在启动时自动扫描：只读打开旧库、导出 `<旧库>.export.tsv` 备份、按 UUID 合并进当前存储（已有 UUID 不覆盖），成功后改名为 `.migrated` 留档；当前 H2 目标路径本身若是旧库会先改名腾位。坏库会尝试 H2 `Recover` 并输出带 `playedBefore` 的恢复指引，原文件保留不删；运行中可执行 `/xrwarpadmin migrate` 重新扫描迁移。

升级前备份整个 `plugins/XrWarp/` 目录。修改 `storage.*` 后必须重启服务端，`/xrwarpadmin reload` 不会重建连接池。

Paper 26.4 起，传统 `plugin.yml` 命令不再进入客户端命令树；插件在 26.x 会自动用 Paper 现代命令 API 重新注册 `/xrwarp`（含 `/xw`）和 `/xrwarpadmin`，Paper 的注册流程会自动替换同名旧 `BukkitCommandNode`，旧版 Paper/Spigot 仍走 `plugin.yml`。2.3.1 在仅加载 XrWarp + PacketEvents 的 Paper 26.4 上对玩家执行 `op` 后命令树同步无异常；若与 CMI/LuckPerms/Multiverse 等仍使用裸 `string()` 参数旧命令节点的插件同服时控制台出现 `Invalid argument type: string()`，那是这些第三方插件的旧命令节点序列化报错，不影响 XrWarp（诊断日志见 `verification/logs/paper26.4-2.3.1-thirdparty-diagnostic.log`）。

## 命令

```text
/xrwarp rtp [世界或区域]
/xw rtp [世界或区域]
/xrwarp send <玩家> <目标服>

/xrwarpadmin reload
/xrwarpadmin status
/xrwarpadmin providers
/xrwarpadmin pool
/xrwarpadmin network
/xrwarpadmin clear <玩家>
/xrwarpadmin doctor
/xrwarpadmin rtpstats
/xrwarpadmin check <世界> <x> <z> [minY maxY]
```

权限：

- `xrwarp.rtp`：默认 true。
- `xrwarp.crossserver`：默认 op。
- `xrwarp.admin`：默认 op。

## 最小配置

完整逐项中文注释见 `src/main/resources/config.yml`。

```yaml
storage:
  type: h2
  table-prefix: xrwarp_
  h2:
    file: data/xrwarp
    auto-server: true

cross-server:
  enabled: false
  server-id: server-1
  proxy-channel: BungeeCord
  allowed-servers: []

redis:
  enabled: false
  host: 127.0.0.1
  port: 6379
  channel: xrwarp:network
  shared-secret: ""

modules:
  join: true
  rtp: true

join:
  world: world
  center-x: 0
  center-z: 0
  min-distance: 1000
  max-distance: 7000
  min-y: 30
  max-y: 200
  prepare-timeout-ms: 5000
  set-respawn: true
  pool-size: 8

rtp:
  default-world: world
  cooldown-seconds: 30
  cost: 0
  combat-tag-seconds: 15
  animation:
    enabled: true
    same-world-only: true
    segments: 3
    segment-height: 20
    segment-duration-ms: 800
    descent-duration-ms: 2400
    top-hold-ms: 100
    far-apex-hold-ms: 1500
    apex-wait-mode: CONDITION
    preload-chunk-radius: 8
    takeoff-look-enabled: true
    takeoff-look-pitch: 62.0
    takeoff-look-ms: 700
    easing: SMOOTHSTEP
    lock-view: true
    lock-movement: true
    camera-mode: AUTO
    view-pitch: 65.0
    sound: true
    particles: false
  cooldown-modifiers:
    vip:
      permission: xrwarp.cooldown.vip
      mode: MULTIPLY
      value: 0.5
      priority: 10
  pool:
    target-size: 4
    demand-only: true
    demand-window-seconds: 60
    failure-backoff-seconds: 30
    bad-failure-threshold: 2

search:
  min-y: 30
  max-y: 200
  columns-per-chunk: 3
  max-global-chunk-loads: 24
  pressure-low-tps: 17.0
  pressure-high-mspt: 40.0

safety:
  require-solid-ground: true
  unsafe-ground-blocks: [WATER, LAVA, FIRE, SOUL_FIRE, MAGMA_BLOCK, CACTUS, COBWEB, POWDER_SNOW, BEDROCK]
  unsafe-body-blocks: [WATER, LAVA, FIRE, SOUL_FIRE, COBWEB, POWDER_SNOW, SWEET_BERRY_BUSH, CAMPFIRE, SOUL_CAMPFIRE, MAGMA_BLOCK, CACTUS]
  environment:
    nether:
      min-y: 5
      max-y: 120
    end:
      min-y: 30
      max-y: 200

claims:
  require-provider: false
```

`join.min-y` / `max-y` 必须覆盖目标世界地表。地表低于 30 的世界（超平坦、空岛、测试世界）要调低，否则所有首登候选点会失败并回到默认出生点。这是配置与世界不匹配，不是插件 bug。

`claims.require-provider: true` 时，没有可用领地 provider 会同时拒绝首次进服和 RTP；安装领地插件的生产服建议开启。

## 存储与多服

- 默认 H2 文件：`plugins/XrWarp/data/xrwarp.mv.db`；适合单服。
- 多服共享首次进服记录、跨服审计时，所有服必须连接同一个 MySQL/MariaDB 数据库，并设置不同 `cross-server.server-id`。
- 不要让多台机器各自使用本地 H2 文件；H2 的 `AUTO_SERVER` 只适合同机进程共享，不应作为多服生产方案。
- 跨服审计只做留痕，数据库慢或不可用不会阻塞传送；首次进服记录不可用时，进服模块会停用，RTP 继续运行。

## 跨服与 Redis

本地玩家在线时，`/xrwarp send` 直接通过代理插件消息发送 `Connect`。玩家不在本服时，必须同时启用 Redis，并由真正持有玩家的服执行传送。Redis 不能替代 BungeeCord/Velocity。

所有 XrWarp 服必须使用同一个 Redis、同一个 `channel` 和同一个 `shared-secret`。共享密钥不能包含竖线或换行，最长 128 字符。生产环境不要留空密钥。

真实跨服落点需要 BungeeCord/Velocity 代理和至少两个后端服；当前仓库内置的测试环境没有安装代理，因此只验证了本地插件消息提交、Redis 请求/结果回传和超时路径，未验证代理把玩家实际送到另一个后端服。部署前请在预发代理环境做一次完整闭环。

## 随机传送动画

`/xrwarp rtp` 会先升空到目的地上空，再下降落到安全点（`rtp.animation.enabled: false` 可关闭）。动画只接管 RTP，不影响首次进服、`/xrwarp send` 或普通传送。

- 同世界且安装了 PacketEvents 时，`AUTO` 直接使用客户端假相机，不受 512 格实体追踪距离限制；没有 PacketEvents 或包相机初始化失败时退回真实盔甲架（仅 512 格内）或玩家视角。`PACKET` 在未装 PacketEvents 时退回玩家视角；`ENTITY` 只允许真实相机（目标区块未加载时不播放动画、直接传送）；跨世界强制玩家视角。
- 全程俯视直切落点：升空阶段从玩家起飞时的真实朝向边上升边下压到 62°，之后一直俯视地面；到顶后保持同一 yaw 与俯仰角直接把镜头切到落点正上方，看到落点地形后垂直下降。已删除抬头看天、纯天空停留、天空低头以及空中平移/掠飞全部段。
- 顶点默认 `CONDITION`：先停 `top-hold-ms`，再等目的地中心 5×5 区块发送且客户端网格稳定 20 tick（1 秒）就提前下降；`far-apex-hold-ms` 是上限（默认 1.5 秒），到上限强制下降，不会把动画钉死在顶点。`FIXED` 可恢复旧版固定停留。
- 目的地默认预加载 17×17（`preload-chunk-radius: 8`，共 289 个区块；可配 0~16，最大 33×33/1089 区块），覆盖客户端 8 视距的完整地平线。区块在玩家等待期间异步预生成并挂插件票据，全部就绪才升空；预生成失败/超时安全回退直传，不把玩家留在半空。
- 预热分批发包：预加载阶段每 tick 只向客户端补发 8 个已加载区块包（`ClientChunkCacheWarmup.prepare/sendBatch/flush`），预加载结束时补齐剩余包；不再在起飞同一 tick 一次性发 289 个包，避免客户端解码与光照更新压在起飞首帧造成掉帧。动画结算/中断时恢复原客户端缓存半径。
- 起飞没有独立原地停顿：一边升空，镜头一边从传送前真实朝向平滑下压到 62°（`takeoff-look-ms` 默认 700ms，自动限制在升空前 72% 内完成，之后稳定俯视）；`takeoff-look-enabled: false` 或 `takeoff-look-ms: 0` 可关闭。
- 升空与下降共用同一条 SMOOTHSTEP 缓动曲线、同为 60 格、默认同为 2400ms（升空 3×800ms、下降由 `descent-duration-ms` 控制），平均速度与峰值速度完全一致；不再在 segment 边界停顿。基础动画 98 tick（4.9 秒：升空 48 + 顶点基础停留 2 + 下降 48），再加客户端网格稳定 20 tick（1 秒，上限 1.5 秒），实机整体约 6 秒，不含起飞前找点与 17×17 预加载等待。
- 下降是落点正上方的原地垂直下降，前 72% 保持下视 60° 看落点，最后 28% 平滑拉平回目标俯仰角；结束沿用固定 yaw，不采用随机落点 yaw，落地不突然转头。
- 全程不收紧服务端视距：已删除天空转场专用视距收紧/恢复代码；仅在客户端渲染距离不超过当前发送视距时临时放大客户端区块缓存半径，把落点区块提前送进客户端内存，不扩大客户端实际视野；条件不满足或反射不可用时自动跳过，不影响动画。
- 不提供任何顶点遮罩；标题和失明效果都不会盖住画面。落点地形从缓存渐显，看不到地形时由相机模式、预加载和客户端就绪门兜底。
- 跨世界只播到达后的下降；距离计算不会跨世界读取 `Location#distanceSquared`，避免到达动画启动时异常。
- 相机不可用时自动退回玩家视角；再失败就直传同一落点，不会重新随机。
- 动画结束恢复游戏模式、飞行、速度、无敌、物理状态和视角；外部传送、死亡、退出、关服、插件 watchdog 都会中止或完成动画，不会把玩家留在旁观者模式。
- 动画开始前把“原游戏模式 + 出发点”写进 `plugins/XrWarp/animation-recovery.tsv`，正常结算立刻删除；服务端被 `kill -9`、断电或 OOM 打断时，玩家下次上线会被还原游戏模式、物理/飞行/速度并送回出发点，不会卡在旁观者或悬空。
- 恢复前会先判断玩家是不是真的被卡住（旁观者 / 无物理 / 无重力 / 速度为 0）：如果进程只是恰好死在“动画已结算、记录刚删”的窗口里，玩家状态正常，插件只清记录、不把人传送回旧出发点。
- CMI 的 `/back` 记录会在成功结算后修正到动画起点；CMI 不存在时自动跳过，不需要前置。
- `xrwarp.rtp.animation.bypass` 可让个别玩家跳过动画；只认显式授予，OP 默认不会因此跳过（方便管理员测试动画）。
- 配置项中文注释见 `config.yml` 的 `rtp.animation` 段；低配服务器可改 `enabled: false` 完全关闭。

Paper 的旁观相机可能让服务端日志出现 `moved too quickly` 警告；这是相机位移被移动校验记录，不影响落点、经济或 CMI `/back`。如果反作弊对日志敏感，请把 `xrwarp.rtp.animation.bypass` 给对应玩家，或关闭动画。

## CMI 与 Multiverse 传送动画

默认关闭。开启后，CMI 与 Multiverse（Multiverse-Core，含 Multiverse-Portals）触发的传送会套用 `rtp.animation` 的升空/下降过场；命令传送和传送门传送可以分开开关。

| 配置 | 默认 | 作用 |
| --- | --- | --- |
| `integrations.cmi.enabled` | `false` | 是否接管 CMI 传送 |
| `integrations.cmi.commands` | `true` | CMI 命令（`/cmi tp`、`/home`、`/warp`、`/back` 等） |
| `integrations.cmi.portals` | `true` | CMI 传送门（没有命令窗口的 CMI 传送） |
| `integrations.multiverse.enabled` | `false` | 是否接管 Multiverse 传送 |
| `integrations.multiverse.commands` | `true` | `/mv tp`、`/mvtp` 等 |
| `integrations.multiverse.portals` | `true` | MV 传送门 |
| `integrations.other.enabled` | `false` | 其他插件传送是否也走动画 |
| `integrations.min-distance` | `24` | 小于该距离不播 |
| `integrations.max-distance` | `0` | 大于该距离不播，0 不限 |
| `integrations.cooldown-seconds` | `3` | 同一玩家两次动画的最短间隔，0 不限 |
| `integrations.ignore-combat` | `true` | 带战斗标签期间不播 |
| `integrations.cross-world` | `arrival` | 跨世界：`skip` 不播 / `arrival` 到达后从高空下降 |
| `integrations.command-window-ms` | `3000` | 命令归因窗口，用于区分命令传送与传送门传送 |

实现方式与边界：

- 在 `PlayerTeleportEvent` 的 MONITOR 阶段接管：先让 CMI/MV/领地插件完成权限、费用、冷却判定，再取消原传送，交给动画；动画结束由本插件落地。
- 来源靠调用栈识别（`com.Zrips.CMI`、`com.onarandombox.Multiverse`，其他插件帧归到“其他插件”）；命令传送额外用命令窗口归因，窗口内算命令，窗口外算传送门。栈扫描用静态复用的 `StackWalker` 按需遍历，最多 128 帧、命中即停，不生成整栈数组。
- 命令窗口只对 `TeleportCause.PLUGIN` / `UNKNOWN` 生效，且只在对应插件真实启用时启用；原版 `/tp`（`COMMAND`）与 CMI 未安装时的 `/tp` 不会被误接管。
- 动画因外部传送、死亡等原因失败时只做状态恢复，不再把玩家直传到旧目标，避免和外部传送/重生抢位置；只有动画引擎主动拒绝时才直传兜底。
- 动画引擎拒绝时（落点上方没有净空柱、室内或洞穴、起点没有升空空间、Folia、该玩家正在动画中）立即直传同一落点，CMI/MV 的传送意图不会丢。
- 只有落点上方是开阔天空才会播完整动画；室内传送保持原插件的瞬移，避免穿模、黑屏。
- 跨世界默认只播“到达后从高空下降”（`arrival`）：跨世界客户端必先进加载画面，升空段没有意义。
- `xrwarp.animation.bypass` 可让个别玩家跳过这类动画，与 RTP 的 `xrwarp.rtp.animation.bypass` 分开。
- 死亡重生、末影珍珠、紫颂果、旁观、载具、鞘翅、睡觉、原版 `/tp` 都不会被接管；原版 `/tp` 没有插件调用帧，来源判定为原版。
- 用 `teleportAsync` 且不在事件栈里留下调用帧的插件，只能按 `TeleportCause.PLUGIN` 归到“其他插件”，由 `integrations.other.enabled` 统一控制；CMI/MV 自己的同步传送仍按各自开关处理。
- 插件自己的传送有独立标记，避免“动画落地传送”被再次拦截形成递归。

## 领地与安全

支持的 provider：Lands、Towny、WorldGuard、GriefPrevention、Residence、RedProtect。全部通过反射查询，不把对方 API 打进 jar。

- 任意 provider 返回 claim，候选点拒绝。
- provider 异常按 fail-closed 拒绝，不会“查不到就放行”。
- WorldGuard 支持 `block-all` / `allow-all`，`blocked-regions` 永远优先。
- 物理检查包含世界边界、Y 范围、脚下方块、落脚/身体双规则、脚部两格空间、头部空间、5×5 邻域净空，以及液体/岩浆/火焰/仙人掌/蛛网/细雪等危险方块。
- 维度感知：主世界（含自定义主世界）从地表向下跳过草、花、雪层后检查真实地面；下界跳过基岩顶逐格寻找洞穴地面；末地拒绝虚空。`safety.environment.nether/end.min-y/max-y` 与全局及世界高度取交集，避免把下界基岩顶或末地岛屿下方空隙当成落点。
- `safety.unsafe-ground-blocks` 与 `safety.unsafe-body-blocks` 分开配置；旧键 `safety.forbidden-blocks` 仍兼容并作为落脚黑名单读取，新键优先。栅栏、墙、栅栏门不能作为地面；薄雪层允许站在身体格中。

## 性能设计

- 后台预检点池：绝大多数 RTP 直接取现成点，不现场扫地形；点池没货时首次进服会自动退回实时搜索，新玩家不会因此永远落在出生点。
- 点池区块加载使用非阻塞回调，不用 `chunkFuture.get(8s)` 占住 Paper 异步线程。
- 实时搜索使用专用 `XrWarp-Search` 线程池，不占用 Paper/Folia 公共异步线程；加载前先跳过坏点记忆里的已知物理坏区块。
- 走实时搜索时先发一条“正在寻找安全落点，请稍候…”，避免等待期间看起来像没反应。
- 信号量限制并发区块加载与并发搜索；每个区域有目标库存和在途上限。
- 净空判定收敛到 `BlockSpaces`：空气/树叶先短路，只有实心方块才算碰撞体积；落点与相机柱共用同一条规则。
- 安全检查只读已加载区块：用 `World#isChunkLoaded` 元数据判断，绝不 `getChunkAt`（区块恰好被卸载时会变成主线程同步读盘）；已加载区块走直通，省一次异步 Future。
- 首次进服 PENDING 同步写 SQL，DONE 异步单线程写；不阻塞主线程。
- Redis 只有一条订阅连接和一个小发布线程；断线 3 秒重连，发布队列有界。
- HikariCP 复用连接；跨服审计异步写，数据库故障不影响代理传送。
- 打包只留真正会执行的东西：H2 的 CSV 导入导出、旧库升级、集群模式裁掉；`org/h2` 不做重定位，这样 H2 的报错文案（放在 `org/h2/util/data.zip` 里）才找得到，数据库故障不再是“(Message N not found)”。
- 依赖自带的 `META-INF/maven` 元数据与 MySQL 未使用的 X DevAPI 类（`com/mysql/cj/xdevapi/**`）一并去掉；最终 jar 6.75 MB（原 6.94 MB），类数量同步减少。
- 全部源码通过 `javac -Xlint:all` 零警告编译；动画启动被拒绝时不再重置玩家速度、下落距离与朝向。
- 首次进服 SQL 存储的同步写/删除与异步 DONE 队列共用同一把互斥锁，并用记录身份校验丢弃过期异步任务，管理员清理或新 PENDING 落盘后旧任务不会把记录复活。
- 点池取点触发的补货统一合并到全局线程执行，不再在 `AsyncPlayerPreLogin` 等异步线程里读 Bukkit 世界或直接采样；实时搜索的等待/失败提示统一回实体线程发送，兼容 Folia 线程模型。
- 2.3.1 修复 `demand-only` 下空闲超过需求窗口后 `join` 池停止补货、库存过期导致新账号首登没有随机锚点的问题：`join` 池豁免需求窗口但仍保留故障退避；Paper 26.x 命令桥只注册现代节点，不再手动删除旧命令节点（由 Paper 自动替换同名 `BukkitCommandNode`）。
- 2.3.1 将贴线增长的 `SpotPoolManager` 从 800 行拆到 552 行、`RandomEngine` 从 716 行拆到 312 行，候选生成管线与实时搜索运行器分别落到 `SpotPoolCandidatePipeline`、`RandomSearchRunner`；点池并发、背压和搜索语义不变。
- 2.3.1 修复真实 WorldGuard 7.0.22 + WorldEdit 7.4.7 下 `Location` 构造器按 `World` 精确反射失败导致所有候选被 fail-closed 拒绝的问题：改为按参数可赋值性解析 `Extent` 构造器，并新增 `WorldGuardProviderTest` 回归；`AnimationStateRecovery` 修复 flying 状态恢复边界。
- 2.3.1 新增旧 2.1.0 `xrwarp_anchor` H2 自动检测、TSV 导出与按 UUID 合并迁移（`LegacyH2Migrator`，`/xrwarpadmin migrate` 可复查），坏库尝试 H2 `Recover` 并保留原文件。
- 2.3.1 修复点池满队列丢弃被误记为 `OTHER` 系统失败并触发退避告警的问题：`SpotPoolCandidatePipeline` 在 `offer` 返回 `false` 时归入 `PRESSURE` 容量压力计数，不污染 `PoolHealthTracker` 系统故障判定；长时压测已按修复后重跑（系统失败告警 0 条）。
- 已删除天空转场、抬头转向、空中平移/掠飞与旧 `travel-*` 死配置；客户端区块缓存预热改为预加载阶段每 tick 最多补发 8 个区块包，起飞前补齐，结算/中断恢复缓存半径；给 17×17 预加载区块挂插件票据防卸载；修复简易世界 `rtp.worlds.<id>.biomes` / `biome-weights` 被忽略以及实时搜索绕过群系过滤的问题，预检点池与实时搜索现在执行同一套群系白名单与权重；CMI 改写首次出生点时的欢迎语准确提示重生点已设置；`clear` 提示只说明从未进服的新玩家首次随机；`SelfTeleportGuard` 有界清理过期标记。
- 2.3.0 新增全服共享 `ChunkLoadLimiter`（TPS/MSPT 三档压力自适应，500ms 采样缓存），点池补货与实时搜索共用许可；搜索提前结束/超时会幂等释放尚未完成区块加载占用的许可，避免全局并发名额泄漏。
- 2.3.0 新增 `SearchDiagnostics`（LongAdder 计数 + 最近 512 个耗时样本 P50/P95）与 `PoolHealthTracker`（需求窗口 + 连续失败指数退避），`/xrwarpadmin rtpstats`、`/xrwarpadmin doctor` 只读输出，不参与热路径锁竞争。
- 2.3.0 点池同区块按 `search.columns-per-chunk` 最多尝试多列（默认 3 列）救援，坏点账本按同区块连续失败 `bad-failure-threshold`（默认 2）才拉黑，成功立即清零并移除；避免一次偶然失败把整块好地形永久拉黑。
- 2.3.0 `maven-jar-plugin` 开启 `forceCreation`，重复 `mvn package/verify` 不会在已 shade 的 target jar 上二次打包造成依赖重复与体积膨胀；`/xrwarpadmin doctor` 版本输出改用 `getPluginMeta()` 消除弃用 API 警告。

## 测试与验证

当前 **38 个测试类、93 个 JUnit 5 测试**全部通过（原 `tools/` 下 15 组 `main` 断言迁移并保留语义，另含跨服协议拒绝路径、并发、H2 内存库与旧 TSV/旧 2.1.0 库自动迁移、SafetyGate 边界、配置快照、Folia 区块票据租约、维度安全/双规则/点池需求退避与 join 池常驻、动画编排与中断恢复、命令/经济/领地注册表与 provider fail-closed、单类行数架构守卫等）。`mvn -B verify` 已在 JDK 17、JDK 21 本地通过（日志 `verification/logs/verify-2.3.1-jdk17.log`、`verify-2.3.1-jdk21.log`），并在 `verify` 阶段强制执行 10 个 JaCoCo 行覆盖门槛（日志与完整表格见 `VERIFICATION.md`）：

- `check-random-math` 88.7%（≥70%）
- `check-store` 76.8%（≥70%）
- `check-network-protocol` 85.1%（≥70%）
- `check-animation-math` 91.5%（≥70%）
- `check-animation-orchestration` 53.5%（≥45%）
- `check-module-orchestration` 59.1%（≥50%）
- `check-command-orchestration` 98.0%（≥90%）
- `check-economy` 96.2%（≥90%）
- `check-claim-orchestration` 94.2%（≥90%）
- `check-claim-providers` 56.3%（≥50%）

实机验证（脱敏日志见 `verification/logs/`，完整说明见 `VERIFICATION.md`；以下均为 XrWarp 2.3.1 运行结果）：

- **Paper 26.4-53**（XrWarp 2.3.1 + PacketEvents 2.15.1 + H2，干净测试服）：启动 `Done (37.686s)`；服务器空闲超过点有效期后，新账号 `R23FinalPaper` 首登直接落在 `3928.5, 66.0, 4109.5` 并收到首次进服提示；`op` 后无命令树异常；`doctor`、`rtpstats`、`check` 正常返回，`world`/`world_nether`/`world_the_end` 维度界限分别为 `30..200`、`5..120`、`30..200`；`/xrwarp rtp` 落到 `world（-1741, 3293）`（服务端实体坐标 `-1741.5, 65.0, 3292.5`）；冷却提示“还需 6 秒”；别名 `/xw rtp` 落到 `world（867, -1679）`；退服重进登录坐标 `866.5, 67.0, -1679.5` 与落点一致且无重复首登提示；`/xrwarp rtp nether_test` 落到 `world_nether（-86, 73）`，`/xrwarp rtp end_test` 落到 `world_the_end（69, -8）`；`send server-2` 提交成功、`forbidden` 与 `server-1` 返回预期拒绝提示。
- **Folia 26.3-8**（XrWarp 2.3.1 + H2，superflat 测试世界临时 `min-y=-64`）：启动 `Done (15.846s)`；新账号 `R23FinalFolia` 首登落在 `4513.5, -60.0, -745.5`；`doctor`、`rtpstats`、`check` 正常；`/xrwarp rtp` 与 `/xw rtp` 分别落到 `world（-3530, -4477）`、`world（-6055, -3194）`，退服重进登录坐标 `-6055.5, -60.0, -3194.5` 与最后落点一致且无重复首登提示；`send server-2` 提交成功，两条非法目标拒绝；全程 XrWarp 无异常堆栈。
- **真实 MySQL 8.4.7 / MariaDB 10.11.5**：Paper 26.4 + 真实客户端，两库均启动并自动建表（`Done (12.2s)` / `Done (19.7s)`）；`DBMysql03` 首登 `(262.5, -60.0, 13.5)`、`DBMaria01` 首登 `(116.5, -60.0, -450.5)` 并写入 `DONE` 行；`/xrwarp send ... server-2` 均写入 `SENT` 审计，非法目标返回白名单/名称拒绝提示；MariaDB 中文 `detail` 列 UTF-8 校验正确。
- **真实领地插件（Lands 9.3.0 / Towny 0.103.2.0 / WorldGuard 7.0.22 + WorldEdit 7.4.7）**：Paper 26.4 三套隔离服均识别 provider；领地内首登/RTP 被拒并计入“领地”候选，中心移出领地后 RTP 成功（Lands 首登 `(2.5,-60,7.5)` 后领地内拒绝；Towny 中心 `(80,80)` 落点 `(81,76)`；WorldGuard 区域外 `(81,84)` 成功、区域内候选 `领地=19`）。WorldGuard 轮次发现并修复 WorldEdit 7 `Location(Extent, ...)` 构造器反射失败导致全部候选 fail-closed 的真实兼容 Bug，新增 3 个回归用例。
- **长时高负载压测（10 分钟 / 120 采样）**：Paper 26.4 每 5 秒强制 `xrwarpadmin pool scan world 200`；稳态 TPS 20.0、MSPT `avg_5s` 0.5..1.8 ms（平均 0.757，p95 1.1）、队列上限/背压/容量丢弃按设计生效，线程 66..69、FD 187..309 无持续泄漏；队列满丢弃已从 `OTHER` 系统失败修正为 `PRESSURE` 压力计数，修复后重跑日志中系统失败告警 0 条、XrWarp 异常 0 条。
- **旧 2.1.0 H2 迁移**：`LegacyH2Migrator` 自动检测、导出 TSV、按 UUID 合并且不覆盖已有记录、成功后改名留档；坏库尝试 `Recover` 并保留原文件，`/xrwarpadmin migrate` 可复查；3 个单测覆盖。
- 已知限制：Paper 26.4 与 CMI/LuckPerms/Multiverse/Vault 同服时，旧第三方命令节点在命令树同步时会触发 `Invalid argument type: string()`（诊断日志 `paper26.4-2.3.1-thirdparty-diagnostic.log`），不影响仅加载 XrWarp 的干净环境，也不是 XrWarp 的命令节点；BungeeCord/Velocity 真实代理闭环、真实 GriefPrevention/Residence/RedProtect、多后端共享 Redis 尚无仓库内实机日志。
- GitHub Actions：main 提交 `9c3bdee` 的 JDK 17/21 矩阵 CI 运行 `50001348528` success；`v2.3.1` 标签 Release 运行 `50001364102` success，已在 <https://github.com/3368488233/XrWarp/releases/tag/v2.3.1> 发布 `XrWarp-2.3.1.jar`、`XrWarp-source-2.3.1.zip` 与 `SHA256SUMS.txt`，下载后 `sha256sum -c` 通过（详见 `VERIFICATION.md` 第 5 节）。

## 构建

```bash
mvn clean package -DskipTests
```

产物：`target/XrWarp-2.3.1.jar`。
