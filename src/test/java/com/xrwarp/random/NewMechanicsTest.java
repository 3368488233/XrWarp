package com.xrwarp.random;

import com.xrwarp.config.XrConfig;
import com.xrwarp.testutil.TestSupport;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 同区块多列采样、坏点阈值账本、诊断统计、全局背压、点池需求/退避状态机。 */
public final class NewMechanicsTest {

    @Test
    void columnSamplerCoversWholeChunkWithoutRepeats() {
        Set<Integer> seen = new HashSet<>();
        for (int start = 0; start < 256; start += 37) {
            for (int step = 0; step < 256; step++) {
                int index = ColumnSampler.cellIndex(start, step);
                assertTrue(index >= 0 && index < 256);
                if (start == 0) seen.add(index);
                int x = ColumnSampler.blockX(-3, index);
                int z = ColumnSampler.blockZ(7, index);
                assertTrue(x >= (-3 << 4) && x < (-3 << 4) + 16);
                assertTrue(z >= (7 << 4) && z < (7 << 4) + 16);
            }
        }
        assertEquals(256, seen.size(), "固定步长必须遍历区块内全部 256 列且不重复");
        assertTrue(ColumnSampler.inRing(10, 0, 0, 0, 5, 10));
        assertTrue(ColumnSampler.inRing(0, 0, 0, 0, 0, 0));
        assertFalse(ColumnSampler.inRing(11, 0, 0, 0, 5, 10));
        assertFalse(ColumnSampler.inRing(4, 0, 0, 0, 5, 10));
    }

    @Test
    void ledgerRequiresConsecutiveFailuresAndSuccessClears() throws Exception {
        Path dir = Files.createTempDirectory("xrwarp-ledger-threshold");
        BadSpotLedger ledger = new BadSpotLedger(fakePlugin(dir.toFile()));
        ledger.recordFailure("world", 10, 10, 60, 2);
        assertFalse(ledger.isBad("world", 10, 10));
        assertEquals(1, ledger.pendingFailures("world", 10, 10));
        ledger.recordFailure("other", 40, 40, 60, 2);
        assertFalse(ledger.isBad("world", 10, 10), "同区块失败才累计，跨区块不串线");
        assertEquals(1, ledger.pendingFailures("world", 10, 10));
        ledger.recordFailure("world", 15, 15, 60, 2);
        assertTrue(ledger.isBad("world", 10, 10));
        assertEquals(0, ledger.pendingFailures("world", 10, 10));

        ledger.recordSuccess("world", 10, 10);
        assertFalse(ledger.isBad("world", 10, 10));
        ledger.recordFailure("world", 10, 10, 60, 1);
        assertTrue(ledger.isBad("world", 10, 10), "阈值 1 时单次失败立即拉黑");
        ledger.recordFailure("world", 50, 50, 0, 1);
        assertFalse(ledger.isBad("world", 50, 50), "ttl<=0 不记录");
        assertFalse(ledger.isBad(null, 0, 0));
        assertFalse(ledger.isBad("world", 999, 999));
    }

    @Test
    void diagnosticsCountsOutcomesAndPercentiles() {
        SearchDiagnostics d = new SearchDiagnostics();
        d.searchStarted();
        d.searchStarted();
        d.searchStarted();
        d.searchStarted();
        d.searchStarted();
        d.searchCompleted(SearchDiagnostics.SearchResult.SUCCESS, 10_000_000L);
        d.searchCompleted(SearchDiagnostics.SearchResult.NO_SAFE, 20_000_000L);
        d.searchCompleted(SearchDiagnostics.SearchResult.TIMEOUT, 30_000_000L);
        d.searchCompleted(SearchDiagnostics.SearchResult.CANCELLED, 40_000_000L);
        d.searchCompleted(null, -5L);
        d.candidate(SearchDiagnostics.Reason.FOUND);
        d.candidate(SearchDiagnostics.Reason.TERRAIN);
        d.candidate(null);
        d.columnsChecked(3);
        d.columnsChecked(0);
        d.columnsChecked(-2);
        d.chunkLoad();
        d.backpressureSkip();
        SearchDiagnostics.Snapshot snap = d.snapshot();
        assertEquals(5, snap.started());
        assertEquals(1, snap.succeeded());
        assertEquals(1, snap.noSafe());
        assertEquals(1, snap.timedOut());
        assertEquals(1, snap.cancelled());
        assertEquals(1, snap.errors());
        assertEquals(1, snap.chunkLoads());
        assertEquals(3, snap.columnsChecked());
        assertEquals(1, snap.backpressureSkips());
        assertEquals(5, snap.latencySamples());
        assertEquals(20, snap.p50Millis());
        assertEquals(40, snap.p95Millis(), "最近秩 P95：5 个样本取第 5 个（最大 40ms）");
        assertEquals(1, snap.reason(SearchDiagnostics.Reason.FOUND));
        assertEquals(1, snap.reason(SearchDiagnostics.Reason.TERRAIN));
        assertEquals(1, snap.reason(SearchDiagnostics.Reason.OTHER));
        assertEquals(0, snap.reason(null));
        assertEquals(0, SearchDiagnostics.percentile(new long[0], 0.5));
        assertEquals(7, SearchDiagnostics.percentile(new long[]{5, 7, 9}, 0.5));
        assertEquals(9, SearchDiagnostics.percentile(new long[]{5, 7, 9}, 1.0));
        assertEquals(5, SearchDiagnostics.percentile(new long[]{5, 7, 9}, 0.0));
    }

    @Test
    void poolDemandWindowAndFailureBackoff() {
        YamlConfiguration yaml = TestSupport.defaultYaml();
        yaml.set("rtp.pool.demand-only", true);
        yaml.set("rtp.pool.demand-window-seconds", 60);
        yaml.set("rtp.pool.failure-backoff-seconds", 30);
        XrConfig config = TestSupport.config(yaml).config();
        Plugin plugin = fakePlugin(new File("target"));
        PoolHealthTracker health = new PoolHealthTracker(config, plugin);
        SpotPool pool = pool("region-a", config);

        assertFalse(health.shouldRefill(pool), "没有需求时空起点池不补货");
        health.noteDemand(pool);
        assertTrue(health.shouldRefill(pool));
        assertEquals(0, health.backoffRemainingSeconds(pool));

        health.recordFailure(pool, SpotPool.Reason.TERRAIN);
        assertFalse(health.isBackedOff(pool), "地形类失败不应触发系统退避");
        health.recordFailure(pool, SpotPool.Reason.PRESSURE);
        assertFalse(health.isBackedOff(pool), "点池满/背压丢弃是容量压力，不应触发系统故障退避");
        health.recordFailure(pool, SpotPool.Reason.OTHER);
        assertTrue(health.isBackedOff(pool));
        assertFalse(health.shouldRefill(pool));
        long first = health.backoffRemainingSeconds(pool);
        assertTrue(first >= 29 && first <= 30, "首次系统失败退避约 30 秒");
        health.recordFailure(pool, SpotPool.Reason.OTHER);
        long second = health.backoffRemainingSeconds(pool);
        assertTrue(second >= 59 && second <= 60, "连续失败按 2 倍指数增长");
        health.recordSuccess(pool);
        assertFalse(health.isBackedOff(pool));
        assertTrue(health.shouldRefill(pool));
        assertTrue(health.lastDemandAt("region-a") > 0L);
        assertTrue(health.lastDemandAt("missing") == 0L);
        health.reset();
        assertEquals(0L, health.lastDemandAt("region-a"));
        // 空引用安全检查
        assertFalse(health.shouldRefill(null));
        assertFalse(health.isBackedOff(null));
        assertEquals(0L, health.backoffRemainingSeconds(null));

        // join 池必须常驻补货：服务器空闲超过需求窗口与点库存 TTL 后，新玩家首登仍要立即有货。
        SpotPool joinPool = pool("join", config);
        assertTrue(health.shouldRefill(joinPool), "join 池不受 demand-only 需求窗口限制");
        health.recordFailure(joinPool, SpotPool.Reason.OTHER);
        assertFalse(health.shouldRefill(joinPool), "join 池仍受系统故障退避约束");
        health.recordSuccess(joinPool);
        assertTrue(health.shouldRefill(joinPool));

        // first-entry 池与 join 池一样必须常驻补货，但同样受系统故障退避约束。
        SpotPool firstEntryPool = pool("first-entry:nether", config);
        assertTrue(health.shouldRefill(firstEntryPool), "first-entry 池不受 demand-only 需求窗口限制");
        assertEquals(0L, health.lastDemandAt("first-entry:nether"), "豁免补货不应伪造需求时间");
        health.recordFailure(firstEntryPool, SpotPool.Reason.OTHER);
        assertFalse(health.shouldRefill(firstEntryPool), "first-entry 池仍受系统故障退避约束");
        health.recordSuccess(firstEntryPool);
        assertTrue(health.shouldRefill(firstEntryPool));
    }

    @Test
    void chunkLoadLimiterIsStrictAndPressureAdaptive() throws Exception {
        YamlConfiguration yaml = TestSupport.defaultYaml();
        yaml.set("search.max-global-chunk-loads", 12);
        yaml.set("search.pressure-low-tps", 17.0);
        yaml.set("search.pressure-high-mspt", 40.0);
        XrConfig config = TestSupport.config(yaml).config();
        ChunkLoadLimiter limiter = new ChunkLoadLimiter(config);
        limiter.invalidatePressure();
        assertEquals(0, limiter.pressureLevel(), "测试环境默认无压力");
        assertEquals(12, limiter.limit());
        assertEquals("正常", limiter.pressureLabel());

        for (int i = 0; i < 12; i++) assertTrue(limiter.tryAcquire());
        assertFalse(limiter.tryAcquire());
        assertFalse(limiter.tryAcquire(0L));
        assertEquals(12, limiter.inFlight());
        limiter.release();
        assertTrue(limiter.tryAcquire());
        for (int i = 0; i < 20; i++) limiter.release();
        assertEquals(0, limiter.inFlight(), "多余 release 不会把计数减成负数");

        Field serverField = Bukkit.class.getDeclaredField("server");
        serverField.setAccessible(true);
        Object previous = serverField.get(null);
        try {
            serverField.set(null, fakeServer(16.0, 0.0));
            limiter.invalidatePressure();
            assertEquals(1, limiter.pressureLevel());
            assertEquals("偏高", limiter.pressureLabel());
            assertEquals(6, limiter.limit());

            serverField.set(null, fakeServer(10.0, 0.0));
            limiter.invalidatePressure();
            assertEquals(2, limiter.pressureLevel());
            assertEquals("严重", limiter.pressureLabel());
            assertEquals(3, limiter.limit());

            serverField.set(null, fakeServer(20.0, 60.0));
            limiter.invalidatePressure();
            assertEquals(2, limiter.pressureLevel(), "MSPT 超过高阈值 1.25 倍进入严重档");

            serverField.set(null, fakeServer(20.0, 0.0));
            limiter.invalidatePressure();
            assertEquals(0, limiter.pressureLevel());
            assertEquals(12, limiter.limit());
        } finally {
            serverField.set(null, previous);
        }
    }

    private static Server fakeServer(double tps, double mspt) {
        return (Server) Proxy.newProxyInstance(Server.class.getClassLoader(),
                new Class<?>[]{Server.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getTPS" -> new double[]{tps, tps, tps};
                    case "getAverageTickTime" -> mspt;
                    case "toString" -> "FakeServer";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> null;
                });
    }

    private static SpotPool pool(String id, XrConfig config) {
        XrConfig.PoolSettings p = config.pool();
        RegionSpec spec = RegionSpec.builder(id, "world")
                .pool(p.targetSize(), p.batchSize(), p.maxInFlight())
                .build();
        PoolHost host = new PoolHost() {
            @Override
            public void generate(SpotPool pool) {
            }

            @Override
            public long spotTtlMillis() {
                return 1000L;
            }
        };
        return new SpotPool(spec, host);
    }

    private static Plugin fakePlugin(File dataFolder) {
        Logger logger = Logger.getLogger("XrWarpNewMechanicsTest");
        logger.setUseParentHandlers(false);
        return (Plugin) Proxy.newProxyInstance(Plugin.class.getClassLoader(), new Class<?>[]{Plugin.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getDataFolder" -> dataFolder;
                    case "getLogger" -> logger;
                    case "getName" -> "XrWarpTest";
                    case "toString" -> "XrWarpTestPlugin";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> null;
                });
    }
}
