package com.xrwarp.random;

import com.xrwarp.claim.ClaimRegistry;
import com.xrwarp.config.XrConfig;
import com.xrwarp.scheduler.SchedulerAdapter;
import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.Fakes;
import com.xrwarp.testutil.TestSupport;
import org.bukkit.World;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P3-2 / P2-5 行为探针：异步登录路径零 Bukkit.getWorld，确认任务经全局线程→区域线程执行。 */
public final class AsyncWorldLookupProbeTest {

    @Test
    void asyncConfirmNeverCallsBukkitGetWorldAndDispatchesThroughGlobalThenRegion() throws Exception {
        BukkitBootstrap.install();
        Fakes.FakeWorld world = Fakes.world("world");
        List<String> asyncServerCalls = new CopyOnWriteArrayList<>();
        Runnable restore = Fakes.installServer(Map.of("world", world.proxy()), Map.of(),
                Map.of(), null, () -> !Thread.currentThread().getName().equals("XrWarp-Async-Probe"),
                (method, thread) -> {
                    if ("XrWarp-Async-Probe".equals(thread)) {
                        asyncServerCalls.add(method + "@" + thread);
                    }
                });
        ExecutorService global = Executors.newSingleThreadExecutor(r -> daemon("XrWarp-Global-Probe", r));
        ExecutorService region = Executors.newSingleThreadExecutor(r -> daemon("XrWarp-Region-Probe", r));
        ExecutorService io = Executors.newSingleThreadExecutor(r -> daemon("XrWarp-Async-Probe", r));
        AtomicBoolean globalRan = new AtomicBoolean();
        AtomicBoolean regionRan = new AtomicBoolean();
        SchedulerAdapter scheduler = new SchedulerAdapter() {
            @Override public void runGlobal(Runnable r) { global.execute(() -> { globalRan.set(true); r.run(); }); }
            @Override public void runAtEntity(Player p, Runnable r) { global.execute(r); }
            @Override public void runAtChunk(World w, int x, int z, Runnable r) {
                region.execute(() -> { regionRan.set(true); r.run(); });
            }
            @Override public void runAtEntityLater(Player p, Runnable r, long d) { global.execute(r); }
            @Override public void runAsync(Runnable r) { io.execute(r); }
            @Override public void runLater(Runnable r, long d) { global.execute(r); }
            @Override public Runnable runTimer(Runnable r, long d, long p) { return () -> { }; }
            @Override public boolean isFolia() { return false; }
            @Override public void shutdown() { }
        };
        SpotPoolManager manager = null;
        try {
            YamlConfiguration yaml = TestSupport.defaultYaml();
            yaml.set("modules.join", false);
            yaml.set("rtp.pool.enabled", true);
            yaml.set("claims.require-provider", false);
            Plugin plugin = Fakes.plugin(Files.createTempDirectory("xrwarp-async-probe"), yaml);
            XrConfig config = new XrConfig(plugin);
            YamlConfiguration worldYaml = new YamlConfiguration();
            worldYaml.set("world.rtp-enabled", true);
            worldYaml.set("world.rtp-center-x", 0);
            worldYaml.set("world.rtp-center-z", 0);
            worldYaml.set("world.rtp-min-distance", 100);
            worldYaml.set("world.rtp-max-distance", 500);
            config.applySnapshot(config.prepareSnapshot(yaml, worldYaml, null));
            manager = new SpotPoolManager(plugin, config, new ClaimRegistry(plugin),
                    new SafetyGate(config), scheduler, new BadSpotLedger(plugin));
            manager.start();
            assertNotNull(manager.cachedWorld("world"),
                    "启动期必须在全局线程缓存 World，异步路径只读缓存");
            asyncServerCalls.clear();

            SpotPoolManager finalManager = manager;
            PoolSpot spot = new PoolSpot("world", 10.5, 80, 10.5, 0f, 0f,
                    System.currentTimeMillis());
            CompletableFuture<Boolean> confirmed = CompletableFuture.supplyAsync(
                    () -> SpotPoolConfirmation.confirm(finalManager, spot), io).thenCompose(f -> f);
            assertTrue(confirmed.get(3, TimeUnit.SECONDS),
                    "槽内落点经全局线程→区域线程确认应通过");
            assertTrue(globalRan.get(), "确认任务必须经 scheduler.runGlobal 调度世界查找");
            assertTrue(regionRan.get(), "领地确认必须经 scheduler.runAtChunk 调度区域线程");
            assertTrue(asyncServerCalls.isEmpty(),
                    "异步调用线程不得触达任何 Bukkit/World/Chunk 服务端 API：" + asyncServerCalls);
            assertEquals(0, asyncServerCalls.stream()
                    .filter(c -> c.startsWith("getWorld@") || c.startsWith("getWorldBorder@")
                            || c.startsWith("isChunkLoaded@") || c.startsWith("isLoaded@")).count());
        } finally {
            if (manager != null) manager.shutdown();
            global.shutdownNow();
            region.shutdownNow();
            io.shutdownNow();
            restore.run();
        }
    }

    private static Thread daemon(String name, Runnable r) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }
}
