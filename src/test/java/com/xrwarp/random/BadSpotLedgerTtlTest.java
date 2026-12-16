package com.xrwarp.random;

import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** BadSpotLedger TTL 过期、清理节流、脏写盘和并发读写的回归。 */
public final class BadSpotLedgerTtlTest {

    @Test
    void ttlExpiresAndCleanupRemovesEntries() throws Exception {
        Path dir = Files.createTempDirectory("xrwarp-ledger-ttl");
        BadSpotLedger ledger = new BadSpotLedger(fakePlugin(dir.toFile()));
        ledger.markBad("world", 16, 32, 1);
        assertTrue(ledger.isBad("world", 16, 32));
        Thread.sleep(1150);
        assertFalse(ledger.isBad("world", 16, 32), "TTL 到期后必须拒绝并删除记录");
        assertEquals(0, ledger.size());

        ledger.markBad("world", 1, 1, 1);
        ledger.markBad("world", 2, 2, 3600);
        Thread.sleep(1100);
        ledger.cleanup();
        assertEquals(1, ledger.size());
        assertTrue(ledger.isBad("world", 2, 2));

        ledger.markBad("world", 3, 3, 0);
        ledger.markBad("world", 4, 4, -5);
        assertEquals(1, ledger.size(), "ttl<=0 不记录");
        ledger.saveIfDirty(0);
        assertTrue(Files.isRegularFile(dir.resolve("badspots.tsv")));
        ledger.saveIfDirty(60_000);
    }

    @Test
    void concurrentMarkAndQueryStaysConsistent() throws Exception {
        Path dir = Files.createTempDirectory("xrwarp-ledger-concurrent");
        BadSpotLedger ledger = new BadSpotLedger(fakePlugin(dir.toFile()));
        int threads = 8;
        int perThread = 300;
        Thread[] pool = new Thread[threads];
        for (int t = 0; t < threads; t++) {
            final int id = t;
            pool[t] = new Thread(() -> {
                for (int i = 0; i < perThread; i++) {
                    int x = (id * perThread + i) * 16;
                    ledger.markBad("world" + (i % 3), x, x, i % 4 == 0 ? 30 : 3600);
                    ledger.isBad("world" + (i % 3), x, x);
                }
            });
        }
        for (Thread thread : pool) thread.start();
        for (Thread thread : pool) thread.join(10_000);
        assertEquals(threads * perThread, ledger.size());
        ledger.cleanupIfDue(1000);
        ledger.cleanupIfDue(1000);
        ledger.save();
        BadSpotLedger loaded = new BadSpotLedger(fakePlugin(dir.toFile()));
        assertTrue(loaded.load());
        assertEquals(threads * perThread, loaded.size());
    }

    private static Plugin fakePlugin(File dataFolder) {
        Logger logger = Logger.getLogger("XrWarpLedgerTtlTest");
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
}
