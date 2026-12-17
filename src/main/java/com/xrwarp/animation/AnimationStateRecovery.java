package com.xrwarp.animation;

import com.xrwarp.util.SelfTeleportGuard;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.util.Vector;

import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 动画恢复块。
 *
 * <p>集中处理中断恢复记录 begin/end、玩家原始状态还原、落点补传，以及旁观相机启动
 * 失败时“只切回游戏模式但保留悬停物理”的局部恢复。所有路径都遵循同一原则：
 * 只有确实恢复成功才删除持久化中断记录，避免玩家卡在旁观者/无物理状态。</p>
 */
final class AnimationStateRecovery {

    private final AnimationRecovery recovery;
    private final Logger logger;

    AnimationStateRecovery(AnimationRecovery recovery, Logger logger) {
        this.recovery = recovery;
        this.logger = logger;
    }

    /** 写入中断恢复记录（兼容同步调用）；无恢复存储时直接放行。 */
    boolean begin(AnimationSession animation) {
        if (recovery == null) return true;
        if (!recovery.begin(animation.player, animation.originalGameMode, animation.anchor)) {
            return false;
        }
        animation.recoveryBegun = true;
        return true;
    }

    /**
     * 异步落盘中断恢复记录：返回 true 表示已接受异步写任务，落盘结果通过 onDone 回调。
     * 只有 onDone(true) 后调用方才允许修改玩家状态并进入动画。
     */
    boolean beginAsync(AnimationSession animation, Consumer<Boolean> onDone) {
        if (recovery == null) {
            onDone.accept(true);
            return true;
        }
        return recovery.beginAsync(animation.player, animation.originalGameMode, animation.anchor, persisted -> {
            if (persisted) animation.recoveryBegun = true;
            onDone.accept(persisted);
        });
    }

    /**
     * 启动失败后的恢复记录收尾：尚未改动玩家状态时只删记录，改动过则恢复成功才删。
     */
    void endAfterStartFailure(AnimationSession animation) {
        if (!animation.recoveryBegun || recovery == null) return;
        if (!animation.stateDirty) {
            // 尚未改动玩家状态（例如相机不可用、落点净空复核失败）：只删恢复记录。
            recovery.end(animation.player.getUniqueId());
            return;
        }
        // 只有确实恢复成功才删恢复记录；玩家已离线/恢复抛异常时保留，留给下次登录兜底。
        if (restore(animation)) {
            recovery.end(animation.player.getUniqueId());
        }
    }

    /** 正常/中止结算的统一恢复收口：恢复成功才结束恢复记录。 */
    void restoreAndEnd(AnimationSession animation) {
        if (restore(animation) && recovery != null) {
            recovery.end(animation.player.getUniqueId());
        }
    }

    /**
     * 恢复玩家动画前的完整状态。玩家离线或恢复后游戏模式仍不正确时返回 false，
     * 调用方保留中断恢复记录。
     */
    boolean restore(AnimationSession animation) {
        Player player = animation.player;
        if (!player.isOnline()) return false;
        try {
            // 先恢复游戏模式，再恢复飞行权限：从旁观者切回生存时，部分服务端会重置飞行状态。
            animation.setGameModeInternal(animation.originalGameMode);
            player.setAllowFlight(animation.originalAllowFlight);
            try {
                if (animation.originalAllowFlight) {
                    player.setFlying(animation.originalFlying);
                } else {
                    // 动画期间玩家视角兜底会临时开启飞行；恢复时不能只收回 mayfly 权限，
                    // 还要显式落地，避免部分服务端/第三方插件保留 flying 标志导致悬空。
                    player.setFlying(false);
                }
            } catch (RuntimeException | LinkageError suppressedError) { com.xrwarp.util.CatchLog.suppressed("AnimationStateRecovery", "可选兼容或清理路径", suppressedError);// 部分状态下 setFlying 会抛异常；仍继续恢复速度和无敌。
            }
            player.setWalkSpeed(animation.originalWalkSpeed);
            player.setFlySpeed(animation.originalFlySpeed);
            player.setInvulnerable(animation.originalInvulnerable);
            player.setNoPhysics(animation.originalNoPhysics);
            player.setGravity(animation.originalGravity);
            player.setRotation(animation.originalYaw, animation.originalPitch);
            player.setFallDistance(0.0f);
            player.setVelocity(new Vector(0, 0, 0));
            // 第三方插件可能取消游戏模式切换事件；这种“恢复调用成功但状态没回去”的情况
            // 必须当成失败，保留中断记录，否则玩家会以旁观者状态继续游戏且下次登录不再修复。
            return player.getGameMode() == animation.originalGameMode;
        } catch (Throwable t) {
            logger.log(Level.WARNING, "恢复 RTP 动画玩家状态失败：" + player.getName(), t);
            return false;
        }
    }

    /** 成功结算时确认玩家最终落在目标点，必要时补一次自身传送。 */
    boolean ensureAtDestination(AnimationSession animation) {
        if (!animation.player.isOnline()) return false;
        Location current = animation.player.getLocation();
        Location target = animation.destination;
        if (current.getWorld() != null && current.getWorld().equals(target.getWorld())
                && current.distanceSquared(target) <= 0.01) {
            return true;
        }
        // 此时 active 已经移除，第三方传送拦截器会把这次“动画收尾传送”当成普通 PLUGIN
        // 传送；如果服务器打开了 integrations.other，就会在 RTP 结算里再启动一段动画。
        // 标记为自身传送，让拦截器在事件阶段直接放行。
        SelfTeleportGuard.mark(animation.player, target);
        try {
            return animation.teleportPlayerInternal(target);
        } finally {
            // Player#teleport 的传送事件是同步派发的，事件处理完立刻清掉标记，
            // 避免 10 秒 TTL 内误伤玩家紧接着发起的下一次 CMI/MV 传送。
            SelfTeleportGuard.clear(animation.player.getUniqueId());
        }
    }

    /**
     * 旁观相机目标设置失败后的局部恢复：把游戏模式切回原模式，但**必须继续保留**
     * 动画用的飞行、关闭物理、关闭重力。玩家视角下降还要从目的地上空悬停，
     * 如果在这里恢复 originalAllowFlight/originalNoPhysics，生存玩家会在顶点直接坠落，
     * 等到下一 tick 才被下降传送拉回高空，画面会明显闪跳。
     * 完整恢复仍由 settle/restore 在动画结束时统一做。
     */
    void restorePlayerModeAfterCameraFailure(AnimationSession animation) {
        Player player = animation.player;
        if (!player.isOnline()) return;
        try {
            animation.setGameModeInternal(animation.originalGameMode);
            player.setAllowFlight(true);
            try {
                player.setFlying(true);
            } catch (RuntimeException | LinkageError suppressedError) { com.xrwarp.util.CatchLog.suppressed("AnimationStateRecovery", "可选兼容或清理路径", suppressedError);// 个别服务端状态不允许 setFlying；后面仍会关闭物理并保持悬停。
            }
            player.setNoPhysics(true);
            player.setGravity(false);
            player.setFallDistance(0.0f);
            player.setVelocity(new Vector(0, 0, 0));
        } catch (Throwable t) {
            logger.log(Level.FINE, "相机旁观失败后的局部状态恢复失败", t);
        }
    }
}
