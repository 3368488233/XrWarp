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
        double balance = 100.0;

        Fixture(String label) throws Exception {
            BukkitBootstrap.install();
            yaml = TestSupport.defaultYaml();
            yaml.set("modules.rtp", true);
            yaml.set("modules.join", false);
            yaml.set("rtp.cost", 10);
            yaml.set("rtp.cooldown-seconds", 0);
            yaml.set("claims.require-provider", false);
            yaml.set("rtp.pool.enabled", false);
            Plugin plugin = TestSupport.fakePlugin(yaml);
            config = new XrConfig(plugin);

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
            SchedulerAdapter scheduler = new SyncScheduler();
            teleport = new TeleportService(config, scheduler, bridge, combat, null);
            ClaimRegistry registry = new ClaimRegistry(TestSupport.fakePlugin(yaml));
            pools = allocatePools();
            module = new RtpModule(config, registry, null, scheduler, pools, teleport,
                    new SafetyGate(config));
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

        private static final class SyncScheduler implements SchedulerAdapter {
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
}
