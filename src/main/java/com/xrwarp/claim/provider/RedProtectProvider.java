package com.xrwarp.claim.provider;

import com.xrwarp.model.ClaimRef;
import org.bukkit.Location;
import org.bukkit.plugin.Plugin;

import java.util.Optional;

/** RedProtect 适配器：兼容老服。 */
public final class RedProtectProvider extends AbstractProvider {

    public RedProtectProvider(Plugin plugin) {
        super(plugin, "redprotect", "RedProtect");
    }

    @Override
    public boolean available() {
        return cachedAvailability(() -> super.available()
                && apiPresent("br.net.woodlandking.redprotect.RedProtect"));
    }

    @Override
    public Optional<ClaimRef> claimAt(Location location) {
        Object redProtect = pluginInstance();
        Object manager = Reflect.invoke(redProtect, "getRegionManager");
        if (manager == null) {
            if (super.available()) throw new IllegalStateException("RedProtect 已安装但 RegionManager 不可用");
            return Optional.empty();
        }
        if (!Reflect.hasMethod(manager.getClass(), "getRegion", 1)) {
            throw new IllegalStateException("RedProtect API 不兼容：缺少 getRegion");
        }
        Object region = Reflect.callOneArg(manager, location, "getRegion");
        if (region == null) return Optional.empty();
        Object rawName = Reflect.invoke(region, "getName");
        String name = rawName == null ? "region" : String.valueOf(rawName);
        return Optional.of(new ClaimRef(id(), name));
    }
}
