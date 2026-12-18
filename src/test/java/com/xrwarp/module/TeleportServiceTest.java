package com.xrwarp.module;

import com.xrwarp.economy.EconomyBridge;
import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.Fakes;
import com.xrwarp.testutil.TestSupport;
import com.xrwarp.util.CombatTracker;
import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.ServicesManager;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 传送唯一流程编排：前置校验、扣费退款、超时 watchdog、关服结算与动画联动。 */
public final class TeleportServiceTest {

    @BeforeAll
    static void bootstrap() {
        BukkitBootstrap.install();
    }

    @Test
    void precheckCoversAllRejectionsAndSuccess() {
        EcoFixture eco = new EcoFixture(100, 5);
        try {
            Fixture f = new Fixture(eco);
            Fakes.FakePlayer player = f.player();
            CombatTracker combat = new CombatTracker(15);
            TeleportService service = f.service(combat, null);

            assertTrue(service.precheck(player.proxy(), 10, 0).ok());
            player.online = false;
            assertFalse(service.precheck(player.proxy(), 0, 0).ok());
            player.online = true;
            player.dead = true;
            assertFalse(service.precheck(player.proxy(), 0, 0).ok());
            player.dead = false;
            player.insideVehicle = true;
            assertFalse(service.precheck(player.proxy(), 0, 0).ok());
            player.insideVehicle = false;
            tagCombat(combat, player.uuid);
            assertTrue(service.precheck(player.proxy(), 0, 0).reason().contains("战斗"));
            combat.refresh(0);
            assertFalse(combat.isTagged(player.uuid));
            assertFalse(service.precheck(player.proxy(), 150, 0).ok(), "余额不足应拒绝");
            assertTrue(service.precheck(player.proxy(), 5, 0).ok());

            // 冷却：手动把成功时间写进表，验证按配置秒数拦截。
            service.teleport(player.proxy(), f.target(10, 80, 10), 0, null, null);
            TeleportService.CheckResult cooled = service.precheck(player.proxy(), 0, 60);
            assertFalse(cooled.ok());
            assertTrue(cooled.reason().contains("冷却"));

            // 经济不可用或经济实现抛异常时也不能放行收费传送。
            EcoFixture none = new EcoFixture(0, 0, false);
            Fixture f2 = new Fixture(none);
            TeleportService noEco = f2.service(new CombatTracker(0), null);
            assertFalse(noEco.precheck(f2.player().proxy(), 1, 0).ok());
            f2.close();
            none.close();
            eco.state.throwOnBalance = true;
            assertFalse(service.precheck(player.proxy(), 5, 0).ok(), "余额查询异常按余额不足失败关闭");
            eco.state.throwOnBalance = false;
        } finally {
            eco.close();
        }
    }

    @Test
    void directTeleportSuccessFailureRefundAndInvalidTarget() {
        EcoFixture eco = new EcoFixture(100, 5);
        try {
            Fixture f = new Fixture(eco);
            Fakes.FakePlayer player = f.player();
            TeleportService service = f.service(new CombatTracker(0), null);
            AtomicInteger ok = new AtomicInteger();
            AtomicInteger fail = new AtomicInteger();

            // 无效目标（NaN / 越界高度）直接失败且不扣费。
            service.teleport(player.proxy(), new Location(f.world.proxy(), Double.NaN, 80, 0),
                    10, ok::incrementAndGet, fail::incrementAndGet);
            assertEquals(1, fail.get());
            assertEquals(100, eco.state.balance, 1e-9);
            service.teleport(player.proxy(), new Location(f.world.proxy(), 5, 999, 5),
                    0, ok::incrementAndGet, fail::incrementAndGet);
            assertEquals(2, fail.get());

            // 扣费失败：不传送、不重复回调。
            eco.state.withdrawSuccess = false;
            service.teleport(player.proxy(), f.target(10, 80, 10), 10,
                    ok::incrementAndGet, fail::incrementAndGet);
            assertEquals(0, ok.get());
            assertEquals(3, fail.get());
            assertEquals(100, eco.state.balance, 1e-9);
            eco.state.withdrawSuccess = true;

            // 成功：扣费、teleportAsync、成功回调各一次。
            service.teleport(player.proxy(), f.target(10, 80, 10), 10,
                    ok::incrementAndGet, fail::incrementAndGet);
            assertEquals(1, ok.get());
            assertEquals(3, fail.get());
            assertEquals(90, eco.state.balance, 1e-9);
            assertEquals(10, player.location.getX(), 1e-9);

            // teleportAsync 返回 false：失败回调 + 原路退款。
            player.teleportAsyncSuccess = false;
            service.teleport(player.proxy(), f.target(12, 80, 12), 10,
                    ok::incrementAndGet, fail::incrementAndGet);
            assertEquals(1, ok.get());
            assertEquals(4, fail.get());
            assertEquals(90, eco.state.balance, 1e-9, "传送失败必须退款");
            player.teleportAsyncSuccess = true;

            // precheck 通过但实际传送前进入战斗：必须二次拦截并退款。
            CombatTracker combat = new CombatTracker(30);
            TeleportService guarded = f.service(combat, null);
            tagCombat(combat, player.uuid);
            guarded.teleport(player.proxy(), f.target(8, 80, 8), 5,
                    ok::incrementAndGet, fail::incrementAndGet);
            assertEquals(5, fail.get());
            assertEquals(90, eco.state.balance, 1e-9);

            // 服务关闭后提交不能再启动传送。
            guarded.shutdown();
            guarded.teleport(player.proxy(), f.target(8, 80, 8), 0,
                    ok::incrementAndGet, fail::incrementAndGet);
            assertEquals(6, fail.get());
        } finally {
            eco.close();
        }
    }

    @Test
    void watchdogAndShutdownSettleHeldTeleportWithRefund() {
        EcoFixture eco = new EcoFixture(100, 5);
        try {
            Fixture f = new Fixture(eco);
            Fakes.FakePlayer player = f.player();
            TeleportService service = f.service(new CombatTracker(0), null);
            AtomicInteger ok = new AtomicInteger();
            AtomicInteger fail = new AtomicInteger();

            player.holdTeleportAsync = true;
            service.teleport(player.proxy(), f.target(10, 80, 10), 10,
                    ok::incrementAndGet, fail::incrementAndGet);
            assertEquals(90, eco.state.balance, 1e-9);
            assertEquals(0, ok.get() + fail.get());
            f.scheduler.advanceTicks(401);
            assertEquals(1, fail.get(), "watchdog 超时必须失败结算");
            assertEquals(100, eco.state.balance, 1e-9, "watchdog 失败必须退款");

            // 关服时在途传送也要按失败退款并只回调一次。
            service.teleport(player.proxy(), f.target(14, 80, 14), 10,
                    ok::incrementAndGet, fail::incrementAndGet);
            assertEquals(90, eco.state.balance, 1e-9);
            service.shutdown();
            assertEquals(2, fail.get());
            assertEquals(100, eco.state.balance, 1e-9);
            service.shutdown();
            assertEquals(2, fail.get());
        } finally {
            eco.close();
        }
    }

    @Test
    void animatedTeleportCompletesThroughAnimationAndChargesOnce() {
        EcoFixture eco = new EcoFixture(100, 5);
        try {
            Fixture f = new Fixture(eco);
            Fakes.FakePlayer player = f.player();
            Plugin plugin = Fakes.plugin(Fakes.tempFolder(), TestSupport.defaultYaml());
            var config = new com.xrwarp.config.XrConfig(plugin);
            var recovery = new com.xrwarp.animation.AnimationRecovery(plugin, f.scheduler);
            var animation = new com.xrwarp.animation.RtpAnimationService(plugin, config,
                    f.scheduler, recovery);
            TeleportService service = f.service(new CombatTracker(0), animation);
            AtomicInteger ok = new AtomicInteger();
            AtomicInteger fail = new AtomicInteger();
            Location target = f.target(20, 80, 20);
            service.teleport(player.proxy(), target, 10, ok::incrementAndGet, fail::incrementAndGet);
            long startDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            // 恢复记录由专用 IO 线程异步落盘；只有逐 tick 推进测试调度器才会把回调切回主线程，
            // 避免测试线程与 IO 线程并发读写假调度器队列造成偶发未启动。
            while (System.nanoTime() < startDeadline && !player.noPhysics
                    && ok.get() == 0 && fail.get() == 0) {
                f.scheduler.advanceTicks(1);
                try { Thread.sleep(2L); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            for (int i = 0; i < 1200 && ok.get() == 0 && fail.get() == 0; i++) {
                f.scheduler.advanceTicks(1);
            }
            assertEquals(1, ok.get(), "动画完成后应结算成功");
            assertEquals(0, fail.get());
            assertEquals(90, eco.state.balance, 1e-9, "动画成功只扣一次费");
            assertEquals(20, player.location.getX(), 1e-6);
            assertEquals(20, player.location.getZ(), 1e-6);
            assertEquals(0, recovery.pending());
            assertFalse(animation.isAnimating(player.uuid));
            service.shutdown();
        } finally {
            eco.close();
        }
    }

    private static void tagCombat(CombatTracker combat, UUID uuid) {
        try {
            var field = CombatTracker.class.getDeclaredField("tagged");
            field.setAccessible(true);
            @SuppressWarnings("unchecked")
            var map = (Map<UUID, Long>) field.get(combat);
            map.put(uuid, System.currentTimeMillis() + 15_000L);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final class Fixture {
        final Fakes.FakeWorld world = Fakes.world("world");
        final Fakes.SyncScheduler scheduler = new Fakes.SyncScheduler();
        final Runnable restore;
        final EconomyBridge economy;

        Fixture(EcoFixture eco) {
            Map<World, Boolean> worlds = new HashMap<>();
            Map<String, World> map = new HashMap<>();
            map.put("world", world.proxy());
            restore = Fakes.installServer(map, new HashMap<>(), eco.plugins, eco.services);
            eco.restores.add(restore);
            Plugin plugin = Fakes.plugin(Fakes.tempFolder(), TestSupport.defaultYaml());
            economy = new EconomyBridge(plugin);
        }

        Fakes.FakePlayer player() {
            return new Fakes.FakePlayer(UUID.randomUUID(), "TpTester", world.proxy(),
                    0.5, 80, 0.5, 0f, 0f);
        }

        Location target(double x, double y, double z) {
            return new Location(world.proxy(), x, y, z, 0f, 0f);
        }

        TeleportService service(CombatTracker combat,
                                com.xrwarp.animation.RtpAnimationService animation) {
            Plugin plugin = Fakes.plugin(Fakes.tempFolder(), TestSupport.defaultYaml());
            var config = new com.xrwarp.config.XrConfig(plugin);
            return new TeleportService(config, scheduler, economy, combat, animation);
        }

        void close() {
            restore.run();
        }
    }

    private static final class EcoState {
        double balance;
        boolean withdrawSuccess = true;
        boolean throwOnBalance;
    }

    private static final class EcoFixture {
        final EcoState state = new EcoState();
        final Map<String, Plugin> plugins;
        final ServicesManager services;
        final java.util.List<Runnable> restores = new java.util.ArrayList<>();

        EcoFixture(double balance, double ignored) {
            this(balance, ignored, true);
        }

        EcoFixture(double balance, double ignored, boolean installed) {
            state.balance = balance;
            if (!installed) {
                plugins = Map.of();
                services = null;
                return;
            }
            Plugin vault = (Plugin) Proxy.newProxyInstance(Plugin.class.getClassLoader(),
                    new Class<?>[]{Plugin.class}, (p, method, args) -> switch (method.getName()) {
                        case "getName" -> "Vault";
                        case "isEnabled" -> true;
                        default -> Fakes.defaultValue(method.getReturnType());
                    });
            Economy economy = (Economy) Proxy.newProxyInstance(Economy.class.getClassLoader(),
                    new Class<?>[]{Economy.class}, (p, method, args) -> switch (method.getName()) {
                        case "getBalance" -> {
                            if (state.throwOnBalance) throw new IllegalStateException("balance boom");
                            yield state.balance;
                        }
                        case "withdrawPlayer" -> {
                            double amount = (double) args[1];
                            boolean ok = state.withdrawSuccess && state.balance >= amount;
                            if (ok) state.balance -= amount;
                            yield new EconomyResponse(ok);
                        }
                        case "depositPlayer" -> {
                            state.balance += (double) args[1];
                            yield new EconomyResponse(true);
                        }
                        default -> Fakes.defaultValue(method.getReturnType());
                    });
            RegisteredServiceProvider<Economy> reg = new RegisteredServiceProvider<>(
                    Economy.class, economy, ServicePriority.Normal, vault);
            ServicesManager sm = (ServicesManager) Proxy.newProxyInstance(
                    ServicesManager.class.getClassLoader(), new Class<?>[]{ServicesManager.class},
                    (p, method, args) -> "getRegistration".equals(method.getName()) ? reg
                            : Fakes.defaultValue(method.getReturnType()));
            plugins = Map.of("Vault", vault);
            services = sm;
        }

        void close() {
            for (int i = restores.size() - 1; i >= 0; i--) restores.get(i).run();
            restores.clear();
        }
    }
}