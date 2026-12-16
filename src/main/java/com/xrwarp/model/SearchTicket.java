package com.xrwarp.model;

import java.util.concurrent.CompletableFuture;

/**
 * 一次进行中的随机搜索票据。重复点击只允许存在一张（T09）。
 */
public final class SearchTicket {

    private final CompletableFuture<LocationHolder> future;
    private final CompletableFuture<LocationHolder> source;

    public SearchTicket(CompletableFuture<LocationHolder> future) {
        this(future, null);
    }

    /**
     * @param future 对调用方暴露的“异常也转 null”视图
     * @param source 内部原始 future；取消时必须完成它，才能触发票据清理
     */
    public SearchTicket(CompletableFuture<LocationHolder> future,
                        CompletableFuture<LocationHolder> source) {
        this.future = future;
        this.source = source;
    }

    public CompletableFuture<LocationHolder> getFuture() { return future; }

    /** 主动结束搜索；完成源 future 会触发清理回调，释放票据与队列计数。 */
    public void cancel() {
        if (source != null) {
            source.complete(null);
        } else if (!future.isDone()) {
            future.complete(null);
        }
    }

    /** 轻量坐标载体，避免热路径上反复构造 Bukkit Location。 */
    public static final class LocationHolder {
        public final String world;
        public final double x;
        public final double y;
        public final double z;
        public final float yaw;
        public final float pitch;

        public LocationHolder(String world, double x, double y, double z, float yaw, float pitch) {
            this.world = world;
            this.x = x;
            this.y = y;
            this.z = z;
            this.yaw = yaw;
            this.pitch = pitch;
        }
    }
}
