package com.xrwarp.util;

/**
 * 净空规则测试：只测纯函数 clear(...)，不依赖 Bukkit。
 *
 * <p>落点净空、相机升空柱、相机降落柱都走这一条规则，任何一处改错都会
 * 在这里出现失败项：空气必须放行，树叶按调用方策略，其余看碰撞体积。</p>
 */
public final class BlockSpacesTest {

    private static int passed;
    private static int failed;

    public static void main(String[] args) {
        check("空气放行（禁止树叶时也放行）",
                BlockSpaces.clear(true, false, false, false));
        check("空气放行（允许树叶时同样放行）",
                BlockSpaces.clear(true, false, false, true));
        check("空气即使被误报为树叶也放行",
                BlockSpaces.clear(true, true, false, false));

        check("树叶在允许模式放行",
                BlockSpaces.clear(false, true, false, true));
        check("树叶在拒绝模式被拦下",
                !BlockSpaces.clear(false, true, false, false));
        check("树叶在拒绝模式下即使可穿过也拦下",
                !BlockSpaces.clear(false, true, true, false));

        check("草方块按碰撞体积放行",
                BlockSpaces.clear(false, false, true, false));
        check("石头按碰撞体积拦下",
                !BlockSpaces.clear(false, false, false, false));
        check("水在禁止树叶模式仍放行",
                BlockSpaces.clear(false, false, true, true));

        // 穷举 2^3 种方块事实 × 2 种树叶策略，确认实现与文档规则完全一致。
        boolean consistent = true;
        for (int mask = 0; mask < 8; mask++) {
            boolean air = (mask & 1) != 0;
            boolean leaves = (mask & 2) != 0;
            boolean passable = (mask & 4) != 0;
            for (int policy = 0; policy < 2; policy++) {
                boolean allowLeaves = policy == 1;
                boolean expected = air || (leaves ? allowLeaves : passable);
                if (BlockSpaces.clear(air, leaves, passable, allowLeaves) != expected) {
                    consistent = false;
                }
            }
        }
        check("16 种组合与规则一致", consistent);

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