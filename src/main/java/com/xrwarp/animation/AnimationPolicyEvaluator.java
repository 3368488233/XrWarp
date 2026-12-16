package com.xrwarp.animation;

import com.xrwarp.config.XrConfig;
import com.xrwarp.config.XrConfig.RtpAnimationSettings;
import com.xrwarp.scheduler.SchedulerAdapter;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;

import java.util.logging.Logger;

/**
 * 动画策略判定块。
 *
 * <p>负责策略对象构造以及“这次玩家/落点/环境是否允许接管动画”的完整预检，
 * 不修改玩家状态、不分配动画会话；服务层只在判定通过后创建
 * {@link AnimationSession} 并注册进 watchdog。</p>
 */
final class AnimationPolicyEvaluator {

    /** 玩家实体数据拿不到眼高时的兜底值（大多数生存形态的近似眼高）。 */
    static final double EYE_HEIGHT_FALLBACK = 1.62;

    private final XrConfig config;
    private final SchedulerAdapter scheduler;
    private final Logger logger;

    AnimationPolicyEvaluator(XrConfig config, SchedulerAdapter scheduler, Logger logger) {
        this.config = config;
        this.scheduler = scheduler;
        this.logger = logger;
    }

    /** 判定通过后的不可变输入快照，供会话构造与预加载阶段使用。 */
    record Decision(RtpAnimationSettings settings, World sourceWorld, World destinationWorld,
                    Location anchor, double eyeHeight, double totalHeight,
                    boolean sameWorld, boolean destinationLoaded, boolean arrivalOnly) {
    }

    /** RTP 自己的策略：跟随 rtp.animation 总开关、同世界、完整动画。 */
    RtpAnimationService.Policy rtpPolicy() {
        return new RtpAnimationService.Policy(true, config.rtpAnimation().sameWorldOnly(),
                false, RtpAnimationService.BYPASS_PERMISSION);
    }

    /**
     * 第三方插件（CMI/MV）的策略：由 integrations 段单独开关，视觉参数共用 rtp.animation。
     *
     * @param arrivalOnly true 表示跨世界只播到达下降；false 表示同世界完整动画
     */
    RtpAnimationService.Policy integrationPolicy(boolean arrivalOnly) {
        return new RtpAnimationService.Policy(false, !arrivalOnly, arrivalOnly,
                RtpAnimationService.INTEGRATION_BYPASS_PERMISSION);
    }

    /**
     * 执行全部预检。返回 null 表示不接管；通过时返回本次动画所需快照。
     */
    Decision evaluate(Player player, Location destination, RtpAnimationService.Policy requested,
                      boolean shuttingDown) {
        if (shuttingDown || player == null || destination == null) return null;
        // 第三方插件的事件目标可能是被改坏的 Location；NaN 会一路传进 teleport 和相机，
        // 在早期直接拒绝，交给调用方直传/原逻辑处理，避免动画状态机进入不可恢复状态。
        if (!Double.isFinite(destination.getX()) || !Double.isFinite(destination.getY())
                || !Double.isFinite(destination.getZ())
                || !Float.isFinite(destination.getYaw()) || !Float.isFinite(destination.getPitch())) {
            return null;
        }
        RtpAnimationSettings settings = config.rtpAnimation();
        RtpAnimationService.Policy policy = requested != null ? requested : rtpPolicy();
        if (policy.requireEnabled() && !settings.enabled()) return null;
        // Folia 的实体传送必须由区块所属 region 线程发起：跨区域时 Player#teleport 会抛异常，
        // 而动画是逐 tick 传送的状态机，无法安全地跨区域等待 teleportAsync。
        // 因此在 Folia 上直接跳过动画，交给 TeleportService 的 teleportAsync 完成传送。
        if (scheduler.isFolia()) {
            logger.fine("Folia 环境跳过 RTP 动画，直接使用 teleportAsync");
            return null;
        }
        // 只认“显式授予”的 bypass：OP 默认拥有全部权限，如果直接用 hasPermission(true)，
        // 管理员测试时会被 OP 隐式跳过动画。用 isPermissionSet 过滤掉 OP 的隐式权限。
        String bypass = policy.bypassPermission();
        if (bypass != null && !bypass.isBlank()
                && player.isPermissionSet(bypass) && player.hasPermission(bypass)) {
            return null;
        }
        if (!player.isOnline() || player.isDead() || player.getGameMode() == GameMode.SPECTATOR) {
            return null;
        }
        World sourceWorld = player.getWorld();
        World destinationWorld = destination.getWorld();
        if (sourceWorld == null || destinationWorld == null) return null;
        boolean sameWorld = sourceWorld.equals(destinationWorld);
        if (policy.sameWorldOnly() && !sameWorld) return null;

        // 目的地区块可能已经被服务端卸载。这里只用 isChunkLoaded 判断，绝不调用
        // destination.getChunk() 同步加载区块；未加载时跳过逐格空气扫描（落点已由 RTP
        // 安全预检验证），仍允许动画，等相机/玩家真正传送时再由服务端加载该区块。
        // 跨世界时也不在源世界实体线程读取目标世界方块，避免 Folia 跨区域访问。
        boolean destinationLoaded = !scheduler.isFolia() && sameWorld
                && destinationWorld.isChunkLoaded(
                destination.getBlockX() >> 4, destination.getBlockZ() >> 4);

        double totalHeight = AnimationMath.totalHeight(settings.segments(), settings.segmentHeight());
        double eyeHeight = player.getEyeHeight();
        if (!Double.isFinite(eyeHeight) || eyeHeight < 0.1) eyeHeight = EYE_HEIGHT_FALLBACK;
        Location anchor = player.getLocation().clone();
        // 到达型动画不需要从起点升空，起点有没有屋顶无所谓；完整动画要求起点头顶净空。
        if (!policy.arrivalOnly() && !AnimationColumns.hasAscentColumn(sourceWorld,
                anchor.getX(), anchor.getZ(),
                anchor.getY() + eyeHeight, anchor.getY() + eyeHeight + totalHeight)) {
            return null;
        }
        // 只检查落点脚/头附近的净空，不再要求整条 60 格相机柱全是空气。
        // 树叶允许穿过，树干/石头仍然拒绝；森林、蘑菇岛、丛林不会因为树冠
        // 把整次动画判为不适用。下降穿过树冠只是视觉瑕疵，比“没有动画”好。
        if (!scheduler.isFolia() && destinationLoaded && !AnimationColumns.hasLandingColumn(
                destinationWorld, destination.getX(), destination.getZ(),
                destination.getY(), destination.getY() + 4.0)) {
            return null;
        }
        if (!policy.arrivalOnly() && !AnimationMath.insideHeight(anchor.getY(),
                sourceWorld.getMinHeight(), sourceWorld.getMaxHeight(),
                (int) Math.ceil(totalHeight) + 3)) {
            return null;
        }
        if (!AnimationMath.insideHeight(destination.getY(), destinationWorld.getMinHeight(),
                destinationWorld.getMaxHeight(), (int) Math.ceil(totalHeight) + 3)) {
            return null;
        }
        return new Decision(settings, sourceWorld, destinationWorld, anchor, eyeHeight,
                totalHeight, sameWorld, destinationLoaded, policy.arrivalOnly());
    }
}
