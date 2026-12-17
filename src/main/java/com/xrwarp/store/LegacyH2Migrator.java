package com.xrwarp.store;

import com.xrwarp.config.XrConfig;
import com.xrwarp.model.FirstJoinRecord;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 旧 2.1.0 首次进服 H2 数据（xrwarp_anchor）自动检测、导出与迁移。
 *
 * <p>为什么需要单独的迁移器：2.1.0 的 H2 文件位于插件根目录（或旧配置指定的路径），
 * 使用 SA 用户、public schema 与 xrwarp_anchor 表，而 2.2+ 改用 data/xrwarp 的新表
 * xrwarp_first_join，且默认以空用户名连接。直接打开会因用户/表结构不匹配而失败，
 * 按旧版本建议手工 Recover 又容易丢失首次落点记录。这里在启动时自动完成：</p>
 * <ol>
 *   <li>如果目标路径本身就是 2.1 旧库，先改名腾出位置让新库正常建立；</li>
 *   <li>只读打开旧库（依次尝试 SA 与空用户），读取 xrwarp_anchor / 兼容新表；</li>
 *   <li>把旧记录导出为可读 TSV 备份（与 2.0 TSV 同格式），再按 UUID 导入新库；</li>
 *   <li>已有 UUID 不覆盖；全部成功且无无效行时把旧文件改名为 .migrated 留档；</li>
 *   <li>坏库先尝试 H2 Recover 生成脚本并导入临时内存库，失败则保留原文件并给出明确日志。</li>
 * </ol>
 */
public final class LegacyH2Migrator {

    private static final String ANCHOR_TABLE = "xrwarp_anchor";
    private static final String FIRST_JOIN_TABLE = "xrwarp_first_join";

    private LegacyH2Migrator() {
    }

    /** 单次迁移报告；可由启动日志与管理命令复用。 */
    public record Report(int scannedFiles, int imported, int existed, int invalid,
                         int failedFiles, List<Path> exports, List<String> errors) {
        public boolean clean() {
            return failedFiles == 0 && invalid == 0;
        }

        public String summary() {
            StringBuilder text = new StringBuilder("扫描旧 H2 文件 ")
                    .append(scannedFiles).append(" 个，导入 ").append(imported)
                    .append(" 条，已存在跳过 ").append(existed).append(" 条，无效 ")
                    .append(invalid).append(" 条，失败文件 ").append(failedFiles).append(" 个");
            if (!exports.isEmpty()) text.append("，导出备份 ").append(exports.size()).append(" 份");
            if (!errors.isEmpty()) text.append("；").append(errors.get(0));
            return text.toString();
        }
    }

    /**
     * 启动 Database.open 之前的兼容处理：当配置的 H2 目标文件本身就是 2.1 旧表时，
     * 把它改名为 *.legacy-2.1.mv.db，交给新建的目标库与后续迁移器导入。
     *
     * @return true 表示检测到并已腾出旧目标文件
     */
    public static boolean relocateLegacyTargetIfNeeded(Path dataFolder,
                                                       XrConfig.StorageSettings settings,
                                                       Logger logger) {
        if (dataFolder == null || settings == null) return false;
        if (Database.SqlDialect.parse(settings.type()) != Database.SqlDialect.H2) return false;
        Path target = targetFile(dataFolder, settings);
        if (target == null || !Files.isRegularFile(target)) return false;
        if (!isAnchorDatabase(target)) return false;
        Path backup = uniqueSibling(target, ".legacy-2.1.mv.db");
        try {
            moveDatabaseFiles(target, backup);
            logger.info("检测到 2.1 旧 H2 库位于当前目标路径，已改名为 "
                    + backup.getFileName() + "，稍后自动导入新库");
            return true;
        } catch (IOException e) {
            logger.log(Level.WARNING, "旧 H2 目标文件改名失败，将无法自动迁移：" + e.getMessage(), e);
            return false;
        }
    }

    /** 由 storage.h2.file 解析出实际 .mv.db 文件路径；内存库返回 null。 */
    public static Path targetFile(Path dataFolder, XrConfig.StorageSettings settings) {
        if (settings == null) return null;
        String configured = settings.h2File() == null ? "" : settings.h2File().trim();
        if (configured.isEmpty() || configured.startsWith("mem:")) return null;
        Path file = Path.of(configured);
        if (!file.isAbsolute()) file = dataFolder.resolve(file);
        file = file.toAbsolutePath().normalize();
        String name = file.getFileName().toString();
        if (!name.toLowerCase(Locale.ROOT).endsWith(".mv.db")) {
            file = file.resolveSibling(name + ".mv.db");
        }
        return file;
    }

    /**
     * 扫描插件目录内的旧 H2 文件并导入当前存储。
     * 当前目标库（包括新建的 data/xrwarp.mv.db）会被排除，避免自己迁移自己。
     */
    public static Report migrateAll(Path dataFolder, Path targetFile, FirstJoinStore store,
                                    Logger logger) {
        if (dataFolder == null || store == null || !store.available()) {
            return new Report(0, 0, 0, 0, 0, List.of(), List.of("首次进服存储不可用，跳过旧 H2 迁移"));
        }
        List<Path> candidates = findLegacyFiles(dataFolder, targetFile);
        int imported = 0;
        int existed = 0;
        int invalid = 0;
        int failedFiles = 0;
        List<Path> exports = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        for (Path file : candidates) {
            FileResult result = migrateFile(file, store, logger);
            imported += result.imported;
            existed += result.existed;
            invalid += result.invalid;
            if (result.error != null) {
                failedFiles++;
                errors.add(file.getFileName() + "：" + result.error);
            }
            if (result.export != null) exports.add(result.export);
        }
        Report report = new Report(candidates.size(), imported, existed, invalid, failedFiles,
                List.copyOf(exports), List.copyOf(errors));
        if (candidates.size() > 0) {
            if (report.clean()) logger.info("旧 2.1 H2 迁移完成：" + report.summary());
            else logger.warning("旧 2.1 H2 迁移存在未导入项（原文件已保留）：" + report.summary());
        }
        return report;
    }

    private static List<Path> findLegacyFiles(Path dataFolder, Path target) {
        List<Path> found = new ArrayList<>();
        Path normalizedTarget = target == null ? null : target.toAbsolutePath().normalize();
        addIfPresent(found, dataFolder.resolve("xrwarp.mv.db"), normalizedTarget);
        addIfPresent(found, dataFolder.resolve("xrwarp_anchor.mv.db"), normalizedTarget);
        addIfPresent(found, dataFolder.resolve("data/xrwarp.mv.db"), normalizedTarget);
        addIfPresent(found, dataFolder.resolve("data/xrwarp_anchor.mv.db"), normalizedTarget);
        // 改名后的 *.legacy-2.1.mv.db 以及其他遗留 .mv.db 也要扫到；
        // 只扫插件目录与 data 一层，不递归遍历服务器其他插件目录。
        scanLayer(found, dataFolder, normalizedTarget);
        scanLayer(found, dataFolder.resolve("data"), normalizedTarget);
        found.sort(Comparator.comparing(Path::toString));
        return found;
    }

    private static void scanLayer(List<Path> found, Path dir, Path target) {
        if (dir == null || !Files.isDirectory(dir)) return;
        try (var stream = Files.list(dir)) {
            stream.filter(Files::isRegularFile)
                    .filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".mv.db"))
                    .forEach(p -> addIfPresent(found, p, target));
        } catch (IOException ignored) {
            // 目录不可读时保留其余显式候选，迁移失败不影响启动。
        }
    }

    private static void addIfPresent(List<Path> found, Path file, Path target) {
        Path normalized = file.toAbsolutePath().normalize();
        if (!Files.isRegularFile(normalized)) return;
        if (target != null && normalized.equals(target)) return;
        if (!found.contains(normalized)) found.add(normalized);
    }

    private static FileResult migrateFile(Path file, FirstJoinStore store, Logger logger) {
        FileResult result = new FileResult();
        ReadResult read;
        try {
            read = readDirect(file);
        } catch (Exception directError) {
            if (!looksCorrupt(directError)) {
                result.error = rootMessage(directError);
                logger.log(Level.FINE, "旧 H2 文件无法读取：" + file.getFileName(), directError);
                return result;
            }
            try {
                read = readViaRecover(file);
            } catch (Exception recoverError) {
                result.error = "直接读取失败（" + rootMessage(directError) + "），Recover 也失败（"
                        + rootMessage(recoverError) + "）；原文件保留，可先用旧 2.1 插件打开或手工备份";
                return result;
            }
        }
        result.invalid = read.invalid;
        if (read.records.isEmpty() && read.invalid > 0) {
            result.error = "旧库只有无效记录，保留原文件";
            return result;
        }
        try {
            Path export = writeExport(file, read.records, logger);
            result.export = export;
        } catch (IOException e) {
            result.error = "导出 TSV 失败：" + e.getMessage();
            return result;
        }
        for (FirstJoinRecord record : read.records) {
            FirstJoinStore.ImportResult imported = store.importIfAbsent(record);
            switch (imported) {
                case IMPORTED -> result.imported++;
                case EXISTS -> result.existed++;
                case FAILED -> result.failed++;
            }
        }
        if (result.failed > 0) {
            result.error = result.failed + " 条写入新库失败";
            return result;
        }
        if (read.invalid > 0) {
            result.error = "存在 " + read.invalid + " 条无效记录，保留原文件供人工核对";
            return result;
        }
        Path migrated = uniqueSibling(file, ".migrated");
        try {
            moveDatabaseFiles(file, migrated);
        } catch (IOException e) {
            result.error = "导入成功但旧文件改名失败，下次启动会跳过已存在 UUID：" + e.getMessage();
        }
        return result;
    }

    private static boolean looksCorrupt(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            String text = current.getMessage();
            if (text == null) continue;
            if (text.contains("90030") || text.toLowerCase(Locale.ROOT).contains("corrupt")
                    || text.contains("文件损坏")) {
                return true;
            }
        }
        return false;
    }

    private static ReadResult readDirect(Path file) throws Exception {
        Exception authOrOpen = null;
        for (String[] credentials : new String[][]{{"sa", ""}, {"", ""}}) {
            try (Connection connection = openFile(file, credentials[0], credentials[1], false)) {
                return readRecords(connection);
            } catch (SQLException e) {
                authOrOpen = e;
                // 认证失败才尝试下一个用户；损坏/IO 错误直接抛出给 Recover 路径。
                if (!looksLikeAuthFailure(e)) throw e;
            }
        }
        throw authOrOpen == null ? new SQLException("无法打开旧 H2 文件") : authOrOpen;
    }

    private static boolean looksLikeAuthFailure(SQLException error) {
        for (SQLException current = error; current != null; current = current.getNextException()) {
            if (current.getErrorCode() == 28000) return true;
            String state = current.getSQLState();
            if (state != null && state.startsWith("28")) return true;
        }
        return false;
    }

    /**
     * 损坏旧库的恢复路径：复制到临时目录运行 H2 Recover 生成脚本，
     * 再把脚本导入临时内存库后读取记录。不修改原文件，失败时原文件保持原样。
     */
    private static ReadResult readViaRecover(Path file) throws Exception {
        Path tempDir = Files.createTempDirectory("xrwarp-legacy-h2-recover-");
        try {
            String fileName = file.getFileName().toString();
            String baseName = fileName.toLowerCase(Locale.ROOT).endsWith(".mv.db")
                    ? fileName.substring(0, fileName.length() - 6) : fileName;
            Path copy = tempDir.resolve(baseName + ".mv.db");
            Files.copy(file, copy, StandardCopyOption.REPLACE_EXISTING);
            ByteArrayOutputStream logBuf = new ByteArrayOutputStream();
            try (PrintStream out = new PrintStream(logBuf, true, StandardCharsets.UTF_8)) {
                Class<?> recover = Class.forName("org.h2.tools.Recover");
                Object tool = recover.getDeclaredConstructor().newInstance();
                recover.getMethod("setOut", PrintStream.class).invoke(tool, out);
                recover.getMethod("runTool", String[].class).invoke(tool,
                        (Object) new String[]{"-dir", tempDir.toString(), "-db", baseName});
            }
            Path script = tempDir.resolve(baseName + ".h2.sql");
            if (!Files.isRegularFile(script)) {
                throw new IOException("Recover 未生成脚本：" + logBuf.toString(StandardCharsets.UTF_8).trim());
            }
            String memoryName = "recover_" + UUID.randomUUID().toString().replace("-", "");
            String url = "jdbc:h2:mem:" + memoryName
                    + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
            try {
                Class<?> runScript = Class.forName("org.h2.tools.RunScript");
                Method execute = runScript.getMethod("execute", String.class, String.class,
                        String.class, String.class, java.nio.charset.Charset.class, boolean.class);
                execute.invoke(null, url, "sa", "", script.toString(), StandardCharsets.UTF_8, true);
            } catch (ReflectiveOperationException e) {
                throw new IOException("RunScript 不可用：" + rootMessage(e), e);
            }
            try (Connection connection = DriverManager.getConnection(url, "sa", "");
                 Statement statement = connection.createStatement()) {
                statement.execute("SET SCHEMA public");
                return readRecords(connection);
            }
        } finally {
            deleteRecursively(tempDir);
        }
    }

    private static Connection openFile(Path file, String user, String password,
                                       boolean mustExist) throws SQLException {
        String path = file.toAbsolutePath().toString().replace('\\', '/');
        if (path.toLowerCase(Locale.ROOT).endsWith(".mv.db")) {
            path = path.substring(0, path.length() - 6);
        }
        String url = "jdbc:h2:file:" + path
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;ACCESS_MODE_DATA=r;LOCK_TIMEOUT=1000"
                + (mustExist ? ";IFEXISTS=TRUE" : "");
        try {
            Database.findDriver("org.h2.Driver");
        } catch (RuntimeException ignored) {
            // 驱动已加载但 findDriver 抛错时仍交给 DriverManager；最终连接失败会明确报出。
        }
        return DriverManager.getConnection(url, user, password);
    }

    private static boolean isAnchorDatabase(Path file) {
        for (String[] credentials : new String[][]{{"sa", ""}, {"", ""}}) {
            try (Connection connection = openFile(file, credentials[0], credentials[1], true);
                 Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(
                         "SELECT COUNT(*) FROM " + ANCHOR_TABLE)) {
                if (rs.next()) return true;
            } catch (Exception ignored) {
                // 尝试下一个凭据；全部失败说明不是 2.1 旧库或文件损坏。
            }
        }
        return false;
    }

    private static ReadResult readRecords(Connection connection) throws SQLException {
        List<FirstJoinRecord> records = new ArrayList<>();
        int invalid = 0;
        if (tableExists(connection, ANCHOR_TABLE)) {
            String sql = "SELECT uuid, world, x, y, z, yaw, pitch, status, updated_at FROM "
                    + ANCHOR_TABLE;
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(sql)) {
                while (rs.next()) {
                    FirstJoinRecord record = parseAnchor(rs);
                    if (record == null) invalid++;
                    else records.add(record);
                }
            }
            return new ReadResult(records, invalid);
        }
        if (tableExists(connection, FIRST_JOIN_TABLE)) {
            String sql = "SELECT player_uuid, record_state, world_name, pos_x, pos_y, pos_z,"
                    + " yaw, pitch, updated_at FROM " + FIRST_JOIN_TABLE;
            try (Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery(sql)) {
                while (rs.next()) {
                    FirstJoinRecord record = parseFirstJoin(rs);
                    if (record == null) invalid++;
                    else records.add(record);
                }
            }
            return new ReadResult(records, invalid);
        }
        throw new SQLException("旧库中没有 " + ANCHOR_TABLE + " 或 " + FIRST_JOIN_TABLE + " 表");
    }

    private static boolean tableExists(Connection connection, String table) {
        String sql = "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE LOWER(TABLE_NAME)=?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, table.toLowerCase(Locale.ROOT));
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() && rs.getLong(1) > 0;
            }
        } catch (SQLException e) {
            return false;
        }
    }

    private static FirstJoinRecord parseAnchor(ResultSet rs) {
        try {
            UUID uuid = UUID.fromString(rs.getString(1).trim());
            String world = rs.getString(2);
            double x = rs.getDouble(3);
            double y = rs.getDouble(4);
            double z = rs.getDouble(5);
            float yaw = rs.getFloat(6);
            float pitch = rs.getFloat(7);
            String rawStatus = rs.getString(8);
            long updatedAt = rs.getLong(9);
            if (updatedAt <= 0) updatedAt = System.currentTimeMillis();
            FirstJoinRecord.State state = legacyState(rawStatus);
            if (state == null) return null;
            FirstJoinRecord record = new FirstJoinRecord(uuid, world == null ? null : world.trim(),
                    x, y, z, yaw, pitch, state, updatedAt);
            return record.valid() ? record : null;
        } catch (RuntimeException | SQLException e) {
            return null;
        }
    }

    /** 2.1 的 ACTIVE 表示落点已生效；PENDING 继续保留为 PENDING 让新版本续写 DONE。 */
    private static FirstJoinRecord.State legacyState(String raw) {
        if (raw == null) return null;
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case "PENDING" -> FirstJoinRecord.State.PENDING;
            case "ACTIVE", "DONE" -> FirstJoinRecord.State.DONE;
            default -> null;
        };
    }

    private static FirstJoinRecord parseFirstJoin(ResultSet rs) {
        try {
            UUID uuid = UUID.fromString(rs.getString(1).trim());
            FirstJoinRecord.State state = FirstJoinRecord.State.valueOf(
                    rs.getString(2).trim().toUpperCase(Locale.ROOT));
            String world = rs.getString(3);
            double x = rs.getDouble(4);
            double y = rs.getDouble(5);
            double z = rs.getDouble(6);
            float yaw = (float) rs.getDouble(7);
            float pitch = (float) rs.getDouble(8);
            long updatedAt = rs.getLong(9);
            if (updatedAt <= 0) updatedAt = System.currentTimeMillis();
            FirstJoinRecord record = new FirstJoinRecord(uuid, world == null ? null : world.trim(),
                    x, y, z, yaw, pitch, state, updatedAt);
            return record.valid() ? record : null;
        } catch (RuntimeException | SQLException e) {
            return null;
        }
    }

    /** 导出与 2.0 TSV 完全同格式，既能人工查看，也能被 FirstJoinStore#migrateLegacy 直接消费。 */
    private static Path writeExport(Path legacyFile, List<FirstJoinRecord> records,
                                    Logger logger) throws IOException {
        Path export = legacyFile.resolveSibling(legacyFile.getFileName() + ".export.tsv");
        StringBuilder text = new StringBuilder("# XrWarp 2.1 H2 自动导出，可由 first-join.tsv 迁移逻辑复用\n");
        for (FirstJoinRecord record : records) {
            text.append(record.uuid()).append('\t')
                    .append(record.state().name()).append('\t')
                    .append(record.world()).append('\t')
                    .append(record.x()).append('\t')
                    .append(record.y()).append('\t')
                    .append(record.z()).append('\t')
                    .append(record.yaw()).append('\t')
                    .append(record.pitch()).append('\t')
                    .append(record.updatedAt()).append('\n');
        }
        Files.writeString(export, text.toString(), StandardCharsets.UTF_8);
        logger.fine("旧 H2 数据已导出：" + export.getFileName());
        return export;
    }

    private static Path uniqueSibling(Path file, String suffix) {
        Path candidate = file.resolveSibling(file.getFileName() + suffix);
        if (!Files.exists(candidate)) return candidate;
        return file.resolveSibling(file.getFileName() + suffix + "."
                + System.currentTimeMillis());
    }

    /** 连同 H2 可能存在的 trace 文件一起改名，避免旧 trace 继续留在主文件名旁。 */
    private static void moveDatabaseFiles(Path file, Path target) throws IOException {
        Files.move(file, target, StandardCopyOption.REPLACE_EXISTING);
        String path = file.toString();
        if (path.endsWith(".mv.db")) {
            Path trace = Path.of(path.substring(0, path.length() - 6) + ".trace.db");
            if (Files.isRegularFile(trace)) {
                Path traceTarget = target.resolveSibling(target.getFileName() + ".trace");
                Files.move(trace, traceTarget, StandardCopyOption.REPLACE_EXISTING);
            }
        }
    }

    private static void deleteRecursively(Path dir) {
        if (dir == null || !Files.exists(dir)) return;
        try (var walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // 临时恢复目录清理失败不影响主流程。
                }
            });
        } catch (IOException ignored) {
            // 同上。
        }
    }

    private static String rootMessage(Throwable error) {
        String message = error == null ? null : error.getMessage();
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current.getMessage() != null && !current.getMessage().isBlank()) {
                message = current.getMessage();
            }
        }
        if (message == null) return error == null ? "未知错误" : error.getClass().getSimpleName();
        int newline = message.indexOf('\n');
        return newline > 0 ? message.substring(0, newline) : message;
    }

    private record ReadResult(List<FirstJoinRecord> records, int invalid) {
    }

    private static final class FileResult {
        int imported;
        int existed;
        int invalid;
        int failed;
        Path export;
        String error;
    }
}