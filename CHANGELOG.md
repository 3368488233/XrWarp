# 版本变更记录

## 2.3.1 — 2026-12-17 整改

### 修复

- 首次进服改为异步登录阶段持久化 `PENDING` 成功后再进入同步出生事件；同步事件只读内存计划、不执行 JDBC；读取/写入失败 fail-closed 到默认出生。
- `/xrwarpadmin clear` 与 `migrate` 移至专用异步执行器并回到主线程回调；旧 H2 迁移不阻塞命令线程。
- 动画恢复表使用专用异步 I/O 队列持久化/删除并回调确认；reload 异步读配置/重建网络后主线程原子替换快照；关服回收有界，不在命令/实体线程写文件、读配置或 join 网络线程。
- Folia 5×5 邻域安全检查按区块所有权分任务执行并汇总，取消/超时/卸载幂等完成；Paper 单区域路径保留完整检查。
- 多服 `FirstJoinStore` 改为按 UUID 查询共享库 + 有界 LRU/TTL 缓存 + `revision` 条件写；新 `PENDING` 不覆盖 `DONE`，并发首登只生效一个计划。
- `xrwarp.admin` / `xrwarp.crossserver` 默认权限改为 `false`，玩家（含 OP）需权限插件显式授予；控制台/RCON 保留管理语义。
- 跨服三节点协议：目标服无玩家不回失败，仅持有玩家服发送一次 `Connect` 并回传正向结果；早到、重复、非持有者结果不提前结算，无人持有仅超时失败一次。
- Redis 协调使用 `XRW2` + HMAC-SHA256 签名与常量时间比较，密钥不随消息传输；空/短/非法密钥 fail-closed 停用 Redis 协调；错误密钥、过期、重放均拒绝并计数。
- 最终传送前重新校验权限、模块开关、provider requirement、战斗/坐骑/死亡/冷却与费用/余额；失败不传送、不扣费并释放票据。
- 消除主源码 `catch (Throwable ignored)`，NMS 反射集中到 `NmsVersionAdapter` 并支持能力探测失败回退；新增 `CatchLog` 限流上下文日志。
- 修正 `ChunkLoadLimiter` 在 Folia 异步线程读取 TPS/MSPT 导致的 `Not on any region` 异常。

### 工程与安全

- Paper API 固定 timestamped 版本与本地别名，提交 `verification/dependency-lock.properties` 与离线仓库 `third_party/maven-repo/`；固定 `project.build.outputTimestamp`，同 JDK 下 JAR 字节级可复现。
- 新增 `security` Maven profile：`-Xlint:all -Werror`、SpotBugs 失败关闭、OSV 运行时依赖漏洞扫描、许可证校验。
- 依赖锁覆盖 JDK17（Paper 1.20.4 API）与 JDK21（Paper 1.20.6 API）两套依赖并集（68 个 dep 条目），`update-dependency-lock.sh` 同步生成并集锁文件；修复 `DependencyLockTest` 在干净 JDK21 仓库因缺少另一套 API 变体 JAR 而误报的问题。
- 测试辅助 `Fakes` 在创建 World/Player/ArmorStand/Server 动态代理前自动调用 `BukkitBootstrap.install()`，消除无服务端单测对测试类执行顺序的依赖（GitHub Actions 干净 runner JDK17/21 均 115 项全过）。
- 发布 JAR 根 `LICENSE` 更正为 XrWarp GPLv3 正文，新增 `THIRD_PARTY_NOTICES.txt` 与 `licenses/` 全量第三方许可文件；排除 protobuf 等未使用依赖并自动门禁。
- 加固后的 GitHub Actions 工作流（固定 40 位 commit SHA、CI 只读、`mvn -B -Psecurity verify`、Release `gate`/`publish` 分离）保存在 `verification/workflows/`；因本轮凭证缺少 `workflow` scope，远程 `.github/workflows/` 暂未替换，应用方法见 `verification/workflows/README.md`。

### 文档与验证

- 新增 `REMEDIATION_REPORT.md`、重写 `README.md` / `VERIFICATION.md`，补齐测试、覆盖率、兼容矩阵、未验证边界与回滚方案。
- 新增 Paper 26.4 / Folia 26.3 真实服务端矩阵脚本与测试权限桥、跨服三节点矩阵脚本、许可证/安全/依赖锁脚本。
- 测试从 93 项增至 115 项（53 个测试类），新增线程/存储亲和、Folia 所有权、多服首登、跨服三节点、Redis 安全、最终授权、内存上界、许可证与依赖锁测试；全部既有 JaCoCo 门槛保持通过。
- 真实 MariaDB 10.11.20 最终 JAR 复验首登 DONE；MySQL 8.4.7 与 Lands/Towny/WorldGuard 旧日志标为整改前基线证据；真实 BungeeCord/Velocity 代理端到端因现有代理构建与本机客户端协议不匹配列为外部阻塞未验证，不宣称满分。
- 最终提交 `6e72d6c` 的 GitHub Actions CI run 50090261405（JDK17/21）与 Release run 50090270246 均成功；Release `v2.3.1` 已发布 JAR（5,584,374 字节，SHA-256 `605c…7749`）、source zip 与 SHA256SUMS，下载后 `sha256sum -c` 通过；Release JAR 再跑 Paper 26.4/Folia 26.3 真实矩阵 PASS（Folia 全新世界首次实时 RTP 搜索预算耗尽的首轮失败日志已保留并重跑通过，列入剩余风险）。
- 远程工作流因凭证缺 `workflow` scope 仍为旧版（仅 `mvn -B verify`，未固定 Action SHA、无 `-Psecurity`）；加固版保存在 `verification/workflows/`，列为外部阻塞，不宣称 100 分。