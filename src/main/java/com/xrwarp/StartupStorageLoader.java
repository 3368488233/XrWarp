package com.xrwarp;

import com.xrwarp.config.XrConfig;
import com.xrwarp.store.Database;
import com.xrwarp.store.FirstJoinStore;
import com.xrwarp.store.LegacyH2Migrator;
import com.xrwarp.store.WorldVisitStore;

import java.io.File;
import java.util.List;
import java.util.logging.Logger;

import static com.xrwarp.StartupErrors.configErrorMessage;

/**
 * 启动 IO 阶段的首登存储准备：在发布 READY 之前完成表结构校验、旧 TSV 与旧 2.1 H2 迁移，
 * 保证任何进入运行时门控的登录都不会遇到“已 READY 但 FirstJoinStore 尚未 load”的假就绪窗口。
 */
final class StartupStorageLoader {

    record Prepared(FirstJoinStore store, WorldVisitStore worldVisitStore,
                    LegacyH2Migrator.Report legacyReport) {
    }

    private StartupStorageLoader() {
    }

    static Prepared load(File dataFolder, XrConfig.Snapshot snapshot, Database database, Logger logger) {
        FirstJoinStore store = new FirstJoinStore(database, logger);
        WorldVisitStore worldVisitStore = new WorldVisitStore(database, logger);
        boolean worldVisitsLoaded = false;
        try {
            worldVisitsLoaded = worldVisitStore.load();
        } catch (Throwable t) {
            logger.warning("按世界首次进入存储加载失败：" + configErrorMessage(t));
        }
        if (!worldVisitsLoaded) {
            logger.warning("按世界首次进入存储不可用，该模块保持 fail-closed 停用");
        }
        boolean loaded = false;
        try {
            loaded = store.load();
        } catch (Throwable t) {
            logger.warning("首次进服存储加载失败：" + configErrorMessage(t));
        }
        if (!loaded) {
            logger.warning("首次进服存储不可用，首次进服将保持 fail-closed 默认出生");
            return new Prepared(store, worldVisitStore, emptyReport());
        }
        try {
            store.migrateLegacy(new File(dataFolder, "first-join.tsv").toPath());
        } catch (Throwable t) {
            logger.warning("旧 TSV 首登记录迁移失败：" + configErrorMessage(t));
        }
        LegacyH2Migrator.Report report = emptyReport();
        try {
            report = LegacyH2Migrator.migrateAll(dataFolder.toPath(),
                    LegacyH2Migrator.targetFile(dataFolder.toPath(), snapshot.storage()), store, logger);
            if (report.scannedFiles() > 0) {
                logger.info("旧 2.1 H2 迁移完成：" + report.summary());
            }
        } catch (Throwable t) {
            logger.warning("旧 2.1 H2 启动迁移失败：" + configErrorMessage(t));
        }
        return new Prepared(store, worldVisitStore, report);
    }

    static void closeQuietly(FirstJoinStore store, WorldVisitStore worldVisitStore, Logger logger) {
        if (store != null) {
            try {
                store.close();
            } catch (Throwable t) {
                logger.warning("启动中止时关闭首登存储失败：" + configErrorMessage(t));
            }
        }
        if (worldVisitStore != null) {
            try {
                worldVisitStore.close();
            } catch (Throwable t) {
                logger.warning("启动中止时关闭按世界首次进入存储失败：" + configErrorMessage(t));
            }
        }
    }

    private static LegacyH2Migrator.Report emptyReport() {
        return new LegacyH2Migrator.Report(0, 0, 0, 0, 0, List.of(), List.of());
    }
}
