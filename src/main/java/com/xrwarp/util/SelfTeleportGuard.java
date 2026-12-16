package com.xrwarp.util;

import org.bukkit.Location;
import org.bukkit.entity.Player;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * “这次传送是本插件自己发起的”标记。
 *
 * <p>为什么需要它：{@code teleportAsync} 的传送事件是在后续任务里派发的，
 * 那时调用栈已经退出，光靠栈扫描认不出自己；如果直接按“PLUGIN 原因 = 其他插件”
 * 归因，插件自己的落地传送会被再次拦截，形成无限递归。</p>
 *
 * <p>标记只按玩家 + 目标水平坐标匹配，10 秒自动过期；命中一次即消费，
 * 不会长期影响后续传送。</p>
 */
public final class SelfTeleportGuard {

    /** 标记存活时间：足够覆盖一次异步传送排队，又不会残留太久。 */
    private static final long TTL_NANOS = 10_000_000_000L;
    /** 水平误差容忍：安全落点可能把目标挪到方块中心或附近平台。 */
    private static final double TOLERANCE = 4.0;

    /** 超过阈值时顺手清掉过期标记，避免玩家频繁传送后立刻退出留下长期残留。 */
    private static final int CLEANUP_THRESHOLD = 512;

    private static final Map<UUID, Mark> MARKS = new ConcurrentHashMap<>();

    private SelfTeleportGuard() {
    }

    /** 在发起 teleportAsync 之前调用。 */
    public static void mark(Player player, Location target) {
        if (player == null || target == null || target.getWorld() == null) return;
        long now = System.nanoTime();
        if (MARKS.size() >= CLEANUP_THRESHOLD) {
            MARKS.entrySet().removeIf(entry -> entry.getValue().expiresAtNanos < now);
        }
        MARKS.put(player.getUniqueId(), new Mark(target.getWorld().getUID(),
                target.getX(), target.getZ(), now + TTL_NANOS));
    }

    /**
     * 事件到达时调用：命中则说明这是本插件自己的传送，调用方应直接放行。
     * 过期的标记顺便清理。
     */
    public static boolean consume(Player player, Location target) {
        if (player == null || target == null) return false;
        UUID uuid = player.getUniqueId();
        Mark mark = MARKS.get(uuid);
        if (mark == null) return false;
        long now = System.nanoTime();
        if (mark.expiresAtNanos < now) {
            MARKS.remove(uuid, mark);
            return false;
        }
        if (!matches(mark, target)) return false;
        MARKS.remove(uuid, mark);
        return true;
    }

    public static void clear(UUID uuid) {
        if (uuid != null) MARKS.remove(uuid);
    }

    private static boolean matches(Mark mark, Location target) {
        if (target.getWorld() == null || !mark.world.equals(target.getWorld().getUID())) return false;
        double dx = mark.x - target.getX();
        double dz = mark.z - target.getZ();
        return Math.abs(dx) <= TOLERANCE && Math.abs(dz) <= TOLERANCE;
    }

    private record Mark(UUID world, double x, double z, long expiresAtNanos) {
    }
}