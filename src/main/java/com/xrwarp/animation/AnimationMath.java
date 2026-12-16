package com.xrwarp.animation;

import com.xrwarp.config.XrConfig.RtpAnimationSettings;

/**
 * RTP 传送动画的纯数学层：只负责时间、缓动和高度计算，不触碰 Bukkit。
 *
 * <p>把公式独立出来，是为了让动画逻辑可以在没有服务端的环境里做边界测试；
 * 运行时所有坐标仍由实体线程上的动画状态机驱动。</p>
 */
public final class AnimationMath {

    private AnimationMath() {
    }

    /** 把进度压到 0..1；NaN、无穷和越界值都按安全边界处理。 */
    public static double clamp01(double value) {
        if (!Double.isFinite(value)) return value > 0 ? 1.0 : 0.0;
        return Math.max(0.0, Math.min(1.0, value));
    }

    /**
     * 缓动函数。
     *
     * <p>LINEAR 用于最可预测的分段；SMOOTHSTEP 在每段起止速度为零；
     * EASE_IN_OUT 比 SMOOTHSTEP 更明显。所有函数都满足 f(0)=0、f(1)=1。</p>
     */
    public static double ease(RtpAnimationSettings.Easing easing, double progress) {
        double t = clamp01(progress);
        if (easing == null || easing == RtpAnimationSettings.Easing.LINEAR) return t;
        if (easing == RtpAnimationSettings.Easing.SMOOTHSTEP) {
            return t * t * (3.0 - 2.0 * t);
        }
        if (t < 0.5) return 4.0 * t * t * t;
        double inverted = -2.0 * t + 2.0;
        return 1.0 - (inverted * inverted * inverted) / 2.0;
    }

    /** 指定缓动函数的当前段高度；状态机按配置选择。 */
    public static double segmentY(double startY, int segmentHeight, int segmentIndex,
                                  double progress, RtpAnimationSettings.Easing easing) {
        int index = Math.max(0, segmentIndex);
        int height = Math.max(0, segmentHeight);
        return startY + (index + ease(easing, progress)) * height;
    }

    /** 总升空/降落高度；防止非法负值导致相机往下钻。 */
    public static double totalHeight(int segments, int segmentHeight) {
        return (double) Math.max(0, segments) * Math.max(0, segmentHeight);
    }

    /** 起终点之间按缓动插值；NaN/越界统一夹到端点，避免把镜头送进 NaN 坐标。 */
    public static double lerp(double start, double end, double progress,
                              RtpAnimationSettings.Easing easing) {
        double t = ease(easing, progress);
        if (!Double.isFinite(start)) start = end;
        if (!Double.isFinite(end)) end = start;
        return start + (end - start) * t;
    }

    /** 角度插值走最短弧，避免从 179° 转到 -179° 时绕一整圈。 */
    public static float lerpAngle(float start, float end, double progress,
                                  RtpAnimationSettings.Easing easing) {
        double t = ease(easing, progress);
        double delta = ((end - start + 540.0) % 360.0) - 180.0;
        return (float) (start + delta * t);
    }

    /**
     * 顶点最短停留。CONDITION 只等 top-hold-ms（未加载时至少 minUnloadedTicks），
     * FIXED 保持旧行为：远距用 far-apex-hold-ms 作为固定最低停留。
     */
    public static int apexBaseHoldTicks(RtpAnimationSettings settings, boolean farClientLoad,
                                        boolean destinationLoaded, int minUnloadedTicks,
                                        int clientWaitMaxTicks) {
        int oldHold = farClientLoad
                ? Math.max(settings.topHoldTicks(), settings.farApexHoldTicks())
                : Math.max(settings.topHoldTicks(),
                destinationLoaded ? 0 : Math.max(0, minUnloadedTicks));
        if (settings.apexWaitMode() == RtpAnimationSettings.ApexWaitMode.FIXED) {
            return oldHold;
        }
        return Math.max(settings.topHoldTicks(),
                destinationLoaded ? 0 : Math.max(0, minUnloadedTicks));
    }

    /**
     * 顶点绝对截止 tick。CONDITION 用 far-apex-hold-ms 作为额外等待预算；
     * FIXED 保留旧版“固定停留 + 最多 clientWaitMaxTicks”的语义。
     */
    public static int apexDeadlineTicks(RtpAnimationSettings settings, boolean farClientLoad,
                                        int baseHoldTicks, int clientWaitMaxTicks) {
        if (settings.apexWaitMode() == RtpAnimationSettings.ApexWaitMode.FIXED) {
            return baseHoldTicks + Math.max(0, clientWaitMaxTicks);
        }
        int extra = farClientLoad ? settings.farApexHoldTicks() : Math.max(0, clientWaitMaxTicks);
        return baseHoldTicks + Math.max(0, extra);
    }

    /**
     * 判断一个高度范围是否在世界高度内。
     * 相机/玩家至少需要两格身体空间，最高点再留 2 格余量。
     */
    public static boolean insideHeight(double feetY, int worldMinHeight, int worldMaxHeight,
                                       int extraHeight) {
        if (!Double.isFinite(feetY) || !Double.isFinite(extraHeight)) return false;
        double top = feetY + Math.max(0, extraHeight) + 2.0;
        // worldMaxHeight 是开区间上界（例如 320 表示最高可站 319），顶到 320 已越界。
        return feetY >= worldMinHeight && top < worldMaxHeight;
    }

}
