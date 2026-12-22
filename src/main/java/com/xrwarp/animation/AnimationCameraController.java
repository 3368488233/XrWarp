package com.xrwarp.animation;

import com.xrwarp.animation.camera.CameraRig;
import com.xrwarp.animation.camera.CameraRigs;
import com.xrwarp.animation.camera.HudMask;
import com.xrwarp.config.XrConfig.RtpAnimationSettings;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 动画相机生命周期块：包相机/实体相机/玩家视角的创建、逐 tick 移动、顶点放置与清理，
 * 以及镜头音效、粒子、HUD 遮罩和首帧视角计算。
 *
 * <p>所有玩家传送、旁观目标切换都通过会话的内部标记方法完成，避免被本插件自己的
 * 监听器当成外部传送而误杀动画；清理路径尽量吞掉异常，确保任一相机组件失败都不会
 * 阻断后续组件移除和玩家状态恢复。</p>
 */
final class AnimationCameraController {

    private static final int PARTICLE_COUNT = 3;

    private final Plugin plugin;
    private final Logger logger;
    private final AnimationStateRecovery recovery;

    AnimationCameraController(Plugin plugin, Logger logger, AnimationStateRecovery recovery) {
        this.plugin = plugin;
        this.logger = logger;
        this.recovery = recovery;
    }

    /** 尝试启动 PacketEvents 客户端假相机；失败时记录日志并退回玩家视角。 */
    void startPacketCamera(AnimationSession animation) {
        Player player = animation.player;
        CameraRig rig = CameraRigs.create(player, plugin, logger);
        Location eye = new Location(animation.anchor.getWorld(), animation.anchor.getX(),
                animation.anchor.getY() + animation.eyeHeight, animation.anchor.getZ(),
                viewYaw(animation), startPitch(animation));
        if (rig != null && rig.start(eye, eye.getYaw(), eye.getPitch())) {
            animation.packetMode = true;
            animation.packetCamera = rig;
        } else {
            if (rig != null) rig.stop();
            // 包相机初始化/发包失败：保持当前飞行状态，退回玩家本体视角。
            logger.fine("PacketEvents 包相机启动失败，回退玩家视角：" + player.getName());
        }
    }

    /**
     * 尝试切换到真实盔甲架旁观相机。显式 ENTITY 模式失败返回 false；
     * AUTO 模式失败时退回玩家视角并返回 true，让动画继续。
     */
    boolean startEntityCamera(AnimationSession animation) {
        Player player = animation.player;
        ArmorStand camera = spawnCamera(animation);
        if (camera != null) {
            animation.camera = camera;
            try {
                animation.setSpectatorTargetInternal(camera);
                animation.entityMode = true;
                return true;
            } catch (Throwable t) {
                animation.entityMode = false;
                removeCamera(animation);
                if (animation.settings.cameraMode() == RtpAnimationSettings.CameraMode.ENTITY) {
                    return false;
                }
                fallbackToPlayerView(animation);
                return true;
            }
        }
        if (animation.settings.cameraMode() == RtpAnimationSettings.CameraMode.ENTITY) {
            return false;
        }
        fallbackToPlayerView(animation);
        return true;
    }

    /** 相机失败后回到玩家视角：恢复游戏模式并开启飞行。 */
    private void fallbackToPlayerView(AnimationSession animation) {
        Player player = animation.player;
        animation.setGameModeInternal(animation.originalGameMode);
        player.setAllowFlight(true);
        try {
            player.setFlying(true);
        } catch (Throwable suppressedError) {
            com.xrwarp.util.CatchLog.suppressed("AnimationCameraController", "可选兼容或清理路径", suppressedError);
            // 保持原有兜底。
        }
    }

    /** 玩家视角动画没有旁观者相机，装 PacketEvents 时伪发客户端旁观模式遮住手和 HUD。 */
    void attachHudMaskIfNeeded(AnimationSession animation) {
        if (animation.packetMode || animation.entityMode) return;
        HudMask hudMask = CameraRigs.createHudMask(animation.player, plugin, logger);
        if (hudMask != null) animation.hudMask = hudMask;
    }

    private ArmorStand spawnCamera(AnimationSession animation) {
        try {
            Location location = cameraLocation(animation, animation.anchor.getWorld(),
                    animation.anchor.getX(), animation.anchor.getY(), animation.anchor.getZ(),
                    viewYaw(animation), startPitch(animation), 0.0);
            ArmorStand stand = animation.anchor.getWorld().spawn(location, ArmorStand.class, entity -> {
                entity.setMarker(false);
                entity.setVisible(false);
                entity.setBasePlate(false);
                entity.setArms(false);
                entity.setSmall(true);
                entity.setGravity(false);
                entity.setInvulnerable(true);
                entity.setSilent(true);
                entity.setPersistent(false);
                entity.setCollidable(false);
                entity.setCanTick(false);
            });
            return stand != null && stand.isValid() ? stand : null;
        } catch (Throwable t) {
            logger.log(Level.FINE, "RTP 相机实体生成失败，改用玩家视角", t);
            return null;
        }
    }

    /**
     * 移动当前镜头。实体模式只动相机，玩家本体留在原地；
     * 玩家模式才移动玩家本人。所有玩家传送都标记 internal，避免被自己的外部传送监听误杀。
     */
    void moveAt(AnimationSession animation, World world, double x, double feetY, double z) {
        final float yaw;
        final float pitch;
        if (animation.settings.lockView()) {
            yaw = animation.fixedYaw;
            pitch = animation.fixedPitch;
        } else {
            Location eye = animation.player.getLocation();
            yaw = eye.getYaw();
            pitch = eye.getPitch();
        }
        moveAt(animation, world, x, feetY, z, yaw, pitch);
    }

    /** 指定朝向的移动重载；顶点直切落点后用它保持俯视并进入垂直下降。 */
    void moveAt(AnimationSession animation, World world, double x, double feetY, double z,
                float yaw, float pitch) {
        if (animation.packetMode && animation.packetCamera != null) {
            // 包相机只移动客户端假实体，玩家本体留在原地/目的地，不走服务端实体追踪。
            Location eye = new Location(world, x, feetY + animation.eyeHeight, z, yaw, pitch);
            if (!animation.packetCamera.move(eye, yaw, pitch)) {
                throw new IllegalStateException("包相机移动失败");
            }
            if (animation.settings.lockView()) {
                animation.player.setRotation(yaw, pitch);
            }
            if (animation.settings.particles()) {
                spawnParticle(animation, eye);
            }
            return;
        }
        if (animation.entityMode && animation.camera != null) {
            Location camera = cameraLocation(animation, world, x, feetY, z,
                    yaw, pitch, animation.eyeHeight);
            if (!animation.camera.teleport(camera)) {
                throw new IllegalStateException("相机实体传送失败");
            }
            // 旁观玩家跟相机同步位移，避免实体超出客户端追踪范围导致画面冻结。
            if (!animation.teleportPlayerInternal(camera)) {
                throw new IllegalStateException("旁观玩家跟随相机失败");
            }
            animation.camera.setRotation(camera.getYaw(), camera.getPitch());
            if (animation.settings.lockView()) {
                animation.player.setRotation(camera.getYaw(), camera.getPitch());
            }
            if (animation.settings.particles()) {
                spawnParticle(animation, camera);
            }
            return;
        }
        Location target = new Location(world, x, feetY, z, yaw, pitch);
        if (!animation.teleportPlayerInternal(target)) {
            throw new IllegalStateException("玩家动画传送失败");
        }
        if (animation.settings.lockView()) {
            animation.player.setRotation(target.getYaw(), target.getPitch());
        }
        if (animation.settings.particles()) {
            spawnParticle(animation, target);
        }
    }

    /**
     * 把当前镜头（包相机/实体相机/玩家本体）放到落点正上方顶点，朝向由调用方指定。
     * 三个相机模式共用同一套放置与旁观目标校验逻辑。
     */
    void positionAtApex(AnimationSession animation, float yaw, float pitch) {
        Location destination = animation.destination;
        if (animation.packetMode && animation.packetCamera != null) {
            // 包相机没有服务端实体追踪距离限制：升空阶段玩家本体留在起点，
            // 顶点这里把本体停放到目的地（由本体位置推动服务端区块流送），
            // 再把客户端相机放到落点高空，下降阶段只动相机；落点地形由预加载、
            // 客户端缓存预热与顶点就绪门保证。
            if (!animation.packetBodyParked) {
                Location ground = new Location(destination.getWorld(), destination.getX(),
                        destination.getY(), destination.getZ(), yaw, pitch);
                if (!animation.teleportPlayerInternal(ground)) {
                    throw new IllegalStateException("包相机模式玩家到达目的地失败");
                }
                animation.packetBodyParked = true;
            }
            Location apexEye = new Location(destination.getWorld(), destination.getX(),
                    destination.getY() + animation.totalHeight + animation.eyeHeight,
                    destination.getZ(), yaw, pitch);
            if (!animation.packetCamera.move(apexEye, yaw, pitch)) {
                throw new IllegalStateException("包相机到达落点正上方失败");
            }
        } else if (animation.entityMode && animation.camera != null) {
            // 相机实体和旁观玩家保持在同一位置附近：Paper 实体追踪范围有限，
            // 玩家留在地面而相机在几十格高空时会收不到后续移动包。
            Location apex = cameraLocation(animation, destination.getWorld(),
                    destination.getX(), destination.getY() + animation.totalHeight,
                    destination.getZ(), yaw, pitch, animation.eyeHeight);
            if (!animation.camera.teleport(apex)) {
                throw new IllegalStateException("相机到达落点正上方失败");
            }
            if (!animation.teleportPlayerInternal(apex)) {
                throw new IllegalStateException("玩家到达落点正上方失败");
            }
            try {
                animation.setSpectatorTargetInternal(animation.camera);
                if (animation.player.getGameMode() != GameMode.SPECTATOR
                        || animation.player.getSpectatorTarget() == null
                        || !animation.player.getSpectatorTarget().equals(animation.camera)) {
                    throw new IllegalStateException("旁观相机目标未生效");
                }
                animation.player.setNoPhysics(true);
                animation.player.setGravity(false);
            } catch (Throwable t) {
                // 传送后客户端可能清掉 spectator target：退回玩家视角继续下降，
                // 先恢复原游戏模式/飞行状态，避免玩家带着旁观者 HUD 落地。
                animation.entityMode = false;
                removeCamera(animation);
                recovery.restorePlayerModeAfterCameraFailure(animation);
                Location playerApex = new Location(destination.getWorld(), destination.getX(),
                        destination.getY() + animation.totalHeight, destination.getZ(),
                        yaw, pitch);
                if (!animation.teleportPlayerInternal(playerApex)) {
                    throw new IllegalStateException("相机旁观失败且玩家无法到达落点正上方");
                }
            }
        } else {
            Location apex = new Location(destination.getWorld(), destination.getX(),
                    destination.getY() + animation.totalHeight, destination.getZ(), yaw, pitch);
            if (!animation.teleportPlayerInternal(apex)) {
                throw new IllegalStateException("玩家到达落点正上方失败");
            }
        }
    }

    void cleanupCamera(AnimationSession animation) {
        HudMask hudMask = animation.hudMask;
        animation.hudMask = null;
        if (hudMask != null) {
            try {
                hudMask.stop();
            } catch (Throwable suppressedError) {
                com.xrwarp.util.CatchLog.suppressed("AnimationCameraController", "可选兼容或清理路径", suppressedError);
                // 客户端游戏模式随连接重建，清理失败不影响服务端状态。
            }
        }
        CameraRig packet = animation.packetCamera;
        animation.packetCamera = null;
        animation.packetMode = false;
        if (packet != null) {
            try {
                packet.stop();
            } catch (Throwable suppressedError) {
                com.xrwarp.util.CatchLog.suppressed("AnimationCameraController", "可选兼容或清理路径", suppressedError);
                // 客户端实体只活到本次连接，清理失败不影响服务端玩家状态。
            }
        }
        if (animation.player.isOnline()) {
            try {
                Entity target = animation.player.getSpectatorTarget();
                if (target != null && animation.camera != null && target.equals(animation.camera)) {
                    animation.player.setSpectatorTarget(null);
                }
            } catch (Throwable suppressedError) {
                com.xrwarp.util.CatchLog.suppressed("AnimationCameraController", "可选兼容或清理路径", suppressedError);
                // 玩家已离线或客户端状态失效，继续移除实体即可。
            }
        }
        removeCamera(animation);
    }

    void removeCamera(AnimationSession animation) {
        ArmorStand camera = animation.camera;
        animation.camera = null;
        if (camera == null) return;
        try {
            if (!camera.isDead()) camera.remove();
        } catch (Throwable suppressedError) {
            com.xrwarp.util.CatchLog.suppressed("AnimationCameraController", "可选兼容或清理路径", suppressedError);
            // 世界已卸载/实体已被其他插件清理，不再重复报错。
        }
    }

    void playSound(AnimationSession animation, boolean start) {
        try {
            Location location = animation.player.getLocation();
            animation.player.playSound(location, Sound.ENTITY_ENDERMAN_TELEPORT,
                    start ? 0.45f : 0.6f, start ? 0.8f : 1.2f);
        } catch (Throwable suppressedError) {
            com.xrwarp.util.CatchLog.suppressed("AnimationCameraController", "可选兼容或清理路径", suppressedError);
            // 音效失败不影响动画。
        }
    }

    private void spawnParticle(AnimationSession animation, Location location) {
        try {
            World world = location.getWorld();
            if (world != null) {
                world.spawnParticle(Particle.PORTAL, location, PARTICLE_COUNT,
                        0.15, 0.15, 0.15, 0.01);
            }
        } catch (Throwable suppressedError) {
            com.xrwarp.util.CatchLog.suppressed("AnimationCameraController", "可选兼容或清理路径", suppressedError);
            // 粒子在低版本/客户端关闭粒子时可能失败，不影响传送。
        }
    }

    /**
     * 相机实体是隐形盔甲架，旁观视角取实体眼睛位置；实体脚底要减去它自己的眼高，
     * 才能让镜头正好落在玩家眼睛高度。不同版本 marker 盔甲架眼高可能不同，运行时读取。
     */
    private Location cameraLocation(AnimationSession animation, World world, double x, double feetY,
                                    double z, float yaw, float pitch, double desiredEyeOffset) {
        double entityEye = animation.camera == null ? 0.0 : animation.camera.getEyeHeight();
        double y = feetY + desiredEyeOffset - entityEye;
        return new Location(world, x, y, z, yaw, pitch);
    }

    float viewYaw(AnimationSession animation) {
        if (animation.settings.lockView()) return animation.fixedYaw;
        return animation.player.getLocation().getYaw();
    }

    float viewPitch(AnimationSession animation) {
        if (animation.settings.lockView()) return animation.fixedPitch;
        return animation.player.getLocation().getPitch();
    }

    /** 动画首帧镜头俯仰：启用起飞下压时从玩家真实俯仰角开始，避免开镜瞬间先跳一下。 */
    float startPitch(AnimationSession animation) {
        if (animation.takeoffLookActive) return animation.takeoffStartPitch;
        return viewPitch(animation);
    }
}
