# 版本变更记录

## 2.3.1 — 2026-12-17 整改（2026-12-18 真机复验补强）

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

### 真机复验追加修复（2026-12-18）

- `RedisBus.subscribeLoop` 打开订阅连接后将 socket 读超时设为 0，避免空闲超过 `timeout-ms` 时反复 `Read timed out` 断线重连造成最长约 3 秒的跨服消息丢失窗口；修复前回归测试在真实 Redis 上失败（`空闲超过读超时后订阅连接仍应保持在线`），修复后通过。
- `TransferRepository.write` 改为可移植的原子条件更新 + 不存在才插入 + 并发冲突回退，审计状态只允许前进（`REQUESTED → SENT → SUCCESS/FAILED/TIMEOUT`），迟到的 `SENT` 不再覆盖 `SUCCESS`，终态保留最终详情，并补全缺失的玩家 UUID；删除未使用的 `Database.SqlDialect.upsertTransfer`。修复前 `TransferRepositoryTest` 断言“迟到的 SENT 不得把 SUCCESS 降级”失败，修复后通过；`CrossServerThreeNodeTest` 改为三节点各自使用独立 `TransferRepository` 写入同一 H2 库以覆盖真实跨线程竞态。
- 真实代理三节点端到端（Velocity 4.3.1 + Folia 26.3 三后端 + MySQL 8.4.7 + Redis 7.2.5 + 26.3 真实客户端）跑通，最终审计 `SUCCESS` 且保留玩家 UUID；修复前失败与修复后通过日志分别保存为 `regression-real-e2e-before-fix-20261218.log`、`regression-real-e2e-after-fix-20261218.log`。
- 发布门禁 `verification/verify-license.sh` 修复 `set -o pipefail` 下 `echo/unzip | grep -q` 因 grep 提前退出触发 SIGPIPE 导致偶发“JAR 根 LICENSE 版本不符”的问题：改为临时文件后直接 `grep -q`；连续 3 次本地校验通过，并随 tag 重建由 CI/Release 再次验证。

### 工程与安全

- Paper API 固定 timestamped 版本与本地别名，提交 `verification/dependency-lock.properties` 与离线仓库 `third_party/maven-repo/`；固定 `project.build.outputTimestamp`，同 JDK 下 JAR 字节级可复现。
- 新增 `security` Maven profile：`-Xlint:all -Werror`、SpotBugs 失败关闭、OSV 运行时依赖漏洞扫描、许可证校验。
- 依赖锁覆盖 JDK17（Paper 1.20.4 API）与 JDK21（Paper 1.20.6 API）两套依赖并集（68 个 dep 条目），`update-dependency-lock.sh` 同步生成并集锁文件；修复 `DependencyLockTest` 在干净 JDK21 仓库因缺少另一套 API 变体 JAR 而误报的问题。
- 测试辅助 `Fakes` 在创建 World/Player/ArmorStand/Server 动态代理前自动调用 `BukkitBootstrap.install()`，消除无服务端单测对测试类执行顺序的依赖（GitHub Actions 干净 runner JDK17/21 均 115 项全过）。
- 发布 JAR 根 `LICENSE` 更正为 XrWarp GPLv3 正文，新增 `THIRD_PARTY_NOTICES.txt` 与 `licenses/` 全量第三方许可文件；排除 protobuf 等未使用依赖并自动门禁。
- 加固后的 GitHub Actions 工作流（固定 40 位 commit SHA、CI 只读、`mvn -B -Psecurity verify`、Release `gate`/`publish` 分离）保存在 `verification/workflows/`；因本轮凭证缺少 `workflow` scope，远程 `.github/workflows/` 暂未替换，应用方法见 `verification/workflows/README.md`。

### 文档与验证

- 新增 `REMEDIATION_REPORT.md`、重写 `README.md` / `VERIFICATION.md`，补齐测试、覆盖率、兼容矩阵、未验证边界与回滚方案。
- 新增 Paper 26.4 / Folia 26.3 真实服务端矩阵脚本与测试权限桥、跨服三节点矩阵脚本、真实代理三节点脚本 `run-proxy-e2e.sh`、许可证/安全/依赖锁脚本。
- 测试从 93 项增至 115 项（53 个测试类），新增线程/存储亲和、Folia 所有权、多服首登、跨服三节点、Redis 安全、最终授权、内存上界、许可证与依赖锁测试；全部既有 JaCoCo 门槛保持通过；`RedisBusRealServerTest` 另在跨服矩阵中运行 2 项（含空闲读超时保活回归）。
- 最终 JAR（JDK21 SHA-256 `6f0729ea8136efa49065585f23e170432c4a0bf5ac3738a24245cff9823abb5d`，5,585,432 字节；JDK17 SHA-256 `2ec36d9231e96911e0ca214ccd5622f64c30d8e38b1d3874c7988248e1cd116f`，5,589,733 字节）完成真实 Paper 26.4/Folia 26.3 矩阵、MySQL 8.4.7、MariaDB 10.11.20、Lands 9.3.0/Towny 0.103.2.0/WorldGuard 7.0.22 与真实代理三节点端到端复验，全部通过；修复前失败现场与全部日志归档于 `verification/logs/`。
- 首轮提交 `6e72d6c` 的 GitHub Actions CI run 50090261405 与最终提交 `7b016d0` 的 CI run 50110745485（JDK17/21）均成功；tag `v2.3.1` 指向 `7b016d0`，Release run 50110763627 / Release id 486741870 成功，资产 JAR 5,585,432 字节 SHA-256 `6f0729ea8136efa49065585f23e170432c4a0bf5ac3738a24245cff9823abb5d`、source zip 6,181,992 字节 SHA-256 `2f5182d00ff2041c8c6bd416003b2c43008bdf92aa8db2634fbd590295840511`、SHA256SUMS.txt 173 字节；下载后 `sha256sum -c` 两项 OK，记录见 `verification/logs/github-actions-release-20261218.txt` 与 `REMEDIATION_REPORT.md` 第 8 节。
- 远程工作流因凭证缺 `workflow` scope 仍为旧版（仅 `mvn -B verify`，未固定 Action SHA、无 `-Psecurity`）；加固版保存在 `verification/workflows/`，列为外部阻塞，不宣称 100 分。
