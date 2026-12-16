# 实机日志归档说明

采集日期：2026-12-16（UTC+8）。被测包：代码提交 `60d9b15` 的 JDK 21 `mvn -o -B verify` 产物 `XrWarp-2.2.0.jar`（之后的 `dc69ead` 仅修测试源码，不改插件运行代码）。服务端均使用 Java 25 运行，插件字节码为 Java 17。

脱敏规则：去除 ANSI 控制符；绝对路径替换为 `<server264>`、`<folia>`、`<home>`；回环地址替换为 `<loopback>`，监听地址替换为 `<bind-all>`；玩家 UUID 替换为 `<uuid>`；玩家连接端口替换为 `<port>`。日志未包含密码、令牌或外部网络地址；测试账号名保留以便对照用例。

- `paper26.4-server.log`：Paper 26.4-53-main@e19204b 完整服务端日志（含启动、首登、`/xrwarp rtp`、退服重进、跨服 send 成功与两条拒绝、正常停服）。
- `paper26.4-client-chat.log`：Paper 26.4 真实客户端聊天栏摘录（含首次进服欢迎语与 RTP 成功坐标）。
- `paper26.4-alias-excerpt.log`：较早同环境测试轮次的 `/xw rtp` 别名执行与成功聊天摘录（脱敏节选）。
- `paper26.4-rcon-send.txt`：Paper RCON `xrwarp send` 三条命令输出；成功提交行以服务端日志 `[XrWarp] 已把 Stage4PaperFinal 提交传送到 server-2` 为准。
- `folia26.3-server.log`：Folia 26.3-8-ver/26.3.x@7337820 完整服务端日志（含启动、首登、点池 RTP 后重进位置、跨服 send 成功与拒绝、reload 与停服）。
- `folia26.3-client-chat.log`：Folia 26.3 真实客户端聊天栏摘录（点池关闭并 reload 后的实时搜索回退成功消息）。
- `folia26.3-rcon-send.txt`：Folia RCON `xrwarp send` 三条命令输出；成功提交行以服务端日志 `[XrWarp] 已把 Stage4Folia2 提交传送到 server-2` 为准。

测试配置差异（仓库 `src/main/resources/config.yml` 未修改）：

- Paper 26.4：仓库默认配置 + `cross-server.enabled: true` + `cross-server.allowed-servers: [server-2]`。
- Folia 26.3：测试世界为 superflat，临时 `search.min-y: -64`、`join.min-y: -64`；同样启用跨服并只允许 `server-2`；点池验证后通过 `xrwarpadmin reload` 临时设 `pool.enabled: false` 测实时搜索回退。
- Folia 使用全新 `plugins/XrWarp/data` 目录；旧 2.1.0 H2 数据目录因旧 shade 重定位类名不兼容，已另行备份而未复用。
