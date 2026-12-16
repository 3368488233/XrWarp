package com.xrwarp.random;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** SpotPool 取点竞争、等待者唤醒与关闭语义的多线程回归。 */
public final class SpotPoolConcurrencyTest {

    @Test
    void concurrentPollReturnsEachSpotExactlyOnce() throws Exception {
        RegionSpec spec = RegionSpec.builder("race", "world")
                .shape(RegionSpec.Shape.CIRCLE).spread(RegionSpec.Spread.UNIFORM)
                .center(0, 0).radius(100, 1000).pool(200, 1, 4).build();
        SpotPool pool = new SpotPool(spec, new NoopHost());
        int total = 300;
        for (int i = 0; i < 180; i++) {
            assertTrue(pool.offer(spot(i)));
        }
        ExecutorService workers = Executors.newFixedThreadPool(8);
        Set<Double> seen = Collections.synchronizedSet(new HashSet<>());
        AtomicInteger duplicates = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(16);
        for (int w = 0; w < 16; w++) {
            workers.execute(() -> {
                try {
                    start.await();
                    for (int i = 0; i < 80; i++) {
                        PoolSpot p = pool.poll();
                        if (p != null && !seen.add(p.x())) duplicates.incrementAndGet();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(20, TimeUnit.SECONDS));
        workers.shutdownNow();
        assertEquals(0, duplicates.get(), "同一落点不能发给两个取点线程");
        assertEquals(180, seen.size());
        assertTrue(pool.statLine().contains("已取=180"));
    }

    @Test
    void concurrentOfferAndAcquireWakeAllWaiters() throws Exception {
        RegionSpec spec = RegionSpec.builder("wake", "world")
                .shape(RegionSpec.Shape.CIRCLE).center(0, 0).radius(100, 1000)
                .pool(64, 1, 4).build();
        SpotPool pool = new SpotPool(spec, new NoopHost());
        int waiters = 64;
        List<CompletableFuture<PoolSpot>> futures = new ArrayList<>();
        for (int i = 0; i < waiters; i++) futures.add(pool.acquire(5000));
        ExecutorService workers = Executors.newFixedThreadPool(8);
        CountDownLatch done = new CountDownLatch(8);
        for (int w = 0; w < 8; w++) {
            final int base = w;
            workers.execute(() -> {
                try {
                    for (int i = 0; i < waiters / 8; i++) {
                        pool.offer(spot(base * 1000 + i));
                    }
                } finally {
                    done.countDown();
                }
            });
        }
        assertTrue(done.await(20, TimeUnit.SECONDS));
        workers.shutdownNow();
        Set<Double> values = new HashSet<>();
        for (CompletableFuture<PoolSpot> f : futures) {
            PoolSpot p = f.get(5, TimeUnit.SECONDS);
            assertNotNull(p, "每个等待者都应被某个落点唤醒");
            values.add(p.x());
        }
        assertEquals(waiters, values.size(), "等待者之间不能拿到重复落点");
    }

    @Test
    void shutdownDuringConcurrentAcquireCompletesEveryFuture() throws Exception {
        RegionSpec spec = RegionSpec.builder("close", "world")
                .shape(RegionSpec.Shape.CIRCLE).center(0, 0).radius(100, 1000).build();
        SpotPool pool = new SpotPool(spec, new NoopHost());
        ExecutorService workers = Executors.newFixedThreadPool(8);
        List<CompletableFuture<PoolSpot>> futures = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch done = new CountDownLatch(8);
        for (int w = 0; w < 8; w++) {
            workers.execute(() -> {
                try {
                    for (int i = 0; i < 20; i++) futures.add(pool.acquire(10_000));
                } finally {
                    done.countDown();
                }
            });
        }
        Thread.sleep(100);
        pool.shutdown();
        assertTrue(done.await(20, TimeUnit.SECONDS));
        workers.shutdownNow();
        for (CompletableFuture<PoolSpot> f : futures) {
            assertTrue(f.get(5, TimeUnit.SECONDS) == null || f.isCompletedExceptionally());
        }
    }

    private static PoolSpot spot(int index) {
        return new PoolSpot("world", index + 0.5, 64, index * 2.0 + 0.5, 0f, 0f,
                System.currentTimeMillis());
    }

    private static final class NoopHost implements PoolHost {
        @Override public void generate(SpotPool pool) {}
        @Override public long spotTtlMillis() { return 90_000L; }
    }
}
