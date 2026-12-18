package com.xrwarp.module;

import com.xrwarp.config.XrConfig;
import com.xrwarp.economy.EconomyBridge;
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
import com.xrwarp.scheduler.SchedulerAdapter;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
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
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P2-03 收费 RTP 持久化恢复：模拟扣费后、动画前、teleportAsync 回调前、退款前后 kill -9，
 * 重启后核验余额、操作状态与幂等性；cost=0 路径无回归。
 */
public final class PaidRtpCrashRecoveryTest {

    private static final Logger LOG = Logger.getLogger("PaidRtpCrashRecoveryTest");

    @BeforeAll
    static void bootstrap() {
        BukkitBootstrap.install();
        LOG.setLevel(Level.OFF);
    }

    @Test
    void crashAfterDeductionBeforeAnimationAndCallbackRefundsExactlyOnce() throws Exception {
        Fixture f = new Fixture(100, true);
        try {
            Path journalFile = Files.createTempDirectory("xrwarp-paid-rtp").resolve("paid.tsv");
            // 1) 扣费成功并落盘 PAID 后、动画/直传启动前立即“断电”：扣款保留在 PAID，重启必须退款。
            Process p1 = f.process(journalFile, true);
            p1.service.teleport(f.player.proxy(), f.target(10, 80, 10), 10,
                    () -> { }, () -> { });
            waitFor(p1, () -> f.state.balance == 90 && p1.state() == PaidRtpJournal.State.PAID);
            p1.journal.flush().get(5, TimeUnit.SECONDS);
            assertTrue(Files.readString(journalFile).contains("\tPAID\t"),
                    "扣费成功后必须先持久化 PAID 再启动动画/传送");
            p1.crash();

            // 2) 重启恢复：PAID 未确认传送，自动退款一次并写 REFUNDED。
            Process p2 = f.process(journalFile, true);
            p2.journal.flush().get(5, TimeUnit.SECONDS);
            assertEquals(100.0, f.state.balance, 1e-9, "扣费后崩溃重启必须退款");
            assertEquals(1, f.state.deposits.get());
            assertEquals(PaidRtpJournal.State.REFUNDED, p2.state());
            // 重复恢复/再次重启不得重复退款。
            p2.service.recoverPendingPaidOperations();
            p2.crash();
            Process p3 = f.process(journalFile, true);
            p3.journal.flush().get(5, TimeUnit.SECONDS);
            assertEquals(100.0, f.state.balance, 1e-9, "已退款终态不得重复入账");
            assertEquals(1, f.state.deposits.get());

            // 3) teleportAsync 回调前崩溃：异步传送挂起未落地，重启同样退款且不重复扣费。
            f.reset();
            Path holdFile = Files.createTempDirectory("xrwarp-paid-hold").resolve("paid.tsv");
            f.player.holdTeleportAsync = true;
            Process p4 = f.process(holdFile, true);
            p4.service.teleport(f.player.proxy(), f.target(12, 80, 12), 10,
                    () -> { }, () -> { });
            waitFor(p4, () -> f.state.balance == 90
                    && f.player.pendingTeleportAsync != null
                    && p4.state() == PaidRtpJournal.State.PAID);
            p4.journal.flush().get(5, TimeUnit.SECONDS);
            p4.crash();
            f.player.holdTeleportAsync = false;
            Process p5 = f.process(holdFile, true);
            p5.journal.flush().get(5, TimeUnit.SECONDS);
            assertEquals(100.0, f.state.balance, 1e-9, "teleportAsync 未确认崩溃必须退款");
            assertEquals(1, f.state.withdraws.get(), "同一次操作只允许扣费一次");
            assertEquals(1, f.state.deposits.get());
            assertEquals(PaidRtpJournal.State.REFUNDED, p5.state());
        } finally {
            f.close();
        }
    }

    @Test
    void crashAfterTeleportLandedBeforeJournalSuccessKeepsSingleCharge() throws Exception {
        Fixture f = new Fixture(100, true);
        try {
            Path journalFile = Files.createTempDirectory("xrwarp-paid-landed").resolve("paid.tsv");
            Process p1 = f.process(journalFile, true);
            p1.service.teleport(f.player.proxy(), f.target(20, 80, 20), 10,
                    () -> { }, () -> { });
            waitFor(p1, () -> f.state.balance == 90 && p1.state() == PaidRtpJournal.State.PAID);
            p1.journal.flush().get(5, TimeUnit.SECONDS);
            // 玩家已经实际落到目标点，但终态 SUCCESS 还没写入就崩溃。
            f.player.location.setX(20.0);
            f.player.location.setY(80.0);
            f.player.location.setZ(20.0);
            p1.crash();

            Process p2 = f.process(journalFile, true);
            p2.journal.flush().get(5, TimeUnit.SECONDS);
            assertEquals(PaidRtpJournal.State.SUCCESS, p2.state(),
                    "玩家已在目标点时应补写 SUCCESS 而不是退款");
            assertEquals(90.0, f.state.balance, 1e-9, "成功传送的最终余额变化应与正常成功一致");
            assertEquals(0, f.state.deposits.get());
            p2.crash();
            Process p3 = f.process(journalFile, true);
            p3.journal.flush().get(5, TimeUnit.SECONDS);
            assertEquals(90.0, f.state.balance, 1e-9);
            assertEquals(0, f.state.deposits.get());
        } finally {
            f.close();
        }
    }

    @Test
    void crashBeforeAndAfterRefundNeverDoubleCreditsOrRetainsOnDisabledVault() throws Exception {
        Fixture f = new Fixture(100, true);
        try {
            Path dir = Files.createTempDirectory("xrwarp-paid-refund");
            Path paidFile = dir.resolve("paid.tsv");
            Process p1 = f.process(paidFile, true);
            p1.service.teleport(f.player.proxy(), f.target(8, 80, 8), 10,
                    () -> { }, () -> { });
            waitFor(p1, () -> f.state.balance == 90 && p1.state() == PaidRtpJournal.State.PAID);
            p1.journal.flush().get(5, TimeUnit.SECONDS);
            byte[] paidSnapshot = Files.readAllBytes(paidFile);
            p1.crash();

            // 退款前 kill：重启只退一次。
            Process before = f.process(paidFile, true);
            before.journal.flush().get(5, TimeUnit.SECONDS);
            assertEquals(100.0, f.state.balance, 1e-9);
            assertEquals(1, f.state.deposits.get());
            assertEquals(PaidRtpJournal.State.REFUNDED, before.state());
            before.crash();

            // 退款后、终态 REFUNDED 落盘前 kill：模拟经济服务已入账但日志仍停在 PAID。
            Path afterRefundFile = dir.resolve("after-refund.tsv");
            Files.write(afterRefundFile, paidSnapshot);
            f.state.balance = 100.0; // 经济侧退款已成功，日志未写终态
            int depositsBefore = f.state.deposits.get();
            Process after = f.process(afterRefundFile, true);
            after.journal.flush().get(5, TimeUnit.SECONDS);
            assertEquals(100.0, f.state.balance, 1e-9, "已到账的退款不得重复发放");
            assertEquals(depositsBefore, f.state.deposits.get(), "不得重复调用 deposit");
            assertEquals(PaidRtpJournal.State.REFUNDED, after.state());
            after.crash();

            // Vault 未启用：必须保留未决记录，不得当作已退款；经济恢复后再重试退款。
            Path noVaultFile = dir.resolve("no-vault.tsv");
            Files.write(noVaultFile, paidSnapshot);
            f.state.balance = 90.0;
            f.state.deposits.set(0);
            Process noVault = f.process(noVaultFile, false);
            noVault.journal.flush().get(5, TimeUnit.SECONDS);
            assertEquals(PaidRtpJournal.State.PAID, noVault.state(),
                    "经济服务未启用时不得把未决记录写成已退款");
            assertEquals(90.0, f.state.balance, 1e-9);
            assertEquals(0, f.state.deposits.get());
            noVault.crash();

            Process restored = f.process(noVaultFile, true);
            restored.journal.flush().get(5, TimeUnit.SECONDS);
            assertEquals(PaidRtpJournal.State.REFUNDED, restored.state());
            assertEquals(100.0, f.state.balance, 1e-9);
            assertEquals(1, f.state.deposits.get());
        } finally {
            f.close();
        }
    }

    @Test
    void beginInferenceAndAmbiguousBalanceRetry() throws Exception {
        Fixture f = new Fixture(100, true);
        try {
            Path dir = Files.createTempDirectory("xrwarp-paid-begin");
            UUID playerId = f.player.uuid;

            // BEGIN 且余额仍为扣费前 → 视为未扣费，写 FAILED 不退款。
            Path unpaid = dir.resolve("unpaid.tsv");
            paidJournalWrite(unpaid, playerId, 10, 100);
            Process p1 = f.process(unpaid, true);
            p1.journal.flush().get(5, TimeUnit.SECONDS);
            assertEquals(PaidRtpJournal.State.FAILED, p1.state());
            assertEquals(0, f.state.deposits.get());
            assertEquals(100.0, f.state.balance, 1e-9);
            p1.crash();

            // BEGIN 但余额已扣除（扣费后、PAID 落盘前 kill）→ 补写 PAID 并退款一次。
            Path paidBeforeJournal = dir.resolve("paid-before-journal.tsv");
            paidJournalWrite(paidBeforeJournal, playerId, 10, 100);
            f.state.balance = 90.0;
            f.state.deposits.set(0);
            Process p2 = f.process(paidBeforeJournal, true);
            p2.journal.flush().get(5, TimeUnit.SECONDS);
            assertEquals(PaidRtpJournal.State.REFUNDED, p2.state());
            assertEquals(100.0, f.state.balance, 1e-9);
            assertEquals(1, f.state.deposits.get());
            p2.crash();

            // 余额既不是扣费前也不是扣费后 → 保留 BEGIN 重试，不猜测扣费/退款。
            Path ambiguous = dir.resolve("ambiguous.tsv");
            paidJournalWrite(ambiguous, playerId, 10, 100);
            f.state.balance = 50.0;
            f.state.deposits.set(0);
            Process p3 = f.process(ambiguous, true);
            p3.journal.flush().get(5, TimeUnit.SECONDS);
            assertEquals(PaidRtpJournal.State.BEGIN, p3.state());
            assertEquals(0, f.state.deposits.get());
            assertEquals(50.0, f.state.balance, 1e-9);
            p3.crash();
        } finally {
            f.close();
        }
    }

    @Test
    void operationIdIdempotencyAndCostZeroNoJournalRegression() throws Exception {
        Fixture f = new Fixture(100, true);
        try {
            Path dir = Files.createTempDirectory("xrwarp-paid-idempotent");
            Path file = dir.resolve("idempotent.tsv");
            PaidRtpJournal journal = new PaidRtpJournal(file, LOG);
            UUID id = UUID.randomUUID();
            String op = "op-dup-1";
            PaidRtpJournal.Operation begin = new PaidRtpJournal.Operation(op, id, "Paid",
                    10, 100, "world", 1, 80, 1, PaidRtpJournal.State.BEGIN,
                    System.currentTimeMillis());
            journal.begin(begin);
            journal.begin(begin); // 重复 BEGIN 不得重复写入
            journal.markPaid(op);
            journal.markPaid(op); // 重复 PAID 幂等
            journal.markRefunded(op);
            journal.markRefunded(op); // 重复退款状态幂等
            journal.markSuccess(op);  // 终态不可回退
            journal.flush().get(5, TimeUnit.SECONDS);
            journal.close();
            List<String> lines = new ArrayList<>();
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (!line.startsWith("#") && line.contains(op)) lines.add(line);
            }
            assertEquals(3, lines.size(), "仅应记录 BEGIN → PAID → REFUNDED 三次状态变更");
            assertTrue(lines.get(0).contains("\tBEGIN\t"));
            assertTrue(lines.get(1).contains("\tPAID\t"));
            assertTrue(lines.get(2).contains("\tREFUNDED\t"));
            assertFalse(Files.readString(file).contains("\tSUCCESS\t"));

            // cost=0 路径不产生任何经济日志，也不触碰经济服务。
            Path freeFile = dir.resolve("free.tsv");
            Process free = f.process(freeFile, true);
            AtomicInteger ok = new AtomicInteger();
            AtomicInteger fail = new AtomicInteger();
            free.service.teleport(f.player.proxy(), f.target(4, 80, 4), 0,
                    ok::incrementAndGet, fail::incrementAndGet);
            waitFor(free, () -> ok.get() + fail.get() == 1);
            free.journal.flush().get(5, TimeUnit.SECONDS);
            assertEquals(1, ok.get(), "免费传送应正常完成");
            assertEquals(0, fail.get());
            assertEquals(0, free.journal.operations().size());
            assertFalse(Files.exists(freeFile), "cost=0 不应创建收费日志文件");
            assertEquals(0, f.state.withdraws.get());
            assertEquals(0, f.state.deposits.get());
            free.crash();
        } finally {
            f.close();
        }
    }

    private static void paidJournalWrite(Path file, UUID playerId, double amount,
                                         double balanceBefore) throws Exception {
        PaidRtpJournal journal = new PaidRtpJournal(file, LOG);
        PaidRtpJournal.Operation begin = new PaidRtpJournal.Operation(
                UUID.randomUUID().toString(), playerId, "PaidRtp", amount, balanceBefore,
                "world", 10, 80, 10, PaidRtpJournal.State.BEGIN, System.currentTimeMillis());
        journal.begin(begin);
        journal.flush().get(5, TimeUnit.SECONDS);
        journal.close();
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
        throw new AssertionError("等待收费 RTP 状态超时："
                + (process.journal.pending().isEmpty() ? "无未决记录" : process.journal.pending()));
    }

    /** 单步调度器：每次只执行一条任务，便于精确停在扣费后、动画/传送启动前或回调前。 */
    private static final class StepScheduler implements SchedulerAdapter {
        private final ConcurrentLinkedQueue<Runnable> tasks = new ConcurrentLinkedQueue<>();

        Runnable poll() {
            return tasks.poll();
        }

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

    private static final class EcoState {
        double balance;
        boolean installed;
        final AtomicInteger withdraws = new AtomicInteger();
        final AtomicInteger deposits = new AtomicInteger();
        boolean withdrawSuccess = true;
        boolean depositSuccess = true;
        boolean throwOnBalance;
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

        /** 模拟 kill -9：不再触发在途定时器/关服退款，只保留已刷盘的 WAL 与外部经济状态。 */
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

        Fixture(double balance, boolean installed) {
            BukkitBootstrap.install();
            state.balance = balance;
            player = new Fakes.FakePlayer(UUID.randomUUID(), "PaidRtp", world.proxy(),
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
            economyProxy = (Economy) Proxy.newProxyInstance(Economy.class.getClassLoader(),
                    new Class<?>[]{Economy.class}, (p, method, args) -> switch (method.getName()) {
                        case "getBalance" -> {
                            if (state.throwOnBalance) throw new IllegalStateException("balance boom");
                            yield state.balance;
                        }
                        case "withdrawPlayer" -> {
                            state.withdraws.incrementAndGet();
                            double amount = (double) args[1];
                            boolean ok = state.withdrawSuccess && state.balance >= amount;
                            if (ok) state.balance -= amount;
                            yield new EconomyResponse(ok);
                        }
                        case "depositPlayer" -> {
                            state.deposits.incrementAndGet();
                            double amount = (double) args[1];
                            boolean ok = state.depositSuccess;
                            if (ok) state.balance += amount;
                            yield new EconomyResponse(ok);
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
            PaidRtpJournal journal = new PaidRtpJournal(journalFile, LOG);
            TeleportService service = new TeleportService(config, scheduler, bridge,
                    new CombatTracker(0), null, journal, LOG);
            return new Process(journal, service, scheduler);
        }

        Location target(double x, double y, double z) {
            return new Location(world.proxy(), x, y, z, 0f, 0f);
        }

        void reset() {
            state.balance = 100.0;
            state.withdraws.set(0);
            state.deposits.set(0);
            state.withdrawSuccess = true;
            state.depositSuccess = true;
            state.throwOnBalance = false;
            player.online = true;
            player.dead = false;
            player.insideVehicle = false;
            player.holdTeleportAsync = false;
            player.pendingTeleportAsync = null;
            player.teleportAsyncSuccess = true;
            player.location.setWorld(world.proxy());
            player.location.setX(0.5);
            player.location.setY(80.0);
            player.location.setZ(0.5);
        }

        void close() {
            for (int i = restores.size() - 1; i >= 0; i--) restores.get(i).run();
            restores.clear();
        }
    }
}