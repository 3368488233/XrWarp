import com.xrwarp.random.BiomeRules;
import com.xrwarp.random.RegionSpec;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 纯数学层自检：区域形状、采样范围、分布倾向、群系规则。
 * 不依赖 Bukkit，可直接 javac 运行：java RtpEngineTest
 */
public final class RtpEngineTest {

    private static int passed;
    private static int failed;

    public static void main(String[] args) {
        circleUniform();
        circleCenter();
        circleRing();
        squareContains();
        squareUniform();
        circleContains();
        rectangle();
        polygon();
        edgeCases();
        sampleInto();
        biomeRules();
        benchmark();
        System.out.println("通过 " + passed + " 项，失败 " + failed + " 项");
        if (failed > 0) System.exit(1);
    }

    private static void circleUniform() {
        RegionSpec spec = RegionSpec.builder("t", "w")
                .shape(RegionSpec.Shape.CIRCLE).spread(RegionSpec.Spread.UNIFORM)
                .center(0, 0).radius(1000, 2000).build();
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        double sum = 0;
        int inside = 0;
        int n = 20000;
        for (int i = 0; i < n; i++) {
            int[] p = spec.sample(rnd);
            double d = Math.sqrt((double) p[0] * p[0] + (double) p[1] * p[1]);
            if (d >= 999 && d <= 2001) inside++;
            sum += d;
        }
        check("圆形采样全部落在环内", inside == n);
        double mean = sum / n;
        // 面积均匀时，均值应接近 (2/3)*(R^3-r^3)/(R^2-r^2) ≈ 1531
        check("圆形面积均匀均值合理", mean > 1450 && mean < 1620);
    }

    private static void circleCenter() {
        RegionSpec spec = RegionSpec.builder("t", "w")
                .shape(RegionSpec.Shape.CIRCLE).spread(RegionSpec.Spread.CENTER)
                .center(0, 0).radius(0, 2000).build();
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        double sum = 0;
        int n = 20000;
        for (int i = 0; i < n; i++) {
            int[] p = spec.sample(rnd);
            sum += Math.sqrt((double) p[0] * p[0] + (double) p[1] * p[1]);
        }
        double mean = sum / n;
        check("向心分布均值明显小于均匀（" + Math.round(mean) + " < 1200）", mean < 1200);
    }

    private static void circleRing() {
        RegionSpec spec = RegionSpec.builder("t", "w")
                .shape(RegionSpec.Shape.CIRCLE).spread(RegionSpec.Spread.RING)
                .center(0, 0).radius(0, 2000).build();
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        int min = Integer.MAX_VALUE;
        for (int i = 0; i < 20000; i++) {
            int[] p = spec.sample(rnd);
            min = Math.min(min, (int) Math.sqrt((double) p[0] * p[0] + (double) p[1] * p[1]));
        }
        check("贴边分布不进入内圈（最小 " + min + " ≥ 1490）", min >= 1490);
    }

    private static void circleContains() {
        RegionSpec spec = RegionSpec.builder("t", "w")
                .shape(RegionSpec.Shape.CIRCLE).center(0, 0).radius(100, 200).build();
        check("圆环内边界命中", spec.contains(100, 0));
        check("圆环外边界命中", spec.contains(200, 0));
        check("圆环内侧拒绝", !spec.contains(99, 0));
        check("圆环外侧拒绝", !spec.contains(201, 0));
        check("圆心拒绝", !spec.contains(0, 0));
    }

    private static void squareContains() {
        RegionSpec spec = RegionSpec.builder("t", "w")
                .shape(RegionSpec.Shape.SQUARE).spread(RegionSpec.Spread.UNIFORM)
                .center(0, 0).radius(100, 200).build();
        check("方形内点命中", spec.contains(150, 40));
        check("方形中心空洞不命中", !spec.contains(10, 10));
        check("方形外点不命中", !spec.contains(500, 0));
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        int ok = 0;
        for (int i = 0; i < 5000; i++) {
            int[] p = spec.sample(rnd);
            if (spec.contains(p[0], p[1])) ok++;
        }
        check("方形采样点全部自洽", ok == 5000);
    }

    private static void squareUniform() {
        // 正方形区域面积均匀时，x 的边缘分布也是均匀的：|x| <= R/2 应接近 50%。
        // 旧实现按角度均匀再投到边界，会过采样四个角，这个比例会偏低。
        RegionSpec spec = RegionSpec.builder("t", "w")
                .shape(RegionSpec.Shape.SQUARE).spread(RegionSpec.Spread.UNIFORM)
                .center(0, 0).radius(0, 1000).build();
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        int inside = 0;
        int n = 50000;
        for (int i = 0; i < n; i++) {
            int[] p = spec.sample(rnd);
            if (Math.abs(p[0]) <= 500) inside++;
        }
        double ratio = inside / (double) n;
        check("方形面积均匀边缘分布（|x|≤R/2 为 " + Math.round(ratio * 1000) / 10.0 + "%）",
                ratio > 0.47 && ratio < 0.53);
    }

    private static void rectangle() {
        RegionSpec spec = RegionSpec.builder("t", "w")
                .shape(RegionSpec.Shape.RECTANGLE).rect(-500, -200, 300, 900).build();
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        int ok = 0;
        for (int i = 0; i < 5000; i++) {
            int[] p = spec.sample(rnd);
            if (p[0] >= -500 && p[0] <= 300 && p[1] >= -200 && p[1] <= 900) ok++;
        }
        check("矩形采样落在边界内", ok == 5000);
        check("矩形外点不命中", !spec.contains(301, 0));
    }

    private static void polygon() {
        // 三角形 (0,0) (1000,0) (0,1000)
        RegionSpec spec = RegionSpec.builder("t", "w")
                .shape(RegionSpec.Shape.POLYGON)
                .polygon(new double[]{0, 1000, 0}, new double[]{0, 0, 1000})
                .build();
        check("多边形内点命中", spec.contains(200, 200));
        check("多边形外点不命中", !spec.contains(800, 800));
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        int ok = 0;
        int sampled = 0;
        for (int i = 0; i < 5000; i++) {
            int[] p = spec.sample(rnd);
            if (p == null) continue;
            sampled++;
            if (spec.contains(p[0], p[1])) ok++;
        }
        check("多边形采样自洽（" + sampled + " 点）", sampled > 4000 && ok == sampled);
    }

    private static void edgeCases() {
        // X/Z 顶点数不一致时按较短长度截断；少于 3 个顶点视为无多边形，不得越界。
        RegionSpec mismatched = RegionSpec.builder("t", "w")
                .shape(RegionSpec.Shape.POLYGON)
                .polygon(new double[]{0, 1000, 0, 500}, new double[]{0, 0, 1000})
                .build();
        check("多边形 X/Z 长度不一致不越界", !mismatched.contains(800, 800));
        RegionSpec twoPoints = RegionSpec.builder("t", "w")
                .shape(RegionSpec.Shape.POLYGON)
                .polygon(new double[]{0, 100}, new double[]{0, 100})
                .build();
        check("少于 3 个顶点的多边形不命中", !twoPoints.contains(10, 10));
        RegionSpec degenerate = RegionSpec.builder("t", "w")
                .shape(RegionSpec.Shape.POLYGON)
                .polygon(new double[]{0, 0, 0}, new double[]{0, 100, 200})
                .build();
        try {
            check("退化多边形采样不抛异常", degenerate.sample(ThreadLocalRandom.current()) == null);
        } catch (Throwable t) {
            check("退化多边形采样不抛异常", false);
        }
        RegionSpec huge = RegionSpec.builder("t", "w")
                .shape(RegionSpec.Shape.CIRCLE).spread(RegionSpec.Spread.UNIFORM)
                .center(0, 0).radius(50_000, 100_000).build();
        int[] p = huge.sample(ThreadLocalRandom.current());
        check("十万半径采样不因 int 平方溢出越界",
                p != null && huge.contains(p[0], p[1]));
        RegionSpec exact = RegionSpec.builder("t", "w")
                .shape(RegionSpec.Shape.CIRCLE).spread(RegionSpec.Spread.UNIFORM)
                .center(0, 0).radius(30_000_000, 30_000_000).build();
        try {
            int[] q = exact.sample(ThreadLocalRandom.current());
            check("精确 3000 万半径不抛上下界相等异常", q != null
                    && Math.abs(q[0]) <= 30_000_000 && Math.abs(q[1]) <= 30_000_000);
        } catch (Throwable t) {
            check("精确 3000 万半径不抛上下界相等异常", false);
        }
        RegionSpec edgeCircle = RegionSpec.builder("t", "w")
                .shape(RegionSpec.Shape.CIRCLE).spread(RegionSpec.Spread.UNIFORM)
                .center(30_000_000, -30_000_000).radius(0, 30_000_000).build();
        int edgeInside = 0;
        for (int i = 0; i < 5000; i++) {
            int[] q = edgeCircle.sample(ThreadLocalRandom.current());
            if (q != null && edgeCircle.contains(q[0], q[1])) edgeInside++;
        }
        check("三千万边界偏移圆形采样自洽", edgeInside == 5000);
    }

    private static void sampleInto() {
        RegionSpec circle = RegionSpec.builder("s", "world")
                .shape(RegionSpec.Shape.CIRCLE).spread(RegionSpec.Spread.UNIFORM)
                .center(0, 0).radius(100, 2000).build();
        int[] out = new int[2];
        boolean allOk = true;
        for (int i = 0; i < 5000; i++) {
            if (!circle.sampleInto(ThreadLocalRandom.current(), out)) {
                allOk = false;
                break;
            }
            double dx = out[0];
            double dz = out[1];
            double distance = Math.sqrt(dx * dx + dz * dz);
            // 四舍五入允许 1 格边界误差，与生产调用方的 contains 复核一致。
            if (distance < 99 || distance > 2001) {
                allOk = false;
                break;
            }
        }
        check("sampleInto 复用数组且结果在区域内", allOk);
        RegionSpec degenerate = RegionSpec.builder("s", "world")
                .shape(RegionSpec.Shape.POLYGON)
                .polygon(new double[]{0, 0, 0}, new double[]{0, 100, 200}).build();
        check("sampleInto 退化多边形返回 false", !degenerate.sampleInto(ThreadLocalRandom.current(), out));
        boolean threw = false;
        try {
            circle.sampleInto(ThreadLocalRandom.current(), new int[1]);
        } catch (IllegalArgumentException expected) {
            threw = true;
        }
        check("sampleInto 数组过短明确拒绝", threw);
        RegionSpec rect = RegionSpec.builder("s", "world")
                .shape(RegionSpec.Shape.RECTANGLE).rect(10, 10, 10, 20).build();
        check("sampleInto 零宽矩形返回 false", !rect.sampleInto(ThreadLocalRandom.current(), out));
    }

    private static void biomeRules() {
        Map<String, Double> weights = new LinkedHashMap<>();
        weights.put("minecraft:plains", 4.0);
        weights.put("forest", 2.0);
        BiomeRules rules = new BiomeRules(Set.of("plains", "minecraft:forest"), weights);
        check("群系归一化放行", rules.allows("minecraft:plains") && rules.allows("forest"));
        check("群系白名单拒绝", !rules.allows("desert"));
        check("权重最大为 1.0", Math.abs(rules.acceptance("plains") - 1.0) < 1e-9);
        check("权重减半", Math.abs(rules.acceptance("forest") - 0.5) < 1e-9);
        check("未列出的群系按 1.0", Math.abs(rules.acceptance("desert") - 0.25) < 1e-9);
    }

    private static void benchmark() {
        RegionSpec circle = RegionSpec.builder("b", "w")
                .shape(RegionSpec.Shape.CIRCLE).spread(RegionSpec.Spread.UNIFORM)
                .center(0, 0).radius(1000, 7000).build();
        RegionSpec polygon = RegionSpec.builder("b", "w")
                .shape(RegionSpec.Shape.POLYGON)
                .polygon(new double[]{0, 5000, 5000, 0}, new double[]{0, 0, 5000, 5000}).build();
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        int n = 1_000_000;
        // 预热 JIT；基准取 3 轮里最快的一轮，避免 CI/压测机上的调度抖动把性能断言判红。
        for (int i = 0; i < 500_000; i++) {
            circle.sample(rnd);
            polygon.sample(rnd);
        }
        long circleBest = Long.MAX_VALUE;
        long polygonBest = Long.MAX_VALUE;
        for (int round = 0; round < 3; round++) {
            long t0 = System.nanoTime();
            for (int i = 0; i < n; i++) circle.sample(rnd);
            circleBest = Math.min(circleBest, System.nanoTime() - t0);
            t0 = System.nanoTime();
            for (int i = 0; i < n; i++) polygon.sample(rnd);
            polygonBest = Math.min(polygonBest, System.nanoTime() - t0);
        }
        System.out.printf("基准：圆形采样 %.1f 万次/秒（%.0f ns/次），多边形采样 %.1f 万次/秒（%.0f ns/次）%n",
                n / (circleBest / 1_000_000.0) / 10.0, (double) circleBest / n,
                n / (polygonBest / 1_000_000.0) / 10.0, (double) polygonBest / n);
        check("圆形采样吞吐 > 500 万次/秒（3 轮取最快）", n / (circleBest / 1_000_000_000.0) > 5_000_000);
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
