package com.xrwarp.command;

import com.xrwarp.XrWarpPlugin;
import com.xrwarp.scheduler.SchedulerAdapter;
import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.Fakes;
import com.xrwarp.testsupport.UnsafeAllocator;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P0-3 回归：/xrwarpadmin clear 的档案解析与 hasPlayedBefore 全部在 IO 线程，主线程立即返回。 */
public final class AdminClearAsyncTest {

    @Test
    void slowProfileLookupNeverBlocksCommandThreadAndTimesOutWithError() throws Exception {
        BukkitBootstrap.install();
        ExecutorService io = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "XrWarp-IO-Test");
            t.setDaemon(true);
            return t;
        });
        try {
            XrWarpPlugin plugin = UnsafeAllocator.allocate(XrWarpPlugin.class);
            set(plugin, "ioExecutor", io);
            set(plugin, "disabling", new AtomicBoolean(false));
            set(plugin, "scheduler", new DirectScheduler());
            set(plugin, "profileLookupTimeoutMillis", 180L);
            set(plugin, "playerProfileLookup", (XrWarpPlugin.PlayerProfileLookup) name -> {
                Thread.sleep(5_000L);
                return null;
            });
            AdminCommand command = new AdminCommand(plugin);
            List<String> messages = new CopyOnWriteArrayList<>();
            long start = System.nanoTime();
            command.run(sender(messages), new String[]{"clear", "SlowPlayer"});
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(elapsedMs <= 50, "clear 命令主线程处理必须 <=50ms，实际 " + elapsedMs + "ms");
            long deadline = System.currentTimeMillis() + 3000L;
            while (System.currentTimeMillis() < deadline
                    && messages.stream().noneMatch(m -> m.contains("超时"))) {
                Thread.sleep(10L);
            }
            assertTrue(messages.stream().anyMatch(m -> m.contains("超时")),
                    "慢档案解析必须超时并明确报错，实际消息：" + messages);
        } finally {
            io.shutdownNow();
        }
    }

    @Test
    void unknownPlayerFailsClearlyWithoutMainThreadBukkitProfileLookup() throws Exception {
        BukkitBootstrap.install();
        ExecutorService io = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "XrWarp-IO-Test");
            t.setDaemon(true);
            return t;
        });
        try {
            XrWarpPlugin plugin = UnsafeAllocator.allocate(XrWarpPlugin.class);
            set(plugin, "ioExecutor", io);
            set(plugin, "disabling", new AtomicBoolean(false));
            set(plugin, "scheduler", new DirectScheduler());
            set(plugin, "profileLookupTimeoutMillis", 2_000L);
            set(plugin, "playerProfileLookup", (XrWarpPlugin.PlayerProfileLookup) name -> null);
            AdminCommand command = new AdminCommand(plugin);
            List<String> messages = new CopyOnWriteArrayList<>();
            long start = System.nanoTime();
            command.run(sender(messages), new String[]{"clear", "NoSuchPlayer"});
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(elapsedMs <= 50, "clear 未知玩家也不得阻塞主线程，实际 " + elapsedMs + "ms");
            long deadline = System.currentTimeMillis() + 2000L;
            while (System.currentTimeMillis() < deadline
                    && messages.stream().noneMatch(m -> m.contains("找不到该玩家"))) {
                Thread.sleep(10L);
            }
            assertTrue(messages.stream().anyMatch(m -> m.contains("找不到该玩家")),
                    "未知玩家必须给出明确错误，实际消息：" + messages);
            assertFalse(messages.stream().anyMatch(m -> m.contains("已清除")),
                    "未知玩家不得静默成功");
        } finally {
            io.shutdownNow();
        }
    }

    private static CommandSender sender(List<String> messages) {
        return (CommandSender) Proxy.newProxyInstance(CommandSender.class.getClassLoader(),
                new Class<?>[]{CommandSender.class}, (p, m, a) -> switch (m.getName()) {
                    case "hasPermission" -> true;
                    case "getName" -> "Admin";
                    case "sendMessage" -> {
                        if (a != null && a.length > 0 && a[0] instanceof String s) messages.add(s);
                        yield null;
                    }
                    case "toString" -> "AdminSender";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> Fakes.defaultValue(m.getReturnType());
                });
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = XrWarpPlugin.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static final class DirectScheduler implements SchedulerAdapter {
        @Override public void runGlobal(Runnable r) { r.run(); }
        @Override public void runAtEntity(Player p, Runnable r) { r.run(); }
        @Override public void runAtChunk(World w, int x, int z, Runnable r) { r.run(); }
        @Override public void runAtEntityLater(Player p, Runnable r, long d) { }
        @Override public void runAsync(Runnable r) { r.run(); }
        @Override public void runLater(Runnable r, long d) { }
        @Override public Runnable runTimer(Runnable r, long d, long p) { return () -> { }; }
        @Override public boolean isFolia() { return false; }
        @Override public void shutdown() { }
    }
}
