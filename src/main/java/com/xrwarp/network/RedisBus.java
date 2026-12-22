package com.xrwarp.network;

import com.xrwarp.config.XrConfig;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Redis 发布/订阅总线（纯 JDK RESP2 客户端，不依赖任何第三方 Redis 库）。
 *
 * <p>只有一条订阅连接和一个小发布线程，不把 Redis 放进主线程。连接断开后每 3 秒
 * 自动重连；发布失败只记日志，绝不影响本地代理传送。</p>
 *
 * <p>关闭路径严格非阻塞：{@link #close()} 只设置标记、关闭当前 socket 并立即
 * shutdownNow 发布线程，不做 join/awaitTermination，因此 reload/关服不会因为
 * Redis 慢响应卡住主线程。</p>
 */
public final class RedisBus {

    private final XrConfig.RedisSettings settings;
    private final Logger logger;
    private final AtomicBoolean running = new AtomicBoolean();
    private final ThreadPoolExecutor publisher;

    private volatile Socket subscriberSocket;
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
        if (settings.enabled() && usernamePresent() && !passwordPresent()) {
            logger.warning("Redis ACL 用户名已配置但密码为空，拒绝连接（fail-closed）");
            return false;
        }
        if (!settings.enabled() || publisher.isShutdown()
                || !running.compareAndSet(false, true)) return false;
        try {
            subscriberThread = new Thread(() -> subscribeLoop(listener),
                    "XrWarp-Redis-Subscriber");
            subscriberThread.setDaemon(true);
            subscriberThread.start();
            return true;
        } catch (Throwable t) {
            running.set(false);
            publisher.shutdownNow();
            logger.log(Level.WARNING, "Redis 初始化失败，跨服网络功能不可用：" + t.getMessage(), t);
            return false;
        }
    }

    private void subscribeLoop(BiConsumer<String, String> listener) {
        while (running.get()) {
            Socket socket = null;
            try {
                socket = openConnection();
                // 订阅连接必须阻塞等待消息；若沿用连接/发布超时，空闲超时会周期性断开并丢失 PUBLISH。
                socket.setSoTimeout(0);
                subscriberSocket = socket;
                InputStream in = new BufferedInputStream(socket.getInputStream());
                OutputStream out = new BufferedOutputStream(socket.getOutputStream());
                authenticate(out);
                if (settings.database() > 0) {
                    Resp.writeCommand(out, "SELECT", Integer.toString(settings.database()));
                }
                Resp.writeCommand(out, "SUBSCRIBE", settings.channel());
                while (running.get()) {
                    Object reply = Resp.read(in);
                    if (!(reply instanceof List<?> parts) || parts.isEmpty()) continue;
                    String kind = String.valueOf(parts.get(0));
                    if ("subscribe".equalsIgnoreCase(kind)) {
                        connected = true;
                        logger.info("Redis 已订阅：" + settings.channel());
                    } else if ("message".equalsIgnoreCase(kind) && parts.size() >= 3) {
                        String channel = String.valueOf(parts.get(1));
                        String message = String.valueOf(parts.get(2));
                        if (!settings.channel().equals(channel)) continue;
                        try {
                            listener.accept(channel, message);
                        } catch (Throwable t) {
                            logger.log(Level.FINE, "Redis 消息处理失败：" + t.getMessage(), t);
                        }
                    }
                }
            } catch (Throwable t) {
                connected = false;
                if (running.get()) {
                    long now = System.currentTimeMillis();
                    if (now - lastWarning > 30_000L) {
                        lastWarning = now;
                        logger.log(Level.WARNING, "Redis 连接断开，3 秒后重试：" + t.getMessage());
                    }
                    sleepQuietly(3_000L);
                }
            } finally {
                connected = false;
                closeQuietly(socket);
                if (subscriberSocket == socket) subscriberSocket = null;
            }
        }
    }

    public void publish(String message) {
        if (!running.get() || message == null || message.isEmpty()) return;
        try {
            publisher.execute(() -> {
                Socket socket = null;
                try {
                    socket = openConnection();
                    InputStream in = new BufferedInputStream(socket.getInputStream());
                    OutputStream out = new BufferedOutputStream(socket.getOutputStream());
                    authenticate(out);
                    if (settings.database() > 0) {
                        Resp.writeCommand(out, "SELECT", Integer.toString(settings.database()));
                    }
                    Resp.writeCommand(out, "PUBLISH", settings.channel(), message);
                    Resp.read(in);
                } catch (Throwable t) {
                    logger.log(Level.FINE, "Redis 发布失败：" + t.getMessage());
                } finally {
                    closeQuietly(socket);
                }
            });
        } catch (RejectedExecutionException e) {
            logger.fine("Redis 发布队列已满，丢弃一条消息");
        }
    }

    /** 完全非阻塞关闭：不 join 订阅线程、不 await 发布线程池。 */
    public void close() {
        running.set(false);
        connected = false;
        closeQuietly(subscriberSocket);
        subscriberSocket = null;
        publisher.shutdownNow();
    }

    private Socket openConnection() throws IOException {
        int timeout = Math.max(200, settings.timeoutMs());
        InetSocketAddress address = new InetSocketAddress(settings.host(), settings.port());
        Socket socket;
        if (settings.useSsl()) {
            SSLSocket ssl = (SSLSocket) SSLSocketFactory.getDefault().createSocket();
            ssl.connect(address, timeout);
            ssl.setSoTimeout(Math.max(500, settings.timeoutMs()));
            ssl.setTcpNoDelay(true);
            SSLParameters parameters = ssl.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            ssl.setSSLParameters(parameters);
            ssl.startHandshake();
            socket = ssl;
        } else {
            socket = new Socket();
            socket.connect(address, timeout);
            socket.setSoTimeout(Math.max(500, settings.timeoutMs()));
            socket.setTcpNoDelay(true);
        }
        return socket;
    }

    /** 兼容 Redis 6 ACL（AUTH username password）与传统 AUTH password。 */
    private void authenticate(OutputStream out) throws IOException {
        if (usernamePresent() && !passwordPresent()) throw new IOException("Redis ACL 用户名缺少密码");
        String[] command = authCommand(settings);
        if (command != null) Resp.writeCommand(out, command);
    }

    /** 测试与诊断用：返回本条连接应发送的 AUTH 参数（无认证时为 null）。 */
    static String[] authCommand(XrConfig.RedisSettings settings) {
        if (settings == null) return null;
        String user = settings.username();
        String pass = settings.password();
        boolean hasUser = user != null && !user.isEmpty();
        boolean hasPass = pass != null && !pass.isEmpty();
        if (hasUser) return new String[]{"AUTH", user, hasPass ? pass : ""};
        return hasPass ? new String[]{"AUTH", pass} : null;
    }

    private boolean usernamePresent() {
        return settings.username() != null && !settings.username().isEmpty();
    }

    private boolean passwordPresent() {
        return settings.password() != null && !settings.password().isEmpty();
    }

    private static void closeQuietly(Socket socket) {
        if (socket == null) return;
        try {
            socket.close();
        } catch (IOException ignored) {
            // 关闭阶段忽略连接异常
        }
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 最小 RESP2 编解码器，仅覆盖 AUTH/SELECT/SUBSCRIBE/PUBLISH 所需类型。 */
    static final class Resp {
        private Resp() {
        }

        static void writeCommand(OutputStream out, String... args) throws IOException {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream(64);
            buffer.write(('*' + Integer.toString(args.length) + "\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            for (String arg : args) {
                byte[] bytes = arg == null ? new byte[0] : arg.getBytes(StandardCharsets.UTF_8);
                buffer.write(('$' + Integer.toString(bytes.length) + "\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                buffer.write(bytes);
                buffer.write("\r\n".getBytes(StandardCharsets.US_ASCII));
            }
            out.write(buffer.toByteArray());
            out.flush();
        }

        static Object read(InputStream in) throws IOException {
            int marker = in.read();
            if (marker < 0) throw new IOException("Redis 连接已关闭");
            switch (marker) {
                case '+':
                    return readLine(in);
                case '-':
                    throw new IOException("Redis 错误：" + readLine(in));
                case ':':
                    return Long.parseLong(readLine(in));
                case '$': {
                    int length = Integer.parseInt(readLine(in));
                    if (length < 0) return null;
                    byte[] data = in.readNBytes(length);
                    if (data.length != length) throw new IOException("Redis 响应不完整");
                    expectCrlf(in);
                    return new String(data, StandardCharsets.UTF_8);
                }
                case '*': {
                    int count = Integer.parseInt(readLine(in));
                    if (count < 0) return null;
                    List<Object> values = new ArrayList<>(Math.min(count, 64));
                    for (int i = 0; i < count; i++) values.add(read(in));
                    return values;
                }
                default:
                    throw new IOException("无法识别的 Redis 响应类型：" + (char) marker);
            }
        }

        private static String readLine(InputStream in) throws IOException {
            ByteArrayOutputStream line = new ByteArrayOutputStream(32);
            int previous = -1;
            while (true) {
                int current = in.read();
                if (current < 0) throw new IOException("Redis 响应意外结束");
                if (previous == '\r' && current == '\n') {
                    byte[] bytes = line.toByteArray();
                    return new String(bytes, 0, bytes.length - 1, StandardCharsets.UTF_8);
                }
                line.write(current);
                previous = current;
                if (line.size() > 1_048_576) throw new IOException("Redis 响应行过长");
            }
        }

        private static void expectCrlf(InputStream in) throws IOException {
            if (in.read() != '\r' || in.read() != '\n') {
                throw new IOException("Redis 响应缺少 CRLF");
            }
        }
    }
}