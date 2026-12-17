# 实机日志归档说明

采集日期：2026-12-17（UTC+8）。被测版本：XrWarp 2.3.1（最终 JDK 21 `clean verify` 构建的 `XrWarp-2.3.1.jar`，SHA-256 `2d799f3ef47a82c841eb979f8ba79761ee6849b93090804506fa0e16b4484070`，6,841,229 字节，Java 17 字节码）。本轮实机日志来自 2.3.1 迭代构建：存储层、领地查询层与最终版本未变；WorldGuard 修复后的构建在抽出 `findLocationConstructor` 辅助方法前采集，行为等价且有 3 个单测覆盖；长时压测运行修复后的最终主代码。服务端均使用 Java 25 运行。

脱敏规则：绝对路径替换为 `<server264>`、`<folia>`、`<server>`、`<home>`、`<tmp>` 等；回环地址替换为 `<loopback>`，玩家连接端口替换为 `<port>`；玩家 UUID 替换为 `<uuid>`。日志未包含密码、令牌或外部网络地址；测试账号名保留以便对照用例。

## 构建与测试

- `verify-2.3.1-jdk17.log` / `verify-2.3.1-jdk21.log`：JDK 17 与 JDK 21 本地 `mvn -o -B clean verify` 完整输出（38 测试类 / 93 测试通过，10 个 JaCoCo 门槛全部通过，BUILD SUCCESS；绝对路径脱敏为 `<repo>`/`<m2>`/`<jdk17>`/`<jdk21>`/`<home>`/`<tmp>`）。

## Paper 26.4 与 Folia 26.3 基线

- `paper26.4-2.3.1-server.log`：Paper 26.4-53-main@e19204b 完整服务端日志（干净环境仅 XrWarp 2.3.1 + PacketEvents 2.15.1 + H2；含启动、空闲后首登、`op`、管理命令、主世界/下界/末地 RTP、`kick` 重进、跨服 send、正常停服）。
- `paper26.4-2.3.1-client-chat.log`：Paper 26.4 真实客户端聊天栏完整摘录（两次会话拼接：首登与管理命令、RTP 与世界/维度消息、重进）。
- `paper26.4-2.3.1-rcon-send.txt`：Paper RCON `xrwarp send` 三条命令输出；成功提交行以服务端日志 `[XrWarp] 已把 R23FinalPaper 提交传送到 server-2` 为准。
- `paper26.4-2.3.1-thirdparty-diagnostic.log`：同测试服加载 CMI、CMILib、LuckPerms、Vault、Multiverse-Core、PacketEvents 时的诊断日志（含第三方旧命令节点触发的 `Invalid argument type: string()` 堆栈）；只作第三方冲突诊断，不作为最终验收证据。
- `folia26.3-2.3.1-server.log`：Folia 26.3-8-ver/26.3.x@7337820 完整服务端日志（XrWarp 2.3.1 + H2，superflat 测试世界；含启动、两个新账号首登、管理命令、`/xrwarp rtp`、`/xw rtp`、`kick` 重进、跨服 send、正常停服）。
- `folia26.3-2.3.1-client-chat.log`：Folia 26.3 真实客户端聊天栏完整摘录（两次会话拼接）。
- `folia26.3-2.3.1-rcon-send.txt`：Folia RCON `xrwarp send` 三条命令输出；成功提交行以服务端日志 `[XrWarp] 已把 R23FinalFolia 提交传送到 server-2` 为准。

## 真实数据库（MySQL 8.4.7 / MariaDB 10.11.5）

- `mysql-2.3.1-server.log` / `mysql-2.3.1-client-chat.log` / `mysql-2.3.1-rcon.txt`：MySQL 8.4.7（3308，库 `xrwarp_live`）Paper 26.4 实服启动、新账号 `DBMysql03` 首登、`send` 成功/拒绝与正常停服日志。
- `maria-2.3.1-server.log` / `maria-2.3.1-client-chat.log` / `maria-2.3.1-rcon.txt`：MariaDB 10.11.5（3307，库 `xrwarp_live`）对应日志，新账号 `DBMaria01`。
- `mysql-mariadb-2.3.1-db-query.txt`：两库 `xrwarp_first_join` 与 `xrwarp_transfers` 实查结果（含 MariaDB `detail` 列 UTF-8 HEX 校验）。

## 真实领地插件（Paper 26.4）

- `lands-2.3.1-{server,client-chat}.log` / `lands-2.3.1-rcon.txt`：Lands 9.3.0 + `LandOp01`，领地内拒绝（`领地=19`）、创建领地前后对照。
- `towny-2.3.1-{server,client-chat}.log` / `towny-2.3.1-rcon.txt`：Towny 0.103.2.0 + `TownOp01`，Haven 领地内拒绝/默认出生点回退，中心移城外后 RTP 成功 `(81,76)`。
- `worldguard-2.3.1-{server,client-chat}.log` / `worldguard-2.3.1-rcon.txt`：WorldGuard 7.0.22 + WorldEdit 7.4.7-beta-01 + `WGGuard01`，`block-all` 区域内拒绝（`领地=19`）、区域外成功 `(81,84)`；对应 `WorldGuardProvider` `Extent` 构造器反射修复。

## 长时高负载压测（10 分钟 / 120 采样）

- `load-paper26.4-2.3.1-samples.csv`：120 个采样点（t=0..595s，每 5 秒）的 TPS/MSPT/RSS/线程/FD/点池计数。
- `load-paper26.4-2.3.1-summary.txt`：指标汇总与修复说明（队列满丢弃由 `OTHER` 改为 `PRESSURE` 后干净重跑）。
- `load-paper26.4-2.3.1-console.log`：压测服 Paper 完整控制台日志（脱敏），系统失败告警 0 条、XrWarp 异常 0 条。
- `load-paper26.4-2.3.1-rcon-raw.log`：每 12 个样本采集一次的 RCON 原始输出（tps/mspt/rtpstats/pool）。
- `load-paper26.4-2.3.1-script.py`：压测采样脚本（RCON 批量发命令并写 CSV）。

测试配置差异（仓库 `src/main/resources/config.yml` 未修改）：

- Paper 26.4：仓库默认配置 + `cross-server.enabled: true` + `cross-server.allowed-servers: [server-2]` + 测试用额外区域 `nether_test`（`world_nether`）与 `end_test`（`world_the_end`）；`data/` 为全新目录。
- Folia 26.3：测试世界为 superflat，临时 `search.min-y: -64`、`join.min-y: -64`；同样启用跨服并只允许 `server-2`；`data/` 为全新目录。
- 领地三服：临时 `pool.enabled=false`、`claims.require-provider=true`、主世界中心为目标领地中心/城外、`min-y=-64..100`、`cooldown=0`。
- 压测服：superflat、`difficulty peaceful`、view-distance=4、H2 `auto-server=false`、跨服/Redis/领地 provider/动画关闭、点池 `target-size=4 / max-in-flight=12 / refill-interval-ticks=20`。
- 最终 Paper 轮次有意只保留 XrWarp 与 PacketEvents，以排除 CMI/LuckPerms 等第三方旧命令节点对 Paper 26.x 命令树同步的干扰；对应诊断见 `paper26.4-2.3.1-thirdparty-diagnostic.log` 与 `VERIFICATION.md` 第 4 节。