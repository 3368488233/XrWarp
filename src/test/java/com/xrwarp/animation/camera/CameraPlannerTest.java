package com.xrwarp.animation.camera;

import org.junit.jupiter.api.Test;

import com.xrwarp.animation.camera.CameraPlanner;
import com.xrwarp.config.XrConfig.RtpAnimationSettings.CameraMode;

/**
 * 相机选择纯函数测试：确保装了 PacketEvents 才走包相机，没装/跨世界/到达动画时
 * 不会误用假实体，也不会破坏原有 ENTITY/PLAYER 语义。
 */
public final class CameraPlannerTest {

    private static int passed;
    private static int failed;

    @Test
    void run() {
        check("AUTO 无 PE 用真实相机", CameraPlanner.choose(
                CameraMode.AUTO, false, true, false, true, 100)
                == CameraPlanner.Choice.ENTITY);
        check("AUTO 有 PE 用包相机", CameraPlanner.choose(
                CameraMode.AUTO, true, true, false, true, 100)
                == CameraPlanner.Choice.PACKET);
        check("AUTO 目标区块未加载用玩家视角", CameraPlanner.choose(
                CameraMode.AUTO, true, true, false, false, 100)
                == CameraPlanner.Choice.PLAYER);
        check("AUTO 无 PE 远距离用玩家视角", CameraPlanner.choose(
                CameraMode.AUTO, false, true, false, true, 513)
                == CameraPlanner.Choice.PLAYER);
        check("AUTO 有 PE 万格也用包相机", CameraPlanner.choose(
                CameraMode.AUTO, true, true, false, true, 10_000)
                == CameraPlanner.Choice.PACKET);
        check("PACKET 无 PE 退回玩家视角", CameraPlanner.choose(
                CameraMode.PACKET, false, true, false, true, 100)
                == CameraPlanner.Choice.PLAYER);
        check("PACKET 有 PE 走包相机", CameraPlanner.choose(
                CameraMode.PACKET, true, true, false, true, 10_000)
                == CameraPlanner.Choice.PACKET);
        check("ENTITY 目标区块未加载放弃动画", CameraPlanner.choose(
                CameraMode.ENTITY, true, true, false, false, 100)
                == CameraPlanner.Choice.UNAVAILABLE);
        check("ENTITY 超过 512 格退回玩家视角", CameraPlanner.choose(
                CameraMode.ENTITY, true, true, false, true, 513)
                == CameraPlanner.Choice.PLAYER);
        check("ENTITY 512 格边界仍用真实相机", CameraPlanner.choose(
                CameraMode.ENTITY, true, true, false, true, 512)
                == CameraPlanner.Choice.ENTITY);
        check("到达动画强制玩家视角", CameraPlanner.choose(
                CameraMode.AUTO, true, true, true, true, 100)
                == CameraPlanner.Choice.PLAYER);
        check("跨世界强制玩家视角", CameraPlanner.choose(
                CameraMode.AUTO, true, false, false, true, 100)
                == CameraPlanner.Choice.PLAYER);
        check("null 模式按 AUTO 处理", CameraPlanner.choose(
                null, true, true, false, true, 100)
                == CameraPlanner.Choice.PACKET);

        System.out.println("通过 " + passed + " 项，失败 " + failed + " 项");
    }

    private static void check(String name, boolean condition) {
        if (!condition) {
            throw new AssertionError(name);
        }
        passed++;
        System.out.println("[通过] " + name);
    }
}