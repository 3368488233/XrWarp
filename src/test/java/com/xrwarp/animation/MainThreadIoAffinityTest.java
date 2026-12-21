package com.xrwarp.animation;

import com.xrwarp.testsupport.UnsafeAllocator;

import com.xrwarp.XrWarpPlugin;
import com.xrwarp.claim.ClaimRegistry;
import com.xrwarp.config.XrConfig;
import com.xrwarp.network.CrossServerService;
import com.xrwarp.random.ChunkLoadLimiter;
import com.xrwarp.random.RandomEngine;
import com.xrwarp.random.SafetyGate;
import com.xrwarp.random.SpotPoolManager;
import com.xrwarp.scheduler.SchedulerAdapter;
import com.xrwarp.store.TransferRepository;
import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.TestSupport;
import com.xrwarp.util.CombatTracker;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P0-02/P3：动画恢复落盘、配置重载读盘与关服关闭路径均不在主线程做文件 IO 或
 * join/awaitTermination；用阻塞的专用 IO 队列模拟慢文件系统，调用线程均须 <=50ms。
 */
@SuppressWarnings({"deprecation", "removal", "sunapi"})
public final class MainThreadIoAffinityTest {

    @Test
    void animationRecoveryPersistenceIsQueuedAndNonBlocking() throws Exception {
        BukkitBootstrap.install();
        Path dir = Files.createTempDirectory("xrwarp-io-anim");
        Logger log = Logger.getLogger("XrWarpIoAffinityTest");
        log.setLevel(Level.OFF);
        Plugin plugin = (Plugin) Proxy.newProxyInstance(Plugin.class.getClassLoader(),
                new Class<?>[]{Plugin.class}, (p, m, a) -> switch (m.getName()) {
                    case "getLogger" -> log;
                    case "getDataFolder" -> dir.toFile();
                    case "getName" -> "XrWarpIoTest";
                    default -> com.xrwarp.testutil.Fakes.defaultValue(m.getReturnType());
                });
        World world = (World) Proxy.newProxyInstance(World.class.getClassLoader(),
                new Class<?>[]{World.class}, (p, m, a) -> "getName".equals(m.getName()) ? "world" : null);
        Player player = (Player) Proxy.newProxyInstance(Player.class.getClassLoader(),
                new Class<?>[]{Player.class}, (p, m, a) -> switch (m.getName()) {
                    case "getUniqueId" -> UUID.fromString("11111111-2222-3333-4444-555555555555");
                    case "getName" -> "IoAnimPlayer";
                    default -> com.xrwarp.testutil.Fakes.defaultValue(m.getReturnType());
                });
        AnimationRecovery recovery = new AnimationRecovery(plugin, new SyncScheduler());
        Field ioField = AnimationRecovery.class.getDeclaredField("io");
        ioField.setAccessible(true);
        ExecutorService io = (ExecutorService) ioField.get(recovery);
        File file = dir.resolve("animation-recovery.tsv").toFile();
        try {
            // 先堵住专用 IO 线程 700ms，模拟阻塞文件系统；主线程登记不应等待落盘。
            io.execute(() -> sleepQuietly(700));
            AtomicBoolean persisted = new AtomicBoolean();
            Thread[] callbackThread = new Thread[1];
            long start = System.nanoTime();
            boolean accepted = recovery.beginAsync(player, GameMode.SURVIVAL,
                    new Location(world, 1.0, 65.0, 2.0, 30f, 0f), ok -> {
                        persisted.set(ok);
                        callbackThread[0] = Thread.currentThread();
                    });
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            assertTrue(accepted);
            assertTrue(elapsedMs <= 50, "beginAsync 主线程耗时 " + elapsedMs + "ms 应 <=50ms");
            assertFalse(file.exists(), "主线程调用返回时不得已经同步写文件");
            assertFalse(persisted.get(), "落盘完成前不得回调继续状态变更");

            long deadline = System.currentTimeMillis() + 3000;
            while (!persisted.get() && System.currentTimeMillis() < deadline) {
                Thread.sleep(10);
            }
            assertTrue(persisted.get(), "IO 线程最终必须落盘成功并回调");
            assertTrue(file.exists() && Files.readString(file.toPath())
                            .contains("11111111-2222-3333-4444-555555555555"),
                    "恢复记录应完整写入磁盘");
            assertTrue(callbackThread[0] != null
                            && callbackThread[0].getName().contains("AnimationRecovery-IO"),
                    "落盘回调必须在专用 IO 线程触发");

            // 关服停止接收不等待：即使 IO 线程仍被阻塞 1.2 秒，shutdown() 也必须立刻返回。
            io.execute(() -> sleepQuietly(1200));
            long t0 = System.nanoTime();
            recovery.shutdown();
            long shutdownMs = (System.nanoTime() - t0) / 1_000_000L;
            assertTrue(shutdownMs <= 50, "shutdown 主线程耗时 " + shutdownMs + "ms 应 <=50ms");
        } finally {
            io.shutdownNow();
            try { io.awaitTermination(100, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) { }
        }
    }

    @Test
    void reloadReadsConfigOnIoThreadAndShutdownNeverAwaits() throws Exception {
        BukkitBootstrap.install();
        Path dir = Files.createTempDirectory("xrwarp-io-reload");
        Logger log = Logger.getLogger("XrWarpIoReloadTest");
        log.setLevel(Level.OFF);
        YamlConfiguration initialYaml = TestSupport.defaultYaml();
        initialYaml.set("modules.join", false);
        initialYaml.set("rtp.pool.enabled", false);
        initialYaml.set("rtp.cooldown-seconds", 30);
        initialYaml.set("storage.type", "h2");
        initialYaml.set("storage.h2.file", "mem:unused_reload");
        // 落盘的 config.yml 与初始生效配置不同，用于证明重载确实在 IO 线程重新读盘。
        YamlConfiguration diskYaml = TestSupport.defaultYaml();
        diskYaml.set("modules.join", false);
        diskYaml.set("rtp.pool.enabled", false);
        diskYaml.set("rtp.cooldown-seconds", 77);
        Files.writeString(dir.resolve("config.yml"), diskYaml.saveToString());

        Plugin configPlugin = (Plugin) Proxy.newProxyInstance(Plugin.class.getClassLoader(),
                new Class<?>[]{Plugin.class}, (p, m, a) -> switch (m.getName()) {
                    case "getConfig" -> initialYaml;
                    case "reloadConfig" -> null;
                    case "getLogger" -> log;
                    case "getDataFolder" -> dir.toFile();
                    case "getName" -> "XrWarpReloadTest";
                    default -> com.xrwarp.testutil.Fakes.defaultValue(m.getReturnType());
                });
        XrConfig config = new XrConfig(configPlugin);
        QueueScheduler scheduler = new QueueScheduler();
        ExecutorService io = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "Test-Plugin-IO");
            t.setDaemon(true);
            return t;
        });
        ChunkLoadLimiter limiter = new ChunkLoadLimiter(config);
        CombatTracker combat = new CombatTracker(15);
        RandomEngine engine = new RandomEngine(config, new ClaimRegistry(TestSupport.fakePlugin(initialYaml)),
                scheduler, new SafetyGate(config));
        SpotPoolManager pools = allocatePools(config);
        CrossServerService crossServer = new CrossServerService(TestSupport.fakePlugin(initialYaml),
                scheduler, config, new TransferRepository(null, log), log);
        XrWarpPlugin plugin = allocatePlugin(dir, log, io, scheduler, config, limiter, combat,
                engine, pools, crossServer);
        try {
            io.execute(() -> sleepQuietly(600));
            AtomicBoolean reloaded = new AtomicBoolean();
            AtomicInteger errors = new AtomicInteger();
            long t0 = System.nanoTime();
            plugin.reloadAllAsync(() -> reloaded.set(true), msg -> errors.incrementAndGet());
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            assertTrue(elapsedMs <= 50, "reloadAllAsync 主线程耗时 " + elapsedMs + "ms 应 <=50ms");
            assertTrue(scheduler.queue.isEmpty(), "IO 阻塞期间主线程不应收到应用配置回调");
            assertEquals(30, config.rtp().cooldownSeconds(), "旧快照必须保持生效直到主线程原子替换");
            long deadline = System.currentTimeMillis() + 3000;
            while (scheduler.queue.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(10);
            }
            assertFalse(scheduler.queue.isEmpty(), "IO 读盘完成后应在主线程队列回调");
            scheduler.drainOnMain();
            assertTrue(reloaded.get(), "重载应成功应用；errors=" + errors.get());
            assertEquals(0, errors.get());
            assertEquals(77, config.rtp().cooldownSeconds(), "主线程应原子替换为磁盘新快照");

            // 关服：IO 队列阻塞时不 join / awaitTermination，主线程立即返回。
            io.execute(() -> sleepQuietly(1200));
            long d0 = System.nanoTime();
            plugin.onDisable();
            long disableMs = (System.nanoTime() - d0) / 1_000_000L;
            assertTrue(disableMs <= 50, "onDisable 主线程耗时 " + disableMs + "ms 应 <=50ms");
            Field disablingField = XrWarpPlugin.class.getDeclaredField("disabling");
            disablingField.setAccessible(true);
            AtomicBoolean disabling = (AtomicBoolean) disablingField.get(plugin);
            assertTrue(disabling.get(), "应当在 onDisable 开头标记停用");
        } finally {
            io.shutdownNow();
            try { io.awaitTermination(100, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) { }
            try { engine.shutdown(); } catch (Throwable ignored) { }
            try { crossServer.shutdown(); } catch (Throwable ignored) { }
        }
    }

    private static SpotPoolManager allocatePools(XrConfig config) throws Exception {
        SpotPoolManager manager = UnsafeAllocator.allocate(SpotPoolManager.class);
        set(manager, "config", config);
        set(manager, "pools", new ConcurrentHashMap<>());
        set(manager, "busy", new ConcurrentHashMap<>());
        set(manager, "activeAttempts", new HashSet<>());
        java.nio.file.Path ledgerDir = java.nio.file.Files.createTempDirectory("xrwarp-io-ledger");
        org.bukkit.plugin.Plugin ledgerPlugin = (org.bukkit.plugin.Plugin) java.lang.reflect.Proxy.newProxyInstance(
                org.bukkit.plugin.Plugin.class.getClassLoader(),
                new Class<?>[]{org.bukkit.plugin.Plugin.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getDataFolder" -> ledgerDir.toFile();
                    case "getLogger" -> java.util.logging.Logger.getLogger("XrWarpIoTest");
                    case "toString" -> "LedgerPlugin";
                    default -> com.xrwarp.testutil.Fakes.defaultValue(m.getReturnType());
                });
        set(manager, "ledger", new com.xrwarp.random.BadSpotLedger(ledgerPlugin));
        set(manager, "ledgerReady", false);
        set(manager, "recent", new ConcurrentHashMap<>());
        set(manager, "maintenance", new AtomicBoolean(false));
        set(manager, "closed", false);
        return manager;
    }

    private static XrWarpPlugin allocatePlugin(Path dir, Logger log, ExecutorService io,
                                               QueueScheduler scheduler, XrConfig config,
                                               ChunkLoadLimiter limiter, CombatTracker combat,
                                               RandomEngine engine, SpotPoolManager pools,
                                               CrossServerService crossServer) throws Exception {
        XrWarpPlugin plugin = UnsafeAllocator.allocate(XrWarpPlugin.class);
        setInherited(plugin, "dataFolder", dir.toFile());
        setInherited(plugin, "logger", log);
        set(plugin, "ioExecutor", io);
        set(plugin, "scheduler", scheduler);
        set(plugin, "config", config);
        set(plugin, "chunkLimiter", limiter);
        set(plugin, "combat", combat);
        set(plugin, "engine", engine);
        set(plugin, "pools", pools);
        set(plugin, "crossServer", crossServer);
        setFinal(plugin, "disabling", new AtomicBoolean(false));
        setFinal(plugin, "enabled", new AtomicBoolean(true));
        return plugin;
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static void setFinal(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        UnsafeAllocator.putObject(target, f, value);
    }

    private static void setInherited(Object target, String name, Object value) throws Exception {
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                f.set(target, value);
                return;
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static void sleepQuietly(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private static final class QueueScheduler implements SchedulerAdapter {
        final ConcurrentLinkedQueue<Runnable> queue = new ConcurrentLinkedQueue<>();

        void drainOnMain() {
            Runnable r;
            while ((r = queue.poll()) != null) r.run();
        }

        @Override public void runGlobal(Runnable r) { queue.add(r); }
        @Override public void runAtEntity(Player p, Runnable r) { r.run(); }
        @Override public void runAtChunk(World w, int x, int z, Runnable r) { r.run(); }
        @Override public void runAtEntityLater(Player p, Runnable r, long d) { r.run(); }
        @Override public void runAsync(Runnable r) { r.run(); }
        @Override public void runLater(Runnable r, long d) { r.run(); }
        @Override public Runnable runTimer(Runnable r, long d, long p) { return () -> { }; }
        @Override public boolean isFolia() { return false; }
        @Override public void shutdown() { }
    }

    private static final class SyncScheduler implements SchedulerAdapter {
        @Override public void runGlobal(Runnable r) { r.run(); }
        @Override public void runAtEntity(Player p, Runnable r) { r.run(); }
        @Override public void runAtChunk(World w, int x, int z, Runnable r) { r.run(); }
        @Override public void runAtEntityLater(Player p, Runnable r, long d) { r.run(); }
        @Override public void runAsync(Runnable r) { r.run(); }
        @Override public void runLater(Runnable r, long d) { r.run(); }
        @Override public Runnable runTimer(Runnable r, long d, long p) { return () -> { }; }
        @Override public boolean isFolia() { return false; }
        @Override public void shutdown() { }
    }
}
