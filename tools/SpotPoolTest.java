package com.xrwarp.random;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * 纯 Java 点池队列测试：不加载 Bukkit，验证等待者、过期、容量与关闭语义。
 * 点池现在只存“已过滤 claim”的点，因此不再有 allowClaimed 分支。
 */
public final class SpotPoolTest {

    private static int passed;
    private static int failed;

    public static void main(String[] args) throws Exception {
        RegionSpec spec = RegionSpec.builder("test", "world")
                .shape(RegionSpec.Shape.CIRCLE).spread(RegionSpec.Spread.UNIFORM)
                .center(0, 0).radius(100, 1000).build();
        FakeHost host = new FakeHost();

        SpotPool pool = new SpotPool(spec, host);
        PoolSpot fresh = spot(System.currentTimeMillis());
        pool.offer(fresh);
        check("入队后可取", pool.poll() == fresh);
        check("取空返回 null", pool.poll() == null);

        SpotPool pool2 = new SpotPool(spec, host);
        pool2.offer(spot(System.currentTimeMillis() - 91_000));
        check("过期点不发放", pool2.poll() == null);

        SpotPool pool3 = new SpotPool(spec, host);
        CompletableFuture<PoolSpot> wait = pool3.acquire(1200);
        check("无点时进入等待", !wait.isDone());
        PoolSpot unclaimed = spot(System.currentTimeMillis());
        pool3.offer(unclaimed);
        check("有点时唤醒等待者", wait.isDone() && wait.join() == unclaimed);

        SpotPool pool4 = new SpotPool(spec, host);
        CompletableFuture<PoolSpot> wait2 = pool4.acquire(1200);
        pool4.shutdown();
        check("关闭时唤醒等待者", wait2.isDone() && wait2.join() == null);

        SpotPool timeoutPool = new SpotPool(spec, host);
        CompletableFuture<PoolSpot> timeoutWait = timeoutPool.acquire(80);
        Thread.sleep(300);
        check("等待超时自动完成且返回 null", timeoutWait.isDone() && timeoutWait.join() == null);

        RegionSpec small = RegionSpec.builder("small", "world")
                .shape(RegionSpec.Shape.CIRCLE).center(0, 0).radius(100, 1000)
                .pool(4, 2, 2).build();
        SpotPool pool5 = new SpotPool(small, host);
        for (int i = 0; i < 30; i++) pool5.offer(spot(System.currentTimeMillis()));
        check("容量上限生效", pool5.queued() == 12);

        SpotPool tickPool = new SpotPool(small, host);
        tickPool.tick(90);
        check("补货受 max-in-flight 限制（首批 2）", tickPool.inFlight() == 2);
        tickPool.tick(90);
        check("在途已满时 tick 不再提交", tickPool.inFlight() == 2);
        tickPool.finishAttempt();
        tickPool.finishAttempt();
        tickPool.tick(90);
        check("释放后可继续补货", tickPool.inFlight() == 2);

        SpotPool capPool = new SpotPool(small, host);
        check("beginAttempt 首次成功", capPool.beginAttempt());
        check("beginAttempt 第二次成功", capPool.beginAttempt());
        check("达到 max-in-flight 后 beginAttempt 拒绝", !capPool.beginAttempt());
        capPool.finishAttempt();
        check("释放一个后 beginAttempt 再次成功", capPool.beginAttempt());

        SpotPool rejectPool = new SpotPool(small, host);
        for (int i = 0; i < 40; i++) rejectPool.offer(spot(System.currentTimeMillis()));
        check("超出队列上限被丢弃并计数", rejectPool.statLine().contains("队列丢弃=28"));
        check("队列统计带目标/上限", rejectPool.statLine().contains("目标 4")
                && rejectPool.statLine().contains("上限 12"));
        check("队列满时 offer 明确返回 false", !rejectPool.offer(spot(System.currentTimeMillis())));

        SpotPool closedPool = new SpotPool(small, host);
        closedPool.shutdown();
        check("关闭后 offer 明确返回 false", !closedPool.offer(spot(System.currentTimeMillis())));

        SpotPool spacingPool = new SpotPool(small, host);
        spacingPool.offer(new PoolSpot("world", 10.5, 64, 10.5, 0f, 0f,
                System.currentTimeMillis()));
        spacingPool.offer(new PoolSpot("world", 500.5, 64, 500.5, 0f, 0f,
                System.currentTimeMillis()));
        spacingPool.removeNear(0.5, 0.5, 48);
        check("交付后清掉过近库存点", spacingPool.queued() == 1);
        check("间距清理计入统计", spacingPool.statLine().contains("间距失败=1"));

        // 1ms 超时也不能把等待者永久留在队列里。
        SpotPool racePool = new SpotPool(small, host);
        CompletableFuture<PoolSpot> race = racePool.acquire(1);
        Thread.sleep(50);
        racePool.offer(spot(System.currentTimeMillis()));
        check("毫秒级超时后等待者已移除", race.isDone() && racePool.queued() == 1);

        System.out.println("通过 " + passed + " 项，失败 " + failed + " 项");
        if (failed > 0) System.exit(1);
    }

    private static PoolSpot spot(long bornAt) {
        return new PoolSpot("world", 0.5, 64, 0.5, 0f, 0f, bornAt);
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("[通过] " + name);
        } else {
            failed++;
            System.out.println("[失败] " + name);
        }
    }

    private static final class FakeHost implements PoolHost {
        final List<Runnable> timeouts = new ArrayList<>();

        @Override
        public void generate(SpotPool pool) {
        }

        @Override
        public long spotTtlMillis() {
            return 90_000L;
        }
    }
}
