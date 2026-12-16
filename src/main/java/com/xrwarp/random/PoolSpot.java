package com.xrwarp.random;

/**
 * 预检完成的落点。只存基本类型，不持有 World / Location，避免长生命周期引用。
 *
 * <p>点池只保存“已经通过领地/WorldGuard 检查”的点；任何 claim 内的候选点在生成阶段
 * 就会被丢弃，不存在“留给领地主人”的分支。</p>
 *
 * @param world  世界名
 * @param x      落点 X（方块中心 +0.5）
 * @param y      落点 Y（地面 +1）
 * @param z      落点 Z（方块中心 +0.5）
 * @param yaw    朝向
 * @param pitch  俯仰
 * @param bornAt 生成时间戳，用于判断是否过期
 */
public record PoolSpot(String world, double x, double y, double z, float yaw, float pitch,
                       long bornAt) {

    /** 落点是否还能用：默认 90 秒内有效，超时重新预检。 */
    public boolean fresh(long ttlMillis) {
        return System.currentTimeMillis() - bornAt <= ttlMillis;
    }
}
