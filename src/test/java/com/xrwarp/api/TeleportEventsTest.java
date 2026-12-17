package com.xrwarp.api;

import com.xrwarp.testutil.BukkitBootstrap;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 传送公开事件：取消标记、目标副本隔离与 HandlerList 契约。 */
public final class TeleportEventsTest {

    @BeforeAll
    static void bootstrap() {
        // 代理 Player 会触发 PotionEffectType/Registry 初始化，必须先安装 Bukkit 引导桩。
        BukkitBootstrap.install();
    }

    @Test
    void preEventProtectsTargetAndIsCancellable() {
        Player player = (Player) Proxy.newProxyInstance(Player.class.getClassLoader(),
                new Class<?>[]{Player.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getName" -> "Tester";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> null;
                });
        Location target = new Location(null, 10.5, 64.0, -20.5, 45f, 10f);
        XrWarpPreTeleportEvent event = new XrWarpPreTeleportEvent(player, target, "world", "主世界");
        assertSame(player, event.getPlayer());
        assertEquals("world", event.getRegionId());
        assertEquals("主世界", event.getDisplayName());
        assertFalse(event.isCancelled());
        event.setCancelled(true);
        assertTrue(event.isCancelled());
        assertNotSame(target, event.getTarget());
        Location copy = event.getTarget();
        copy.setX(999);
        assertEquals(10.5, event.getTarget().getX(), "监听器修改副本不能污染事件内部坐标");
        assertSame(XrWarpPreTeleportEvent.getHandlerList(), event.getHandlers());

        XrWarpPreTeleportEvent empty = new XrWarpPreTeleportEvent(player, null, null, null);
        assertNull(empty.getTarget());
        assertNull(empty.getRegionId());
    }

    @Test
    void postEventIsReadOnlySnapshot() {
        Player player = (Player) Proxy.newProxyInstance(Player.class.getClassLoader(),
                new Class<?>[]{Player.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> null;
                });
        Location loc = new Location(null, 1, 2, 3);
        XrWarpPostTeleportEvent event = new XrWarpPostTeleportEvent(player, loc, "r", "区域");
        loc.setY(99);
        assertEquals(2, event.getLocation().getY(), "构造时复制坐标");
        event.getLocation().setZ(100);
        assertEquals(3, event.getLocation().getZ(), "每次读取返回独立副本");
        assertSame(XrWarpPostTeleportEvent.getHandlerList(), event.getHandlers());
        XrWarpPostTeleportEvent empty = new XrWarpPostTeleportEvent(null, null, null, null);
        assertNull(empty.getLocation());
    }
}
