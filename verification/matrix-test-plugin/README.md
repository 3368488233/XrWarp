# MatrixGrant（仅验收测试用，不进入发布 JAR）

`run-server-matrix.sh` 使用的极小测试桥插件，仅负责两件事：

1. 读取 `plugins/MatrixGrant/grant.txt`，通过 Bukkit `PermissionAttachment` 为指定在线玩家显式授予 `xrwarp.crossserver`，用于真实验收“未授权 OP 被拒绝 / 显式授予后 `/xrwarp send` 成功”。它不修改任何 XrWarp 代码或配置文件，也不替代真实权限插件。另支持写入 `plugins/MatrixGrant/tp.txt`（`玩家|世界名|X|Y|Z`）在玩家实体线程调用 `teleportAsync(target, PLUGIN)`，用于 Folia 26.3 无头机器人跨世界验收及按世界首次进入 watchdog 场景。
2. 在 `PlayerJoinEvent`、`PlayerTeleportEvent`、`PlayerMoveEvent` 与 `XrWarpPostTeleportEvent` 中记录玩家实际坐标到 `plugins/MatrixGrant/events.log`，供 Folia 26.3 控制台没有 `/data` 查询时核对 RTP 前后位置。

`plugin.yml` 声明 `depend: [XrWarp]` 与 `folia-supported: true`，没有注册任何命令，避免 Paper/Folia 旧命令节点序列化噪声。

源码见 `src/matrix/MatrixGrantPlugin.java`；`MatrixGrant.jar` 约 4 KB（4122 字节），仅随验证脚本加载到临时测试服副本，不进入 `XrWarp-2.3.1.jar` 与 Release 资产。
