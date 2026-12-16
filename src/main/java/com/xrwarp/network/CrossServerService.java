package com.xrwarp.network;

import com.xrwarp.config.XrConfig;
import com.xrwarp.model.TransferRecord;
import com.xrwarp.scheduler.SchedulerAdapter;
import com.xrwarp.store.TransferRepository;
import com.xrwarp.util.Messages;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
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
 * <p>Redis 消息使用 {@code XRW1|类型|...} 的短格式，字段都限制在字母、数字、
 * 点、横线和下划线，避免 JSON 解析和分隔符注入；可选的共享密钥用于拒绝
 * 同一 Redis 里其他插件的伪造请求。</p>
 */
public final class CrossServerService {

    private static final String PROTOCOL = "XRW1";
    private static final String TYPE_REQUEST = "REQ";
    private static final String TYPE_RESULT = "RES";
    private static final String TYPE_HEARTBEAT = "PING";
    private static final int MAX_MESSAGE = 512;
    private static final long MESSAGE_MAX_AGE_MS = 120_000L;
    /** 请求去重表的硬上限；超出后按时间淘汰，绝不让 Redis 洪泛把内存撑爆。 */
    private static final int MAX_SEEN_REQUESTS = 4096;

    private final Plugin plugin;
    private final SchedulerAdapter scheduler;
    private final XrConfig config;
    private final TransferRepository transfers;
    private final Logger logger;
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    private final Map<String, Long> seenRequests = new ConcurrentHashMap<>();
    private final Map<String, Long> servers = new ConcurrentHashMap<>();
    private final Map<String, Long> lastRequestAt = new ConcurrentHashMap<>();

    private volatile XrConfig.CrossServerSettings settings;
    private volatile XrConfig.RedisSettings redisSettings;
    private volatile RedisBus redis;
    private volatile boolean active;
    private volatile boolean outgoingRegistered;
    private volatile boolean registeredByUs;
    private volatile Runnable heartbeatTask;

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

        String secret = validateSecret(redisSettings.sharedSecret());
        if (redisSettings.enabled()) {
            if (secret == null) {
                logger.warning("redis.shared-secret 非法，Redis 跨服协调已停用；"
                        + "本地代理传送仍然可用");
            } else if (!validChannel(redisSettings.channel())) {
                logger.warning("redis.channel 非法，Redis 跨服协调已停用；"
                        + "本地代理传送仍然可用");
            } else {
                if (secret.isEmpty()) {
                    logger.warning("redis.shared-secret 为空：任何能发布到同一 Redis 频道的程序"
                            + "都可以伪造跨服请求；生产环境建议设置至少 16 位随机密钥");
                }
                RedisBus bus = new RedisBus(redisSettings, logger);
                if (bus.start(this::onRedisMessage)) {
                    redis = bus;
                    logger.info("跨服 Redis 已启用：server-id=" + settings.serverId()
                            + "，channel=" + redisSettings.channel());
                } else {
                    // start() 已创建发布线程池；失败后必须 close，避免每次 reload 都泄漏一个线程池。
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
            // 心跳只是辅助诊断；定时器失败不能让已经注册成功的代理通道失效。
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
        RedisBus bus = redis;
        redis = null;
        if (bus != null) bus.close();
        if (outgoingRegistered && registeredByUs) {
            try {
                Bukkit.getMessenger().unregisterOutgoingPluginChannel(plugin,
                        settings == null ? "BungeeCord" : settings.proxyChannel());
            } catch (Throwable ignored) {
                // 关服阶段通道可能已由服务端清理
            }
        }
        outgoingRegistered = false;
        registeredByUs = false;
        active = false;
        pending.clear();
        seenRequests.clear();
        servers.clear();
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

    /**
     * 玩家命令入口。命令本身只做轻量校验，真正的传送放到玩家所属调度线程，
     * 保证 Folia 区域线程安全。
     */
    public void send(CommandSender sender, String playerName, String targetServer) {
        if (!active) {
            sender.sendMessage(Messages.error("跨服传送未启用"));
            return;
        }
        if (!sender.hasPermission("xrwarp.crossserver")) {
            sender.sendMessage(Messages.error("你没有跨服传送权限"));
            return;
        }
        if (!validPlayerName(playerName)) {
            sender.sendMessage(Messages.error("玩家名不合法"));
            return;
        }
        if (!validId(targetServer)) {
            sender.sendMessage(Messages.error("目标服名不合法"));
            return;
        }
        if (targetServer.equalsIgnoreCase(settings.serverId())) {
            sender.sendMessage(Messages.error("目标服不能是本服"));
            return;
        }
        if (!settings.allowedServers().isEmpty()
                && settings.allowedServers().stream().noneMatch(targetServer::equalsIgnoreCase)) {
            sender.sendMessage(Messages.error("目标服不在 cross-server.allowed-servers 中"));
            return;
        }
        String requester = requesterKey(sender);
        long now = System.currentTimeMillis();
        long last = lastRequestAt.getOrDefault(requester, 0L);
        if (settings.cooldownSeconds() > 0 && now - last < settings.cooldownSeconds() * 1000L) {
            long wait = settings.cooldownSeconds() - Math.max(0, (now - last) / 1000L);
            sender.sendMessage(Messages.error("跨服请求冷却中，还需 " + wait + " 秒"));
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
            sender.sendMessage(Messages.error("玩家不在本服；跨服请求需要启用 Redis 并让各服连接同一个 Redis"));
            return;
        }
        String requestId = UUID.randomUUID().toString();
        Pending wait = new Pending(requestId, sender.getName(), requesterUuid(sender),
                playerName, targetServer, now);
        pending.put(requestId, wait);
        transfers.record(new TransferRecord(requestId, requesterUuid(sender), playerName,
                settings.serverId(), targetServer, TransferRecord.State.REQUESTED,
                "等待玩家所在服响应", now, now));
        publish(request(TYPE_REQUEST, requestId, settings.serverId(), targetServer,
                playerName, now));
        sender.sendMessage(Messages.msg("已向 " + targetServer + " 发送跨服请求，等待玩家所在服响应"));
        long timeoutTicks = Math.max(20L, settings.requestTimeoutMs() / 50L);
        try {
            scheduler.runLater(() -> timeout(requestId), timeoutTicks);
        } catch (Throwable t) {
            // 调度器拒绝任务时不能留下永久 PENDING；立即按超时结算。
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
                            remoteRequest, requesterServer, "玩家已离线", now);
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
                        publish(result(requestId, requesterServer, targetServer,
                                player.getName(), true, now));
                    } else {
                        notifyRequester(requesterName, requesterUuid, true,
                                "已把 " + player.getName() + " 提交传送到 " + targetServer);
                    }
                } catch (Throwable t) {
                    failTransfer(requestId, player, targetServer, requesterName, requesterUuid,
                            remoteRequest, requesterServer, "代理通道发送失败：" + t.getMessage(), now);
                }
            });
        } catch (Throwable t) {
            // 玩家退出/服务端关闭时调度器可能拒绝任务；必须结算这次请求，不能只占冷却。
            failTransfer(requestId, player, targetServer, requesterName, requesterUuid,
                    remoteRequest, requesterServer, "传送调度失败：" + t.getMessage(),
                    System.currentTimeMillis());
        }
    }

    private void failTransfer(String requestId, Player player, String targetServer,
                              String requesterName, UUID requesterUuid, boolean remoteRequest,
                              String requesterServer, String detail, long now) {
        transfers.record(new TransferRecord(requestId, player.getUniqueId(), player.getName(),
                settings.serverId(), targetServer, TransferRecord.State.FAILED, detail, now, now));
        if (remoteRequest) {
            publish(result(requestId, requesterServer, targetServer,
                    player.getName(), false, now));
        } else {
            notifyRequester(requesterName, requesterUuid, false, detail);
        }
    }

    private void timeout(String requestId) {
        Pending wait = pending.remove(requestId);
        if (wait == null) return;
        long now = System.currentTimeMillis();
        transfers.record(new TransferRecord(requestId, wait.requesterUuid(), wait.playerName(),
                settings.serverId(), wait.targetServer(), TransferRecord.State.TIMEOUT,
                "等待玩家所在服响应超时", wait.createdAt(), now));
        notifyRequester(wait.requesterName(), wait.requesterUuid(), false,
                "跨服请求超时，玩家所在服没有响应");
    }

    private void onRedisMessage(String channel, String message) {
        if (message == null || message.length() > MAX_MESSAGE) return;
        if (!redisSettings.channel().equals(channel)) return;
        String[] parts = message.split("\\|", -1);
        if (parts.length < 4 || !PROTOCOL.equals(parts[0])) return;
        String type = parts[1];
        try {
            switch (type) {
                case TYPE_HEARTBEAT -> handleHeartbeat(parts);
                case TYPE_REQUEST -> handleRequest(parts);
                case TYPE_RESULT -> handleResult(parts);
                default -> {
                    // 忽略未知类型，便于未来协议平滑升级
                }
            }
        } catch (RuntimeException e) {
            logger.log(Level.FINE, "Redis 跨服消息格式错误，已忽略", e);
        }
    }

    private void handleHeartbeat(String[] parts) {
        if (parts.length != 5 || !secretOk(parts[4])) return;
        String server = parts[2];
        long sentAt = parseLong(parts[3]);
        if (!validId(server) || !freshTimestamp(sentAt, System.currentTimeMillis())) {
            return;
        }
        servers.put(server, System.currentTimeMillis());
        pruneServers();
    }

    private void handleRequest(String[] parts) {
        if (parts.length != 8 || !secretOk(parts[7])) return;
        String requestId = parts[2];
        String source = parts[3];
        String target = parts[4];
        String playerName = parts[5];
        long sentAt = parseLong(parts[6]);
        if (!validId(requestId) || !validId(source) || !validId(target)
                || !validPlayerName(playerName)) return;
        if (!freshTimestamp(sentAt, System.currentTimeMillis())) return;
        // Redis 只负责转发，目标服白名单仍必须由接收端执行；不能信任发布者传入的 target。
        if (!settings.allowedServers().isEmpty()
                && settings.allowedServers().stream().noneMatch(target::equalsIgnoreCase)) return;
        // 目标服自己收到请求：玩家若已在本服，直接回报成功；不需要也不能再向代理发一次 Connect。
        // 旧实现直接 return，会让请求方一直等到超时，这是跨服链路的真实功能缺陷。
        if (target.equalsIgnoreCase(settings.serverId())) {
            if (!rememberRequest(requestId, sentAt)) return;
            Player alreadyHere = Bukkit.getPlayerExact(playerName);
            if (alreadyHere != null) {
                publish(result(requestId, source, target, alreadyHere.getName(), true,
                        System.currentTimeMillis()));
            } else {
                // 请求已经点名本服，但玩家实际不在线：立即回报失败，别让请求方等到超时。
                publish(result(requestId, source, target, playerName, false,
                        System.currentTimeMillis()));
            }
            return;
        }
        if (!rememberRequest(requestId, sentAt)) return;
        Player player = Bukkit.getPlayerExact(playerName);
        if (player == null) return;
        transferLocal(player, target, requestId, source, null, true, source);
    }

    private void handleResult(String[] parts) {
        if (parts.length != 9 || !secretOk(parts[8])) return;
        String requestId = parts[2];
        String source = parts[3];
        String target = parts[4];
        String playerName = parts[5];
        boolean success = "1".equals(parts[6]);
        long sentAt = parseLong(parts[7]);
        if (!validId(requestId) || !validId(source) || !validId(target)
                || !validPlayerName(playerName)) return;
        if (!source.equalsIgnoreCase(settings.serverId())) return;
        if (!freshTimestamp(sentAt, System.currentTimeMillis())) return;
        Pending wait = pending.get(requestId);
        if (wait == null) return;
        // 结果必须与本地等待项完全对应，避免伪造/串线的 RESP 把错误请求结算掉。
        if (!wait.targetServer().equalsIgnoreCase(target)
                || !wait.playerName().equalsIgnoreCase(playerName)) return;
        if (!pending.remove(requestId, wait)) return;
        long now = System.currentTimeMillis();
        transfers.record(new TransferRecord(requestId, wait.requesterUuid(), wait.playerName(),
                source, target, success ? TransferRecord.State.SUCCESS : TransferRecord.State.FAILED,
                success ? "目标服已接受传送" : "目标服执行失败", wait.createdAt(), now));
        notifyRequester(wait.requesterName(), wait.requesterUuid(), success,
                success ? "已把 " + playerName + " 提交传送到 " + target
                        : "跨服传送失败：目标服执行失败");
    }

    private void publishHeartbeat() {
        RedisBus bus = redis;
        if (bus == null || settings == null) return;
        long now = System.currentTimeMillis();
        servers.put(settings.serverId(), now);
        bus.publish(heartbeat(now));
        pruneServers();
    }

    private void publish(String message) {
        RedisBus bus = redis;
        if (bus != null) bus.publish(message);
    }

    private String heartbeat(long now) {
        return PROTOCOL + "|" + TYPE_HEARTBEAT + "|" + settings.serverId() + "|"
                + now + "|" + secret();
    }

    private String request(String type, String requestId, String source, String target,
                           String player, long now) {
        return PROTOCOL + "|" + type + "|" + requestId + "|" + source + "|" + target
                + "|" + player + "|" + now + "|" + secret();
    }

    private String result(String requestId, String source, String target, String player,
                          boolean success, long now) {
        return PROTOCOL + "|" + TYPE_RESULT + "|" + requestId + "|" + source + "|" + target
                + "|" + player + "|" + (success ? "1" : "0") + "|" + now + "|" + secret();
    }

    private String secret() {
        String value = redisSettings == null ? "" : redisSettings.sharedSecret();
        return value == null || value.isEmpty() ? "-" : value;
    }

    private boolean secretOk(String received) {
        String expected = secret();
        return "-".equals(received) ? "-".equals(expected) : expected.equals(received);
    }

    public List<String> networkLines() {
        List<String> lines = new ArrayList<>();
        lines.add("本服 id=" + serverId()
                + "，状态=" + (enabled() ? "启用" : "关闭")
                + "，Redis=" + (redisConnected() ? "已连接"
                : (redis == null ? "未启用/连接失败" : "重连中"))
                + "，等待结果=" + pending.size());
        long now = System.currentTimeMillis();
        servers.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue(Comparator.reverseOrder()))
                .limit(32)
                .forEach(entry -> lines.add("§8 - " + entry.getKey()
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
            // Redis 订阅线程/全局超时线程不能直接写 Folia 实体状态，交回玩家所属线程。
            scheduler.runAtEntity(target, () -> {
                if (target.isOnline()) target.sendMessage(text);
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

    private String validateSecret(String secret) {
        if (secret == null) return "";
        String value = secret.trim();
        if (value.length() > 128 || value.indexOf('|') >= 0
                || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            logger.warning("redis.shared-secret 非法（不能含 |、换行，长度不能超过 128），"
                    + "Redis 跨服请求已停用");
            return null;
        }
        return value;
    }

    private static boolean validId(String value) {
        return value != null && value.matches("[A-Za-z0-9_.-]{1,64}");
    }

    private static boolean validChannel(String value) {
        return value != null && value.matches("[A-Za-z0-9_:.\\-]{1,64}");
    }

    private static boolean validPlayerName(String value) {
        return value != null && value.matches("[A-Za-z0-9_]{1,16}");
    }

    private static long parseLong(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    /** 只接受当前时间附近的消息，避免伪造/过期消息长期占用状态；防止 long 溢出。 */
    private static boolean freshTimestamp(long sentAt, long now) {
        return sentAt > 0L && sentAt <= now + 60_000L && now - sentAt <= MESSAGE_MAX_AGE_MS;
    }

    private record Pending(String requestId, String requesterName, UUID requesterUuid,
                           String playerName, String targetServer, long createdAt) {
    }
}
