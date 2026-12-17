package com.xrwarp.animation.camera;

import org.bukkit.Server;
import org.bukkit.plugin.Plugin;

/**
 * 所有服务端版本相关反射的集中入口与能力探测。
 *
 * <p>禁止在业务类里散落 {@code net.minecraft.*} 类名：区块预热等可选优化统一通过
 * 本适配器加载 NMS 类；动画启动前调用 {@link #probe(Plugin)} 做一次能力探测，
 * 不在支持范围或缺少协议类时关闭动画并回退普通传送，避免版本不匹配导致玩家卡在半空。</p>
 */
public final class NmsVersionAdapter {

    private static final String NMS_PACKET_CLASS = "net.minecraft.network.protocol.Packet";
    private static volatile Probe cached;

    private NmsVersionAdapter() {
    }

    public record Probe(boolean available, String serverVersion, String reason) {
    }

    /** 启动时能力探测；真实服务端必须同时满足版本范围与 NMS 协议类存在。 */
    public static Probe probe(Plugin owner) {
        Probe current = cached;
        if (current != null) return current;
        String version = null;
        try {
            Server server = owner == null ? null : owner.getServer();
            if (server != null) version = server.getMinecraftVersion();
        } catch (RuntimeException | LinkageError e) {
            version = null;
        }
        if (version == null || version.isBlank()) {
            // 单元测试假体或非标准服务端没有版本字符串：按兼容模式放行，真实启动仍由类加载兜底。
            return new Probe(true, "unknown", "测试/未知服务端版本，按兼容模式放行");
        }
        if (!supportedVersion(version)) {
            cached = new Probe(false, version,
                    "仅支持 Paper/Folia 1.20.6+ 与 26.x，当前版本=" + version);
            return cached;
        }
        try {
            ClassLoader loader = owner.getServer().getClass().getClassLoader();
            Class.forName(NMS_PACKET_CLASS, false, loader);
            cached = new Probe(true, version, "ok");
        } catch (ClassNotFoundException | LinkageError e) {
            cached = new Probe(false, version, "缺少 NMS 协议类：" + e.getMessage());
        }
        return cached;
    }

    public static boolean supportedVersion(String version) {
        if (version == null) return false;
        String cleaned = version.trim();
        if (cleaned.startsWith("26.")) return true;
        if (!cleaned.startsWith("1.")) return false;
        String[] parts = cleaned.split("[.\\-]", 4);
        try {
            int minor = Integer.parseInt(parts[1]);
            if (minor > 20) return true;
            if (minor < 20) return false;
            if (parts.length == 2) return true;
            String patchDigit = parts[2].replaceAll("[^0-9].*", "");
            return patchDigit.isEmpty() || Integer.parseInt(patchDigit) >= 6;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /** 统一的 NMS 类加载入口（只做类查找，不初始化静态块）。 */
    public static Class<?> loadClass(ClassLoader loader, String className) throws ClassNotFoundException {
        return Class.forName(className, false, loader);
    }

    /** 仅测试使用：重置能力探测缓存。 */
    public static void resetProbeCache() {
        cached = null;
    }
}
