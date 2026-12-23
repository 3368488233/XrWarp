package com.xrwarp.module;

import com.xrwarp.config.XrConfig;
import com.xrwarp.model.SearchTicket;
import com.xrwarp.random.RandomEngine;
import com.xrwarp.random.RegionSpec;
import com.xrwarp.random.SafetyGate;
import com.xrwarp.random.SpotPoolManager;
import com.xrwarp.scheduler.SchedulerAdapter;
import com.xrwarp.store.WorldVisitStore;
import com.xrwarp.util.Messages;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
import org.bukkit.plugin.Plugin;

import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 按世界首次进入：每个世界独立配置、独立记录（UUID + 世界），每名玩家在每个世界只触发一次。
 *
 * <p>与全服“首次进服”完全分离：老玩家第一次去末地/下界也会触发；未配置 first-entry 的世界行为不变。
 * 进入流程全部异步：主线程只登记尝试和改世界事件，先在专用写线程原子抢占 PENDING，
 * 再从点池/实时搜索取安全点，回实体线程真实传送并核对实际落点，成功才写 DONE；
 * 搜索失败、玩家退出、切世界、关服或重载都释放本次 PENDING，下次进入可重试。</p>
 */
public final class WorldFirstEntryService implements Listener {

    interface SpotSource {
        CompletableFuture<SearchTicket.LocationHolder> find(Player player, UUID uuid,
                                                            RegionSpec region, long timeoutMs);
    }

    private static final long HANDLED_TTL_MILLIS = 10 * 60_000L;
    private static final int MAX_ATTEMPTS = 2;
    private static final int MAX_DONE_WRITES = 3;
    private static final long TELEPORT_TIMEOUT_SECONDS = 10L;
    private static final double LANDING_TOLERANCE = 4.0;

    enum Stage { QUEUED, CLAIMING, SEARCH_QUEUED, SEARCHING, CHUNK_WAIT, TELEPORTING, VERIFYING }

    static final class Attempt {
        final UUID uuid;
        final String key;
        final String worldName;
        final long createdAt = System.currentTimeMillis();
        volatile Stage stage = Stage.QUEUED;
        volatile long stageAt = createdAt;
        volatile SearchTicket.LocationHolder targetHolder;
        volatile World targetWorld;
        final AtomicBoolean beginRan = new AtomicBoolean();
        final String claimId = UUID.randomUUID().toString();
        final AtomicBoolean releaseSubmitted = new AtomicBoolean();
        volatile boolean claimSubmitted;
        volatile boolean finished;
        volatile boolean cancelled;
        volatile boolean teleporting;
        volatile boolean cancelRequested;
        final AtomicInteger searchAttempt = new AtomicInteger();

        Attempt(UUID uuid, String key, String worldName) {
            this.uuid = uuid;
            this.key = key;
            this.worldName = worldName;
        }

        void markStage(Stage next) {
            stage = next;
            stageAt = System.currentTimeMillis();
        }
    }

    final XrConfig config;
    private final WorldVisitStore store;
    private final SpotPoolManager pools;
    final SchedulerAdapter scheduler;
    private final SpotSource source;
    final Logger logger;
    private final ConcurrentHashMap<UUID, Attempt> active = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> handled = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, String> lastKnownWorld = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> retryAfter = new ConcurrentHashMap<>();
    private final WorldFirstEntryWatchdog watchdog;
    private final Runnable watchdogHandle;
    volatile boolean closed;
    private volatile long lastWarnAt;
    private volatile long lastPruneAt;

    public WorldFirstEntryService(Plugin plugin, XrConfig config, WorldVisitStore store,
                                  SpotPoolManager pools, RandomEngine engine,
                                  SchedulerAdapter scheduler) {
        this(plugin, config, store, pools, scheduler, WorldFirstEntrySearch.defaultSource(pools, engine));
    }

    WorldFirstEntryService(Plugin plugin, XrConfig config, WorldVisitStore store,
                           SpotPoolManager pools, SchedulerAdapter scheduler, SpotSource source) {
        this.config = config;
        this.store = store;
        this.pools = pools;
        this.scheduler = scheduler;
        this.source = source == null ? (p, u, r, t) -> CompletableFuture.completedFuture(null) : source;
        this.logger = plugin.getLogger();
        WorldFirstEntrySearch.warnMissingWorlds(config, logger);
        if (!config.worldFirstEntries().isEmpty() && (store == null || !store.available())) {
            logger.warning("按世界首次进入存储不可用，按世界首次进入保持停用（fail-closed，不会跳过校验传送）");
        }
        Runnable handle = null;
        this.watchdog = new WorldFirstEntryWatchdog(this, scheduler);
        try {
            handle = scheduler.runTimer(watchdog::poll, 20L, 20L);
        } catch (Throwable timerError) {
            logger.log(Level.FINE, "按世界首次进入世界变化守护定时器启动失败", timerError);
        }
        this.watchdogHandle = handle;
    }

    /** 守护线程/实体线程回调：检测静默换世界，并自愈区域转移期间被静默退休的调度任务。 */
    void checkWorldChangeFromWatchdog(Player player, UUID uuid) {
        if (closed) return;
        if (player == null || !player.isOnline()) {
            lastKnownWorld.remove(uuid);
            return;
        }
        World world = player.getWorld();
        if (world == null) return;
        String current = world.getName();
        String previous = lastKnownWorld.put(uuid, current);
        if (previous == null || !current.equalsIgnoreCase(previous)) {
            scheduleEntry(player, world, 1L);
            return;
        }
        ensureAttemptAlive(player, world, uuid, current);
    }

    private void ensureAttemptAlive(Player player, World world, UUID uuid, String current) {
        if (closed || config.worldFirstEntry(current) == null || store == null || !store.available()) return;
        String key = key(uuid, current);
        long now = System.currentTimeMillis();
        if (isHandled(key, now)) {
            retryAfter.remove(key);
            return;
        }
        Attempt existing = active.get(uuid);
        if (existing != null && !existing.finished && !existing.cancelled
                && existing.worldName.equalsIgnoreCase(current)) {
            if (!existing.beginRan.get()) {
                if (now - existing.createdAt > 2000L) {
                    try {
                        scheduler.runAtEntity(player, () -> beginAttempt(player, existing));
                    } catch (Throwable retryError) {
                        logger.log(Level.FINE, "按世界首次进入守护重投递失败，下一次周期重试", retryError);
                    }
                }
            } else {
                watchdog.recoverStalled(player, world, existing, now);
            }
            return;
        }
        Long until = retryAfter.get(key);
        if (until != null && now < until) return;
        scheduleEntry(player, world, 1L);
    }

    /** 首次进入某世界（进服后 2 tick，给全服首登留出最终落定和补偿窗口）。 */
    public void onJoin(PlayerJoinEvent event) {
        if (event == null || event.getPlayer() == null) return;
        Player player = event.getPlayer();
        World world = player.getWorld();
        if (world != null) lastKnownWorld.put(player.getUniqueId(), world.getName());
        scheduleEntry(player, world, 2L);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        if (event == null || event.getPlayer() == null) return;
        Player player = event.getPlayer();
        World to = player.getWorld();
        if (to == null || (event.getFrom() != null
                && to.getName().equalsIgnoreCase(event.getFrom().getName()))) {
            return;
        }
        lastKnownWorld.put(player.getUniqueId(), to.getName());
        scheduleEntry(player, to, 1L);
    }

    /** 退出/切服清理：立即取消进行中的尝试并释放 PENDING，结果回调不会再传送。 */
    public void onQuit(PlayerQuitEvent event) {
        if (event == null || event.getPlayer() == null) return;
        onQuit(event.getPlayer());
    }

    public void onQuit(Player player) {
        if (player == null) return;
        lastKnownWorld.remove(player.getUniqueId());
        Attempt attempt = active.get(player.getUniqueId());
        if (attempt == null) return;
        if (attempt.stage == Stage.VERIFYING && attempt.targetHolder != null && attempt.targetWorld != null) {
            XrConfig.WorldFirstEntrySettings settings = config.worldFirstEntry(attempt.worldName);
            if (settings != null) {
                SearchTicket.LocationHolder holder = attempt.targetHolder;
                finishTeleportSuccess(attempt, settings, holder.x, holder.y, holder.z,
                        player.getName(), null);
                return;
            }
        }
        cancelAttempt(attempt);
    }

    /**
     * 全服首次进服已经在该世界完成落点：直接把该世界登记为已访问并抑制同世界的按世界首次传送，
     * 保证两条链路同时命中时只执行一次、不会二次传送。
     */
    public void onGlobalFirstJoinLanded(Player player, String worldName) {
        if (closed || player == null || worldName == null || worldName.isBlank()) return;
        XrConfig.WorldFirstEntrySettings settings = config.worldFirstEntry(worldName);
        if (settings == null) return;
        String key = key(player.getUniqueId(), worldName);
        long now = System.currentTimeMillis();
        if (isHandled(key, now)) return;
        Location location = player.getLocation();
        if (location == null || !Double.isFinite(location.getX())
                || !Double.isFinite(location.getY()) || !Double.isFinite(location.getZ())) {
            return;
        }
        if (store == null || !store.available()) return;
        handled.put(key, now + HANDLED_TTL_MILLIS);
        retryAfter.remove(key);
        pruneHandled(now);
        UUID uuid = player.getUniqueId();
        persistMarkDone(uuid, worldName, key, location.getX(), location.getY(), location.getZ(), now, 1);
    }

    /** 全服首登真实落点写入按世界首次进入记录；瞬时写失败重试，仍失败则本运行期持续抑制重复传送。 */
    private void persistMarkDone(UUID uuid, String worldName, String key,
                                 double x, double y, double z, long now, int tryNo) {
        if (store == null) return;
        CompletableFuture<Boolean> future;
        try {
            future = store.markDoneAsync(uuid, worldName, x, y, z, now);
        } catch (Throwable t) {
            future = CompletableFuture.completedFuture(false);
        }
        future.whenComplete((done, error) -> {
            if (error == null && Boolean.TRUE.equals(done)) {
                retryAfter.remove(key);
                return;
            }
            if (tryNo < MAX_DONE_WRITES && !closed) {
                try {
                    scheduler.runLater(() -> persistMarkDone(uuid, worldName, key, x, y, z, now, tryNo + 1),
                            20L * tryNo);
                    return;
                } catch (Throwable scheduleError) {
                    logger.log(Level.FINE, "按世界首次进入 DONE 重试调度失败（将保留运行期抑制）", scheduleError);
                }
            }
            handled.put(key, Long.MAX_VALUE);
            warnRateLimited("全服首登落点同步到按世界首次进入记录失败（已在本服抑制重复触发）："
                    + worldName + " / " + uuid);
        });
    }

    void scheduleEntry(Player player, World world, long delayTicks) {
        if (closed || player == null || world == null) return;
        UUID uuid = player.getUniqueId();
        String worldName = world.getName();
        lastKnownWorld.put(uuid, worldName);
        Attempt previous = active.get(uuid);
        if (previous != null && !previous.finished && !previous.cancelled
                && previous.worldName.equalsIgnoreCase(worldName)) {
            return;
        }
        if (config.worldFirstEntry(worldName) == null) {
            if (previous != null) cancelAttempt(previous);
            return;
        }
        if (store == null || !store.available()) {
            if (previous != null) cancelAttempt(previous);
            warnRateLimited("按世界首次进入存储不可用，跳过本次触发：world=" + worldName);
            return;
        }
        String key = key(uuid, worldName);
        long now = System.currentTimeMillis();
        if (isHandled(key, now)) {
            if (previous != null) cancelAttempt(previous);
            return;
        }
        Attempt attempt = new Attempt(uuid, key, worldName);
        if (previous != null) cancelAttempt(previous);
        active.put(uuid, attempt);
        try {
            scheduler.runAtEntityLater(player, () -> beginAttempt(player, attempt), Math.max(1L, delayTicks));
        } catch (Throwable t) {
            cancelAttempt(attempt);
            warnRateLimited("按世界首次进入调度触发失败：" + t.getMessage());
        }
    }

    private void beginAttempt(Player player, Attempt attempt) {
        if (!attempt.beginRan.compareAndSet(false, true)) return;
        if (!isActive(player, attempt)) {
            cancelAttempt(attempt);
            return;
        }
        XrConfig.WorldFirstEntrySettings settings = config.worldFirstEntry(attempt.worldName);
        if (settings == null || store == null || !store.available()) {
            cancelAttempt(attempt);
            return;
        }
        if (isHandled(attempt.key, System.currentTimeMillis())) {
            attempt.finished = true;
            active.remove(attempt.uuid, attempt);
            return;
        }
        attempt.claimSubmitted = true;
        attempt.markStage(Stage.CLAIMING);
        long now = System.currentTimeMillis();
        CompletableFuture<WorldVisitStore.ClaimOutcome> claim;
        try {
            claim = store.claimAsync(attempt.uuid, attempt.worldName, attempt.claimId, now);
        } catch (Throwable t) {
            cancelAttempt(attempt);
            warnRateLimited("按世界首次进入提交认领失败：" + t.getMessage());
            return;
        }
        claim.whenComplete((outcome, error) -> {
            if (error != null || outcome == null || !outcome.ok() || !outcome.acquired()) {
                if (error != null || outcome == null || !outcome.ok()) {
                    warnRateLimited("按世界首次进入抢占记录失败（fail-closed）：" + attempt.worldName);
                }
                // 未取得认领时无需再发删除；若并发取消已提交释放，由写线程顺序兜底。
                attempt.claimSubmitted = false;
                cancelAttempt(attempt);
                return;
            }
            if (!stillTracked(attempt)) {
                releaseClaim(attempt);
                return;
            }
            attempt.markStage(Stage.SEARCH_QUEUED);
            try {
                scheduler.runAtEntity(player, () -> {
                    if (!isActive(player, attempt)) {
                        cancelAttempt(attempt);
                        return;
                    }
                    startSearch(player, attempt);
                });
            } catch (Throwable t) {
                cancelAttempt(attempt);
                warnRateLimited("按世界首次进入回实体线程失败：" + t.getMessage());
            }
        });
    }

    private void startSearch(Player player, Attempt attempt) {
        if (!isActive(player, attempt)) {
            cancelAttempt(attempt);
            return;
        }
        XrConfig.WorldFirstEntrySettings settings = config.worldFirstEntry(attempt.worldName);
        if (settings == null) {
            cancelAttempt(attempt);
            return;
        }
        if (isHandled(attempt.key, System.currentTimeMillis())) {
            cancelAttempt(attempt);
            return;
        }
        int attemptNumber = attempt.searchAttempt.incrementAndGet();
        attempt.markStage(Stage.SEARCHING);
        long timeout = attemptNumber == 1
                ? settings.timeoutMs() : Math.max(500, settings.timeoutMs() / 2);
        CompletableFuture<SearchTicket.LocationHolder> future;
        try {
            future = source.find(player, attempt.uuid, settings.region(), timeout);
        } catch (Throwable t) {
            future = CompletableFuture.completedFuture(null);
            logger.log(Level.FINE, "按世界首次进入安全点搜索异常，按无落点重试", t);
        }
        if (future == null) {
            handleSearchResult(player, attempt, null);
            return;
        }
        try {
            future.orTimeout(Math.max(300L, timeout + 250L), TimeUnit.MILLISECONDS)
                    .exceptionally(error -> null)
                    .whenComplete((holder, error) -> {
                        // 异步回调只做线程安全的状态检查，不触碰 Player/World；回实体线程再读取位置。
                        if (!stillTracked(attempt)) return;
                        try {
                            scheduler.runAtEntity(player, () -> handleSearchResult(player, attempt, holder));
                        } catch (Throwable t) {
                            cancelAttempt(attempt);
                        }
                    });
        } catch (Throwable t) {
            cancelAttempt(attempt);
        }
    }

    private void handleSearchResult(Player player, Attempt attempt,
                                    SearchTicket.LocationHolder holder) {
        if (!isActive(player, attempt)) {
            cancelAttempt(attempt);
            return;
        }
        XrConfig.WorldFirstEntrySettings settings = config.worldFirstEntry(attempt.worldName);
        if (settings == null) {
            cancelAttempt(attempt);
            return;
        }
        if (holder == null || !WorldFirstEntrySearch.validHolder(holder, attempt.worldName, settings.region())) {
            retryOrRelease(player, attempt);
            return;
        }
        World world = Bukkit.getWorld(holder.world);
        if (world == null) world = Bukkit.getWorld(attempt.worldName);
        if (world == null) {
            retryOrRelease(player, attempt);
            return;
        }
        World targetWorld = world;
        String playerName = player.getName();
        int chunkX = ((int) Math.floor(holder.x)) >> 4;
        int chunkZ = ((int) Math.floor(holder.z)) >> 4;
        boolean loaded;
        try {
            loaded = world.isChunkLoaded(chunkX, chunkZ);
        } catch (Throwable chunkCheckError) {
            logger.log(Level.FINE, "按世界首次进入检查区块加载状态失败，按未加载处理", chunkCheckError);
            loaded = false;
        }
        if (loaded) {
            beginTeleport(player, attempt, settings, holder, targetWorld, playerName);
            return;
        }
        CompletableFuture<Chunk> chunkFuture;
        attempt.markStage(Stage.CHUNK_WAIT);
        try {
            chunkFuture = world.getChunkAtAsync(chunkX, chunkZ, true);
        } catch (Throwable chunkApiError) {
            logger.log(Level.FINE, "按世界首次进入异步加载区块不可用，回退直接传送", chunkApiError);
            chunkFuture = null;
        }
        if (chunkFuture == null) {
            beginTeleport(player, attempt, settings, holder, targetWorld, playerName);
            return;
        }
        chunkFuture.orTimeout(5, TimeUnit.SECONDS).whenComplete((chunk, error) -> {
            if (!stillTrackedForTeleport(attempt)) return;
            try {
                scheduler.runAtEntity(player, () -> {
                    if (!isActive(player, attempt)) {
                        cancelAttempt(attempt);
                        return;
                    }
                    if (error != null) {
                        retryOrRelease(player, attempt);
                        return;
                    }
                    beginTeleport(player, attempt, settings, holder, targetWorld, playerName);
                });
            } catch (Throwable scheduleError) {
                logger.log(Level.FINE, "按世界首次进入区块就绪回调调度失败", scheduleError);
                cancelAttempt(attempt);
            }
        });
    }

    /** 区块已异步就绪后，在玩家实体线程发起 teleportAsync，绝不阻塞主线程加载区块。 */
    private void beginTeleport(Player player, Attempt attempt, XrConfig.WorldFirstEntrySettings settings,
                               SearchTicket.LocationHolder holder, World world, String playerName) {
        if (!isActive(player, attempt)) {
            cancelAttempt(attempt);
            return;
        }
        if (!SafetyGate.insideBorder(world, holder.x, holder.z, 0)) {
            retryOrRelease(player, attempt);
            return;
        }
        Location target = new Location(world, holder.x, holder.y, holder.z, holder.yaw, holder.pitch);
        CompletableFuture<Boolean> future;
        synchronized (attempt) {
            if (!isActive(player, attempt)) {
                cancelAttempt(attempt);
                return;
            }
            attempt.teleporting = true;
            attempt.targetHolder = holder;
            attempt.targetWorld = world;
            attempt.markStage(Stage.TELEPORTING);
            try {
                future = player.teleportAsync(target, TeleportCause.PLUGIN);
            } catch (Throwable teleportError) {
                logger.log(Level.FINE, "按世界首次进入传送异常：" + playerName, teleportError);
                attempt.teleporting = false;
                future = CompletableFuture.completedFuture(false);
            }
            if (future == null) {
                attempt.teleporting = false;
                future = CompletableFuture.completedFuture(false);
            }
        }
        future.orTimeout(TELEPORT_TIMEOUT_SECONDS, TimeUnit.SECONDS).whenComplete((success, error) -> {
            if (error != null || !Boolean.TRUE.equals(success)) {
                failTeleport(attempt, playerName);
                return;
            }
            onTeleportAccepted(player, attempt, settings, holder, world, playerName);
        });
    }

    private void onTeleportAccepted(Player player, Attempt attempt, XrConfig.WorldFirstEntrySettings settings,
                                    SearchTicket.LocationHolder holder, World world, String playerName) {
        // teleportAsync 已成功：即便期间切世界使 active 表被新尝试替换，也必须收口这次在途传送与认领。
        if (attempt == null || attempt.finished || attempt.cancelled) return;
        attempt.markStage(Stage.VERIFYING);
        try {
            scheduler.runAtEntity(player,
                    () -> verifyTeleportResult(player, attempt, settings, holder, world, playerName));
            try {
                scheduler.runLater(() -> {
                    if (stillTracked(attempt) && attempt.stage == Stage.VERIFYING) {
                        finishTeleportSuccess(attempt, settings, holder.x, holder.y, holder.z,
                                playerName, player);
                    }
                }, 40L);
            } catch (Throwable fallbackError) {
                logger.log(Level.FINE, "按世界首次进入核对兜底调度失败", fallbackError);
            }
        } catch (Throwable scheduleError) {
            // 玩家已离线或调度器已关闭：teleportAsync 已确认成功，按目标落点落盘避免下次重复传送。
            logger.log(Level.FINE, "按世界首次进入落点核对调度失败，按已确认传送落盘", scheduleError);
            finishTeleportSuccess(attempt, settings, holder.x, holder.y, holder.z, playerName, null);
        }
    }

    void verifyTeleportResult(Player player, Attempt attempt, XrConfig.WorldFirstEntrySettings settings,
                                      SearchTicket.LocationHolder holder, World world, String playerName) {
        synchronized (attempt) {
            if (attempt.finished || attempt.cancelled) return;
        }
        if (closed || !player.isOnline()) {
            finishTeleportSuccess(attempt, settings, holder.x, holder.y, holder.z, playerName, null);
            return;
        }
        Location after = player.getLocation();
        boolean matched = after != null && after.getWorld() != null
                && after.getWorld().getName().equalsIgnoreCase(attempt.worldName)
                && Math.abs(after.getX() - holder.x) <= LANDING_TOLERANCE
                && Math.abs(after.getY() - holder.y) <= LANDING_TOLERANCE
                && Math.abs(after.getZ() - holder.z) <= LANDING_TOLERANCE
                && SafetyGate.insideBorder(world, after.getX(), after.getZ(), 0);
        if (!matched) {
            logger.warning("按世界首次进入传送后实际落点不匹配，释放本次认领等待下次重试："
                    + playerName + " -> " + attempt.worldName);
            failTeleport(attempt, playerName);
            return;
        }
        finishTeleportSuccess(attempt, settings, after.getX(), after.getY(), after.getZ(),
                playerName, player);
    }

    void failTeleport(Attempt attempt, String playerName) {
        synchronized (attempt) {
            if (attempt.finished || attempt.cancelled) return;
            attempt.teleporting = false;
        }
        logger.warning("按世界首次进入传送未生效，释放本次认领等待下次重试："
                + playerName + " -> " + attempt.worldName);
        cancelAttempt(attempt);
    }

    private void finishTeleportSuccess(Attempt attempt, XrConfig.WorldFirstEntrySettings settings,
                                       double x, double y, double z, String playerName, Player player) {
        synchronized (attempt) {
            if (attempt.finished || attempt.cancelled) return;
            attempt.teleporting = false;
            attempt.finished = true;
            active.remove(attempt.uuid, attempt);
        }
        long now = System.currentTimeMillis();
        handled.put(attempt.key, now + HANDLED_TTL_MILLIS);
        retryAfter.remove(attempt.key);
        pruneHandled(now);
        persistDone(attempt, x, y, z, now, 1, playerName);
        if (settings.sendMessage() && player != null && !attempt.cancelRequested) {
            try {
                scheduler.runAtEntity(player, () -> {
                    if (!closed && player.isOnline()) {
                        Messages.notifyOk(player, "world-first-entry.success",
                                "你第一次来到这个世界，已在随机落点安家。",
                                "world", attempt.worldName);
                    }
                });
            } catch (Throwable notifyError) {
                logger.log(Level.FINE, "按世界首次进入成功提示调度失败", notifyError);
            }
        }
    }

    /** 真实传送成功后持久化 DONE；瞬时写失败重试，仍失败则运行期持续抑制重复传送并告警。 */
    private void persistDone(Attempt attempt, double x, double y, double z, long now,
                             int tryNo, String playerName) {
        if (store == null) return;
        CompletableFuture<Boolean> future;
        try {
            future = store.available()
                    ? store.completeAsync(attempt.uuid, attempt.worldName, attempt.claimId, x, y, z, now)
                    : CompletableFuture.completedFuture(false);
        } catch (Throwable persistError) {
            future = CompletableFuture.completedFuture(false);
        }
        future.whenComplete((done, error) -> {
            if (error == null && Boolean.TRUE.equals(done)) {
                retryAfter.remove(attempt.key);
                return;
            }
            if (tryNo < MAX_DONE_WRITES && !closed) {
                try {
                    scheduler.runLater(() -> persistDone(attempt, x, y, z, now, tryNo + 1, playerName),
                            20L * tryNo);
                    return;
                } catch (Throwable scheduleError) {
                    logger.log(Level.FINE, "按世界首次进入 DONE 重试调度失败（将保留运行期抑制）", scheduleError);
                }
            }
            handled.put(attempt.key, Long.MAX_VALUE);
            warnRateLimited("按世界首次进入 DONE 写库失败（本次已真实传送，运行期内不会重复传送）："
                    + attempt.uuid + " / " + attempt.worldName + " / " + playerName);
        });
    }

    private void retryOrRelease(Player player, Attempt attempt) {
        if (!isActive(player, attempt)) {
            cancelAttempt(attempt);
            return;
        }
        if (attempt.searchAttempt.get() < MAX_ATTEMPTS) {
            try {
                scheduler.runAtEntityLater(player, () -> startSearch(player, attempt), 2L);
                return;
            } catch (Throwable t) {
                logger.log(Level.FINE, "按世界首次进入重试调度失败", t);
            }
        }
        cancelAttempt(attempt);
    }

    /** 线程安全状态检查：可在任意线程调用，不触碰 Bukkit 玩家/世界对象。 */
    private boolean stillTracked(Attempt attempt) {
        return !closed && stillTrackedForTeleport(attempt);
    }

    private boolean stillTrackedForTeleport(Attempt attempt) {
        return attempt != null && !attempt.finished && !attempt.cancelled
                && active.get(attempt.uuid) == attempt;
    }

    /** 仅允许在玩家实体线程/区域线程调用。 */
    private boolean isActive(Player player, Attempt attempt) {
        if (!stillTracked(attempt)) return false;
        if (player == null || !player.isOnline()) return false;
        World world = player.getWorld();
        return world != null && world.getName().equalsIgnoreCase(attempt.worldName);
    }

    void cancelAttempt(Attempt attempt) {
        if (attempt == null) return;
        boolean release;
        synchronized (attempt) {
            if (attempt.finished || attempt.cancelled) return;
            if (attempt.teleporting) {
                // teleportAsync 已发出：先记取消意图，绝不提前释放认领；等传送回调落地后按真实结果收口。
                attempt.cancelRequested = true;
                return;
            }
            attempt.cancelled = true;
            active.remove(attempt.uuid, attempt);
            if (!closed) retryAfter.put(attempt.key, System.currentTimeMillis() + 5000L);
            release = attempt.claimSubmitted;
        }
        if (release) releaseClaim(attempt);
    }

    private void releaseClaim(Attempt attempt) {
        if (store == null || !store.available()) return;
        if (!attempt.releaseSubmitted.compareAndSet(false, true)) return;
        try {
            store.releaseAsync(attempt.uuid, attempt.worldName, attempt.claimId);
        } catch (Throwable t) {
            logger.log(Level.FINE, "按世界首次进入释放认领异常", t);
        }
    }

    private boolean isHandled(String key, long now) {
        Long expiresAt = handled.get(key);
        if (expiresAt == null) return false;
        if (expiresAt > now) return true;
        handled.remove(key, expiresAt);
        return false;
    }

    private void pruneHandled(long now) {
        if (handled.size() <= 4096) return;
        if (now - lastPruneAt < 30_000L) return;
        lastPruneAt = now;
        handled.entrySet().removeIf(entry -> entry.getValue() == null || entry.getValue() <= now);
    }

    /** 清除某玩家本服短期已处理缓存与在途尝试（管理 clear 使用）。 */
    public void forget(UUID uuid) {
        if (uuid == null) return;
        Attempt attempt = active.get(uuid);
        if (attempt != null) cancelAttempt(attempt);
        String prefix = uuid + "|";
        handled.keySet().removeIf(key -> key.startsWith(prefix));
        retryAfter.keySet().removeIf(key -> key.startsWith(prefix));
    }

    /** 配置重载：取消旧配置下的进行中尝试并释放 PENDING，再按新配置预热点池。 */
    public void reload() {
        for (Attempt attempt : new java.util.ArrayList<>(active.values())) cancelAttempt(attempt);
        pruneHandled(System.currentTimeMillis());
        WorldFirstEntrySearch.warnMissingWorlds(config, logger);
        prewarm();
    }

    /** 启动/重载后按需提交少量点池候选；未配置 first-entry 时零操作。 */
    public void prewarm() {
        if (closed) return;
        WorldFirstEntrySearch.prewarm(config, pools, logger);
    }

    /** 插件关闭：取消全部尝试并释放 PENDING；写线程由关服排空步骤关闭。 */
    public void shutdown() {
        closed = true;
        if (watchdogHandle != null) {
            try {
                watchdogHandle.run();
            } catch (Throwable cancelError) {
                // 关闭阶段忽略取消异常。
            }
        }
        lastKnownWorld.clear();
        retryAfter.clear();
        for (Attempt attempt : new java.util.ArrayList<>(active.values())) {
            SearchTicket.LocationHolder holder = attempt.targetHolder;
            if (attempt.stage == Stage.VERIFYING && holder != null && attempt.targetWorld != null) {
                XrConfig.WorldFirstEntrySettings settings = config.worldFirstEntry(attempt.worldName);
                if (settings != null) {
                    finishTeleportSuccess(attempt, settings, holder.x, holder.y, holder.z,
                            "", null);
                    continue;
                }
            }
            cancelAttempt(attempt);
        }
        handled.clear();
    }

    public boolean isClosed() {
        return closed;
    }

    private static String key(UUID uuid, String worldName) {
        return uuid.toString() + "|" + worldName.toLowerCase(Locale.ROOT);
    }

    private void warnRateLimited(String message) {
        long now = System.currentTimeMillis();
        if (now - lastWarnAt < 30_000L) return;
        lastWarnAt = now;
        logger.warning(message);
    }
}
