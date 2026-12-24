package com.xrwarp.config;

import com.xrwarp.testutil.TestSupport;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P2-4：收费 WAL 写超时配置默认值、合法范围 1~120 秒、越界/非法回退默认并告警。 */
public final class PaidJournalConfigTest {

    @Test
    void defaultAndValidTimeoutSecondsAreApplied() {
        XrConfig defaults = TestSupport.config(TestSupport.defaultYaml()).config();
        assertEquals(PaidJournalConfig.DEFAULT_WRITE_TIMEOUT_MILLIS,
                defaults.paidJournalWriteTimeoutMillis());
        assertEquals(5_000L, defaults.paidJournalWriteTimeoutMillis());

        List<String> warnings = new ArrayList<>();
        var low = TestSupport.defaultYaml();
        low.set("economy.paid-journal.write-timeout-seconds", 1);
        assertEquals(1_000L, PaidJournalConfig.parse(low, warnings));
        assertTrue(warnings.isEmpty());

        var custom = TestSupport.defaultYaml();
        custom.set("economy.paid-journal.write-timeout-seconds", 12);
        XrConfig configured = TestSupport.config(custom).config();
        assertEquals(12_000L, configured.paidJournalWriteTimeoutMillis());
        assertEquals(12_000L, PaidJournalConfig.parse(custom, warnings));
        assertTrue(warnings.isEmpty());

        var high = TestSupport.defaultYaml();
        high.set("economy.paid-journal.write-timeout-seconds", 120);
        assertEquals(120_000L, PaidJournalConfig.parse(high, warnings));
        assertTrue(warnings.isEmpty());
    }

    @Test
    void outOfRangeAndInvalidValuesFallbackToDefaultWithWarning() {
        for (Object invalid : List.of(0, 121, -1, 5.5, "5", true)) {
            var yaml = TestSupport.defaultYaml();
            yaml.set("economy.paid-journal.write-timeout-seconds", invalid);
            List<String> warnings = new ArrayList<>();
            long parsed = PaidJournalConfig.parse(yaml, warnings);
            assertEquals(5_000L, parsed, "非法值必须回退默认 5 秒：" + invalid);
            assertEquals(1, warnings.size(), "非法值必须产生告警：" + invalid);
            assertTrue(warnings.get(0).contains("economy.paid-journal.write-timeout-seconds")
                            && warnings.get(0).contains("1..120")
                            && warnings.get(0).contains("回退默认值 5"),
                    "告警必须含键名、范围与回退值：" + warnings);
        }
    }
}
