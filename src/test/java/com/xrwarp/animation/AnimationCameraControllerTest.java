package com.xrwarp.animation;

import com.xrwarp.config.XrConfig;
import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.Fakes;
import com.xrwarp.testutil.TestSupport;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 相机生命周期编排测试：玩家视角、实体盔甲架相机、顶点放置与清理。 */
public final class AnimationCameraControllerTest {

    private static final Logger LOG = Logger.getLogger("XrWarpCameraTest");

    @BeforeAll
    static void bootstrap() {
        BukkitBootstrap.install();
    }

    @Test
    void playerViewMoveAndEntityFallback() {
        Fx f = fixture("AUTO");
        Fakes.FakePlayer player = f.player(0.5, 80, 0.5, 30f, 5f);
        AnimationSession animation = f.session(player, 10.5, 80, 10.5);
        AnimationCameraController controller = f.controller();

        // AUTO + 世界生成相机返回 null → 回退玩家视角，继续动画。
        assertTrue(controller.startEntityCamera(animation));
        assertFalse(animation.entityMode);
        assertNull(animation.camera);
        assertTrue(player.allowFlight);
        assertTrue(player.flying);
        assertEquals(GameMode.SURVIVAL, player.gameMode);

        controller.moveAt(animation, f.world.proxy(), 3.5, 90, 4.5, 45f, 20f);
        assertEquals(3.5, player.location.getX(), 1e-9);
        assertEquals(90.0, player.location.getY(), 1e-9);
        assertEquals(4.5, player.location.getZ(), 1e-9);
        assertEquals(45f, player.location.getYaw(), 1e-4);
        assertEquals(20f, player.location.getPitch(), 1e-4);

        // 玩家视角顶点直接放到落点正上方。
        controller.positionAtApex(animation, 60f, 55f);
        double apexY = 80 + animation.totalHeight;
        assertEquals(10.5, player.location.getX(), 1e-9);
        assertEquals(apexY, player.location.getY(), 1e-9);
        assertEquals(10.5, player.location.getZ(), 1e-9);

        // 音效/清理/重复清理都不抛异常。
        controller.playSound(animation, true);
        controller.playSound(animation, false);
        controller.cleanupCamera(animation);
        controller.cleanupCamera(animation);

        // lock-view=true 时首帧俯仰来自起飞前真实角度（起飞下压）；视角使用固定 anchor yaw。
        assertEquals(30f, controller.viewYaw(animation), 1e-4);
        assertEquals(5f, controller.startPitch(animation), 1e-4);
    }

    @Test
    void entityCameraSpawnsMovesToApexAndCleansUp() {
        Fx f = fixture("ENTITY");
        Fakes.FakePlayer player = f.player(0.5, 80, 0.5, 10f, 4f);
        AnimationSession animation = f.session(player, 20.5, 80, 30.5);
        Fakes.FakeArmorStand stand = new Fakes.FakeArmorStand(f.world.proxy());
        f.world.spawned = stand.proxy();
        player.gameMode = GameMode.SPECTATOR;
        AnimationCameraController controller = f.controller();

        assertTrue(controller.startEntityCamera(animation));
        assertTrue(animation.entityMode);
        assertSame(stand.proxy(), animation.camera);
        assertEquals(GameMode.SPECTATOR, player.gameMode);
        assertSame(stand.proxy(), player.spectatorTarget);

        controller.moveAt(animation, f.world.proxy(), 2.5, 95, 3.5, 90f, 30f);
        assertEquals(1, stand.teleports);
        assertEquals(2.5, stand.location.getX(), 1e-9);
        assertEquals(95 + 1.62 - stand.eyeHeight, stand.location.getY(), 1e-9);
        assertEquals(3.5, stand.location.getZ(), 1e-9);
        assertSame(stand.location.getWorld(), player.location.getWorld());

        controller.positionAtApex(animation, 70f, 50f);
        assertEquals(20.5, stand.location.getX(), 1e-9);
        assertEquals(20.5, player.location.getX(), 1e-9);
        assertEquals(80 + animation.totalHeight + 1.62 - stand.eyeHeight,
                player.location.getY(), 1e-9);
        assertSame(stand.proxy(), player.spectatorTarget);
        assertTrue(player.noPhysics);
        assertFalse(player.gravity);
        assertEquals(70f, stand.location.getYaw(), 1e-4);

        controller.cleanupCamera(animation);
        assertNull(player.spectatorTarget);
        assertNull(animation.camera);
        assertTrue(stand.removed);
    }

    @Test
    void explicitEntityModeFailsClosedWhenCameraCannotSpawn() {
        Fx f = fixture("ENTITY");
        Fakes.FakePlayer player = f.player(0.5, 80, 0.5, 0f, 0f);
        AnimationSession animation = f.session(player, 10.5, 80, 10.5);
        Fakes.FakeArmorStand stand = new Fakes.FakeArmorStand(f.world.proxy());
        stand.removed = true; // spawn 返回无效实体也视为不可用
        f.world.spawned = stand.proxy();
        AnimationCameraController controller = f.controller();
        assertFalse(controller.startEntityCamera(animation));
        assertFalse(animation.entityMode);
        assertNull(animation.camera);
    }

    private static Fx fixture(String cameraMode) {
        Path folder = Fakes.tempFolder();
        var yaml = TestSupport.defaultYaml();
        yaml.set("rtp.animation.camera-mode", cameraMode);
        Plugin plugin = Fakes.plugin(folder, yaml);
        XrConfig config = new XrConfig(plugin);
        Fakes.FakeWorld world = Fakes.world("world");
        return new Fx(plugin, config, world);
    }

    private static final class Fx {
        final Plugin plugin;
        final XrConfig config;
        final Fakes.FakeWorld world;

        Fx(Plugin plugin, XrConfig config, Fakes.FakeWorld world) {
            this.plugin = plugin;
            this.config = config;
            this.world = world;
        }

        Fakes.FakePlayer player(double x, double y, double z, float yaw, float pitch) {
            return new Fakes.FakePlayer(UUID.randomUUID(), "CamTester", world.proxy(),
                    x, y, z, yaw, pitch);
        }

        AnimationSession session(Fakes.FakePlayer player, double dx, double dy, double dz) {
            Location anchor = player.location.clone();
            Location destination = new Location(world.proxy(), dx, dy, dz, 0f, 0f);
            return new AnimationSession(player.proxy(), destination, anchor,
                    config.rtpAnimation(), null, 1.62, true, true, false);
        }

        AnimationCameraController controller() {
            return new AnimationCameraController(plugin, LOG,
                    new AnimationStateRecovery(null, LOG));
        }
    }
}