package com.xrwarp.economy;

import com.xrwarp.economy.EconomyBridge.BooleanMeaning;
import com.xrwarp.economy.EconomyBridge.WithdrawalCheck;
import com.xrwarp.economy.EconomyBridge.WithdrawalVerification;
import com.xrwarp.testutil.BukkitBootstrap;
import com.xrwarp.testutil.Fakes;
import com.xrwarp.testutil.TestSupport;
import org.bukkit.OfflinePlayer;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
        assertEquals(WithdrawalVerification.UNKNOWN,
                EconomyBridge.parseWithdrawalVerification(Boolean.TRUE),
                "未声明 Boolean 语义时必须按 UNKNOWN 处理");
        assertEquals(WithdrawalVerification.UNKNOWN,
                EconomyBridge.parseWithdrawalVerification(Boolean.FALSE),
                "未声明 Boolean 语义时必须按 UNKNOWN 处理");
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

    @Test
    void undeclaredBooleanIsUnknownUntilChargedSemanticsDeclared() {
        assertEquals(WithdrawalVerification.UNKNOWN,
                EconomyBridge.parseWithdrawalVerification(Boolean.TRUE, BooleanMeaning.UNKNOWN));
        assertEquals(WithdrawalVerification.UNKNOWN,
                EconomyBridge.parseWithdrawalVerification(Boolean.FALSE, BooleanMeaning.UNKNOWN));
        assertEquals(WithdrawalVerification.CHARGED,
                EconomyBridge.parseWithdrawalVerification(Boolean.TRUE, BooleanMeaning.CHARGED));
        assertEquals(WithdrawalVerification.NOT_CHARGED,
                EconomyBridge.parseWithdrawalVerification(Boolean.FALSE, BooleanMeaning.CHARGED));
        // 字符串与枚举不受 Boolean 语义开关影响
        assertEquals(WithdrawalVerification.CHARGED,
                EconomyBridge.parseWithdrawalVerification("CHARGED", BooleanMeaning.UNKNOWN));
        assertEquals(WithdrawalVerification.NOT_CHARGED,
                EconomyBridge.parseWithdrawalVerification("NOT_CHARGED", BooleanMeaning.UNKNOWN));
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

    @Test
    void detailedVerificationRecordsProviderRawValueTimestampAndFailureEvidence() throws Exception {
        BukkitBootstrap.install();
        Plugin plugin = Fakes.plugin(Fakes.tempFolder(), TestSupport.defaultYaml());
        EconomyBridge bridge = new EconomyBridge(plugin);
        Field economyField = EconomyBridge.class.getDeclaredField("economy");
        economyField.setAccessible(true);
        economyField.set(bridge, new NamedQueryEconomy("CHARGED"));
        bridge.configureWithdrawalQuery(true, BooleanMeaning.CHARGED);
        OfflinePlayer player = (OfflinePlayer) Proxy.newProxyInstance(
                OfflinePlayer.class.getClassLoader(), new Class<?>[]{OfflinePlayer.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getUniqueId" -> UUID.fromString("00000000-0000-0000-0000-000000000051");
                    case "getName" -> "EvidencePlayer";
                    default -> Fakes.defaultValue(method.getReturnType());
                });
        WithdrawalCheck charged = bridge.verifyWithdrawalDetailed(player, "freeze:op-evidence");
        assertEquals(WithdrawalVerification.CHARGED, charged.verification());
        assertTrue(charged.rawValue().contains("CHARGED"));
        assertTrue(charged.provider().startsWith("NamedEconomy ("),
                "应尽力记录提供者可读名称与类名：" + charged.provider());
        assertTrue(charged.checkedAt() > 0L);
        assertEquals("NamedEconomy (" + NamedQueryEconomy.class.getName() + ")",
                charged.provider(), "提供者标识应包含 getName() 与完整类名");

        economyField.set(bridge, new NamedQueryEconomy(null) {
            @Override
            public Object queryWithdrawal(String token) {
                throw new IllegalStateException("query timeout");
            }
        });
        WithdrawalCheck failed = bridge.verifyWithdrawalDetailed(player, "freeze:op-timeout");
        assertEquals(WithdrawalVerification.UNKNOWN, failed.verification(),
                "提供者查询抛异常必须保留 UNKNOWN 未决");
        assertTrue(failed.rawValue().startsWith("exception:java.lang.IllegalStateException:"),
                "异常路径同样必须留存原始错误凭据：" + failed.rawValue());
        assertNotNull(failed.provider());
        assertTrue(failed.checkedAt() > 0L);
    }

    /** 具名经济提供者：用于覆盖可读名称、原始值与异常凭据留痕。 */
    private static class NamedQueryEconomy implements WithdrawalQuery {
        private final Object result;

        private NamedQueryEconomy(Object result) {
            this.result = result;
        }

        public String getName() {
            return "NamedEconomy";
        }

        @Override
        public Object queryWithdrawal(String token) {
            return result;
        }
    }
}
