package com.xrwarp.scheduler;

import org.bukkit.World;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Folia 临时区块票据租约：只在 hold 成功时释放一次，重复 close 不得重复归还。 */
class ChunkTicketLeaseTest {

    @Test
    void releaseOnceAndNoopWhenNotHeld() {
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
