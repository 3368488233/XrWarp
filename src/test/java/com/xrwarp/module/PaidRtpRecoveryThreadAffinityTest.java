package com.xrwarp.module;

import com.xrwarp.config.XrConfig;
import com.xrwarp.economy.EconomyBridge;
import com.xrwarp.scheduler.SchedulerAdapter;
import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.Fakes;
import com.xrwarp.testutil.TestSupport;
import com.xrwarp.util.CombatTracker;
import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.ServicesManager;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P0-2 / P1-1 / P1-2 行为回归：
 * 1) 恢复核验与 Vault 退款只在主线程/实体线程执行，IO 线程零 Vault 调用；
 * 2) 同一 UUID 的扣费/退款并发峰值恒为 1；
 * 3) 未决记录按指数退避重试且有上限，达上限升级告警并停止；
 * 4) 玩家离线无法核对时保留未决不退款，上线后可继续；已到目标点补 SUCCESS 不退款。
 */
public final class PaidRtpRecoveryThreadAffinityTest {

    @BeforeAll
    static void bootstrap() {
        BukkitBootstrap.install();
    }

    @Test
    void recoveryRefundRunsOnlyOnServerThreadAndNeverOnIoThread() throws Exception {
        Harness h = new Harness();
        ExecutorService main = Executors.newSingleThreadExecutor(r -> daemon(r, "XrWarp-Main-Test"));
        ExecutorService io = Executors.newSingleThreadExecutor(r -> daemon(r, "XrWarp-IO-Test"));
        try {
            UUID playerId = h.player.uuid;
            String opId = "op-thread-affinity";
            Path file = Files.createTempDirectory("xrwarp-thread-affinity").resolve("paid.tsv");
            PaidRtpJournal journal = new PaidRtpJournal(file, quietLogger("AffinityJournal"));
            journal.begin(op(playerId, opId, 20, 80, 20));
            journal.markPaid(opId, "withdraw:affinity");
            journal.flush().get(5, TimeUnit.SECONDS);
            h.state.balance = 90.0; // 模拟崩溃前已扣费 10
            MainThreadScheduler scheduler = new MainThreadScheduler(main, io);
            TeleportService service = new TeleportService(h.config, scheduler, h.bridge,
                    new CombatTracker(0), null, journal, quietLogger("AffinityService"), io);
            try {
                waitUntil(() -> journal.operation(opId).state() == PaidRtpJournal.State.REFUNDED, 5000);
                assertEquals(100.0, h.state.balance, 1e-9, "未落点玩家应完成退款");
                assertEquals(1, h.state.deposits.get());
                assertTrue(h.state.vaultThreads.stream().allMatch("XrWarp-Main-Test"::equals),
                        "所有 Vault 调用必须发生在服务器主线程/实体线程，实际：" + h.state.vaultThreads);
                assertEquals(0, h.state.ioThreadCalls.get(), "IO 线程上必须零 Vault 调用");
                assertTrue(scheduler.maxCallbackNanos.get() <= TimeUnit.MILLISECONDS.toNanos(50),
                        "主线程单次回调必须 <=50ms，实际 "
                                + TimeUnit.NANOSECONDS.toMillis(scheduler.maxCallbackNanos.get()) + "ms");
            } finally {
                service.shutdown();
                journal.close();
            }
        } finally {
            main.shutdownNow();
            io.shutdownNow();
            h.close();
        }
    }

    @Test
    void landedRecordIsMarkedSuccessWithoutRefundOnServerThread() throws Exception {
        Harness h = new Harness();
        ExecutorService main = Executors.newSingleThreadExecutor(r -> daemon(r, "XrWarp-Main-Test"));
        ExecutorService io = Executors.newSingleThreadExecutor(r -> daemon(r, "XrWarp-IO-Test"));
        try {
            UUID playerId = h.player.uuid;
            String opId = "op-landed-success";
            Path file = Files.createTempDirectory("xrwarp-landed-affinity").resolve("paid.tsv");
            PaidRtpJournal journal = new PaidRtpJournal(file, quietLogger("LandedJournal"));
            journal.begin(op(playerId, opId, 20, 80, 20));
            journal.markPaid(opId, "withdraw:landed");
            journal.flush().get(5, TimeUnit.SECONDS);
            h.state.balance = 90.0;
            h.player.location.setX(20.0);
            h.player.location.setY(80.0);
            h.player.location.setZ(20.0);
            MainThreadScheduler scheduler = new MainThreadScheduler(main, io);
            TeleportService service = new TeleportService(h.config, scheduler, h.bridge,
                    new CombatTracker(0), null, journal, quietLogger("LandedService"), io);
            try {
                waitUntil(() -> journal.operation(opId).state() == PaidRtpJournal.State.SUCCESS, 5000);
                assertEquals(90.0, h.state.balance, 1e-9, "已到目标点不得退款");
                assertEquals(0, h.state.deposits.get());
                assertEquals(0, h.state.ioThreadCalls.get());
            } finally {
                service.shutdown();
                journal.close();
            }
        } finally {
            main.shutdownNow();
            io.shutdownNow();
            h.close();
        }
    }

    @Test
    void offlinePlayerKeepsPendingWithoutRefundUntilOnline() throws Exception {
        Harness h = new Harness();
        StepScheduler scheduler = new StepScheduler();
        try {
            UUID playerId = h.player.uuid;
            String opId = "op-offline-retain";
            Path file = Files.createTempDirectory("xrwarp-offline-retain").resolve("paid.tsv");
            PaidRtpJournal journal = new PaidRtpJournal(file, quietLogger("OfflineJournal"));
            journal.begin(op(playerId, opId, 30, 80, 30));
            journal.markPaid(opId, "withdraw:offline");
            journal.flush().get(5, TimeUnit.SECONDS);
            h.state.balance = 90.0;
            h.player.online = false;
            TeleportService service = new TeleportService(h.config, scheduler, h.bridge,
                    new CombatTracker(0), null, journal, quietLogger("OfflineService"), Runnable::run);
            try {
                settle(scheduler, journal);
                assertEquals(PaidRtpJournal.State.PAID, journal.operation(opId).state(),
                        "玩家离线无法核对时必须保留未决");
                assertEquals(90.0, h.state.balance, 1e-9);
                assertEquals(0, h.state.deposits.get(), "离线无法核对不得退款");
                h.player.online = true;
                service.recoverPendingPaidOperations();
                settle(scheduler, journal);
                assertEquals(PaidRtpJournal.State.REFUNDED, journal.operation(opId).state());
                assertEquals(100.0, h.state.balance, 1e-9);
                assertEquals(1, h.state.deposits.get());
            } finally {
                service.shutdown();
                journal.close();
            }
        } finally {
            h.close();
        }
    }

    @Test
    void foliaOfflineRefundKeepsPendingUntilPlayerOnlineThenRefundsOnEntityThread() throws Exception {
        Harness h = new Harness();
        FoliaStepScheduler scheduler = new FoliaStepScheduler();
        try {
            UUID playerId = h.player.uuid;
            String opId = "op-folia-offline-retain";
            PaidRtpJournal journal = PaidRtpJournal.inMemory();
            journal.begin(op(playerId, opId, 40, 80, 40));
            journal.markPaid(opId, "withdraw:folia-offline");
            h.state.balance = 90.0;
            h.player.online = false;
            List<String> logs = new CopyOnWriteArrayList<>();
            Logger logger = quietLogger("FoliaOfflineLogger");
            logger.setLevel(Level.ALL);
            logger.addHandler(new Handler() {
                @Override public void publish(LogRecord record) {
                    logs.add(record.getLevel() + " " + record.getMessage());
                }
                @Override public void flush() { }
                @Override public void close() { }
            });
            TeleportService service = new TeleportService(h.config, scheduler, h.bridge,
                    new CombatTracker(0), null, journal, logger, Runnable::run);
            try {
                settle(scheduler, journal);
                assertEquals(PaidRtpJournal.State.PAID, journal.operation(opId).state(),
                        "Folia 下玩家离线必须在实体线程之外保留未决，不得落全局线程调用 Vault");
                assertEquals(90.0, h.state.balance, 1e-9);
                assertEquals(0, h.state.deposits.get(), "Folia 离线不得退款");
                assertTrue(logs.stream().anyMatch(line -> line.contains("玩家离线")
                                && line.contains("保留未决")),
                        "Folia 离线保留未决必须输出明确说明，日志：" + logs);
                assertTrue(h.state.vaultThreads.stream().noneMatch("XrWarp-IO-Test"::equals),
                        "不得在 IO 线程调用 Vault");
                h.player.online = true;
                service.recoverPendingPaidOperations();
                settle(scheduler, journal);
                assertEquals(PaidRtpJournal.State.REFUNDED, journal.operation(opId).state(),
                        "玩家上线后应在实体线程完成退款");
                assertEquals(100.0, h.state.balance, 1e-9);
                assertEquals(1, h.state.deposits.get());
            } finally {
                service.shutdown();
            }
        } finally {
            h.close();
        }
    }

    @Test
    void recoveryRetriesWithBoundedExponentialBackoff() throws Exception {
        Harness h = new Harness();
        try {
            UUID playerId = h.player.uuid;
            String opId = "op-retry-backoff";
            PaidRtpJournal journal = PaidRtpJournal.inMemory();
            journal.begin(op(playerId, opId, 8, 80, 8));
            journal.markPaid(opId, "withdraw:retry");
            h.player.online = false;
            List<String> logs = new CopyOnWriteArrayList<>();
            Logger logger = quietLogger("RetryBackoffLogger");
            logger.setLevel(Level.ALL);
            logger.addHandler(new Handler() {
                @Override public void publish(LogRecord record) {
                    logs.add(record.getLevel() + " " + record.getMessage());
                }
                @Override public void flush() { }
                @Override public void close() { }
            });
            TaskScheduler scheduler = new TaskScheduler();
            TeleportService service = new TeleportService(h.config, scheduler, h.bridge,
                    new CombatTracker(0), null, journal, logger, Runnable::run);
            try {
                List<Long> delays = new ArrayList<>();
                int guard = 0;
                while (!scheduler.tasks.isEmpty() && guard++ < 50) {
                    TaskScheduler.Task task = scheduler.tasks.poll();
                    if (task.delayTicks > 0) delays.add(task.delayTicks);
                    task.runnable.run();
                }
                assertEquals(List.of(200L, 400L, 800L, 1600L, 3200L), delays,
                        "恢复重试必须按指数退避且次数有上限");
                assertEquals(5, service.recoveryRetryAttempts());
                assertEquals(TeleportService.maxRecoveryRetryAttempts(), service.recoveryRetryAttempts());
                assertTrue(scheduler.tasks.isEmpty(), "达到上限后不得继续调度重试");
                assertTrue(logs.stream().anyMatch(line -> line.contains("最大自动重试次数")
                        && line.contains("/xrwarpadmin journal")),
                        "达到上限必须升级 SEVERE 告警并指向 journal 处置入口，日志：" + logs);
                assertEquals(PaidRtpJournal.State.PAID, journal.operation(opId).state(),
                        "保留未决记录等待人工核验");
            } finally {
                service.shutdown();
            }
        } finally {
            h.close();
        }
    }

    @Test
    void sameUuidWithdrawAndDepositNeverOverlap() throws Exception {
        Harness h = new Harness();
        try {
            EconomyBridge bridge = h.bridge;
            Player player = h.player.proxy();
            int workers = 8;
            int perWorker = 6;
            ExecutorService pool = Executors.newFixedThreadPool(workers, r -> daemon(r, "XrWarp-Econ-Worker"));
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(workers);
            List<Throwable> errors = new CopyOnWriteArrayList<>();
            for (int w = 0; w < workers; w++) {
                final int worker = w;
                pool.execute(() -> {
                    try {
                        start.await(5, TimeUnit.SECONDS);
                        for (int i = 0; i < perWorker; i++) {
                            String opId = "concurrent-" + worker + "-" + i;
                            if ((worker + i) % 2 == 0) {
                                EconomyBridge.WithdrawReceipt receipt = bridge.withdrawReceipt(
                                        player, 1.0, opId);
                                assertEquals(EconomyBridge.WithdrawOutcome.SUCCESS, receipt.outcome());
                            } else {
                                EconomyBridge.Receipt receipt = bridge.depositReceipt(player, 1.0, opId);
                                assertTrue(receipt.success());
                            }
                        }
                    } catch (Throwable t) {
                        errors.add(t);
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertTrue(done.await(15, TimeUnit.SECONDS), "并发经济操作应在超时内完成");
            pool.shutdownNow();
            assertTrue(errors.isEmpty(), "并发经济调用不得失败：" + errors);
            assertEquals(1, h.state.maxConcurrent.get(),
                    "同一 UUID 的扣费与退款必须串行，并发峰值恒为 1");
            assertEquals(0, h.state.active.get());
        } finally {
            h.close();
        }
    }

    private static PaidRtpJournal.Operation op(UUID playerId, String opId, double x, double y, double z) {
        return new PaidRtpJournal.Operation(opId, playerId, "PaidRtp", 10.0, 100.0,
                "world", x, y, z, PaidRtpJournal.State.BEGIN, System.currentTimeMillis());
    }

    private static void settle(StepScheduler scheduler, PaidRtpJournal journal) throws Exception {
        long quietDeadline = System.currentTimeMillis() + 80L;
        long hardDeadline = System.currentTimeMillis() + 3000L;
        while (System.currentTimeMillis() < hardDeadline) {
            Runnable next = scheduler.tasks.poll();
            if (next != null) {
                next.run();
                quietDeadline = System.currentTimeMillis() + 80L;
                continue;
            }
            if (System.currentTimeMillis() > quietDeadline) {
                // WAL 写入完成回调可能晚于 80ms 静默窗口才把退款任务排入调度队列；
                // 先以 flush 作为栅栏并给回调入队留出时间，再确认无新任务后才结束。
                journal.flush().get(5, TimeUnit.SECONDS);
                Thread.sleep(5L);
                if (scheduler.tasks.isEmpty()) break;
                quietDeadline = System.currentTimeMillis() + 80L;
                continue;
            }
            Thread.sleep(2L);
        }
        journal.flush().get(5, TimeUnit.SECONDS);
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition, long timeoutMs)
            throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(10L);
        }
        throw new AssertionError("等待状态超时");
    }

    private static Thread daemon(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }

    private static Logger quietLogger(String name) {
        Logger logger = Logger.getLogger(name + "-" + System.nanoTime());
        logger.setUseParentHandlers(false);
        logger.setLevel(Level.OFF);
        return logger;
    }

    private static final class MainThreadScheduler implements SchedulerAdapter {
        private final ExecutorService main;
        private final ExecutorService io;
        private final AtomicLong maxCallbackNanos = new AtomicLong();

        MainThreadScheduler(ExecutorService main, ExecutorService io) {
            this.main = main;
            this.io = io;
        }

        private void onMain(Runnable r) {
            main.execute(() -> {
                long start = System.nanoTime();
                try {
                    r.run();
                } finally {
                    long elapsed = System.nanoTime() - start;
                    maxCallbackNanos.accumulateAndGet(elapsed, Math::max);
                }
            });
        }

        @Override public void runGlobal(Runnable r) { onMain(r); }
        @Override public void runAtEntity(Player p, Runnable r) { onMain(r); }
        @Override public void runAtChunk(World w, int x, int z, Runnable r) { onMain(r); }
        @Override public void runAtEntityLater(Player p, Runnable r, long d) { onMain(r); }
        @Override public void runAsync(Runnable r) { io.execute(r); }
        @Override public void runLater(Runnable r, long d) { onMain(r); }
        @Override public Runnable runTimer(Runnable r, long d, long p) { return () -> { }; }
        @Override public boolean isFolia() { return false; }
        @Override public void shutdown() { }
    }

    private static class StepScheduler implements SchedulerAdapter {
        final ConcurrentLinkedQueue<Runnable> tasks = new ConcurrentLinkedQueue<>();
        @Override public void runGlobal(Runnable r) { tasks.add(r); }
        @Override public void runAtEntity(Player p, Runnable r) { tasks.add(r); }
        @Override public void runAtChunk(World w, int x, int z, Runnable r) { tasks.add(r); }
        @Override public void runAtEntityLater(Player p, Runnable r, long d) { tasks.add(r); }
        @Override public void runAsync(Runnable r) { tasks.add(r); }
        @Override public void runLater(Runnable r, long d) { tasks.add(r); }
        @Override public Runnable runTimer(Runnable r, long d, long p) { return () -> { }; }
        @Override public boolean isFolia() { return false; }
        @Override public void shutdown() { tasks.clear(); }
    }

    private static final class FoliaStepScheduler extends StepScheduler {
        @Override public boolean isFolia() { return true; }
    }

    private static final class TaskScheduler implements SchedulerAdapter {
        record Task(Runnable runnable, long delayTicks) { }
        final ConcurrentLinkedQueue<Task> tasks = new ConcurrentLinkedQueue<>();
        @Override public void runGlobal(Runnable r) { tasks.add(new Task(r, 0)); }
        @Override public void runAtEntity(Player p, Runnable r) { tasks.add(new Task(r, 0)); }
        @Override public void runAtChunk(World w, int x, int z, Runnable r) { tasks.add(new Task(r, 0)); }
        @Override public void runAtEntityLater(Player p, Runnable r, long d) { tasks.add(new Task(r, d)); }
        @Override public void runAsync(Runnable r) { tasks.add(new Task(r, 0)); }
        @Override public void runLater(Runnable r, long d) { tasks.add(new Task(r, d)); }
        @Override public Runnable runTimer(Runnable r, long d, long p) { return () -> { }; }
        @Override public boolean isFolia() { return false; }
        @Override public void shutdown() { tasks.clear(); }
    }

    private static final class EcoState {
        double balance = 100.0;
        final AtomicInteger active = new AtomicInteger();
        final AtomicInteger maxConcurrent = new AtomicInteger();
        final AtomicInteger withdraws = new AtomicInteger();
        final AtomicInteger deposits = new AtomicInteger();
        final List<String> vaultThreads = new CopyOnWriteArrayList<>();
        final AtomicInteger ioThreadCalls = new AtomicInteger();

        void enter(String method) {
            String thread = Thread.currentThread().getName();
            vaultThreads.add(thread);
            if (thread.contains("IO")) ioThreadCalls.incrementAndGet();
            int current = active.incrementAndGet();
            maxConcurrent.accumulateAndGet(current, Math::max);
            try {
                Thread.sleep(3L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        void exit() { active.decrementAndGet(); }
    }

    private static final class Harness {
        final EcoState state = new EcoState();
        final Fakes.FakeWorld world = Fakes.world("world");
        final Fakes.FakePlayer player;
        final XrConfig config;
        final EconomyBridge bridge;
        final List<Runnable> restores = new ArrayList<>();

        Harness() {
            player = new Fakes.FakePlayer(UUID.randomUUID(), "PaidThread", world.proxy(),
                    0.5, 80, 0.5, 0f, 0f);
            Plugin configPlugin = Fakes.plugin(Fakes.tempFolder(), TestSupport.defaultYaml());
            config = new XrConfig(configPlugin);
            Plugin vault = (Plugin) Proxy.newProxyInstance(Plugin.class.getClassLoader(),
                    new Class<?>[]{Plugin.class}, (p, method, args) -> switch (method.getName()) {
                        case "getName" -> "Vault";
                        case "isEnabled" -> true;
                        case "toString" -> "VaultFake";
                        case "hashCode" -> System.identityHashCode(p);
                        case "equals" -> p == args[0];
                        default -> Fakes.defaultValue(method.getReturnType());
                    });
            Economy economy = (Economy) Proxy.newProxyInstance(Economy.class.getClassLoader(),
                    new Class<?>[]{Economy.class}, (p, method, args) -> switch (method.getName()) {
                        case "getBalance" -> {
                            state.enter("getBalance");
                            try { yield state.balance; } finally { state.exit(); }
                        }
                        case "withdrawPlayer" -> {
                            state.enter("withdrawPlayer");
                            try {
                                state.withdraws.incrementAndGet();
                                double amount = (double) args[1];
                                boolean ok = state.balance >= amount;
                                if (ok) state.balance -= amount;
                                yield new EconomyResponse(ok);
                            } finally { state.exit(); }
                        }
                        case "depositPlayer" -> {
                            state.enter("depositPlayer");
                            try {
                                state.deposits.incrementAndGet();
                                state.balance += (double) args[1];
                                yield new EconomyResponse(true);
                            } finally { state.exit(); }
                        }
                        case "getName" -> "FakeEconomy";
                        case "toString" -> "FakeEconomy";
                        case "hashCode" -> System.identityHashCode(p);
                        case "equals" -> p == args[0];
                        default -> Fakes.defaultValue(method.getReturnType());
                    });
            RegisteredServiceProvider<Economy> reg = new RegisteredServiceProvider<>(
                    Economy.class, economy, ServicePriority.Normal, vault);
            ServicesManager services = (ServicesManager) Proxy.newProxyInstance(
                    ServicesManager.class.getClassLoader(), new Class<?>[]{ServicesManager.class},
                    (p, method, args) -> switch (method.getName()) {
                        case "getRegistration" -> reg;
                        case "getProvider" -> economy;
                        case "toString" -> "FakeServicesManager";
                        case "hashCode" -> System.identityHashCode(p);
                        case "equals" -> p == args[0];
                        default -> Fakes.defaultValue(method.getReturnType());
                    });
            Map<String, World> worlds = new HashMap<>();
            worlds.put("world", world.proxy());
            Map<UUID, Player> players = new HashMap<>();
            players.put(player.uuid, player.proxy());
            restores.add(Fakes.installServer(worlds, players, Map.of("Vault", vault), services));
            bridge = new EconomyBridge(configPlugin);
            assertTrue(bridge.hasEconomy(), "测试夹具必须成功装配 Vault 经济服务");
        }

        void close() {
            for (int i = restores.size() - 1; i >= 0; i--) restores.get(i).run();
            restores.clear();
        }
    }
}
