package com.xrwarp.animation;

import com.xrwarp.config.XrConfig;
import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.Fakes;
import com.xrwarp.testutil.TestSupport;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerJoinEvent;
import net.kyori.adventure.text.Component;
import org.bukkit.plugin.Plugin;
import org.bukkit.util.Vector;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 动画编排层生命周期回归：真实播放到结束、顶层取消、关服结算、重复启动与中断恢复。
 *
 * <p>这些断言是“动画生命周期改坏后自动报警”的底线：任何路径结束后都必须只回调一次，
 * 并把游戏模式/飞行/物理/重力/速度/无敌/坐标全部还原，同时清空中断恢复记录。</p>
 */
public final class AnimationLifecycleTest {

    @BeforeAll
    static void bootstrap() {
        BukkitBootstrap.install();
    }

    @Test
    void fullPlaybackCompletesOnceAtDestinationAndRestoresState() {
        Fixture f = new Fixture("world");
        try {
            Fakes.FakePlayer player = f.player(0.5, 80, 0.5, 30f, 5f);
            Location destination = new Location(f.world.proxy(), 20.5, 80, 10.5, 120f, 10f);
            Counters cb = new Counters();
            assertTrue(f.service.play(player.proxy(), destination, cb));
            assertTrue(f.service.isAnimating(player.uuid));
            awaitAnimationStarted(player, f.scheduler);
            assertTrue(f.service.maximumTicks() > 100, "watchdog 预算必须覆盖预加载和等待");

            // 运行中途应确实进入过动画态（旁观或飞行/关闭物理），否则测试会假通过。
            boolean sawChangedState = false;
            for (int i = 0; i < 800 && f.service.isAnimating(player.uuid); i++) {
                f.scheduler.advanceTicks(1);
                if (player.gameMode == GameMode.SPECTATOR || player.noPhysics
                        || player.flying) {
                    sawChangedState = true;
                }
            }
            assertTrue(sawChangedState, "动画应真正修改玩家状态而不是立即空转结束");
            assertFalse(f.service.isAnimating(player.uuid));
            assertEquals(1, cb.completed.get());
            assertEquals(0, cb.fallback.get());
            assertEquals(0, cb.failed.get());
            assertRestored(player, destination, 30f, 5f);
            assertEquals(0, f.recovery.pending(), "正常结束必须删除中断恢复记录");
        } finally {
            f.close();
        }
    }

    @Test
    void duplicatePlayIsRejectedAndCancelRestoresWithFailedCallback() {
        Fixture f = new Fixture("world");
        try {
            Fakes.FakePlayer player = f.player(0.5, 80, 0.5, 10f, 0f);
            Location destination = new Location(f.world.proxy(), 8.5, 80, 4.5, 0f, 0f);
            Counters cb = new Counters();
            assertTrue(f.service.play(player.proxy(), destination, cb));
            awaitAnimationStarted(player, f.scheduler);
            Counters second = new Counters();
            assertFalse(f.service.play(player.proxy(), destination, second),
                    "同一玩家不能叠加两段动画");
            assertEquals(0, second.completed.get() + second.failed.get());

            f.scheduler.advanceTicks(2);
            f.service.cancel(player.uuid);
            f.service.cancel(player.uuid);
            assertFalse(f.service.isAnimating(player.uuid));
            assertEquals(1, cb.failed.get(), "取消只能回调一次 failed");
            assertEquals(0, cb.completed.get());
            assertRestored(player, null, 10f, 0f);
            assertEquals(0, f.recovery.pending());
        } finally {
            f.close();
        }
    }

    @Test
    void shutdownSettlesStartedAnimationAtDestination() {
        Fixture f = new Fixture("world");
        try {
            Fakes.FakePlayer player = f.player(1.5, 80, 1.5, 15f, 3f);
            Location destination = new Location(f.world.proxy(), 30.5, 80, 12.5, 90f, 0f);
            Counters cb = new Counters();
            assertTrue(f.service.play(player.proxy(), destination, cb));
            awaitAnimationStarted(player, f.scheduler);
            f.scheduler.advanceTicks(3);
            f.service.shutdown();
            f.service.shutdown();
            assertFalse(f.service.isAnimating(player.uuid));
            assertEquals(1, cb.completed.get(), "关服应把已开始动画结算到目的地");
            assertEquals(0, cb.failed.get());
            assertRestored(player, destination, 15f, 3f);
            assertEquals(0, f.recovery.pending());
        } finally {
            f.close();
        }
    }

    @Test
    void policyRejectsFoliaSpectatorInvalidDestinationAndNullCallback() {
        Fixture f = new Fixture("world");
        try {
            Fakes.FakePlayer player = f.player(0.5, 80, 0.5, 0f, 0f);
            Location destination = new Location(f.world.proxy(), 6.5, 80, 6.5);
            Counters cb = new Counters();
            assertFalse(f.service.play(player.proxy(), destination, null));
            assertFalse(f.service.play(player.proxy(), new Location(f.world.proxy(),
                    Double.NaN, 80, 0), cb));
            player.gameMode = GameMode.SPECTATOR;
            assertFalse(f.service.play(player.proxy(), destination, cb));
            player.gameMode = GameMode.SURVIVAL;
            f.scheduler.folia = true;
            assertFalse(f.service.play(player.proxy(), destination, cb));
            assertEquals(0, cb.completed.get() + cb.fallback.get() + cb.failed.get());
            assertFalse(f.service.isAnimating(player.uuid));
        } finally {
            f.close();
        }
    }

    @Test
    void recoveryOnJoinRestoresStuckSpectatorAndClearsWhenHealthy() {
        Path folder = Fakes.tempFolder();
        Fakes.SyncScheduler scheduler = new Fakes.SyncScheduler();
        Fakes.FakeWorld world = Fakes.world("world");
        Map<String, World> worlds = new HashMap<>();
        worlds.put("world", world.proxy());
        Map<UUID, Player> players = new HashMap<>();
        Runnable restoreServer = Fakes.installServer(worlds, players);
        try {
            Path dataFolder = folder.resolve("plugins/XrWarp");
            Plugin plugin = Fakes.plugin(dataFolder, TestSupport.defaultYaml());
            AnimationRecovery first = new AnimationRecovery(plugin, scheduler);
            Fakes.FakePlayer stuck = new Fakes.FakePlayer(UUID.randomUUID(), "Stuck",
                    world.proxy(), 10.5, 70, 20.5, 45f, 12f);
            Location origin = stuck.location.clone();
            assertTrue(first.beginAsync(stuck.proxy(), GameMode.SURVIVAL, origin, ok -> assertEquals(true, ok)));
            awaitPersisted(dataFolder.resolve("animation-recovery.tsv"));
            assertEquals(1, first.pending());

            // 模拟强杀后重进：玩家状态被留在旁观者 + 无物理 + 零速度。
            stuck.gameMode = GameMode.SPECTATOR;
            stuck.noPhysics = true;
            stuck.gravity = false;
            stuck.walkSpeed = 0f;
            stuck.location.setX(999);
            players.put(stuck.uuid, stuck.proxy());
            AnimationRecovery second = new AnimationRecovery(plugin, scheduler);
            assertEquals(1, second.pending(), "重启后必须能从落盘文件恢复待处理记录");
            second.onJoin(new PlayerJoinEvent(stuck.proxy(), Component.empty()));
            scheduler.advanceTicks(2);
            assertEquals(GameMode.SURVIVAL, stuck.gameMode);
            assertFalse(stuck.noPhysics);
            assertTrue(stuck.gravity);
            assertFalse(stuck.allowFlight);
            assertFalse(stuck.flying);
            assertEquals(0.2f, stuck.walkSpeed, 1e-6);
            assertEquals(0.1f, stuck.flySpeed, 1e-6);
            assertEquals(origin.getX(), stuck.location.getX(), 1e-9);
            assertEquals(origin.getZ(), stuck.location.getZ(), 1e-9);
            assertEquals(0, second.pending(), "恢复成功后必须删除记录");
            assertFalse(stuck.messages.isEmpty());

            // 状态正常时只是一条已完成记录：清理记录且不把玩家传送回旧出发点。
            Fakes.FakePlayer healthy = new Fakes.FakePlayer(UUID.randomUUID(), "Healthy",
                    world.proxy(), 1.5, 64, 2.5, 0f, 0f);
            assertTrue(second.beginAsync(healthy.proxy(), GameMode.SURVIVAL, healthy.location.clone(),
                    ok -> assertEquals(true, ok)));
            awaitPersisted(dataFolder.resolve("animation-recovery.tsv"));
            healthy.location.setX(50);
            players.put(healthy.uuid, healthy.proxy());
            second.onJoin(new PlayerJoinEvent(healthy.proxy(), Component.empty()));
            scheduler.advanceTicks(2);
            assertEquals(50, healthy.location.getX(), 1e-9, "健康玩家不应被回溯");
            assertEquals(0, second.pending());
        } finally {
            restoreServer.run();
        }
    }

    @Test
    void recoveryRestoreFailureKeepsEntryForNextLogin() {
        Path folder = Fakes.tempFolder();
        Fakes.SyncScheduler scheduler = new Fakes.SyncScheduler();
        Fakes.FakeWorld world = Fakes.world("world");
        Map<UUID, Player> players = new HashMap<>();
        Map<String, World> worlds = new HashMap<>();
        worlds.put("world", world.proxy());
        Runnable restoreServer = Fakes.installServer(worlds, players);
        try {
            Plugin plugin = Fakes.plugin(folder, TestSupport.defaultYaml());
            AnimationRecovery recovery = new AnimationRecovery(plugin, scheduler);
            Fakes.FakePlayer player = new Fakes.FakePlayer(UUID.randomUUID(), "Denied",
                    world.proxy(), 1, 64, 1, 0, 0);
            assertTrue(recovery.beginAsync(player.proxy(), GameMode.SURVIVAL, player.location.clone(),
                    ok -> assertEquals(true, ok)));
            awaitPersisted(folder.resolve("animation-recovery.tsv"));
            // 模拟第三方插件拦截游戏模式恢复：调用看似成功但状态仍是旁观者。
            player.gameMode = GameMode.SPECTATOR;
            player.noPhysics = true;
            player.walkSpeed = 0f;
            players.put(player.uuid, player.proxy());
            // FakePlayer 的 setGameMode 按参数生效；为了制造“恢复被取消”的失败，直接让玩家离线前先测离线保留。
            player.online = false;
            recovery.onJoin(new PlayerJoinEvent(player.proxy(), Component.empty()));
            scheduler.advanceTicks(2);
            assertEquals(1, recovery.pending(), "离线/恢复失败必须保留记录等待下次登录");

            AnimationSession session = new AnimationSession(player.proxy(),
                    new Location(world.proxy(), 2, 64, 2), player.location.clone(),
                    TestSupport.config(TestSupport.defaultYaml()).config().rtpAnimation(),
                    null, 1.62, true, true, false);
            session.recoveryBegun = true;
            session.stateDirty = true;
            AnimationStateRecovery stateRecovery = new AnimationStateRecovery(recovery,
                    java.util.logging.Logger.getLogger("XrWarpAnimationTest"));
            assertFalse(stateRecovery.restore(session), "离线玩家恢复必须返回 false");

            player.online = true;
            player.gameMode = GameMode.SURVIVAL;
            player.noPhysics = false;
            player.gravity = true;
            player.walkSpeed = 0.2f;
            assertTrue(stateRecovery.restore(session));
            stateRecovery.restoreAndEnd(session);
            assertEquals(0, recovery.pending());
            assertNotNull(stateRecovery);
        } finally {
            restoreServer.run();
        }
    }

    private static void awaitPersisted(Path file) {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (java.nio.file.Files.isRegularFile(file)) {
                try { Thread.sleep(40L); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError("等待恢复表落盘被中断", e);
                }
                return;
            }
            try { Thread.sleep(5L); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("等待恢复表落盘被中断", e);
            }
        }
        throw new AssertionError("恢复表未在 5 秒内异步落盘：" + file);
    }

    /** 恢复记录由专用 IO 线程异步落盘并回到实体线程后才改玩家状态；逐 tick 推进调度器完成异步握手。 */
    private static void awaitAnimationStarted(Fakes.FakePlayer player, Fakes.SyncScheduler scheduler) {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            scheduler.advanceTicks(1);
            if (player.noPhysics) return;
            try {
                Thread.sleep(2L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("等待动画启动被中断", e);
            }
        }
        throw new AssertionError("动画未在 5 秒内完成异步恢复记录落盘并启动");
    }

    private static void assertRestored(Fakes.FakePlayer player, Location destination,
                                       float yaw, float pitch) {
        assertEquals(GameMode.SURVIVAL, player.gameMode);
        assertFalse(player.allowFlight);
        assertFalse(player.flying);
        assertEquals(0.2f, player.walkSpeed, 1e-6);
        assertEquals(0.1f, player.flySpeed, 1e-6);
        assertFalse(player.noPhysics);
        assertTrue(player.gravity);
        assertFalse(player.invulnerable);
        assertEquals(0f, player.fallDistance, 1e-6);
        assertEquals(new Vector(0, 0, 0), player.velocity);
        if (destination != null) {
            assertEquals(destination.getWorld(), player.location.getWorld());
            assertEquals(destination.getX(), player.location.getX(), 1e-6);
            assertEquals(destination.getY(), player.location.getY(), 1e-6);
            assertEquals(destination.getZ(), player.location.getZ(), 1e-6);
        }
        assertEquals(yaw, player.location.getYaw(), 1e-3);
        assertEquals(destination == null ? pitch : destination.getPitch(),
                player.location.getPitch(), 1e-3);
    }

    private static final class Counters implements RtpAnimationService.Callback {
        final AtomicInteger completed = new AtomicInteger();
        final AtomicInteger fallback = new AtomicInteger();
        final AtomicInteger failed = new AtomicInteger();

        @Override public void completed() { completed.incrementAndGet(); }
        @Override public void fallback() { fallback.incrementAndGet(); }
        @Override public void failed() { failed.incrementAndGet(); }
    }

    private static final class Fixture {
        final Fakes.FakeWorld world = Fakes.world("world");
        final Fakes.SyncScheduler scheduler = new Fakes.SyncScheduler();
        final Path folder = Fakes.tempFolder();
        final Runnable restoreServer;
        final AnimationRecovery recovery;
        final RtpAnimationService service;

        Fixture(String worldName) {
            Map<String, World> worlds = new HashMap<>();
            worlds.put(worldName, world.proxy());
            restoreServer = Fakes.installServer(worlds, new HashMap<>());
            Path dataFolder = folder.resolve("plugins/XrWarp");
            Plugin plugin = Fakes.plugin(dataFolder, TestSupport.defaultYaml());
            XrConfig config = new XrConfig(plugin);
            recovery = new AnimationRecovery(plugin, scheduler);
            service = new RtpAnimationService(plugin, config, scheduler, recovery);
        }

        Fakes.FakePlayer player(double x, double y, double z, float yaw, float pitch) {
            return new Fakes.FakePlayer(UUID.randomUUID(), "AnimTester", world.proxy(),
                    x, y, z, yaw, pitch);
        }

        void close() {
            try {
                service.shutdown();
            } finally {
                restoreServer.run();
            }
        }
    }
}