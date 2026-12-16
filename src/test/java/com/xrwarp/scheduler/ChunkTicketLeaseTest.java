package com.xrwarp.scheduler;

import com.xrwarp.testutil.BukkitBootstrap;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Folia 临时区块票据租约：只在 hold 成功时释放一次，重复 close 不得重复归还。 */
class ChunkTicketLeaseTest {

    @Test
    void releaseOnceAndNoopWhenNotHeld() {
        // JDK 17 的 Paper 1.20.4 API 中动态代理 World 会触发 Registry 静态初始化，必须先装引导桩，
        // 否则测试执行顺序会让该初始化在 Bukkit.server 为空时失败并污染后续所有代理用例。
        BukkitBootstrap.install();
        AtomicInteger holds = new AtomicInteger();
        AtomicInteger releases = new AtomicInteger();
        SchedulerAdapter scheduler = (SchedulerAdapter) Proxy.newProxyInstance(
                SchedulerAdapter.class.getClassLoader(), new Class<?>[]{SchedulerAdapter.class},
                (proxy, method, args) -> {
                    if ("holdChunkTicket".equals(method.getName())) {
                        holds.incrementAndGet();
                        return true;
                    }
                    if ("releaseChunkTicket".equals(method.getName())) {
                        releases.incrementAndGet();
                        return null;
                    }
                    return defaultValue(method.getReturnType());
                });
        World world = (World) Proxy.newProxyInstance(
                World.class.getClassLoader(), new Class<?>[]{World.class},
                (proxy, method, args) -> defaultValue(method.getReturnType()));

        ChunkTicketLease lease = ChunkTicketLease.acquire(scheduler, world, 3, -4);
        lease.close();
        lease.close();
        assertEquals(1, holds.get());
        assertEquals(1, releases.get());

        SchedulerAdapter refusing = (SchedulerAdapter) Proxy.newProxyInstance(
                SchedulerAdapter.class.getClassLoader(), new Class<?>[]{SchedulerAdapter.class},
                (proxy, method, args) -> "holdChunkTicket".equals(method.getName()) ? false
                        : defaultValue(method.getReturnType()));
        ChunkTicketLease none = ChunkTicketLease.acquire(refusing, world, 1, 2);
        none.close();
        ChunkTicketLease.acquire(null, null, 0, 0).close();
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == double.class) return 0.0;
        if (type == float.class) return 0f;
        if (type == short.class) return (short) 0;
        if (type == byte.class) return (byte) 0;
        if (type == char.class) return '\0';
        if (type == void.class) return null;
        return null;
    }
}
