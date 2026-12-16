package com.xrwarp.network;

import com.xrwarp.config.XrConfig;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;
import redis.clients.jedis.JedisPoolConfig;
import redis.clients.jedis.JedisPubSub;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Redis 发布/订阅总线。
 *
 * <p>只有一条订阅连接和一个小发布线程，不把 Redis 放进主线程。连接断开后每 3 秒
 * 自动重连；发布失败只记日志，绝不影响本地代理传送。</p>
 */
public final class RedisBus {

    private final XrConfig.RedisSettings settings;
    private final Logger logger;
    private final AtomicBoolean running = new AtomicBoolean();
    private final ThreadPoolExecutor publisher;

    private volatile JedisPool pool;
    private volatile JedisPubSub subscription;
    private volatile Thread subscriberThread;
    private volatile boolean connected;
    private long lastWarning;

    public RedisBus(XrConfig.RedisSettings settings, Logger logger) {
        this.settings = settings;
        this.logger = logger;
        this.publisher = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(512), task -> {
                    Thread thread = new Thread(task, "XrWarp-Redis-Publisher");
                    thread.setDaemon(true);
                    return thread;
                }, (task, executor) -> logger.fine("Redis 发布队列已满，丢弃一条网络消息"));
    }

    public boolean enabled() {
        return settings.enabled();
    }

    public boolean connected() {
        return connected;
    }

    public String channel() {
        return settings.channel();
    }

    public boolean start(BiConsumer<String, String> listener) {
        if (!settings.enabled() || publisher.isShutdown()
                || !running.compareAndSet(false, true)) return false;
        try {
            JedisPoolConfig poolConfig = new JedisPoolConfig();
            poolConfig.setMaxTotal(2);
            poolConfig.setMaxIdle(2);
            poolConfig.setMinIdle(0);
            poolConfig.setBlockWhenExhausted(true);
            poolConfig.setTestOnBorrow(true);
            String password = settings.password() == null || settings.password().isEmpty()
                    ? null : settings.password();
            pool = new JedisPool(poolConfig, settings.host(), settings.port(),
                    settings.timeoutMs(), password, settings.database());
            subscriberThread = new Thread(() -> subscribeLoop(listener),
                    "XrWarp-Redis-Subscriber");
            subscriberThread.setDaemon(true);
            subscriberThread.start();
            return true;
        } catch (Throwable t) {
            running.set(false);
            closePool();
            // 订阅线程启动失败时 publisher 也必须回收，否则每次 reload 都会泄漏一个线程池。
            publisher.shutdownNow();
            logger.log(Level.WARNING, "Redis 初始化失败，跨服网络功能不可用：" + t.getMessage(), t);
            return false;
        }
    }

    private void subscribeLoop(BiConsumer<String, String> listener) {
        while (running.get()) {
            try (Jedis jedis = pool.getResource()) {
                if (!running.get()) return;
                JedisPubSub pubSub = new JedisPubSub() {
                    @Override
                    public void onMessage(String channel, String message) {
                        if (!settings.channel().equals(channel)) return;
                        try {
                            listener.accept(channel, message);
                        } catch (Throwable t) {
                            logger.log(Level.FINE, "Redis 消息处理失败：" + t.getMessage(), t);
                        }
                    }

                    @Override
                    public void onSubscribe(String channel, int subscribedChannels) {
                        connected = true;
                        logger.info("Redis 已订阅：" + channel);
                    }

                    @Override
                    public void onUnsubscribe(String channel, int subscribedChannels) {
                        connected = false;
                    }
                };
                subscription = pubSub;
                jedis.subscribe(pubSub, settings.channel());
            } catch (Throwable t) {
                connected = false;
                if (running.get()) {
                    long now = System.currentTimeMillis();
                    // 断线期间每 30 秒最多刷一条，避免 Redis 挂掉时刷屏。
                    if (now - lastWarning > 30_000L) {
                        lastWarning = now;
                        logger.log(Level.WARNING, "Redis 连接断开，3 秒后重试："
                                + t.getMessage());
                    }
                    sleepQuietly(3_000L);
                }
            } finally {
                subscription = null;
            }
        }
    }

    public void publish(String message) {
        if (!running.get() || message == null || message.isEmpty() || pool == null) return;
        try {
            publisher.execute(() -> {
                try (Jedis jedis = pool.getResource()) {
                    jedis.publish(settings.channel(), message);
                } catch (Throwable t) {
                    connected = false;
                    logger.log(Level.FINE, "Redis 发布失败：" + t.getMessage(), t);
                }
            });
        } catch (RejectedExecutionException e) {
            logger.fine("Redis 发布队列已满，丢弃一条消息");
        }
    }

    public void close() {
        boolean wasRunning = running.getAndSet(false);
        connected = false;
        if (wasRunning) {
            JedisPubSub pubSub = subscription;
            if (pubSub != null) {
                try {
                    pubSub.unsubscribe();
                } catch (Throwable ignored) {
                    // 连接可能已经断开
                }
            }
            Thread thread = subscriberThread;
            if (thread != null) {
                thread.interrupt();
                try {
                    thread.join(2_000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        // 即使 start() 在创建连接池后失败，也要关闭线程池和连接池；重复 close 安全。
        publisher.shutdown();
        try {
            if (!publisher.awaitTermination(2, TimeUnit.SECONDS)) publisher.shutdownNow();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            publisher.shutdownNow();
        }
        closePool();
    }

    private void closePool() {
        JedisPool current = pool;
        pool = null;
        if (current != null) {
            try {
                current.close();
            } catch (Throwable ignored) {
                // 忽略关服时的连接异常
            }
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
