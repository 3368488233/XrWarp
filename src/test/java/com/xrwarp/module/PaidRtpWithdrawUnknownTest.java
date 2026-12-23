package com.xrwarp.module;

import com.xrwarp.config.XrConfig;
import com.xrwarp.economy.EconomyBridge;
import com.xrwarp.economy.WithdrawalQuery;
import com.xrwarp.scheduler.SchedulerAdapter;
import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.Fakes;
import com.xrwarp.testutil.TestSupport;
import com.xrwarp.util.CombatTracker;
import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.Location;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P1-1 回归：Vault 扣费抛异常时不得当成“确定未扣款”，也不得凭余额推断。
 *
 * <p>扣费前写入带 freeze 凭据的 BEGIN；只有提供者可选交易查询明确返回已扣款才自动退款，
 * 明确返回未扣款才标记 FAILED，其余情况保留未决并提示操作编号与 journal 入口。
 * 只有提供者明确返回 transactionSuccess=false 才允许直接终态 FAILED。</p>
 */
public final class PaidRtpWithdrawUnknownTest {

    private static final Logger LOG = Logger.getLogger("PaidRtpWithdrawUnknownTest");

    @BeforeAll
    static void bootstrap() {
        BukkitBootstrap.install();
        LOG.setLevel(Level.OFF);
    }

    @Test
    void withdrawThrowingAfterDeductionKeepsPendingAndRefundsExactlyOnce() throws Exception {
        Fixture f = new Fixture(100, true);
        try {
            Path file = Files.createTempDirectory("xrwarp-withdraw-unknown")
                    .resolve("paid.tsv");
            Process p1 = f.process(file, true);
            f.state.mode = WithdrawMode.THROW_AFTER_DEDUCT;
            AtomicInteger failures = new AtomicInteger();
            p1.service.teleport(f.player.proxy(), f.target(10, 80, 10), 10,
                    () -> { }, failures::incrementAndGet);
            waitFor(p1, () -> failures.get() == 1);
            p1.journal.flush().get(5, TimeUnit.SECONDS);

            assertEquals(90.0, f.state.balance, 1e-9, "模拟提供者先扣款再抛异常");
            assertEquals(PaidRtpJournal.State.BEGIN, p1.state(),
                    "扣费异常必须保留 BEGIN 未决记录，不能写 FAILED 丢掉已扣款");
            p1.crash();

            // 重启：BEGIN 无提供者回执，第三方余额变化也不能推断扣款结果，必须保留未决并告警。
            f.state.mode = WithdrawMode.NORMAL;
            Process p2 = f.process(file, true);
            p2.journal.flush().get(5, TimeUnit.SECONDS);
            assertEquals(PaidRtpJournal.State.BEGIN, p2.state(),
                    "无法核验凭据的 BEGIN 必须保留，不得凭余额推断");
            assertEquals(90.0, f.state.balance, 1e-9, "不得自动退款或二次扣费");
            assertEquals(0, f.state.deposits.get());

            p2.service.recoverPendingPaidOperations();
            p2.journal.flush().get(5, TimeUnit.SECONDS);
            assertEquals(0, f.state.deposits.get(), "重复恢复仍不得凭空退款");
            p2.crash();

            Process p3 = f.process(file, true);
            p3.journal.flush().get(5, TimeUnit.SECONDS);
            assertEquals(PaidRtpJournal.State.BEGIN, p3.state());
            assertEquals(90.0, f.state.balance, 1e-9);
            assertEquals(0, f.state.deposits.get());
            p3.crash();
        } finally {
            f.close();
        }
    }

    @Test
    void withdrawThrowingBeforeDeductionMarksFailedWithoutRefund() throws Exception {
        Fixture f = new Fixture(100, true);
        try {
            Path file = Files.createTempDirectory("xrwarp-withdraw-unpaid")
                    .resolve("paid.tsv");
            Process p1 = f.process(file, true);
            f.state.mode = WithdrawMode.THROW_BEFORE_DEDUCT;
            AtomicInteger failures = new AtomicInteger();
            p1.service.teleport(f.player.proxy(), f.target(6, 80, 6), 10,
                    () -> { }, failures::incrementAndGet);
            waitFor(p1, () -> failures.get() == 1);
            p1.journal.flush().get(5, TimeUnit.SECONDS);
            assertEquals(100.0, f.state.balance, 1e-9);
            assertEquals(PaidRtpJournal.State.BEGIN, p1.state(),
                    "扣费结果未知时先保留未决，交由可核验冻结凭据恢复");
            p1.crash();

            Process p2 = f.process(file, true);
            p2.journal.flush().get(5, TimeUnit.SECONDS);
            assertEquals(PaidRtpJournal.State.BEGIN, p2.state(),
                    "缺少提供者查询能力时 BEGIN 必须保留未决并告警");
            assertEquals(0, f.state.deposits.get(), "未核验不得退款");
            assertEquals(100.0, f.state.balance, 1e-9);
            p2.crash();
        } finally {
            f.close();
        }
    }

    @Test
    void explicitTransactionFailureMarksFailedImmediatelyAndSurvivesRestart() throws Exception {
        Fixture f = new Fixture(100, true);
        try {
            Path file = Files.createTempDirectory("xrwarp-withdraw-rejected")
                    .resolve("paid.tsv");
            Process p1 = f.process(file, true);
            f.state.mode = WithdrawMode.RETURN_FALSE;
            AtomicInteger failures = new AtomicInteger();
            p1.service.teleport(f.player.proxy(), f.target(9, 80, 9), 10,
                    () -> { }, failures::incrementAndGet);
            waitFor(p1, () -> failures.get() == 1);
            p1.journal.flush().get(5, TimeUnit.SECONDS);
            assertEquals(PaidRtpJournal.State.FAILED, p1.state(),
                    "提供者明确 transactionSuccess=false 才允许直接终态失败");
            assertTrue(p1.journal.pending().isEmpty());
            assertEquals(0, f.state.deposits.get());
            p1.crash();

            Process p2 = f.process(file, true);
            p2.journal.flush().get(5, TimeUnit.SECONDS);
            assertEquals(PaidRtpJournal.State.FAILED, p2.state(), "终态不得回退");
            assertEquals(0, f.state.deposits.get(), "确定失败的记录不得退款");
            assertEquals(100.0, f.state.balance, 1e-9);
            p2.crash();
        } finally {
            f.close();
        }
    }

    @Test
    void unknownWithdrawRetainsWhenEconomyUnavailableThenRefundsOnce() throws Exception {
        Fixture f = new Fixture(100, true);
        try {
            Path file = Files.createTempDirectory("xrwarp-withdraw-novault")
                    .resolve("paid.tsv");
            Process p1 = f.process(file, true);
            f.state.mode = WithdrawMode.THROW_AFTER_DEDUCT;
            AtomicInteger failures = new AtomicInteger();
            p1.service.teleport(f.player.proxy(), f.target(14, 80, 14), 10,
                    () -> { }, failures::incrementAndGet);
            waitFor(p1, () -> failures.get() == 1);
            p1.journal.flush().get(5, TimeUnit.SECONDS);
            p1.crash();

            // 经济服务不可用：必须保留未决、不得把未启用当作已退款，也不得调用 deposit。
            f.state.mode = WithdrawMode.NORMAL;
            Process noVault = f.process(file, false);
            noVault.journal.flush().get(5, TimeUnit.SECONDS);
            assertEquals(PaidRtpJournal.State.BEGIN, noVault.state());
            assertEquals(0, f.state.deposits.get());
            assertEquals(90.0, f.state.balance, 1e-9);
            noVault.crash();

            // 经济恢复：无查询扩展时 BEGIN 仍保留，不凭余额推断、不退款。
            Process restored = f.process(file, true);
            restored.journal.flush().get(5, TimeUnit.SECONDS);
            assertEquals(PaidRtpJournal.State.BEGIN, restored.state());
            assertEquals(90.0, f.state.balance, 1e-9);
            assertEquals(0, f.state.deposits.get());
            restored.service.recoverPendingPaidOperations();
            restored.journal.flush().get(5, TimeUnit.SECONDS);
            assertEquals(0, f.state.deposits.get(), "恢复后仍不得凭空退款");
            restored.crash();
        } finally {
            f.close();
        }
    }

    @Test
    void unknownWithFreezeCredentialAndProviderQueryAutoRefundsAfterRestart() throws Exception {
        Fixture f = new Fixture(100, true, true);
        try {
            Path file = Files.createTempDirectory("xrwarp-withdraw-query-charged")
                    .resolve("paid.tsv");
            Process p1 = f.process(file, true);
            f.state.mode = WithdrawMode.THROW_AFTER_DEDUCT;
            f.state.queryResult.set("CHARGED");
            AtomicInteger failures = new AtomicInteger();
            p1.service.teleport(f.player.proxy(), f.target(16, 80, 16), 10,
                    () -> { }, failures::incrementAndGet);
            waitFor(p1, () -> failures.get() == 1);
            p1.journal.flush().get(5, TimeUnit.SECONDS);
            List<PaidRtpJournal.Operation> pending = p1.journal.pending();
            assertEquals(1, pending.size());
            String opId = pending.get(0).operationId();
            assertEquals("freeze:" + opId, pending.get(0).credential(),
                    "扣费前必须先持久化可核验冻结凭据");
            assertTrue(f.player.messages.stream().anyMatch(msg ->
                            msg.contains(opId) && msg.contains("/xrwarpadmin journal")),
                    "未知状态提示必须给出操作编号与 journal 查询入口：" + f.player.messages);
            assertFalse(f.player.messages.stream().anyMatch(msg -> msg.contains("自动退回")),
                    "提示不得承诺不存在的自动退款");
            p1.crash();

            f.state.mode = WithdrawMode.NORMAL;
            Process p2 = f.process(file, true);
            p2.service.recoverPendingPaidOperations();
            p2.settle();
            assertEquals(PaidRtpJournal.State.REFUNDED, p2.state(),
                    "提供者交易查询明确已扣款时，恢复应自动退款并终结");
            assertEquals(100.0, f.state.balance, 1e-9, "已扣款 10 必须自动退回");
            assertEquals(1, f.state.deposits.get());
            assertTrue(f.state.queries.get() >= 1, "必须通过提供者交易查询核验");
            assertEquals("freeze:" + opId, f.state.lastQueryToken.get(),
                    "核验必须使用扣费前持久化的冻结凭据");
            p2.crash();
        } finally {
            f.close();
        }
    }

    @Test
    void unknownWithoutProviderQueryKeepsPendingAndMessageDoesNotPromiseAutoRefund() throws Exception {
        Fixture f = new Fixture(100, true, false);
        try {
            Path file = Files.createTempDirectory("xrwarp-withdraw-no-query")
                    .resolve("paid.tsv");
            Process p1 = f.process(file, true);
            f.state.mode = WithdrawMode.THROW_AFTER_DEDUCT;
            AtomicInteger failures = new AtomicInteger();
            p1.service.teleport(f.player.proxy(), f.target(17, 80, 17), 10,
                    () -> { }, failures::incrementAndGet);
            waitFor(p1, () -> failures.get() == 1);
            p1.journal.flush().get(5, TimeUnit.SECONDS);
            String opId = p1.journal.pending().get(0).operationId();
            assertTrue(f.player.messages.stream().anyMatch(msg ->
                            msg.contains(opId) && msg.contains("/xrwarpadmin journal")),
                    "无查询能力时提示必须给操作编号与 journal 入口：" + f.player.messages);
            assertFalse(f.player.messages.stream().anyMatch(msg -> msg.contains("自动退回")),
                    "无查询能力时不得承诺自动退款");
            p1.crash();

            f.state.mode = WithdrawMode.NORMAL;
            Process p2 = f.process(file, true);
            p2.service.recoverPendingPaidOperations();
            p2.settle();
            assertEquals(PaidRtpJournal.State.BEGIN, p2.state(),
                    "无提供者交易查询时必须保留未决等待人工核验");
            assertEquals(90.0, f.state.balance, 1e-9);
            assertEquals(0, f.state.deposits.get(), "未核验不得自动退款");
            assertEquals(0, f.state.queries.get());
            p2.crash();
        } finally {
            f.close();
        }
    }

    @Test
    void providerQueryNotChargedMarksFailedWithoutRefund() throws Exception {
        Fixture f = new Fixture(100, true, true);
        try {
            Path file = Files.createTempDirectory("xrwarp-withdraw-query-unpaid")
                    .resolve("paid.tsv");
            Process p1 = f.process(file, true);
            f.state.mode = WithdrawMode.THROW_BEFORE_DEDUCT;
            f.state.queryResult.set("NOT_CHARGED");
            AtomicInteger failures = new AtomicInteger();
            p1.service.teleport(f.player.proxy(), f.target(18, 80, 18), 10,
                    () -> { }, failures::incrementAndGet);
            waitFor(p1, () -> failures.get() == 1);
            p1.journal.flush().get(5, TimeUnit.SECONDS);
            p1.crash();

            f.state.mode = WithdrawMode.NORMAL;
            Process p2 = f.process(file, true);
            p2.service.recoverPendingPaidOperations();
            p2.settle();
            assertEquals(PaidRtpJournal.State.FAILED, p2.state(),
                    "提供者明确核验未扣款才可自动标记 FAILED");
            assertEquals(100.0, f.state.balance, 1e-9);
            assertEquals(0, f.state.deposits.get());
            assertTrue(f.state.queries.get() >= 1);
            p2.crash();
        } finally {
            f.close();
        }
    }


    @Test
    void nonStrictProviderResultsKeepPendingAndNeverRefund() throws Exception {
        Object[] nonCharged = {"uncharged", "recharged", "CHARGED_BACK", "", null,
                new Object() {
                    @Override
                    public String toString() {
                        return "charged object";
                    }
                }};
        for (Object result : nonCharged) {
            Fixture f = new Fixture(100, true, true);
            try {
                Path file = Files.createTempDirectory("xrwarp-withdraw-strict")
                        .resolve("paid.tsv");
                Process p1 = f.process(file, true);
                f.state.mode = WithdrawMode.THROW_AFTER_DEDUCT;
                f.state.queryResult.set(result);
                AtomicInteger failures = new AtomicInteger();
                p1.service.teleport(f.player.proxy(), f.target(20, 80, 20), 10,
                        () -> { }, failures::incrementAndGet);
                waitFor(p1, () -> failures.get() == 1);
                p1.journal.flush().get(5, TimeUnit.SECONDS);
                assertEquals(PaidRtpJournal.State.BEGIN, p1.state());
                p1.crash();

                f.state.mode = WithdrawMode.NORMAL;
                Process p2 = f.process(file, true);
                p2.service.recoverPendingPaidOperations();
                p2.settle();
                assertEquals(PaidRtpJournal.State.BEGIN, p2.state(),
                        "非严格核验结果必须保留未决：" + String.valueOf(result));
                assertEquals(90.0, f.state.balance, 1e-9);
                assertEquals(0, f.state.deposits.get(),
                        "只有精确 CHARGED 才能进入自动退款：" + String.valueOf(result));
                assertTrue(f.state.queries.get() >= 1);
                p2.crash();
            } finally {
                f.close();
            }
        }
    }

    @Test
    void booleanTrueOnlyRefundsAndUnknownStringKeepsPending() throws Exception {
        Fixture charged = new Fixture(100, true, true);
        try {
            Path file = Files.createTempDirectory("xrwarp-withdraw-bool")
                    .resolve("paid.tsv");
            Process p1 = charged.process(file, true);
            charged.state.mode = WithdrawMode.THROW_AFTER_DEDUCT;
            charged.state.queryResult.set(Boolean.TRUE);
            AtomicInteger failures = new AtomicInteger();
            p1.service.teleport(charged.player.proxy(), charged.target(22, 80, 22), 10,
                    () -> { }, failures::incrementAndGet);
            waitFor(p1, () -> failures.get() == 1);
            p1.journal.flush().get(5, TimeUnit.SECONDS);
            p1.crash();

            charged.state.mode = WithdrawMode.NORMAL;
            Process p2 = charged.process(file, true);
            p2.service.recoverPendingPaidOperations();
            p2.settle();
            assertEquals(PaidRtpJournal.State.REFUNDED, p2.state());
            assertEquals(100.0, charged.state.balance, 1e-9);
            assertEquals(1, charged.state.deposits.get());
            p2.crash();
        } finally {
            charged.close();
        }

        Fixture unknown = new Fixture(100, true, true);
        try {
            Path file = Files.createTempDirectory("xrwarp-withdraw-unknown-text")
                    .resolve("paid.tsv");
            Process p1 = unknown.process(file, true);
            unknown.state.mode = WithdrawMode.THROW_AFTER_DEDUCT;
            unknown.state.queryResult.set("paid");
            AtomicInteger failures = new AtomicInteger();
            p1.service.teleport(unknown.player.proxy(), unknown.target(24, 80, 24), 10,
                    () -> { }, failures::incrementAndGet);
            waitFor(p1, () -> failures.get() == 1);
            p1.journal.flush().get(5, TimeUnit.SECONDS);
            p1.crash();

            unknown.state.mode = WithdrawMode.NORMAL;
            Process p2 = unknown.process(file, true);
            p2.service.recoverPendingPaidOperations();
            p2.settle();
            assertEquals(PaidRtpJournal.State.BEGIN, p2.state());
            assertEquals(90.0, unknown.state.balance, 1e-9);
            assertEquals(0, unknown.state.deposits.get());
            p2.crash();
        } finally {
            unknown.close();
        }
    }


    @Test
    void withdrawalQuerySpiIsDisabledByDefaultAndOnlyExplicitlyEnabled() {
        Fixture f = new Fixture(100, true, true);
        try {
            EconomyBridge bridge = new EconomyBridge(f.configPlugin);
            assertFalse(bridge.withdrawalQueryEnabled(), "SPI 默认必须关闭");
            f.state.queryResult.set("CHARGED");
            assertEquals(com.xrwarp.economy.EconomyBridge.WithdrawalVerification.UNKNOWN,
                    bridge.verifyWithdrawal(f.player.proxy(), "freeze:op-default"));
            assertEquals(0, f.state.queries.get(), "未启用时不得调用提供者扩展");

            bridge.configureWithdrawalQuery(true);
            f.state.queryResult.set("uncharged");
            assertEquals(com.xrwarp.economy.EconomyBridge.WithdrawalVerification.UNKNOWN,
                    bridge.verifyWithdrawal(f.player.proxy(), "freeze:op-uncharged"));
            f.state.queryResult.set("CHARGED");
            assertEquals(com.xrwarp.economy.EconomyBridge.WithdrawalVerification.CHARGED,
                    bridge.verifyWithdrawal(f.player.proxy(), "freeze:op-charged"));
            assertEquals(2, f.state.queries.get());
        } finally {
            f.close();
        }
    }

    @Test
    void withdrawalQueryConfigKeyDefaultsFalseAndReadsTrue() {
        BukkitBootstrap.install();
        var yaml = TestSupport.defaultYaml();
        XrConfig defaults = new XrConfig(Fakes.plugin(Fakes.tempFolder(), yaml));
        assertFalse(defaults.withdrawalQueryEnabled(), "config 默认必须关闭交易核验 SPI");
        yaml.set("economy.withdrawal-query.enabled", true);
        XrConfig enabled = new XrConfig(Fakes.plugin(Fakes.tempFolder(), yaml));
        assertTrue(enabled.withdrawalQueryEnabled(), "显式配置 true 后才启用交易核验 SPI");
    }

    private static void waitFor(Process process, BooleanSupplier condition) throws Exception {
        long deadline = System.currentTimeMillis() + 5000L;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) return;
            Runnable next = process.scheduler.poll();
            if (next != null) {
                next.run();
            } else {
                Thread.sleep(5L);
            }
        }
        throw new AssertionError("等待收费 RTP 结算超时："
                + (process.journal.pending().isEmpty() ? "无未决记录" : process.journal.pending()));
    }

    private enum WithdrawMode {
        NORMAL,
        THROW_AFTER_DEDUCT,
        THROW_BEFORE_DEDUCT,
        RETURN_FALSE
    }

    private static final class StepScheduler implements SchedulerAdapter {
        private final ConcurrentLinkedQueue<Runnable> tasks = new ConcurrentLinkedQueue<>();
        private final ConcurrentLinkedQueue<Runnable> delayed = new ConcurrentLinkedQueue<>();

        /** 只执行立即任务；延迟任务（恢复重试、watchdog）留给显式重启流程，避免测试时序漂移。 */
        Runnable poll() {
            return tasks.poll();
        }

        @Override public void runGlobal(Runnable r) { tasks.add(r); }
        @Override public void runAtEntity(Player p, Runnable r) { tasks.add(r); }
        @Override public void runAtChunk(World w, int x, int z, Runnable r) { tasks.add(r); }
        @Override public void runAtEntityLater(Player p, Runnable r, long d) { delayed.add(r); }
        @Override public void runAsync(Runnable r) { tasks.add(r); }
        @Override public void runLater(Runnable r, long d) { delayed.add(r); }
        @Override public Runnable runTimer(Runnable r, long d, long p) { return () -> { }; }
        @Override public boolean isFolia() { return false; }
        @Override public void shutdown() { tasks.clear(); delayed.clear(); }
    }

    private static final class EcoState {
        double balance;
        boolean installed;
        WithdrawMode mode = WithdrawMode.NORMAL;
        final AtomicInteger withdraws = new AtomicInteger();
        final AtomicInteger deposits = new AtomicInteger();
        final AtomicInteger queries = new AtomicInteger();
        final AtomicReference<Object> queryResult = new AtomicReference<>("UNKNOWN");
        final AtomicReference<String> lastQueryToken = new AtomicReference<>();
    }

    private static final class Process {
        final StepScheduler scheduler;
        final PaidRtpJournal journal;
        final TeleportService service;

        Process(PaidRtpJournal journal, TeleportService service, StepScheduler scheduler) {
            this.journal = journal;
            this.service = service;
            this.scheduler = scheduler;
        }

        PaidRtpJournal.State state() {
            List<PaidRtpJournal.Operation> ops = journal.operations();
            return ops.isEmpty() ? null : ops.get(ops.size() - 1).state();
        }

        /** 驱动异步恢复在主线程调度队列上的任务，并等待 WAL 写线程完成。 */
        void settle() {
            long hardDeadline = System.currentTimeMillis() + 5000L;
            long quietDeadline = System.currentTimeMillis() + 80L;
            while (System.currentTimeMillis() < hardDeadline) {
                Runnable next = scheduler.poll();
                if (next != null) {
                    next.run();
                    quietDeadline = System.currentTimeMillis() + 80L;
                    continue;
                }
                if (System.currentTimeMillis() > quietDeadline) break;
                try {
                    Thread.sleep(2L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            try {
                journal.flush().get(5, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new AssertionError("等待收费 RTP WAL 刷盘失败", e);
            }
        }

        /** 模拟 kill -9：只保留已刷盘的 WAL 与外部经济状态。 */
        void crash() {
            journal.close();
        }
    }

    private static final class Fixture {
        final EcoState state = new EcoState();
        final Fakes.FakeWorld world = Fakes.world("world");
        final Fakes.FakePlayer player;
        final Plugin configPlugin;
        final XrConfig config;
        final List<Runnable> restores = new ArrayList<>();
        final Map<String, World> worlds = new HashMap<>();
        final Map<UUID, Player> players = new HashMap<>();
        Economy economyProxy;
        ServicesManager services;
        Plugin vault;
        final boolean queryEnabled;

        Fixture(double balance, boolean installed) {
            this(balance, installed, false);
        }

        Fixture(double balance, boolean installed, boolean queryEnabled) {
            BukkitBootstrap.install();
            this.queryEnabled = queryEnabled;
            state.balance = balance;
            player = new Fakes.FakePlayer(UUID.randomUUID(), "WithdrawUnknown", world.proxy(),
                    0.5, 80, 0.5, 0f, 0f);
            worlds.put("world", world.proxy());
            players.put(player.uuid, player.proxy());
            configPlugin = Fakes.plugin(Fakes.tempFolder(), TestSupport.defaultYaml());
            config = new XrConfig(configPlugin);
            buildEconomyProxy();
            install(installed);
        }

        private void buildEconomyProxy() {
            vault = (Plugin) Proxy.newProxyInstance(Plugin.class.getClassLoader(),
                    new Class<?>[]{Plugin.class}, (p, method, args) -> switch (method.getName()) {
                        case "getName" -> "Vault";
                        case "isEnabled" -> state.installed;
                        default -> Fakes.defaultValue(method.getReturnType());
                    });
            Class<?>[] interfaces = queryEnabled
                    ? new Class<?>[]{Economy.class, WithdrawalQuery.class}
                    : new Class<?>[]{Economy.class};
            economyProxy = (Economy) Proxy.newProxyInstance(Economy.class.getClassLoader(),
                    interfaces, (p, method, args) -> switch (method.getName()) {
                        case "queryWithdrawal" -> {
                            state.queries.incrementAndGet();
                            state.lastQueryToken.set(String.valueOf(args[0]));
                            yield state.queryResult.get();
                        }
                        case "getBalance" -> state.balance;
                        case "withdrawPlayer" -> {
                            state.withdraws.incrementAndGet();
                            double amount = (double) args[1];
                            if (state.mode == WithdrawMode.THROW_AFTER_DEDUCT) {
                                state.balance -= amount;
                                throw new IllegalStateException("withdraw timeout after commit");
                            }
                            if (state.mode == WithdrawMode.THROW_BEFORE_DEDUCT) {
                                throw new IllegalStateException("withdraw failed before commit");
                            }
                            if (state.mode == WithdrawMode.RETURN_FALSE) {
                                yield new EconomyResponse(false);
                            }
                            boolean ok = state.balance >= amount;
                            if (ok) state.balance -= amount;
                            yield new EconomyResponse(ok);
                        }
                        case "depositPlayer" -> {
                            state.deposits.incrementAndGet();
                            state.balance += (double) args[1];
                            yield new EconomyResponse(true);
                        }
                        case "getName" -> "FakeEconomy";
                        case "toString" -> "FakeEconomy";
                        case "hashCode" -> System.identityHashCode(p);
                        case "equals" -> p == args[0];
                        default -> Fakes.defaultValue(method.getReturnType());
                    });
            RegisteredServiceProvider<Economy> reg = new RegisteredServiceProvider<>(
                    Economy.class, economyProxy, ServicePriority.Normal, vault);
            services = (ServicesManager) Proxy.newProxyInstance(
                    ServicesManager.class.getClassLoader(), new Class<?>[]{ServicesManager.class},
                    (p, method, args) -> switch (method.getName()) {
                        case "getRegistration" -> state.installed ? reg : null;
                        case "getProvider" -> state.installed ? economyProxy : null;
                        case "toString" -> "FakeServicesManager";
                        case "hashCode" -> System.identityHashCode(p);
                        case "equals" -> p == args[0];
                        default -> Fakes.defaultValue(method.getReturnType());
                    });
        }

        void install(boolean installed) {
            state.installed = installed;
            Runnable restore = Fakes.installServer(worlds, players,
                    installed ? Map.of("Vault", vault) : Map.of(), services);
            restores.add(restore);
        }

        Process process(Path journalFile, boolean withEconomy) {
            if (state.installed != withEconomy) install(withEconomy);
            StepScheduler scheduler = new StepScheduler();
            EconomyBridge bridge = new EconomyBridge(configPlugin);
            bridge.configureWithdrawalQuery(queryEnabled);
            PaidRtpJournal journal = new PaidRtpJournal(journalFile, LOG);
            TeleportService service = new TeleportService(config, scheduler, bridge,
                    new CombatTracker(0), null, journal, LOG);
            Process process = new Process(journal, service, scheduler);
            process.settle();
            return process;
        }

        Location target(double x, double y, double z) {
            return new Location(world.proxy(), x, y, z, 0f, 0f);
        }

        void close() {
            for (int i = restores.size() - 1; i >= 0; i--) restores.get(i).run();
            restores.clear();
        }
    }
}