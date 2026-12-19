package com.example;

import com.xrwarp.integration.TeleportAnimationService;
import org.bukkit.event.player.PlayerTeleportEvent;

/**
 * 测试辅助：模拟任意第三方插件调用栈中同步派发 PlayerTeleportEvent。
 * 在独立线程调用，避免 JUnit 测试类自身位于 com.xrwarp 包下被来源判定识别为本插件。
 */
public final class FakeOtherTeleport {
    private FakeOtherTeleport() {
    }

    public static void fire(TeleportAnimationService service, PlayerTeleportEvent event) {
        Throwable[] failure = new Throwable[1];
        Thread thread = new Thread(() -> {
            try {
                service.onTeleport(event);
            } catch (Throwable t) {
                failure[0] = t;
            }
        }, "fake-other-teleport");
        thread.start();
        try {
            thread.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        if (failure[0] != null) {
            if (failure[0] instanceof RuntimeException runtime) throw runtime;
            throw new IllegalStateException(failure[0]);
        }
    }
}
