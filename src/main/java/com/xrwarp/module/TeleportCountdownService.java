package com.xrwarp.module;

import com.xrwarp.config.XrConfig;
import com.xrwarp.scheduler.SchedulerAdapter;
import com.xrwarp.util.Messages;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 按世界等待倒计时服务：RTP 与第三方“时间接管”共用同一套倒计时、
 * 取消判定与消息发送（遵循 messages.position 的聊天栏/动作栏/标题配置）。
 *
 * <p>所有状态只在实体线程/区域线程读写；跨线程通过 ConcurrentHashMap 提供可见性，
 * 每个会话带独立对象身份，旧任务不会误伤同一玩家的新倒计时。</p>
 */
public final class TeleportCountdownService implements Listener {

    /** 单个倒计时会话；占位符数组只在创建时构建一次，逐秒刷新时只更新 seconds。 */
    private static final class Session {
        final UUID playerId;
        final String messageKey;
        final String fallback;
        final Object[] placeholderPairs;
        final int secondsIndex;
        final Location origin;
        final Runnable onComplete;
        final Runnable onCancel;
        int remainingSeconds;
        volatile boolean finished;

        Session(UUID playerId, String messageKey, String fallback,
                Map<String, Object> placeholders, Location origin,
                Runnable onComplete, Runnable onCancel, int seconds) {
            this.playerId = playerId;
            this.messageKey = messageKey;
            this.fallback = fallback;
            this.origin = origin;
            this.onComplete = onComplete;
            this.onCancel = onCancel;
            this.remainingSeconds = seconds;
            Object[] pairs = new Object[(placeholders.size() + 1) * 2];
            int i = 0;
            pairs[i++] = "seconds";
            this.secondsIndex = i;
            pairs[i++] = seconds;
            for (Map.Entry<String, Object> entry : placeholders.entrySet()) {
                pairs[i++] = entry.getKey();
                pairs[i++] = entry.getValue();
            }
            this.placeholderPairs = pairs;
        }
    }

    private final Plugin plugin;
    private final XrConfig config;
    private final SchedulerAdapter scheduler;
    private final Map<UUID, Session> sessions = new ConcurrentHashMap<>();

    public TeleportCountdownService(Plugin plugin, XrConfig config, SchedulerAdapter scheduler) {
        this.plugin = plugin;
        this.config = config;
        this.scheduler = scheduler;
    }

    public boolean isActive(Player player) {
        return player != null && sessions.containsKey(player.getUniqueId());
    }

    public int activeSeconds(Player player) {
        Session session = player == null ? null : sessions.get(player.getUniqueId());
        return session == null ? 0 : session.remainingSeconds;
    }

    public int activeCount() {
        return sessions.size();
    }

    /**
     * 开始一次倒计时。seconds &lt;= 0 或玩家不在线时返回 false（不调度任务）。
     * 同一玩家已有倒计时时不叠加，返回 false，由调用方决定拒绝或先取消。
     */
    public boolean start(Player player, int seconds, String messageKey, String fallback,
                         Map<String, Object> placeholders, Runnable onComplete, Runnable onCancel) {
        if (player == null || !player.isOnline() || seconds <= 0) return false;
        UUID id = player.getUniqueId();
        Map<String, Object> safePlaceholders = new LinkedHashMap<>();
        if (placeholders != null) {
            for (Map.Entry<String, Object> entry : placeholders.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null
                        && !"seconds".equals(entry.getKey())) {
                    safePlaceholders.put(entry.getKey(), entry.getValue());
                }
            }
        }
        Session session = new Session(id, messageKey, fallback, safePlaceholders,
                player.getLocation() == null ? null : player.getLocation().clone(),
                onComplete == null ? () -> { } : onComplete,
                onCancel == null ? () -> { } : onCancel,
                Math.min(seconds, 3600));
        if (sessions.putIfAbsent(id, session) != null) return false;
        if (!scheduleNext(player, session)) {
            if (remove(session)) runCancel(session);
            return false;
        }
        show(player, session);
        return true;
    }

    /** 带原因的取消：显示对应取消文案（若玩家仍在线）并执行 onCancel。 */
    public boolean cancel(Player player, String messageKey, String fallback) {
        if (player == null) return false;
        Session session = sessions.get(player.getUniqueId());
        if (session == null) return false;
        if (!remove(session)) return false;
        if (player.isOnline()) Messages.notifyKey(player, messageKey, fallback);
        runCancel(session);
        return true;
    }

    /** 静默取消（离线/关服/死亡，不需要再提示玩家）。 */
    public boolean cancelSilently(UUID playerId) {
        if (playerId == null) return false;
        Session session = sessions.get(playerId);
        if (session == null) return false;
        if (!remove(session)) return false;
        runCancel(session);
        return true;
    }

    private boolean scheduleNext(Player player, Session session) {
        try {
            scheduler.runAtEntityLater(player, () -> tick(player, session), 20L);
            return true;
        } catch (Throwable t) {
            plugin.getLogger().warning("倒计时调度失败：" + t.getMessage());
            return false;
        }
    }

    private void tick(Player player, Session session) {
        if (session.finished || sessions.get(session.playerId) != session) return;
        if (!player.isOnline() || player.isDead()) {
            if (remove(session)) runCancel(session);
            return;
        }
        session.remainingSeconds--;
        if (session.remainingSeconds <= 0) {
            if (!remove(session)) return;
            try {
                session.onComplete.run();
            } catch (Throwable t) {
                plugin.getLogger().warning("倒计时结束回调异常：" + t.getMessage());
            }
            return;
        }
        show(player, session);
        if (!scheduleNext(player, session) && remove(session)) {
            // 重调度失败（关服/区域卸载）不能留下永不结束的会话，立即按取消处理并释放资源。
            runCancel(session);
        }
    }

    private boolean remove(Session session) {
        if (session.finished) return false;
        session.finished = true;
        return sessions.remove(session.playerId, session);
    }

    private void runCancel(Session session) {
        try {
            session.onCancel.run();
        } catch (Throwable t) {
            plugin.getLogger().warning("倒计时取消回调异常：" + t.getMessage());
        }
    }

    private void show(Player player, Session session) {
        session.placeholderPairs[session.secondsIndex] = session.remainingSeconds;
        Messages.notifyKey(player, session.messageKey, session.fallback, session.placeholderPairs);
    }

    // ---------- 取消条件 ----------

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onExternalTeleport(PlayerTeleportEvent event) {
        if (sessions.isEmpty() || event.getPlayer() == null) return;
        Player player = event.getPlayer();
        if (!sessions.containsKey(player.getUniqueId())) return;
        cancel(player, "countdown.cancelled-teleport", "&c你被其他传送打断，本次传送已取消");
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        if (sessions.isEmpty() || event.getPlayer() == null) return;
        Session session = sessions.get(event.getPlayer().getUniqueId());
        if (session == null || session.origin == null || !config.teleportDelay().cancelOnMove()) return;
        Location to = event.getTo();
        Location from = session.origin;
        if (to == null || to.getWorld() == null || from.getWorld() == null) return;
        if (!to.getWorld().equals(from.getWorld())) {
            cancel(event.getPlayer(), "countdown.cancelled-move", "&c你移动了，传送已取消");
            return;
        }
        double dx = to.getX() - from.getX();
        double dy = to.getY() - from.getY();
        double dz = to.getZ() - from.getZ();
        // 约半格以内视为客户端轻微微调/视角转动，不打断；超过即取消。
        if (dx * dx + dy * dy + dz * dz > 0.25D) {
            cancel(event.getPlayer(), "countdown.cancelled-move", "&c你移动了，传送已取消");
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent event) {
        if (sessions.isEmpty() || !(event.getEntity() instanceof Player player)) return;
        Session session = sessions.get(player.getUniqueId());
        if (session == null || !config.teleportDelay().cancelOnDamage()) return;
        cancel(player, "countdown.cancelled-damage", "&c你受到了伤害，传送已取消");
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        if (sessions.isEmpty() || event.getPlayer() == null) return;
        cancelSilently(event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(PlayerDeathEvent event) {
        if (sessions.isEmpty() || event.getEntity() == null) return;
        cancelSilently(event.getEntity().getUniqueId());
    }

    /** 插件关闭：清空全部倒计时并释放调用方持有的资源，不再给玩家发消息。 */
    public void shutdown() {
        for (Session session : new ArrayList<>(sessions.values())) {
            if (remove(session)) runCancel(session);
        }
    }
}
