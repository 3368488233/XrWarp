package com.xrwarp.animation;

import org.bukkit.Location;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerTeleportEvent;

/** 动画期间位移/视角锁定纯逻辑；与事件监听器分离，便于独立单测。 */
final class AnimationMovementLock {

    private AnimationMovementLock() {
    }

    static void enforce(AnimationSession animation, PlayerMoveEvent event) {
        if (animation == null || animation.finished || event instanceof PlayerTeleportEvent) return;
        // 预加载阶段也锁住位移，避免玩家走动后动画仍从旧 anchor 起飞。
        if (!animation.started && !animation.preparing) return;
        boolean lockMove = animation.settings.lockMovement();
        boolean lockView = animation.settings.lockView();
        // 两个开关互相独立：只锁视角时也必须生效，不能因为没锁位移就整段跳过。
        if (!lockMove && !lockView) return;
        Location from = event.getFrom();
        Location to = event.getTo();
        if (to == null) return;
        boolean moved = from.getX() != to.getX() || from.getY() != to.getY()
                || from.getZ() != to.getZ();
        boolean turned = from.getYaw() != to.getYaw() || from.getPitch() != to.getPitch();
        if (!moved && !turned) return;
        Location locked = from.clone();
        if (!lockMove) {
            // 允许走动：保留目标坐标，只回正视角。
            locked.setX(to.getX());
            locked.setY(to.getY());
            locked.setZ(to.getZ());
        }
        locked.setYaw(lockView ? from.getYaw() : to.getYaw());
        locked.setPitch(lockView ? from.getPitch() : to.getPitch());
        event.setTo(locked);
        // 锁位移 + 锁视角时可以取消，彻底挡掉任何移动包。
        // 但 lock-view=false 时不能取消：取消事件会把客户端刚发的 yaw/pitch 一起丢掉，
        // 配置上写着“可以自己转头”却完全转不了。此时只把坐标钉回原地，视角放行。
        if (lockMove && lockView) event.setCancelled(true);
    }
}
