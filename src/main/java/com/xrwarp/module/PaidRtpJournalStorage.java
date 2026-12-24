package com.xrwarp.module;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.logging.Logger;

/** 收费 RTP WAL 的磁盘读写：追加 force(true)、启动加载、临时文件原子压缩。 */
final class PaidRtpJournalStorage {

    private PaidRtpJournalStorage() {
    }

    static List<PaidRtpJournal.Operation> read(Path file, Logger logger) throws IOException {
        List<PaidRtpJournal.Operation> operations = new ArrayList<>();
        if (file == null || !Files.isRegularFile(file)) return operations;
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank() || line.startsWith("#")) continue;
                PaidRtpJournal.Operation operation = PaidRtpJournalCodec.parse(line);
                if (operation == null) {
                    logger.warning("收费 RTP 操作日志存在损坏行，已忽略");
                    continue;
                }
                operations.add(operation);
            }
        }
        return operations;
    }

    static void append(Path file, PaidRtpJournal.Operation operation) throws IOException {
        Path parent = file.getParent();
        if (parent != null) Files.createDirectories(parent);
        byte[] bytes = (PaidRtpJournalCodec.encode(operation) + "\n").getBytes(StandardCharsets.UTF_8);
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
            if (channel.size() == 0) {
                writeFully(channel, (PaidRtpJournalCodec.HEADER + "\n").getBytes(StandardCharsets.UTF_8));
            }
            writeFully(channel, bytes);
            channel.force(true);
        }
    }

    /** 写入临时文件并 force(true)，在可选测试钩子后原子替换；失败清理临时文件并保留旧文件。 */
    static void compact(Path file, List<PaidRtpJournal.Operation> snapshot,
                        Consumer<Path> hook, Logger logger) throws IOException {
        Path temp = null;
        try {
            Path parent = file.getParent();
            if (parent != null) Files.createDirectories(parent);
            temp = file.resolveSibling(file.getFileName() + ".tmp-" + System.nanoTime());
            try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE)) {
                writeFully(channel, (PaidRtpJournalCodec.HEADER + "\n").getBytes(StandardCharsets.UTF_8));
                ByteBuffer buffer = ByteBuffer.allocate(64 * 1024);
                for (PaidRtpJournal.Operation operation : snapshot) {
                    byte[] line = (PaidRtpJournalCodec.encode(operation) + "\n")
                            .getBytes(StandardCharsets.UTF_8);
                    if (line.length > buffer.capacity()) {
                        writeFully(channel, line);
                        continue;
                    }
                    if (buffer.remaining() < line.length) flushBuffer(channel, buffer);
                    buffer.put(line);
                }
                flushBuffer(channel, buffer);
                channel.force(true);
            }
            if (hook != null) hook.accept(temp);
            Path moving = temp;
            try {
                Files.move(moving, file, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(moving, file, StandardCopyOption.REPLACE_EXISTING);
            }
            temp = null;
        } finally {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    logger.fine("清理压缩临时文件失败：" + temp);
                }
            }
        }
    }

    private static void flushBuffer(FileChannel channel, ByteBuffer buffer) throws IOException {
        buffer.flip();
        while (buffer.hasRemaining()) channel.write(buffer);
        buffer.clear();
    }

    private static void writeFully(FileChannel channel, byte[] bytes) throws IOException {
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        while (buffer.hasRemaining()) channel.write(buffer);
    }
}
