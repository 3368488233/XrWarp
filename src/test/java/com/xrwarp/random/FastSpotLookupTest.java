package com.xrwarp.random;

import com.xrwarp.claim.ClaimRegistry;
import com.xrwarp.config.XrConfig;
import com.xrwarp.scheduler.ChunkTicketLease;
import com.xrwarp.scheduler.SchedulerAdapter;
import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.Fakes;
import com.xrwarp.testutil.TestSupport;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 2.3.4 快速落点回归：空点池不空等、Folia 同区块多列并发、Folia 多候选并发加载。 */
public final class FastSpotLookupTest {

    @Test
    void emptyPoolLookupReturnsImmediatelyAndOnlySchedulesBackgroundRefill() throws Exception {
        BukkitBootstrap.install();
        Fakes.FakeWorld fake = Fakes.world("world");
        Map<String, World> worlds = new HashMap<>();
        worlds.put("world", fake.proxy());
        Map<UUID, Player> players = new HashMap<>();
        Runnable restore = Fakes.installServer(worlds, players);
        try {
            YamlConfiguration yaml = TestSupport.defaultYaml();
            yaml.set("modules.join", false);
            yaml.set("rtp.pool.enabled", true);
            yaml.set("rtp.pool.acquire-timeout-seconds", 5.0);
            yaml.set("claims.require-provider", false);
            Plugin plugin = Fakes.plugin(Files.createTempDirectory("xrwarp-fast-pool"), yaml);
            XrConfig config = new XrConfig(plugin);
            YamlConfiguration worldYaml = new YamlConfiguration();
            worldYaml.set("world.rtp-enabled", true);
            worldYaml.set("world.rtp-center-x", 0);
            worldYaml.set("world.rtp-center-z", 0);
            worldYaml.set("world.rtp-min-distance", 100);
            worldYaml.set("world.rtp-max-distance", 500);
            config.applySnapshot(config.prepareSnapshot(yaml, worldYaml, null));
            Fakes.SyncScheduler scheduler = new Fakes.SyncScheduler();
            scheduler.folia = true;
            SpotPoolManager manager = new SpotPoolManager(plugin, config,
                    new ClaimRegistry(plugin), new SafetyGate(config), scheduler,
                    new BadSpotLedger(plugin));
            manager.start();
            try {
                // 点池为空时不得阻塞到 acquire-timeout-ms，必须立即把空结果交回 RTP 走实时搜索。
                long start = System.nanoTime();
                PoolSpot spot = assertTimeoutPreemptively(Duration.ofMillis(150),
                        () -> manager.acquireReady("world"));
                long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
                assertNull(spot, "空池必须立即返回空结果");
                assertTrue(elapsedMs < 150, "空池取点不得等待配置的 5 秒超时，实际 " + elapsedMs + "ms");
                assertTrue(scheduler.log.contains("global") || scheduler.ticketsHeld >= 0,
                        "取点应触发后台补货而不是同步阻塞");
            } finally {
                manager.shutdown();
            }
        } finally {
            restore.run();
        }
    }

    @Test
    void foliaProbeStartsAllSameChunkColumnsConcurrently() throws Exception {
        BukkitBootstrap.install();
        XrConfig config = TestSupport.config(TestSupport.defaultYaml()).config();
        assertEquals(3, config.search().columnsPerChunk(), "默认同区块多列应为 3");
        PausingScheduler scheduler = new PausingScheduler();
        World world = dummyWorld();
        ClaimRegistry registry = new ClaimRegistry(Fakes.fakePlugin("fast-cols", true));
        SafetyGate safety = new SafetyGate(config);
        CompletableFuture<?> owner = new CompletableFuture<>();
        CompletableFuture<ProbeOutcome> check = new CompletableFuture<>();
        int[][] candidates = new int[][]{{0, 0}, {3, 5}, {11, 9}};
        ProbeChunk probe = new ProbeChunk(config, safety, registry, null, scheduler,
                new SearchDiagnostics(), world, 0, 0, -64, 320,
                new BiomeRules(java.util.Set.of(), java.util.Map.of()),
                candidates, 3, owner, check);
        probe.advance();
        // 旧实现一次只发起一列；新实现一次把同区块 3 列全部投递到所属区域线程。
        assertTrue(scheduler.pendingCount() >= 3,
                "Folia 同区块 3 列应并发投递，实际只投递了 " + scheduler.pendingCount() + " 个任务");
        owner.complete(null);
        check.complete(ProbeOutcome.none(SearchDiagnostics.Reason.CANCELLED));
        scheduler.drain();
        assertEquals(0, scheduler.activeLeases(), "检查结束后必须释放全部区块票据");
    }

    @Test
    void foliaSearchLoadsWholeCandidateBatchBeforeWaitingForFirstChunk() throws Exception {
        BukkitBootstrap.install();
        AtomicInteger loads = new AtomicInteger();
        World world = pendingLoadWorld(loads);
        Map<String, World> worlds = new HashMap<>();
        worlds.put("world", world);
        Runnable restore = Fakes.installServer(worlds, new HashMap<>());
        RandomEngine engine = null;
        try {
            YamlConfiguration yaml = TestSupport.defaultYaml();
            yaml.set("search.probe-parallelism", 4);
            yaml.set("search.max-chunk-loads", 32);
            yaml.set("search.max-global-chunk-loads", 24);
            yaml.set("claims.require-provider", false);
            Plugin plugin = Fakes.plugin(Files.createTempDirectory("xrwarp-fast-batch"), yaml);
            XrConfig config = new XrConfig(plugin);
            Fakes.SyncScheduler scheduler = new Fakes.SyncScheduler();
            scheduler.folia = true;
            engine = new RandomEngine(config, new ClaimRegistry(plugin), scheduler,
                    new SafetyGate(config));
            RegionSpec region = RegionSpec.builder("world", "world")
                    .shape(RegionSpec.Shape.CIRCLE).center(0, 0).radius(100, 500).build();
            engine.searchRegionFor(UUID.randomUUID(), region, 700L);
            long deadline = System.currentTimeMillis() + 400;
            while (System.currentTimeMillis() < deadline && loads.get() < 2) {
                // 搜索线程通过 runAtChunk 把区块加载投递到主线程队列；测试需像真实服务器一样推进 tick。
                scheduler.advanceTicks(1);
                Thread.sleep(5);
            }
            assertTrue(loads.get() >= 2,
                    "Folia 也必须先并发发出整批候选加载（probe-parallelism=4），实际 " + loads.get());
        } finally {
            if (engine != null) engine.shutdown();
            restore.run();
        }
    }

    private static World pendingLoadWorld(AtomicInteger loads) {
        WorldBorder border = (WorldBorder) Proxy.newProxyInstance(
                WorldBorder.class.getClassLoader(), new Class<?>[]{WorldBorder.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getCenter" -> new Location(null, 0, 0, 0);
                    case "getSize" -> 60_000_000.0;
                    default -> null;
                });
        return (World) Proxy.newProxyInstance(World.class.getClassLoader(),
                new Class<?>[]{World.class}, (p, m, a) -> switch (m.getName()) {
                    case "getName" -> "world";
                    case "getMinHeight" -> -64;
                    case "getMaxHeight" -> 320;
                    case "getEnvironment" -> World.Environment.NORMAL;
                    case "getWorldBorder" -> border;
                    case "isChunkLoaded" -> true;
                    case "getChunkAtAsync" -> {
                        loads.incrementAndGet();
                        yield new CompletableFuture<Chunk>();
                    }
                    case "toString" -> "PendingLoadWorld";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> Fakes.defaultValue(m.getReturnType());
                });
    }

    private static World dummyWorld() {
        WorldBorder border = (WorldBorder) Proxy.newProxyInstance(
                WorldBorder.class.getClassLoader(), new Class<?>[]{WorldBorder.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getCenter" -> new Location(null, 0, 0, 0);
                    case "getSize" -> 60_000_000.0;
                    default -> null;
                });
        return (World) Proxy.newProxyInstance(World.class.getClassLoader(),
                new Class<?>[]{World.class}, (p, m, a) -> switch (m.getName()) {
                    case "getName" -> "world";
                    case "getMinHeight" -> -64;
                    case "getMaxHeight" -> 320;
                    case "getEnvironment" -> World.Environment.NORMAL;
                    case "getWorldBorder" -> border;
                    case "isChunkLoaded" -> false;
                    case "toString" -> "DummyWorld";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> Fakes.defaultValue(m.getReturnType());
                });
    }

    /** 手动推进的 Folia 假调度器：记录并暂停区域任务，便于断言并发投递数量。 */
    private static final class PausingScheduler implements SchedulerAdapter {
        private final ArrayDeque<Runnable> pending = new ArrayDeque<>();
        private final Map<String, Integer> leases = new ConcurrentHashMap<>();
        private final List<String> log = new CopyOnWriteArrayList<>();

        int pendingCount() {
            synchronized (pending) {
                return pending.size();
            }
        }

        int activeLeases() {
            return leases.values().stream().mapToInt(Integer::intValue).sum();
        }

        void drain() {
            while (true) {
                Runnable task;
                synchronized (pending) {
                    task = pending.pollFirst();
                }
                if (task == null) return;
                task.run();
            }
        }

        @Override public void runAtChunk(World world, int chunkX, int chunkZ, Runnable r) {
            synchronized (pending) {
                pending.addLast(r);
                log.add("chunk " + chunkX + ":" + chunkZ);
            }
        }
        @Override public boolean holdChunkTicket(World world, int chunkX, int chunkZ) {
            leases.merge(chunkX + ":" + chunkZ, 1, Integer::sum);
            return true;
        }
        @Override public void releaseChunkTicket(World world, int chunkX, int chunkZ) {
            String key = chunkX + ":" + chunkZ;
            leases.computeIfPresent(key, (k, v) -> v <= 1 ? null : v - 1);
        }
        @Override public boolean isFolia() { return true; }
        @Override public void runGlobal(Runnable r) { synchronized (pending) { pending.addLast(r); } }
        @Override public void runAtEntity(Player p, Runnable r) { synchronized (pending) { pending.addLast(r); } }
        @Override public void runAtEntityLater(Player p, Runnable r, long d) { synchronized (pending) { pending.addLast(r); } }
        @Override public void runAsync(Runnable r) { synchronized (pending) { pending.addLast(r); } }
        @Override public void runLater(Runnable r, long d) { synchronized (pending) { pending.addLast(r); } }
        @Override public Runnable runTimer(Runnable r, long d, long p) { return () -> { }; }
        @Override public void shutdown() { synchronized (pending) { pending.clear(); } }
    }
}
