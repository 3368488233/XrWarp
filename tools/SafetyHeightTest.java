package com.xrwarp.random;

/**
 * 世界高度/边界/WorldGuard 规则测试：不依赖 Bukkit。
 * allow-all 仍必须拦截 blocked-regions，block-all 只放行 allow-regions 白名单。
 */
public final class SafetyHeightTest {

    private static int passed;
    private static int failed;

    public static void main(String[] args) {
        check("317 + 2 格 < 320 允许", SafetyGate.fitsWorldHeight(317, 0, 320));
        check("318 + 2 格 = 320 拒绝", !SafetyGate.fitsWorldHeight(318, 0, 320));
        check("317 + headroom 2 允许", SafetyGate.fitsWorldHeight(317, 2, 320));
        check("318 + headroom 2 拒绝", !SafetyGate.fitsWorldHeight(318, 2, 320));
        check("314 + headroom 5 允许", SafetyGate.fitsWorldHeight(314, 5, 320));
        check("315 + headroom 5 拒绝", !SafetyGate.fitsWorldHeight(315, 5, 320));
        check("低世界 61 + 2 < 64 允许", SafetyGate.fitsWorldHeight(61, 0, 64));
        check("低世界 62 + 2 = 64 拒绝", !SafetyGate.fitsWorldHeight(62, 0, 64));
        check("脚 Y 317 在 320 世界允许", SafetyGate.fitsWorldFeet(317, -64, 320));
        check("脚 Y 318 恰好占 318/319 两格允许", SafetyGate.fitsWorldFeet(318, -64, 320));
        check("脚 Y 319 会越过头顶拒绝", !SafetyGate.fitsWorldFeet(319, -64, 320));
        check("脚 Y -64 在世界底部允许", SafetyGate.fitsWorldFeet(-64, -64, 320));
        check("脚 Y -65 在世界底部以下拒绝", !SafetyGate.fitsWorldFeet(-65, -64, 320));
        check("NaN 脚 Y 拒绝", !SafetyGate.fitsWorldFeet(Double.NaN, -64, 320));
        check("正无穷脚 Y 拒绝", !SafetyGate.fitsWorldFeet(Double.POSITIVE_INFINITY, -64, 320));
        check("负无穷脚 Y 拒绝", !SafetyGate.fitsWorldFeet(Double.NEGATIVE_INFINITY, -64, 320));
        check("超大脚 Y 拒绝", !SafetyGate.fitsWorldFeet(Double.MAX_VALUE, -64, 320));

        // 复检高度适配：checkLocal 接受的 groundY，其站立位置必须在世界高度内，
        // 否则“地形长高一格就按新地面站立”会把玩家顶出世界。
        check("站立高度 = 地面 + 1", SafetyGate.standingY(63) == 64.0);
        boolean standingAlwaysFits = true;
        for (int ground = -64; ground < 320; ground++) {
            if (!SafetyGate.fitsWorldHeight(ground, 2, 320)) continue;
            if (!SafetyGate.fitsWorldFeet(SafetyGate.standingY(ground), -64, 320)) {
                standingAlwaysFits = false;
                break;
            }
        }
        check("复检接受的每个地面高度都能站人", standingAlwaysFits);

        check("世界边界内允许", SafetyGate.insideBorder(0, 0, 0, 0, 1000, 100));
        check("世界边界留白外拒绝", !SafetyGate.insideBorder(950, 0, 0, 0, 1000, 100));
        check("世界边界零尺寸拒绝", !SafetyGate.insideBorder(0, 0, 0, 0, 0, 0));
        check("世界边界负尺寸拒绝", !SafetyGate.insideBorder(0, 0, 0, 0, -1, 0));
        check("世界边界 NaN 尺寸拒绝", !SafetyGate.insideBorder(0, 0, 0, 0, Double.NaN, 0));
        check("世界边界正无穷尺寸拒绝", !SafetyGate.insideBorder(0, 0, 0, 0, Double.POSITIVE_INFINITY, 0));
        check("世界边界 NaN 中心拒绝", !SafetyGate.insideBorder(0, 0, Double.NaN, 0, 1000, 0));
        check("世界边界负留白拒绝", !SafetyGate.insideBorder(0, 0, 0, 0, 1000, -1));
        check("世界边界留白大于半宽拒绝", !SafetyGate.insideBorder(0, 0, 0, 0, 100, 60));
        check("世界边界中心偏移后仍按实际中心判断",
                SafetyGate.insideBorder(1100, 0, 1000, 0, 1000, 100)
                        && !SafetyGate.insideBorder(1500, 0, 1000, 0, 1000, 100));
        check("世界边界 NaN 坐标拒绝", !SafetyGate.insideBorder(Double.NaN, 0, 0, 0, 1000, 0));

        java.util.Set<String> allow = java.util.Set.of("safe");
        java.util.Set<String> blocked = java.util.Set.of("spawn", "blocked");
        check("WorldGuard allow-all 放行普通区域", SafetyGate.wgRegionAllowed(
                "allow-all", "wild", allow, blocked));
        check("WorldGuard allow-all 仍拒绝 blocked", !SafetyGate.wgRegionAllowed(
                "allow-all", "spawn", allow, blocked));
        check("WorldGuard block-all 白名单放行", SafetyGate.wgRegionAllowed(
                "block-all", "safe", allow, blocked));
        check("WorldGuard block-all 非白名单拒绝", !SafetyGate.wgRegionAllowed(
                "block-all", "wild", allow, blocked));
        check("WorldGuard block-all blocked 优先拒绝", !SafetyGate.wgRegionAllowed(
                "block-all", "spawn", allow, blocked));
        check("WorldGuard 多区域任一 blocked 即拒绝", !SafetyGate.wgRegionAllowed(
                "block-all", "safe,blocked", allow, blocked));
        check("WorldGuard 空区域 id 放行", SafetyGate.wgRegionAllowed(
                "block-all", " , ", allow, blocked));

        System.out.println("通过 " + passed + " 项，失败 " + failed + " 项");
        if (failed > 0) System.exit(1);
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
