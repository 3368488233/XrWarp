package com.xrwarp.module;

import com.xrwarp.testsupport.UnsafeAllocator;

import com.xrwarp.claim.ClaimRegistry;
import com.xrwarp.config.XrConfig;
import com.xrwarp.economy.EconomyBridge;
import com.xrwarp.random.PoolSpot;
import com.xrwarp.random.SafetyGate;
import com.xrwarp.random.SpotPoolManager;
import com.xrwarp.scheduler.SchedulerAdapter;
import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.Fakes;
import com.xrwarp.testutil.TestSupport;
import com.xrwarp.util.CombatTracker;
import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.Bukkit;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.block.Block;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.ServicesManager;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P2-02：搜索挂起期间撤销权限/关闭模块/切换 require-provider/进入战斗/余额变化/关闭代次变化等，
 * 最终准入必须拒绝且释放点池 token、不传送、不扣费。
 */
@SuppressWarnings({"deprecation", "removal", "sunapi"})
public final class RtpFinalAuthorizationTest {

    @Test
    void everyLateMutationRejectsWithoutTeleportOrChargeAndReleasesToken() throws Exception {
        for (Scenario scenario : Scenario.values()) {
            try (Fixture f = new Fixture(scenario.name())) {
                XrConfig config = f.config;
                long epoch = config.reloadEpoch();
                if (scenario == Scenario.MODULE_OFF) {
                    f.yaml.set("modules.rtp", false);
                } else if (scenario == Scenario.REQUIRE_PROVIDER) {
                    f.yaml.set("claims.require-provider", true);
                } else if (scenario == Scenario.RELOAD) {
                    config.applySnapshot(config.prepareSnapshot(f.yaml));
                    f.yaml.set("modules.rtp", true);
                } else if (scenario == Scenario.PERMISSION) {
                    f.player.permissions.put("xrwarp.rtp", false);
                } else if (scenario == Scenario.COMBAT) {
                    tagCombat(f.combat, f.player.uuid);
                } else if (scenario == Scenario.BALANCE) {
                    f.balance = 0;
                } else if (scenario == Scenario.DEAD) {
                    f.player.dead = true;
                } else if (scenario == Scenario.VEHICLE) {
                    f.player.insideVehicle = true;
                } else if (scenario == Scenario.COOLDOWN) {
                    f.putCooldown(f.player.uuid);
                }
                if (scenario == Scenario.COOLDOWN) {
                    f.yaml.set("rtp.cooldown-seconds", 30);
                }
                double balanceBefore = f.balance;
                Object token = f.pools.enter(f.player.uuid);
                assertNotNull(token);
                TargetHolder.invoke(f.module, f.player, f.world, f.pools, token, epoch, 0);
                assertEquals(0, f.player.teleports, scenario + " 不得传送: " + f.player.messages);
                assertEquals(balanceBefore, f.balance, 1e-9, scenario + " 不得扣费");
                assertFalse(f.pools.owns(f.player.uuid, token), scenario + " 必须释放点池 token");
                assertTrue(f.player.messages.stream().anyMatch(m -> !m.isBlank()),
                        scenario + " 应给出失败提示");
            }
        }
        // 无变更对照组：完整流程成功，扣费一次并传送一次、释放 token。
        try (Fixture f = new Fixture("success")) {
            Object token = f.pools.enter(f.player.uuid);
            TargetHolder.invoke(f.module, f.player, f.world, f.pools, token,
                    f.config.reloadEpoch(), 0);
            assertEquals(1, f.player.teleports, "对照路径应传送");
            assertEquals(90.0, f.balance, 1e-9, "对照路径应扣费一次");
            assertFalse(f.pools.owns(f.player.uuid, token));
            assertTrue(f.player.messages.stream().anyMatch(m -> m.contains("已随机传送到")));
        }
    }

    @Test
    void perWorldRtpCostIsOnlyPriceAndMissingMeansFree() throws Exception {
        // 主世界单独 25：只按该世界自己的价格扣一次，旧全局 rtp.cost 无影响。
        YamlConfiguration worlds = new YamlConfiguration();
        worlds.set("world.rtp-enabled", true);
        worlds.set("world.rtp-cost", 25.0);
        try (Fixture f = new Fixture("per-world-cost")) {
            f.config.applySnapshot(f.config.prepareSnapshot(f.yaml, worlds, null));
            Object token = f.pools.enter(f.player.uuid);
            assertNotNull(token);
            TargetHolder.invoke(f.module, f.player, f.world, f.pools, token,
                    f.config.reloadEpoch(), 0);
            assertEquals(1, f.player.teleports, "单世界价格配置不得阻止传送");
            assertEquals(75.0, f.balance, 1e-9, "应扣该世界自己的 25，而不是全局 10");
            assertFalse(f.pools.owns(f.player.uuid, token));
        }
        // 单世界价格同样参与最终余额准入：余额不足时不得传送、不得扣费、释放 token。
        try (Fixture f = new Fixture("per-world-cost-balance")) {
            f.config.applySnapshot(f.config.prepareSnapshot(f.yaml, worlds, null));
            f.balance = 20.0;
            Object token = f.pools.enter(f.player.uuid);
            assertNotNull(token);
            TargetHolder.invoke(f.module, f.player, f.world, f.pools, token,
                    f.config.reloadEpoch(), 0);
            assertEquals(0, f.player.teleports, "余额不足于该世界 25 的价格时不得传送");
            assertEquals(20.0, f.balance, 1e-9, "失败不得扣费");
            assertFalse(f.pools.owns(f.player.uuid, token));
            assertTrue(f.player.messages.stream().anyMatch(m -> m.contains("余额不足")),
                    "应按该世界价格提示余额不足: " + f.player.messages);
        }
        // 显式 0 表示免费。
        YamlConfiguration free = new YamlConfiguration();
        free.set("world.rtp-enabled", true);
        free.set("world.rtp-cost", 0.0);
        try (Fixture f = new Fixture("per-world-free")) {
            f.config.applySnapshot(f.config.prepareSnapshot(f.yaml, free, null));
            Object token = f.pools.enter(f.player.uuid);
            TargetHolder.invoke(f.module, f.player, f.world, f.pools, token,
                    f.config.reloadEpoch(), 0);
            assertEquals(1, f.player.teleports);
            assertEquals(100.0, f.balance, 1e-9, "rtp-cost: 0 的世界不得扣费");
        }
        // 不写 rtp-cost 默认免费（不存在全局默认价格）。
        YamlConfiguration inherit = new YamlConfiguration();
        inherit.set("world.rtp-enabled", true);
        inherit.set("world.rtp-min-distance", 100);
        inherit.set("world.rtp-max-distance", 500);
        try (Fixture f = new Fixture("per-world-default-free")) {
            f.config.applySnapshot(f.config.prepareSnapshot(f.yaml, inherit, null));
            Object token = f.pools.enter(f.player.uuid);
            TargetHolder.invoke(f.module, f.player, f.world, f.pools, token,
                    f.config.reloadEpoch(), 0);
            assertEquals(1, f.player.teleports);
            assertEquals(100.0, f.balance, 1e-9, "未写 rtp-cost 的世界必须免费，不得继承旧全局价格");
        }
    }

    @Test
    void perWorldDelayCountsDownThenTeleportsAndCancelReleasesToken() throws Exception {
        YamlConfiguration worlds = new YamlConfiguration();
        worlds.set("world.rtp-enabled", true);
        worlds.set("world.rtp-cost", 10.0);
        worlds.set("world.rtp-teleport-delay-seconds", 2);
        worlds.set("arena.world", "world");
        worlds.set("arena.teleport-delay-seconds", 0);

        // 该世界配置 2 秒：先倒计时，期间不扣费不传送，结束后才正式传送。
        try (Fixture f = new Fixture("delay")) {
            f.config.applySnapshot(f.config.prepareSnapshot(f.yaml, worlds, null));
            Object token = f.pools.enter(f.player.uuid);
            TargetHolder.invoke(f.module, f.player, f.world, f.pools, token,
                    f.config.reloadEpoch(), 0);
            assertEquals(0, f.player.teleports, "倒计时期间不得传送");
            assertEquals(100.0, f.balance, 1e-9, "倒计时期间不得扣费");
            assertTrue(f.pools.owns(f.player.uuid, token), "倒计时期间必须保留点池占位");
            assertTrue(f.countdown.isActive(f.player.proxy()));
            assertEquals(2, f.countdown.activeSeconds(f.player.proxy()));
            assertTrue(f.player.actionBars.stream().anyMatch(m -> m.contains("随机传送将在")));

            f.scheduler.advanceTicks(20);
            assertEquals(0, f.player.teleports);
            assertEquals(1, f.countdown.activeSeconds(f.player.proxy()));
            f.scheduler.advanceTicks(20);
            assertEquals(1, f.player.teleports, "倒计时结束只传送一次");
            assertEquals(90.0, f.balance, 1e-9, "倒计时结束才扣费一次");
            assertFalse(f.countdown.isActive(f.player.proxy()));
            assertFalse(f.pools.owns(f.player.uuid, token), "成功后必须释放点池占位");
            f.scheduler.advanceTicks(100);
            assertEquals(1, f.player.teleports, "旧倒计时任务不得二次传送");
            assertEquals(90.0, f.balance, 1e-9, "不得重复扣费");
        }

        // 倒计时期间移动取消：不扣费、不传送、释放点池占位。
        try (Fixture f = new Fixture("delay-cancel")) {
            f.config.applySnapshot(f.config.prepareSnapshot(f.yaml, worlds, null));
            Object token = f.pools.enter(f.player.uuid);
            TargetHolder.invoke(f.module, f.player, f.world, f.pools, token,
                    f.config.reloadEpoch(), 0);
            assertTrue(f.countdown.isActive(f.player.proxy()));
            Location origin = f.player.location.clone();
            f.countdown.onMove(new org.bukkit.event.player.PlayerMoveEvent(f.player.proxy(),
                    origin, origin.clone().add(1.5, 0, 0)));
            assertFalse(f.countdown.isActive(f.player.proxy()));
            assertEquals(0, f.player.teleports);
            assertEquals(100.0, f.balance, 1e-9);
            assertFalse(f.pools.owns(f.player.uuid, token), "取消必须释放点池占位");
            assertTrue(f.player.actionBars.stream().anyMatch(m -> m.contains("你移动了")));
            f.scheduler.advanceTicks(100);
            assertEquals(0, f.player.teleports, "取消后旧任务不得再传送");
            assertEquals(100.0, f.balance, 1e-9, "取消后不得扣费");
        }

        // 另一目标配置 0 秒：不进入倒计时，立即传送成功。
        YamlConfiguration worldsZero = new YamlConfiguration();
        worldsZero.set("world.rtp-enabled", true);
        worldsZero.set("world.rtp-cost", 10.0);
        worldsZero.set("world.rtp-teleport-delay-seconds", 0);
        try (Fixture f = new Fixture("delay-zero")) {
            f.config.applySnapshot(f.config.prepareSnapshot(f.yaml, worldsZero, null));
            Object token = f.pools.enter(f.player.uuid);
            TargetHolder.invoke(f.module, f.player, f.world, f.pools, token,
                    f.config.reloadEpoch(), 0);
            assertEquals(1, f.player.teleports);
            assertEquals(90.0, f.balance, 1e-9);
            assertFalse(f.countdown.isActive(f.player.proxy()));
        }
    }

    @Test
    void rtpRejectsWhenAnotherCountdownIsActive() throws Exception {
        try (Fixture f = new Fixture("busy-countdown")) {
            assertTrue(f.countdown.start(f.player.proxy(), 5, "countdown.third-party",
                    "等待", Map.of(), null, null));
            assertFalse(f.module.rtp(f.player.proxy(), "world"),
                    "已有倒计时时 /rtp 必须立即拒绝，不能重复发起搜索或传送");
            assertEquals(0, f.player.teleports);
            assertEquals(100.0, f.balance, 1e-9);
            Object token = f.pools.enter(f.player.uuid);
            assertNotNull(token, "被拒绝的 /rtp 不得污染点池占位");
            assertTrue(f.pools.exit(f.player.uuid, token));
            assertTrue(f.countdown.isActive(f.player.proxy()));
        }
    }

    private enum Scenario {
        PERMISSION, MODULE_OFF, REQUIRE_PROVIDER, COMBAT, BALANCE, DEAD, VEHICLE, RELOAD, COOLDOWN
    }

    private static void tagCombat(CombatTracker combat, UUID uuid) throws Exception {
        Field field = CombatTracker.class.getDeclaredField("tagged");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<UUID, Long> map = (Map<UUID, Long>) field.get(combat);
        map.put(uuid, System.currentTimeMillis() + 15_000L);
    }

    /** 用真实 RtpModule.deliver 跑完“最终准入→传送/拒绝”路径的反射小助手。 */
    private static final class TargetHolder {
        static void invoke(RtpModule module, Fakes.FakePlayer player, World world,
                           SpotPoolManager pools, Object token, long epoch, int ignored) throws Exception {
            Method resolve = RtpModule.class.getDeclaredMethod("resolveTarget", String.class);
            resolve.setAccessible(true);
            Object target = resolve.invoke(module, "world");
            assertNotNull(target, "测试配置必须解析出 world 目标");
            PoolSpot spot = new PoolSpot("world", 10, 64, 10, 0f, 0f, System.currentTimeMillis());
            Runnable release = () -> pools.exit(player.uuid, token);
            Class<?> targetClass = Class.forName("com.xrwarp.module.RtpModule$Target");
            Method deliver = RtpModule.class.getDeclaredMethod("deliver", Player.class, targetClass,
                    PoolSpot.class, Object.class, Runnable.class, long.class);
            deliver.setAccessible(true);
            deliver.invoke(module, player.proxy(), target, spot, token, release, epoch);
        }
    }

    private static final class Fixture implements AutoCloseable {
        final YamlConfiguration yaml;
        final XrConfig config;
        final World world;
        final Fakes.FakePlayer player;
        final SpotPoolManager pools;
        final CombatTracker combat;
        final TeleportService teleport;
        final RtpModule module;
        final Runnable restore;
        final Fakes.SyncScheduler scheduler = new Fakes.SyncScheduler();
        final TeleportCountdownService countdown;
        double balance = 100.0;

        Fixture(String label) throws Exception {
            BukkitBootstrap.install();
            yaml = TestSupport.defaultYaml();
            yaml.set("modules.rtp", true);
            yaml.set("modules.join", false);
            yaml.set("rtp.cooldown-seconds", 0);
            yaml.set("claims.require-provider", false);
            yaml.set("rtp.pool.enabled", false);
            Plugin plugin = TestSupport.fakePlugin(yaml);
            config = new XrConfig(plugin);
            // 测试夹具把主世界设为收费 10；费用语义已改为只读取这个世界自己的 rtp-cost。
            YamlConfiguration paidWorld = new YamlConfiguration();
            paidWorld.set("world.rtp-enabled", true);
            paidWorld.set("world.rtp-cost", 10.0);
            config.applySnapshot(config.prepareSnapshot(yaml, paidWorld, null));

            Plugin vault = (Plugin) Proxy.newProxyInstance(Plugin.class.getClassLoader(),
                    new Class<?>[]{Plugin.class}, (p, m, a) -> switch (m.getName()) {
                        case "getName" -> "Vault";
                        case "isEnabled" -> true;
                        default -> Fakes.defaultValue(m.getReturnType());
                    });
            Economy economy = (Economy) Proxy.newProxyInstance(Economy.class.getClassLoader(),
                    new Class<?>[]{Economy.class}, (p, m, a) -> switch (m.getName()) {
                        case "getBalance" -> balance;
                        case "withdrawPlayer" -> {
                            double amount = (double) a[1];
                            boolean ok = balance >= amount;
                            if (ok) balance -= amount;
                            yield new EconomyResponse(ok);
                        }
                        case "depositPlayer" -> {
                            balance += (double) a[1];
                            yield new EconomyResponse(true);
                        }
                        default -> Fakes.defaultValue(m.getReturnType());
                    });
            RegisteredServiceProvider<Economy> reg = new RegisteredServiceProvider<>(
                    Economy.class, economy, ServicePriority.Normal, vault);
            ServicesManager sm = (ServicesManager) Proxy.newProxyInstance(
                    ServicesManager.class.getClassLoader(), new Class<?>[]{ServicesManager.class},
                    (p, m, a) -> "getRegistration".equals(m.getName()) ? reg
                            : Fakes.defaultValue(m.getReturnType()));
            world = safeWorld();
            Map<String, World> worlds = new HashMap<>();
            worlds.put("world", world);
            Map<UUID, Player> players = new HashMap<>();
            restore = Fakes.installServer(worlds, players, Map.of("Vault", vault), sm);
            EconomyBridge bridge = new EconomyBridge(TestSupport.fakePlugin(yaml));
            combat = new CombatTracker(30);
            teleport = new TeleportService(config, scheduler, bridge, combat, null);
            ClaimRegistry registry = new ClaimRegistry(TestSupport.fakePlugin(yaml));
            pools = allocatePools();
            countdown = new TeleportCountdownService(TestSupport.fakePlugin(yaml), config, scheduler);
            module = new RtpModule(config, registry, null, scheduler, pools, teleport,
                    new SafetyGate(config), countdown);
            player = new Fakes.FakePlayer(UUID.randomUUID(), "AuthTester", world,
                    0.5, 80, 0.5, 0f, 0f);
            player.permissions.put("xrwarp.rtp", true);
            players.put(player.uuid, player.proxy());
        }

        void putCooldown(UUID uuid) throws Exception {
            Field f = TeleportService.class.getDeclaredField("rtpCooldown");
            f.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<UUID, Long> map = (Map<UUID, Long>) f.get(teleport);
            map.put(uuid, System.currentTimeMillis());
        }

        private static SpotPoolManager allocatePools() throws Exception {
            SpotPoolManager manager = UnsafeAllocator.allocate(SpotPoolManager.class);
            set(manager, "pools", new ConcurrentHashMap<>());
            set(manager, "busy", new ConcurrentHashMap<>());
            set(manager, "recent", new ConcurrentHashMap<>());
            set(manager, "closed", false);
            return manager;
        }

        private static void set(Object target, String name, Object value) throws Exception {
            Field f = target.getClass().getDeclaredField(name);
            f.setAccessible(true);
            f.set(target, value);
        }

        private static World safeWorld() {
            WorldBorder border = (WorldBorder) Proxy.newProxyInstance(
                    WorldBorder.class.getClassLoader(), new Class<?>[]{WorldBorder.class},
                    (p, m, a) -> switch (m.getName()) {
                        case "getCenter" -> new Location(null, 0, 0, 0);
                        case "getSize" -> 60_000_000.0;
                        default -> null;
                    });
            return (World) Proxy.newProxyInstance(World.class.getClassLoader(),
                    new Class<?>[]{World.class}, (p, m, a) -> switch (m.getName()) {
                        case "getName" -> "world";
                        case "getMinHeight" -> -64;
                        case "getMaxHeight" -> 320;
                        case "getEnvironment" -> World.Environment.NORMAL;
                        case "getWorldBorder" -> border;
                        case "isChunkLoaded" -> true;
                        case "getHighestBlockYAt" -> 64;
                        case "getBlockAt" -> {
                            int x = (int) a[0];
                            int y = (int) a[1];
                            int z = (int) a[2];
                            boolean stone = y <= 64;
                            yield block(x, y, z, stone);
                        }
                        case "toString" -> "SafeWorld";
                        case "hashCode" -> System.identityHashCode(p);
                        case "equals" -> p == a[0];
                        default -> null;
                    });
        }

        private static Block block(int x, int y, int z, boolean stone) {
            Material type = stone ? Material.STONE : Material.AIR;
            return (Block) Proxy.newProxyInstance(Block.class.getClassLoader(),
                    new Class<?>[]{Block.class}, (p, m, a) -> switch (m.getName()) {
                        case "getType" -> type;
                        case "isPassable" -> !stone;
                        case "isEmpty" -> !stone;
                        case "isLiquid" -> false;
                        case "getX" -> x;
                        case "getY" -> y;
                        case "getZ" -> z;
                        case "getLocation" -> new Location(null, x, y, z);
                        case "toString" -> "SafeBlock";
                        case "hashCode" -> System.identityHashCode(p);
                        case "equals" -> p == a[0];
                        default -> null;
                    });
        }

        @Override public void close() {
            restore.run();
        }

    }
}
