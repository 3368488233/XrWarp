package com.xrwarp.random;

import com.xrwarp.config.XrConfig;
import com.xrwarp.scheduler.SchedulerAdapter;
import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.TestSupport;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P0-03：严格区块 owner 假体下，5x5 边界坐标检查只允许在对应区块线程读方块；
 * 取消/超时路径必须释放票据且幂等完成 Future。
 */
public final class FoliaRegionOwnershipTest {

    @Test
    void thousandBoundaryChecksNeverReadCrossRegionAndReleaseLeases() throws Exception {
        BukkitBootstrap.install();
        OwnedWorld own = new OwnedWorld();
        XrConfig config = TestSupport.config(TestSupport.defaultYaml()).config();
        SafetyGate gate = new SafetyGate(config);
        OwnedScheduler scheduler = new OwnedScheduler(own);
        try {
            for (int i = 0; i < 1000; i++) {
                int boundary = (i % 5) * 16;
                int x = boundary + ((i % 3) == 0 ? -1 : (i % 3 == 1 ? 15 : 16));
                int z = ((i / 5) % 5) * 16 + (i % 2 == 0 ? 15 : -2);
                SafetyGate.LocalCheck check = gate.inspectLocalAsync(
                        own.world, x, z, -64, 320, scheduler)
                        .get(2, TimeUnit.SECONDS);
                assertTrue(check.safe(), "边界检查应成功: " + x + "," + z);
                assertEquals(64, check.groundY());
            }
            assertEquals(0, own.violations.get(), "任何线程都不能读取非所属区块方块/高度图");
            assertTrue(own.violationMessages.isEmpty(), own.violationMessages.toString());
            assertTrue(own.leaseReleaseCount.get() > 0, "应实际获取并释放区块票据");
            assertEquals(0, own.activeLeases(), "检查完成后不得残留区块票据");
        } finally {
            scheduler.close();
        }
    }

    @Test
    void cancelReleasesLeasesAndLateTasksDoNotReadBlocks() throws Exception {
        BukkitBootstrap.install();
        OwnedWorld own = new OwnedWorld();
        XrConfig config = TestSupport.config(TestSupport.defaultYaml()).config();
        SafetyGate gate = new SafetyGate(config);
        OwnedScheduler scheduler = new OwnedScheduler(own);
        try {
            scheduler.pause();
            CompletableFuture<SafetyGate.LocalCheck> future = gate.inspectLocalAsync(
                    own.world, 15, 15, -64, 320, scheduler);
            assertEquals(1, own.activeLeases(), "中心区块票据应在调度前持有");
            assertTrue(future.cancel(true));
            assertEquals(0, own.activeLeases(), "取消必须立即释放所有票据");
            scheduler.resume();
            Thread.sleep(80);
            assertEquals(0, own.violations.get());
            assertEquals(0, own.activeLeases());
            assertTrue(future.isCancelled());
        } finally {
            scheduler.close();
        }
    }

    private static final class OwnedWorld {
        final World world;
        final ThreadLocal<String> owner = new ThreadLocal<>();
        final AtomicInteger violations = new AtomicInteger();
        final CopyOnWriteArrayList<String> violationMessages = new CopyOnWriteArrayList<>();
        final Map<String, Integer> leases = new ConcurrentHashMap<>();
        final AtomicInteger leaseReleaseCount = new AtomicInteger();

        OwnedWorld() {
            WorldBorder border = (WorldBorder) Proxy.newProxyInstance(
                    WorldBorder.class.getClassLoader(), new Class<?>[]{WorldBorder.class},
                    (p, m, a) -> switch (m.getName()) {
                        case "getCenter" -> new Location(null, 0, 0, 0);
                        case "getSize" -> 60_000_000.0;
                        default -> null;
                    });
            world = (World) Proxy.newProxyInstance(World.class.getClassLoader(),
                    new Class<?>[]{World.class}, (p, m, a) -> switch (m.getName()) {
                        case "getName" -> "world";
                        case "getMinHeight" -> -64;
                        case "getMaxHeight" -> 320;
                        case "getEnvironment" -> World.Environment.NORMAL;
                        case "getWorldBorder" -> border;
                        case "isChunkLoaded" -> true;
                        case "getHighestBlockYAt" -> {
                            checkOwner((int) a[0], (int) a[1]);
                            yield 64;
                        }
                        case "getBlockAt" -> {
                            int x = (int) a[0];
                            int y = (int) a[1];
                            int z = (int) a[2];
                            checkOwner(x, z);
                            yield block(x, y, z);
                        }
                        case "toString" -> "OwnedWorld";
                        case "hashCode" -> System.identityHashCode(p);
                        case "equals" -> p == a[0];
                        default -> null;
                    });
        }

        void checkOwner(int x, int z) {
            String need = key(x >> 4, z >> 4);
            String got = owner.get();
            if (!need.equals(got)) {
                violations.incrementAndGet();
                violationMessages.add("x=" + x + ",z=" + z + " need=" + need + " got=" + got
                        + " thread=" + Thread.currentThread().getName());
            }
        }

        static String key(int cx, int cz) {
            return cx + ":" + cz;
        }

        int activeLeases() {
            return leases.values().stream().mapToInt(Integer::intValue).sum();
        }

        static Block block(int x, int y, int z) {
            boolean stone = y <= 64;
            Material type = stone ? Material.STONE : Material.AIR;
            return (Block) Proxy.newProxyInstance(Block.class.getClassLoader(),
                    new Class<?>[]{Block.class}, (p, m, a) -> switch (m.getName()) {
                        case "getType" -> type;
                        case "isPassable" -> !stone;
                        case "isEmpty" -> !stone;
                        case "isLiquid" -> false;
                        case "getX" -> x;
                        case "getY" -> y;
                        case "getZ" -> z;
                        case "getLocation" -> new Location(null, x, y, z);
                        case "toString" -> "OwnedBlock";
                        case "hashCode" -> System.identityHashCode(p);
                        case "equals" -> p == a[0];
                        default -> null;
                    });
        }
    }

    private static final class OwnedScheduler implements SchedulerAdapter {
        final OwnedWorld own;
        final ExecutorService pool = Executors.newFixedThreadPool(4, r -> {
            Thread t = new Thread(r, "Folia-Region-Test");
            t.setDaemon(true);
            return t;
        });
        volatile boolean paused;
        final Object gateLock = new Object();
        final CopyOnWriteArrayList<Runnable> pending = new CopyOnWriteArrayList<>();

        OwnedScheduler(OwnedWorld own) {
            this.own = own;
        }

        void pause() {
            paused = true;
        }

        void resume() {
            paused = false;
            for (Runnable r : pending) pool.execute(r);
            pending.clear();
        }

        void close() {
            pool.shutdownNow();
        }

        @Override
        public void runAtChunk(World world, int chunkX, int chunkZ, Runnable runnable) {
            String expected = OwnedWorld.key(chunkX, chunkZ);
            Runnable task = () -> {
                own.owner.set(expected);
                try {
                    runnable.run();
                } finally {
                    own.owner.remove();
                }
            };
            synchronized (gateLock) {
                if (paused) {
                    pending.add(task);
                } else {
                    pool.execute(task);
                }
            }
        }

        @Override
        public boolean holdChunkTicket(World world, int chunkX, int chunkZ) {
            own.leases.merge(OwnedWorld.key(chunkX, chunkZ), 1, Integer::sum);
            return true;
        }

        @Override
        public void releaseChunkTicket(World world, int chunkX, int chunkZ) {
            String key = OwnedWorld.key(chunkX, chunkZ);
            own.leases.computeIfPresent(key, (k, v) -> v <= 1 ? null : v - 1);
            own.leaseReleaseCount.incrementAndGet();
        }

        @Override public boolean isFolia() { return true; }
        @Override public void runGlobal(Runnable r) { pool.execute(r); }
        @Override public void runAtEntity(Player p, Runnable r) { pool.execute(r); }
        @Override public void runAtEntityLater(Player p, Runnable r, long d) { pool.execute(r); }
        @Override public void runAsync(Runnable r) { pool.execute(r); }
        @Override public void runLater(Runnable r, long d) { pool.execute(r); }
        @Override public Runnable runTimer(Runnable r, long d, long p) { return () -> { }; }
        @Override public void shutdown() { close(); }
    }
}
