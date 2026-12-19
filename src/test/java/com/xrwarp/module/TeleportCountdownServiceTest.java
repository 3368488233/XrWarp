package com.xrwarp.module;

import com.xrwarp.config.XrConfig;
import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.Fakes;
import com.xrwarp.testutil.TestSupport;
import com.xrwarp.util.Messages;
import org.bukkit.Location;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 每世界等待倒计时：显示、完成、移动/受伤/外部传送取消、退出/死亡静默取消与关服清理。 */
@SuppressWarnings({"deprecation", "removal"})
public final class TeleportCountdownServiceTest {

    @BeforeAll
    static void bootstrap() {
        BukkitBootstrap.install();
    }

    @AfterEach
    void resetMessages() {
        Messages.configure(Messages.Settings.defaults(), Map.of());
    }

    @Test
    void countsDownPerSecondAndCompletesExactlyOnce() {
        Fixture f = new Fixture();
        AtomicInteger done = new AtomicInteger();
        AtomicInteger cancelled = new AtomicInteger();
        boolean started = f.service.start(f.player.proxy(), 2, "test.countdown",
                "&e传送将在 &c{seconds} &e秒后开始，{target}",
                Map.of("target", "arena"), done::incrementAndGet, cancelled::incrementAndGet);
        assertTrue(started);
        assertTrue(f.service.isActive(f.player.proxy()));
        assertEquals(2, f.service.activeSeconds(f.player.proxy()));
        assertEquals(1, f.service.activeCount());
        assertEquals(1, f.player.actionBars.size());
        assertTrue(f.player.actionBars.get(0).contains("传送将在 §c2 §e秒后开始，arena"));

        f.scheduler.advanceTicks(19);
        assertEquals(2, f.service.activeSeconds(f.player.proxy()), "不足 1 秒不得提前递减");
        f.scheduler.advanceTicks(1);
        assertEquals(1, f.service.activeSeconds(f.player.proxy()));
        assertTrue(f.player.actionBars.get(1).contains("§c1"));
        assertEquals(0, done.get());

        f.scheduler.advanceTicks(19);
        assertEquals(0, done.get());
        f.scheduler.advanceTicks(1);
        assertEquals(1, done.get());
        assertEquals(0, cancelled.get());
        assertFalse(f.service.isActive(f.player.proxy()));
        assertEquals(0, f.service.activeCount());
        f.scheduler.advanceTicks(100);
        assertEquals(1, done.get(), "倒计时结束后旧任务不得重复触发");
        assertEquals(0, cancelled.get());
    }

    @Test
    void duplicateStartIsRejectedWithoutReplacingExistingSession() {
        Fixture f = new Fixture();
        AtomicInteger firstDone = new AtomicInteger();
        AtomicInteger secondDone = new AtomicInteger();
        assertTrue(f.service.start(f.player.proxy(), 3, "a", "a", Map.of(), firstDone::incrementAndGet, null));
        assertFalse(f.service.start(f.player.proxy(), 5, "b", "b", Map.of(), secondDone::incrementAndGet, null),
                "同一玩家已有倒计时时不得叠加或覆盖");
        assertEquals(3, f.service.activeSeconds(f.player.proxy()));
        f.scheduler.advanceTicks(60);
        assertEquals(1, firstDone.get());
        assertEquals(0, secondDone.get());
    }

    @Test
    void startRejectsInvalidInputAndRollsBackWhenSchedulingFails() {
        Fixture f = new Fixture();
        Fakes.FakePlayer offline = f.player("Offline");
        offline.online = false;
        assertFalse(f.service.start(offline.proxy(), 3, "a", "a", Map.of(), null, null));
        assertFalse(f.service.start(f.player.proxy(), 0, "a", "a", Map.of(), null, null));
        assertFalse(f.service.start(f.player.proxy(), -5, "a", "a", Map.of(), null, null));
        assertFalse(f.service.start(null, 3, "a", "a", Map.of(), null, null));
        assertEquals(0, f.service.activeCount());

        AtomicInteger cancelled = new AtomicInteger();
        f.scheduler.throwOnEntityLater = true;
        assertFalse(f.service.start(f.player.proxy(), 3, "a", "a", Map.of(), null,
                cancelled::incrementAndGet), "调度失败必须回滚并返回 false");
        assertEquals(1, cancelled.get());
        assertFalse(f.service.isActive(f.player.proxy()));
        assertEquals(0, f.service.activeCount());
    }

    @Test
    void tickRescheduleFailureCancelsAndReleasesSessionInsteadOfSticking() {
        Fixture f = new Fixture();
        AtomicInteger done = new AtomicInteger();
        AtomicInteger cancelled = new AtomicInteger();
        assertTrue(f.service.start(f.player.proxy(), 3, "a", "a", Map.of(),
                done::incrementAndGet, cancelled::incrementAndGet));
        f.scheduler.throwOnEntityLater = true;
        f.scheduler.advanceTicks(20);
        assertFalse(f.service.isActive(f.player.proxy()), "重调度失败后会话必须结束");
        assertEquals(1, cancelled.get(), "重调度失败必须执行取消回调释放资源");
        assertEquals(0, done.get());
        assertEquals(0, f.service.activeCount());
        f.scheduler.throwOnEntityLater = false;
        f.scheduler.advanceTicks(100);
        assertEquals(1, cancelled.get(), "已回滚会话不得再触发完成或重复取消");
        assertEquals(0, done.get());
    }

    @Test
    void movementBeyondHalfBlockCancelsButTinyAdjustmentDoesNot() {
        Fixture f = new Fixture();
        AtomicInteger done = new AtomicInteger();
        AtomicInteger cancelled = new AtomicInteger();
        assertTrue(f.service.start(f.player.proxy(), 3, "a", "a", Map.of(),
                done::incrementAndGet, cancelled::incrementAndGet));
        Location origin = f.player.location.clone();
        Location tiny = origin.clone().add(0.2, 0, 0.2);
        f.service.onMove(new PlayerMoveEvent(f.player.proxy(), origin, tiny));
        assertTrue(f.service.isActive(f.player.proxy()), "半格以内微调不应取消");
        assertEquals(0, cancelled.get());

        Location far = origin.clone().add(0.6, 0, 0);
        f.service.onMove(new PlayerMoveEvent(f.player.proxy(), origin, far));
        assertFalse(f.service.isActive(f.player.proxy()));
        assertEquals(1, cancelled.get());
        assertEquals(0, done.get());
        assertTrue(f.player.actionBars.get(f.player.actionBars.size() - 1).contains("你移动了"));
        f.scheduler.advanceTicks(100);
        assertEquals(0, done.get());
        assertEquals(1, cancelled.get());
    }

    @Test
    void worldChangeAndDisabledMoveCancelPolicyAreRespected() {
        YamlConfiguration yaml = TestSupport.defaultYaml();
        yaml.set("teleport-delay.cancel-on-move", false);
        Fixture f = new Fixture(yaml);
        AtomicInteger cancelled = new AtomicInteger();
        assertTrue(f.service.start(f.player.proxy(), 2, "a", "a", Map.of(), null,
                cancelled::incrementAndGet));
        Location origin = f.player.location.clone();
        f.service.onMove(new PlayerMoveEvent(f.player.proxy(), origin, origin.clone().add(10, 0, 0)));
        assertTrue(f.service.isActive(f.player.proxy()), "关闭 cancel-on-move 后移动不取消");
        f.scheduler.advanceTicks(40);
        assertEquals(0, cancelled.get());

        Fixture f2 = new Fixture();
        assertTrue(f2.service.start(f2.player.proxy(), 2, "a", "a", Map.of(), null,
                cancelled::incrementAndGet));
        Fakes.FakeWorld other = Fakes.world("other_world");
        Location cross = new Location(other.proxy(), 0, 64, 0);
        Location origin2 = f2.player.location.clone();
        f2.service.onMove(new PlayerMoveEvent(f2.player.proxy(), origin2, cross));
        assertFalse(f2.service.isActive(f2.player.proxy()), "切换世界必须取消倒计时");
    }

    @Test
    void damageCancelsOnlyWhenConfigured() {
        Fixture f = new Fixture();
        AtomicInteger cancelled = new AtomicInteger();
        assertTrue(f.service.start(f.player.proxy(), 3, "a", "a", Map.of(), null,
                cancelled::incrementAndGet));
        f.service.onDamage(damage(f.player));
        assertFalse(f.service.isActive(f.player.proxy()));
        assertEquals(1, cancelled.get());
        assertTrue(f.player.actionBars.get(f.player.actionBars.size() - 1).contains("受到了伤害"));

        YamlConfiguration yaml = TestSupport.defaultYaml();
        yaml.set("teleport-delay.cancel-on-damage", false);
        Fixture f2 = new Fixture(yaml);
        AtomicInteger cancelled2 = new AtomicInteger();
        assertTrue(f2.service.start(f2.player.proxy(), 3, "a", "a", Map.of(), null,
                cancelled2::incrementAndGet));
        f2.service.onDamage(damage(f2.player));
        assertTrue(f2.service.isActive(f2.player.proxy()), "关闭 cancel-on-damage 后受伤不取消");
        assertEquals(0, cancelled2.get());
    }

    @Test
    void externalTeleportCancelsWithMessageAndCallback() {
        Fixture f = new Fixture();
        AtomicInteger done = new AtomicInteger();
        AtomicInteger cancelled = new AtomicInteger();
        assertTrue(f.service.start(f.player.proxy(), 3, "a", "a", Map.of(),
                done::incrementAndGet, cancelled::incrementAndGet));
        Location from = f.player.location.clone();
        Location to = from.clone().add(100, 0, 100);
        f.service.onExternalTeleport(new PlayerTeleportEvent(f.player.proxy(), from, to));
        assertFalse(f.service.isActive(f.player.proxy()));
        assertEquals(1, cancelled.get());
        assertTrue(f.player.actionBars.get(f.player.actionBars.size() - 1).contains("其他传送打断"));
        f.scheduler.advanceTicks(100);
        assertEquals(0, done.get());
    }

    @Test
    void quitDeathAndShutdownCancelSilentlyExactlyOnce() {
        Fixture f = new Fixture();
        AtomicInteger cancelled = new AtomicInteger();
        assertTrue(f.service.start(f.player.proxy(), 3, "a", "a", Map.of(), null,
                cancelled::incrementAndGet));
        int messagesBefore = f.player.actionBars.size();
        f.service.onQuit(new PlayerQuitEvent(f.player.proxy(), (String) null));
        assertFalse(f.service.isActive(f.player.proxy()));
        assertEquals(1, cancelled.get());
        assertEquals(messagesBefore, f.player.actionBars.size(), "退出应静默取消");
        f.service.onQuit(new PlayerQuitEvent(f.player.proxy(), (String) null));
        assertEquals(1, cancelled.get(), "重复退出事件不得重复取消");

        Fakes.FakePlayer p2 = f.player("Two");
        AtomicInteger cancelled2 = new AtomicInteger();
        assertTrue(f.service.start(p2.proxy(), 3, "a", "a", Map.of(), null,
                cancelled2::incrementAndGet));
        f.service.onDeath(death(p2));
        assertFalse(f.service.isActive(p2.proxy()));
        assertEquals(1, cancelled2.get());
        assertTrue(p2.actionBars.stream().allMatch(m -> !m.contains("取消")), "死亡应静默取消");

        Fakes.FakePlayer p3 = f.player("Three");
        Fakes.FakePlayer p4 = f.player("Four");
        AtomicInteger shutdownCancelled = new AtomicInteger();
        f.service.start(p3.proxy(), 5, "a", "a", Map.of(), null, shutdownCancelled::incrementAndGet);
        f.service.start(p4.proxy(), 5, "a", "a", Map.of(), null, shutdownCancelled::incrementAndGet);
        assertEquals(2, f.service.activeCount());
        f.service.shutdown();
        assertEquals(0, f.service.activeCount());
        assertEquals(2, shutdownCancelled.get());
        f.scheduler.advanceTicks(200);
        assertEquals(2, shutdownCancelled.get());
    }

    @Test
    void explicitCancelUsesConfiguredMessagesAndTitlePosition() {
        YamlConfiguration yaml = TestSupport.defaultYaml();
        yaml.set("messages.position", "title");
        yaml.set("messages.prefix", "&d[倒计时] &r");
        Fixture f = new Fixture(yaml);
        Messages.configure(new Messages.Settings(Messages.DisplayPosition.TITLE, "&d[倒计时] &r",
                0, 1500, 300), Map.of(
                "countdown.rtp", "&e还有 {seconds} 秒",
                "countdown.cancelled-move", "&c取消移动"));
        AtomicInteger cancelled = new AtomicInteger();
        assertTrue(f.service.start(f.player.proxy(), 2, "countdown.rtp", "fallback",
                Map.of(), null, cancelled::incrementAndGet));
        assertEquals(1, f.player.titles.size());
        assertEquals("§d[倒计时] §r§e还有 2 秒|", f.player.titles.get(0));
        assertTrue(f.service.cancel(f.player.proxy(), "countdown.cancelled-move", "fallback"));
        assertEquals(1, cancelled.get());
        assertTrue(f.player.titles.get(1).startsWith("§d[倒计时] §r§c取消移动|"));
        assertFalse(f.service.cancel(f.player.proxy(), "countdown.cancelled-move", "fallback"));
        assertFalse(f.service.cancel(null, "a", "b"));
        assertFalse(f.service.cancelSilently(null));
        assertFalse(f.service.cancelSilently(UUID.randomUUID()));
    }

    private static PlayerDeathEvent death(Fakes.FakePlayer player) {
        PlayerDeathEvent event = com.xrwarp.testsupport.UnsafeAllocator.allocate(PlayerDeathEvent.class);
        try {
            java.lang.reflect.Field entity = org.bukkit.event.entity.EntityEvent.class.getDeclaredField("entity");
            entity.setAccessible(true);
            com.xrwarp.testsupport.UnsafeAllocator.putObject(event, entity, player.proxy());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        return event;
    }

    private static EntityDamageEvent damage(Fakes.FakePlayer player) {
        EntityDamageEvent event = com.xrwarp.testsupport.UnsafeAllocator.allocate(EntityDamageEvent.class);
        try {
            java.lang.reflect.Field entity = org.bukkit.event.entity.EntityEvent.class.getDeclaredField("entity");
            entity.setAccessible(true);
            com.xrwarp.testsupport.UnsafeAllocator.putObject(event, entity, player.proxy());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        return event;
    }

    private static final class Fixture {
        final Fakes.SyncScheduler scheduler = new Fakes.SyncScheduler();
        final XrConfig config;
        final TeleportCountdownService service;
        final Fakes.FakePlayer player;

        Fixture() {
            this(TestSupport.defaultYaml());
        }

        Fixture(YamlConfiguration yaml) {
            this.config = TestSupport.config(yaml).config();
            this.service = new TeleportCountdownService(
                    TestSupport.fakePlugin(yaml), config, scheduler);
            this.player = player("One");
        }

        Fakes.FakePlayer player(String name) {
            Fakes.FakeWorld world = Fakes.world("world");
            return new Fakes.FakePlayer(UUID.randomUUID(), name, world.proxy(), 0, 64, 0, 0f, 0f);
        }
    }
}
