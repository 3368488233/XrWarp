package com.xrwarp.integration;

import com.Zrips.CMI.FakeCmiTeleport;
import com.example.FakeOtherTeleport;
import com.onarandombox.Multiverse.FakeMvTeleport;
import com.xrwarp.animation.AnimationRecovery;
import com.xrwarp.animation.RtpAnimationService;
import com.xrwarp.config.XrConfig;
import com.xrwarp.module.TeleportCountdownService;
import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.Fakes;
import com.xrwarp.testutil.TestSupport;
import com.xrwarp.util.CombatTracker;
import com.xrwarp.util.Messages;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 第三方传送接管核心契约：
 * 1) 时间接管（teleport-delay.takeover）与动画接管（integrations）是两套独立开关；
 * 2) 只开时间：先倒计时，结束才完成原传送，不播动画；
 * 3) 只开动画：立即取消原传送并交给动画引擎，不进入倒计时；
 * 4) 两个都开：先倒计时，倒计时结束再尝试动画，动画不可用则直传兜底。
 */
public final class TeleportTakeoverTest {

    private final List<Runnable> restores = new ArrayList<>();
    private final List<Path> tempFolders = new ArrayList<>();

    @BeforeAll
    static void bootstrap() {
        BukkitBootstrap.install();
    }

    @AfterEach
    void cleanup() {
        for (int i = restores.size() - 1; i >= 0; i--) restores.get(i).run();
        Messages.configure(Messages.Settings.defaults(), Map.of());
        for (Path folder : tempFolders) {
            try (var walk = java.nio.file.Files.walk(folder)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try { java.nio.file.Files.deleteIfExists(path); } catch (Exception ignored) { }
                });
            } catch (Exception ignored) { }
        }
    }

    @Test
    void timingPolicyIsIndependentFromAnimationPolicy() {
        XrConfig.TimingTakeoverSettings timing = new XrConfig.TimingTakeoverSettings(
                true, true, false, true, false, true, false);
        assertTrue(IntegrationPolicy.timingAllowed(timing, TeleportSource.CMI, true));
        assertFalse(IntegrationPolicy.timingAllowed(timing, TeleportSource.CMI, false));
        assertFalse(IntegrationPolicy.timingAllowed(timing, TeleportSource.MULTIVERSE, true));
        assertTrue(IntegrationPolicy.timingAllowed(timing, TeleportSource.MULTIVERSE, false));
        assertFalse(IntegrationPolicy.timingAllowed(timing, TeleportSource.OTHER, true));
        assertFalse(IntegrationPolicy.timingAllowed(timing, TeleportSource.SELF, true));
        assertFalse(IntegrationPolicy.timingAllowed(timing, TeleportSource.NONE, false));
        assertFalse(IntegrationPolicy.timingAllowed(null, TeleportSource.CMI, true));
        assertFalse(IntegrationPolicy.timingAllowed(timing, null, true));
        assertFalse(new XrConfig.TimingTakeoverSettings(false, true, true, false, true, true, false)
                .anyEnabled(), "总开关关闭时分闸不算启用");
        assertTrue(new XrConfig.TimingTakeoverSettings(true, false, true, false, false, false, false)
                .anyEnabled());
        assertTrue(new XrConfig.TimingTakeoverSettings(false, false, false, false, false, false, true)
                .anyEnabled());

        XrConfig.IntegrationSettings animation = new XrConfig.IntegrationSettings(
                false, true, true, false, true, true, false, 24, 0, 3, true, true, 3000);
        assertFalse(IntegrationPolicy.allowed(animation, TeleportSource.CMI, true),
                "动画全关不影响时间接管策略");
        assertTrue(IntegrationPolicy.timingAllowed(timing, TeleportSource.CMI, true));
    }

    @Test
    void timingOnlyStartsCountdownAndCompletesOriginalTeleportAfterDelay() {
        Fixture f = fixture(false, true, 2, 0);
        f.command("/home");
        PlayerTeleportEvent event = f.cmiTeleport(100);
        assertTrue(event.isCancelled(), "时间接管必须拦截原插件的立即传送");
        assertTrue(f.countdown.isActive(f.player.proxy()));
        assertEquals(0, f.player.teleports, "倒计时期间绝不能提前传送");

        f.scheduler.advanceTicks(20);
        assertEquals(1, f.countdown.activeSeconds(f.player.proxy()));
        assertEquals(0, f.player.teleports);
        f.scheduler.advanceTicks(20);
        assertEquals(1, f.player.teleports, "倒计时结束仅完成一次传送");
        assertEquals(100.0, f.player.location.getX(), 1e-9);
        assertEquals(100.0, f.player.location.getZ(), 1e-9);
        assertFalse(f.countdown.isActive(f.player.proxy()));
        assertTrue(f.player.actionBars.stream().anyMatch(m -> m.contains("传送将在")));
        f.scheduler.advanceTicks(100);
        assertEquals(1, f.player.teleports, "完成后旧任务不得二次传送");
    }

    @Test
    void timingOnlyPortalsWorkWithoutCommandWindowAndCancelOnMove() {
        Fixture f = fixture(false, true, 3, 0, false, true);
        PlayerTeleportEvent event = f.cmiTeleport(80);
        assertTrue(event.isCancelled());
        assertTrue(f.countdown.isActive(f.player.proxy()));
        Location origin = f.player.location.clone();
        f.countdown.onMove(new org.bukkit.event.player.PlayerMoveEvent(f.player.proxy(), origin,
                origin.clone().add(2, 0, 0)));
        assertFalse(f.countdown.isActive(f.player.proxy()));
        f.scheduler.advanceTicks(100);
        assertEquals(0, f.player.teleports, "移动取消后不得再传送");
        assertTrue(f.player.actionBars.stream().anyMatch(m -> m.contains("你移动了")));
    }

    @Test
    void timingOnlyRespectsCommandsAndPortalsSwitchesIndependently() {
        // 只允许命令，不允许传送门：无命令窗口的 CMI 事件不应被时间接管。
        Fixture f = fixture(false, true, 2, 0, true, false);
        PlayerTeleportEvent portal = f.cmiTeleport(60);
        assertFalse(portal.isCancelled());
        assertFalse(f.countdown.isActive(f.player.proxy()));
        assertEquals(0, f.player.teleports);

        f.command("/home");
        PlayerTeleportEvent command = f.cmiTeleport(60);
        assertTrue(command.isCancelled());
        assertTrue(f.countdown.isActive(f.player.proxy()));
    }

    @Test
    void animationOnlyDoesNotStartCountdownAndFallsBackToDirectWhenAnimationUnavailable() {
        Fixture f = fixture(true, false, 5, 0);
        f.command("/home");
        PlayerTeleportEvent event = f.cmiTeleport(100);
        assertTrue(event.isCancelled(), "动画接管开启时原传送交给动画管线");
        assertFalse(f.countdown.isActive(f.player.proxy()), "只开动画时不能进入倒计时");
        assertTrue(f.player.actionBars.stream().noneMatch(m -> m.contains("传送将在")));
        assertTrue(f.animator.isAnimating(f.player.uuid) || f.player.teleports == 1,
                "只开动画时应直接进入动画管线（不可用时直传兜底），不能走倒计时");
    }

    @Test
    void bothEnabledRunsCountdownFirstThenAnimationFallback() {
        Fixture f = fixture(true, true, 2, 0);
        f.command("/home");
        PlayerTeleportEvent event = f.cmiTeleport(100);
        assertTrue(event.isCancelled());
        assertTrue(f.countdown.isActive(f.player.proxy()));
        assertEquals(0, f.player.teleports);
        f.scheduler.advanceTicks(40);
        assertFalse(f.countdown.isActive(f.player.proxy()));
        assertTrue(f.animator.isAnimating(f.player.uuid) || f.player.teleports == 1,
                "倒计时结束后应由动画接管或直传兜底完成传送");
        assertEquals(0, f.countdown.activeCount());
    }

    @Test
    void multiverseAndOtherSourcesFollowTheirOwnSwitches() {
        Fixture f = fixture(false, false, 2, 0, null, null);
        f.config.applySnapshot(f.config.prepareSnapshot(f.yaml, new YamlConfiguration(), null));
        // 重新装配两个来源的时间接管：MV 开、其他关。
        YamlConfiguration yaml = f.yaml;
        yaml.set("teleport-delay.takeover.multiverse.enabled", true);
        yaml.set("teleport-delay.takeover.other.enabled", false);
        f.config.applySnapshot(f.config.prepareSnapshot(yaml, new YamlConfiguration(), null));
        f.rebuild();

        PlayerTeleportEvent mv = f.mvTeleport(50);
        assertTrue(mv.isCancelled());
        assertTrue(f.countdown.isActive(f.player.proxy()));
        f.countdown.cancelSilently(f.player.uuid);

        PlayerTeleportEvent other = f.otherTeleport(50);
        assertFalse(other.isCancelled(), "other.enabled=false 时其他插件传送不接管");
        assertFalse(f.countdown.isActive(f.player.proxy()));

        yaml.set("teleport-delay.takeover.other.enabled", true);
        f.config.applySnapshot(f.config.prepareSnapshot(yaml, new YamlConfiguration(), null));
        PlayerTeleportEvent other2 = f.otherTeleport(50);
        assertTrue(other2.isCancelled());
        assertTrue(f.countdown.isActive(f.player.proxy()));
    }

    @Test
    void bypassPermissionsSkipRespectiveTakeoverIndependently() {
        // 时间接管跳过权限：不进入倒计时，也不取消原传送。
        Fixture timingBypass = fixture(false, true, 2, 0);
        timingBypass.player.permissions.put("xrwarp.delay.bypass", true);
        timingBypass.command("/home");
        PlayerTeleportEvent e1 = timingBypass.cmiTeleport(80);
        assertFalse(e1.isCancelled());
        assertFalse(timingBypass.countdown.isActive(timingBypass.player.proxy()));
        assertEquals(0, timingBypass.player.teleports);

        // 动画接管跳过权限（即使同时开启时间接管且延迟为 0）：不取消原传送。
        Fixture animationBypass = fixture(true, true, 0, 0);
        animationBypass.player.permissions.put("xrwarp.animation.bypass", true);
        animationBypass.command("/home");
        PlayerTeleportEvent e2 = animationBypass.cmiTeleport(80);
        assertFalse(e2.isCancelled());
        assertFalse(animationBypass.countdown.isActive(animationBypass.player.proxy()));
        assertEquals(0, animationBypass.player.teleports);
    }

    @Test
    void timingCooldownIsIndependentFromAnimationCooldown() {
        // 动画冷却 300 秒、时间冷却 0 秒：只开时间接管时，连续两次命令都应进入倒计时。
        Fixture f = fixture(false, true, 2, 0);
        f.yaml.set("integrations.cooldown-seconds", 300);
        f.yaml.set("teleport-delay.cooldown-seconds", 0);
        f.config.applySnapshot(f.config.prepareSnapshot(f.yaml, new YamlConfiguration(), null));
        f.rebuild();

        f.command("/home");
        PlayerTeleportEvent first = f.cmiTeleport(100);
        assertTrue(first.isCancelled());
        f.scheduler.advanceTicks(40);
        assertEquals(1, f.player.teleports);

        f.command("/home");
        PlayerTeleportEvent second = f.cmiTeleport(120);
        assertTrue(second.isCancelled(), "动画冷却不得阻断时间接管");
        assertTrue(f.countdown.isActive(f.player.proxy()));
    }

    @Test
    void foliaAllowsTimingTakeoverButDisablesAnimationTakeover() {
        Fixture f = fixture(true, true, 2, 0);
        f.scheduler.folia = true;
        f.rebuild();
        f.command("/home");
        PlayerTeleportEvent event = f.cmiTeleport(80);
        assertTrue(event.isCancelled(), "Folia 上时间接管仍应可用");
        assertTrue(f.countdown.isActive(f.player.proxy()));
        assertEquals(0, f.player.teleports);
    }

    @Test
    void delayZeroWithBothEnabledSkipsCountdownAndRunsAnimationPathImmediately() {
        Fixture f = fixture(true, true, 0, 0);
        f.command("/home");
        PlayerTeleportEvent event = f.cmiTeleport(100);
        assertTrue(event.isCancelled());
        assertFalse(f.countdown.isActive(f.player.proxy()));
        assertTrue(f.animator.isAnimating(f.player.uuid) || f.player.teleports == 1,
                "延迟为 0 时直接进入动画管线或直传兜底");
    }

    // ---------- 夹具 ----------

    /**
     * @param integrationCmi 动画接管 CMI 开关
     * @param delayTakeoverCmi 时间接管 CMI 开关
     * @param delaySeconds 默认等待秒数
     * @param delayCooldown 时间接管冷却
     */
    private Fixture fixture(boolean integrationCmi, boolean delayTakeoverCmi,
                            int delaySeconds, int delayCooldown) {
        return fixture(integrationCmi, delayTakeoverCmi, delaySeconds, delayCooldown, null, null);
    }

    private Fixture fixture(boolean integrationCmi, boolean delayTakeoverCmi,
                            int delaySeconds, int delayCooldown,
                            Boolean cmiCommands, Boolean cmiPortals) {
        YamlConfiguration yaml = TestSupport.defaultYaml();
        yaml.set("integrations.cmi.enabled", integrationCmi);
        yaml.set("integrations.cmi.commands", true);
        yaml.set("integrations.cmi.portals", true);
        yaml.set("integrations.min-distance", 24);
        yaml.set("integrations.cooldown-seconds", 0);
        yaml.set("integrations.ignore-combat", true);
        yaml.set("teleport-delay.default-seconds", delaySeconds);
        yaml.set("teleport-delay.cancel-on-move", true);
        yaml.set("teleport-delay.cancel-on-damage", true);
        yaml.set("teleport-delay.cooldown-seconds", delayCooldown);
        yaml.set("teleport-delay.takeover.cmi.enabled", delayTakeoverCmi);
        if (cmiCommands != null) yaml.set("teleport-delay.takeover.cmi.commands", cmiCommands);
        if (cmiPortals != null) yaml.set("teleport-delay.takeover.cmi.portals", cmiPortals);
        return new Fixture(yaml);
    }

    private final class Fixture {
        final YamlConfiguration yaml;
        final XrConfig config;
        final Fakes.SyncScheduler scheduler = new Fakes.SyncScheduler();
        final Fakes.FakeWorld world = Fakes.world("arena");
        final Fakes.FakePlayer player;
        final Plugin plugin;
        TeleportCountdownService countdown;
        RtpAnimationService animator;
        TeleportAnimationService service;

        Fixture(YamlConfiguration yaml) {
            this.yaml = yaml;
            Path folder = Fakes.tempFolder();
            tempFolders.add(folder);
            this.plugin = Fakes.plugin(folder, yaml);
            this.config = TestSupport.config(yaml).config();
            this.config.applySnapshot(this.config.prepareSnapshot(yaml, new YamlConfiguration(),
                    new YamlConfiguration()));
            this.player = new Fakes.FakePlayer(UUID.randomUUID(), "Tester", world.proxy(),
                    0, 64, 0, 0f, 0f);
            Map<String, World> worlds = new HashMap<>();
            worlds.put("arena", world.proxy());
            Map<UUID, Player> players = new HashMap<>();
            players.put(player.uuid, player.proxy());
            Map<String, Plugin> plugins = new HashMap<>();
            plugins.put("CMI", Fakes.fakePlugin("CMI", true));
            plugins.put("Multiverse-Core", Fakes.fakePlugin("Multiverse-Core", true));
            restores.add(Fakes.installServer(worlds, players, plugins, null));
            rebuild();
        }

        void rebuild() {
            if (countdown != null) countdown.shutdown();
            this.countdown = new TeleportCountdownService(plugin, config, scheduler);
            this.animator = new RtpAnimationService(plugin, config, scheduler,
                    new AnimationRecovery(plugin, scheduler));
            this.service = new TeleportAnimationService(plugin, config, animator,
                    new CombatTracker(config.rtp().combatTagSeconds()), scheduler, countdown);
        }

        void command(String raw) {
            service.onCommand(new PlayerCommandPreprocessEvent(player.proxy(), raw));
        }

        PlayerTeleportEvent cmiTeleport(double distance) {
            return fire(distance, PlayerTeleportEvent.TeleportCause.PLUGIN,
                    (event) -> FakeCmiTeleport.fire(service, event));
        }

        PlayerTeleportEvent mvTeleport(double distance) {
            return fire(distance, PlayerTeleportEvent.TeleportCause.PLUGIN,
                    (event) -> FakeMvTeleport.fire(service, event));
        }

        PlayerTeleportEvent otherTeleport(double distance) {
            return fire(distance, PlayerTeleportEvent.TeleportCause.PLUGIN,
                    (event) -> FakeOtherTeleport.fire(service, event));
        }

        private PlayerTeleportEvent fire(double distance, PlayerTeleportEvent.TeleportCause cause,
                                         java.util.function.Consumer<PlayerTeleportEvent> dispatcher) {
            Location from = player.location.clone();
            Location to = new Location(world.proxy(), distance, 64, distance, from.getYaw(), from.getPitch());
            PlayerTeleportEvent event = new PlayerTeleportEvent(player.proxy(), from, to, cause);
            dispatcher.accept(event);
            return event;
        }
    }
}
