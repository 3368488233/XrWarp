package com.xrwarp.claim.provider;

import com.xrwarp.model.ClaimRef;
import org.bukkit.Location;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.Optional;

/**
 * Towny 适配器：TownyAPI#getTownBlock(Location) → TownBlock#getTown()
 * → Town#getName()（继承自 TownyObject）。
 * 不判断玩家是否属于城镇：随机落点只要落在城镇 claim 内就拒绝。
 */
public final class TownyProvider extends AbstractProvider {

    private volatile Object api;
    private volatile long apiCheckedAt;

    public TownyProvider(Plugin plugin) {
        super(plugin, "towny", "Towny");
    }

    private Object api() {
        if (api != null) return api;
        long now = System.currentTimeMillis();
        if (now - apiCheckedAt < 30_000L) return null;
        apiCheckedAt = now;
        try {
            Class<?> clazz = apiClass("com.palmergames.bukkit.towny.TownyAPI");
            if (clazz == null) return null;
            Method method = clazz.getMethod("getInstance");
            api = method.invoke(null);
        } catch (Throwable suppressedError) {
            com.xrwarp.util.CatchLog.suppressed("TownyProvider", "可选兼容或清理路径", suppressedError);
            // API 未就绪时下一轮重试
        }
        return api;
    }

    @Override
    public boolean available() {
        return cachedAvailability(() -> super.available()
                && apiPresent("com.palmergames.bukkit.towny.TownyAPI"));
    }

    @Override
    public Optional<ClaimRef> claimAt(Location location) {
        Object api = api();
        if (api == null) {
            if (super.available()) throw new IllegalStateException("Towny 已安装但 API 不可用");
            return Optional.empty();
        }
        if (!Reflect.hasMethod(api.getClass(), "getTownBlock", 1)) {
            throw new IllegalStateException("Towny API 不兼容：缺少 getTownBlock");
        }
        Object townBlock = Reflect.callOneArg(api, location, "getTownBlock");
        Object town = Reflect.invoke(townBlock, "getTown");
        if (town == null) return Optional.empty();
        Object name = Reflect.invoke(town, "getName");
        String claimId = name == null ? "town" : String.valueOf(name);
        return Optional.of(new ClaimRef(id(), claimId));
    }
}
