# 实机日志归档说明

采集日期：2026-12-17（UTC+8）。被测包：XrWarp 2.3.1 的实机测试二进制 `XrWarp-2.3.1.jar`，SHA-256 `f44d260a66ac1688a504050e84cbc61963e25a9629a370368fc648fe7847d8f6`（与最终 JDK 17/21 `clean verify` 重建产物全部 3306 个 zip 条目内容逐一相同，仅 zip 时间戳不同）。服务端均使用 Java 25 运行，插件字节码为 Java 17。

脱敏规则：绝对路径替换为 `<server264>`、`<folia>`、`<home>`；回环地址替换为 `<loopback>`，玩家连接端口替换为 `<port>`；玩家 UUID 替换为 `<uuid>`。日志未包含密码、令牌或外部网络地址；测试账号名保留以便对照用例。

- `verify-2.3.1-jdk17.log` / `verify-2.3.1-jdk21.log`：JDK 17 与 JDK 21 本地 `mvn -o -B clean verify` 完整输出（27 测试类 / 60 测试通过，4 个 JaCoCo 门槛通过，BUILD SUCCESS；绝对路径脱敏为 `<repo>`/`<m2>`/`<home>`）。
- `paper26.4-2.3.1-server.log`：Paper 26.4-53-main@e19204b 完整服务端日志（干净环境仅 XrWarp 2.3.1 + PacketEvents 2.15.1 + H2；含启动、空闲后首登、`op`、管理命令、主世界/下界/末地 RTP、`kick` 重进、跨服 send、正常停服）。
- `paper26.4-2.3.1-client-chat.log`：Paper 26.4 真实客户端聊天栏完整摘录（两次会话拼接：首登与管理命令、RTP 与世界/维度消息、重进）。
- `paper26.4-2.3.1-rcon-send.txt`：Paper RCON `xrwarp send` 三条命令输出；成功提交行以服务端日志 `[XrWarp] 已把 R23FinalPaper 提交传送到 server-2` 为准。
- `paper26.4-2.3.1-thirdparty-diagnostic.log`：同测试服加载 CMI、CMILib、LuckPerms、Vault、Multiverse-Core、PacketEvents 时的诊断日志（含第三方旧命令节点触发的 `Invalid argument type: string()` 堆栈）；只作第三方冲突诊断，不作为最终验收证据。
- `folia26.3-2.3.1-server.log`：Folia 26.3-8-ver/26.3.x@7337820 完整服务端日志（XrWarp 2.3.1 + H2，superflat 测试世界；含启动、两个新账号首登、管理命令、`/xrwarp rtp`、`/xw rtp`、`kick` 重进、跨服 send、正常停服）。
- `folia26.3-2.3.1-client-chat.log`：Folia 26.3 真实客户端聊天栏完整摘录（两次会话拼接）。
- `folia26.3-2.3.1-rcon-send.txt`：Folia RCON `xrwarp send` 三条命令输出；成功提交行以服务端日志 `[XrWarp] 已把 R23FinalFolia 提交传送到 server-2` 为准。

测试配置差异（仓库 `src/main/resources/config.yml` 未修改）：

- Paper 26.4：仓库默认配置 + `cross-server.enabled: true` + `cross-server.allowed-servers: [server-2]` + 测试用额外区域 `nether_test`（`world_nether`）与 `end_test`（`world_the_end`）；`data/` 为全新目录。
- Folia 26.3：测试世界为 superflat，临时 `search.min-y: -64`、`join.min-y: -64`；同样启用跨服并只允许 `server-2`；`data/` 为全新目录。
- 最终 Paper 轮次有意只保留 XrWarp 与 PacketEvents，以排除 CMI/LuckPerms 等第三方旧命令节点对 Paper 26.x 命令树同步的干扰；对应诊断见 `paper26.4-2.3.1-thirdparty-diagnostic.log` 与 `VERIFICATION.md` 第 4 节。
