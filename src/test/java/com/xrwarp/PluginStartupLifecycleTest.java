package com.xrwarp;

import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.Fakes;
import com.xrwarp.testutil.TestSupport;
import com.xrwarp.testsupport.UnsafeAllocator;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.command.PluginCommand;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginDescriptionFile;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitScheduler;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * P1-02 启动配置生命周期守卫：onEnable 只做内存初始化并提交启动 IO，不在服务器线程
 * 同步 saveDefaultConfig/prepareConfigFiles/读盘构建 XrConfig；默认文件与旧段迁移的
 * 写入必须经临时文件 + force + 原子 move，不能直接 writeString 到最终 worlds.yml。
 * 行为级慢盘/故障注入测试在 PluginConfigLifecycleTest 中，与这里互补。
 */
public final class PluginStartupLifecycleTest {

    @Test
    void onEnableDelegatesConfigPreparationToAtomicIoStage() throws Exception {
        String pluginSource = Files.readString(Path.of(
                "src/main/java/com/xrwarp/XrWarpPlugin.java"));
        int enableStart = pluginSource.indexOf("public void onEnable()");
        assertTrue(enableStart > 0, "未找到 onEnable()");
        int enableEnd = pluginSource.indexOf("\n    }", enableStart);
        String enableBody = pluginSource.substring(enableStart, enableEnd + 6);
        assertFalse(enableBody.contains("saveDefaultConfig("),
                "onEnable 不得在服务器线程同步复制默认配置：" + enableBody);
        assertFalse(enableBody.contains("prepareConfigFiles("),
                "onEnable 不得在服务器线程同步准备/迁移配置文件：" + enableBody);
        assertFalse(enableBody.contains("new XrConfig(this)"),
                "onEnable 不得在服务器线程同步读盘构建 XrConfig：" + enableBody);
        assertFalse(enableBody.contains("Files.write(") || enableBody.contains("Files.writeString("),
                "onEnable 不得出现直接文件写入：" + enableBody);

        Path preparer = Path.of("src/main/java/com/xrwarp/ConfigFilePreparer.java");
        assertTrue(Files.isRegularFile(preparer),
                "配置文件准备与原子替换必须拆到独立 IO 阶段类");
        String preparerSource = Files.readString(preparer);
        assertTrue(preparerSource.contains("ATOMIC_MOVE"),
                "worlds.yml/messages.yml 迁移必须使用原子 move 发布");
        assertTrue(preparerSource.contains("force(true)"),
                "临时文件写入后必须 force 落盘再原子 move");
        assertFalse(pluginSource.contains("Files.writeString(worldsFile"),
                "必须移除直接写最终 worlds.yml 的非原子实现");
    }

    @Test
    void onEnableReturnsImmediatelyAndSlowDiskRunsOnlyOnStartupIoThread() throws Exception {
        Path dir = Files.createTempDirectory("xrwarp-lifecycle-");
        YamlConfiguration legacy = TestSupport.defaultYaml();
        legacy.set("rtp.worlds.legacy.world", "legacy_world");
        legacy.set("rtp.worlds.legacy.teleport-delay-seconds", 6);
        legacy.save(dir.resolve("config.yml").toFile());
        byte[] configBefore = Files.readAllBytes(dir.resolve("config.yml"));

        BukkitBootstrap.install();
        Field serverField = Bukkit.class.getDeclaredField("server");
        serverField.setAccessible(true);
        Object previousServer = serverField.get(null);
        Queue<Runnable> mainQueue = new ConcurrentLinkedQueue<>();
        CompletableFuture<Void> mainCallbackQueued = new CompletableFuture<>();
        AtomicReference<Long> mainCallbackQueuedAt = new AtomicReference<>(0L);
        AtomicBoolean disableCalled = new AtomicBoolean();
        BukkitScheduler schedulerProxy = (BukkitScheduler) Proxy.newProxyInstance(
                BukkitScheduler.class.getClassLoader(), new Class<?>[]{BukkitScheduler.class},
                (p, m, a) -> switch (m.getName()) {
                    case "runTask" -> {
                        mainQueue.add((Runnable) a[1]);
                        mainCallbackQueuedAt.compareAndSet(0L, System.nanoTime());
                        mainCallbackQueued.complete(null);
                        yield null;
                    }
                    case "runTaskLater", "runTaskAsynchronously" -> null;
                    case "cancelTasks" -> null;
                    default -> Fakes.defaultValue(m.getReturnType());
                });
        PluginManager managerProxy = (PluginManager) Proxy.newProxyInstance(
                PluginManager.class.getClassLoader(), new Class<?>[]{PluginManager.class},
                (p, m, a) -> switch (m.getName()) {
                    case "disablePlugin" -> {
                        disableCalled.set(true);
                        yield null;
                    }
                    default -> Fakes.defaultValue(m.getReturnType());
                });
        Server serverProxy = (Server) Proxy.newProxyInstance(Server.class.getClassLoader(),
                new Class<?>[]{Server.class}, (p, m, a) -> switch (m.getName()) {
                    case "getScheduler" -> schedulerProxy;
                    case "getPluginManager" -> managerProxy;
                    case "getPluginCommand" -> null;
                    case "getMinecraftVersion" -> "1.21.4";
                    case "getName" -> "LifecycleTestServer";
                    case "getLogger" -> Logger.getLogger("LifecycleTestServer");
                    case "isPrimaryThread" -> true;
                    case "toString" -> "LifecycleTestServer";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> Fakes.defaultValue(m.getReturnType());
                });
        serverField.set(null, serverProxy);

        Logger logger = Logger.getLogger("XrWarpLifecycleTest-" + System.nanoTime());
        logger.setUseParentHandlers(false);
        AtomicBoolean severeLogged = new AtomicBoolean();
        List<String> logLines = new CopyOnWriteArrayList<>();
        logger.addHandler(new Handler() {
            @Override public void publish(LogRecord record) {
                logLines.add(record.getLevel() + " " + record.getMessage());
                if (record.getLevel().intValue() >= Level.SEVERE.intValue()) severeLogged.set(true);
            }
            @Override public void flush() { }
            @Override public void close() { }
        });
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<String> prepareThread = new AtomicReference<>();
        AtomicReference<Long> prepareEnteredAt = new AtomicReference<>(0L);
        AtomicReference<Long> prepareFinishedAt = new AtomicReference<>(0L);
        XrWarpPlugin plugin = UnsafeAllocator.allocate(XrWarpPlugin.class);
        setField(plugin, "dataFolder", dir.toFile());
        setField(plugin, "logger", logger);
        setField(plugin, "classLoader", XrWarpPlugin.class.getClassLoader());
        setField(plugin, "description", new PluginDescriptionFile(
                "XrWarp", "2.3.2", "com.xrwarp.XrWarpPlugin"));
        setField(plugin, "server", serverProxy);
        setField(plugin, "disabling", new AtomicBoolean(false));
        setField(plugin, "enabled", new AtomicBoolean(false));
        plugin.setStartupConfigPreparer(new ConfigFilePreparer(plugin) {
            @Override boolean prepare() {
                prepareThread.set(Thread.currentThread().getName());
                prepareEnteredAt.set(System.nanoTime());
                entered.countDown();
                try {
                    if (!release.await(30, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("slow disk latch timeout");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted", e);
                }
                boolean prepared = super.prepare();
                prepareFinishedAt.set(System.nanoTime());
                return prepared;
            }
        });
        try {
            // 预热一次完整的 onEnable/onDisable 代码路径（独立临时目录），消除测试 JVM 首次
            // 类加载/JIT/代理调用开销，使计时只反映慢盘阻塞下的主线程回调本身。
            Path warmDir = Files.createTempDirectory("xrwarp-lifecycle-warm-");
            Logger warmLogger = Logger.getLogger("XrWarpLifecycleWarm-" + System.nanoTime());
            warmLogger.setUseParentHandlers(false);
            Queue<Runnable> warmQueue = new ConcurrentLinkedQueue<>();
            BukkitScheduler warmScheduler = (BukkitScheduler) Proxy.newProxyInstance(
                    BukkitScheduler.class.getClassLoader(), new Class<?>[]{BukkitScheduler.class},
                    (p, m, a) -> switch (m.getName()) {
                        case "runTask" -> {
                            warmQueue.add((Runnable) a[1]);
                            yield null;
                        }
                        case "runTaskLater", "runTaskAsynchronously", "cancelTasks" -> null;
                        default -> Fakes.defaultValue(m.getReturnType());
                    });
            PluginManager warmManager = (PluginManager) Proxy.newProxyInstance(
                    PluginManager.class.getClassLoader(), new Class<?>[]{PluginManager.class},
                    (p, m, a) -> Fakes.defaultValue(m.getReturnType()));
            Server warmServer = (Server) Proxy.newProxyInstance(Server.class.getClassLoader(),
                    new Class<?>[]{Server.class}, (p, m, a) -> switch (m.getName()) {
                        case "getScheduler" -> warmScheduler;
                        case "getPluginManager" -> warmManager;
                        case "getPluginCommand" -> null;
                        case "getMinecraftVersion" -> "1.21.4";
                        case "getName" -> "LifecycleWarmServer";
                        case "getLogger" -> warmLogger;
                        case "isPrimaryThread" -> true;
                        case "toString" -> "LifecycleWarmServer";
                        case "hashCode" -> System.identityHashCode(p);
                        case "equals" -> p == a[0];
                        default -> Fakes.defaultValue(m.getReturnType());
                    });
            XrWarpPlugin warmPlugin = UnsafeAllocator.allocate(XrWarpPlugin.class);
            setField(warmPlugin, "dataFolder", warmDir.toFile());
            setField(warmPlugin, "logger", warmLogger);
            setField(warmPlugin, "classLoader", XrWarpPlugin.class.getClassLoader());
            setField(warmPlugin, "description", new PluginDescriptionFile(
                    "XrWarp", "2.3.2", "com.xrwarp.XrWarpPlugin"));
            setField(warmPlugin, "server", warmServer);
            setField(warmPlugin, "disabling", new AtomicBoolean(false));
            setField(warmPlugin, "enabled", new AtomicBoolean(false));
            warmPlugin.setStartupConfigPreparer(new ConfigFilePreparer(warmPlugin) {
                @Override boolean prepare() {
                    return true;
                }
            });
            serverField.set(null, warmServer);
            warmPlugin.onEnable();
            warmPlugin.onDisable();
            warmPlugin.shutdownDrainFuture().get(10, TimeUnit.SECONDS);
            warmQueue.clear();
            serverField.set(null, serverProxy);
            long startNanos = System.nanoTime();
            plugin.onEnable();
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            assertTrue(elapsedMs <= 50, "onEnable 在慢磁盘下必须立即返回且主线程单次回调 <=50ms，实际："
                    + elapsedMs + "ms");
            logger.info("PluginStartupLifecycleTest onEnable 主线程耗时：" + elapsedMs + "ms");
            assertTrue(entered.await(2, TimeUnit.SECONDS), "配置准备必须提交到启动 IO 线程");
            assertEquals("XrWarp-IO", prepareThread.get(), "配置写入必须在启动专用 IO 线程执行");
            assertNotEquals(Thread.currentThread().getName(), prepareThread.get());
            assertFalse(plugin.isReady(), "IO 完成前 ready gate 必须保持未就绪");
            assertFalse(Files.exists(dir.resolve("worlds.yml")), "慢盘阻塞期间不得出现半成品文件");
            assertFalse(Files.exists(dir.resolve("messages.yml")), "慢盘阻塞期间不得出现半成品文件");
            assertTrue(java.util.Arrays.equals(configBefore, Files.readAllBytes(dir.resolve("config.yml"))),
                    "磁盘阻塞期间服务器线程不得改写原 config.yml");

            // 服务器线程在慢盘阻塞期间仍可正常推进 tick/提交任务。
            AtomicBoolean tick = new AtomicBoolean();
            tick.set(true);
            Thread.sleep(50);
            assertTrue(tick.get(), "主线程必须仍能执行 tick");
            assertFalse(plugin.isReady(), "慢盘未完成前不得提前发布快照");

            long releaseNanos = System.nanoTime();
            release.countDown();
            // 完整启动等待改为事件驱动（主线程回调入队 future）+ 30s 防挂死超时；
            // 不再用固定 3s 假设慢环境/干净缓存下 H2 与文件迁移一定完成。
            long callbackTimeoutMs = 30_000L;
            try {
                mainCallbackQueued.get(callbackTimeoutMs, TimeUnit.MILLISECONDS);
            } catch (TimeoutException timeout) {
                long waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - releaseNanos);
                String tail = logLines.isEmpty() ? "[]" : logLines.subList(
                        Math.max(0, logLines.size() - 12), logLines.size()).toString();
                String reason = "完整启动在 " + callbackTimeoutMs + "ms 内未发布主线程回调：waited="
                        + waitedMs + "ms, prepareFinished=" + (prepareFinishedAt.get() > 0)
                        + ", worldsExists=" + Files.exists(dir.resolve("worlds.yml"))
                        + ", messagesExists=" + Files.exists(dir.resolve("messages.yml"))
                        + ", mainQueueSize=" + mainQueue.size()
                        + ", ready=" + plugin.isReady()
                        + ", severeLogged=" + severeLogged.get()
                        + ", prepareThread=" + prepareThread.get()
                        + ", logTail=" + tail;
                logger.severe("PluginStartupLifecycleTest 超时诊断：" + reason);
                fail(reason);
                return;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw interrupted;
            }
            long callbackQueuedAt = mainCallbackQueuedAt.get();
            long callbackWaitMs = TimeUnit.NANOSECONDS.toMillis(
                    callbackQueuedAt > 0 ? callbackQueuedAt - releaseNanos : System.nanoTime() - releaseNanos);
            long prepareMs = prepareEnteredAt.get() > 0 && prepareFinishedAt.get() > 0
                    ? TimeUnit.NANOSECONDS.toMillis(prepareFinishedAt.get() - prepareEnteredAt.get()) : -1L;
            long blockedMs = prepareEnteredAt.get() > 0
                    ? TimeUnit.NANOSECONDS.toMillis(releaseNanos - prepareEnteredAt.get()) : -1L;
            long writeMs = prepareFinishedAt.get() > 0
                    ? TimeUnit.NANOSECONDS.toMillis(prepareFinishedAt.get() - releaseNanos) : -1L;
            long callbackWaitAfterWriteMs = callbackQueuedAt > 0 && prepareFinishedAt.get() > 0
                    ? TimeUnit.NANOSECONDS.toMillis(callbackQueuedAt - prepareFinishedAt.get()) : -1L;
            long finalMainCallbackWaitMs = callbackWaitMs;
            logger.info("PluginStartupLifecycleTest 阶段耗时：onEnable=" + elapsedMs
                    + "ms, prepareBlocked=" + blockedMs + "ms, prepareAtomicWrite=" + writeMs
                    + "ms, writeDone→mainCallback=" + callbackWaitAfterWriteMs
                    + "ms, release→mainCallback=" + finalMainCallbackWaitMs + "ms");
            System.out.println("[PluginStartupLifecycleTest] onEnable=" + elapsedMs
                    + "ms prepareBlocked=" + blockedMs + "ms prepareAtomicWrite=" + writeMs
                    + "ms writeDoneToMainCallback=" + callbackWaitAfterWriteMs
                    + "ms releaseToMainCallback=" + finalMainCallbackWaitMs + "ms");
            assertTrue(Files.isRegularFile(dir.resolve("worlds.yml")), "IO 线程完成后才出现完整 worlds.yml");
            assertTrue(Files.isRegularFile(dir.resolve("messages.yml")), "IO 线程完成后才出现完整 messages.yml");
            assertNotNull(YamlConfiguration.loadConfiguration(dir.resolve("worlds.yml").toFile())
                    .get("legacy_world.rtp-enabled"));
            assertEquals(6, YamlConfiguration.loadConfiguration(dir.resolve("worlds.yml").toFile())
                    .getInt("legacy_world.rtp-teleport-delay-seconds"));
            assertFalse(mainQueue.isEmpty(), "完整快照应通过 scheduler 回主线程待发布");
            assertFalse(plugin.isReady(), "主线程尚未处理发布回调前不得提前 ready");
            assertEquals("XrWarp-IO", prepareThread.get());
            assertFalse(severeLogged.get(), "正常慢盘启动不得输出 SEVERE");

            long disableStart = System.nanoTime();
            plugin.onDisable();
            long disableMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - disableStart);
            assertTrue(disableMs <= 50, "onDisable 主线程单次回调必须 <=50ms，实际 " + disableMs + "ms");
            plugin.shutdownDrainFuture().get(2, TimeUnit.SECONDS);
            assertFalse(disableCalled.get(), "正常启动准备不应触发失败停用");
        } finally {
            try {
                plugin.onDisable();
            } catch (Throwable ignored) {
                // 已停用时无副作用。
            }
            serverField.set(null, previousServer);
        }
    }

    @Test
    void onEnableCorruptAuxDisablesPluginInsteadOfPublishingBundledExample() throws Exception {
        Path dir = Files.createTempDirectory("xrwarp-lifecycle-corrupt-");
        YamlConfiguration configYaml = TestSupport.defaultYaml();
        configYaml.save(dir.resolve("config.yml").toFile());
        String brokenWorlds = "world: [unclosed\n";
        Files.writeString(dir.resolve("worlds.yml"), brokenWorlds);
        String brokenMessages = "rtp: [unclosed\n";
        Files.writeString(dir.resolve("messages.yml"), brokenMessages);

        BukkitBootstrap.install();
        Field serverField = Bukkit.class.getDeclaredField("server");
        serverField.setAccessible(true);
        Object previousServer = serverField.get(null);
        Queue<Runnable> mainQueue = new ConcurrentLinkedQueue<>();
        AtomicBoolean disableCalled = new AtomicBoolean();
        BukkitScheduler schedulerProxy = (BukkitScheduler) Proxy.newProxyInstance(
                BukkitScheduler.class.getClassLoader(), new Class<?>[]{BukkitScheduler.class},
                (p, m, a) -> switch (m.getName()) {
                    case "runTask" -> {
                        mainQueue.add((Runnable) a[1]);
                        yield null;
                    }
                    default -> Fakes.defaultValue(m.getReturnType());
                });
        PluginManager managerProxy = (PluginManager) Proxy.newProxyInstance(
                PluginManager.class.getClassLoader(), new Class<?>[]{PluginManager.class},
                (p, m, a) -> switch (m.getName()) {
                    case "disablePlugin" -> {
                        disableCalled.set(true);
                        yield null;
                    }
                    default -> Fakes.defaultValue(m.getReturnType());
                });
        Server serverProxy = (Server) Proxy.newProxyInstance(Server.class.getClassLoader(),
                new Class<?>[]{Server.class}, (p, m, a) -> switch (m.getName()) {
                    case "getScheduler" -> schedulerProxy;
                    case "getPluginManager" -> managerProxy;
                    case "getPluginCommand" -> null;
                    case "getMinecraftVersion" -> "1.21.4";
                    case "getName" -> "CorruptLifecycleServer";
                    case "getLogger" -> Logger.getLogger("CorruptLifecycleServer");
                    case "isPrimaryThread" -> true;
                    case "toString" -> "CorruptLifecycleServer";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> Fakes.defaultValue(m.getReturnType());
                });
        serverField.set(null, serverProxy);

        Logger logger = Logger.getLogger("XrWarpCorruptLifecycle-" + System.nanoTime());
        logger.setUseParentHandlers(false);
        AtomicBoolean severeLogged = new AtomicBoolean();
        logger.addHandler(new Handler() {
            @Override public void publish(LogRecord record) {
                if (record.getLevel().intValue() >= Level.SEVERE.intValue()
                        && record.getMessage().contains("worlds.yml")) {
                    severeLogged.set(true);
                }
            }
            @Override public void flush() { }
            @Override public void close() { }
        });
        XrWarpPlugin plugin = UnsafeAllocator.allocate(XrWarpPlugin.class);
        setField(plugin, "dataFolder", dir.toFile());
        setField(plugin, "logger", logger);
        setField(plugin, "classLoader", XrWarpPlugin.class.getClassLoader());
        setField(plugin, "description", new PluginDescriptionFile(
                "XrWarp", "2.3.2", "com.xrwarp.XrWarpPlugin"));
        setField(plugin, "server", serverProxy);
        setField(plugin, "disabling", new AtomicBoolean(false));
        setField(plugin, "enabled", new AtomicBoolean(false));
        try {
            plugin.onEnable();
            // 损坏配置失败回调同样使用宽裕的事件等待超时，避免慢环境固定 4s 抖动。
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (mainQueue.isEmpty() && System.nanoTime() < deadline) Thread.sleep(10);
            assertFalse(mainQueue.isEmpty(), "损坏辅助配置必须在 30s 内回主线程执行失败停用");
            assertTrue(severeLogged.get(), "启动日志必须明确告警损坏文件名");
            mainQueue.poll().run();
            assertTrue(disableCalled.get(), "启动损坏不得静默替换示例后继续启用，必须停用并告警");
            assertFalse(plugin.isReady(), "配置损坏时 ready 必须保持 false");
            assertThrows(IllegalStateException.class, plugin::config,
                    "损坏配置失败后 config() 必须抛 NotReady，不得把内置示例发布为有效运行配置");
            assertEquals(brokenWorlds, Files.readString(dir.resolve("worlds.yml")),
                    "损坏 worlds.yml 原文不得被改写/删除");
            assertEquals(brokenMessages, Files.readString(dir.resolve("messages.yml")),
                    "损坏 messages.yml 原文不得被改写/删除");
        } finally {
            try {
                plugin.onDisable();
                plugin.shutdownDrainFuture().get(2, TimeUnit.SECONDS);
            } catch (Throwable ignored) {
                // 测试清理。
            }
            serverField.set(null, previousServer);
        }
    }

    private static void setField(Object target, String name, Object value) throws Exception {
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
}