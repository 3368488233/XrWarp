package com.xrwarp.animation.camera;

import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/** PacketEvents 实现的 HUD 遮罩；PacketCameraRig 只负责发客户端游戏模式包。 */
final class PacketHudMask implements HudMask {
    private final PacketCameraRig rig;
    private boolean started;

    PacketHudMask(Player player, Plugin packetEvents) throws Exception {
        this.rig = new PacketCameraRig(player, packetEvents);
    }

    boolean start() {
        started = rig.startHudOnly();
        return started;
    }

    @Override
    public void stop() {
        if (!started) return;
        started = false;
        rig.stop();
    }
}
