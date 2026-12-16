package com.xrwarp.claim.provider;

import com.xrwarp.model.ClaimRef;
import org.bukkit.Location;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.Optional;

/**
 * Lands 适配器，对齐官方 API（com.incredibleplugins:lands-api 7.x–9.x）：
 * LandsIntegration.of(plugin) → getArea(Location) / getLandByChunk(World,int,int)
 * → Area.getName() / getLand()。
 *
 * <p>全部反射；API 方法缺失时抛异常，由 ClaimRegistry 失败关闭，绝不把“查不了”当成“无领地”。
 * 已加载区块用 getArea，未加载区块继续尝试 getUnloadedArea，避免首登/远处 RTP 的假阴性。</p>
 */
public final class LandsProvider extends AbstractProvider {

    private volatile Object api;
    private volatile boolean resolved;
    private volatile long resolvedAt;

    public LandsProvider(Plugin plugin) {
        super(plugin, "lands", "Lands");
    }

    private Object api() {
        if (api != null) return api;
        // 失败时 30 秒后重试，兼容 Lands 晚于本插件启用/重载的情况。
        long now = System.currentTimeMillis();
        if (resolved && now - resolvedAt < 30_000L) return null;
        resolved = true;
        resolvedAt = now;
        try {
            Class<?> clazz = apiClass("me.angeschossen.lands.api.LandsIntegration");
            if (clazz == null) return null;
            Method of = clazz.getMethod("of", Plugin.class);
            api = of.invoke(null, plugin);
        } catch (Throwable t) {
            api = null;
        }
        return api;
    }

    @Override
    public boolean available() {
        return cachedAvailability(() -> super.available()
                && apiPresent("me.angeschossen.lands.api.LandsIntegration"));
    }

    @Override
    public Optional<ClaimRef> claimAt(Location location) {
        Object api = api();
        if (api == null) {
            if (super.available()) throw new IllegalStateException("Lands 已安装但 API 不可用");
            return Optional.empty();
        }

        if (!Reflect.hasMethod(api.getClass(), "getArea", 1)
                && !Reflect.hasMethod(api.getClass(), "getUnloadedArea", 1)
                && !Reflect.hasMethod(api.getClass(), "getLandByChunk", 3)
                && !Reflect.hasMethod(api.getClass(), "getLandByUnloadedChunk", 3)) {
            throw new IllegalStateException("Lands API 不兼容：缺少区域查询方法");
        }
        Object area = Reflect.callOneArg(api, location, "getArea", "getUnloadedArea");
        Object land = Reflect.invoke(area, "getLand");
        if (land == null) {
            land = Reflect.callThreeArg(api, location.getWorld(),
                    location.getBlockX() >> 4, location.getBlockZ() >> 4,
                    "getLandByChunk", "getLandByUnloadedChunk");
        }
        if (area == null && land == null) return Optional.empty();

        // 优先返回 Land 名称（Area 名称通常是 Default，不能当作领地名称）。
        Object name = Reflect.invoke(land, "getName");
        if (name == null) name = Reflect.invoke(area, "getName");
        String claimId = name == null ? "land" : String.valueOf(name);
        return Optional.of(new ClaimRef(id(), claimId));
    }
}
