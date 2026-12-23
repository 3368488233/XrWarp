package com.xrwarp.economy;

import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.Fakes;
import com.xrwarp.testutil.TestSupport;
import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P3-1：经济锁改为实例级按 UUID 细粒度锁，不同 UUID/不同实例互不阻塞且容量有上限。 */
public final class EconomyBridgeLockTest {

    @BeforeAll
    static void bootstrap() {
        BukkitBootstrap.install();
    }

    @Test
    void differentUuidsDoNotBlockEachOtherAndTrackedLocksStayBounded() throws Exception {
        Provider provider = new Provider();
        ServerFixture fixture = new ServerFixture(provider);
        ExecutorService pool = Executors.newFixedThreadPool(2, r -> {
            Thread thread = new Thread(r, "XrWarp-Econ-LockTest");
            thread.setDaemon(true);
            return thread;
        });
        try {
            EconomyBridge bridge = new EconomyBridge(fixture.plugin);
            assertTrue(bridge.hasEconomy());
            OfflinePlayer first = player(UUID.randomUUID());
            OfflinePlayer second = player(UUID.randomUUID());
            provider.blockOnceFor(first.getUniqueId());
            Future<EconomyBridge.WithdrawReceipt> blocked =
                    pool.submit(() -> bridge.withdrawReceipt(castPlayer(first), 1.0, "op-a"));
            assertTrue(provider.entered.await(3, TimeUnit.SECONDS),
                    "UUID A 的第三方扣费应已进入阻塞");
            Future<EconomyBridge.WithdrawReceipt> other =
                    pool.submit(() -> bridge.withdrawReceipt(castPlayer(second), 1.0, "op-b"));
            EconomyBridge.WithdrawReceipt otherReceipt = other.get(1, TimeUnit.SECONDS);
            assertEquals(EconomyBridge.WithdrawOutcome.SUCCESS, otherReceipt.outcome(),
                    "不同 UUID 的经济调用不得被同一条带锁阻塞");
            provider.release.countDown();
            assertEquals(EconomyBridge.WithdrawOutcome.SUCCESS,
                    blocked.get(3, TimeUnit.SECONDS).outcome());

            for (int i = 0; i < EconomyBridge.MAX_ACCOUNT_LOCKS + 200; i++) {
                assertEquals(10.0, bridge.queryBalance(player(UUID.randomUUID())));
            }
            assertTrue(bridge.trackedAccountLocks() <= EconomyBridge.MAX_ACCOUNT_LOCKS,
                    "按 UUID 锁表必须有硬上限，实际 " + bridge.trackedAccountLocks());
            assertTrue(bridge.trackedAccountLocks() > 0);
        } finally {
            provider.release.countDown();
            pool.shutdownNow();
            fixture.close();
        }
    }

    @Test
    void accountLockStateIsNotSharedAcrossBridgeInstances() throws Exception {
        Provider provider = new Provider();
        ServerFixture fixture = new ServerFixture(provider);
        ExecutorService pool = Executors.newFixedThreadPool(2, r -> {
            Thread thread = new Thread(r, "XrWarp-Econ-InstanceTest");
            thread.setDaemon(true);
            return thread;
        });
        try {
            EconomyBridge firstBridge = new EconomyBridge(fixture.plugin);
            EconomyBridge secondBridge = new EconomyBridge(fixture.plugin);
            OfflinePlayer player = player(UUID.randomUUID());
            provider.blockOnceFor(player.getUniqueId());
            Future<EconomyBridge.WithdrawReceipt> blocked =
                    pool.submit(() -> firstBridge.withdrawReceipt(castPlayer(player), 1.0, "op-1"));
            assertTrue(provider.entered.await(3, TimeUnit.SECONDS));
            Future<EconomyBridge.WithdrawReceipt> second =
                    pool.submit(() -> secondBridge.withdrawReceipt(castPlayer(player), 1.0, "op-2"));
            assertEquals(EconomyBridge.WithdrawOutcome.SUCCESS,
                    second.get(1, TimeUnit.SECONDS).outcome(),
                    "锁状态必须属于 EconomyBridge 实例，不得使用跨实例静态锁");
            provider.release.countDown();
            blocked.get(3, TimeUnit.SECONDS);
        } finally {
            provider.release.countDown();
            pool.shutdownNow();
            fixture.close();
        }
    }

    private static OfflinePlayer player(UUID id) {
        return (OfflinePlayer) Proxy.newProxyInstance(OfflinePlayer.class.getClassLoader(),
                new Class<?>[]{OfflinePlayer.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> id;
                    case "getName" -> "Econ-" + id.toString().substring(0, 4);
                    case "toString" -> "OfflinePlayer(" + id + ")";
                    case "hashCode" -> id.hashCode();
                    case "equals" -> proxy == args[0];
                    default -> Fakes.defaultValue(method.getReturnType());
                });
    }

    private static org.bukkit.entity.Player castPlayer(OfflinePlayer player) {
        UUID id = player.getUniqueId();
        return (org.bukkit.entity.Player) Proxy.newProxyInstance(
                org.bukkit.entity.Player.class.getClassLoader(),
                new Class<?>[]{org.bukkit.entity.Player.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> id;
                    case "getName" -> "Econ-" + id.toString().substring(0, 4);
                    case "isOnline" -> true;
                    case "toString" -> "FakePlayer(" + id + ")";
                    case "hashCode" -> id.hashCode();
                    case "equals" -> proxy == args[0];
                    default -> Fakes.defaultValue(method.getReturnType());
                });
    }

    private static final class Provider {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicReference<UUID> blockedUuid = new AtomicReference<>();
        final AtomicBoolean shouldBlock = new AtomicBoolean(false);

        void blockOnceFor(UUID uuid) {
            blockedUuid.set(uuid);
            shouldBlock.set(true);
        }

        Economy economy() {
            return (Economy) Proxy.newProxyInstance(Economy.class.getClassLoader(),
                    new Class<?>[]{Economy.class}, (proxy, method, args) -> switch (method.getName()) {
                        case "getBalance" -> {
                            blockIfNeeded(args);
                            yield 10.0;
                        }
                        case "withdrawPlayer" -> {
                            blockIfNeeded(args);
                            yield new EconomyResponse(true);
                        }
                        case "depositPlayer" -> new EconomyResponse(true);
                        case "getName" -> "LockTestEconomy";
                        case "toString" -> "LockTestEconomy";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> Fakes.defaultValue(method.getReturnType());
                    });
        }

        private void blockIfNeeded(Object[] args) throws InterruptedException {
            if (args != null && args.length > 0 && args[0] instanceof OfflinePlayer player
                    && player.getUniqueId().equals(blockedUuid.get())
                    && shouldBlock.compareAndSet(true, false)) {
                entered.countDown();
                release.await(5, TimeUnit.SECONDS);
            }
        }
    }

    private static final class ServerFixture {
        final Plugin plugin;
        final Runnable restore;

        ServerFixture(Provider provider) {
            plugin = Fakes.plugin(Fakes.tempFolder(), TestSupport.defaultYaml());
            Plugin vault = (Plugin) Proxy.newProxyInstance(Plugin.class.getClassLoader(),
                    new Class<?>[]{Plugin.class}, (p, method, args) -> switch (method.getName()) {
                        case "getName" -> "Vault";
                        case "isEnabled" -> true;
                        case "toString" -> "VaultLockTest";
                        case "hashCode" -> System.identityHashCode(p);
                        case "equals" -> p == args[0];
                        default -> Fakes.defaultValue(method.getReturnType());
                    });
            Economy economy = provider.economy();
            RegisteredServiceProvider<Economy> registration = new RegisteredServiceProvider<>(
                    Economy.class, economy, ServicePriority.Normal, vault);
            ServicesManager services = (ServicesManager) Proxy.newProxyInstance(
                    ServicesManager.class.getClassLoader(), new Class<?>[]{ServicesManager.class},
                    (p, method, args) -> switch (method.getName()) {
                        case "getRegistration" -> registration;
                        case "getProvider" -> economy;
                        case "toString" -> "LockTestServices";
                        case "hashCode" -> System.identityHashCode(p);
                        case "equals" -> p == args[0];
                        default -> Fakes.defaultValue(method.getReturnType());
                    });
            Fakes.FakeWorld world = Fakes.world("world");
            Map<String, World> worlds = new HashMap<>();
            worlds.put("world", world.proxy());
            restore = Fakes.installServer(worlds, new HashMap<>(), Map.of("Vault", vault), services);
        }

        void close() {
            restore.run();
        }
    }
}
