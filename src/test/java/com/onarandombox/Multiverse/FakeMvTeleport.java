package com.onarandombox.Multiverse;

import com.xrwarp.integration.TeleportAnimationService;
import org.bukkit.event.player.PlayerTeleportEvent;

/** 测试辅助：模拟 Multiverse 调用栈中同步派发 PlayerTeleportEvent。 */
public final class FakeMvTeleport {
    private FakeMvTeleport() {
    }

    public static void fire(TeleportAnimationService service, PlayerTeleportEvent event) {
        service.onTeleport(event);
    }
}
