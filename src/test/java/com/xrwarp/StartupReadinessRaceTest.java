package com.xrwarp;

import com.destroystokyo.paper.profile.PlayerProfile;
import com.xrwarp.config.XrConfig;
import com.xrwarp.model.FirstJoinRecord;
import com.xrwarp.store.Database;
import com.xrwarp.store.FirstJoinStore;
import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.Fakes;
import com.xrwarp.testutil.TestSupport;
import com.xrwarp.testsupport.UnsafeAllocator;
import io.papermc.paper.connection.PlayerConfigurationConnection;
import io.papermc.paper.event.player.AsyncPlayerSpawnLocationEvent;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.OfflinePlayer;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.command.PluginCommand;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.EventExecutor;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginDescriptionFile;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.RegisteredListener;
import org.bukkit.plugin.messaging.Messenger;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * 第六轮 P1-01 回归：慢启动（配置准备/H2 打开阻塞 >5 秒）期间，纯内存监听器必须已经接收
 * 早登录事件并在 ready 后按原顺序补偿；未 ready 时公共 getter 明确 fail-closed（NotReady
 * 异常/future），不返回空壳配置或 null；启动取消/失败必须注销监听并结束 IO 线程。
 */
@SuppressWarnings({"deprecation", "removal"})
public final class StartupReadinessRaceTest {

    @BeforeAll
    static void bootstrap() {
        BukkitBootstrap.install();
    }

    @AfterEach
    void resetFlag() {
        Fakes.offlineHasPlayedBefore = true;
    }

    @Test
    @Timeout(45)
    void slowStartupBuffersEarlyEventsReplaysFirstJoinOnceAndProtectsPublicApi() throws Exception {
        try (Harness h = new Harness(TestSupport.defaultYaml(), false)) {
            UUID earlyId = UUID.randomUUID();
            UUID laterId = UUID.randomUUID();
            h.seedPending(earlyId, 12.5, 80.0, 24.5);
            h.seedPending(laterId, 18.5, 82.0, 30.5);
            Fakes.offlineHasPlayedBefore = false;

            long startNanos = System.nanoTime();
            h.plugin.onEnable();
            long enableMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
            assertTrue(enableMs < 300, "慢启动时 onEnable 必须快速返回，实际 " + enableMs + "ms");
            assertTrue(h.prepareEntered.await(3, TimeUnit.SECONDS), "配置准备必须进入启动 IO 线程");
            assertFalse(h.plugin.isReady(), "配置准备阻塞期间不得 ready");

            // 纯内存监听必须在最早阶段注册，才能接住早登录事件。
            assertTrue(h.manager.listenerCount() > 0,
                    "onEnable 早期必须注册纯内存事件缓冲监听器，不能等配置/H2 完成");
            assertNotNull(publicMethod("whenReady"), "必须提供可查询的 whenReady() future");
            Object readyFutureObj = publicMethod("whenReady").invoke(h.plugin);
            assertTrue(readyFutureObj instanceof CompletableFuture<?>, "whenReady() 必须返回 CompletableFuture");
            CompletableFuture<?> readyFuture = (CompletableFuture<?>) readyFutureObj;
            assertFalse(readyFuture.isDone(), "未 ready 时 whenReady() 不得提前完成");

            // 第三方在 XrWarp 之后立即启用并调用 getter：必须明确异常，不得返回空配置/null。
            assertThrows(IllegalStateException.class, h.plugin::config, "未 ready 的 config() 必须抛 NotReady");
            for (String getter : List.of("claims", "pools", "engine", "safety", "ledger",
                    "chunkLimiter", "diagnostics", "scheduler", "firstJoinStore", "legacyH2Report",
                    "crossServer", "animationRecovery", "animation", "countdown")) {
                Method method = XrWarpPlugin.class.getMethod(getter);
                Throwable thrown = assertThrows(Throwable.class, () -> method.invoke(h.plugin),
                        "未 ready 的 " + getter + "() 必须明确抛 NotReady，不得返回 null");
                assertTrue(thrown instanceof InvocationTargetException
                                && thrown.getCause() instanceof IllegalStateException,
                        getter + "() 应抛 IllegalStateException/PluginNotReadyException，实际=" + thrown);
            }
            assertThrows(IllegalStateException.class, h.plugin::migrateLegacyH2Now,
                    "未 ready 的 migrateLegacyH2Now() 必须 fail-closed");

            // 模拟阻塞超过 5 秒的真实慢启动窗口，期间注入早登录的 prelogin/spawn/join。
            long blockedStart = System.nanoTime();
            while (System.nanoTime() - blockedStart < TimeUnit.MILLISECONDS.toNanos(5_050)) {
                assertFalse(h.plugin.isReady(), "慢启动 >5s 期间不得提前 ready");
                Thread.sleep(25);
            }
            Fakes.FakePlayer earlyPlayer = new Fakes.FakePlayer(earlyId, "EarlyBird",
                    h.world.proxy(), 0, 64, 0, 0, 0);
            earlyPlayer.hasPlayedBefore = false;
            AsyncPlayerPreLoginEvent preLogin = preLogin(earlyId, "EarlyBird");
            AsyncPlayerSpawnLocationEvent spawn = new AsyncPlayerSpawnLocationEvent(
                    connection(earlyId, "EarlyBird"), true,
                    new Location(h.world.proxy(), 0, 64, 0));
            PlayerJoinEvent join = new PlayerJoinEvent(earlyPlayer.proxy(), Component.empty());
            h.fire(preLogin);
            h.fire(spawn);
            h.fire(join);
            assertTrue(h.plugin.isReady() == false);
            assertEquals(0, earlyPlayer.teleports, "补偿不得先落地再传送");

            // 释放阻塞：完整启动后当次事件只处理一次，计划落点与 DONE 记录正确。
            long releaseAt = System.nanoTime();
            h.prepareRelease.countDown();
            h.awaitCondition(() -> h.plugin.isReady(), 30_000,
                    "释放慢 IO 后插件应在宽裕超时内完成启动");
            readyFuture.get(30, TimeUnit.SECONDS);
            h.pumpUntil(() -> {
                h.runDelayed();
                h.runDelayed();
                return earlyPlayer.bedSpawn != null
                        && earlyPlayer.messages.stream().anyMatch(m -> m.contains("安家"));
            }, 30_000, "早登录首次进服必须在 ready 后完成补偿且不丢失");
            long replayMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - releaseAt);
            assertTrue(spawn.getSpawnLocation() != null
                            && Math.abs(spawn.getSpawnLocation().getX()) < 1e-6
                            && Math.abs(spawn.getSpawnLocation().getY() - 64.0) < 1e-6
                            && Math.abs(spawn.getSpawnLocation().getZ()) < 1e-6,
                    "已派发完毕的启动期旧出生事件不得被事后 setter 改写，实际=" + spawn.getSpawnLocation());
            assertTrue(earlyPlayer.teleports >= 1,
                    "启动期旧事件失效后必须通过明确补偿传送到达计划点，实际 teleports="
                            + earlyPlayer.teleports + " location=" + earlyPlayer.location);
            assertEquals(12.5, earlyPlayer.location.getX(), 1e-6,
                    "补偿后玩家实际位置必须为计划点 X");
            assertEquals(80.0, earlyPlayer.location.getY(), 1e-6,
                    "补偿后玩家实际位置必须为计划点 Y");
            assertEquals(24.5, earlyPlayer.location.getZ(), 1e-6,
                    "补偿后玩家实际位置必须为计划点 Z");
            assertNotNull(earlyPlayer.bedSpawn, "早登录首次进服必须设置重生点");
            assertEquals(12.5, earlyPlayer.bedSpawn.getX(), 1e-6);
            assertEquals(80.0, earlyPlayer.bedSpawn.getY(), 1e-6);
            assertEquals(24.5, earlyPlayer.bedSpawn.getZ(), 1e-6);
            assertEquals(1, earlyPlayer.messages.stream().filter(m -> m.contains("安家")).count(),
                    "早登录首次进服只能处理一次，实际消息=" + earlyPlayer.messages);

            // 记录只写一次且为 DONE。
            h.awaitCondition(() -> h.recordState(earlyId) == FirstJoinRecord.State.DONE, 15_000,
                    "早登录首次进服应在数据库中落为 DONE");
            FirstJoinRecord done = h.record(earlyId);
            assertEquals(FirstJoinRecord.State.DONE, done.state());
            assertEquals(12.5, done.x(), 1e-6);
            assertEquals(80.0, done.y(), 1e-6);
            assertEquals(24.5, done.z(), 1e-6);

            // 同一玩家后续重进：DONE 记录生效，不再改写出生点/不再二次首登。
            AsyncPlayerSpawnLocationEvent reloginSpawn = new AsyncPlayerSpawnLocationEvent(
                    connection(earlyId, "EarlyBird"), true,
                    new Location(h.world.proxy(), 1, 65, 2));
            h.fire(preLogin(earlyId, "EarlyBird"));
            h.fire(reloginSpawn);
            h.fire(new PlayerJoinEvent(earlyPlayer.proxy(), Component.empty()));
            h.pumpFor(300);
            assertEquals(1.0, reloginSpawn.getSpawnLocation().getX(), 1e-6,
                    "已有 DONE 记录的玩家重进不得再次随机改写出生点");
            assertEquals(1, earlyPlayer.messages.stream().filter(m -> m.contains("安家")).count(),
                    "重进不得重复首登处理");

            // ready 后新登录的玩家走正常运行时监听，同样只处理一次。
            Fakes.FakePlayer laterPlayer = new Fakes.FakePlayer(laterId, "Later",
                    h.world.proxy(), 0, 64, 0, 0, 0);
            laterPlayer.hasPlayedBefore = false;
            h.events.replace("players", Map.of(laterId, laterPlayer.proxy()));
            AsyncPlayerSpawnLocationEvent laterSpawn = new AsyncPlayerSpawnLocationEvent(
                    connection(laterId, "Later"), true,
                    new Location(h.world.proxy(), 0, 64, 0));
            h.fire(preLogin(laterId, "Later"));
            h.fire(laterSpawn);
            h.fire(new PlayerJoinEvent(laterPlayer.proxy(), Component.empty()));
            h.pumpUntil(() -> {
                h.runDelayed();
                return laterPlayer.bedSpawn != null;
            }, 15_000, "ready 后新玩家登录应正常完成首次进服");
            assertEquals(18.5, laterSpawn.getSpawnLocation().getX(), 1e-6);
            assertEquals(18.5, laterPlayer.bedSpawn.getX(), 1e-6);
            h.awaitCondition(() -> h.recordState(laterId) == FirstJoinRecord.State.DONE, 15_000,
                    "新玩家记录应落 DONE");
            assertTrue(replayMs >= 0);
            System.out.println("[StartupReadinessRaceTest] slowStartup>5s enableMs=" + enableMs
                    + " replayMs=" + replayMs + " listeners=" + h.manager.listenerCount());
        }
    }

    /**
     * 第七轮 P1-01 真实语义回归：Paper 在出生事件探测返回后立即读取并固定 serverChosenLocation。
     * 启动期缓冲的旧出生事件在 ready 后不得再被 setter 改写冒充生效；实际玩家必须通过明确的
     * ready 后补偿传送到计划点，DONE 必须与实际落点一致。
     */
    @Test
    @Timeout(35)
    void staleEarlySpawnIsNeverRewrittenAndJoinCompensatesActualPlayerLocation() throws Exception {
        try (Harness h = new Harness(TestSupport.defaultYaml(), false)) {
            UUID id = UUID.randomUUID();
            h.seedPending(id, 12.5, 80.0, 24.5);
            Fakes.offlineHasPlayedBefore = false;
            h.plugin.onEnable();
            assertTrue(h.prepareEntered.await(3, TimeUnit.SECONDS), "配置准备必须进入启动 IO 线程");
            assertFalse(h.plugin.isReady());

            Fakes.FakePlayer earlyPlayer = new Fakes.FakePlayer(id, "StaleSpawn",
                    h.world.proxy(), 0, 64, 0, 0, 0);
            earlyPlayer.hasPlayedBefore = false;
            h.events.replace("players", Map.of(id, earlyPlayer.proxy()));
            AsyncPlayerSpawnLocationEvent spawn = new AsyncPlayerSpawnLocationEvent(
                    connection(id, "StaleSpawn"), true,
                    new Location(h.world.proxy(), 0, 64, 0));
            h.fire(preLogin(id, "StaleSpawn"));
            h.fire(spawn);
            // 模拟真实 Paper：事件派发返回后立刻读取并固定服务器真正采用的出生位置。
            Location serverChosen = spawn.getSpawnLocation().clone();
            h.fire(new PlayerJoinEvent(earlyPlayer.proxy(), Component.empty()));

            h.prepareRelease.countDown();
            h.awaitCondition(() -> h.plugin.isReady(), 30_000, "释放慢 IO 后插件应完成启动");
            h.pumpUntil(() -> {
                h.runDelayed();
                return earlyPlayer.bedSpawn != null
                        && earlyPlayer.messages.stream().anyMatch(m -> m.contains("安家"));
            }, 30_000, "早登录必须在 ready 后完成明确补偿并只通知一次");

            // 旧事件已经是死对象：绝不能依赖对它的事后 setter。
            assertEquals(0.0, spawn.getSpawnLocation().getX(), 1e-6,
                    "已派发完毕的旧出生事件对象不得被事后改写冒充生效");
            assertEquals(0.0, serverChosen.getX(), 1e-6,
                    "服务器已固定的初始出生落点应保持默认值");
            // 明确降级补偿路径：玩家实际位置通过 ready 后传送到达计划点。
            assertTrue(earlyPlayer.teleports >= 1, "必须通过真实传送补偿到计划点，实际 teleports="
                    + earlyPlayer.teleports + " location=" + earlyPlayer.location);
            assertEquals(12.5, earlyPlayer.location.getX(), 1e-6,
                    "补偿后玩家实际位置必须是计划点 X");
            assertEquals(80.0, earlyPlayer.location.getY(), 1e-6,
                    "补偿后玩家实际位置必须是计划点 Y");
            assertEquals(24.5, earlyPlayer.location.getZ(), 1e-6,
                    "补偿后玩家实际位置必须是计划点 Z");
            assertNotNull(earlyPlayer.bedSpawn);
            assertEquals(12.5, earlyPlayer.bedSpawn.getX(), 1e-6);
            assertEquals(1, earlyPlayer.messages.stream().filter(m -> m.contains("安家")).count());

            h.awaitCondition(() -> h.recordState(id) == FirstJoinRecord.State.DONE, 15_000,
                    "补偿完成后应记录 DONE");
            FirstJoinRecord done = h.record(id);
            assertEquals(FirstJoinRecord.State.DONE, done.state());
            assertEquals(earlyPlayer.location.getX(), done.x(), 1e-6,
                    "DONE 记录必须与实际落点一致");
            assertEquals(earlyPlayer.location.getY(), done.y(), 1e-6);
            assertEquals(earlyPlayer.location.getZ(), done.z(), 1e-6);

            // 重进不得再次传送/通知/改写。
            int teleportsBefore = earlyPlayer.teleports;
            AsyncPlayerSpawnLocationEvent relogin = new AsyncPlayerSpawnLocationEvent(
                    connection(id, "StaleSpawn"), true,
                    new Location(h.world.proxy(), 1, 65, 2));
            h.fire(preLogin(id, "StaleSpawn"));
            h.fire(relogin);
            h.fire(new PlayerJoinEvent(earlyPlayer.proxy(), Component.empty()));
            h.pumpFor(250);
            assertEquals(1.0, relogin.getSpawnLocation().getX(), 1e-6,
                    "已有 DONE 记录的玩家重进不得再次随机改写出生点");
            assertEquals(teleportsBefore, earlyPlayer.teleports, "重进不得再次补偿传送");
            assertEquals(12.5, earlyPlayer.location.getX(), 1e-6);
            assertEquals(1, earlyPlayer.messages.stream().filter(m -> m.contains("安家")).count());
        }
    }

    /** 第七轮 P1-01：仅 spawn+join（无 prelogin）也必须通过补偿传送到达计划点并正确落 DONE。 */
    @Test
    @Timeout(35)
    void spawnAndJoinWithoutPreLoginCompensatesActualPlayerAndRecordsDone() throws Exception {
        try (Harness h = new Harness(TestSupport.defaultYaml(), false)) {
            UUID id = UUID.randomUUID();
            h.seedPending(id, 14.5, 81.0, 26.5);
            Fakes.offlineHasPlayedBefore = false;
            h.plugin.onEnable();
            assertTrue(h.prepareEntered.await(3, TimeUnit.SECONDS));

            Fakes.FakePlayer player = new Fakes.FakePlayer(id, "SpawnJoinOnly",
                    h.world.proxy(), 0, 64, 0, 0, 0);
            player.hasPlayedBefore = false;
            h.events.replace("players", Map.of(id, player.proxy()));
            AsyncPlayerSpawnLocationEvent spawn = new AsyncPlayerSpawnLocationEvent(
                    connection(id, "SpawnJoinOnly"), true,
                    new Location(h.world.proxy(), 0, 64, 0));
            h.fire(spawn);
            Location serverChosen = spawn.getSpawnLocation().clone();
            h.fire(new PlayerJoinEvent(player.proxy(), Component.empty()));
            h.prepareRelease.countDown();
            h.awaitCondition(() -> h.plugin.isReady(), 30_000, "启动应完成");
            h.pumpUntil(() -> {
                h.runDelayed();
                return player.bedSpawn != null
                        && player.messages.stream().anyMatch(m -> m.contains("安家"));
            }, 30_000, "仅 spawn+join 的早登录也必须完成补偿");

            assertEquals(0.0, serverChosen.getX(), 1e-6);
            assertEquals(0.0, spawn.getSpawnLocation().getX(), 1e-6, "旧事件不得被事后改写");
            assertEquals(14.5, player.location.getX(), 1e-6, "实际位置须为补偿后的计划点");
            assertEquals(81.0, player.location.getY(), 1e-6);
            assertEquals(26.5, player.location.getZ(), 1e-6);
            h.awaitCondition(() -> h.recordState(id) == FirstJoinRecord.State.DONE, 15_000,
                    "应落 DONE");
            FirstJoinRecord done = h.record(id);
            assertEquals(14.5, done.x(), 1e-6);
            assertEquals(81.0, done.y(), 1e-6);
            assertEquals(26.5, done.z(), 1e-6);
            assertEquals(1, player.teleports, "仅补偿传送一次");
        }
    }

    /** 第七轮 P1-01：启动期补偿传送失败时不得伪称落地/写随机重生点，必须如实记录真实落点。 */
    @Test
    @Timeout(35)
    void startupCompensationTeleportFailureRecordsActualLocationWithoutFakeRespawn() throws Exception {
        try (Harness h = new Harness(TestSupport.defaultYaml(), false)) {
            UUID id = UUID.randomUUID();
            h.seedPending(id, 22.5, 84.0, 34.5);
            Fakes.offlineHasPlayedBefore = false;
            h.plugin.onEnable();
            assertTrue(h.prepareEntered.await(3, TimeUnit.SECONDS));
            Fakes.FakePlayer player = new Fakes.FakePlayer(id, "CompFail",
                    h.world.proxy(), 0, 64, 0, 0, 0);
            player.hasPlayedBefore = false;
            player.teleportSuccess = false;
            h.events.replace("players", Map.of(id, player.proxy()));
            h.fire(preLogin(id, "CompFail"));
            h.fire(new AsyncPlayerSpawnLocationEvent(connection(id, "CompFail"), true,
                    new Location(h.world.proxy(), 0, 64, 0)));
            h.fire(new PlayerJoinEvent(player.proxy(), Component.empty()));
            h.prepareRelease.countDown();
            h.awaitCondition(() -> h.plugin.isReady(), 30_000, "启动应完成");
            h.awaitCondition(() -> {
                h.runDelayed();
                return h.recordState(id) == FirstJoinRecord.State.DONE;
            }, 15_000, "补偿失败也必须如实记录真实落点 DONE");
            FirstJoinRecord done = h.record(id);
            assertEquals(0.0, done.x(), 1e-6, "DONE 必须记录玩家真实落点，不得写从未到达的计划点");
            assertEquals(64.0, done.y(), 1e-6);
            assertEquals(0.0, done.z(), 1e-6);
            assertEquals(0.0, player.location.getX(), 1e-6, "失败后玩家实际仍在默认出生点");
            assertNull(player.bedSpawn, "补偿传送失败不得把未到达的计划点写成重生点");
            assertEquals(0, player.messages.stream().filter(m -> m.contains("安家")).count(),
                    "补偿失败不得发送首登成功消息");
        }
    }

    /** 第七轮 P1-01：慢启动期间同一 UUID 先登录退出再登录，旧会话不得补结算或重复处理。 */
    @Test
    @Timeout(35)
    void repeatedLoginAndQuitDuringSlowStartupOnlyFinalizesLatestSessionOnce() throws Exception {
        try (Harness h = new Harness(TestSupport.defaultYaml(), false)) {
            UUID id = UUID.randomUUID();
            h.seedPending(id, 16.5, 82.0, 28.5);
            Fakes.offlineHasPlayedBefore = false;
            h.plugin.onEnable();
            assertTrue(h.prepareEntered.await(3, TimeUnit.SECONDS));

            Fakes.FakePlayer first = new Fakes.FakePlayer(id, "FirstSession",
                    h.world.proxy(), 0, 64, 0, 0, 0);
            first.hasPlayedBefore = false;
            h.events.replace("players", Map.of(id, first.proxy()));
            h.fire(preLogin(id, "FirstSession"));
            h.fire(new AsyncPlayerSpawnLocationEvent(connection(id, "FirstSession"), true,
                    new Location(h.world.proxy(), 0, 64, 0)));
            h.fire(new PlayerJoinEvent(first.proxy(), Component.empty()));
            first.online = false;
            h.events.replace("players", Map.of());
            h.fire(new PlayerQuitEvent(first.proxy(), Component.empty()));

            Fakes.FakePlayer second = new Fakes.FakePlayer(id, "SecondSession",
                    h.world.proxy(), 0, 64, 0, 0, 0);
            second.hasPlayedBefore = false;
            h.events.replace("players", Map.of(id, second.proxy()));
            h.fire(preLogin(id, "SecondSession"));
            h.fire(new AsyncPlayerSpawnLocationEvent(connection(id, "SecondSession"), true,
                    new Location(h.world.proxy(), 0, 64, 0)));
            h.fire(new PlayerJoinEvent(second.proxy(), Component.empty()));

            h.prepareRelease.countDown();
            h.awaitCondition(() -> h.plugin.isReady(), 30_000, "启动应完成");
            h.pumpUntil(() -> {
                h.runDelayed();
                return second.bedSpawn != null
                        && second.messages.stream().anyMatch(m -> m.contains("安家"));
            }, 30_000, "最新会话必须在 ready 后完成补偿");
            h.pumpFor(200);
            assertEquals(0, first.teleports, "已退出的旧会话不得被补偿传送");
            assertEquals(0, first.messages.stream().filter(m -> m.contains("安家")).count(),
                    "已退出的旧会话不得收到首登成功消息");
            assertEquals(16.5, second.location.getX(), 1e-6,
                    "最新会话实际位置必须为计划点");
            assertEquals(82.0, second.location.getY(), 1e-6);
            assertEquals(28.5, second.location.getZ(), 1e-6);
            assertEquals(1, second.teleports, "最新会话只补偿传送一次");
            assertEquals(1, second.messages.stream().filter(m -> m.contains("安家")).count());
            h.awaitCondition(() -> h.recordState(id) == FirstJoinRecord.State.DONE, 15_000,
                    "最新会话应落 DONE");
            assertEquals(16.5, h.record(id).x(), 1e-6);
        }
    }

    /**
     * 第七轮 P1-01 边界竞态：completeStartup 前已取得只含缓冲监听器的 HandlerList 快照，
     * 事件回调在 ready 后才执行时不得被丢弃；出生事件必须在原回调栈内同步改写有效落点。
     */
    @Test
    @Timeout(35)
    void snapshotTakenBeforeReadyIsNotDroppedAndLiveSpawnRewritesBeforeServerConsumes() throws Exception {
        try (Harness h = new Harness(TestSupport.defaultYaml(), false)) {
            UUID id = UUID.randomUUID();
            h.seedPending(id, 20.5, 83.0, 32.5);
            Fakes.offlineHasPlayedBefore = false;
            h.plugin.onEnable();
            assertTrue(h.prepareEntered.await(3, TimeUnit.SECONDS));
            RegisteredListener[] staleSnapshot =
                    AsyncPlayerSpawnLocationEvent.getHandlerList().getRegisteredListeners();
            assertTrue(staleSnapshot.length > 0,
                    "慢启动时出生事件 HandlerList 中应至少包含启动缓冲监听器");

            h.prepareRelease.countDown();
            h.awaitCondition(() -> h.plugin.isReady(), 30_000, "启动应完成");
            Fakes.FakePlayer player = new Fakes.FakePlayer(id, "Boundary",
                    h.world.proxy(), 0, 64, 0, 0, 0);
            player.hasPlayedBefore = false;
            h.events.replace("players", Map.of(id, player.proxy()));
            h.fire(preLogin(id, "Boundary"));

            AsyncPlayerSpawnLocationEvent event = new AsyncPlayerSpawnLocationEvent(
                    connection(id, "Boundary"), true,
                    new Location(h.world.proxy(), 0, 64, 0));
            // 模拟旧快照事件回调在 completeStartup 之后才真正进入监听器。
            for (RegisteredListener listener : staleSnapshot) {
                try {
                    listener.callEvent(event);
                } catch (org.bukkit.event.EventException e) {
                    throw new IllegalStateException("旧快照派发失败", e);
                }
            }
            Location serverChosen = event.getSpawnLocation().clone();
            assertEquals(20.5, serverChosen.getX(), 1e-6,
                    "旧快照中的缓冲监听器在 ready 后必须同步改写当前有效出生事件，不得丢弃");
            assertEquals(83.0, serverChosen.getY(), 1e-6);
            assertEquals(32.5, serverChosen.getZ(), 1e-6);
        }
    }

    /**
     * 第七轮 P1-01：真实服务端可能在早登录缓冲重放前已把该 UUID 的 hasPlayedBefore 落盘为 true；
     * 出生事件的 newPlayer 提示必须让重放仍按新玩家建立首登计划，不得误走老玩家分支丢失首登。
     */
    @Test
    @Timeout(35)
    void earlyNewPlayerWhoseHasPlayedBeforeFlipsDuringStartupStillGetsFirstJoinPlan() throws Exception {
        try (Harness h = new Harness(TestSupport.defaultYaml(), false)) {
            UUID id = UUID.randomUUID();
            h.seedPending(id, 25.5, 85.0, 35.5);
            Fakes.offlineHasPlayedBefore = true;
            Fakes.FakePlayer player = new Fakes.FakePlayer(id, "Flipped",
                    h.world.proxy(), 0, 64, 0, 0, 0);
            player.hasPlayedBefore = false;
            h.events.replace("players", Map.of(id, player.proxy()));
            h.plugin.onEnable();
            assertTrue(h.prepareEntered.await(3, TimeUnit.SECONDS));
            h.fire(preLogin(id, "Flipped"));
            AsyncPlayerSpawnLocationEvent spawn = new AsyncPlayerSpawnLocationEvent(
                    connection(id, "Flipped"), true, new Location(h.world.proxy(), 0, 64, 0));
            h.fire(spawn);
            h.fire(new PlayerJoinEvent(player.proxy(), Component.empty()));
            h.prepareRelease.countDown();
            h.awaitCondition(() -> h.plugin.isReady(), 30_000, "启动应完成");
            h.pumpUntil(() -> {
                h.runDelayed();
                return player.bedSpawn != null
                        && player.messages.stream().anyMatch(m -> m.contains("安家"));
            }, 30_000, "hasPlayedBefore 竞态翻转后仍必须建立并补偿首登计划");
            assertEquals(0.0, spawn.getSpawnLocation().getX(), 1e-6, "旧事件不得被事后改写");
            assertEquals(25.5, player.location.getX(), 1e-6, "补偿后实际位置必须为计划点");
            assertEquals(85.0, player.location.getY(), 1e-6);
            assertEquals(35.5, player.location.getZ(), 1e-6);
            h.awaitCondition(() -> h.recordState(id) == FirstJoinRecord.State.DONE, 15_000,
                    "应落 DONE");
            assertEquals(25.5, h.record(id).x(), 1e-6);
        }
    }

    /**
     * 第七轮 P1-01：登录事件与 completeStartup 并发派发（可能落在重放队列或实时路径），
     * 两个分支都必须处理一次且不丢不错，玩家最终实际位置和 DONE 均与计划落点一致。
     */
    @Test
    @Timeout(45)
    void concurrentEventsAcrossStartupCompletionAreNeitherLostNorDoubleProcessed() throws Exception {
        try (Harness h = new Harness(TestSupport.defaultYaml(), false)) {
            int count = 8;
            Map<UUID, Player> players = new HashMap<>();
            Map<UUID, Fakes.FakePlayer> fakes = new HashMap<>();
            Map<UUID, Double> plannedX = new HashMap<>();
            for (int i = 0; i < count; i++) {
                UUID id = UUID.randomUUID();
                double x = 30.5 + i;
                h.seedPending(id, x, 86.0, 36.5);
                Fakes.FakePlayer p = new Fakes.FakePlayer(id, "Conc" + i,
                        h.world.proxy(), 0, 64, 0, 0, 0);
                p.hasPlayedBefore = false;
                players.put(id, p.proxy());
                fakes.put(id, p);
                plannedX.put(id, x);
            }
            Fakes.offlineHasPlayedBefore = false;
            h.events.replace("players", players);
            h.plugin.onEnable();
            assertTrue(h.prepareEntered.await(3, TimeUnit.SECONDS));
            List<AsyncPlayerSpawnLocationEvent> spawns = new ArrayList<>();
            CountDownLatch go = new CountDownLatch(1);
            AtomicReference<Throwable> dispatchFailure = new AtomicReference<>();
            Thread dispatcher = new Thread(() -> {
                try {
                    assertTrue(go.await(5, TimeUnit.SECONDS));
                    for (int i = 0; i < count; i++) {
                        UUID id = new ArrayList<>(players.keySet()).get(i);
                        Fakes.FakePlayer p = fakes.get(id);
                        h.fire(preLogin(id, p.name));
                        AsyncPlayerSpawnLocationEvent spawn = new AsyncPlayerSpawnLocationEvent(
                                connection(id, p.name), true,
                                new Location(h.world.proxy(), 0, 64, 0));
                        synchronized (spawns) { spawns.add(spawn); }
                        h.fire(spawn);
                        h.fire(new PlayerJoinEvent(p.proxy(), Component.empty()));
                    }
                } catch (Throwable failure) {
                    dispatchFailure.set(failure);
                }
            }, "StartupRace-EarlyDispatcher");
            dispatcher.start();
            go.countDown();
            h.prepareRelease.countDown();
            dispatcher.join(15_000);
            assertFalse(dispatcher.isAlive(), "并发派发线程必须完成");
            assertNull(dispatchFailure.get(), "并发派发线程不得抛错: " + dispatchFailure.get());
            h.awaitCondition(() -> h.plugin.isReady(), 30_000, "启动应完成");
            for (int i = 0; i < count; i++) {
                UUID id = new ArrayList<>(players.keySet()).get(i);
                Fakes.FakePlayer p = fakes.get(id);
                h.pumpUntil(() -> {
                    h.runDelayed();
                    return p.bedSpawn != null
                            && p.messages.stream().anyMatch(m -> m.contains("安家"));
                }, 30_000, "并发派发的登录必须被处理一次且不丢");
                assertEquals(plannedX.get(id), p.location.getX(), 1e-6,
                        "并发派发后实际位置必须为计划点");
                assertEquals(86.0, p.location.getY(), 1e-6);
                assertEquals(36.5, p.location.getZ(), 1e-6);
                assertEquals(1, p.messages.stream().filter(m -> m.contains("安家")).count(),
                        "并发派发不得重复处理首登");
                h.awaitCondition(() -> h.recordState(id) == FirstJoinRecord.State.DONE, 15_000,
                        "并发派发玩家应落 DONE");
                assertEquals(plannedX.get(id), h.record(id).x(), 1e-6);
            }
        }
    }

    @Test
    @Timeout(30)
    void disablingDuringSlowStartupCancelsBufferCompletesReadyExceptionallyAndStopsIo() throws Exception {
        Harness h = new Harness(TestSupport.defaultYaml(), true);
        try {
            h.plugin.onEnable();
            assertTrue(h.prepareEntered.await(3, TimeUnit.SECONDS));
            assertTrue(h.manager.listenerCount() > 0, "启动早期必须注册事件缓冲监听器");
            UUID id = UUID.randomUUID();
            h.fire(preLogin(id, "Canceled"));
            Fakes.FakePlayer player = new Fakes.FakePlayer(id, "Canceled", h.world.proxy(), 0, 64, 0, 0, 0);
            h.fire(new PlayerJoinEvent(player.proxy(), Component.empty()));

            long start = System.nanoTime();
            h.plugin.onDisable();
            long disableMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(disableMs < 300, "disable 不得在主线程等待慢磁盘，实际 " + disableMs + "ms");
            assertFalse(h.plugin.isReady());
            assertTrue(HandlerList.getRegisteredListeners(h.plugin).isEmpty(),
                    "disable 必须注销所有已注册监听器");
            assertEquals(0, h.manager.listenerCount(), "启动事件缓冲监听器必须注销");
            CompletableFuture<?> ready = (CompletableFuture<?>) publicMethod("whenReady").invoke(h.plugin);
            assertTrue(ready.isCompletedExceptionally(), "启动被取消时 whenReady() 必须异常完成");

            h.prepareRelease.countDown();
            h.plugin.shutdownDrainFuture().get(30, TimeUnit.SECONDS);
            h.awaitCondition(() -> !h.ioThreadAlive(), 5_000, "取消启动后 XrWarp-IO 线程必须结束");
            h.pumpFor(100);
            assertNull(player.bedSpawn, "已取消的启动不得处理缓存事件");
            assertFalse(h.plugin.isReady());
        } finally {
            h.close();
        }
    }

    @Test
    @Timeout(30)
    void corruptAuxStartupFailsReadyFutureAndUnregistersEarlyListener() throws Exception {
        Harness h = new Harness(TestSupport.defaultYaml(), false, true);
        try {
            Path worlds = h.dir.resolve("worlds.yml");
            Files.writeString(worlds, "world: [broken\n");
            h.plugin.onEnable();
            h.prepareRelease.countDown();
            h.awaitCondition(h.manager.disableCalled::get, 15_000, "损坏 aux 配置应触发停用");
            h.awaitCondition(() -> {
                h.drainMain();
                return h.manager.disableCalled.get();
            }, 15_000, "损坏 aux 配置应回主线程停用");
            assertFalse(h.plugin.isReady());
            CompletableFuture<?> ready = (CompletableFuture<?>) publicMethod("whenReady").invoke(h.plugin);
            assertTrue(ready.isCompletedExceptionally(), "启动失败时 whenReady() 必须异常完成");
            assertThrows(IllegalStateException.class, h.plugin::config,
                    "失败后 config() 不得返回内置示例或空壳");
            assertTrue(HandlerList.getRegisteredListeners(h.plugin).isEmpty(),
                    "启动失败必须立即注销早期监听器");
            assertEquals("world: [broken\n", Files.readString(worlds), "损坏文件不得被覆盖");
            System.out.println("[StartupReadinessRaceTest] corruptStartup readyFailed=true listeners=0");
        } finally {
            try {
                h.plugin.onDisable();
                h.plugin.shutdownDrainFuture().get(10, TimeUnit.SECONDS);
            } catch (Throwable ignored) {
                // cleanup
            }
            h.close();
        }
    }

    private static Method publicMethod(String name) throws NoSuchMethodException {
        try {
            return XrWarpPlugin.class.getMethod(name);
        } catch (NoSuchMethodException e) {
            fail("XrWarpPlugin 缺少公共就绪契约方法：" + name);
            return null;
        }
    }

    private static AsyncPlayerPreLoginEvent preLogin(UUID id, String name) throws Exception {
        PlayerProfile profile = (PlayerProfile) Proxy.newProxyInstance(
                PlayerProfile.class.getClassLoader(), new Class<?>[]{PlayerProfile.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getId", "getUniqueId" -> id;
                    case "getName" -> name;
                    case "hashCode" -> id.hashCode();
                    case "equals" -> proxy == args[0];
                    case "toString" -> name + "/" + id;
                    default -> Fakes.defaultValue(method.getReturnType());
                });
        try {
            return AsyncPlayerPreLoginEvent.class
                    .getConstructor(String.class, InetAddress.class, UUID.class, boolean.class,
                            PlayerProfile.class)
                    .newInstance(name, InetAddress.getLoopbackAddress(), id, false, profile);
        } catch (NoSuchMethodException legacy) {
            return AsyncPlayerPreLoginEvent.class
                    .getConstructor(String.class, InetAddress.class, UUID.class, PlayerProfile.class)
                    .newInstance(name, InetAddress.getLoopbackAddress(), id, profile);
        }
    }

    private static PlayerConfigurationConnection connection(UUID id, String name) {
        PlayerProfile profile = (PlayerProfile) Proxy.newProxyInstance(
                PlayerProfile.class.getClassLoader(), new Class<?>[]{PlayerProfile.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getId", "getUniqueId" -> id;
                    case "getName" -> name;
                    case "hashCode" -> id.hashCode();
                    case "equals" -> proxy == args[0];
                    case "toString" -> name + "/" + id;
                    default -> Fakes.defaultValue(method.getReturnType());
                });
        return () -> profile;
    }

    private static final class Harness implements AutoCloseable {
        final Path dir;
        final YamlConfiguration yaml;
        final Fakes.FakeWorld world = Fakes.world("world");
        final Map<String, Object> events = new HashMap<>();
        final EventManager manager;
        final Server server;
        final Object previousServer;
        final Logger logger;
        final AtomicBoolean severeLogged = new AtomicBoolean();
        final Queue<Runnable> mainQueue = new ConcurrentLinkedQueue<>();
        final Queue<Runnable> delayedQueue = new ConcurrentLinkedQueue<>();
        final ExecutorService asyncExecutor;
        final BukkitScheduler schedulerProxy;
        final CountDownLatch prepareEntered;
        final CountDownLatch prepareRelease;
        final XrWarpPlugin plugin;
        Database seedDatabase;
        FirstJoinStore seedStore;
        final List<String> logLines = new ArrayList<>();

        Harness(YamlConfiguration yaml, boolean ignored) throws Exception {
            this(yaml, ignored, false);
        }

        @SuppressWarnings("unchecked")
        Harness(YamlConfiguration yaml, boolean ignored, boolean skipConfigFile) throws Exception {
            this.yaml = yaml;
            this.dir = Files.createTempDirectory("xrwarp-startup-race-");
            yaml.set("rtp.pool.enabled", false);
            yaml.set("modules.rtp", true);
            yaml.set("modules.join", true);
            yaml.set("storage.type", "h2");
            // P2-01：每个 Harness 使用独立内存库，避免 Windows/H2 对同一文件反复开闭后只读。
            yaml.set("storage.h2.file", "mem:xrwarp_race_"
                    + UUID.randomUUID().toString().replace("-", ""));
            yaml.set("storage.h2.auto-server", false);
            if (!skipConfigFile) {
                yaml.save(dir.resolve("config.yml").toFile());
            }
            BukkitBootstrap.install();
            world.chunkLoaded = true;
            Map<String, World> worlds = Map.of("world", world.proxy());
            Map<UUID, Player> players = new HashMap<>();
            events.put("players", players);
            logger = Logger.getLogger("StartupReadinessRace-" + System.nanoTime());
            logger.setUseParentHandlers(false);
            logger.addHandler(new Handler() {
                @Override public void publish(LogRecord record) {
                    logLines.add(record.getLevel() + " " + record.getMessage());
                    if (record.getLevel().intValue() >= Level.SEVERE.intValue()) severeLogged.set(true);
                }
                @Override public void flush() { }
                @Override public void close() { }
            });
            prepareEntered = new CountDownLatch(1);
            prepareRelease = new CountDownLatch(1);
            asyncExecutor = Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "StartupRace-Async");
                t.setDaemon(true);
                return t;
            });
            schedulerProxy = (BukkitScheduler) Proxy.newProxyInstance(
                    BukkitScheduler.class.getClassLoader(), new Class<?>[]{BukkitScheduler.class},
                    (p, m, a) -> switch (m.getName()) {
                        case "runTask" -> {
                            mainQueue.add((Runnable) a[1]);
                            yield null;
                        }
                        case "runTaskAsynchronously" -> {
                            asyncExecutor.execute((Runnable) a[1]);
                            yield null;
                        }
                        case "runTaskLater" -> {
                            delayedQueue.add((Runnable) a[1]);
                            yield null;
                        }
                        case "runTaskTimer" -> fakeTask();
                        case "cancelTasks" -> null;
                        default -> Fakes.defaultValue(m.getReturnType());
                    });
            manager = new EventManager();
            Object services = null;
            Messenger messenger = (Messenger) Proxy.newProxyInstance(Messenger.class.getClassLoader(),
                    new Class<?>[]{Messenger.class}, (p, m, a) -> switch (m.getName()) {
                        case "isOutgoingChannelRegistered", "isIncomingChannelRegistered" -> false;
                        default -> Fakes.defaultValue(m.getReturnType());
                    });
            server = (Server) Proxy.newProxyInstance(Server.class.getClassLoader(),
                    new Class<?>[]{Server.class}, (p, m, a) -> switch (m.getName()) {
                        case "getScheduler" -> schedulerProxy;
                        case "getPluginManager" -> manager.proxy();
                        // 测试桩不提供真实 NMS 类；返回 null 让能力探测走兼容放行且不写全局缓存。
                        case "getMinecraftVersion" -> null;
                        case "getPluginCommand" -> null;
                        case "getWorld" -> a != null && a.length == 1 && a[0] instanceof String n
                                ? worlds.get(n) : null;
                        case "getWorlds" -> new ArrayList<>(worlds.values());
                        case "getPlayer" -> a != null && a.length == 1 && a[0] instanceof UUID u
                                ? ((Map<UUID, Player>) events.get("players")).get(u) : null;
                        case "getOnlinePlayers" -> new ArrayList<>(((Map<UUID, Player>) events.get("players")).values());
                        case "getOfflinePlayer" -> offline(a != null && a.length == 1 && a[0] instanceof UUID u ? u : null);
                        case "getServicesManager" -> services;
                        case "getMessenger" -> messenger;
                        case "isPrimaryThread" -> true;
                        case "getName" -> "StartupRaceServer";
                        case "getLogger" -> logger;
                        case "toString" -> "StartupRaceServer";
                        case "hashCode" -> System.identityHashCode(p);
                        case "equals" -> p == a[0];
                        default -> Fakes.defaultValue(m.getReturnType());
                    });
            Field serverField = Bukkit.class.getDeclaredField("server");
            serverField.setAccessible(true);
            previousServer = serverField.get(null);
            serverField.set(null, server);

            plugin = UnsafeAllocator.allocate(XrWarpPlugin.class);
            setField(plugin, "dataFolder", dir.toFile());
            setField(plugin, "logger", logger);
            setField(plugin, "classLoader", XrWarpPlugin.class.getClassLoader());
            setField(plugin, "description", new PluginDescriptionFile(
                    "XrWarp", "2.3.2", "com.xrwarp.XrWarpPlugin"));
            setField(plugin, "server", server);
            setField(plugin, "disabling", new AtomicBoolean(false));
            setField(plugin, "enabled", new AtomicBoolean(false));
            plugin.startupConfigPreparer = new ConfigFilePreparer(plugin) {
                @Override boolean prepare() {
                    prepareEntered.countDown();
                    try {
                        if (!prepareRelease.await(30, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("slow startup latch timeout");
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("interrupted", e);
                    }
                    return super.prepare();
                }
            };
        }

        private static BukkitTask fakeTask() {
            return (BukkitTask) Proxy.newProxyInstance(BukkitTask.class.getClassLoader(),
                    new Class<?>[]{BukkitTask.class}, (p, m, a) -> switch (m.getName()) {
                        case "isCancelled" -> false;
                        case "getTaskId" -> 0;
                        case "toString" -> "FakeTask";
                        default -> Fakes.defaultValue(m.getReturnType());
                    });
        }

        private OfflinePlayer offline(UUID id) {
            return (OfflinePlayer) Proxy.newProxyInstance(OfflinePlayer.class.getClassLoader(),
                    new Class<?>[]{OfflinePlayer.class}, (p, m, a) -> switch (m.getName()) {
                        case "getUniqueId" -> id == null ? new UUID(0, 0) : id;
                        case "getName" -> "Offline";
                        case "hasPlayedBefore" -> Fakes.offlineHasPlayedBefore;
                        case "isOnline" -> false;
                        case "hashCode" -> id == null ? 0 : id.hashCode();
                        case "equals" -> p == a[0];
                        default -> Fakes.defaultValue(m.getReturnType());
                    });
        }

        /** P2-01：整个测试复用同一内存库与同一 FirstJoinStore，禁止每次 seed 反复开闭数据库。 */
        private void ensureSeedStore() throws Exception {
            if (seedStore != null) return;
            Plugin configPlugin = Fakes.plugin(dir, yaml);
            XrConfig cfg = new XrConfig(configPlugin);
            XrConfig.StorageSettings storage = cfg.storage();
            Logger log = Logger.getLogger("StartupRaceSeed-" + System.nanoTime());
            log.setUseParentHandlers(false);
            seedDatabase = Database.open(storage, dir, log);
            seedStore = new FirstJoinStore(seedDatabase, log);
            assertTrue(seedStore.load(), "测试种子存储必须只加载一次并保持健康");
        }

        void seedPending(UUID id, double x, double y, double z) throws Exception {
            ensureSeedStore();
            assertTrue(seedStore.put(new FirstJoinRecord(id, "world", x, y, z, 30f, 5f,
                    FirstJoinRecord.State.PENDING, System.currentTimeMillis())),
                    "测试种子写入失败（同一存储实例连续 seed 不得降级为只读）: " + id);
        }

        FirstJoinRecord record(UUID id) {
            return plugin.firstJoinStore().get(id).orElseThrow();
        }

        FirstJoinRecord.State recordState(UUID id) {
            try {
                return plugin.firstJoinStore().get(id).map(FirstJoinRecord::state).orElse(null);
            } catch (Throwable t) {
                return null;
            }
        }

        void fire(Event event) {
            HandlerList handlers = event.getHandlers();
            for (RegisteredListener listener : handlers.getRegisteredListeners()) {
                try {
                    listener.callEvent(event);
                } catch (org.bukkit.event.EventException e) {
                    throw new IllegalStateException("事件分发失败: " + e.getMessage(), e);
                }
            }
        }

        void drainMain() {
            Runnable task;
            while ((task = mainQueue.poll()) != null) task.run();
        }

        void runDelayed() {
            Runnable task;
            while ((task = delayedQueue.poll()) != null) task.run();
        }

        void pumpUntil(BooleanSupplier condition, long timeoutMs, String message) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            while (System.nanoTime() < deadline) {
                drainMain();
                if (condition.getAsBoolean()) return;
                Thread.sleep(5);
            }
            drainMain();
            if (!condition.getAsBoolean()) {
                fail(message + "；elapsed=" + timeoutMs + "ms listeners=" + manager.listenerCount()
                        + " ready=" + plugin.isReady() + " logTail=" + logLines
                        .subList(Math.max(0, logLines.size() - 12), logLines.size()));
            }
        }

        void pumpFor(long ms) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms);
            while (System.nanoTime() < deadline) {
                drainMain();
                runDelayed();
                Thread.sleep(5);
            }
            drainMain();
        }

        void awaitCondition(BooleanSupplier condition, long timeoutMs, String message) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            while (System.nanoTime() < deadline) {
                drainMain();
                if (condition.getAsBoolean()) return;
                Thread.sleep(5);
            }
            if (!condition.getAsBoolean()) {
                fail(message + "；elapsed=" + timeoutMs + "ms logTail=" + logLines
                        .subList(Math.max(0, logLines.size() - 20), logLines.size()));
            }
        }

        boolean ioThreadAlive() {
            return Thread.getAllStackTraces().keySet().stream()
                    .anyMatch(t -> t.isAlive() && "XrWarp-IO".equals(t.getName()));
        }

        private static void setField(Object target, String name, Object value) throws Exception {
            Class<?> type = target.getClass();
            while (type != null) {
                try {
                    Field field = type.getDeclaredField(name);
                    field.setAccessible(true);
                    UnsafeAllocator.putObject(target, field, value);
                    return;
                } catch (NoSuchFieldException e) {
                    type = type.getSuperclass();
                }
            }
            throw new NoSuchFieldException(name);
        }

        @Override
        public void close() {
            prepareRelease.countDown();
            try {
                if (plugin != null) {
                    HandlerList.unregisterAll(plugin);
                    if (plugin.isReady() || true) {
                        try { plugin.onDisable(); } catch (Throwable ignored) { }
                    }
                    try { plugin.shutdownDrainFuture().get(5, TimeUnit.SECONDS); } catch (Throwable ignored) { }
                }
            } finally {
                asyncExecutor.shutdownNow();
                try {
                    if (seedStore != null) seedStore.close();
                } catch (Throwable ignored) { }
                try {
                    if (seedDatabase != null) seedDatabase.close();
                } catch (Throwable ignored) { }
                try {
                    Field serverField = Bukkit.class.getDeclaredField("server");
                    serverField.setAccessible(true);
                    serverField.set(null, previousServer);
                } catch (Throwable ignored) { }
                if (plugin != null) HandlerList.unregisterAll(plugin);
            }
        }

        /** 最小事件总线：用真实 HandlerList 注册，验证产品调用 HandlerList.unregisterAll 能清理。 */
        private static final class EventManager {
            final AtomicBoolean disableCalled = new AtomicBoolean();
            final List<RegisteredListener> registered = new ArrayList<>();
            private final PluginManager proxy;

            @SuppressWarnings("unchecked")
            EventManager() {
                proxy = (PluginManager) Proxy.newProxyInstance(PluginManager.class.getClassLoader(),
                        new Class<?>[]{PluginManager.class}, (p, m, a) -> switch (m.getName()) {
                            case "registerEvents" -> {
                                registerEvents((org.bukkit.event.Listener) a[0], (Plugin) a[1]);
                                yield null;
                            }
                            case "registerEvent" -> {
                                registerEvent((Class<? extends Event>) a[0],
                                        (org.bukkit.event.Listener) a[1],
                                        (org.bukkit.event.EventPriority) a[2],
                                        (EventExecutor) a[3], (Plugin) a[4]);
                                yield null;
                            }
                            case "disablePlugin" -> {
                                disableCalled.set(true);
                                yield null;
                            }
                            case "getPlugin" -> null;
                            case "isPluginEnabled" -> false;
                            case "getPlugins" -> new Plugin[0];
                            case "getPermission" -> null;
                            case "toString" -> "StartupRacePluginManager";
                            case "hashCode" -> System.identityHashCode(p);
                            case "equals" -> p == a[0];
                            default -> Fakes.defaultValue(m.getReturnType());
                        });
            }

            PluginManager proxy() {
                return proxy;
            }

            int listenerCount() {
                int count = 0;
                for (HandlerList list : HandlerList.getHandlerLists()) {
                    count += list.getRegisteredListeners().length;
                }
                return count;
            }

            void registerEvents(org.bukkit.event.Listener listener, Plugin plugin) {
                for (Method method : listener.getClass().getMethods()) {
                    EventHandler handler = method.getAnnotation(EventHandler.class);
                    if (handler == null || method.getParameterCount() != 1) continue;
                    Class<?> param = method.getParameterTypes()[0];
                    if (!Event.class.isAssignableFrom(param)) continue;
                    @SuppressWarnings("unchecked")
                    Class<? extends Event> eventClass = (Class<? extends Event>) param;
                    EventExecutor executor = (l, event) -> {
                        try {
                            method.invoke(l, event);
                        } catch (InvocationTargetException e) {
                            Throwable cause = e.getCause();
                            if (cause instanceof RuntimeException re) throw re;
                            if (cause instanceof Error err) throw err;
                            throw new IllegalStateException(cause);
                        } catch (ReflectiveOperationException e) {
                            throw new IllegalStateException(e);
                        }
                    };
                    registerEvent(eventClass, listener, handler.priority(), executor, plugin);
                }
            }

            @SuppressWarnings("unchecked")
            void registerEvent(Class<? extends Event> eventClass, org.bukkit.event.Listener listener,
                               org.bukkit.event.EventPriority priority, EventExecutor executor, Plugin plugin) {
                RegisteredListener rl = new RegisteredListener(listener, executor, priority, plugin, false);
                try {
                    HandlerList list = (HandlerList) eventClass.getMethod("getHandlerList").invoke(null);
                    list.register(rl);
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException("事件缺少 getHandlerList: " + eventClass, e);
                }
                registered.add(rl);
            }
        }
    }
}
