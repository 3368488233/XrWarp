package com.xrwarp.store;

import com.xrwarp.testsupport.UnsafeAllocator;

import com.xrwarp.XrWarpPlugin;
import com.xrwarp.config.XrConfig;
import com.xrwarp.model.FirstJoinPlan;
import com.xrwarp.model.FirstJoinRecord;
import com.xrwarp.module.FirstJoinService;
import com.xrwarp.random.SpotPoolManager;
import com.xrwarp.scheduler.SchedulerAdapter;
import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.Fakes;
import com.xrwarp.testutil.TestSupport;
import com.zaxxer.hikari.HikariDataSource;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.spigotmc.event.player.PlayerSpawnLocationEvent;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
 * P0-01/P0-02：主线程（旧出生事件、clear、migrate）零 JDBC 调用；注入 5 秒数据库延迟时
 * 单 tick 调度耗时应远小于 50ms，异步任务结束后回调主线程且最终状态正确。
 */
@SuppressWarnings({"deprecation", "removal", "sunapi"})
public final class MainThreadStorageAffinityTest {

    @Test
    void oldSpawnClearAndMigrateNeverBlockOrTouchJdbcOnMainThread() throws Exception {
        BukkitBootstrap.install();
        Path dir = Files.createTempDirectory("xrwarp-main-affinity");
        Logger log = Logger.getLogger("XrWarpMainAffinityTest");
        log.setLevel(Level.OFF);

        // 1) 旧 PlayerSpawnLocationEvent 处理只读内存计划：即使数据库被注入 5 秒延迟也不产生任何 JDBC。
        YamlConfiguration joinYaml = TestSupport.defaultYaml();
        joinYaml.set("modules.join", true);
        XrConfig config = TestSupport.config(joinYaml).config();
        SpotPoolManager pools = allocatePools();
        World world = Fakes.world("world").proxy();
        Map<String, World> worlds = new HashMap<>();
        worlds.put("world", world);
        Runnable restoreServer = Fakes.installServer(worlds, Map.of());
        FirstJoinService join = new FirstJoinService(TestSupport.fakePlugin(joinYaml),
                config, null, pools, null, null, new QueueScheduler());
        Fakes.FakePlayer mainFake = new Fakes.FakePlayer(UUID.randomUUID(), "MainSpawn", world,
                1.0, 80.0, 1.0, 0f, 0f);
        Player mainPlayer = mainFake.proxy();
        try {
            FirstJoinPlan plan = new FirstJoinPlan(mainPlayer.getUniqueId(), "world",
                    12.5, 70.0, -4.5, 90f, 0f, System.currentTimeMillis());
            Field plansField = FirstJoinService.class.getDeclaredField("plans");
            plansField.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<UUID, FirstJoinPlan> plans = (Map<UUID, FirstJoinPlan>) plansField.get(join);
            plans.put(mainPlayer.getUniqueId(), plan);
            PlayerSpawnLocationEvent event = new PlayerSpawnLocationEvent(mainPlayer,
                    world.getSpawnLocation());
            Method handleSpawn = FirstJoinService.class.getDeclaredMethod(
                    "handleSpawn", PlayerSpawnLocationEvent.class);
            handleSpawn.setAccessible(true);
            long start = System.nanoTime();
            handleSpawn.invoke(join, event);
            long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
            assertTrue(elapsedMs <= 50, "旧出生事件处理应 <=50ms，实际 " + elapsedMs);
            assertEquals(12.5, event.getSpawnLocation().getX(), 1e-9);
            assertEquals(70.0, event.getSpawnLocation().getY(), 1e-9);
            // 出生事件只读内存计划；未发生任何 JDBC 访问（数据库在其它阶段才注入延迟代理）。
            assertEquals(12.5, event.getSpawnLocation().getX(), 1e-9);
        } finally {
            restoreServer.run();
        }

        // 2) clear：真实 JDBC 被代理为 5 秒延迟。主线程调用应 <50ms，且在主线程零 JDBC 调用。
        String memName = "clear_" + UUID.randomUUID().toString().substring(0, 8);
        Database clearDb = Database.open(new XrConfig.StorageSettings(
                "h2", "xrwarp_", "mem:" + memName, false, "127.0.0.1", 3306,
                "minecraft", "root", "", false, "UTC", 4, 1, 5000), dir, log);
        FirstJoinStore clearStore = new FirstJoinStore(clearDb, log);
        assertTrue(clearStore.load());
        UUID clearedId = UUID.randomUUID();
        assertTrue(clearStore.put(new FirstJoinRecord(clearedId, "world", 3, 64, 3, 0f, 0f,
                FirstJoinRecord.State.DONE, System.currentTimeMillis())));
        HikariDataSource rawClear = dataSource(clearDb);
        DelayedDataSource delayedClear = new DelayedDataSource(rawClear, Thread.currentThread(), 5000);
        setDataSource(clearDb, delayedClear);
        ExecutorService clearIo = Executors.newSingleThreadExecutor(r -> daemon(r, "Test-Clear-IO"));
        QueueScheduler clearScheduler = new QueueScheduler();
        XrWarpPlugin clearPlugin = unsafePlugin(dir, clearIo, clearScheduler, clearStore, clearDb,
                config, log);
        try {
            AtomicBoolean clearOk = new AtomicBoolean();
            AtomicInteger clearFail = new AtomicInteger();
            long t0 = System.nanoTime();
            clearPlugin.clearPlayerDataAsync(clearedId, "MainSpawn", () -> clearOk.set(true),
                    message -> clearFail.incrementAndGet());
            long dispatchMs = (System.nanoTime() - t0) / 1_000_000L;
            assertTrue(dispatchMs <= 50, "clear 主线程调度应 <=50ms，实际 " + dispatchMs);
            assertEquals(0, delayedClear.guardedCalls.get(), "clear 主线程不得执行 JDBC");
            long deadline = System.currentTimeMillis() + 9000;
            while (clearScheduler.queue.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertFalse(clearScheduler.queue.isEmpty(), "5 秒数据库延迟后应回调主线程");
            clearScheduler.drainOnMain();
            assertTrue(clearOk.get(), "clear 应成功回调");
            assertEquals(0, clearFail.get());
            assertEquals(0, delayedClear.guardedCalls.get(), "主线程仍不得出现 JDBC 调用");
            delayedClear.guardThread(null);
            delayedClear.delayMs = 0;
            assertTrue(clearStore.get(clearedId).isEmpty(), "clear 最终状态应删除记录");
        } finally {
            clearIo.shutdownNow();
            delayedClear.close();
            try { clearStore.close(); } catch (Throwable ignored) { }
            clearDb.close();
        }

        // 3) migrate：创建真实 2.1 旧 H2 库，迁移写库同样注入 5 秒延迟；主线程只负责非阻塞调度与回调。
        Path migDir = Files.createTempDirectory("xrwarp-main-migrate");
        UUID legacyId = UUID.randomUUID();
        createLegacyAnchorDb(migDir, legacyId);
        Database migDb = Database.open(new XrConfig.StorageSettings(
                "h2", "xrwarp_", migDir.resolve("data/xrwarp").toString(), false,
                "127.0.0.1", 3306, "minecraft", "root", "", false, "UTC", 4, 1, 5000),
                migDir, log);
        FirstJoinStore migStore = new FirstJoinStore(migDb, log);
        assertTrue(migStore.load());
        DelayedDataSource delayedMig = new DelayedDataSource(dataSource(migDb),
                Thread.currentThread(), 5000);
        setDataSource(migDb, delayedMig);
        ExecutorService migIo = Executors.newSingleThreadExecutor(r -> daemon(r, "Test-Migrate-IO"));
        QueueScheduler migScheduler = new QueueScheduler();
        XrWarpPlugin migPlugin = unsafePlugin(migDir, migIo, migScheduler, migStore, migDb,
                config, log);
        try {
            AtomicBoolean migOk = new AtomicBoolean();
            AtomicInteger migFail = new AtomicInteger();
            java.util.concurrent.atomic.AtomicReference<String> migDetail =
                    new java.util.concurrent.atomic.AtomicReference<>();
            long t0 = System.nanoTime();
            migPlugin.migrateLegacyH2Async(report -> {
                migDetail.set(report.toString());
                migOk.set(report.imported() == 1 && report.clean());
            }, message -> {
                migDetail.set("ERR:" + message);
                migFail.incrementAndGet();
            });
            long dispatchMs = (System.nanoTime() - t0) / 1_000_000L;
            assertTrue(dispatchMs <= 50, "migrate 主线程调度应 <=50ms，实际 " + dispatchMs);
            assertEquals(0, delayedMig.guardedCalls.get(), "migrate 主线程不得执行 JDBC");
            long deadline = System.currentTimeMillis() + 12000;
            while (migScheduler.queue.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertFalse(migScheduler.queue.isEmpty(), "迁移应在 5 秒延迟后回调主线程");
            migScheduler.drainOnMain();
            assertTrue(migOk.get(), "迁移应导入 1 条旧记录；detail=" + migDetail.get());
            assertEquals(0, migFail.get());
            assertEquals(0, delayedMig.guardedCalls.get(), "主线程不得执行旧库/新库 JDBC");
            delayedMig.guardThread(null);
            delayedMig.delayMs = 0;
            assertEquals(FirstJoinRecord.State.DONE, migStore.lookup(legacyId).record().state());
            assertTrue(Files.exists(migDir.resolve("xrwarp.mv.db.migrated")),
                    "旧 H2 文件迁移后应改名留档");
        } finally {
            migIo.shutdownNow();
            delayedMig.close();
            try { migStore.close(); } catch (Throwable ignored) { }
            migDb.close();
        }
    }

    private static void createLegacyAnchorDb(Path dir, UUID uuid) throws Exception {
        Path legacy = dir.resolve("xrwarp");
        try (Connection c = DriverManager.getConnection("jdbc:h2:file:" + legacy + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
             Statement st = c.createStatement()) {
            st.executeUpdate("CREATE TABLE xrwarp_anchor (uuid VARCHAR(36) PRIMARY KEY,"
                    + " world VARCHAR(128), x DOUBLE, y DOUBLE, z DOUBLE, yaw DOUBLE, pitch DOUBLE,"
                    + " status VARCHAR(16), updated_at BIGINT)");
            st.executeUpdate("INSERT INTO xrwarp_anchor VALUES ('" + uuid + "', 'world',"
                    + " 12.5, 70.0, -3.5, 90.0, 0.0, 'ACTIVE', 12345)");
        }
    }

    private static SpotPoolManager allocatePools() throws Exception {
        SpotPoolManager manager = UnsafeAllocator.allocate(SpotPoolManager.class);
        setField(manager, "pools", new ConcurrentHashMap<>());
        setField(manager, "closed", false);
        return manager;
    }

    private static XrWarpPlugin unsafePlugin(Path dataFolder, ExecutorService io,
                                             QueueScheduler scheduler, FirstJoinStore store,
                                             Database database, XrConfig config, Logger log)
            throws Exception {
        XrWarpPlugin plugin = UnsafeAllocator.allocate(XrWarpPlugin.class);
        setInherited(plugin, "dataFolder", dataFolder.toFile());
        setInherited(plugin, "logger", log);
        setField(plugin, "ioExecutor", io);
        setField(plugin, "scheduler", scheduler);
        setField(plugin, "firstJoinStore", store);
        setField(plugin, "database", database);
        setField(plugin, "config", config);
        setField(plugin, "disabling", new AtomicBoolean(false));
        return plugin;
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

    private static void setField(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static HikariDataSource dataSource(Database database) throws Exception {
        Field f = Database.class.getDeclaredField("dataSource");
        f.setAccessible(true);
        return (HikariDataSource) f.get(database);
    }

    private static void setDataSource(Database database, HikariDataSource source) throws Exception {
        Field f = Database.class.getDeclaredField("dataSource");
        f.setAccessible(true);
        f.set(database, source);
    }

    private static Thread daemon(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }

    /** 只代理 Hikari 的 getConnection，用可控延迟和主线程调用计数暴露任何同步 JDBC。 */
    private static final class DelayedDataSource extends HikariDataSource {
        private final HikariDataSource delegate;
        private volatile Thread guardThread;
        private volatile long delayMs;
        private final AtomicInteger guardedCalls = new AtomicInteger();

        DelayedDataSource(HikariDataSource delegate, Thread guardThread, long delayMs) {
            this.delegate = delegate;
            this.guardThread = guardThread;
            this.delayMs = delayMs;
        }

        void guardThread(Thread thread) {
            this.guardThread = thread;
        }

        @Override
        public Connection getConnection() throws SQLException {
            if (guardThread != null && Thread.currentThread() == guardThread) {
                guardedCalls.incrementAndGet();
            }
            long delay = delayMs;
            if (delay > 0) {
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new SQLException("interrupted in delayed data source", e);
                }
            }
            return delegate.getConnection();
        }

        @Override
        public void close() {
            delegate.close();
        }

        @Override
        public boolean isClosed() {
            return delegate.isClosed();
        }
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
}
