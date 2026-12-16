package com.xrwarp.random;

import org.junit.jupiter.api.Test;

import com.xrwarp.random.BadSpotLedger;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Logger;

/** 坏点记忆落盘/读取/世界名含竖线/过期语义的纯 Java 测试。 */
public final class LedgerTest {
    private static int passed;
    private static int failed;

    @Test
    void run() throws Exception {
        Path dir = Files.createTempDirectory("xrwarp-ledger-test");
        Plugin plugin = fakePlugin(dir.toFile());
        BadSpotLedger ledger = new BadSpotLedger(plugin);
        ledger.markBad("world|nether", 100, 100, 3600);
        ledger.markBad("world", 200, 200, 3600);
        check("标记后命中", ledger.isBad("world|nether", 100, 100));
        check("不同区块不命中", !ledger.isBad("world", 100, 100));
        ledger.save();

        BadSpotLedger loaded = new BadSpotLedger(plugin);
        loaded.load();
        check("重启后世界名含竖线仍可读", loaded.isBad("world|nether", 100, 100));
        check("重启后普通世界可读", loaded.isBad("world", 200, 200));
        check("坏点数量正确", loaded.size() == 2);

        BadSpotLedger expired = new BadSpotLedger(plugin);
        expired.markBad("world", 0, 0, 0);
        check("ttl<=0 不记录", !expired.isBad("world", 0, 0));

        System.out.println("通过 " + passed + " 项，失败 " + failed + " 项");
    }

    private static Plugin fakePlugin(File dataFolder) {
        Logger logger = Logger.getLogger("XrWarpLedgerTest");
        return (Plugin) Proxy.newProxyInstance(Plugin.class.getClassLoader(), new Class<?>[]{Plugin.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getDataFolder" -> dataFolder;
                    case "getLogger" -> logger;
                    case "getName" -> "XrWarpTest";
                    case "toString" -> "XrWarpTestPlugin";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> null;
                });
    }

    private static void check(String name, boolean ok) {
        if (!ok) {
            throw new AssertionError(name);
        }
        passed++;
        System.out.println("[通过] " + name);
    }
}
