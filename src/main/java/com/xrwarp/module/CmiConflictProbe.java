package com.xrwarp.module;

import com.xrwarp.util.CatchLog;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.util.logging.Logger;

/** CMI 首次出生冲突探测：只在启动 IO 线程读文件，服务器线程只消费不可变结果。 */
final class CmiConflictProbe {

    private CmiConflictProbe() {
    }

    static FirstJoinService.CmiConflict probe(Plugin plugin, boolean cmiInstalled) {
        if (!cmiInstalled || plugin == null || plugin.getDataFolder() == null
                || plugin.getDataFolder().getParentFile() == null) {
            return FirstJoinService.CmiConflict.none();
        }
        boolean firstSpawn = false;
        boolean spawnOnJoin = false;
        try {
            File file = new File(plugin.getDataFolder().getParentFile(), "CMI/config.yml");
            if (file.isFile()) {
                YamlConfiguration cmi = YamlConfiguration.loadConfiguration(file);
                firstSpawn = cmi.getBoolean("Spawn.FirstSpawn.Use", false);
                spawnOnJoin = cmi.getBoolean("Spawn.SpawnOnJoin", false);
            }
        } catch (RuntimeException | LinkageError suppressedError) {
            CatchLog.suppressed("CmiConflictProbe", "可选兼容或清理路径", suppressedError);
        }
        return new FirstJoinService.CmiConflict(true, firstSpawn, spawnOnJoin);
    }

    static void log(Logger logger, boolean joinEnabled, FirstJoinService.CmiConflict conflict) {
        if (logger == null || !joinEnabled || conflict == null || !conflict.installed()) return;
        boolean firstSpawn = conflict.firstSpawn();
        boolean spawnOnJoin = conflict.spawnOnJoin();
        if (firstSpawn || spawnOnJoin) {
            logger.warning("检测到 CMI 首次出生配置：Spawn.FirstSpawn.Use=" + firstSpawn
                    + "，Spawn.SpawnOnJoin=" + spawnOnJoin
                    + "。建议关闭这两项，只保留 XrWarp 负责首次落点；若实测仍出现"
                    + "“先落地再被 CMI 传送”，请关闭对应项后重启。");
        } else {
            logger.info("检测到 CMI：首次出生配置未开启冲突；床/重生锚/CMI 后续设置的重生点优先，退服重进由服务端 last location 处理。");
        }
    }
}
