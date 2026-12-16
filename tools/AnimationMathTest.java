import com.xrwarp.animation.AnimationMath;
import com.xrwarp.animation.camera.PacketCameraRig;
import com.xrwarp.config.XrConfig;

/**
 * RTP 动画纯数学层测试：缓动端点、分段高度和高度边界。
 * 不依赖 Bukkit，可直接 java 运行。
 */
public final class AnimationMathTest {

    private static int passed;
    private static int failed;

    public static void main(String[] args) {
        clamp();
        easing();
        interpolationMath();
        segments();
        heights();
        apexWaits();
        relativeMoveRange();
        System.out.println("通过 " + passed + " 项，失败 " + failed + " 项");
        if (failed > 0) System.exit(1);
    }

    private static void clamp() {
        check("clamp 负数归零", AnimationMath.clamp01(-1.0) == 0.0);
        check("clamp 中间值保留", AnimationMath.clamp01(0.5) == 0.5);
        check("clamp 大于一归一", AnimationMath.clamp01(2.0) == 1.0);
        check("clamp NaN 归零", AnimationMath.clamp01(Double.NaN) == 0.0);
        check("clamp 正无穷归一", AnimationMath.clamp01(Double.POSITIVE_INFINITY) == 1.0);
        check("clamp 负无穷归零", AnimationMath.clamp01(Double.NEGATIVE_INFINITY) == 0.0);
    }

    private static void easing() {
        for (XrConfig.RtpAnimationSettings.Easing easing : XrConfig.RtpAnimationSettings.Easing.values()) {
            check("缓动 " + easing + " 起点为 0", near(AnimationMath.ease(easing, 0.0), 0.0));
            check("缓动 " + easing + " 终点为 1", near(AnimationMath.ease(easing, 1.0), 1.0));
            check("缓动 " + easing + " 中点在 0..1", AnimationMath.ease(easing, 0.5) >= 0.0
                    && AnimationMath.ease(easing, 0.5) <= 1.0);
        }
        check("SMOOTHSTEP 中点 0.5", near(
                AnimationMath.ease(XrConfig.RtpAnimationSettings.Easing.SMOOTHSTEP, 0.5), 0.5));
        check("LINEAR 保持线性", near(
                AnimationMath.ease(XrConfig.RtpAnimationSettings.Easing.LINEAR, 0.25), 0.25));
        check("null 缓动按线性", near(AnimationMath.ease(null, 0.25), 0.25));
    }

    private static void interpolationMath() {
        check("线性插值起点", near(AnimationMath.lerp(100.0, 200.0, 0.0,
                XrConfig.RtpAnimationSettings.Easing.SMOOTHSTEP), 100.0));
        check("线性插值终点", near(AnimationMath.lerp(100.0, 200.0, 1.0,
                XrConfig.RtpAnimationSettings.Easing.SMOOTHSTEP), 200.0));
        check("线性插值中点", near(AnimationMath.lerp(100.0, 200.0, 0.5,
                XrConfig.RtpAnimationSettings.Easing.SMOOTHSTEP), 150.0));
        check("角度插值走最短弧", near(AnimationMath.lerpAngle(170.0f, -170.0f, 0.5,
                XrConfig.RtpAnimationSettings.Easing.LINEAR), 180.0));
        check("角度插值普通区间", near(AnimationMath.lerpAngle(0.0f, 90.0f, 0.5,
                XrConfig.RtpAnimationSettings.Easing.LINEAR), 45.0));
        check("NaN 起点回退终点", near(AnimationMath.lerp(Double.NaN, 20.0, 0.5,
                XrConfig.RtpAnimationSettings.Easing.LINEAR), 20.0));
    }

    private static void segments() {
        double start = 100.0;
        check("SMOOTHSTEP 第一段起点", near(
                AnimationMath.segmentY(start, 25, 0, 0.0,
                        XrConfig.RtpAnimationSettings.Easing.SMOOTHSTEP), 100.0));
        check("SMOOTHSTEP 第一段终点", near(
                AnimationMath.segmentY(start, 25, 0, 1.0,
                        XrConfig.RtpAnimationSettings.Easing.SMOOTHSTEP), 125.0));
        check("LINEAR 第二段中点", near(
                AnimationMath.segmentY(start, 25, 1, 0.5,
                        XrConfig.RtpAnimationSettings.Easing.LINEAR), 137.5));
        check("负段高不往下钻", near(AnimationMath.totalHeight(3, -10), 0.0));
        check("负段数归零", near(AnimationMath.totalHeight(-3, 10), 0.0));
    }

    private static void heights() {
        check("世界底部允许", AnimationMath.insideHeight(-64, -64, 320, 0));
        check("世界底部以下拒绝", !AnimationMath.insideHeight(-65, -64, 320, 0));
        check("世界顶部留余量", AnimationMath.insideHeight(315, -64, 320, 2));
        check("世界顶部越界拒绝", !AnimationMath.insideHeight(316, -64, 320, 2));
        check("NaN 高度拒绝", !AnimationMath.insideHeight(Double.NaN, -64, 320, 2));
    }

    private static void apexWaits() {
        XrConfig.RtpAnimationSettings condition = settings(
                XrConfig.RtpAnimationSettings.ApexWaitMode.CONDITION);
        int farBase = AnimationMath.apexBaseHoldTicks(condition, true, true, 20, 260);
        check("CONDITION 远距已加载只等 top-hold", farBase == 6);
        check("CONDITION 远距已加载上限为 top+far",
                AnimationMath.apexDeadlineTicks(condition, true, farBase, 260) == 246);
        int unloadedBase = AnimationMath.apexBaseHoldTicks(condition, true, false, 20, 260);
        check("CONDITION 未加载至少等 1 秒", unloadedBase == 20);
        check("CONDITION 未加载上限叠加 far",
                AnimationMath.apexDeadlineTicks(condition, true, unloadedBase, 260) == 260);
        int nearBase = AnimationMath.apexBaseHoldTicks(condition, false, true, 20, 260);
        check("CONDITION 近距离只等 top-hold", nearBase == 6);
        check("CONDITION 近距离保留 260 tick 客户端预算",
                AnimationMath.apexDeadlineTicks(condition, false, nearBase, 260) == 266);

        XrConfig.RtpAnimationSettings fixed = settings(
                XrConfig.RtpAnimationSettings.ApexWaitMode.FIXED);
        int fixedBase = AnimationMath.apexBaseHoldTicks(fixed, true, true, 20, 260);
        check("FIXED 远距仍固定等满 far", fixedBase == 240);
        check("FIXED 保留额外客户端等待",
                AnimationMath.apexDeadlineTicks(fixed, true, fixedBase, 260) == 500);
    }

    private static void relativeMoveRange() {
        check("包相机相对移动正常速度可用", PacketCameraRig.canUseRelativeMove(1.25, 1.875, -0.5));
        check("包相机相对移动边界 7.5 格可用", PacketCameraRig.canUseRelativeMove(0, 7.5, -7.5));
        check("包相机相对移动超 7.5 格改重建假相机", !PacketCameraRig.canUseRelativeMove(0, 7.51, 0));
        check("包相机相对移动负向超限同样改重建假相机", !PacketCameraRig.canUseRelativeMove(-9, 0, 0));
    }

    private static XrConfig.RtpAnimationSettings settings(
            XrConfig.RtpAnimationSettings.ApexWaitMode mode) {
        return new XrConfig.RtpAnimationSettings(true, true, 3, 25, 1200, 3000, 300, 12000,
                mode, 2,
                XrConfig.RtpAnimationSettings.Easing.SMOOTHSTEP, true, true,
                XrConfig.RtpAnimationSettings.CameraMode.AUTO, 65.0, true, false,
                true, 45.0, 600);
    }

    private static boolean near(double a, double b) {
        return Math.abs(a - b) < 1.0E-9;
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("[通过] " + name);
        } else {
            failed++;
            System.out.println("[失败] " + name);
        }
    }
}
