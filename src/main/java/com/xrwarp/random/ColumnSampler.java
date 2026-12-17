package com.xrwarp.random;

/**
 * 已加载区块内的候选列采样：同一次区块加载可以多试几列，减少重复支付区块生成/读盘成本。
 *
 * <p>用固定奇数步长 97 遍历 0..255 的 16×16 格子，97 与 256 互质，保证不会重复且能覆盖全区块；
 * 起点随机，避免总是偏向同一角落。</p>
 */
final class ColumnSampler {

    private static final int CELL_STRIDE = 97;

    private ColumnSampler() {
    }

    /** 第 step 个格子索引（0..255）。 */
    static int cellIndex(int start, int step) {
        return (start + step * CELL_STRIDE) & 255;
    }

    static int blockX(int chunkX, int cellIndex) {
        return (chunkX << 4) + (cellIndex & 15);
    }

    static int blockZ(int chunkZ, int cellIndex) {
        return (chunkZ << 4) + ((cellIndex >> 4) & 15);
    }

    /** 不依赖区域的环形范围判断；调用方已保证 min/max 合法且非负。 */
    static boolean inRing(int x, int z, int centerX, int centerZ, int minRadius, int maxRadius) {
        double dx = (double) x - centerX;
        double dz = (double) z - centerZ;
        double d2 = dx * dx + dz * dz;
        double lo = minRadius;
        double hi = maxRadius;
        return d2 >= lo * lo && d2 <= hi * hi;
    }

}
