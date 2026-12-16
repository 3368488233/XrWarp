package com.xrwarp.util;

import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.entity.Projectile;
import org.bukkit.event.entity.EntityDamageByEntityEvent;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 轻量战斗标签：玩家间互相伤害后进入战斗标签倒计时；标签未结束拒绝传送。
 * 不接管 CMI 的战斗系统，只做本插件传送前的拦截判断。
 */
public final class CombatTracker implements Listener {

    private volatile long tagMillis;
    private volatile long lastCleanupAt;
    private final ConcurrentHashMap<UUID, Long> tagged = new ConcurrentHashMap<>();

    public CombatTracker(int tagSeconds) {
        this.tagMillis = Math.max(0, tagSeconds) * 1000L;
    }

    public void refresh(int tagSeconds) {
        this.tagMillis = Math.max(0, tagSeconds) * 1000L;
        // 管理员把战斗标签关掉后，旧标签不能继续拦截传送；缩短时长时也要让旧标签立即按新上限到期。
        if (tagMillis <= 0L) {
            tagged.clear();
            return;
        }
        long now = System.currentTimeMillis();
        long maxExpiry = now + tagMillis;
        tagged.replaceAll((uuid, expiry) -> expiry == null ? maxExpiry : Math.min(expiry, maxExpiry));
    }

    @EventHandler
    public void onDamage(EntityDamageByEntityEvent event) {
        if (event.isCancelled()) return;
        if (!(event.getEntity() instanceof Player victim)) return;
        Player attacker = null;
        if (event.getDamager() instanceof Player player) {
            attacker = player;
        } else if (event.getDamager() instanceof Projectile projectile
                && projectile.getShooter() instanceof Player shooter) {
            attacker = shooter;
        }
        if (attacker == null || attacker.getUniqueId().equals(victim.getUniqueId())) return;
        tag(victim.getUniqueId());
        tag(attacker.getUniqueId());
    }

    private void tag(UUID uuid) {
        // 0 秒表示关闭战斗标签；不能在同一个毫秒内仍然把玩家标成战斗中。
        if (tagMillis <= 0L) return;
        long now = System.currentTimeMillis();
        // 超过一万条时也不能每次伤害都全表扫描；最多 10 秒清一次，避免战斗高峰期 O(n) 抖动。
        if (tagged.size() > 10_000) {
            if (now - lastCleanupAt > 10_000L) {
                tagged.entrySet().removeIf(e -> e.getValue() < now);
                lastCleanupAt = now;
            }
        } else if (tagged.size() > 1_000 && now - lastCleanupAt > 60_000L) {
            tagged.entrySet().removeIf(e -> e.getValue() < now);
            lastCleanupAt = now;
        }
        tagged.put(uuid, now + tagMillis);
    }

    public boolean isTagged(UUID uuid) {
        Long expiry = tagged.get(uuid);
        if (expiry == null) return false;
        if (expiry < System.currentTimeMillis()) {
            tagged.remove(uuid, expiry);
            return false;
        }
        return true;
    }

    public long remainingSeconds(UUID uuid) {
        Long expiry = tagged.get(uuid);
        if (expiry == null) return 0;
        long now = System.currentTimeMillis();
        if (expiry < now) {
            tagged.remove(uuid, expiry);
            return 0;
        }
        return Math.max(0, (expiry - now + 999) / 1000);
    }
}
