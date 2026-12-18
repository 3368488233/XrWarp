package com.xrwarp;

import com.xrwarp.animation.AnimationRecovery;
import com.xrwarp.animation.AnimationRecoveryStore;
import com.xrwarp.config.XrConfig;
import com.xrwarp.model.FirstJoinRecord;
import com.xrwarp.model.TransferRecord;
import com.xrwarp.scheduler.SchedulerAdapter;
import com.xrwarp.store.Database;
import com.xrwarp.store.FirstJoinStore;
import com.xrwarp.store.TransferRepository;
import com.xrwarp.testsupport.UnsafeAllocator;
import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.Fakes;
import com.xrwarp.testutil.TestSupport;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P2-01 关服排空：专用 IO 队列前有 2 秒延迟任务时立即停服，onDisable 不阻塞调用线程；
 * 非 daemon 线程与可观测完成 future 保证动画恢复 flush → FirstJoin → 审计 → 数据库
 * 顺序完成，重开数据库与文件验证记录完整。
 */
@SuppressWarnings({"deprecation", "removal", "sunapi"})
public final class ShutdownDrainTest {

    @BeforeAll
    static void bootstrap() {
        BukkitBootstrap.install();
    }

    @Test
    void immediateDisableWaitsForDelayedQueueAndDrainsAllFourStoresInOrder() throws Exception {
        Path dir = Files.createTempDirectory("xrwarp-shutdown-drain");
        List<String> messages = Collections.synchronizedList(new ArrayList<>());
        Logger log = Logger.getLogger("ShutdownDrainTest-" + UUID.randomUUID());
        log.setUseParentHandlers(false);
        log.setLevel(Level.ALL);
        log.addHandler(new Handler() {
            @Override public void publish(LogRecord record) {
                messages.add(record.getMessage());
            }
            @Override public void flush() { }
            @Override public void close() { }
        });

        XrConfig.StorageSettings storage = new XrConfig.StorageSettings(
                "h2", "drain_", dir.resolve("db/store").toString(), false,
                "127.0.0.1", 3306, "minecraft", "root", "", false, "UTC",
                4, 1, 5000);
        Database database = Database.open(storage, dir, log);
        FirstJoinStore firstJoinStore = new FirstJoinStore(database, log);
        assertTrue(firstJoinStore.load(), "FirstJoinStore 应成功加载 H2 表");
        TransferRepository transferRepository = new TransferRepository(database, log);
        assertTrue(transferRepository.available(), "审计仓库应可用");

        PipeScheduler pipe = new PipeScheduler();
        YamlPlugin yamlPlugin = new YamlPlugin(dir, log);
        AnimationRecovery animationRecovery = new AnimationRecovery(yamlPlugin.proxy(), pipe);
        World world = Fakes.world("world").proxy();
        Fakes.FakePlayer animPlayer = new Fakes.FakePlayer(UUID.randomUUID(), "DrainAnim",
                world, 1, 70, 2, 0, 0);
        AtomicBoolean persisted = new AtomicBoolean();
        assertTrue(animationRecovery.beginAsync(animPlayer.proxy(), GameMode.SURVIVAL,
                new Location(world, 1, 70, 2), persisted::set));
        long animDeadline = System.currentTimeMillis() + 3000;
        while (!persisted.get() && System.currentTimeMillis() < animDeadline) {
            Thread.sleep(10);
        }
        assertTrue(persisted.get(), "动画恢复表应已落盘");

        UUID firstJoinId = UUID.randomUUID();
        long joinNow = System.currentTimeMillis();
        FirstJoinRecord pending = new FirstJoinRecord(firstJoinId, "world", 3, 70, 4,
                0f, 0f, FirstJoinRecord.State.PENDING, joinNow);
        assertTrue(firstJoinStore.put(pending), "PENDING 初始记录应可写入");
        FirstJoinRecord record = new FirstJoinRecord(firstJoinId, "world", 3, 70, 4,
                0f, 0f, FirstJoinRecord.State.DONE, joinNow + 1);
        assertTrue(record.valid());
        firstJoinStore.putAsync(record);

        String transferId = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();
        transferRepository.record(new TransferRecord(transferId, firstJoinId, "DrainPlayer",
                "lobby", "survival", TransferRecord.State.SUCCESS, "drained", now, now));

        ExecutorService io = XrWarpPlugin.createIoExecutor();
        try {
            assertFalse(io.submit(() -> Thread.currentThread().isDaemon()).get(5, TimeUnit.SECONDS),
                    "插件 IO 执行器必须是非 daemon 线程，保证收尾任务跑完前 JVM 不退出");
        } catch (Exception e) {
            io.shutdownNow();
            throw e;
        }

        XrWarpPlugin plugin = UnsafeAllocator.allocate(XrWarpPlugin.class);
        setInherited(plugin, "dataFolder", dir.toFile());
        setInherited(plugin, "logger", log);
        set(plugin, "ioExecutor", io);
        set(plugin, "scheduler", pipe);
        set(plugin, "firstJoinStore", firstJoinStore);
        set(plugin, "transferRepository", transferRepository);
        set(plugin, "animationRecovery", animationRecovery);
        set(plugin, "database", database);
        setFinal(plugin, "enabled", new AtomicBoolean(true));
        setFinal(plugin, "disabling", new AtomicBoolean(false));

        AtomicBoolean delayedTaskRan = new AtomicBoolean();
        long submitAt = System.nanoTime();
        io.execute(() -> {
            try {
                Thread.sleep(2000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            delayedTaskRan.set(true);
        });
        long disableStart = System.nanoTime();
        plugin.onDisable();
        long disableMs = (System.nanoTime() - disableStart) / 1_000_000L;
        assertTrue(disableMs <= 100, "onDisable 不得在服务器线程等待收尾，耗时 " + disableMs + "ms");
        CompletableFuture<Void> drain = plugin.shutdownDrainFuture();
        assertFalse(drain.isDone(), "2 秒延迟任务未结束前排空不应提前完成");
        Thread.sleep(150L);
        assertFalse(drain.isDone(), "立即停服后应等待排空任务而不是丢弃");

        drain.get(12, TimeUnit.SECONDS);
        long totalMs = (System.nanoTime() - submitAt) / 1_000_000L;
        assertTrue(totalMs >= 1900, "排空应等待 2 秒延迟任务完成，实际 " + totalMs + "ms");
        assertTrue(delayedTaskRan.get(), "队列里的延迟任务不得被丢弃");

        List<String> order = List.of("关服排空完成：动画恢复 flush", "关服排空完成：FirstJoin 队列",
                "关服排空完成：审计", "关服排空完成：数据库");
        int last = -1;
        for (String expected : order) {
            int index = messages.indexOf(expected);
            assertTrue(index > last, "日志缺少或顺序错误：" + expected + "；日志=" + messages);
            last = index;
        }
        assertTrue(messages.contains("关服存储排空完成：动画恢复 flush、FirstJoin 队列、审计、数据库全部完成"));

        // 重开数据库验证 FirstJoin DONE 与审计记录完整。
        Database reopened = Database.open(storage, dir, log);
        try {
            FirstJoinStore reopenedStore = new FirstJoinStore(reopened, log);
            assertTrue(reopenedStore.load());
            var lookup = reopenedStore.lookup(firstJoinId);
            assertTrue(lookup.ok() && lookup.record() != null, "FirstJoin 记录应保留");
            assertEquals(FirstJoinRecord.State.DONE, lookup.record().state(),
                    "关服排空后首次进服记录必须为 DONE");
            try (Connection c = reopened.connection();
                 PreparedStatement ps = c.prepareStatement("SELECT transfer_state FROM "
                         + reopened.table("transfers") + " WHERE request_id=?")) {
                ps.setString(1, transferId);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next(), "审计记录应已落盘");
                    assertEquals("SUCCESS", rs.getString(1));
                }
            }
        } finally {
            reopened.close();
        }

        AnimationRecoveryStore reopenedAnim = new AnimationRecoveryStore(
                dir.resolve("animation-recovery.tsv"));
        assertTrue(reopenedAnim.load());
        assertTrue(reopenedAnim.get(animPlayer.uuid).isPresent(), "动画恢复表应完整保留");
        assertTrue(Files.readString(dir.resolve("animation-recovery.tsv"))
                .contains(animPlayer.uuid.toString()));
    }

    private static final class YamlPlugin {
        private final Path dir;
        private final Logger log;
        YamlPlugin(Path dir, Logger log) { this.dir = dir; this.log = log; }
        Plugin proxy() {
            return (Plugin) java.lang.reflect.Proxy.newProxyInstance(Plugin.class.getClassLoader(),
                    new Class<?>[]{Plugin.class}, (p, m, a) -> switch (m.getName()) {
                        case "getDataFolder" -> dir.toFile();
                        case "getLogger" -> log;
                        case "getName" -> "XrWarp";
                        case "isEnabled" -> true;
                        default -> Fakes.defaultValue(m.getReturnType());
                    });
        }
    }

    private static final class PipeScheduler implements SchedulerAdapter {
        @Override public void runGlobal(Runnable r) { r.run(); }
        @Override public void runAtEntity(org.bukkit.entity.Player p, Runnable r) { r.run(); }
        @Override public void runAtChunk(World w, int x, int z, Runnable r) { r.run(); }
        @Override public void runAtEntityLater(org.bukkit.entity.Player p, Runnable r, long d) { r.run(); }
        @Override public void runAsync(Runnable r) { r.run(); }
        @Override public void runLater(Runnable r, long d) { r.run(); }
        @Override public Runnable runTimer(Runnable r, long d, long p) { return () -> { }; }
        @Override public boolean isFolia() { return false; }
        @Override public void shutdown() { }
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
}