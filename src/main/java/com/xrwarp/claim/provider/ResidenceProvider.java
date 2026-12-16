package com.xrwarp.claim.provider;

import com.xrwarp.model.ClaimRef;
import org.bukkit.Location;
import org.bukkit.plugin.Plugin;

import java.util.Optional;
import java.util.UUID;

/** Residence 适配器：兼容老服。 */
public final class ResidenceProvider extends AbstractProvider {

    public ResidenceProvider(Plugin plugin) {
        super(plugin, "residence", "Residence");
    }

    @Override
    public boolean available() {
        return cachedAvailability(() -> super.available()
                && apiPresent("com.bekvon.bukkit.residence.Residence"));
    }

    @Override
    public Optional<ClaimRef> claimAt(Location location) {
        Object residencePlugin = pluginInstance();
        Object manager = Reflect.invoke(residencePlugin, "getResidenceManager");
        if (manager == null) {
            if (super.available()) throw new IllegalStateException("Residence 已安装但 ResidenceManager 不可用");
            return Optional.empty();
        }
        if (!Reflect.hasMethod(manager.getClass(), "getResidence", 1)) {
            throw new IllegalStateException("Residence API 不兼容：缺少 getResidence");
        }
        Object residence = Reflect.callOneArg(manager, location, "getResidence");
        if (residence == null) return Optional.empty();
        UUID owner = Reflect.toUuid(Reflect.invoke(residence, "getOwnerUUID"));
        Object rawName = Reflect.invoke(residence, "getName");
        String name = rawName == null ? "residence" : String.valueOf(rawName);
        return Optional.of(new ClaimRef(id(), name + (owner == null ? "" : ":" + owner)));
    }
}
