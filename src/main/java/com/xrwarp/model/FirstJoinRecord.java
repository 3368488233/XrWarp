package com.xrwarp.model;

import java.util.UUID;

/**
 * 首次进服的持久状态。PENDING 表示“落点已选定并即将/已经写入出生位置”，
 * DONE 表示“玩家已经真正进服，首次落点流程完成”。
 *
 * <p>PENDING 先落盘再改写出生位置，保证服务器在登录中途崩溃后下一次登录复用同一个点，
 * 不会因为重复随机把玩家丢到另一个地方。</p>
 */
public record FirstJoinRecord(UUID uuid, String world,
                              double x, double y, double z,
                              float yaw, float pitch,
                              State state, long updatedAt) {

    public enum State {
        PENDING,
        DONE
    }

    public boolean valid() {
        return uuid != null
                && world != null && !world.isBlank() && world.length() <= 128
                && world.indexOf('\t') < 0 && world.indexOf('\n') < 0 && world.indexOf('\r') < 0
                && Double.isFinite(x) && Double.isFinite(y) && Double.isFinite(z)
                && Float.isFinite(yaw) && Float.isFinite(pitch)
                && state != null
                && yaw >= -360.0f && yaw <= 360.0f
                && pitch >= -90.0f && pitch <= 90.0f;
    }

    public FirstJoinPlan toPlan() {
        return new FirstJoinPlan(uuid, world, x, y, z, yaw, pitch, updatedAt);
    }
}
