package com.xrwarp.module;

import com.xrwarp.config.XrConfig;
import com.xrwarp.model.SearchTicket;
import com.xrwarp.scheduler.SchedulerAdapter;
import com.xrwarp.store.Database;
import com.xrwarp.store.WorldVisitStore;
import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.Fakes;
import com.xrwarp.testutil.TestSupport;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 按世界首次进入编排：每玩家每世界一次、真实传送成功才 DONE、失败/退出/关服释放认领可重试、
 * 跨服 PENDING 不重复传送、与全服首登落点协同不二次传送。
 */
@SuppressWarnings("deprecation")
public final class WorldFirstEntryServiceTest {

    private static final Logger LOG = Logger.getLogger("WorldFirstEntryServiceTest");
    private static boolean bootstrapped;

    @BeforeAll
    static void bootstrap() {
        BukkitBootstrap.install();
        bootstrapped = true;
    }

    @BeforeEach
    void quiet() {
        LOG.setLevel(Level.OFF);
    }

    @AfterEach
    void resetMessages() {
        com.xrwarp.util.Messages.configure(com.xrwarp.util.Messages.Settings.defaults(), Map.of());
    }

    @Test
    void configuredWorldExistingPlayerTeleportsOnceAndPersistsAcrossRejoinAndOtherServer() {
        Harness h = new Harness();
        try {
            UUID id = UUID.randomUUID();
            Fakes.FakePlayer player = h.player(id, h.world, 10, 64, 10);
            h.world.chunkLoaded = false;
            h.responder.set(() -> CompletableFuture.completedFuture(holder("world", 123, 80, -456)));
            h.service.onJoin(new PlayerJoinEvent(player.proxy(), Component.empty()));
            h.scheduler.advanceTicks(2);
            assertTrue(h.await(() -> h.sourceCalls.get() == 1), "进入已配置世界应触发一次安全点搜索");
            assertTrue(h.await(() -> player.teleports == 1), "搜索完成后应真实传送一次");
            assertTrue(h.await(() -> h.store.visited(id, "world")), "真实传送成功后才写 DONE");
            assertEquals("first-entry:world", h.regions.get(0));
            assertEquals(3000L, h.timeouts.get(0));
            assertEquals("world", player.getWorld().getName());
            assertEquals(123, player.getLocation().getX(), 1e-9);
            assertEquals(-456, player.getLocation().getZ(), 1e-9);
            assertTrue(player.messages.stream().anyMatch(m -> m.contains("第一次来到这个世界")));

            // 退出后重进同一世界：本地缓存 + 数据库 DONE 双重阻止重复传送。
            h.service.onQuit(new PlayerQuitEvent(player.proxy(), Component.empty()));
            h.service.onJoin(new PlayerJoinEvent(player.proxy(), Component.empty()));
            h.scheduler.advanceTicks(4);
            assertEquals(1, h.sourceCalls.get(), "已访问过该世界的玩家重进不能再次触发");
            assertEquals(1, player.teleports);

            // 模拟另一台服务器/重启后的全新服务实例：只靠共享库 DONE 阻止重复触发。
            WorldFirstEntryService otherServer = new WorldFirstEntryService(
                    h.plugin, h.config, h.store, null, h.scheduler, h.source);
            try {
                Fakes.FakePlayer relog = h.player(id, h.world, 0, 64, 0);
                otherServer.onJoin(new PlayerJoinEvent(relog.proxy(), Component.empty()));
                h.scheduler.advanceTicks(4);
                assertEquals(1, h.sourceCalls.get(), "数据库 DONE 必须阻止其他节点重复传送");
                assertEquals(0, relog.teleports);
            } finally {
                otherServer.shutdown();
            }
        } finally {
            h.close();
        }
    }

    @Test
    void eachWorldHasIndependentOnceRecordAndUnconfiguredWorldDoesNothing() {
        Harness h = new Harness();
        try {
            UUID id = UUID.randomUUID();
            Fakes.FakePlayer player = h.player(id, h.world, 0, 64, 0);
            h.responder.set(() -> CompletableFuture.completedFuture(holder(player.getWorld().getName(),
                    player.getWorld().getName().equals("world") ? 111 : 222, 80, -333)));
            h.service.onJoin(new PlayerJoinEvent(player.proxy(), Component.empty()));
            h.scheduler.advanceTicks(2);
            assertTrue(h.await(() -> h.sourceCalls.get() == 1));
            assertTrue(h.await(() -> h.store.visited(id, "world")));
            assertEquals(1, player.teleports);

            // 传送到下界（PlayerChangedWorldEvent）：下界自己的首次进入独立触发。
            h.moveTo(player, h.nether);
            h.service.onWorldChange(new PlayerChangedWorldEvent(player.proxy(), h.world.proxy()));
            h.scheduler.advanceTicks(1);
            assertTrue(h.await(() -> h.sourceCalls.get() == 2));
            assertTrue(h.await(() -> h.store.visited(id, "world_nether")));
            assertEquals(2, player.teleports);
            assertEquals("world_nether", player.getWorld().getName());
            assertEquals(222, player.getLocation().getX(), 1e-9);
            assertFalse(h.store.visited(id, "world_the_end"), "未进入的末地不能被标记");

            // 再次从下界回到主世界：两个世界都已访问，都不再触发。
            h.moveTo(player, h.world);
            h.service.onWorldChange(new PlayerChangedWorldEvent(player.proxy(), h.nether.proxy()));
            h.scheduler.advanceTicks(4);
            assertEquals(2, h.sourceCalls.get());
            assertEquals(2, player.teleports);

            // 未配置的世界（lobby）切进去不触发、不写记录。
            Fakes.FakeWorld lobby = h.lobby;
            h.moveTo(player, lobby);
            h.service.onWorldChange(new PlayerChangedWorldEvent(player.proxy(), h.world.proxy()));
            h.scheduler.advanceTicks(4);
            assertEquals(2, h.sourceCalls.get());
            assertEquals(2, player.teleports);
            assertEquals("", h.store.visitState(id, "lobby"));
        } finally {
            h.close();
        }
    }

    @Test
    void teleportFailureDoesNotWriteDoneAndNextEntryRetries() {
        Harness h = new Harness();
        try {
            UUID id = UUID.randomUUID();
            Fakes.FakePlayer player = h.player(id, h.world, 0, 64, 0);
            player.teleportSuccess = false;
            player.teleportAsyncSuccess = false;
            h.responder.set(() -> CompletableFuture.completedFuture(holder("world", 400, 80, 500)));
            h.service.onJoin(new PlayerJoinEvent(player.proxy(), Component.empty()));
            h.scheduler.advanceTicks(2);
            assertTrue(h.await(() -> h.sourceCalls.get() == 1));
            assertTrue(h.await(() -> h.store.visitState(id, "world").isEmpty()),
                    "传送失败后必须释放 PENDING，不能留下永久认领");
            assertEquals(1, player.teleports, "确实尝试过传送");
            assertEquals(0, player.getLocation().getX(), 1e-9, "传送失败时玩家不应被记成到达随机点");
            assertFalse(h.store.visited(id, "world"));
            assertTrue(player.messages.isEmpty(), "失败不能发送成功文案");

            player.teleportSuccess = true;
            player.teleportAsyncSuccess = true;
            h.responder.set(() -> CompletableFuture.completedFuture(holder("world", 600, 80, -700)));
            h.service.onJoin(new PlayerJoinEvent(player.proxy(), Component.empty()));
            h.scheduler.advanceTicks(2);
            assertTrue(h.await(() -> h.sourceCalls.get() == 2));
            assertTrue(h.await(() -> h.store.visited(id, "world")));
            assertEquals(2, player.teleports);
            assertEquals(600, player.getLocation().getX(), 1e-9);
            assertTrue(player.messages.stream().anyMatch(m -> m.contains("第一次来到这个世界")));
        } finally {
            h.close();
        }
    }

    @Test
    void noSafeSpotOrOutOfRegionRetriesThenReleasesForLaterEntry() {
        Harness h = new Harness();
        try {
            UUID id = UUID.randomUUID();
            Fakes.FakePlayer player = h.player(id, h.world, 0, 64, 0);
            // 第一次返回 null，第二次返回越界坐标（超出 10000×10000 square）：两次都无效后释放。
            AtomicInteger phase = new AtomicInteger();
            h.responder.set(() -> {
                int n = phase.incrementAndGet();
                if (n == 1) return CompletableFuture.completedFuture(null);
                return CompletableFuture.completedFuture(holder("world", 6000, 80, 0));
            });
            h.service.onJoin(new PlayerJoinEvent(player.proxy(), Component.empty()));
            h.scheduler.advanceTicks(2);
            assertTrue(h.await(() -> h.sourceCalls.get() == 1));
            h.scheduler.advanceTicks(2);
            assertTrue(h.await(() -> h.sourceCalls.get() == 2), "无安全点应自动重试一次");
            assertTrue(h.await(() -> h.store.visitState(id, "world").isEmpty()),
                    "两次失败后必须释放 PENDING");
            assertEquals(0, player.teleports);
            assertFalse(h.store.visited(id, "world"));
            assertTrue(player.messages.isEmpty());

            h.responder.set(() -> CompletableFuture.completedFuture(holder("world", -800, 80, 900)));
            h.service.onJoin(new PlayerJoinEvent(player.proxy(), Component.empty()));
            h.scheduler.advanceTicks(2);
            assertTrue(h.await(() -> h.sourceCalls.get() == 3), "释放后下一次进入应可重试成功");
            assertTrue(h.await(() -> h.store.visited(id, "world")));
            assertEquals(1, player.teleports);
        } finally {
            h.close();
        }
    }

    @Test
    void quitMidSearchReleasesClaimAndIgnoresLateCompletion() {
        Harness h = new Harness();
        try {
            UUID id = UUID.randomUUID();
            Fakes.FakePlayer player = h.player(id, h.world, 0, 64, 0);
            AtomicReference<CompletableFuture<SearchTicket.LocationHolder>> held = new AtomicReference<>();
            h.responder.set(() -> {
                CompletableFuture<SearchTicket.LocationHolder> future = new CompletableFuture<>();
                held.set(future);
                return future;
            });
            h.service.onJoin(new PlayerJoinEvent(player.proxy(), Component.empty()));
            h.scheduler.advanceTicks(2);
            assertTrue(h.await(() -> h.sourceCalls.get() == 1));
            assertTrue(h.await(() -> "PENDING".equals(h.store.visitState(id, "world"))));

            h.service.onQuit(new PlayerQuitEvent(player.proxy(), Component.empty()));
            assertTrue(h.await(() -> h.store.visitState(id, "world").isEmpty()),
                    "退出时进行中的认领必须释放");
            held.get().complete(holder("world", 321, 80, -654));
            h.scheduler.advanceTicks(4);
            assertEquals(0, player.teleports, "退出后迟到的搜索结果绝不能传送玩家");
            assertFalse(h.store.visited(id, "world"));
            assertTrue(player.messages.isEmpty());

            h.responder.set(() -> CompletableFuture.completedFuture(holder("world", 555, 80, 666)));
            h.service.onJoin(new PlayerJoinEvent(player.proxy(), Component.empty()));
            h.scheduler.advanceTicks(2);
            assertTrue(h.await(() -> h.sourceCalls.get() == 2));
            assertTrue(h.await(() -> h.store.visited(id, "world")));
            assertEquals(1, player.teleports);
        } finally {
            h.close();
        }
    }

    @Test
    void worldChangeAndReloadCancelActiveAttemptsAndReleaseClaims() {
        Harness h = new Harness();
        try {
            UUID id = UUID.randomUUID();
            Fakes.FakePlayer player = h.player(id, h.world, 0, 64, 0);
            AtomicReference<CompletableFuture<SearchTicket.LocationHolder>> held = new AtomicReference<>();
            h.responder.set(() -> {
                CompletableFuture<SearchTicket.LocationHolder> future = new CompletableFuture<>();
                held.set(future);
                return future;
            });
            h.service.onJoin(new PlayerJoinEvent(player.proxy(), Component.empty()));
            h.scheduler.advanceTicks(2);
            assertTrue(h.await(() -> h.sourceCalls.get() == 1));
            assertTrue(h.await(() -> "PENDING".equals(h.store.visitState(id, "world"))));

            // 切世界事件替换旧尝试：旧认领释放，旧搜索完成也不能再传送。
            h.moveTo(player, h.nether);
            h.service.onWorldChange(new PlayerChangedWorldEvent(player.proxy(), h.world.proxy()));
            assertTrue(h.await(() -> h.store.visitState(id, "world").isEmpty()));
            held.get().complete(holder("world", 100, 80, 100));
            h.scheduler.advanceTicks(2);
            assertEquals(0, player.teleports);
            // 新世界开始搜索后 reload 取消并释放 PENDING。
            assertTrue(h.await(() -> h.sourceCalls.get() == 2), "进入下界应开始新的独立搜索");
            assertTrue(h.await(() -> "PENDING".equals(h.store.visitState(id, "world_nether"))));
            h.service.reload();
            assertTrue(h.await(() -> h.store.visitState(id, "world_nether").isEmpty()),
                    "reload 必须取消旧配置下的尝试并释放认领");
            held.get().complete(holder("world_nether", 200, 80, 200));
            h.scheduler.advanceTicks(4);
            assertEquals(0, player.teleports);
            assertFalse(h.store.visited(id, "world_nether"));
        } finally {
            h.close();
        }
    }

    @Test
    void leavingToUnconfiguredWorldCancelsActiveClaimAndIgnoresLateResult() throws Exception {
        Harness h = new Harness();
        try {
            UUID id = UUID.randomUUID();
            Fakes.FakePlayer player = h.player(id, h.world, 0, 64, 0);
            AtomicReference<CompletableFuture<SearchTicket.LocationHolder>> held = new AtomicReference<>();
            h.responder.set(() -> {
                CompletableFuture<SearchTicket.LocationHolder> future = new CompletableFuture<>();
                held.set(future);
                return future;
            });
            h.service.onJoin(new PlayerJoinEvent(player.proxy(), Component.empty()));
            h.scheduler.advanceTicks(2);
            assertTrue(h.await(() -> h.sourceCalls.get() == 1));
            assertTrue(h.await(() -> "PENDING".equals(h.store.visitState(id, "world"))));

            // 进入未配置的 lobby 也必须立即取消原尝试并释放认领，不能等过期或退出。
            h.moveTo(player, h.lobby);
            h.service.onWorldChange(new PlayerChangedWorldEvent(player.proxy(), h.world.proxy()));
            assertTrue(h.await(() -> h.store.visitState(id, "world").isEmpty()),
                    "离开已配置世界到未配置世界时必须释放 PENDING");
            held.get().complete(holder("world", 321, 80, -654));
            h.scheduler.advanceTicks(4);
            assertEquals(0, player.teleports, "离开世界后迟到的搜索结果绝不能传送玩家");
            assertFalse(h.store.visited(id, "world"));

            h.responder.set(() -> CompletableFuture.completedFuture(holder("world", 700, 80, -700)));
            h.moveTo(player, h.world);
            h.service.onWorldChange(new PlayerChangedWorldEvent(player.proxy(), h.lobby.proxy()));
            h.scheduler.advanceTicks(1);
            assertTrue(h.await(() -> h.sourceCalls.get() == 2));
            assertTrue(h.await(() -> h.store.visited(id, "world")));
            assertEquals(1, player.teleports);
            assertEquals(700, player.getLocation().getX(), 1e-9);
        } finally {
            h.close();
        }
    }

    @Test
    void quitDuringAsyncTeleportDefersReleaseAndRecordsDoneOnlyAfterAcceptedTeleport() throws Exception {
        Harness h = new Harness();
        try {
            UUID id = UUID.randomUUID();
            Fakes.FakePlayer player = h.player(id, h.world, 0, 64, 0);
            player.holdTeleportAsync = true;
            h.responder.set(() -> CompletableFuture.completedFuture(holder("world", 250, 80, -250)));
            h.service.onJoin(new PlayerJoinEvent(player.proxy(), Component.empty()));
            h.scheduler.advanceTicks(2);
            assertTrue(h.await(() -> player.pendingTeleportAsync != null), "应已发起异步传送");
            assertTrue(h.await(() -> "PENDING".equals(h.store.visitState(id, "world"))));

            // 传送在途时退出：不能提前释放认领，否则传送成功与重进重试会撞车。
            h.service.onQuit(new PlayerQuitEvent(player.proxy(), Component.empty()));
            Thread.sleep(120);
            assertEquals("PENDING", h.store.visitState(id, "world"),
                    "teleportAsync 在途时退出必须暂缓释放认领");
            player.online = false;
            player.pendingTeleportAsync.complete(true);
            h.scheduler.advanceTicks(4);
            assertTrue(h.await(() -> h.store.visited(id, "world")),
                    "已确认成功的传送即使玩家随后离线也必须写 DONE 防重复");
            assertTrue(player.messages.isEmpty(), "离线/取消后不能再发成功文案");
            assertFalse(h.store.visitState(id, "world").isEmpty());
        } finally {
            h.close();
        }
    }

    @Test
    void worldChangeDuringPendingTeleportSettlesOldAttemptWithoutClaimLeak() throws Exception {
        Harness h = new Harness();
        try {
            UUID id = UUID.randomUUID();
            Fakes.FakePlayer player = h.player(id, h.world, 0, 64, 0);
            player.holdTeleportAsync = true;
            h.responder.set(() -> CompletableFuture.completedFuture(holder("world", 120, 80, 130)));
            h.service.onJoin(new PlayerJoinEvent(player.proxy(), Component.empty()));
            h.scheduler.advanceTicks(2);
            assertTrue(h.await(() -> player.pendingTeleportAsync != null));
            CompletableFuture<Boolean> oldTeleport = player.pendingTeleportAsync;
            assertTrue(h.await(() -> "PENDING".equals(h.store.visitState(id, "world"))));

            // 旧世界传送在途时切入下界：旧尝试进入“已发传送、暂缓释放认领”状态，新世界独立开始。
            h.responder.set(() -> CompletableFuture.completedFuture(holder("world_nether", 222, 80, -222)));
            h.moveTo(player, h.nether);
            h.service.onWorldChange(new PlayerChangedWorldEvent(player.proxy(), h.world.proxy()));
            h.scheduler.advanceTicks(2);
            assertTrue(h.await(() -> h.sourceCalls.get() == 2), "下界应独立触发新的搜索");
            assertTrue(h.await(() -> "PENDING".equals(h.store.visitState(id, "world_nether"))));
            CompletableFuture<Boolean> netherTeleport = player.pendingTeleportAsync;
            assertEquals("PENDING", h.store.visitState(id, "world"),
                    "旧世界传送在途时不能提前释放旧认领");

            // 旧世界传送最终成功落地：必须按旧世界真实落点写 DONE，不能因 active 已被新尝试替换而泄漏认领。
            player.world = h.world.proxy();
            player.location.setWorld(h.world.proxy());
            player.location.setX(120);
            player.location.setY(80);
            player.location.setZ(130);
            oldTeleport.complete(true);
            h.scheduler.advanceTicks(2);
            assertTrue(h.await(() -> h.store.visited(id, "world")),
                    "在途旧传送成功后必须写旧世界 DONE");
            assertFalse(h.store.visitState(id, "world_nether").isEmpty());

            netherTeleport.complete(false);
            h.scheduler.advanceTicks(2);
            assertTrue(h.await(() -> h.store.visitState(id, "world_nether").isEmpty()),
                    "下界失败的传送必须释放认领");
            assertFalse(h.store.visited(id, "world_nether"));
        } finally {
            h.close();
        }
    }

    @Test
    void shutdownReleasesPendingClaimAndStopsAllCallbacks() {
        Harness h = new Harness();
        try {
            UUID id = UUID.randomUUID();
            Fakes.FakePlayer player = h.player(id, h.world, 0, 64, 0);
            AtomicReference<CompletableFuture<SearchTicket.LocationHolder>> held = new AtomicReference<>();
            h.responder.set(() -> {
                CompletableFuture<SearchTicket.LocationHolder> future = new CompletableFuture<>();
                held.set(future);
                return future;
            });
            h.service.onJoin(new PlayerJoinEvent(player.proxy(), Component.empty()));
            h.scheduler.advanceTicks(2);
            assertTrue(h.await(() -> h.sourceCalls.get() == 1));
            assertTrue(h.await(() -> "PENDING".equals(h.store.visitState(id, "world"))));
            h.service.shutdown();
            assertTrue(h.service.isClosed());
            assertTrue(h.await(() -> h.store.visitState(id, "world").isEmpty()),
                    "关服清理必须释放进行中的认领");
            held.get().complete(holder("world", 321, 80, -654));
            h.scheduler.advanceTicks(3);
            assertEquals(0, player.teleports);
            assertFalse(h.store.visited(id, "world"));
        } finally {
            h.close();
        }
    }

    @Test
    void globalFirstJoinHookMarksVisitedSuppressesWorldEntryAndStoresCoordinates() throws Exception {
        Harness h = new Harness();
        try {
            UUID id = UUID.randomUUID();
            Fakes.FakePlayer player = h.player(id, h.world, 66.5, 70, -77.5);
            h.service.onGlobalFirstJoinLanded(player.proxy(), "world");
            h.service.onGlobalFirstJoinLanded(player.proxy(), "world");
            assertTrue(h.await(() -> h.store.visited(id, "world")));
            try (Connection c = h.database.connection();
                 PreparedStatement ps = c.prepareStatement("SELECT pos_x, pos_y, pos_z FROM "
                         + h.database.table("world_visits") + " WHERE player_uuid=? AND world_name=?")) {
                ps.setString(1, id.toString());
                ps.setString(2, "world");
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals(66.5, rs.getDouble(1), 1e-9);
                    assertEquals(70, rs.getDouble(2), 1e-9);
                    assertEquals(-77.5, rs.getDouble(3), 1e-9);
                }
            }
            h.responder.set(() -> CompletableFuture.completedFuture(holder("world", 999, 80, 999)));
            h.service.onJoin(new PlayerJoinEvent(player.proxy(), Component.empty()));
            h.scheduler.advanceTicks(5);
            assertEquals(0, h.sourceCalls.get(), "全服首登已落定同一世界时不能再触发二次传送");
            assertEquals(0, player.teleports);
            assertTrue(player.messages.isEmpty());
        } finally {
            h.close();
        }
    }

    @Test
    void activeClaimFromAnotherServerBlocksDuplicateTeleportUntilReleased() throws Exception {
        Harness h = new Harness();
        try {
            UUID id = UUID.randomUUID();
            Fakes.FakePlayer player = h.player(id, h.world, 0, 64, 0);
            long now = System.currentTimeMillis();
            assertTrue(h.store.claim(id, "world", "remote-claim", now).acquired());
            h.responder.set(() -> CompletableFuture.completedFuture(holder("world", 333, 80, -444)));
            h.service.onJoin(new PlayerJoinEvent(player.proxy(), Component.empty()));
            h.scheduler.advanceTicks(2);
            Thread.sleep(150);
            h.scheduler.advanceTicks(2);
            assertEquals(0, h.sourceCalls.get(), "其他节点持有新鲜 PENDING 时本节点不得搜索/传送");
            assertEquals(0, player.teleports);
            assertEquals("PENDING", h.store.visitState(id, "world"));

            assertTrue(h.store.release(id, "world", "remote-claim"));
            h.service.onJoin(new PlayerJoinEvent(player.proxy(), Component.empty()));
            h.scheduler.advanceTicks(2);
            assertTrue(h.await(() -> h.sourceCalls.get() == 1));
            assertTrue(h.await(() -> h.store.visited(id, "world")));
            assertEquals(1, player.teleports);
        } finally {
            h.close();
        }
    }

    private static SearchTicket.LocationHolder holder(String world, double x, double y, double z) {
        return new SearchTicket.LocationHolder(world, x, y, z, 30f, 0f);
    }

    @Test
    void watchdogDetectsSilentWorldChangeOnceAndCleansUpOnQuitAndShutdown() {
        Harness h = new Harness();
        try {
            UUID id = UUID.randomUUID();
            Fakes.FakePlayer player = h.player(id, h.lobby, 0, 64, 0);
            h.responder.set(() -> CompletableFuture.completedFuture(holder("world_nether", 222, 80, -333)));
            h.service.onJoin(new PlayerJoinEvent(player.proxy(), Component.empty()));
            h.scheduler.advanceTicks(4);
            assertEquals(0, h.sourceCalls.get(), "未配置的 lobby 不应触发");

            // Folia 26.3 的 teleportAsync 换世界可能不派发 PlayerChangedWorldEvent，只能靠周期守护发现。
            h.moveTo(player, h.nether);
            h.scheduler.advanceTicks(22);
            assertTrue(h.await(() -> h.store.visited(id, "world_nether")),
                    "周期守护应发现静默切世界并完成首次进入");
            assertEquals(1, h.sourceCalls.get());
            assertEquals(1, player.teleports);
            assertEquals(222, player.getLocation().getX(), 1e-9);

            // 事件与守护重复报告同一世界、以及后续周期扫描，都不得再次触发。
            h.service.onWorldChange(new PlayerChangedWorldEvent(player.proxy(), h.lobby.proxy()));
            h.scheduler.advanceTicks(60);
            assertEquals(1, h.sourceCalls.get());
            assertEquals(1, player.teleports);

            // 退出必须清除守护状态；关闭必须取消周期任务，后续推进 tick 不再调度任何进入。
            h.service.onQuit(player.proxy());
            h.service.shutdown();
            h.scheduler.advanceTicks(40);
            assertEquals(1, h.sourceCalls.get());
            assertTrue(h.service.isClosed());
        } finally {
            h.close();
        }
    }

    @Test
    void watchdogRecoversWhenWorldEntryTaskIsSilentlyDroppedDuringFoliaTransfer() {
        Harness h = new Harness();
        try {
            UUID id = UUID.randomUUID();
            Fakes.FakePlayer player = h.player(id, h.nether, 0, 140, 0);
            h.responder.set(() -> CompletableFuture.completedFuture(holder("world_nether", 321, 80, -654)));
            // Folia 区域转移期间 runAtEntityLater 可能被静默退休：不执行也不报错。
            h.scheduler.dropNextEntityLater = true;
            h.service.onJoin(new PlayerJoinEvent(player.proxy(), Component.empty()));
            assertEquals(1, h.scheduler.droppedEntityLater, "onJoin 的首次延迟任务应被静默丢弃");
            assertEquals(0, h.sourceCalls.get(), "首投递被静默丢弃时本次进入尚未开始");
            h.scheduler.advanceTicks(25);
            assertTrue(h.await(() -> h.store.visited(id, "world_nether")),
                    "周期守护必须发现未开始的挂起尝试并重新投递，不能永久丢失首次进入");
            assertTrue(h.await(() -> player.teleports == 1), "自愈后应真实传送一次");
            assertEquals(321, player.getLocation().getX(), 1e-9);
            assertEquals(1, h.sourceCalls.get());
        } finally {
            h.close();
        }
    }

    @Test
    void watchdogRecoversWhenAsyncContinuationTaskIsSilentlyDroppedAfterClaim() {
        Harness h = new Harness();
        try {
            UUID id = UUID.randomUUID();
            Fakes.FakePlayer player = h.player(id, h.nether, 0, 140, 0);
            h.responder.set(() -> CompletableFuture.completedFuture(holder("world_nether", 321, 80, -654)));
            // 认领在写线程完成后，回实体线程启动搜索的 runAtEntity 可能被 Folia 静默退休。
            h.scheduler.dropNextForeignEntity = true;
            h.service.onJoin(new PlayerJoinEvent(player.proxy(), Component.empty()));
            assertTrue(h.await(() -> "PENDING".equals(h.store.visitState(id, "world_nether"))),
                    "认领应先落库 PENDING");
            assertTrue(h.await(() -> h.scheduler.droppedEntity == 1),
                    "认领回调投递到实体线程的任务应被静默丢弃");
            assertEquals(0, h.sourceCalls.get(), "首投递被丢弃时尚未开始搜索");
            h.scheduler.advanceTicks(25);
            assertTrue(h.await(() -> h.store.visited(id, "world_nether")),
                    "守护必须识别停留在认领后阶段的尝试并释放旧认领、重新进入，不能永久卡住");
            assertTrue(h.await(() -> player.teleports == 1));
            assertEquals(321, player.getLocation().getX(), 1e-9);
            assertEquals(1, h.sourceCalls.get());
        } finally {
            h.close();
        }
    }

    @Test
    void watchdogRecoversWhenPostTeleportVerificationTaskIsSilentlyDropped() {
        Harness h = new Harness();
        try {
            UUID id = UUID.randomUUID();
            Fakes.FakePlayer player = h.player(id, h.world, 0, 64, 0);
            player.holdTeleportAsync = true;
            h.responder.set(() -> CompletableFuture.completedFuture(holder("world", 250, 80, -250)));
            h.service.onJoin(new PlayerJoinEvent(player.proxy(), Component.empty()));
            h.scheduler.advanceTicks(2);
            assertTrue(h.await(() -> player.pendingTeleportAsync != null));
            assertTrue(h.await(() -> "PENDING".equals(h.store.visitState(id, "world"))));

            // teleportAsync 已成功返回，但回实体线程核对实际落点的任务被静默退休。
            h.scheduler.dropNextEntity = true;
            player.world = h.world.proxy();
            player.location.setWorld(h.world.proxy());
            player.location.setX(250);
            player.location.setY(80);
            player.location.setZ(-250);
            player.pendingTeleportAsync.complete(true);
            assertEquals(1, h.scheduler.droppedEntity, "传送成功后的核对任务应被静默丢弃");
            h.scheduler.advanceTicks(2);
            assertFalse(h.store.visited(id, "world"), "核对任务尚未执行前不能提前写 DONE");

            h.scheduler.advanceTicks(25);
            assertTrue(h.await(() -> h.store.visited(id, "world")),
                    "守护或兜底回调必须补做传送后核对并写 DONE，不能永远卡在传送中");
            assertEquals(1, player.teleports, "恢复只能写 DONE，不能再次传送");
            assertEquals(250, player.getLocation().getX(), 1e-9);
            assertTrue(player.messages.stream().anyMatch(m -> m.contains("第一次来到这个世界")));
        } finally {
            h.close();
        }
    }

    @Test
    void quitAfterAcceptedTeleportSettlesDoneEvenIfVerifyTaskWasDropped() {
        Harness h = new Harness();
        try {
            UUID id = UUID.randomUUID();
            Fakes.FakePlayer player = h.player(id, h.world, 0, 64, 0);
            player.holdTeleportAsync = true;
            h.responder.set(() -> CompletableFuture.completedFuture(holder("world", 250, 80, -250)));
            h.service.onJoin(new PlayerJoinEvent(player.proxy(), Component.empty()));
            h.scheduler.advanceTicks(2);
            assertTrue(h.await(() -> player.pendingTeleportAsync != null));
            h.scheduler.dropNextEntity = true;
            player.world = h.world.proxy();
            player.location.setWorld(h.world.proxy());
            player.location.setX(250);
            player.location.setY(80);
            player.location.setZ(-250);
            player.pendingTeleportAsync.complete(true);
            assertEquals(1, h.scheduler.droppedEntity);
            // 传送已接受但核对任务被丢弃时退出：必须立即按已确认传送收口 DONE 并清理，不能挂着 PENDING。
            h.service.onQuit(new PlayerQuitEvent(player.proxy(), Component.empty()));
            assertTrue(h.await(() -> h.store.visited(id, "world")),
                    "退出清理必须把已接受的传送落盘 DONE，而不是留下无法收口的在途尝试");
            assertEquals(1, player.teleports);
            assertTrue(player.messages.isEmpty(), "退出后的收口不能再发成功文案");
        } finally {
            h.close();
        }
    }

    private static final class Harness {
        final Fakes.FakeWorld world = Fakes.world("world");
        final Fakes.FakeWorld nether = Fakes.world("world_nether");
        final Fakes.FakeWorld end = Fakes.world("world_the_end");
        final Fakes.FakeWorld lobby = Fakes.world("lobby");
        final Fakes.SyncScheduler scheduler = new Fakes.SyncScheduler();
        final Map<UUID, Player> players = new HashMap<>();
        final Runnable restore;
        final Plugin plugin;
        final XrConfig config;
        final Database database;
        final WorldVisitStore store;
        final WorldFirstEntryService service;
        final AtomicInteger sourceCalls = new AtomicInteger();
        final AtomicReference<Supplier<CompletableFuture<SearchTicket.LocationHolder>>> responder =
                new AtomicReference<>(() -> CompletableFuture.completedFuture(null));
        final List<String> regions = Collections.synchronizedList(new ArrayList<>());
        final List<Long> timeouts = Collections.synchronizedList(new ArrayList<>());
        final WorldFirstEntryService.SpotSource source = (player, uuid, region, timeoutMs) -> {
            sourceCalls.incrementAndGet();
            regions.add(region.id());
            timeouts.add(timeoutMs);
            return responder.get().get();
        };

        Harness() {
            try {
                Map<String, World> worlds = new HashMap<>();
                worlds.put("world", world.proxy());
                worlds.put("world_nether", nether.proxy());
                worlds.put("world_the_end", end.proxy());
                worlds.put("lobby", lobby.proxy());
                restore = Fakes.installServer(worlds, players);
                Path folder = Files.createTempDirectory("xrwarp-world-first");
                YamlConfiguration yaml = TestSupport.defaultYaml();
                yaml.set("modules.join", false);
                yaml.set("modules.rtp", false);
                yaml.set("rtp.pool.enabled", false);
                YamlConfiguration worldsYaml = new YamlConfiguration();
                addSquare(worldsYaml, "world", "world", -5000, 5000, -5000, 5000, 30, 200);
                addSquare(worldsYaml, "nether", "world_nether", -5000, 5000, -5000, 5000, 20, 110);
                addSquare(worldsYaml, "end", "world_the_end", -5000, 5000, -5000, 5000, 30, 200);
                YamlConfiguration messages = YamlConfiguration.loadConfiguration(
                        new File("src/main/resources/messages.yml"));
                plugin = Fakes.plugin(folder, yaml);
                config = new XrConfig(plugin);
                config.applySnapshot(config.prepareSnapshot(yaml, worldsYaml, messages));
                XrConfig.StorageSettings storage = new XrConfig.StorageSettings("h2", "wf_",
                        "mem:xrwarp_wf_" + UUID.randomUUID().toString().replace("-", ""),
                        false, "127.0.0.1", 3306, "minecraft", "root", "", false, "UTC",
                        4, 1, 5000);
                database = Database.open(storage, folder, LOG);
                store = new WorldVisitStore(database, LOG);
                assertTrue(store.load());
                service = new WorldFirstEntryService(plugin, config, store, null, scheduler, source);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        private static void addSquare(YamlConfiguration yaml, String id, String world,
                                      int minX, int maxX, int minZ, int maxZ, int minY, int maxY) {
            String base = "first-entry." + id + ".";
            yaml.set(base + "world", world);
            yaml.set(base + "shape", "square");
            yaml.set(base + "min-x", minX);
            yaml.set(base + "max-x", maxX);
            yaml.set(base + "min-z", minZ);
            yaml.set(base + "max-z", maxZ);
            yaml.set(base + "min-y", minY);
            yaml.set(base + "max-y", maxY);
            yaml.set(base + "timeout-ms", 3000);
        }

        Fakes.FakePlayer player(UUID id, Fakes.FakeWorld start, double x, double y, double z) {
            Fakes.FakePlayer player = new Fakes.FakePlayer(id, "Tester", start.proxy(), x, y, z, 0, 0);
            player.hasPlayedBefore = true;
            players.put(id, player.proxy());
            return player;
        }

        void moveTo(Fakes.FakePlayer player, Fakes.FakeWorld target) {
            player.world = target.proxy();
            player.location.setWorld(target.proxy());
            player.location.setX(0);
            player.location.setY(64);
            player.location.setZ(0);
        }

        boolean await(BooleanSupplier condition) {
            long deadline = System.currentTimeMillis() + 4000;
            while (!condition.getAsBoolean()) {
                if (System.currentTimeMillis() > deadline) return false;
                scheduler.advanceTicks(1);
                try {
                    Thread.sleep(5);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return condition.getAsBoolean();
                }
            }
            return true;
        }

        void close() {
            try {
                service.shutdown();
                store.close();
                database.close();
            } catch (Exception ignored) {
            } finally {
                restore.run();
            }
        }
    }
}
