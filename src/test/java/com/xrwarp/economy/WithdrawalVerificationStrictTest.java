package com.xrwarp.economy;

import com.xrwarp.economy.EconomyBridge.WithdrawalVerification;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P2-1 回归：交易核验结果必须严格枚举解析，不得子串猜测。 */
public final class WithdrawalVerificationStrictTest {

    @Test
    void onlyExactWhitelistBooleansAndEnumsAreAccepted() {
        assertEquals(WithdrawalVerification.CHARGED, EconomyBridge.parseWithdrawalVerification("CHARGED"));
        assertEquals(WithdrawalVerification.CHARGED, EconomyBridge.parseWithdrawalVerification("charged"));
        assertEquals(WithdrawalVerification.CHARGED, EconomyBridge.parseWithdrawalVerification("ChArGeD"));
        assertEquals(WithdrawalVerification.NOT_CHARGED,
                EconomyBridge.parseWithdrawalVerification("NOT_CHARGED"));
        assertEquals(WithdrawalVerification.NOT_CHARGED,
                EconomyBridge.parseWithdrawalVerification("not_charged"));
        assertEquals(WithdrawalVerification.UNKNOWN, EconomyBridge.parseWithdrawalVerification("UNKNOWN"));
        assertEquals(WithdrawalVerification.UNKNOWN, EconomyBridge.parseWithdrawalVerification("unknown"));
        assertEquals(WithdrawalVerification.CHARGED, EconomyBridge.parseWithdrawalVerification(Boolean.TRUE));
        assertEquals(WithdrawalVerification.NOT_CHARGED,
                EconomyBridge.parseWithdrawalVerification(Boolean.FALSE));
        assertEquals(WithdrawalVerification.CHARGED,
                EconomyBridge.parseWithdrawalVerification(WithdrawalVerification.CHARGED));
        assertEquals(WithdrawalVerification.NOT_CHARGED,
                EconomyBridge.parseWithdrawalVerification(WithdrawalVerification.NOT_CHARGED));
        assertEquals(WithdrawalVerification.UNKNOWN,
                EconomyBridge.parseWithdrawalVerification(WithdrawalVerification.UNKNOWN));
    }

    @Test
    void substringsOtherObjectsAndUnknownValuesAreAlwaysUnknown() {
        List<Object> unsafe = Arrays.asList(
                "uncharged", "recharged", "CHARGED_BACK", "not charged", "charged extra",
                "precharged", "discharged", "paid", "success", "ok", "true", "false",
                "unpaid", "not_found", "failed", "none", "", " ", " CHARGED ",
                "NOT_CHARGED ", "charged\n", "unknown status",
                null, 1, 0L, 1.0d, 'C', new Object(), (Object) new Object[]{"CHARGED"},
                new EnumLike("CHARGED"));
        for (Object raw : unsafe) {
            assertEquals(WithdrawalVerification.UNKNOWN,
                    EconomyBridge.parseWithdrawalVerification(raw),
                    "必须严格判为 UNKNOWN：" + String.valueOf(raw));
        }
        assertFalse(WithdrawalVerification.UNKNOWN == WithdrawalVerification.CHARGED);
        assertTrue(WithdrawalVerification.CHARGED.ordinal() >= 0);
    }

    /** 模拟任意对象的 toString() 含 CHARGED，不能被 String.valueOf 猜测。 */
    private static final class EnumLike {
        private final String text;

        private EnumLike(String text) {
            this.text = text;
        }

        @Override
        public String toString() {
            return "Transaction{status=" + text + "}";
        }
    }
}
