package com.xrwarp.claim;

import com.xrwarp.model.ClaimRef;
import com.xrwarp.scheduler.SchedulerAdapter;
import com.xrwarp.scheduler.ThreadOwnership;
import org.bukkit.Location;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;

/**
 * 多领地插件 provider 注册与查询。
 *
 * <p>随机搜索和首次进服共用本类：查询全部 provider，任意一个返回 claim 就拒绝；
 * provider 查询异常返回 fail-closed 哨兵，调用方必须把哨兵当成“有领地”拒绝，
 * 不能当成“没有领地”放行。</p>
 */
public final class ClaimRegistry {

    /** provider 查询异常时的哨兵 claim：宁可拒绝候选点，也不把玩家送进未知领地。 */
    private static final String PROVIDER_ERROR_CLAIM = "__provider_error__";

    private final Plugin plugin;
    private final List<ClaimProvider> providers = new ArrayList<>();
    private final Map<String, ClaimProvider> providerById = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> consecutiveErrors = new ConcurrentHashMap<>();
    private final Map<String, Long> lastWarnAt = new ConcurrentHashMap<>();

    private volatile List<ClaimProvider> availableCache;
    private volatile long availableCheckedAt;

    public ClaimRegistry(Plugin plugin) {
        this.plugin = plugin;
    }

    public void register(ClaimProvider provider) {
        if (provider == null) return;
        providers.add(provider);
        providerById.put(provider.id(), provider);
        consecutiveErrors.put(provider.id(), new AtomicInteger(0));
        availableCache = null;
    }

    /** 5 秒缓存可用 provider 列表，避免每个随机候选点重复分配与状态检查。 */
    public List<ClaimProvider> availableProviders() {
        List<ClaimProvider> cached = availableCache;
        long now = System.currentTimeMillis();
        if (cached != null && now - availableCheckedAt < 5_000L) return cached;
        List<ClaimProvider> out = new ArrayList<>();
        for (ClaimProvider provider : providers) {
            try {
                // API 不兼容但插件已启用时也要加入查询：claimAt 会抛异常并被转成 fail-closed 哨兵。
                if (provider.available() || provider.installed()) out.add(provider);
            } catch (Throwable t) {
                warnProvider(provider.id(), "可用性检查异常", t);
            }
        }
        cached = List.copyOf(out);
        availableCache = cached;
        availableCheckedAt = now;
        return cached;
    }

    /**
     * 是否至少有一个“真的能查询”的 provider。
     * 不能只看 availableProviders()：该列表故意包含“插件已装但 API 不可用”的 provider，
     * 用于让随机点 fail-closed；若拿它判断模块可用性，会把整服 RTP 锁死。
     */
    public boolean hasAvailableProvider() {
        for (ClaimProvider provider : availableProviders()) {
            try {
                if (provider.available()) return true;
            } catch (Throwable suppressedError) {
                com.xrwarp.util.CatchLog.suppressed("ClaimRegistry", "可选兼容或清理路径", suppressedError);
                // 单个 provider 的可用性异常不应让其他 provider 失效
            }
        }
        return false;
    }

    /** 真正可查询的 provider 数量，用于状态输出。 */
    public int availableProviderCount() {
        int count = 0;
        for (ClaimProvider provider : availableProviders()) {
            try {
                if (provider.available()) count++;
            } catch (Throwable suppressedError) {
                com.xrwarp.util.CatchLog.suppressed("ClaimRegistry", "可选兼容或清理路径", suppressedError);
                // 同上：忽略单个 provider 的异常
            }
        }
        return count;
    }

    public Optional<ClaimProvider> byId(String id) {
        return id == null ? Optional.empty() : Optional.ofNullable(providerById.get(id));
    }

    private static final boolean FOLIA = SchedulerAdapter.detectFolia();

    /** 查询 provider 前强制断言当前线程拥有该位置所属区块；错误线程直接抛异常。 */
    private static void requireOwnerThread(Location location) {
        ThreadOwnership.assertChunkOwner(location, FOLIA);
    }

    /** 排除 WorldGuard 区域 provider 后的领地 claim 查询；WG 由 SafetyGate 单独处理。 */
    public Optional<ClaimRef> claimAtNonRegion(Location location) {
        if (location == null || location.getWorld() == null) return Optional.empty();
        requireOwnerThread(location);
        for (ClaimProvider provider : availableProviders()) {
            if (provider.id().equals("worldguard")) continue;
            try {
                Optional<ClaimRef> ref = provider.claimAt(location);
                consecutiveErrors.get(provider.id()).set(0);
                if (ref.isPresent()) return ref;
            } catch (Throwable t) {
                int errors = consecutiveErrors.get(provider.id()).incrementAndGet();
                warnProvider(provider.id(), "查询异常（连续第 " + errors + " 次），本次按有领地拒绝", t);
                return Optional.of(new ClaimRef(provider.id(), PROVIDER_ERROR_CLAIM));
            }
        }
        return Optional.empty();
    }

    /**
     * 按 provider id 做带线程归属断言的查询；异常直接抛出由调用方失败关闭。
     * SafetyGate 的 WorldGuard 过滤必须走本入口，禁止绕过 requireOwnerThread。
     */
    public Optional<ClaimRef> claimAtProviderGuarded(String id, Location location) {
        if (location == null || location.getWorld() == null) return Optional.empty();
        requireOwnerThread(location);
        if (id == null) return Optional.empty();
        ClaimProvider provider = providerById.get(id);
        if (provider == null) return Optional.empty();
        consecutiveErrors.get(id).set(0);
        return provider.claimAt(location);
    }

    /** 全量查询：包含 WorldGuard 区域，任一 claim 即拒绝。 */
    public Optional<ClaimRef> claimAt(Location location) {
        if (location == null || location.getWorld() == null) return Optional.empty();
        requireOwnerThread(location);
        for (ClaimProvider provider : availableProviders()) {
            try {
                Optional<ClaimRef> ref = provider.claimAt(location);
                consecutiveErrors.get(provider.id()).set(0);
                if (ref.isPresent()) return ref;
            } catch (Throwable t) {
                int errors = consecutiveErrors.get(provider.id()).incrementAndGet();
                warnProvider(provider.id(), "查询异常（连续第 " + errors + " 次），本次按有领地拒绝", t);
                return Optional.of(new ClaimRef(provider.id(), PROVIDER_ERROR_CLAIM));
            }
        }
        return Optional.empty();
    }

    /** provider 持续故障时每 10 秒最多打一行，避免随机搜索把日志刷爆。 */
    private void warnProvider(String id, String what, Throwable error) {
        long now = System.currentTimeMillis();
        Long last = lastWarnAt.get(id);
        if (last != null && now - last < 10_000L) return;
        lastWarnAt.put(id, now);
        plugin.getLogger().log(Level.WARNING, "Provider " + id + " " + what
                + "：" + (error == null ? "未知错误" : error.getMessage()));
    }

    public List<Map<String, Object>> diagnostics() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (ClaimProvider provider : providers) {
            Map<String, Object> row = new HashMap<>();
            row.put("id", provider.id());
            try {
                row.put("available", provider.available());
            } catch (Throwable t) {
                row.put("available", false);
            }
            AtomicInteger errors = consecutiveErrors.get(provider.id());
            row.put("errors", errors == null ? 0 : errors.get());
            out.add(row);
        }
        return out;
    }
}
