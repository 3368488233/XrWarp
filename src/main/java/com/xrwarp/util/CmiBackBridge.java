package com.xrwarp.util;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;

/**
 * CMI 的软兼容桥：只做一件事，把 CMI 的 /back 记录改回动画起点。
 *
 * <p>不编译依赖 CMI，也不修改 CMI 的 jar；只有服务端装了 CMI 时才通过反射调用
 * {@code CMIUser#setLastTeleportLocation(Location)}。没有 CMI、版本不匹配或反射失败
 * 都会安静跳过，不影响动画和传送。</p>
 *
 * <p>为什么需要它：实体相机模式下，玩家在顶点传送时事件里的 from 可能是相机位置
 * （半空），CMI 会把它记成 /back 目标。动画成功落点后覆盖为动画起点，玩家执行
 * {@code /back} 才能回到传送前的位置。</p>
 */
public final class CmiBackBridge {

    /** CMI 热重载后 Plugin 实例会变化，缓存必须按实例失效。 */
    private static volatile Cache cache;

    private CmiBackBridge() {
    }

    /**
     * 把玩家的 CMI /back 目标设置为指定位置。任何异常都吞掉，绝不因为 CMI 让动画失败。
     *
     * @param player 玩家
     * @param back   要记录的位置；会被复制，避免后续修改
     */
    public static void setBackLocation(Player player, Location back) {
        if (player == null || back == null) return;
        Plugin cmiPlugin = Bukkit.getPluginManager().getPlugin("CMI");
        if (cmiPlugin == null) return;
        Cache resolved = resolve(cmiPlugin);
        if (resolved == null) return;
        try {
            Object cmi = resolved.getInstance().invoke(null);
            Object playerManager = resolved.getPlayerManager().invoke(cmi);
            Object user = resolved.getUser().invoke(playerManager, player);
            if (user != null) {
                resolved.setLastTeleportLocation().invoke(user, back.clone());
            }
        } catch (Throwable suppressedError) {
            com.xrwarp.util.CatchLog.suppressed("CmiBackBridge", "可选兼容或清理路径", suppressedError);
            // CMI 未加载、版本变化或玩家数据未就绪：跳过，不影响主流程。
            cache = null;
        }
    }

    /**
     * 解析并缓存 CMI 的反射句柄。三个反射调用每次 RTP 都会走，缓存后避免重复
     * 查找 Method；解析失败不缓存，下一轮给 CMI 晚加载/热重载留机会。
     */
    private static Cache resolve(Plugin cmiPlugin) {
        Cache current = cache;
        if (current != null && current.plugin() == cmiPlugin) return current;
        synchronized (CmiBackBridge.class) {
            current = cache;
            if (current != null && current.plugin() == cmiPlugin) return current;
            try {
                // 插件类加载器是隔离的，必须从 CMI 自己的 PluginClassLoader 取类，
                // 用 XrWarp 的 Class.forName 在部分服务端会找不到 CMI。
                Class<?> cmiClass = Class.forName("com.Zrips.CMI.CMI", true,
                        cmiPlugin.getClass().getClassLoader());
                Method getInstance = cmiClass.getMethod("getInstance");
                Method getPlayerManager = cmiClass.getMethod("getPlayerManager");
                Object probe = getPlayerManager.invoke(getInstance.invoke(null));
                if (probe == null) return null;
                Method getUser = probe.getClass().getMethod("getUser", Player.class);
                Method setLast = getUser.getReturnType()
                        .getMethod("setLastTeleportLocation", Location.class);
                Cache built = new Cache(cmiPlugin, getInstance, getPlayerManager, getUser, setLast);
                cache = built;
                return built;
            } catch (Throwable suppressedError) {
                com.xrwarp.util.CatchLog.suppressed("CmiBackBridge", "可选兼容或清理路径", suppressedError);
                return null;
            }
        }
    }

    private record Cache(Plugin plugin, Method getInstance, Method getPlayerManager,
                         Method getUser, Method setLastTeleportLocation) {
    }
}
