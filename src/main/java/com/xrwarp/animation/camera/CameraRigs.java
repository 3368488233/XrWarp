package com.xrwarp.animation.camera;

import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * PacketEvents 软依赖入口。XrWarp 不把 PacketEvents 写进编译期依赖，也不要求安装：
 *
 * <ul>
 *   <li>没装 PacketEvents：{@link #available(Plugin)} 为 false，动画走原有真实相机/玩家视角；</li>
 *   <li>装了 PacketEvents：用反射读取它的 API 和包类，创建只属于该玩家的客户端假相机；</li>
 *   <li>PacketEvents 版本不匹配或 API 未就绪：创建失败自动回退，不影响传送。</li>
 * </ul>
 *
 * <p>反射只在创建相机时做一次类/构造器查找，之后每 tick 复用 Method 对象；
 * 不在动画热路径上反复 Class.forName。</p>
 */
public final class CameraRigs {

    private static final String PLUGIN_NAME = "packetevents";
    private static final String API_CLASS = "com.github.retrooper.packetevents.PacketEvents";

    private CameraRigs() {
    }

    /** PacketEvents 是否已安装、已启用，并且能看到 API 类。 */
    public static boolean available(Plugin owner) {
        return packetEvents(owner) != null;
    }

    /** 供状态命令显示；没有安装时返回“未安装”。 */
    @SuppressWarnings("deprecation") // 1.20.6 API 没有统一的插件版本读取口，getDescription 仍可用。
    public static String status(Plugin owner) {
        Plugin packetEvents = packetEvents(owner);
        if (packetEvents == null) return "未安装";
        return "可用（PacketEvents " + packetEvents.getDescription().getVersion() + "）";
    }

    /**
     * 创建包相机。返回 null 表示当前不可用，调用方必须回退到原有相机/玩家视角。
     * 这里不抛异常：PacketEvents 的 API 可能还没初始化（软依赖加载顺序、重载）。
     */
    public static CameraRig create(Player player, Plugin owner, Logger logger) {
        Plugin packetEvents = packetEvents(owner);
        if (packetEvents == null || player == null) return null;
        try {
            return new PacketCameraRig(player, packetEvents);
        } catch (Throwable t) {
            if (logger != null) {
                logger.log(Level.FINE, "PacketEvents 包相机不可用，回退真实相机/玩家视角", t);
            }
            return null;
        }
    }

    /**
     * 创建纯 HUD 遮罩；PacketEvents 不可用时返回 null。调用方必须在动画结束/中止时 stop。
     * 它不生成实体、不改服务端游戏模式，只让客户端短暂以旁观视角渲染。
     */
    public static HudMask createHudMask(Player player, Plugin owner, Logger logger) {
        Plugin packetEvents = packetEvents(owner);
        if (packetEvents == null || player == null) return null;
        try {
            PacketHudMask mask = new PacketHudMask(player, packetEvents);
            return mask.start() ? mask : null;
        } catch (Throwable t) {
            if (logger != null) {
                logger.log(Level.FINE, "PacketEvents HUD 遮罩不可用，保留原画面", t);
            }
            return null;
        }
    }

    private static Plugin packetEvents(Plugin owner) {
        if (owner == null) return null;
        Plugin packetEvents = owner.getServer().getPluginManager().getPlugin(PLUGIN_NAME);
        if (packetEvents == null) {
            packetEvents = owner.getServer().getPluginManager().getPlugin("PacketEvents");
        }
        if (packetEvents == null || !packetEvents.isEnabled()) return null;
        try {
            Class.forName(API_CLASS, false, packetEvents.getClass().getClassLoader());
            return packetEvents;
        } catch (Throwable suppressedError) {
            com.xrwarp.util.CatchLog.suppressed("CameraRigs", "可选兼容或清理路径", suppressedError);
            return null;
        }
    }
}
