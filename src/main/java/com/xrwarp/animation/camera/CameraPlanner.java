package com.xrwarp.animation.camera;

import com.xrwarp.config.XrConfig.RtpAnimationSettings.CameraMode;

/**
 * 选择一次动画使用哪种相机。纯函数，不碰 Bukkit，方便单测。
 *
 * <p>优先级（AUTO）：PacketEvents 包相机 &gt; 服务端真实相机 &gt; 玩家视角。
 * 同世界完整动画在包相机可用且目标区块已加载时优先使用包相机，不限距离；
 * 万格传送由玩家本体提前预停放目的地推动区块流送。跨世界到达动画仍用
 * 玩家视角，因为客户端切换世界后不能继续引用旧世界的假实体。</p>
 */
public final class CameraPlanner {

    /** 真实实体相机的最大距离；超过后客户端实体追踪不稳定。 */
    public static final double ENTITY_MAX_DISTANCE = 512.0;
    /**
     * AUTO 模式包相机的最大距离。包相机不依赖服务端实体追踪；万格 RTP 由
     * 起飞前把玩家本体预停放目的地来推动区块流送，相机本身用插值包连续移动，
     * 因此不再受实体追踪距离限制。
     */
    public static final double PACKET_MAX_DISTANCE = Double.MAX_VALUE;

    private CameraPlanner() {
    }

    public enum Choice {
        /** PacketEvents 客户端假实体。 */
        PACKET,
        /** 服务端真实盔甲架 + 旁观。 */
        ENTITY,
        /** 玩家本体视角。 */
        PLAYER,
        /** 显式要求真实相机，但目标区块未加载，调用方应放弃动画。 */
        UNAVAILABLE
    }

    public static Choice choose(CameraMode mode, boolean packetAvailable, boolean sameWorld,
                                boolean arrivalOnly, boolean destinationLoaded, double distance) {
        CameraMode requested = mode == null ? CameraMode.AUTO : mode;
        if (!sameWorld || arrivalOnly || requested == CameraMode.PLAYER) {
            return Choice.PLAYER;
        }
        if (requested == CameraMode.PACKET) {
            // 显式 PACKET 但 PE 不在/区块未就绪时退回玩家视角，保证软依赖装不装都能用。
            return packetAvailable && destinationLoaded ? Choice.PACKET : Choice.PLAYER;
        }
        if (requested == CameraMode.ENTITY) {
            if (!destinationLoaded) return Choice.UNAVAILABLE;
            return distance <= ENTITY_MAX_DISTANCE ? Choice.ENTITY : Choice.PLAYER;
        }
        if (packetAvailable && destinationLoaded && distance <= PACKET_MAX_DISTANCE) {
            return Choice.PACKET;
        }
        if (destinationLoaded && distance <= ENTITY_MAX_DISTANCE) {
            return Choice.ENTITY;
        }
        return Choice.PLAYER;
    }
}