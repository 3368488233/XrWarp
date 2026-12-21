package com.xrwarp.module;

import com.xrwarp.claim.ClaimRegistry;
import com.xrwarp.config.XrConfig;
import com.xrwarp.economy.EconomyBridge;
import com.xrwarp.random.PoolSpot;
import com.xrwarp.random.SafetyGate;
import com.xrwarp.random.SpotPoolManager;
import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.Fakes;
import com.xrwarp.testutil.TestSupport;
import com.xrwarp.testsupport.UnsafeAllocator;
import com.xrwarp.util.CombatTracker;
import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.block.Block;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerMoveEvent;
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
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P1-01 回归：每世界 RTP 倒计时结束必须先按区块线程重新执行完整 SafetyGate 检查；
 * 等待期间目标脚/头/邻列被倒岩浆、整列支撑被挖空都不得扣费/传送，必须释放点池令牌
 * 与区块票据；地形安全（含地面高度漂移）时才重新计算站立 Y 并只成功/收费一次。
 * 延迟期间撤销权限、余额不足、移动取消同样不得扣费/传送并释放资源。
 */
@SuppressWarnings({"deprecation", "removal", "sunapi"})
public final class DelayedRtpLandingRecheckTest {

    @Test
    void unsafeTerrainChangeAtCountdownEndRejectsWithoutChargeAndReleasesAllResources() throws Exception {
        for (TerrainMutation mutation : TerrainMutation.values()) {
            try (Fixture f = new Fixture(mutation.name())) {
                Object token = f.startDelayedRtp();
                assertTrue(f.countdown.isActive(f.player.proxy()), "应进入 2 秒倒计时");
                assertTrue(f.pools.owns(f.player.uuid, token), "倒计时期间保留点池令牌");
                assertEquals(1, f.scheduler.ticketsHeld - f.scheduler.ticketsReleased,
                        "倒计时期间必须持有目标区块票据");

                mutation.apply(f.worldState);
                f.scheduler.advanceTicks(40);

                assertEquals(0, f.player.teleports,
                        mutation + "：倒计时结束地形已不安全，绝不能传送旧坐标");
                assertEquals(100.0, f.balance, 1e-9, mutation + "：不得扣费");
                assertFalse(f.pools.owns(f.player.uuid, token),
                        mutation + "：拒绝后必须释放点池令牌");
                assertEquals(0, f.scheduler.ticketsHeld - f.scheduler.ticketsReleased,
                        mutation + "：拒绝后必须关闭区块票据租约");
                assertFalse(f.countdown.isActive(f.player.proxy()));
                assertTrue(f.player.messages.stream().anyMatch(m -> m.contains("地形已经变化")),
                        mutation + "：应提示地形变化并允许重试：" + f.player.messages);

                // 令牌与占位已释放，玩家可以立即重新发起，不会被永久卡在 busy。
                Object retry = f.pools.enter(f.player.uuid);
                assertNotNull(retry, mutation + "：失败后玩家应能重新发起");
                assertTrue(f.pools.exit(f.player.uuid, retry));

                f.scheduler.advanceTicks(100);
                assertEquals(0, f.player.teleports, "旧倒计时任务不得在失败后补传");
                assertEquals(100.0, f.balance, 1e-9, "旧任务不得补扣费");
            }
        }
    }

    @Test
    void unchangedTerrainSucceedsExactlyOnceAndChargesOnce() throws Exception {
        try (Fixture f = new Fixture("safe")) {
            Object token = f.startDelayedRtp();
            assertTrue(f.countdown.isActive(f.player.proxy()));
            assertEquals(0, f.player.teleports);
            assertEquals(100.0, f.balance, 1e-9);

            f.scheduler.advanceTicks(40);
            assertEquals(1, f.player.teleports, "地形安全时倒计时结束应传送一次");
            assertEquals(90.0, f.balance, 1e-9, "只收费一次");
            assertEquals(65.0, f.player.teleportHistory.peekLast().getY(), 1e-9);
            assertFalse(f.pools.owns(f.player.uuid, token));
            assertEquals(0, f.scheduler.ticketsHeld - f.scheduler.ticketsReleased);
            assertFalse(f.countdown.isActive(f.player.proxy()));

            f.scheduler.advanceTicks(100);
            assertEquals(1, f.player.teleports, "旧倒计时不得二次传送");
            assertEquals(90.0, f.balance, 1e-9, "不得重复扣费");
        }
    }

    @Test
    void safeGroundHeightDriftRecomputesStandingYBeforeTeleport() throws Exception {
        try (Fixture f = new Fixture("ground-drift")) {
            Object token = f.startDelayedRtp();
            // 等待期间落点上方多了一格实心地面：仍是安全落点，但必须按新 groundY 站立。
            f.worldState.setBlock(10, 65, 10, Material.STONE);
            f.scheduler.advanceTicks(40);
            assertEquals(1, f.player.teleports, "安全高度漂移应重新计算站立 Y 后传送");
            assertEquals(66.0, f.player.teleportHistory.peekLast().getY(), 1e-9,
                    "脚部 Y 必须等于新地面高度 + 1，不能沿用倒计时前的旧 Y");
            assertEquals(90.0, f.balance, 1e-9);
            assertFalse(f.pools.owns(f.player.uuid, token));
            assertEquals(0, f.scheduler.ticketsHeld - f.scheduler.ticketsReleased);
        }
    }

    @Test
    void chunkUnloadedDuringCountdownIsReloadedUnderTicketBeforeRecheck() throws Exception {
        try (Fixture f = new Fixture("unloaded-recheck")) {
            Object token = f.startDelayedRtp();
            assertTrue(f.countdown.isActive(f.player.proxy()));
            // 模拟等待倒计时期间目标区块被 Folia 卸载：不能在未加载状态直接判“地形变化”，
            // 必须持票异步加载完成后再执行完整复检并正常传送。
            f.worldState.chunkLoaded = false;
            f.scheduler.advanceTicks(40);
            assertEquals(1, f.player.teleports, "区块重新加载后应完成传送");
            assertEquals(90.0, f.balance, 1e-9, "只收费一次");
            assertFalse(f.pools.owns(f.player.uuid, token));
            assertEquals(0, f.scheduler.ticketsHeld - f.scheduler.ticketsReleased);
            assertFalse(f.countdown.isActive(f.player.proxy()));
        }
    }

    @Test
    void permissionLossOrInsufficientFundsDuringWaitRejectsWithoutCharge() throws Exception {
        try (Fixture f = new Fixture("revoked-permission")) {
            Object token = f.startDelayedRtp();
            f.player.permissions.put("xrwarp.rtp", false);
            f.scheduler.advanceTicks(40);
            assertEquals(0, f.player.teleports, "撤销权限后不得传送");
            assertEquals(100.0, f.balance, 1e-9, "撤销权限后不得扣费");
            assertFalse(f.pools.owns(f.player.uuid, token));
            assertEquals(0, f.scheduler.ticketsHeld - f.scheduler.ticketsReleased);
        }
        try (Fixture f = new Fixture("insufficient-funds")) {
            Object token = f.startDelayedRtp();
            f.balance = 0;
            f.scheduler.advanceTicks(40);
            assertEquals(0, f.player.teleports, "余额不足不得传送");
            assertEquals(0.0, f.balance, 1e-9, "余额不足不得产生扣费/退款扰动");
            assertFalse(f.pools.owns(f.player.uuid, token));
            assertEquals(0, f.scheduler.ticketsHeld - f.scheduler.ticketsReleased);
        }
    }

    @Test
    void countdownCancelDuringWaitReleasesTokenAndChunkLease() throws Exception {
        try (Fixture f = new Fixture("cancel-move")) {
            Object token = f.startDelayedRtp();
            Location origin = f.player.location.clone();
            f.countdown.onMove(new PlayerMoveEvent(f.player.proxy(), origin,
                    origin.clone().add(2.0, 0, 0)));
            assertFalse(f.countdown.isActive(f.player.proxy()));
            assertFalse(f.pools.owns(f.player.uuid, token), "取消必须释放点池令牌");
            assertEquals(0, f.scheduler.ticketsHeld - f.scheduler.ticketsReleased,
                    "取消必须释放区块票据租约");
            f.scheduler.advanceTicks(100);
            assertEquals(0, f.player.teleports);
            assertEquals(100.0, f.balance, 1e-9);
        }
    }

    private enum TerrainMutation {
        FEET_LAVA, HEAD_LAVA, NEIGHBOR_LAVA, SUPPORT_REMOVED;

        void apply(MutableWorld state) {
            switch (this) {
                case FEET_LAVA -> state.setBlock(10, 65, 10, Material.LAVA);
                case HEAD_LAVA -> state.setBlock(10, 66, 10, Material.LAVA);
                case NEIGHBOR_LAVA -> state.setBlock(11, 65, 10, Material.LAVA);
                case SUPPORT_REMOVED -> state.clearTargetColumn = true;
            }
        }
    }

    /** 2D 方块格：[x,z] 找最高方块，邻列/中心读取都返回当前可变成分。 */
    private static final class MutableWorld {
        final Map<Long, Material> overrides = new ConcurrentHashMap<>();
        volatile boolean clearTargetColumn;
        volatile boolean chunkLoaded = true;
        Material typeAt(int x, int y, int z) {
            if (y < -64 || y >= 320) return Material.AIR;
            if (clearTargetColumn && x == 10 && z == 10) return Material.AIR;
            Material override = overrides.get(key(x, y, z));
            if (override != null) return override;
            return y <= 64 ? Material.STONE : Material.AIR;
        }
        void setBlock(int x, int y, int z, Material material) {
            overrides.put(key(x, y, z), material);
        }
        int highestY(int x, int z) {
            for (int y = 319; y >= -64; y--) {
                if (!typeAt(x, y, z).isAir()) return y;
            }
            return -65;
        }
        private static long key(int x, int y, int z) {
            return ((long) x << 40) ^ ((long) (y + 128) << 20) ^ (z & 0xfffffL);
        }
    }

    private static final class Fixture implements AutoCloseable {
        final YamlConfiguration yaml;
        final XrConfig config;
        final MutableWorld worldState = new MutableWorld();
        final World world;
        final Fakes.FakePlayer player;
        final SpotPoolManager pools;
        final TeleportService teleport;
        final RtpModule module;
        final TeleportCountdownService countdown;
        final Fakes.SyncScheduler scheduler = new Fakes.SyncScheduler();
        final Runnable restore;
        double balance = 100.0;

        Fixture(String label) throws Exception {
            BukkitBootstrap.install();
            scheduler.folia = true;
            yaml = TestSupport.defaultYaml();
            yaml.set("modules.rtp", true);
            yaml.set("modules.join", false);
            yaml.set("rtp.default-world", "world");
            yaml.set("rtp.cooldown-seconds", 0);
            yaml.set("claims.require-provider", false);
            yaml.set("rtp.pool.enabled", false);
            yaml.set("search.headroom", 2);
            Plugin plugin = TestSupport.fakePlugin(yaml);
            config = new XrConfig(plugin);
            YamlConfiguration worlds = new YamlConfiguration();
            worlds.set("world.rtp-enabled", true);
            worlds.set("world.rtp-cost", 10.0);
            worlds.set("world.rtp-center-x", 0);
            worlds.set("world.rtp-center-z", 0);
            worlds.set("world.rtp-min-distance", 100);
            worlds.set("world.rtp-max-distance", 500);
            worlds.set("world.rtp-min-y", 30);
            worlds.set("world.rtp-max-y", 200);
            worlds.set("world.rtp-teleport-delay-seconds", 2);
            config.applySnapshot(config.prepareSnapshot(yaml, worlds, null));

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
            world = mutableWorld(worldState, scheduler.currentChunk);
            Map<String, World> worldsMap = new HashMap<>();
            worldsMap.put("world", world);
            Map<UUID, Player> players = new HashMap<>();
            restore = Fakes.installServer(worldsMap, players, Map.of("Vault", vault), sm);
            EconomyBridge bridge = new EconomyBridge(TestSupport.fakePlugin(yaml));
            CombatTracker combat = new CombatTracker(30);
            teleport = new TeleportService(config, scheduler, bridge, combat, null);
            ClaimRegistry registry = new ClaimRegistry(TestSupport.fakePlugin(yaml));
            pools = allocatePools();
            countdown = new TeleportCountdownService(TestSupport.fakePlugin(yaml), config, scheduler);
            module = new RtpModule(config, registry, null, scheduler, pools, teleport,
                    new SafetyGate(config), countdown);
            player = new Fakes.FakePlayer(UUID.randomUUID(), "Landing" + label, world,
                    0.5, 80, 0.5, 0f, 0f);
            player.permissions.put("xrwarp.rtp", true);
            players.put(player.uuid, player.proxy());
        }

        Object startDelayedRtp() throws Exception {
            Object token = pools.enter(player.uuid);
            assertNotNull(token);
            Method resolve = RtpModule.class.getDeclaredMethod("resolveTarget", String.class);
            resolve.setAccessible(true);
            Object target = resolve.invoke(module, "world");
            assertNotNull(target);
            PoolSpot spot = new PoolSpot("world", 10, 64, 10, 0f, 0f, System.currentTimeMillis());
            Runnable release = () -> pools.exit(player.uuid, token);
            Class<?> targetClass = Class.forName("com.xrwarp.module.RtpModule$Target");
            Method deliver = RtpModule.class.getDeclaredMethod("deliver", Player.class, targetClass,
                    PoolSpot.class, Object.class, Runnable.class, long.class);
            deliver.setAccessible(true);
            deliver.invoke(module, player.proxy(), target, spot, token, release,
                    config.reloadEpoch());
            return token;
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

        private static World mutableWorld(MutableWorld state, ThreadLocal<String> currentChunk) {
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
                        case "isChunkLoaded" -> state.chunkLoaded;
                        case "getChunkAtAsync" -> {
                            state.chunkLoaded = true;
                            Object chunk = java.lang.reflect.Proxy.newProxyInstance(
                                    org.bukkit.Chunk.class.getClassLoader(),
                                    new Class<?>[]{org.bukkit.Chunk.class},
                                    (cp, cm, ca) -> Fakes.defaultValue(cm.getReturnType()));
                            yield java.util.concurrent.CompletableFuture.completedFuture(chunk);
                        }
                        case "getHighestBlockYAt" -> {
                            int x = (int) a[0];
                            int z = (int) a[1];
                            assertOwned(currentChunk, x, z);
                            yield state.highestY(x, z);
                        }
                        case "getBlockAt" -> {
                            int x = (int) a[0];
                            int y = (int) a[1];
                            int z = (int) a[2];
                            assertOwned(currentChunk, x, z);
                            yield block(state.typeAt(x, y, z), x, y, z);
                        }
                        case "toString" -> "MutableWorld";
                        case "hashCode" -> System.identityHashCode(p);
                        case "equals" -> p == a[0];
                        default -> Fakes.defaultValue(m.getReturnType());
                    });
        }

        private static void assertOwned(ThreadLocal<String> currentChunk, int x, int z) {
            String actual = currentChunk.get();
            String expected = (x >> 4) + ":" + (z >> 4);
            if (!expected.equals(actual)) {
                throw new AssertionError("Folia 跨区块读取：需要区块 " + expected
                        + "，当前调度区块 " + actual + "（x=" + x + ", z=" + z + "）");
            }
        }

        private static Block block(Material type, int x, int y, int z) {
            return (Block) Proxy.newProxyInstance(Block.class.getClassLoader(),
                    new Class<?>[]{Block.class}, (p, m, a) -> switch (m.getName()) {
                        case "getType" -> type;
                        case "isPassable" -> !type.isSolid();
                        case "isEmpty" -> type.isAir();
                        case "isLiquid" -> type == Material.LAVA || type == Material.WATER;
                        case "getX" -> x;
                        case "getY" -> y;
                        case "getZ" -> z;
                        case "getLocation" -> new Location(null, x, y, z);
                        case "toString" -> "MutableBlock(" + type + ")";
                        case "hashCode" -> System.identityHashCode(p);
                        case "equals" -> p == a[0];
                        default -> Fakes.defaultValue(m.getReturnType());
                    });
        }

        @Override
        public void close() {
            restore.run();
        }
    }
}