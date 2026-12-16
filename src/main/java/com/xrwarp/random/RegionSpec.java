package com.xrwarp.random;

import java.util.concurrent.ThreadLocalRandom;

/**
 * 一个随机区域的定义：形状、分布、半径、生物群系与池参数。
 * 本类只做纯数学计算，不引用任何 Bukkit 类型，便于离线单测。
 */
public final class RegionSpec {

    /** 区域形状。 */
    public enum Shape { CIRCLE, SQUARE, RECTANGLE, POLYGON }

    /** 落点在区域内的分布方式。 */
    public enum Spread { UNIFORM, CENTER, RING }

    private final String id;
    private final String world;
    private final Shape shape;
    private final Spread spread;
    private final int centerX;
    private final int centerZ;
    private final int minRadius;
    private final int maxRadius;
    private final int minX;
    private final int minZ;
    private final int maxX;
    private final int maxZ;
    private final double[] polygonX;
    private final double[] polygonZ;
    private final double polyMinX;
    private final double polyMaxX;
    private final double polyMinZ;
    private final double polyMaxZ;
    private final double minRadius2;
    private final double maxRadius2;
    private final int targetSize;
    private final int batchSize;
    private final int maxInFlight;
    private final int minY;
    private final int maxY;

    private static final int MAX_COORD = 30_000_000;

    private static int clamp(int value, int lo, int hi) {
        return Math.max(lo, Math.min(hi, value));
    }

    private RegionSpec(Builder b) {
        this.id = b.id == null || b.id.isBlank() ? "region" : b.id;
        this.world = b.world == null || b.world.isBlank() ? this.id : b.world;
        this.shape = b.shape == null ? Shape.CIRCLE : b.shape;
        this.spread = b.spread == null ? Spread.UNIFORM : b.spread;
        this.centerX = clamp(b.centerX, -MAX_COORD, MAX_COORD);
        this.centerZ = clamp(b.centerZ, -MAX_COORD, MAX_COORD);
        this.minRadius = clamp(b.minRadius, 0, MAX_COORD);
        int maxR = clamp(b.maxRadius, 0, MAX_COORD);
        if (maxR <= this.minRadius) maxR = this.minRadius == MAX_COORD ? MAX_COORD : this.minRadius + 1;
        this.maxRadius = maxR;
        this.minX = clamp(Math.min(b.minX, b.maxX), -MAX_COORD, MAX_COORD);
        this.minZ = clamp(Math.min(b.minZ, b.maxZ), -MAX_COORD, MAX_COORD);
        this.maxX = clamp(Math.max(b.minX, b.maxX), -MAX_COORD, MAX_COORD);
        this.maxZ = clamp(Math.max(b.minZ, b.maxZ), -MAX_COORD, MAX_COORD);
        double[] sourceX = b.polygonX == null ? new double[0] : b.polygonX;
        double[] sourceZ = b.polygonZ == null ? new double[0] : b.polygonZ;
        int polygonLength = Math.min(sourceX.length, sourceZ.length);
        if (polygonLength < 3) polygonLength = 0;
        for (int i = 0; i < polygonLength; i++) {
            if (!Double.isFinite(sourceX[i]) || !Double.isFinite(sourceZ[i])) {
                polygonLength = 0;
                break;
            }
        }
        this.polygonX = java.util.Arrays.copyOf(sourceX, polygonLength);
        this.polygonZ = java.util.Arrays.copyOf(sourceZ, polygonLength);
        double loX = Double.MAX_VALUE;
        double hiX = -Double.MAX_VALUE;
        double loZ = Double.MAX_VALUE;
        double hiZ = -Double.MAX_VALUE;
        for (int i = 0; i < this.polygonX.length; i++) {
            loX = Math.min(loX, this.polygonX[i]);
            hiX = Math.max(hiX, this.polygonX[i]);
            loZ = Math.min(loZ, this.polygonZ[i]);
            hiZ = Math.max(hiZ, this.polygonZ[i]);
        }
        this.polyMinX = loX;
        this.polyMaxX = hiX;
        this.polyMinZ = loZ;
        this.polyMaxZ = hiZ;
        this.minRadius2 = (double) this.minRadius * this.minRadius;
        this.maxRadius2 = (double) this.maxRadius * this.maxRadius;
        this.targetSize = clamp(b.targetSize, 1, 512);
        this.batchSize = clamp(b.batchSize, 1, 16);
        this.maxInFlight = clamp(b.maxInFlight, 1, 64);
        this.minY = clamp(b.minY, -4096, 4096);
        int maxYValue = clamp(b.maxY, -4096, 4097);
        if (maxYValue <= this.minY) maxYValue = this.minY == 4097 ? 4097 : this.minY + 1;
        this.maxY = maxYValue;
    }

    public String id() {
        return id;
    }

    public String world() {
        return world;
    }

    public Shape shape() {
        return shape;
    }

    public Spread spread() {
        return spread;
    }

    public int targetSize() {
        return targetSize;
    }

    public int batchSize() {
        return batchSize;
    }

    public int maxInFlight() {
        return maxInFlight;
    }

    public int centerX() {
        return centerX;
    }

    public int centerZ() {
        return centerZ;
    }

    public int minRadius() {
        return minRadius;
    }

    public int maxRadius() {
        return maxRadius;
    }

    public int minY() {
        return minY;
    }

    public int maxY() {
        return maxY;
    }

    /**
     * 判断坐标是否落在区域内。多边形使用射线法，边界视为命中。
     */
    public boolean contains(double x, double z) {
        switch (shape) {
            case CIRCLE: {
                double dx = x - centerX;
                double dz = z - centerZ;
                double d2 = dx * dx + dz * dz;
                return d2 >= minRadius2 && d2 <= maxRadius2;
            }
            case SQUARE: {
                double d = Math.max(Math.abs(x - centerX), Math.abs(z - centerZ));
                return d >= minRadius && d <= maxRadius;
            }
            case RECTANGLE:
                return x >= minX && x <= maxX && z >= minZ && z <= maxZ;
            case POLYGON:
                return polygonX.length >= 3 && insidePolygon(x, z);
            default:
                return false;
        }
    }

    /**
     * 采样一个候选坐标。多边形在包围盒内做拒绝采样，最多 64 次；
     * 返回 null 表示本次没有采到（调用方换下一个候选即可，不算失败）。
     *
     * <p>该方法只用于低频调用/测试。热路径请使用 {@link #sampleInto(ThreadLocalRandom, int[])}，
     * 复用调用方自己的二元数组，避免每个候选点产生一次短命数组。</p>
     */
    public int[] sample(ThreadLocalRandom rnd) {
        int[] out = new int[2];
        return sampleInto(rnd, out) ? out : null;
    }

    /**
     * 无分配采样：把结果写入调用方提供的数组，返回是否采样成功。
     * 数组长度不足 2 时立即抛参数异常，避免静默写坏调用方数据。
     */
    public boolean sampleInto(ThreadLocalRandom rnd, int[] out) {
        if (rnd == null || out == null || out.length < 2) {
            throw new IllegalArgumentException("采样目标数组至少需要 2 个元素");
        }
        switch (shape) {
            case CIRCLE:
                return sampleCircle(rnd, out);
            case SQUARE:
                return sampleSquare(rnd, out);
            case RECTANGLE:
                if (maxX <= minX || maxZ <= minZ) return false;
                out[0] = rnd.nextInt(minX, maxX == Integer.MAX_VALUE ? maxX : maxX + 1);
                out[1] = rnd.nextInt(minZ, maxZ == Integer.MAX_VALUE ? maxZ : maxZ + 1);
                return true;
            case POLYGON:
                return samplePolygon(rnd, out);
            default:
                return false;
        }
    }

    private boolean sampleCircle(ThreadLocalRandom rnd, int[] out) {
        double r = sampleRadius(rnd);
        double angle = rnd.nextDouble(0, Math.PI * 2);
        out[0] = clamp(centerX + (int) Math.round(Math.cos(angle) * r), -MAX_COORD, MAX_COORD);
        out[1] = clamp(centerZ + (int) Math.round(Math.sin(angle) * r), -MAX_COORD, MAX_COORD);
        return true;
    }

    private boolean sampleSquare(ThreadLocalRandom rnd, int[] out) {
        // 方形按“切比雪夫半径”采样，与 contains 的判定保持一致。
        // 半径分布沿用 sampleRadius；边界方向必须按周长均匀取，不能按角度均匀取，
        // 否则四个角会被过采样，UNIFORM 在方形区域里不再是面积均匀。
        double r = sampleRadius(rnd);
        double dx = 0;
        double dz = 0;
        if (r > 0) {
            double perimeter = 8.0 * r;
            double u = rnd.nextDouble(0, perimeter);
            int side = (int) (u / (2.0 * r));
            if (side > 3) side = 3;
            double offset = u - side * 2.0 * r;
            switch (side) {
                case 0 -> { dx = -r + offset; dz = -r; }
                case 1 -> { dx = r; dz = -r + offset; }
                case 2 -> { dx = r - offset; dz = r; }
                default -> { dx = -r; dz = r - offset; }
            }
        }
        out[0] = clamp(centerX + (int) Math.round(dx), -MAX_COORD, MAX_COORD);
        out[1] = clamp(centerZ + (int) Math.round(dz), -MAX_COORD, MAX_COORD);
        return true;
    }

    /** 半径分布：均匀按面积、向心、贴边三种。 */
    private double sampleRadius(ThreadLocalRandom rnd) {
        double u = rnd.nextDouble();
        double lo = minRadius;
        double hi = maxRadius;
        switch (spread) {
            case CENTER: {
                // u^1.7 让内圈更密，但外圈仍可达
                double t = Math.pow(u, 1.7);
                return lo + (hi - lo) * t;
            }
            case RING: {
                double inner = lo + (hi - lo) * 0.75;
                double lo2 = inner * inner;
                double hi2 = hi * hi;
                return Math.sqrt(lo2 + u * (hi2 - lo2));
            }
            case UNIFORM:
            default: {
                double lo2 = lo * lo;
                double hi2 = hi * hi;
                return Math.sqrt(lo2 + u * (hi2 - lo2));
            }
        }
    }

    private boolean samplePolygon(ThreadLocalRandom rnd, int[] out) {
        if (polygonX.length < 3) return false;
        double loX = Math.max(-MAX_COORD, polyMinX);
        double hiX = Math.min(MAX_COORD, polyMaxX);
        double loZ = Math.max(-MAX_COORD, polyMinZ);
        double hiZ = Math.min(MAX_COORD, polyMaxZ);
        // 退化多边形（线/点）没有面积，不能调用 nextDouble(origin, bound) 的等值边界；
        // 直接放弃本次采样，由调用方换候选，避免抛 IllegalArgumentException 被记成 OTHER。
        if (loX >= hiX || loZ >= hiZ) return false;
        for (int attempt = 0; attempt < 64; attempt++) {
            int x = (int) Math.floor(rnd.nextDouble(loX, hiX + 1));
            int z = (int) Math.floor(rnd.nextDouble(loZ, hiZ + 1));
            if (insidePolygon(x + 0.5, z + 0.5)) {
                out[0] = x;
                out[1] = z;
                return true;
            }
        }
        return false;
    }

    /** 射线法：点为奇数个交点时在多边形内。 */
    private boolean insidePolygon(double x, double z) {
        boolean inside = false;
        int n = polygonX.length;
        for (int i = 0, j = n - 1; i < n; j = i++) {
            double xi = polygonX[i];
            double zi = polygonZ[i];
            double xj = polygonX[j];
            double zj = polygonZ[j];
            boolean intersect = ((zi > z) != (zj > z))
                    && (x < (xj - xi) * (z - zi) / (zj - zi) + xi);
            if (intersect) inside = !inside;
        }
        return inside;
    }

    public static Builder builder(String id, String world) {
        return new Builder(id, world);
    }

    /** 构建器：配置解析层使用，缺省值即“圆形均匀分布”。 */
    public static final class Builder {
        private final String id;
        private final String world;
        private Shape shape = Shape.CIRCLE;
        private Spread spread = Spread.UNIFORM;
        private int centerX;
        private int centerZ;
        private int minRadius = 1000;
        private int maxRadius = 7000;
        private int minX = -7000;
        private int minZ = -7000;
        private int maxX = 7000;
        private int maxZ = 7000;
        private double[] polygonX = new double[0];
        private double[] polygonZ = new double[0];
        private int targetSize = 16;
        private int batchSize = 2;
        private int maxInFlight = 4;
        private int minY = -64;
        private int maxY = 320;

        private Builder(String id, String world) {
            this.id = id;
            this.world = world;
        }

        public Builder shape(Shape shape) {
            this.shape = shape;
            return this;
        }

        public Builder spread(Spread spread) {
            this.spread = spread;
            return this;
        }

        public Builder center(int x, int z) {
            this.centerX = x;
            this.centerZ = z;
            return this;
        }

        public Builder radius(int min, int max) {
            this.minRadius = min;
            this.maxRadius = max;
            return this;
        }

        public Builder rect(int minX, int minZ, int maxX, int maxZ) {
            this.minX = minX;
            this.minZ = minZ;
            this.maxX = maxX;
            this.maxZ = maxZ;
            return this;
        }

        public Builder polygon(double[] xs, double[] zs) {
            this.polygonX = xs;
            this.polygonZ = zs;
            return this;
        }

        public Builder pool(int targetSize, int batchSize, int maxInFlight) {
            this.targetSize = targetSize;
            this.batchSize = batchSize;
            this.maxInFlight = maxInFlight;
            return this;
        }

        public Builder height(int minY, int maxY) {
            this.minY = minY;
            this.maxY = maxY;
            return this;
        }

        public RegionSpec build() {
            return new RegionSpec(this);
        }
    }
}
