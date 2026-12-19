package com.xrwarp;

import com.xrwarp.config.XrConfig;
import com.xrwarp.random.RegionSpec;
import com.xrwarp.scheduler.SchedulerAdapter;
import com.xrwarp.testutil.Fakes;
import com.xrwarp.testutil.TestSupport;
import com.xrwarp.testsupport.UnsafeAllocator;
import org.bukkit.World;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P2-01：损坏辅助配置的异步 reload 必须保留旧完整快照、反馈失败且不改写文件，修复后才成功。 */
public final class ConfigReloadFailureTest {

    @Test
    void asyncReloadCorruptAuxFailsClosedAndPublishesOnlyAfterFix() throws Exception {
        Path dir = Files.createTempDirectory("xrwarp-reload-fail-");
        YamlConfiguration main = TestSupport.defaultYaml();
        main.set("rtp.default-world", "arena");
        main.set("teleport-delay.default-seconds", 1);
        main.save(dir.resolve("config.yml").toFile());

        YamlConfiguration worlds = new YamlConfiguration();
        worlds.set("arena.world", "arena_world");
        worlds.set("arena.min-radius", 15);
        worlds.set("arena.max-radius", 75);
        worlds.set("arena.teleport-delay-seconds", 9);
        worlds.save(dir.resolve("worlds.yml").toFile());

        YamlConfiguration messages = new YamlConfiguration();
        messages.set("rtp.success", "&a旧成功 {target}");
        messages.save(dir.resolve("messages.yml").toFile());

        XrConfig config = new XrConfig(Fakes.plugin(dir, main));
        config.applySnapshot(config.loadSnapshotFromDisk());
        long epoch = config.reloadEpoch();
        RegionSpec before = config.rtpRegions().get("arena");
        assertNotNull(before);
        assertEquals(9, config.teleportDelaySeconds("arena", "arena_world"));
        assertEquals("&a旧成功 {target}", config.messageTemplates().get("rtp.success"));

        Queue<Runnable> mainQueue = new ConcurrentLinkedQueue<>();
        SchedulerAdapter queueScheduler = new QueueScheduler(mainQueue);
        ExecutorService io = Executors.newSingleThreadExecutor(r -> new Thread(r, "XrWarp-IO-Test"));
        XrWarpPlugin plugin = UnsafeAllocator.allocate(XrWarpPlugin.class);
        Logger logger = Logger.getLogger("XrWarpReloadFailTest-" + System.nanoTime());
        logger.setUseParentHandlers(false);
        set(plugin, "dataFolder", dir.toFile());
        set(plugin, "logger", logger);
        set(plugin, "config", config);
        set(plugin, "ioExecutor", io);
        set(plugin, "scheduler", queueScheduler);
        set(plugin, "disabling", new AtomicBoolean(false));
        set(plugin, "enabled", new AtomicBoolean(true));
        try {
            Path worldsPath = dir.resolve("worlds.yml");
            String brokenWorlds = "arena: [broken\n";
            Files.writeString(worldsPath, brokenWorlds);

            AtomicBoolean success = new AtomicBoolean();
            AtomicReference<String> error = new AtomicReference<>();
            CountDownLatch errorLatch = new CountDownLatch(1);
            plugin.reloadAllAsync(() -> success.set(true), message -> {
                error.set(message);
                errorLatch.countDown();
            });
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (mainQueue.isEmpty() && System.nanoTime() < deadline) Thread.sleep(10);
            assertFalse(mainQueue.isEmpty(), "失败反馈应回主线程调度");
            Runnable task = mainQueue.poll();
            assertNotNull(task);
            task.run();
            assertTrue(errorLatch.await(1, TimeUnit.SECONDS));
            assertFalse(success.get(), "损坏 worlds.yml 异步 reload 不得报告成功");
            assertTrue(error.get().contains("读取配置失败"), error.get());
            assertTrue(error.get().contains("worlds.yml"), error.get());
            assertEquals(epoch, config.reloadEpoch(), "失败时不得发布新快照");
            RegionSpec kept = config.rtpRegions().get("arena");
            assertNotNull(kept);
            assertEquals(before.world(), kept.world());
            assertEquals(before.minRadius(), kept.minRadius());
            assertEquals(before.maxRadius(), kept.maxRadius());
            assertEquals(9, config.teleportDelaySeconds("arena", "arena_world"));
            assertEquals("&a旧成功 {target}", config.messageTemplates().get("rtp.success"));
            assertEquals(brokenWorlds, Files.readString(worldsPath), "损坏文件原文不得被覆盖/改写");

            // 损坏 messages.yml 同样保留旧消息与旧世界配置。
            Files.writeString(worldsPath, worlds.saveToString());
            config.applySnapshot(config.loadSnapshotFromDisk());
            long messagesEpoch = config.reloadEpoch();
            Path messagesPath = dir.resolve("messages.yml");
            String brokenMessages = "rtp: [broken\n";
            Files.writeString(messagesPath, brokenMessages);
            AtomicBoolean messagesSuccess = new AtomicBoolean();
            AtomicReference<String> messagesError = new AtomicReference<>();
            CountDownLatch messagesLatch = new CountDownLatch(1);
            plugin.reloadAllAsync(() -> messagesSuccess.set(true), message -> {
                messagesError.set(message);
                messagesLatch.countDown();
            });
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (mainQueue.isEmpty() && System.nanoTime() < deadline) Thread.sleep(10);
            Runnable messagesTask = mainQueue.poll();
            assertNotNull(messagesTask);
            messagesTask.run();
            assertTrue(messagesLatch.await(1, TimeUnit.SECONDS));
            assertFalse(messagesSuccess.get());
            assertTrue(messagesError.get().contains("messages.yml"), messagesError.get());
            assertEquals(messagesEpoch, config.reloadEpoch());
            assertEquals("&a旧成功 {target}", config.messageTemplates().get("rtp.success"));
            assertEquals(brokenMessages, Files.readString(messagesPath));

            // 用户修复后才允许构建并发布新快照。
            YamlConfiguration fixed = new YamlConfiguration();
            fixed.set("rtp.success", "&a新成功 {target}");
            fixed.save(messagesPath.toFile());
            config.applySnapshot(config.loadSnapshotFromDisk());
            assertEquals("&a新成功 {target}", config.messageTemplates().get("rtp.success"));
        } finally {
            io.shutdownNow();
        }
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Class<?> type = target.getClass();
        while (type != null) {
            try {
                Field field = type.getDeclaredField(name);
                field.setAccessible(true);
                UnsafeAllocator.putObject(target, field, value);
                return;
            } catch (NoSuchFieldException e) {
                type = type.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static final class QueueScheduler implements SchedulerAdapter {
        private final Queue<Runnable> queue;
        QueueScheduler(Queue<Runnable> queue) { this.queue = queue; }
        @Override public void runGlobal(Runnable runnable) { queue.add(runnable); }
        @Override public void runAtEntity(Player player, Runnable runnable) { queue.add(runnable); }
        @Override public void runAtChunk(World world, int chunkX, int chunkZ, Runnable runnable) { queue.add(runnable); }
        @Override public void runAtEntityLater(Player player, Runnable runnable, long delayTicks) { queue.add(runnable); }
        @Override public void runAsync(Runnable runnable) { queue.add(runnable); }
        @Override public void runLater(Runnable runnable, long delayTicks) { queue.add(runnable); }
        @Override public Runnable runTimer(Runnable runnable, long delayTicks, long periodTicks) { return () -> { }; }
        @Override public boolean isFolia() { return false; }
        @Override public void shutdown() { }
    }
}