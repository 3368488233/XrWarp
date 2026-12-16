package com.xrwarp.random;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 生物群系过滤与权重。
 * 键统一成不带命名空间的短名（plains、soul_sand_valley），配置写 minecraft:plains 也能识别。
 */
public final class BiomeRules {

    private final Set<String> allow;
    private final Map<String, Double> weights;
    private final double maxWeight;

    public BiomeRules(Set<String> allow, Map<String, Double> weights) {
        this.allow = new LinkedHashSet<>();
        if (allow != null) for (String key : allow) {
            String normalized = normalize(key);
            if (!normalized.isEmpty()) this.allow.add(normalized);
        }
        this.weights = new LinkedHashMap<>();
        double top = 1.0;
        if (weights == null) weights = java.util.Map.of();
        for (Map.Entry<String, Double> entry : weights.entrySet()) {
            String normalized = normalize(entry.getKey());
            double weight = entry.getValue() == null ? 1.0 : entry.getValue();
            if (normalized.isEmpty() || !Double.isFinite(weight) || weight <= 0) continue;
            this.weights.put(normalized, weight);
            top = Math.max(top, weight);
        }
        this.maxWeight = top;
    }

    public static String normalize(String key) {
        if (key == null) return "";
        String value = key.trim().toLowerCase(Locale.ROOT);
        int colon = value.indexOf(':');
        if (colon >= 0) value = value.substring(colon + 1);
        return value;
    }

    public boolean filterEnabled() {
        return !allow.isEmpty();
    }

    public boolean weightEnabled() {
        return !weights.isEmpty();
    }

    /** 是否允许该群系；未配置白名单时全部放行。 */
    public boolean allows(String biome) {
        if (allow.isEmpty()) return true;
        return allow.contains(normalize(biome));
    }

    /**
     * 权重接受概率：权重 / 最大权重。未列出的群系按 1.0 处理，
     * 这样“没配置过的群系仍然可达”，不会因为漏写而变成永久禁落。
     */
    public double acceptance(String biome) {
        if (weights.isEmpty()) return 1.0;
        Double weight = weights.get(normalize(biome));
        double value = weight == null ? 1.0 : weight;
        return Math.min(1.0, Math.max(0.0, value / maxWeight));
    }

}
