package com.xrwarp;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.logging.Logger;

/**
 * P1-02：启动专用 IO 阶段的配置文件准备器，只允许运行在启动 IO 线程/测试线程。
 *
 * <p>所有首次生成或旧段迁移都先写同目录临时文件并 {@code force(true)}，再通过
 * {@code ATOMIC_MOVE} 原子发布到最终文件名。目标已存在时永不覆盖，也不改写/删除
 * 用户损坏文件；在 move 前失败或进程中断时最终目标保持不存在或旧完整内容，旧
 * {@code config.yml} 段继续可读，下一次启动/准备会自动重试。</p>
 */
class ConfigFilePreparer {

    @FunctionalInterface
    interface AtomicMove {
        void move(Path source, Path target) throws IOException;
    }

    @FunctionalInterface
    interface ResourceLoader {
        byte[] load(String name) throws IOException;
    }

    static final AtomicMove REAL_MOVE =
            (source, target) -> Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);

    private final Plugin plugin;
    private final Logger logger;
    private final ResourceLoader resources;
    private final AtomicMove mover;

    ConfigFilePreparer(Plugin plugin) {
        this(plugin, plugin.getLogger(), name -> readResource(plugin, name), REAL_MOVE);
    }

    ConfigFilePreparer(Plugin plugin, Logger logger, ResourceLoader resources, AtomicMove mover) {
        this.plugin = plugin;
        this.logger = logger;
        this.resources = resources;
        this.mover = mover;
    }

    /**
     * 顺序准备 config.yml（仅缺失时）、messages.yml（仅缺失时）与 worlds.yml
     * （旧段迁移优先，否则示例），返回是否全部成功（已有目标不算失败，也不会被触碰）。
     */
    boolean prepare() {
        File dataFolder = plugin.getDataFolder();
        if (dataFolder == null) {
            logger.warning("插件数据目录为空，跳过内置配置文件准备");
            return false;
        }
        Path dir = dataFolder.toPath();
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            logger.warning("无法创建插件数据目录：" + dir + "：" + e.getMessage());
            return false;
        }
        boolean ok = true;
        ok &= installBundledIfMissing(dir, "config.yml");
        ok &= installBundledIfMissing(dir, "messages.yml");
        if (Files.exists(dir.resolve("worlds.yml"))) return ok;

        YamlConfiguration legacy = loadLegacyConfig(dir);
        if (legacy == null) {
            // 主 config.yml 存在但解析失败：留给 XrConfig fail-closed 明确报错，
            // 此处不生成 worlds.yml，更不能用示例覆盖/伪造迁移。
            logger.warning("config.yml 无法解析，暂不生成或迁移 worlds.yml；修复后重启会自动重试");
            return false;
        }
        YamlConfiguration migrated = new YamlConfiguration();
        Set<String> migratedIds = new HashSet<>();
        ConfigurationSection legacyWorlds = legacy.getConfigurationSection("rtp.worlds");
        ConfigurationSection legacyRegions = legacy.getConfigurationSection("rtp.regions");
        if (legacyWorlds != null) {
            for (String id : legacyWorlds.getKeys(false)) {
                if ("join".equalsIgnoreCase(id)) continue;
                ConfigurationSection src = legacyWorlds.getConfigurationSection(id);
                if (src == null) continue;
                copySection(src, migrated.createSection(id));
                migratedIds.add(id.toLowerCase(Locale.ROOT));
            }
        }
        if (legacyRegions != null) {
            for (String id : legacyRegions.getKeys(false)) {
                if ("join".equalsIgnoreCase(id)) continue;
                ConfigurationSection src = legacyRegions.getConfigurationSection(id);
                if (src == null) continue;
                ConfigurationSection dst = migrated.getConfigurationSection(id);
                if (dst == null) dst = migrated.createSection(id);
                copySection(src, dst);
                migratedIds.add(id.toLowerCase(Locale.ROOT));
            }
        }
        if (migratedIds.isEmpty()) return installBundledIfMissing(dir, "worlds.yml");

        String header = "# 从旧版 config.yml 的 rtp.worlds / rtp.regions 自动迁移生成。\n"
                + "# 同名 id 以本文件为准；详细字段说明见插件默认 worlds.yml 或文档。\n";
        byte[] bytes = (header + migrated.saveToString()).getBytes(StandardCharsets.UTF_8);
        if (installNew(dir.resolve("worlds.yml"), bytes, "worlds.yml")) {
            logger.info("已将旧版 rtp.worlds / rtp.regions 迁移到 worlds.yml（共 "
                    + migratedIds.size() + " 个世界/区域）");
            return true;
        }
        return !Files.exists(dir.resolve("worlds.yml")) ? false : ok;
    }

    private boolean installBundledIfMissing(Path dir, String name) {
        Path target = dir.resolve(name);
        if (Files.exists(target)) return true;
        byte[] bytes;
        try {
            bytes = resources.load(name);
        } catch (IOException e) {
            logger.warning(name + " 内置资源缺失：" + e.getMessage());
            return false;
        }
        return installNew(target, bytes, name);
    }

    private boolean installNew(Path target, byte[] content, String label) {
        if (Files.exists(target)) return true;
        try {
            writeAtomicNew(target, content, mover);
            return true;
        } catch (IOException e) {
            logger.warning(label + " 写入失败，最终文件保持不存在/旧完整内容，下次启动将重试："
                    + e.getMessage());
            return false;
        }
    }

    /**
     * 同目录临时文件写全 + force(true) 后原子 move；move 前任何失败都会删除临时文件，
     * 最终目标不存在或保持旧完整内容，绝不留下截断的有效文件名。
     */
    static void writeAtomicNew(Path target, byte[] content, AtomicMove move) throws IOException {
        Path dir = target.toAbsolutePath().getParent();
        if (dir == null) throw new IOException("目标缺少父目录：" + target);
        Files.createDirectories(dir);
        if (Files.exists(target)) throw new FileAlreadyExistsException(target.toString());
        Path temp = Files.createTempFile(dir, "." + target.getFileName() + ".", ".tmp");
        boolean published = false;
        try {
            try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buffer = ByteBuffer.wrap(content);
                while (buffer.hasRemaining()) channel.write(buffer);
                channel.force(true);
            }
            if (Files.exists(target)) throw new FileAlreadyExistsException(target.toString());
            move.move(temp, target);
            published = true;
            forceDirectory(dir);
        } finally {
            if (!published) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException cleanupError) {
                    loggerBestEffort(temp, cleanupError);
                }
            }
        }
    }

    private static void forceDirectory(Path dir) {
        try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException | UnsupportedOperationException ignored) {
            // 部分平台/文件系统不允许以只读句柄 force 目录；文件本身已 force 且 move 原子。
        }
    }

    private static void loggerBestEffort(Path temp, IOException error) {
        com.xrwarp.util.CatchLog.suppressed("ConfigFilePreparer", "临时文件清理", error);
        try {
            Files.deleteIfExists(temp);
        } catch (IOException ignored) {
            // 顶层临时文件不会被当成最终配置，后续准备仍可重试。
        }
    }

    private YamlConfiguration loadLegacyConfig(Path dir) {
        Path file = dir.resolve("config.yml");
        if (!Files.exists(file)) return new YamlConfiguration();
        YamlConfiguration legacy = new YamlConfiguration();
        try {
            legacy.load(file.toFile());
            return legacy;
        } catch (IOException | InvalidConfigurationException e) {
            logger.warning("config.yml 解析失败，旧段迁移暂跳过：" + e.getMessage());
            return null;
        }
    }

    private static void copySection(ConfigurationSection src, ConfigurationSection dst) {
        for (String key : src.getKeys(true)) {
            if (src.isConfigurationSection(key)) continue;
            dst.set(key, src.get(key));
        }
    }

    private static byte[] readResource(Plugin plugin, String name) throws IOException {
        InputStream stream = null;
        try {
            stream = plugin.getResource(name);
        } catch (RuntimeException e) {
            // 单元测试桩可能未初始化完整插件资源路径，回退到类加载器资源。
        }
        if (stream == null) {
            stream = ConfigFilePreparer.class.getClassLoader().getResourceAsStream(name);
        }
        if (stream == null) throw new IOException("内置资源不存在：" + name);
        try (InputStream in = stream) {
            return in.readAllBytes();
        }
    }
}