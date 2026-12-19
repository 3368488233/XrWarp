package com.Zrips.CMI;

import com.xrwarp.integration.TeleportAnimationService;
import org.bukkit.event.player.PlayerTeleportEvent;

/** 测试辅助：模拟 CMI 调用栈中同步派发 PlayerTeleportEvent。 */
public final class FakeCmiTeleport {
    private FakeCmiTeleport() {
    }

    public static void fire(TeleportAnimationService service, PlayerTeleportEvent event) {
        service.onTeleport(event);
    }
}
