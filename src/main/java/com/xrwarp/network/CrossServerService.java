package com.xrwarp.network;

import com.xrwarp.config.XrConfig;
import com.xrwarp.model.TransferRecord;
import com.xrwarp.scheduler.SchedulerAdapter;
import com.xrwarp.store.TransferRepository;
import com.xrwarp.util.Messages;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.command.RemoteConsoleCommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 跨服传送。
 *
 * <p>本地玩家在线时，通过代理的 {@code BungeeCord} 插件消息发送 {@code Connect}
 * 指令；玩家不在本服时，若 Redis 已启用，则把请求广播到其他 XrWarp 服，由真正
 * 持有该玩家的服执行传送，再把结果发回请求服。代理仍然是实际传送执行者，
 * Redis 只负责跨服定位和结果回传，不能用 Redis 替代 BungeeCord/Velocity。</p>
 *
 * <p>安全协议 XRW2：共享密钥必须至少 32 字节且非弱口令；每条消息只携带
 * {@code HMAC-SHA256(payload)}，绝不包含原始密钥。校验使用
 * {@link MessageDigest#isEqual(byte[], byte[])} 比较 UTF-8 摘要字节，并强制时间戳、
 * 随机 nonce 去重与持有者声明（HLD），拒绝旧 XRW1 明文协议、错误签名、过期消息与重放。
 * 非持有玩家服收到请求不会回失败结果，避免目标服无玩家时提前把请求结算为 FAILED。</p>
 */
public final class CrossServerService {
    private static final String PROTOCOL = "XRW2";
    private static final String LEGACY_PROTOCOL = "XRW1";
    private static final String TYPE_REQUEST = "REQ";
    private static final String TYPE_RESULT = "RES";
    private static final String TYPE_HOLDER = "HLD";
    private static final String TYPE_HEARTBEAT = "PING";
    private static final int MAX_MESSAGE = 1024;
    private static final long MESSAGE_MAX_AGE_MS = 120_000L;
    /** 请求去重表的硬上限；超出后按时间淘汰，绝不让 Redis 洪泛把内存撑爆。 */
    private static final int MAX_SEEN_REQUESTS = 4096;
    private static final int MAX_SEEN_NONCES = 8192;
    private final Plugin plugin;
    private final SchedulerAdapter scheduler;
    private final XrConfig config;
    private final TransferRepository transfers;
    private final Logger logger;
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private final Map<String, Long> seenRequests = new ConcurrentHashMap<>();
    private final Map<String, String> holders = new ConcurrentHashMap<>();
    private final Map<String, EarlyResult> earlyResults = new ConcurrentHashMap<>();
    private final Map<String, Long> seenNonces = new ConcurrentHashMap<>();
    private final Map<String, Long> servers = new ConcurrentHashMap<>();
    private final Map<String, Long> lastRequestAt = new ConcurrentHashMap<>();
    private final AtomicLong authFailureCount = new AtomicLong();
    private final AtomicLong expiredRejectedCount = new AtomicLong();
    private final AtomicLong replayRejectedCount = new AtomicLong();
    private final AtomicLong legacyRejectedCount = new AtomicLong();
    private final AtomicLong nonHolderResultRejectedCount = new AtomicLong();
    private final AtomicLong weakSecretRejectedCount = new AtomicLong();
    private volatile XrConfig.CrossServerSettings settings;
    private volatile XrConfig.RedisSettings redisSettings;
    private volatile RedisBus redis;
    private volatile boolean active;
    private volatile boolean outgoingRegistered;
    private volatile boolean registeredByUs;
    private volatile Runnable heartbeatTask;
    private volatile long lastLegacyWarning;

    public CrossServerService(Plugin plugin, SchedulerAdapter scheduler, XrConfig config,
                              TransferRepository transfers, Logger logger) {
        this.plugin = plugin;
        this.scheduler = scheduler;
        this.config = config;
        this.transfers = transfers;
        this.logger = logger;
    }

    public synchronized void start() {
        shutdown();
        settings = config.crossServer();
        redisSettings = config.redis();
        active = false;
        if (!settings.enabled()) {
            logger.info("跨服传送未启用（cross-server.enabled=false）");
            return;
        }
        if (!validId(settings.serverId())) {
            logger.warning("cross-server.server-id 非法，跨服传送已停用：" + settings.serverId());
            return;
        }
        if (!validChannel(settings.proxyChannel())) {
            logger.warning("cross-server.proxy-channel 非法，跨服传送已停用："
                    + settings.proxyChannel());
            return;
        }
        try {
            if (!Bukkit.getMessenger().isOutgoingChannelRegistered(plugin, settings.proxyChannel())) {
                Bukkit.getMessenger().registerOutgoingPluginChannel(plugin, settings.proxyChannel());
                registeredByUs = true;
            }
            outgoingRegistered = true;
            active = true;
        } catch (Throwable t) {
            logger.log(Level.WARNING, "注册代理插件消息通道失败，跨服传送已停用："
                    + t.getMessage(), t);
            return;
        }

        if (redisSettings.enabled()) {
            String secret = validateSecret(redisSettings.sharedSecret());
            if (secret == null || secret.isEmpty()) {
                weakSecretRejectedCount.incrementAndGet();
                logger.warning("redis.shared-secret 为空、过弱或非法（至少需要 32 字节随机密钥），"
                        + "Redis 跨服协调已按失败关闭停用；本地代理传送仍然可用");
            } else if (!validChannel(redisSettings.channel())) {
                logger.warning("redis.channel 非法，Redis 跨服协调已停用；"
                        + "本地代理传送仍然可用");
            } else {
                RedisBus bus = new RedisBus(redisSettings, logger);
                if (bus.start(this::onRedisMessage)) {
                    redis = bus;
                    logger.info("跨服 Redis 已启用：server-id=" + settings.serverId()
                            + "，channel=" + redisSettings.channel() + "，协议=" + PROTOCOL);
                } else {
                    bus.close();
                    logger.warning("Redis 启动失败，跨服请求/结果回传不可用；"
                            + "本地代理传送仍然可用");
                }
            }
        }
        publishHeartbeat();
        long period = Math.max(5, settings.heartbeatSeconds()) * 20L;
        try {
            heartbeatTask = scheduler.runTimer(this::publishHeartbeat, 20L, period);
        } catch (Throwable t) {
            logger.log(Level.WARNING, "跨服心跳定时器启动失败，代理传送仍可用："
                    + t.getMessage());
        }
        logger.info("跨服传送已启用：server-id=" + settings.serverId()
                + "，代理通道=" + settings.proxyChannel()
                + "，Redis=" + (redis == null ? "未启用/连接失败" : "已启用"));
    }

    public synchronized void reload() {
        start();
    }

    /**
     * 仅关闭网络连接（可在 IO 线程调用）：RedisBus.close 本身非阻塞，
     * 不会 join 订阅线程或 await 发布线程池。
     */
    public synchronized void shutdownNetworkAsync() {
        RedisBus bus = redis;
        redis = null;
        if (bus != null) bus.close();
        holders.clear();
    }

    public synchronized void shutdown() {
        Runnable timer = heartbeatTask;
        heartbeatTask = null;
        if (timer != null) {
            try {
                timer.run();
            } catch (Throwable t) {
                logger.log(Level.FINE, "跨服心跳定时器取消失败", t);
            }
        }
        shutdownNetworkAsync();
        if (outgoingRegistered && registeredByUs) {
            try {
                Bukkit.getMessenger().unregisterOutgoingPluginChannel(plugin,
                        settings == null ? "BungeeCord" : settings.proxyChannel());
            } catch (RuntimeException | LinkageError suppressedError) { com.xrwarp.util.CatchLog.suppressed("CrossServerService", "可选兼容或清理路径", suppressedError);// 关服阶段通道可能已由服务端清理
            }
        }
        outgoingRegistered = false;
        registeredByUs = false;
        active = false;
        pending.clear();
        earlyResults.clear();
        seenRequests.clear();
        servers.clear();
        holders.clear();
        // 限流表也要清：reload 后旧冷却不应继续影响新配置，长时间运行也不留历史玩家名。
        lastRequestAt.clear();
    }

    public boolean enabled() {
        return active;
    }

    public boolean redisConnected() {
        RedisBus bus = redis;
        return bus != null && bus.connected();
    }

    public String serverId() {
        return settings == null ? "" : settings.serverId();
    }

    public Set<String> allowedServers() {
        return settings == null ? Set.of() : settings.allowedServers();
    }

    /** 安全拒绝计数（错误签名、旧协议、过期时间戳、重放、非持有者结果均计入）。 */
    public long authFailureCount() {
        return authFailureCount.get();
    }

    public long authRejectedCount() {
        return authFailureCount.get();
    }

    public long expiredRejectedCount() {
        return expiredRejectedCount.get();
    }

    public long replayRejectedCount() {
        return replayRejectedCount.get();
    }

    public long legacyRejectedCount() {
        return legacyRejectedCount.get();
    }

    public long nonHolderResultRejectedCount() {
        return nonHolderResultRejectedCount.get();
    }

    public long weakSecretRejectedCount() {
        return weakSecretRejectedCount.get();
    }

    /**
     * 玩家命令入口。命令本身只做轻量校验，真正的传送放到玩家所属调度线程，
     * 保证 Folia 区域线程安全。
     */
    public void send(CommandSender sender, String playerName, String targetServer) {
        if (!active) {
            Messages.sendError(sender, "crossserver.disabled", "跨服传送未启用");
            return;
        }
        if (!hasCrossServerAccess(sender)) {
            Messages.sendError(sender, "crossserver.no-permission", "你没有跨服传送权限");
            return;
        }
        if (!validPlayerName(playerName)) {
            Messages.sendError(sender, "crossserver.invalid-player", "玩家名不合法");
            return;
        }
        if (!validId(targetServer)) {
            Messages.sendError(sender, "crossserver.invalid-server", "目标服名不合法");
            return;
        }
        if (targetServer.equalsIgnoreCase(settings.serverId())) {
            Messages.sendError(sender, "crossserver.same-server", "目标服不能是本服");
            return;
        }
        if (!settings.allowedServers().isEmpty()
                && settings.allowedServers().stream().noneMatch(targetServer::equalsIgnoreCase)) {
            Messages.sendError(sender, "crossserver.server-not-allowed",
                    "目标服不在 cross-server.allowed-servers 中");
            return;
        }
        String requester = requesterKey(sender);
        long now = System.currentTimeMillis();
        long last = lastRequestAt.getOrDefault(requester, 0L);
        if (settings.cooldownSeconds() > 0 && now - last < settings.cooldownSeconds() * 1000L) {
            long wait = settings.cooldownSeconds() - Math.max(0, (now - last) / 1000L);
            Messages.sendError(sender, "crossserver.cooldown",
                    "跨服请求冷却中，还需 {seconds} 秒", "seconds", wait);
            return;
        }
        lastRequestAt.put(requester, now);
        pruneCooldowns(now);

        Player local = Bukkit.getPlayerExact(playerName);
        if (local != null) {
            String requestId = UUID.randomUUID().toString();
            transfers.record(new TransferRecord(requestId, local.getUniqueId(),
                    local.getName(), settings.serverId(), targetServer,
                    TransferRecord.State.REQUESTED, "本地玩家直接提交", now, now));
            transferLocal(local, targetServer, requestId, sender.getName(),
                    requesterUuid(sender), false, settings.serverId());
            return;
        }
        if (!redisConnected() || redis == null) {
            // 本地找不到玩家且没有 Redis 时，这次请求根本没有发出；不能白占冷却。
            lastRequestAt.remove(requester, now);
            Messages.sendError(sender, "crossserver.player-not-online",
                    "玩家不在本服；跨服请求需要启用 Redis 并让各服连接同一个 Redis");
            return;
        }
        String requestId = UUID.randomUUID().toString();
        Pending wait = new Pending(requestId, sender.getName(), requesterUuid(sender),
                playerName, targetServer, now);
        pending.put(requestId, wait);
        transfers.record(new TransferRecord(requestId, requesterUuid(sender), playerName,
                settings.serverId(), targetServer, TransferRecord.State.REQUESTED,
                "等待玩家所在服响应", now, now));
        publishSigned(CrossServerCrypto.requestPayload(requestId, settings.serverId(), targetServer, playerName, now));
        Messages.sendMsg(sender, "crossserver.request-sent",
                "已向 {server} 发送跨服请求，等待玩家所在服响应", "server", targetServer);
        long timeoutTicks = Math.max(20L, settings.requestTimeoutMs() / 50L);
        try {
            scheduler.runLater(() -> timeout(requestId), timeoutTicks);
        } catch (Throwable t) {
            timeout(requestId);
        }
    }
    private void transferLocal(Player player, String targetServer, String requestId,
                               String requesterName, UUID requesterUuid, boolean remoteRequest,
                               String requesterServer) {
        try {
            scheduler.runAtEntity(player, () -> {
                long now = System.currentTimeMillis();
                if (!player.isOnline()) {
                    failTransfer(requestId, player, targetServer, requesterName, requesterUuid,
                            remoteRequest, requesterServer,
                            Messages.body("crossserver.player-offline", "玩家已离线"), now);
                    return;
                }
                try {
                    ByteArrayOutputStream bytes = new ByteArrayOutputStream(64);
                    DataOutputStream out = new DataOutputStream(bytes);
                    out.writeUTF("Connect");
                    out.writeUTF(targetServer);
                    player.sendPluginMessage(plugin, settings.proxyChannel(), bytes.toByteArray());
                    transfers.record(new TransferRecord(requestId, player.getUniqueId(),
                            player.getName(), settings.serverId(), targetServer,
                            TransferRecord.State.SENT, "已提交给代理", now, now));
                    if (remoteRequest) {
                        publishResult(requestId, requesterServer, targetServer,
                                player.getName(), true, now);
                    } else {
                        notifyRequester(requesterName, requesterUuid, true,
                                Messages.body("crossserver.submitted",
                                        "已把 {player} 提交传送到 {server}",
                                        "player", player.getName(), "server", targetServer));
                    }
                } catch (Throwable t) {
                    failTransfer(requestId, player, targetServer, requesterName, requesterUuid,
                            remoteRequest, requesterServer,
                            Messages.body("crossserver.proxy-failed",
                                    "代理通道发送失败：{reason}", "reason", t.getMessage()), now);
                }
            });
        } catch (Throwable t) {
            // 玩家退出/服务端关闭时调度器可能拒绝任务；必须结算这次请求，不能只占冷却。
            failTransfer(requestId, player, targetServer, requesterName, requesterUuid,
                    remoteRequest, requesterServer,
                    Messages.body("crossserver.schedule-failed",
                            "传送调度失败：{reason}", "reason", t.getMessage()),
                    System.currentTimeMillis());
        }
    }
    private void failTransfer(String requestId, Player player, String targetServer,
                              String requesterName, UUID requesterUuid, boolean remoteRequest,
                              String requesterServer, String detail, long now) {
        transfers.record(new TransferRecord(requestId, player.getUniqueId(), player.getName(),
                settings.serverId(), targetServer, TransferRecord.State.FAILED, detail, now, now));
        if (remoteRequest) {
            publishResult(requestId, requesterServer, targetServer,
                    player.getName(), false, now);
        } else {
            notifyRequester(requesterName, requesterUuid, false, detail);
        }
    }
    private void timeout(String requestId) {
        Pending wait = pending.remove(requestId);
        if (wait == null) return;
        holders.remove(requestId);
        earlyResults.remove(requestId);
        long now = System.currentTimeMillis();
        transfers.record(new TransferRecord(requestId, wait.requesterUuid(), wait.playerName(),
                settings.serverId(), wait.targetServer(), TransferRecord.State.TIMEOUT,
                "等待玩家所在服响应超时", wait.createdAt(), now));
        notifyRequester(wait.requesterName(), wait.requesterUuid(), false,
                Messages.body("crossserver.timeout", "跨服请求超时，玩家所在服没有响应"));
    }
    private void onRedisMessage(String channel, String message) {
        if (message == null || message.length() > MAX_MESSAGE) {
            authFailureCount.incrementAndGet();
            return;
        }
        if (redisSettings == null || !redisSettings.channel().equals(channel)) return;
        if (message.startsWith(LEGACY_PROTOCOL + "|")) {
            legacyRejectedCount.incrementAndGet();
            authFailureCount.incrementAndGet();
            long now = System.currentTimeMillis();
            if (now - lastLegacyWarning > 60_000L) {
                lastLegacyWarning = now;
                logger.warning("拒绝旧版 XRW1 明文密钥跨服消息；请立即轮换并升级所有服务器共享密钥（>=32 字节）");
            }
            return;
        }
        Verified verified = verify(message);
        if (verified == null) return;
        String[] parts = verified.parts();
        String type = parts[0];
        try {
            switch (type) {
                case TYPE_HEARTBEAT -> handleHeartbeat(parts);
                case TYPE_REQUEST -> handleRequest(parts);
                case TYPE_HOLDER -> handleHolder(parts);
                case TYPE_RESULT -> handleResult(parts);
                default -> {
                    // 忽略未知类型，便于未来协议平滑升级
                }
            }
        } catch (RuntimeException e) {
            logger.log(Level.FINE, "Redis 跨服消息处理异常，已忽略", e);
        }
    }

    private void handleHeartbeat(String[] parts) {
        if (parts.length != 4) return;
        String server = parts[1];
        long sentAt = parseLong(parts[2]);
        if (!validId(server) || !freshTimestamp(sentAt, System.currentTimeMillis())) {
            if (!freshTimestamp(sentAt, System.currentTimeMillis())) recordExpired();
            return;
        }
        servers.put(server, System.currentTimeMillis());
        pruneServers();
    }

    private void handleRequest(String[] parts) {
        if (parts.length != 7) return;
        String requestId = parts[1];
        String source = parts[2];
        String target = parts[3];
        String playerName = parts[4];
        long sentAt = parseLong(parts[5]);
        if (!validId(requestId) || !validId(source) || !validId(target)
                || !validPlayerName(playerName)) return;
        if (!freshTimestamp(sentAt, System.currentTimeMillis())) {
            recordExpired();
            return;
        }
        // Redis 只负责转发，目标服白名单仍必须由接收端执行；不能信任发布者传入的 target。
        if (!settings.allowedServers().isEmpty()
                && settings.allowedServers().stream().noneMatch(target::equalsIgnoreCase)) return;
        // 每个服只处理同一请求一次（无论本服是不是持有者）。
        if (!rememberRequest(requestId, sentAt)) return;
        Player player = Bukkit.getPlayerExact(playerName);
        // 非持有玩家服什么都不回：目标服 C 无玩家时绝不能提前回 FAILED，
        // 只由真正持有玩家、已成功发送 Connect 的服 B 做一次正向回包；无人持有由 A 超时失败。
        if (player == null) return;
        // 持有者先广播持有声明（HLD），请求服 A 只接受来自已声明持有者的结果。
        publishHolder(requestId, source, settings.serverId(), System.currentTimeMillis());
        if (target.equalsIgnoreCase(settings.serverId())) {
            // 玩家已经在本服（目标服本身持有）：无需再 Connect，直接回一次成功。
            publishResult(requestId, source, target, player.getName(), true,
                    System.currentTimeMillis());
            return;
        }
        transferLocal(player, target, requestId, source, null, true, source);
    }

    private void handleHolder(String[] parts) {
        if (parts.length != 6) return;
        String requestId = parts[1];
        String source = parts[2];
        String holder = parts[3];
        long sentAt = parseLong(parts[4]);
        if (!validId(requestId) || !validId(source) || !validId(holder)) return;
        if (!freshTimestamp(sentAt, System.currentTimeMillis())) {
            recordExpired();
            return;
        }
        if (!source.equalsIgnoreCase(settings.serverId())) return;
        Pending wait = pending.get(requestId);
        if (wait == null) return;
        String winning = holders.putIfAbsent(requestId, holder);
        if (winning != null && !winning.equalsIgnoreCase(holder)) return;
        EarlyResult early = earlyResults.remove(requestId);
        if (early != null && early.responder().equalsIgnoreCase(holder)
                && early.target().equalsIgnoreCase(wait.targetServer())
                && early.playerName().equalsIgnoreCase(wait.playerName())) {
            settle(requestId, wait, early.success());
        }
    }

    private void handleResult(String[] parts) {
        if (parts.length != 9) return;
        String requestId = parts[1];
        String source = parts[2];
        String target = parts[3];
        String playerName = parts[4];
        String successText = parts[5];
        String responder = parts[6];
        long sentAt = parseLong(parts[7]);
        if (!validId(requestId) || !validId(source) || !validId(target)
                || !validPlayerName(playerName) || !validId(responder)
                || !("1".equals(successText) || "0".equals(successText))) return;
        if (!freshTimestamp(sentAt, System.currentTimeMillis())) {
            recordExpired();
            return;
        }
        Pending wait = pending.get(requestId);
        if (wait == null) return;
        if (!source.equalsIgnoreCase(settings.serverId())) return;
        if (!wait.targetServer().equalsIgnoreCase(target)
                || !wait.playerName().equalsIgnoreCase(playerName)) return;
        String holder = holders.get(requestId);
        boolean success = "1".equals(successText);
        if (holder == null) {
            // 结果先于持有声明到达（网络乱序/测试早到包）：先缓冲，待持有者声明到达且匹配后再结算；
            // 未声明持有者的包（例如目标服 C 空回包）永远不能把请求提前打成 FAILED。
            if (earlyResults.size() >= 256) earlyResults.clear();
            earlyResults.put(requestId, new EarlyResult(target, playerName, success, responder));
            return;
        }
        if (!holder.equalsIgnoreCase(responder)) {
            // 非持有者（如目标服 C 空回包或伪造回包）不得提前结算，更不能把请求打成 FAILED。
            nonHolderResultRejectedCount.incrementAndGet();
            authFailureCount.incrementAndGet();
            return;
        }
        settle(requestId, wait, success);
    }

    private void settle(String requestId, Pending wait, boolean success) {
        if (!pending.remove(requestId, wait)) return;
        holders.remove(requestId);
        earlyResults.remove(requestId);
        long now = System.currentTimeMillis();
        transfers.record(new TransferRecord(requestId, wait.requesterUuid(), wait.playerName(),
                settings.serverId(), wait.targetServer(),
                success ? TransferRecord.State.SUCCESS : TransferRecord.State.FAILED,
                success ? "目标服已接受传送" : "目标服执行失败", wait.createdAt(), now));
        if (success) {
            notifyRequester(wait.requesterName(), wait.requesterUuid(), true,
                    Messages.body("crossserver.submitted",
                            "已把 {player} 提交传送到 {server}",
                            "player", wait.playerName(), "server", wait.targetServer()));
        } else {
            notifyRequester(wait.requesterName(), wait.requesterUuid(), false,
                    Messages.body("crossserver.failed", "跨服传送失败：{reason}",
                            "reason", Messages.body("crossserver.target-failed", "目标服执行失败")));
        }
    }

    private void publishHeartbeat() {
        RedisBus bus = redis;
        if (bus == null || settings == null || redisSettings == null) return;
        long now = System.currentTimeMillis();
        servers.put(settings.serverId(), now);
        publishSigned(CrossServerCrypto.heartbeatPayload(settings.serverId(), now));
        pruneServers();
    }

    private void publishHolder(String requestId, String requesterServer, String holder, long now) {
        publishSigned(CrossServerCrypto.holderPayload(requestId, requesterServer, holder, now));
    }

    private void publishResult(String requestId, String requesterServer, String target,
                               String player, boolean success, long now) {
        publishSigned(CrossServerCrypto.resultPayload(requestId, requesterServer, target, player, success,
                settings.serverId(), now));
    }

    private void publishSigned(String payload) {
        RedisBus bus = redis;
        if (bus == null) return;
        String signature = sign(payload);
        if (signature == null) return;
        bus.publish(PROTOCOL + "|" + payload + "|" + signature);
    }

    private record Verified(String[] parts, String payload) {
    }

    private Verified verify(String message) {
        if (message == null) return null;
        int split = message.lastIndexOf('|');
        if (split <= 0 || split >= message.length() - 1) {
            authFailureCount.incrementAndGet();
            return null;
        }
        String prefix = PROTOCOL + "|";
        if (!message.startsWith(prefix)) {
            authFailureCount.incrementAndGet();
            return null;
        }
        String payload = message.substring(prefix.length(), split);
        String received = message.substring(split + 1);
        XrConfig.RedisSettings current = redisSettings;
        if (!CrossServerCrypto.verify(payload, received,
                current == null ? null : current.sharedSecret())) {
            authFailureCount.incrementAndGet();
            return null;
        }
        String[] parts = payload.split("\\|", -1);
        if (parts.length < 4) {
            authFailureCount.incrementAndGet();
            return null;
        }
        long sentAt = parseLong(parts[parts.length - 2]);
        String nonce = parts[parts.length - 1];
        if (sentAt <= 0L || !validId(nonce)) {
            authFailureCount.incrementAndGet();
            return null;
        }
        long now = System.currentTimeMillis();
        if (!freshTimestamp(sentAt, now)) {
            recordExpired();
            return null;
        }
        if (!rememberNonce(nonce, now)) {
            replayRejectedCount.incrementAndGet();
            authFailureCount.incrementAndGet();
            return null;
        }
        return new Verified(parts, payload);
    }

    private void recordExpired() {
        expiredRejectedCount.incrementAndGet();
        authFailureCount.incrementAndGet();
    }

    private String sign(String payload) {
        XrConfig.RedisSettings current = redisSettings;
        return CrossServerCrypto.sign(payload, current == null ? null : current.sharedSecret());
    }

    private boolean secretOk(String received) {
        XrConfig.RedisSettings current = redisSettings;
        String expected = current == null ? "" : current.sharedSecret();
        if (expected == null) expected = "";
        return CrossServerCrypto.constantTimeEquals(expected.trim(), received)
                && validateSecret(expected) != null;
    }

    public List<String> networkLines() {
        List<String> lines = new ArrayList<>(List.of("本服 id=" + serverId()
                + "，状态=" + (enabled() ? "启用" : "关闭") + "，Redis=" + (redisConnected() ? "已连接"
                : (redis == null ? "未启用/连接失败" : "重连中")) + "，等待结果=" + pending.size()));
        long now = System.currentTimeMillis();
        servers.entrySet().stream().sorted(Map.Entry.<String, Long>comparingByValue(Comparator.reverseOrder()))
                .limit(32).forEach(entry -> lines.add("§8 - " + entry.getKey()
                        + " 最后心跳 " + Math.max(0, (now - entry.getValue()) / 1000) + "s 前"));
        return lines;
    }
    private static String requesterKey(CommandSender sender) {
        return sender instanceof Player player ? player.getUniqueId().toString() : "CONSOLE";
    }
    private static UUID requesterUuid(CommandSender sender) {
        return sender instanceof Player player ? player.getUniqueId() : null;
    }

    private void notifyRequester(String name, UUID uuid, boolean ok, String message) {
        String text = ok ? Messages.ok(message) : Messages.error(message);
        if (uuid == null) {
            Bukkit.getConsoleSender().sendMessage(text);
            return;
        }
        Player player = Bukkit.getPlayer(uuid);
        if (player == null) player = Bukkit.getPlayerExact(name);
        if (player == null) return;
        Player target = player;
        try {
            scheduler.runAtEntity(target, () -> {
                if (target.isOnline()) Messages.notify(target, text);
            });
        } catch (Throwable t) {
            logger.log(Level.FINE, "跨服结果消息发送失败：" + t.getMessage(), t);
        }
    }

    private void pruneCooldowns(long now) {
        if (lastRequestAt.size() < 4096) return;
        long cutoff = now - 3_600_000L;
        lastRequestAt.entrySet().removeIf(entry -> entry.getValue() < cutoff);
    }

    private void pruneServers() {
        long cutoff = System.currentTimeMillis() - Math.max(60_000L,
                settings.heartbeatSeconds() * 3000L);
        servers.entrySet().removeIf(entry -> entry.getValue() < cutoff);
    }

    /**
     * 记录一次请求 id，返回 true 表示首次见到。
     * 去重表只用于“同一请求不执行两次”，即使因为洪泛被淘汰，最坏也只是重复处理一次。
     */
    private boolean rememberRequest(String requestId, long sentAt) {
        if (seenRequests.size() >= MAX_SEEN_REQUESTS) pruneRequests();
        return seenRequests.putIfAbsent(requestId, sentAt) == null;
    }

    private boolean rememberNonce(String nonce, long now) {
        if (seenNonces.size() >= MAX_SEEN_NONCES) {
            long cutoff = now - MESSAGE_MAX_AGE_MS * 2;
            seenNonces.entrySet().removeIf(entry -> entry.getValue() < cutoff);
            if (seenNonces.size() >= MAX_SEEN_NONCES) {
                int target = MAX_SEEN_NONCES - MAX_SEEN_NONCES / 8;
                int overflow = seenNonces.size() - target;
                if (overflow > 0) {
                    seenNonces.entrySet().stream()
                            .sorted(Map.Entry.comparingByValue())
                            .limit(overflow)
                            .map(Map.Entry::getKey)
                            .toList()
                            .forEach(seenNonces::remove);
                }
            }
        }
        return seenNonces.putIfAbsent(nonce, now) == null;
    }

    private void pruneRequests() {
        long cutoff = System.currentTimeMillis() - 300_000L;
        seenRequests.entrySet().removeIf(entry -> entry.getValue() < cutoff);
        // 5 分钟内灌满唯一 id 的洪泛不会过期，必须再按时间淘汰到上限以内，
        // 否则这张表会无线增长。留 1/8 余量，避免每条消息都触发一次排序。
        int target = MAX_SEEN_REQUESTS - MAX_SEEN_REQUESTS / 8;
        int overflow = seenRequests.size() - target;
        if (overflow <= 0) return;
        seenRequests.entrySet().stream()
                .sorted(Map.Entry.comparingByValue())
                .limit(overflow)
                .map(Map.Entry::getKey)
                .toList()
                .forEach(seenRequests::remove);
    }

    /**
     * 校验并返回规范化的共享密钥；空/弱密钥返回 null，调用方必须失败关闭。
     * 约束：去除首尾空白后 UTF-8 至少 32 字节、不同字符不少于 8 个，禁止分隔符/换行且总长不超过 128。
     */
    private String validateSecret(String secret) {
        if (secret == null) return "";
        String value = secret.trim();
        if (value.isEmpty()) return "";
        if (value.length() > 128 || value.indexOf('|') >= 0
                || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            logger.warning("redis.shared-secret 非法（不能含 |、换行，长度不能超过 128），"
                    + "Redis 跨服请求已停用");
            return null;
        }
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < 32) return null;
        long distinct = value.chars().distinct().count();
        if (distinct < 8) return null;
        return value;
    }
    private static boolean validId(String value) {
        return CrossServerCrypto.validId(value);
    }
    private static boolean validChannel(String value) {
        return CrossServerCrypto.validChannel(value);
    }

    private static boolean validPlayerName(String value) {
        return CrossServerCrypto.validPlayerName(value);
    }

    private static long parseLong(String value) {
        return CrossServerCrypto.parseLong(value);
    }

    private static boolean freshTimestamp(long sentAt, long now) {
        return CrossServerCrypto.freshTimestamp(sentAt, now);
    }

    private record Pending(String requestId, String requesterName, UUID requesterUuid,
                           String playerName, String targetServer, long createdAt) {
    }

    private record EarlyResult(String target, String playerName, boolean success, String responder) {
    }

    /** 控制台与 RCON 保留跨服管理语义；玩家（含 OP）必须显式持有 xrwarp.crossserver。 */
    private static boolean hasCrossServerAccess(CommandSender sender) {
        return sender instanceof ConsoleCommandSender
                || sender instanceof RemoteConsoleCommandSender
                || sender.hasPermission("xrwarp.crossserver");
    }
}