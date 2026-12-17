package com.xrwarp.network;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.UUID;

/** XRW2 协议纯函数：HMAC 签名、常量时间校验、时间窗与标识符格式。 */
final class CrossServerCrypto {

    private CrossServerCrypto() {
    }

    static String nonce() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    static String sign(String payload, String secret) {
        byte[] key = keyBytes(secret);
        if (key == null || key.length < 32) return null;
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            byte[] digest = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >> 4) & 0xF, 16))
                        .append(Character.forDigit(b & 0xF, 16));
            }
            return hex.toString();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 不可用", e);
        }
    }

    static boolean verify(String payload, String received, String secret) {
        if (received == null || payload == null) return false;
        String expected = sign(payload, secret);
        return expected != null
                && MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                received.getBytes(StandardCharsets.UTF_8));
    }

    static byte[] keyBytes(String secret) {
        if (secret == null) return null;
        String trimmed = secret.trim();
        if (trimmed.isEmpty()) return null;
        return trimmed.getBytes(StandardCharsets.UTF_8);
    }

    static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8));
    }

    static long parseLong(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    /** 只接受当前时间附近的消息，避免伪造/过期消息长期占用状态；防止 long 溢出。 */
    static boolean freshTimestamp(long sentAt, long now) {
        return sentAt > 0L && sentAt <= now + 60_000L && now - sentAt <= 120_000L;
    }

    static boolean validId(String value) {
        return value != null && value.matches("[A-Za-z0-9_.-]{1,64}");
    }

    static boolean validChannel(String value) {
        return value != null && value.matches("[A-Za-z0-9_:.\\-]{1,64}");
    }

    static boolean validPlayerName(String value) {
        return value != null && value.matches("[A-Za-z0-9_]{1,16}");
    }

    static String heartbeatPayload(String server, long now) {
        return "PING|" + server + "|" + now + "|" + nonce();
    }

    static String requestPayload(String requestId, String source, String target,
                                 String player, long now) {
        return "REQ|" + requestId + "|" + source + "|" + target + "|" + player + "|" + now
                + "|" + nonce();
    }

    static String holderPayload(String requestId, String source, String holder, long now) {
        return "HLD|" + requestId + "|" + source + "|" + holder + "|" + now + "|" + nonce();
    }

    static String resultPayload(String requestId, String source, String target, String player,
                                boolean success, String responder, long now) {
        return "RES|" + requestId + "|" + source + "|" + target + "|" + player + "|"
                + (success ? "1" : "0") + "|" + responder + "|" + now + "|" + nonce();
    }
}
