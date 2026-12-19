package com.xrwarp;

import com.xrwarp.store.Database;

import java.util.logging.Logger;

/** 启动/关服错误摘要与数据库失败清理辅助，保持主类行数上限与语义不变。 */
final class StartupErrors {
    private StartupErrors() {
    }

    /** 配置错误优先保留最靠近顶层的带文件名消息（如 worlds.yml/messages.yml 格式无效）。 */
    static String configErrorMessage(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            String text = current.getMessage();
            if (text != null && text.contains(".yml")) {
                int newline = text.indexOf('\n');
                return newline > 0 ? text.substring(0, newline) : text;
            }
        }
        return rootMessage(error);
    }

    /** 取最内层异常的文案，避免 Hikari 的 “Failed to initialize pool” 外壳盖住真正的 H2 报错。 */
    static String rootMessage(Throwable error) {
        String message = null;
        for (Throwable current = error; current != null; current = current.getCause()) {
            String text = current.getMessage();
            if (text != null && !text.isBlank()) message = text;
        }
        if (message == null) return error.getClass().getSimpleName();
        int newline = message.indexOf('\n');
        return newline > 0 ? message.substring(0, newline) : message;
    }

    /** H2 文件损坏时给出可执行的处置建议，而不是只丢一句 “连接失败”。 */
    static boolean looksCorrupted(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            String text = current.getMessage();
            if (text == null) continue;
            if (text.contains("90030") || text.contains("File corrupted")
                    || text.contains("文件损坏")) {
                return true;
            }
        }
        return false;
    }

    static void closeQuietly(Database database, Logger logger) {
        if (database == null) return;
        try {
            database.close();
        } catch (Throwable closeError) {
            logger.warning("启动取消时关闭数据库失败：" + rootMessage(closeError));
        }
    }
}
