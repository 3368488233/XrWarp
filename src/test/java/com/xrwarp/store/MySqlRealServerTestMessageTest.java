package com.xrwarp.store;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** P3-3：真实数据库冒烟缺参数时必须给出可执行的修复指引，而不是难以理解的空错误。 */
public final class MySqlRealServerTestMessageTest {

    @Test
    void missingParameterMessageListsRequiredPropertiesExampleAndCiGuarantee() {
        String message = MySqlRealServerTest.missingPropertyMessage("xrwarp.real.db.type");
        assertTrue(message.contains("xrwarp.real.db.type")
                        && message.contains("xrwarp.real.db.port"),
                "必须列出必需系统属性：" + message);
        for (String optional : new String[]{"xrwarp.real.db.host", "xrwarp.real.db.name",
                "xrwarp.real.db.user", "xrwarp.real.db.password"}) {
            assertTrue(message.contains(optional), "必须列明可选系统属性 " + optional + "：" + message);
        }
        assertTrue(message.contains("-Dxrwarp.real.mysql.exclude=none")
                        && message.contains("-Dxrwarp.real.db.type=mysql")
                        && message.contains("-Dxrwarp.real.db.port=3306")
                        && message.contains("test -Dtest=MySqlRealServerTest"),
                "必须给出可直接执行的示例命令：" + message);
        assertTrue(message.contains("run-ci-storage-smoke.sh") && message.contains("不会跳过"),
                "必须说明 CI 强制真实执行且不会跳过：" + message);
    }
}
