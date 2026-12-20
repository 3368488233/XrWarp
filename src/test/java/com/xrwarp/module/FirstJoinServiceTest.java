package com.xrwarp.module;

import com.xrwarp.claim.ClaimRegistry;
import com.xrwarp.config.XrConfig;
import com.xrwarp.model.FirstJoinRecord;
import com.xrwarp.random.BadSpotLedger;
import com.xrwarp.random.RandomEngine;
import com.xrwarp.random.SafetyGate;
import com.xrwarp.random.SpotPoolManager;
import com.xrwarp.store.Database;
import com.xrwarp.store.FirstJoinStore;
import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.Fakes;
import com.xrwarp.testutil.TestSupport;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import net.kyori.adventure.text.Component;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 首次进服编排：登录门禁、已有 DONE/PENDING 处理、合法 PENDING 续写与退出清理。 */
@SuppressWarnings("deprecation")
public final class FirstJoinServiceTest {

    private static final Logger LOG = Logger.getLogger("XrWarpFirstJoinServiceTest");

    @BeforeAll
    static void bootstrap() {
        BukkitBootstrap.install();
    }

    @AfterEach
    void resetFlag() {
        Fakes.offlineHasPlayedBefore = true;
    }

    @Test
    void preLoginGatesAllEarlyRejectionsSafely() throws Exception {
        Fx f = new Fx(TestSupport.defaultYaml());
        try {
            Fx f2 = new Fx(yamlWith("modules.join", false));
            try {
                UUID id = UUID.randomUUID();
                AsyncPlayerPreLoginEvent event = allowed(id);
                event.setLoginResult(AsyncPlayerPreLoginEvent.Result.KICK_OTHER);
                f2.service.onPreLogin(event); // 非 ALLOWED 直接清理
                f2.service.onPreLogin(allowed(UUID.randomUUID())); // join 关闭
            } finally {
                f2.close();
            }

            // store 不可用：直接清理，不抛异常。
            UUID id = UUID.randomUUID();
            f.store.close();
            f.service.onPreLogin(allowed(id));

            // 恢复可用存储后测试 require-provider 无可用 provider 的拦截。
            Fx f3 = new Fx(yamlWith("search.require-provider", true));
            try {
                f3.service.onPreLogin(allowed(UUID.randomUUID()));
            } finally {
                f3.close();
            }
        } finally {
            f.close();
        }
    }

    @Test
    void existingDoneAndPendingRecordsFollowJoinRules() throws Exception {
        Fx f = new Fx(TestSupport.defaultYaml());
        try {
            UUID doneId = UUID.randomUUID();
            assertTrue(f.store.put(new FirstJoinRecord(doneId, "world", 1.5, 80, 2.5,
                    0f, 0f, FirstJoinRecord.State.DONE, System.currentTimeMillis())));
            Fakes.offlineHasPlayedBefore = true;
            f.service.onPreLogin(allowed(doneId));
            assertEquals(FirstJoinRecord.State.DONE, f.store.get(doneId).orElseThrow().state());

            UUID staleId = UUID.randomUUID();
            assertTrue(f.store.put(new FirstJoinRecord(staleId, "world", 3.5, 80, 4.5,
                    0f, 0f, FirstJoinRecord.State.PENDING, System.currentTimeMillis())));
            f.service.onPreLogin(allowed(staleId));
            assertTrue(f.store.get(staleId).isEmpty(), "已进过服的 PENDING 记录应删除");

            UUID freshId = UUID.randomUUID();
            long now = System.currentTimeMillis();
            assertTrue(f.store.put(new FirstJoinRecord(freshId, "world", 5.5, 80, 6.5,
                    10f, 0f, FirstJoinRecord.State.PENDING, now)));
            Fakes.offlineHasPlayedBefore = false;
            f.service.onPreLogin(allowed(freshId));
            assertEquals(FirstJoinRecord.State.PENDING, f.store.get(freshId).orElseThrow().state());

            // 新玩家没有记录、点池为空：安全降级，不抛异常、不写假记录。
            UuidState noRecord = new UuidState(UUID.randomUUID());
            f.service.onPreLogin(allowed(noRecord.id));
            assertTrue(f.store.get(noRecord.id).isEmpty());
        } finally {
            f.close();
        }
    }

    @Test
    void resumedPlanFinalizesOnJoinAndQuitClearsState() throws Exception {
        Fx f = new Fx(TestSupport.defaultYaml());
        try {
            UUID id = UUID.randomUUID();
            assertTrue(f.store.put(new FirstJoinRecord(id, "world", 1.5, 80, 2.5,
                    30f, 10f, FirstJoinRecord.State.PENDING, System.currentTimeMillis())));
            Fakes.offlineHasPlayedBefore = false;
            f.service.onPreLogin(allowed(id));
            Fakes.FakePlayer player = new Fakes.FakePlayer(id, "Newbie", f.world.proxy(),
                    1.5, 80, 2.5, 30f, 10f);
            Map<UUID, Player> players = new HashMap<>();
            players.put(id, player.proxy());
            f.players.put(id, player.proxy());
            f.service.onJoin(new PlayerJoinEvent(player.proxy(), Component.empty()));
            f.scheduler.advanceTicks(2);
            assertNotNull(player.bedSpawn, "合法 PENDING 计划在落地后应写入重生点");
            assertEquals(1.5, player.bedSpawn.getX(), 1e-9);
            assertTrue(player.messages.stream().anyMatch(m -> m.contains("安家")));
            long deadline = System.currentTimeMillis() + 2000;
            while (System.currentTimeMillis() < deadline) {
                if (f.store.get(id).map(r -> r.state() == FirstJoinRecord.State.DONE).orElse(false)) break;
                Thread.sleep(10);
            }
            assertEquals(FirstJoinRecord.State.DONE, f.store.get(id).orElseThrow().state());

            // 退出事件清理短生命周期状态；再次退出/停服也不抛异常。
            f.service.onQuit(new PlayerQuitEvent(player.proxy(), Component.empty()));
            f.service.onQuit(new PlayerQuitEvent(player.proxy(), Component.empty()));
            f.service.shutdown();
            UUID none = UUID.randomUUID();
            Fakes.FakePlayer empty = new Fakes.FakePlayer(none, "NoPlan", f.world.proxy(),
                    0, 64, 0, 0, 0);
            f.service.onJoin(new PlayerJoinEvent(empty.proxy(), Component.empty()));
        } finally {
            f.close();
        }
    }

    @Test
    void landedHookReceivesActualWorldOnceWhenFirstJoinRecordFinalizes() throws Exception {
        Fx f = new Fx(TestSupport.defaultYaml());
        try {
            java.util.concurrent.atomic.AtomicInteger calls =
                    new java.util.concurrent.atomic.AtomicInteger();
            java.util.concurrent.atomic.AtomicReference<String> hookedWorld =
                    new java.util.concurrent.atomic.AtomicReference<>();
            java.util.concurrent.atomic.AtomicReference<Player> hookedPlayer =
                    new java.util.concurrent.atomic.AtomicReference<>();
            f.service.setLandedHook((player, world) -> {
                calls.incrementAndGet();
                hookedPlayer.set(player);
                hookedWorld.set(world);
            });
            UUID id = UUID.randomUUID();
            assertTrue(f.store.put(new FirstJoinRecord(id, "world", 1.5, 80, 2.5,
                    30f, 10f, FirstJoinRecord.State.PENDING, System.currentTimeMillis())));
            Fakes.offlineHasPlayedBefore = false;
            f.service.onPreLogin(allowed(id));
            Fakes.FakePlayer player = new Fakes.FakePlayer(id, "Hooked", f.world.proxy(),
                    1.5, 80, 2.5, 30f, 10f);
            f.players.put(id, player.proxy());
            f.service.onJoin(new PlayerJoinEvent(player.proxy(), Component.empty()));
            f.scheduler.advanceTicks(2);
            assertEquals(1, calls.get(), "首登真实落定后应通知一次按世界首次进入模块");
            assertEquals("world", hookedWorld.get());
            assertTrue(hookedPlayer.get() == player.proxy());
            long deadline = System.currentTimeMillis() + 2000;
            while (System.currentTimeMillis() < deadline) {
                if (f.store.get(id).map(r -> r.state() == FirstJoinRecord.State.DONE).orElse(false)) break;
                Thread.sleep(10);
            }
            assertEquals(FirstJoinRecord.State.DONE, f.store.get(id).orElseThrow().state());
            assertEquals(1, calls.get(), "最终写 DONE 不能重复通知");
        } finally {
            f.close();
        }
    }

    private record UuidState(UUID id) {
    }

    private static AsyncPlayerPreLoginEvent allowed(UUID id) throws Exception {
        com.destroystokyo.paper.profile.PlayerProfile profile =
                (com.destroystokyo.paper.profile.PlayerProfile) java.lang.reflect.Proxy.newProxyInstance(
                        com.destroystokyo.paper.profile.PlayerProfile.class.getClassLoader(),
                        new Class<?>[]{com.destroystokyo.paper.profile.PlayerProfile.class},
                        (proxy, method, args) -> switch (method.getName()) {
                            case "getId", "getUniqueId" -> id;
                            case "getName" -> "Tester";
                            case "hashCode" -> id.hashCode();
                            case "equals" -> proxy == args[0];
                            case "toString" -> "Tester/" + id;
                            default -> Fakes.defaultValue(method.getReturnType());
                        });
        // Paper 1.20.6 在 PlayerProfile 前新增 boolean 参数，1.20.4 没有；按运行时构造器适配以同时编译两套 API。
        try {
            return AsyncPlayerPreLoginEvent.class
                    .getConstructor(String.class, InetAddress.class, UUID.class, boolean.class,
                            com.destroystokyo.paper.profile.PlayerProfile.class)
                    .newInstance("Tester", InetAddress.getLoopbackAddress(), id, false, profile);
        } catch (NoSuchMethodException legacy) {
            return AsyncPlayerPreLoginEvent.class
                    .getConstructor(String.class, InetAddress.class, UUID.class,
                            com.destroystokyo.paper.profile.PlayerProfile.class)
                    .newInstance("Tester", InetAddress.getLoopbackAddress(), id, profile);
        }
    }

    private static org.bukkit.configuration.file.YamlConfiguration yamlWith(String path, Object value) {
        var yaml = TestSupport.defaultYaml();
        yaml.set(path, value);
        return yaml;
    }

    private static final class Fx {
        final Fakes.FakeWorld world = Fakes.world("world");
        final Fakes.SyncScheduler scheduler = new Fakes.SyncScheduler();
        final Map<UUID, Player> players = new HashMap<>();
        final Runnable restore;
        final Plugin plugin;
        final XrConfig config;
        final Database database;
        final FirstJoinStore store;
        final SpotPoolManager pools;
        final FirstJoinService service;

        Fx(org.bukkit.configuration.file.YamlConfiguration yaml) throws Exception {
            Map<String, World> worlds = new HashMap<>();
            worlds.put("world", world.proxy());
            restore = Fakes.installServer(worlds, players);
            Path folder = Fakes.tempFolder();
            plugin = Fakes.plugin(folder, yaml);
            config = new XrConfig(plugin);
            database = Database.open(new XrConfig.StorageSettings("h2", "fj_",
                    folder.resolve("data/xrwarp").toString(), false, "127.0.0.1", 3306,
                    "minecraft", "root", "", false, "UTC", 4, 1, 5000), folder, LOG);
            store = new FirstJoinStore(database, LOG);
            store.load();
            ClaimRegistry registry = new ClaimRegistry(plugin);
            SafetyGate safety = new SafetyGate(config);
            BadSpotLedger ledger = new BadSpotLedger(plugin);
            pools = new SpotPoolManager(plugin, config, registry, safety, scheduler, ledger);
            RandomEngine engine = new RandomEngine(config, registry, scheduler, safety, ledger);
            service = new FirstJoinService(plugin, config, store, pools, engine, registry, scheduler);
            service.register(plugin);
        }

        void close() {
            try {
                service.shutdown();
                pools.shutdown();
                store.close();
                database.close();
            } catch (Exception ignored) {
            } finally {
                restore.run();
            }
        }
    }
}
