package com.xrwarp.claim.provider;

import com.xrwarp.claim.ClaimProvider;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;

/** 适配器公共骨架：按插件名判断是否启用，并按目标插件类加载器解析 API。 */
public abstract class AbstractProvider implements ClaimProvider {

    protected final Plugin plugin;
    private final String id;
    private final String pluginName;

    protected AbstractProvider(Plugin plugin, String id, String pluginName) {
        this.plugin = plugin;
        this.id = id;
        this.pluginName = pluginName;
    }

    @Override
    public String id() {
        return id;
    }

    @Override
    public boolean available() {
        Plugin target = Bukkit.getPluginManager().getPlugin(pluginName);
        return target != null && target.isEnabled();
    }

    @Override
    public boolean installed() {
        // 只判断插件是否启用，不看子类 available() 里的 API 探测结果。
        Plugin target = Bukkit.getPluginManager().getPlugin(pluginName);
        return target != null && target.isEnabled();
    }

    protected Object pluginInstance() {
        return Bukkit.getPluginManager().getPlugin(pluginName);
    }

    private volatile long availabilityCheckedAt;
    private volatile boolean availabilityCached;

    /** 5 秒缓存可用性，避免每个随机候选点都做一次插件查找与 Class.forName。 */
    protected boolean cachedAvailability(java.util.function.BooleanSupplier compute) {
        long now = System.currentTimeMillis();
        if (now - availabilityCheckedAt < 5_000L) return availabilityCached;
        boolean value = compute.getAsBoolean();
        availabilityCached = value;
        availabilityCheckedAt = now;
        return value;
    }

    /**
     * 从多个插件类加载器解析 API 类。
     *
     * <p>Bukkit/Paper 的插件类加载器彼此隔离，直接 {@code Class.forName(name)}
     * 使用的是 XrWarp 自己的加载器，看不到 Lands/Towny/WorldGuard 的类。这里依次尝试：
     * 本插件、目标插件、WorldEdit（WorldGuard 的 Location 适配类在 WorldEdit 里）。</p>
     */
    protected Class<?> apiClass(String name) {
        Class<?> found = loadClass(name, getClass().getClassLoader());
        if (found != null) return found;
        Plugin target = Bukkit.getPluginManager().getPlugin(pluginName);
        if (target != null) {
            found = loadClass(name, target.getClass().getClassLoader());
            if (found != null) return found;
        }
        Plugin worldEdit = Bukkit.getPluginManager().getPlugin("WorldEdit");
        if (worldEdit != null) {
            found = loadClass(name, worldEdit.getClass().getClassLoader());
            if (found != null) return found;
        }
        return null;
    }

    private static Class<?> loadClass(String name, ClassLoader loader) {
        if (loader == null) return null;
        try {
            return Class.forName(name, false, loader);
        } catch (ClassNotFoundException | NoClassDefFoundError ignored) {
            // API 探测会依次尝试新旧版本类名，目标类不存在属于正常分支，不记告警。
            return null;
        } catch (Throwable suppressedError) {
            com.xrwarp.util.CatchLog.suppressed("AbstractProvider", "可选兼容或清理路径", suppressedError);
            return null;
        }
    }

    /** API 类是否真的可见；避免“插件在但 API 对不上”时把 provider 误报为可用。 */
    protected boolean apiPresent(String... classNames) {
        for (String name : classNames) {
            if (apiClass(name) != null) return true;
        }
        return false;
    }
}
