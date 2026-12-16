# XrWarp 2.2

通用首次进服落点、随机传送与跨服传送插件。

- 版本：2.2.0
- 适配：Paper 1.20.6+、Paper 26.4、Folia 26.3
- 可选：CMI、Vault、Lands、Towny、WorldGuard、GriefPrevention、Residence、RedProtect、BungeeCord/Velocity、Redis
- 构建：JDK 21，Java 17 字节码
- 默认存储：H2 嵌入式文件数据库，装完即用
- 多服共享记录：MySQL 或 MariaDB

## 兼容矩阵与验证状态

| 运行环境 | 定位 | 仓库内证据 |
| --- | --- | --- |
| Paper 1.20.6+（含 26.4） | 正式兼容范围；JDK 21 默认用 1.20.6 API 构建，产物为 Java 17 字节码 | Paper 21/26.4 相关验证见 `VERIFICATION.md`；26.4 脱敏运行日志在阶段四补齐 |
| Folia 26.3 | 正式兼容范围，保持区域线程语义与 `teleportAsync` | `VERIFICATION.md` 记录验证状态；脱敏运行日志在阶段四补齐 |
| JDK 17 / JDK 21 构建 | CI 矩阵；JDK 17 自动切换 Java 17 类文件的 1.20.x 编译 API，JDK 21 使用 1.20.6 API | `.github/workflows/ci.yml`，`mvn -B verify` 含 40 项单测与 4 个 JaCoCo ≥60% 行覆盖门槛 |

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

1. 把 `XrWarp-2.2.0.jar` 放进 `plugins/`。
2. 启动服务端，生成 `plugins/XrWarp/config.yml`。
3. 按世界高度修改 `join.min-y`、`join.max-y`、`search.min-y`、`search.max-y`。
4. `/xrwarpadmin reload`，再 `/xrwarpadmin status`。
5. 用没有进过服的新账号做首登测试，核对聊天栏提示和 F3 坐标。

默认 H2 无需安装数据库。旧 2.0 的 `first-join.tsv` 会在首次启动时自动迁移到 SQL，并改名为 `first-join.tsv.migrated` 保留备份；SQL 里已存在的 UUID 不会被旧文件覆盖。

升级前备份整个 `plugins/XrWarp/` 目录。修改 `storage.*` 后必须重启服务端，`/xrwarpadmin reload` 不会重建连接池。

Paper 26.4 起，传统 `plugin.yml` 命令不再进入客户端命令树；插件在 26.x 会自动用 Brigadier 重新注册 `/xrwarp`（含 `/xw`）和 `/xrwarpadmin`，旧版 Paper/Spigot 仍走 `plugin.yml`。控制台若仍出现其他插件的 `Invalid argument type: string()`，那是 CMI/LuckPerms 等旧命令的序列化报错，不影响 XrWarp。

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
- 物理检查包含世界边界、Y 范围、脚下方块、脚部两格空间、头部空间、液体/岩浆/火焰/仙人掌/蛛网/细雪等危险方块。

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
- 已删除天空转场、抬头转向、空中平移/掠飞与旧 `travel-*` 死配置；客户端区块缓存预热改为预加载阶段每 tick 最多补发 8 个区块包，起飞前补齐，结算/中断恢复缓存半径；给 17×17 预加载区块挂插件票据防卸载；修复简易世界 `rtp.worlds.<id>.biomes` / `biome-weights` 被忽略以及实时搜索绕过群系过滤的问题，预检点池与实时搜索现在执行同一套群系白名单与权重；CMI 改写首次出生点时的欢迎语准确提示重生点已设置；`clear` 提示只说明从未进服的新玩家首次随机；`SelfTeleportGuard` 有界清理过期标记。

## 测试

当前 444 项纯 Java 测试全部通过：

```text
FirstJoinPlanTest      24
FirstJoinStoreTest     24（含 2.0 TSV 迁移、异步写竞态回归）
TransferRepositoryTest  4
SpotPoolTest           22
SafetyHeightTest       37（含“复检高度可站人”穷举）
RtpEngineTest          35
LedgerTest              6
ConfigTest            129（含升降等速、旧默认 600/3000 与缺 descent 键的旧配置自动迁移、顶点条件等待、17×17 预加载、起飞下压、缺省回退、极端动画 15 秒封顶、PACKET 回退与 reload、简易世界/高级区域 biomes 规则优先级）
ReflectStrictTest      10
AnimationMathTest      46
BlockSpacesTest        10（净空规则 16 组合穷举）
AnimationRecoveryStoreTest 27（中断恢复表：落盘、重读、去重、删除、坏行容错）
DatabaseUrlTest         9（MySQL/MariaDB 连接串：时区原样拼接、SSL/公钥参数）
IntegrationTest        48（CMI/MV/其他插件归因、自拦截、命令映射、四个开关组合、线程栈判定）
CameraPlannerTest      13（AUTO/PE、无 PE、PACKET/ENTITY 回退、万格同世界 AUTO 也用包相机、区块未加载、跨世界、到达动画）
```

实服验证：

- 本轮（最终包，默认动画 800/2400/700 配置，Paper 26.4-53 + CMI 9.8.12.2 + PacketEvents 2.15.1 + H2）：启动 `Done (28.860s)`，XrWarp 无异常；`/xrwarpadmin status` 显示预加载 17×17、升空 2400ms、下降 2400ms、包相机可用（PacketEvents 2.15.1）模式 AUTO；真实 `/xrwarp rtp` 连续两次完整动画实测核心时长 6.03 秒 / 5.97 秒，落点 `-13776.5, 67.0, 12711.5` 与 `-12125.5, 67.0, 704.5`，`execute if biome` 验证为 plains（符合 biomes 白名单），动画后恢复生存模式。
- 此前（311 项测试版）复测：冷启动 `Done (81.150s)`，0 条 XrWarp 异常；`R38New` 在点池无余量时靠实时搜索落在 `17894.5, 64.0, 8358.5`（`respawn` 同步 `[17894,64,8358] forced`），`R39New` 用默认配置执行 `/xrwarp rtp` 到达 `18898.5, 63.0, 6118.5`（距中心约 2613 格，动画开启）。
- Paper 26.4-53 + CMI 9.8.12.2 + H2：启动 `Done (43.744s，冷启动含 H2 建表与点池预热)`；3 条记录；新账号 `R27New` 首登直接落在 `5528.5, 68.0, -15.5`（登录行即随机点，`respawn` 同步为 `[5528,68,-16] forced`），死亡重生回同一落点，退出重进回到退服前 `500.5, 70, 500.5`；两次 RTP 分别落到 `17170.5, 68.0, 28088.5`（约 10140 格）与 `20045.5, 68.0, 8320.5`。最终包（16:50 构建）复测：`R28New` 登录行 `3204.5, 69.0, -934.5`、`respawn` 为 `[3204,69,-935] forced`，死亡重生回同点；`/minecraft:tp 800 70 800` 后重进回到 `800.5, 65.0, 800.5`；服务端重启后仍回到退服前 `20424.5, 68.0, 27786.5`，再 RTP 到 `17742.5, 139.0, 8447.5`；Tab 补全 `rtp / send` 正常。
- Paper 26.4-53 + PacketEvents 2.15.1 + CMI：启动日志输出 `PacketEvents 包相机已启用：可用（PacketEvents 2.15.1）`；`/xrwarpadmin status` 显示 `包相机：可用（PacketEvents 2.15.1），模式=AUTO`。实测 `/xrwarp rtp` 从 `0.5, 70, 0.5` 到 `8936.5, 71, 3855.5`（距中心约 9733 格），客户端假相机完成升空、顶点俯瞰和下降，HUD 在过场期间隐藏、落地后恢复；服务端玩家始终为生存模式。
- 第三方传送动画（最终包，CMI/MV/其他插件全开）：CMI `/tppos` 从 Y 65 升空到 140，落到 `800.5, 111, 800.5`；MV `/mvtp nether_test` 从主世界 65 到 203 再下降到 128；TestTp 的 `teleportAsync` 从 63 升到 186 再降回 `800, 65, 800`。
- Folia 26.3-8 + H2：启动 `Done (10.449s)`；3 条记录。
- Redis：使用 fakeredis 验证订阅、心跳、跨服请求、结果回传、超时路径。
- 未实测：真实 MySQL/MariaDB 服务端、真实 BungeeCord/Velocity 代理、真实 Lands/Towny/WorldGuard 等领地插件。对应驱动已打入 jar，SQL 方言和 H2 路径已由测试覆盖；生产前需在预发环境补测。

## 构建

```bash
mvn clean package -DskipTests
```

产物：`target/XrWarp-2.2.0.jar`。
