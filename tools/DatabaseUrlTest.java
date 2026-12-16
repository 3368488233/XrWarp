package com.xrwarp.store;

/**
 * 连接串拼装测试：锁定时区原样拼接、SSL 参数与主机/库名清洗。
 * 纯 Java，不需要数据库。
 */
public final class DatabaseUrlTest {

    private static int passed;
    private static int failed;

    public static void main(String[] args) {
        String mysql = Database.sqlUrl("mysql", "127.0.0.1", 3306, "minecraft",
                false, "Asia/Shanghai");
        check("使用 mysql 协议", mysql.startsWith("jdbc:mysql://127.0.0.1:3306/minecraft?"));
        check("IANA 时区原样拼接", mysql.contains("serverTimezone=Asia/Shanghai"));
        check("连接串不含 URL 编码", !mysql.contains("%"));
        check("关闭 SSL 时允许公钥", mysql.contains("useSSL=false")
                && mysql.contains("allowPublicKeyRetrieval=true"));
        check("字符集固定 UTF-8", mysql.contains("characterEncoding=UTF-8"));
        check("开启 TCP 保活", mysql.contains("tcpKeepAlive=true"));

        String mariadb = Database.sqlUrl("mariadb", "db.internal", 3307, "mc",
                true, "GMT+8");
        check("使用 mariadb 协议", mariadb.startsWith("jdbc:mariadb://db.internal:3307/mc?"));
        check("开启 SSL 时不再允许公钥检索", mariadb.contains("useSSL=true")
                && mariadb.contains("allowPublicKeyRetrieval=false"));
        check("GMT 偏移原样拼接", mariadb.contains("serverTimezone=GMT+8"));

        System.out.println("DatabaseUrlTest 通过 " + passed + " 项，失败 " + failed + " 项");
        if (failed > 0) System.exit(1);
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            passed++;
        } else {
            failed++;
            System.out.println("失败：" + name);
        }
    }
}
