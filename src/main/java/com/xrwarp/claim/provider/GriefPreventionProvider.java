package com.xrwarp.claim.provider;

import com.xrwarp.model.ClaimRef;
import org.bukkit.Location;
import org.bukkit.plugin.Plugin;

import java.util.Optional;
import java.util.UUID;

/**
 * GriefPrevention 适配器：只认 claim 是否存在，不判断 owner/trusted。
 * 真实签名：GriefPrevention#dataStore（public 字段，部分版本有 getDataStore()）
 *          → DataStore#getClaimAt(Location, boolean, Claim)
 *          → Claim#getOwnerID() / getOwnerName()
 */
public final class GriefPreventionProvider extends AbstractProvider {

    public GriefPreventionProvider(Plugin plugin) {
        super(plugin, "griefprevention", "GriefPrevention");
    }

    private Object dataStore() {
        Object gp = pluginInstance();
        Object viaMethod = null;
        try {
            viaMethod = Reflect.invoke(gp, "getDataStore");
        } catch (Reflect.ReflectException ignored) {
            // 部分版本没有 getDataStore 或该方法在初始化早期抛错，退回 public 字段。
        }
        return viaMethod != null ? viaMethod : Reflect.field(gp, "dataStore");
    }

    @Override
    public boolean available() {
        return cachedAvailability(() -> super.available()
                && apiPresent("me.ryanhamshire.GriefPrevention.GriefPrevention"));
    }

    @Override
    public Optional<ClaimRef> claimAt(Location location) {
        Object dataStore = dataStore();
        if (dataStore == null) {
            if (super.available()) throw new IllegalStateException("GriefPrevention 已安装但 dataStore 不可用");
            return Optional.empty();
        }
        if (!Reflect.hasMethod(dataStore.getClass(), "getClaimAt", 3)) {
            throw new IllegalStateException("GriefPrevention API 不兼容：缺少 getClaimAt");
        }
        Object claim = Reflect.callThreeArg(dataStore, location, Boolean.FALSE, null, "getClaimAt");
        if (claim == null) return Optional.empty();
        UUID owner = Reflect.toUuid(Reflect.invoke(claim,
                "getOwnerID", "getOwnerUUID", "getOwnerId"));
        Object name = Reflect.invoke(claim, "getOwnerName");
        String claimId = name == null || name.toString().isBlank()
                ? (owner == null ? "claim" : owner.toString())
                : String.valueOf(name);
        return Optional.of(new ClaimRef(id(), claimId));
    }
}
