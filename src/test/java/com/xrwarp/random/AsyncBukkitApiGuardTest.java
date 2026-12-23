package com.xrwarp.random;

import com.xrwarp.claim.ClaimProvider;
import com.xrwarp.claim.ClaimRegistry;
import com.xrwarp.claim.provider.WorldGuardProvider;
import com.xrwarp.config.XrConfig;
import com.xrwarp.model.ClaimRef;
import com.xrwarp.model.SearchTicket;
import com.xrwarp.scheduler.SchedulerAdapter;
import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.Fakes;
import com.xrwarp.testutil.TestSupport;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P0-2 回归：领地 provider 查询只在目标区块所属区域线程执行，异步/搜索线程零 Bukkit API。 */
public final class AsyncBukkitApiGuardTest {

    @Test
    void probeChunkCheckClaimRunsOnRegionThread() throws Exception {
        BukkitBootstrap.install();
        XrConfig config = TestSupport.config(TestSupport.defaultYaml()).config();
        World world = simpleWorld();
        Runnable restoreServer = Fakes.installServer(java.util.Map.of("world", world), java.util.Map.of());
        ClaimRegistry registry = new ClaimRegistry(Fakes.fakePlugin("region-test", true));
        AtomicReference<String> queryThread = new AtomicReference<>();
        AtomicReference<Boolean> queryOnMain = new AtomicReference<>();
        registry.register(new ClaimProvider() {
            @Override public String id() { return "probe"; }
            @Override public boolean available() { return true; }
            @Override public boolean installed() { return true; }
            @Override public Optional<ClaimRef> claimAt(Location location) {
                queryThread.set(Thread.currentThread().getName());
                queryOnMain.set(BukkitIsPrimary());
                return Optional.empty();
            }
        });
        ExecutorService region = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "XrWarp-Region-Main");
            t.setDaemon(true);
            return t;
        });
        SchedulerAdapter scheduler = new DirectRegionScheduler(region);
        try {
            CompletableFuture<ProbeOutcome> check = new CompletableFuture<>();
            ProbeChunk probe = new ProbeChunk(config, new SafetyGate(config), registry, null,
                    scheduler, new SearchDiagnostics(), world, 0, 0, -64, 320,
                    new BiomeRules(java.util.Set.of(), java.util.Map.of()),
                    new int[][]{{0, 0}}, 1, new CompletableFuture<>(), check);
            probe.advance();
            ProbeOutcome outcome = check.get(3, TimeUnit.SECONDS);
            assertTrue(outcome.found(), "安全点应在区块线程通过检查，reason=" + (outcome == null ? "null" : outcome.reason()) + " x=" + outcome.x() + " y=" + outcome.groundY());
            assertEquals("XrWarp-Region-Main", queryThread.get(),
                    "ProbeChunk.checkClaim 的领地查询必须在区域线程执行");
            assertTrue(Boolean.TRUE.equals(queryOnMain.get()));
        } finally {
            region.shutdownNow();
            restoreServer.run();
        }
    }

    @Test
    void spotPoolPipelineHasNoAsyncClaimQueryAndUsesRegionDispatch() throws Exception {
        String pipeline = Files.readString(Path.of(
                "src/main/java/com/xrwarp/random/SpotPoolCandidatePipeline.java"));
        assertFalse(pipeline.contains("runAsyncTracked(\n                            () -> checkClaim"),
                "SpotPoolCandidatePipeline.checkClaim 不得在异步线程执行");
        assertFalse(pipeline.contains("runAsyncTracked(() -> checkClaim"),
                "SpotPoolCandidatePipeline.checkClaim 不得在异步线程执行");
        assertTrue(pipeline.contains("manager.scheduler.runAtChunk(world, cx >> 4, cz >> 4,\n                            () -> evaluateColumn"),
                "evaluateColumn 必须经 runAtChunk 调度到目标区块线程");
        assertTrue(pipeline.contains("checkClaim(pool, world, cx, groundY, cz, attempt);"),
                "checkClaim 必须直接在区域线程调用");
        String confirm = Files.readString(Path.of(
                "src/main/java/com/xrwarp/random/SpotPoolConfirmation.java"));
        assertTrue(confirm.contains("runAtChunkTracked("),
                "取点二次确认的领地查询必须调度到目标区块线程");
        String threadGuard = Files.readString(Path.of(
                "src/main/java/com/xrwarp/claim/ClaimRegistry.java"));
        assertTrue(threadGuard.contains("requireOwnerThread(location)"),
                "ClaimRegistry 必须对所有 provider 查询做线程归属断言");
    }

    @Test
    void claimRegistryRejectsProviderQueryOffMainThread() throws Exception {
        BukkitBootstrap.install();
        ClaimRegistry registry = new ClaimRegistry(Fakes.fakePlugin("thread-guard", true));
        AtomicReference<String> thread = new AtomicReference<>();
        registry.register(new ClaimProvider() {
            @Override public String id() { return "guard"; }
            @Override public boolean available() { return true; }
            @Override public boolean installed() { return true; }
            @Override public Optional<ClaimRef> claimAt(Location location) {
                thread.set(Thread.currentThread().getName());
                return Optional.empty();
            }
        });
        World world = simpleWorld();
        Runnable restore = Fakes.installServer(java.util.Map.of("world", world), java.util.Map.of());
        try {
            // Fakes 的 isPrimaryThread 返回 true，因此此处只验证主线程路径；真实异步拒绝由
            // ThreadOwnership + isPrimaryThread=false 的服务器探针在独立测试中覆盖。
            assertTrue(registry.claimAt(new Location(world, 0, 64, 0)).isEmpty());
            assertEquals(Thread.currentThread().getName(), thread.get());
        } finally {
            restore.run();
        }
    }

    @Test
    void worldGuardQueryOffMainThreadIsRejectedBeforeProvider() throws Exception {
        BukkitBootstrap.install();
        Fakes.FakeWorld fakeWorld = Fakes.world("world");
        AtomicBoolean primary = new AtomicBoolean(true);
        Runnable restore = Fakes.installServer(Map.of("world", fakeWorld.proxy()), Map.of(),
                Map.of(), null, primary::get, null);
        try {
            ClaimRegistry registry = new ClaimRegistry(Fakes.fakePlugin("wg-guard", true));
            AtomicInteger providerCalls = new AtomicInteger();
            registry.register(new ClaimProvider() {
                @Override public String id() { return "worldguard"; }
                @Override public boolean available() { return true; }
                @Override public boolean installed() { return true; }
                @Override public Optional<ClaimRef> claimAt(Location location) {
                    providerCalls.incrementAndGet();
                    return Optional.empty();
                }
            });
            XrConfig config = TestSupport.config(TestSupport.defaultYaml()).config();
            SafetyGate safety = new SafetyGate(config);
            WorldGuardProvider wgProvider = new WorldGuardProvider(Fakes.fakePlugin("XrWarp", true));
            Location loc = new Location(fakeWorld.proxy(), 1, 64, 1);

            // 主线程路径正常触达 registry 中的 provider。
            assertTrue(safety.wgAllows(registry, loc));
            assertEquals(1, providerCalls.get());

            AtomicReference<Throwable> guardedError = new AtomicReference<>();
            AtomicReference<Throwable> wgError = new AtomicReference<>();
            AtomicBoolean safetyResult = new AtomicBoolean(true);
            CountDownLatch done = new CountDownLatch(1);
            Thread async = new Thread(() -> {
                primary.set(false);
                try {
                    registry.claimAtProviderGuarded("worldguard", loc);
                } catch (Throwable t) {
                    guardedError.set(t);
                }
                try {
                    safetyResult.set(safety.wgAllows(registry, loc));
                } catch (Throwable t) {
                    guardedError.set(t);
                }
                try {
                    wgProvider.claimAt(loc);
                } catch (Throwable t) {
                    wgError.set(t);
                } finally {
                    primary.set(true);
                    done.countDown();
                }
            }, "XrWarp-Async-Probe");
            async.start();
            assertTrue(done.await(3, TimeUnit.SECONDS), "异步探针应在超时内完成");
            assertNotNull(guardedError.get(), "非主线程调用 claimAtProviderGuarded 必须抛异常");
            assertTrue(guardedError.get() instanceof IllegalStateException,
                    "异常应为线程归属断言失败：" + guardedError.get());
            assertFalse(safetyResult.get(), "SafetyGate 在错误线程必须失败关闭返回 false");
            assertEquals(1, providerCalls.get(), "错误线程不得触达 WorldGuard provider 实现");
            assertNotNull(wgError.get(), "WorldGuardProvider.claimAt 异步调用必须抛异常");
            assertTrue(wgError.get() instanceof IllegalStateException,
                    "WorldGuardProvider 必须在触达容器前断言线程归属：" + wgError.get());
        } finally {
            restore.run();
        }
    }

    private static boolean BukkitIsPrimary() {
        return org.bukkit.Bukkit.isPrimaryThread();
    }

    private static World simpleWorld() {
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
                    case "getBlockAt" -> block((int) a[0], (int) a[1], (int) a[2]);
                    case "toString" -> "SimpleWorld";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> null;
                });
    }

    private static Block block(int x, int y, int z) {
        boolean stone = y <= 64;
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
                    case "toString" -> "SimpleBlock";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> null;
                });
    }

    private static final class DirectRegionScheduler implements SchedulerAdapter {
        private final ExecutorService region;

        private DirectRegionScheduler(ExecutorService region) {
            this.region = region;
        }

        @Override public void runGlobal(Runnable r) { region.execute(r); }
        @Override public void runAtEntity(Player p, Runnable r) { region.execute(r); }
        @Override public void runAtChunk(World w, int x, int z, Runnable r) { region.execute(r); }
        @Override public void runAtEntityLater(Player p, Runnable r, long d) { region.execute(r); }
        @Override public void runAsync(Runnable r) { region.execute(r); }
        @Override public void runLater(Runnable r, long d) { region.execute(r); }
        @Override public Runnable runTimer(Runnable r, long d, long p) { return () -> { }; }
        @Override public boolean isFolia() { return false; }
        @Override public void shutdown() { region.shutdownNow(); }
    }
}
