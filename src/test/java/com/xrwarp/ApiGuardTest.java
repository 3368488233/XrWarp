package com.xrwarp;

import com.xrwarp.animation.AnimationRecovery;
import com.xrwarp.claim.ClaimRegistry;
import com.xrwarp.config.XrConfig;
import com.xrwarp.network.CrossServerService;
import com.xrwarp.random.BadSpotLedger;
import com.xrwarp.random.ChunkLoadLimiter;
import com.xrwarp.random.RandomEngine;
import com.xrwarp.random.SafetyGate;
import com.xrwarp.random.SpotPoolManager;
import com.xrwarp.scheduler.SchedulerAdapter;
import com.xrwarp.store.TransferRepository;
import com.xrwarp.testsupport.UnsafeAllocator;
import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.TestSupport;
import com.xrwarp.util.CombatTracker;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P3-01 API 守卫：同步兼容入口标记 @Deprecated；reloadAll() 在服务器线程只提交异步任务，
 * 不读盘/联网；动画主流程只使用 beginAsync，不再经过同步 begin 兼容入口。
 */
@SuppressWarnings({"deprecation", "removal", "sunapi"})
public final class ApiGuardTest {

    @BeforeAll
    static void bootstrap() {
        BukkitBootstrap.install();
    }

    @Test
    void deprecatedCompatibilityEntriesAndAsyncOnlyAnimationFlow() throws Exception {
        assertTrue(XrWarpPlugin.class.getMethod("reloadAll").isAnnotationPresent(Deprecated.class),
                "reloadAll() 必须标记 @Deprecated");
        assertTrue(AnimationRecovery.class.getMethod("begin", Player.class, GameMode.class, Location.class)
                        .isAnnotationPresent(Deprecated.class),
                "AnimationRecovery.begin() 必须标记 @Deprecated");

        String pluginSource = Files.readString(Path.of(
                "src/main/java/com/xrwarp/XrWarpPlugin.java"));
        int reloadStart = pluginSource.indexOf("public void reloadAll()");
        assertTrue(reloadStart > 0, "未找到 reloadAll()");
        int reloadEnd = pluginSource.indexOf("\n    }", reloadStart);
        String reloadBody = pluginSource.substring(reloadStart, reloadEnd + 6);
        assertTrue(reloadBody.contains("reloadAllAsync"),
                "reloadAll() 必须转异步入口：" + reloadBody);
        assertFalse(reloadBody.contains("config.reload"), "reloadAll() 不得同步读盘");
        assertFalse(reloadBody.contains("applyRuntimeReload"), "reloadAll() 不得同步应用配置");
        assertFalse(reloadBody.contains("crossServer.reload"), "reloadAll() 不得同步重连网络");

        String animationRecoverySource = Files.readString(Path.of(
                "src/main/java/com/xrwarp/animation/AnimationRecovery.java"));
        int beginIndex = animationRecoverySource.indexOf("public boolean begin(Player player");
        assertTrue(beginIndex > 0, "未找到 AnimationRecovery.begin");
        String beforeBegin = animationRecoverySource.substring(Math.max(0, beginIndex - 900), beginIndex);
        assertTrue(beforeBegin.contains("@Deprecated"), "begin Javadoc/注解必须标记 @Deprecated");
        assertTrue(beforeBegin.contains("仅排队") || beforeBegin.contains("只表示已接受排队"),
                "begin Javadoc 必须明确仅排队、不代表持久化完成");

        String serviceSource = Files.readString(Path.of(
                "src/main/java/com/xrwarp/animation/RtpAnimationService.java"));
        assertTrue(serviceSource.contains("beginAsync"), "动画主流程必须调用 beginAsync");
        assertFalse(serviceSource.contains("recovery.begin("),
                "动画主流程不得调用同步 begin 兼容入口");
        String stateRecoverySource = Files.readString(Path.of(
                "src/main/java/com/xrwarp/animation/AnimationStateRecovery.java"));
        assertFalse(stateRecoverySource.contains("recovery.begin("),
                "动画状态恢复不得调用同步 begin 兼容入口");
        assertFalse(stateRecoverySource.contains("boolean begin(AnimationSession"),
                "内部同步 begin 入口应移除，只保留 beginAsync");
    }

    @Test
    void reloadAllOnServerThreadDoesNoFileOrNetworkIo() throws Exception {
        Path dir = Files.createTempDirectory("xrwarp-api-reload");
        Logger log = Logger.getLogger("XrWarpApiGuardTest");
        log.setLevel(Level.OFF);
        YamlConfiguration initialYaml = TestSupport.defaultYaml();
        initialYaml.set("modules.join", false);
        initialYaml.set("rtp.pool.enabled", false);
        initialYaml.set("rtp.cooldown-seconds", 30);
        initialYaml.set("storage.type", "h2");
        initialYaml.set("storage.h2.file", "mem:unused_guard");
        YamlConfiguration diskYaml = TestSupport.defaultYaml();
        diskYaml.set("modules.join", false);
        diskYaml.set("rtp.pool.enabled", false);
        diskYaml.set("rtp.cooldown-seconds", 66);
        Files.writeString(dir.resolve("config.yml"), diskYaml.saveToString());

        Plugin configPlugin = (Plugin) java.lang.reflect.Proxy.newProxyInstance(
                Plugin.class.getClassLoader(), new Class<?>[]{Plugin.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getConfig" -> initialYaml;
                    case "reloadConfig" -> null;
                    case "getLogger" -> log;
                    case "getDataFolder" -> dir.toFile();
                    case "getName" -> "XrWarpApiGuard";
                    default -> com.xrwarp.testutil.Fakes.defaultValue(m.getReturnType());
                });
        XrConfig config = new XrConfig(configPlugin);
        assertEquals(30, config.rtp().cooldownSeconds());
        QueueScheduler scheduler = new QueueScheduler();
        ExecutorService io = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "ApiGuard-IO");
            t.setDaemon(true);
            return t;
        });
        ChunkLoadLimiter limiter = new ChunkLoadLimiter(config);
        CombatTracker combat = new CombatTracker(15);
        RandomEngine engine = new RandomEngine(config,
                new ClaimRegistry(TestSupport.fakePlugin(initialYaml)),
                scheduler, new SafetyGate(config));
        SpotPoolManager pools = allocatePools(config);
        CrossServerService crossServer = new CrossServerService(
                TestSupport.fakePlugin(initialYaml), scheduler, config,
                new TransferRepository(null, log), log);
        XrWarpPlugin plugin = UnsafeAllocator.allocate(XrWarpPlugin.class);
        try {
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

            io.execute(() -> sleepQuietly(600));
            long start = System.nanoTime();
            plugin.reloadAll();
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            assertTrue(elapsedMs <= 50, "reloadAll 在服务器线程耗时 " + elapsedMs + "ms 应 <=50ms");
            assertTrue(scheduler.queue.isEmpty(), "IO 阻塞期间不得在服务器线程应用配置");
            assertEquals(30, config.rtp().cooldownSeconds(), "读盘完成前旧快照必须保持生效");

            long deadline = System.currentTimeMillis() + 3000;
            while (scheduler.queue.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(10);
            }
            assertFalse(scheduler.queue.isEmpty(), "异步读盘完成后应回主线程队列应用新快照");
            scheduler.drainOnMain();
            assertEquals(66, config.rtp().cooldownSeconds(), "异步重载应最终应用磁盘配置");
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
        Path ledgerDir = Files.createTempDirectory("xrwarp-api-ledger");
        Plugin ledgerPlugin = (Plugin) java.lang.reflect.Proxy.newProxyInstance(
                Plugin.class.getClassLoader(), new Class<?>[]{Plugin.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getDataFolder" -> ledgerDir.toFile();
                    case "getLogger" -> Logger.getLogger("XrWarpApiGuardLedger");
                    case "toString" -> "LedgerPlugin";
                    default -> com.xrwarp.testutil.Fakes.defaultValue(m.getReturnType());
                });
        set(manager, "ledger", new BadSpotLedger(ledgerPlugin));
        set(manager, "ledgerReady", false);
        set(manager, "recent", new ConcurrentHashMap<>());
        set(manager, "maintenance", new AtomicBoolean(false));
        set(manager, "closed", false);
        return manager;
    }

    private static void sleepQuietly(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static void setFinal(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        UnsafeAllocator.putObject(target, field, value);
    }

    private static void setInherited(Object target, String name, Object value) throws Exception {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                field.set(target, value);
                return;
            } catch (NoSuchFieldException ignored) {
                type = type.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static final class QueueScheduler implements SchedulerAdapter {
        final ConcurrentLinkedQueue<Runnable> queue = new ConcurrentLinkedQueue<>();

        void drainOnMain() {
            Runnable task;
            while ((task = queue.poll()) != null) task.run();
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
}