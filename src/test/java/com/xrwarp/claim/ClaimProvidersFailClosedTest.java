package com.xrwarp.claim;

import com.xrwarp.claim.provider.GriefPreventionProvider;
import com.xrwarp.claim.provider.LandsProvider;
import com.xrwarp.claim.provider.RedProtectProvider;
import com.xrwarp.claim.provider.ResidenceProvider;
import com.xrwarp.claim.provider.TownyProvider;
import com.xrwarp.claim.provider.WorldGuardProvider;
import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.Fakes;
import com.xrwarp.testutil.TestSupport;
import org.bukkit.Location;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 真实 provider 适配器在“插件启用但 API 缺失/不兼容”时必须抛异常并让 Registry 失败关闭。 */
public final class ClaimProvidersFailClosedTest {

    @BeforeAll
    static void bootstrap() {
        BukkitBootstrap.install();
    }

    @Test
    void allProviderAdaptersFailClosedWhenPluginEnabledWithoutApi() {
        Map<String, Plugin> plugins = new HashMap<>();
        for (String name : new String[]{"Lands", "Towny", "WorldGuard", "GriefPrevention",
                "Residence", "RedProtect"}) {
            plugins.put(name, Fakes.fakePlugin(name, true));
        }
        Fakes.FakeWorld fakeWorld = Fakes.world("world");
        Map<String, org.bukkit.World> worlds = new HashMap<>();
        worlds.put("world", fakeWorld.proxy());
        Runnable restore = Fakes.installServer(worlds, new HashMap<>(), plugins, null);
        try {
            Plugin owner = Fakes.fakePlugin("XrWarp", true);
            Location loc = new Location(fakeWorld.proxy(), 1, 64, 1);
            ClaimProvider[] providers = {
                    new LandsProvider(owner), new TownyProvider(owner),
                    new WorldGuardProvider(owner), new GriefPreventionProvider(owner),
                    new ResidenceProvider(owner), new RedProtectProvider(owner)
            };
            for (ClaimProvider provider : providers) {
                assertTrue(provider.installed(), provider.id() + " 已安装应被识别");
                assertFalse(provider.available(), provider.id() + " API 缺失不能算可用");
                assertThrows(RuntimeException.class, () -> provider.claimAt(loc),
                        provider.id() + " 查询必须抛异常而不是返回无领地");
            }

            ClaimRegistry registry = new ClaimRegistry(owner);
            for (ClaimProvider provider : providers) registry.register(provider);
            assertFalse(registry.hasAvailableProvider());
            // 已安装但 API 不可用的 provider 仍在 availableProviders 中，查询结果必须是 fail-closed 哨兵。
            assertEquals(providers.length, registry.availableProviders().size());
            assertEquals("__provider_error__", registry.claimAt(loc).orElseThrow().claimId());
            assertEquals("__provider_error__", registry.claimAtNonRegion(loc).orElseThrow().claimId());
        } finally {
            restore.run();
        }
    }

    @Test
    void disabledPluginsReturnEmptyInsteadOfThrowing() {
        Fakes.FakeWorld fakeWorld = Fakes.world("world");
        Map<String, org.bukkit.World> worlds = new HashMap<>();
        worlds.put("world", fakeWorld.proxy());
        Runnable restore = Fakes.installServer(worlds, new HashMap<>());
        try {
            Plugin owner = Fakes.fakePlugin("XrWarp", true);
            Location loc = new Location(fakeWorld.proxy(), 1, 64, 1);
            for (ClaimProvider provider : new ClaimProvider[]{
                    new LandsProvider(owner), new TownyProvider(owner),
                    new WorldGuardProvider(owner), new GriefPreventionProvider(owner),
                    new ResidenceProvider(owner), new RedProtectProvider(owner)}) {
                assertFalse(provider.installed());
                assertFalse(provider.available());
                assertTrue(provider.claimAt(loc).isEmpty());
            }
        } finally {
            restore.run();
        }
    }
}
