package com.xrwarp.model;

import java.util.UUID;

/**
 * 首次进服的预落点计划：登录阶段从 join 预检点池取点并完成领地/WorldGuard 校验，
 * 玩家真正落地前由出生事件直接改写初始位置，不先落在默认世界再传送。
 *
 * <p>计划只在内存中短暂存在；玩家断开、过期或落点被其他插件覆盖时丢弃。</p>
 */
public record FirstJoinPlan(UUID uuid, String world,
                            double x, double y, double z,
                            float yaw, float pitch,
                            long createdAt) {

    /** 登录阶段最多保留五分钟，避免跨登录复用旧坐标。 */
    public boolean fresh(long now, long ttlMillis) {
        return createdAt > 0 && now - createdAt <= Math.max(1L, ttlMillis);
    }

    /** 实际落点是否仍在计划点四格内，用于识别 CMI 等插件是否改写了出生位置。 */
    public boolean matches(String worldName, double px, double py, double pz) {
        if (world == null || worldName == null || !world.equalsIgnoreCase(worldName)) return false;
        double dx = x - px;
        double dy = y - py;
        double dz = z - pz;
        return dx * dx + dy * dy + dz * dz <= 16.0;
    }
}
