package com.xrwarp.module;

import java.util.UUID;

/**
 * 收费 RTP WAL 的 TSV 编解码：兼容 r17 的 11/12 列、r18 的 15 列（含核验留痕）
 * 与 r20 的 16 列（extra 曾进入 REFUNDED 持久标记；旧格式缺失时按未退款处理）。
 */
final class PaidRtpJournalCodec {

    static final int FIELDS = 16;
    static final int PREVIOUS_FIELDS = 15;
    static final int LEGACY_FIELDS = 12;
    static final int OLDEST_LEGACY_FIELDS = 11;
    static final String HEADER =
            "# XrWarp 收费 RTP 经济操作日志：operationId\tplayerUuid\tplayerName\tamount"
                    + "\tbalanceBefore\tworld\tx\ty\tz\tstate\tupdatedAt\tcredential"
                    + "\tverificationRaw\tverificationProvider\tverificationAt\teverRefunded";

    private PaidRtpJournalCodec() {
    }

    static String encode(PaidRtpJournal.Operation op) {
        PaidRtpJournal.VerificationEvidence evidence = op.verification() == null
                ? PaidRtpJournal.VerificationEvidence.EMPTY : op.verification();
        return String.join("\t",
                clean(op.operationId()),
                op.playerUuid().toString(),
                clean(op.playerName()),
                Double.toString(op.amount()),
                Double.toString(op.balanceBefore()),
                clean(op.world()),
                Double.toString(op.x()),
                Double.toString(op.y()),
                Double.toString(op.z()),
                op.state().name(),
                Long.toString(op.updatedAt()),
                clean(op.credential()),
                clean(evidence.rawValue()),
                clean(evidence.provider()),
                Long.toString(evidence.checkedAt()),
                Boolean.toString(op.everRefunded()));
    }

    static PaidRtpJournal.Operation parse(String line) {
        String[] parts = line.split("\t", -1);
        if (parts.length != FIELDS && parts.length != PREVIOUS_FIELDS
                && parts.length != LEGACY_FIELDS && parts.length != OLDEST_LEGACY_FIELDS) return null;
        try {
            String id = parts[0].trim();
            UUID uuid = UUID.fromString(parts[1].trim());
            String name = parts[2];
            double amount = Double.parseDouble(parts[3]);
            double balanceBefore = Double.parseDouble(parts[4]);
            String world = parts[5];
            double x = Double.parseDouble(parts[6]);
            double y = Double.parseDouble(parts[7]);
            double z = Double.parseDouble(parts[8]);
            PaidRtpJournal.State state = PaidRtpJournal.State.valueOf(parts[9].trim());
            long updatedAt = Long.parseLong(parts[10].trim());
            String credential = parts.length >= LEGACY_FIELDS ? clean(parts[11]) : "";
            PaidRtpJournal.VerificationEvidence evidence = PaidRtpJournal.VerificationEvidence.EMPTY;
            if (parts.length >= PREVIOUS_FIELDS) {
                long checkedAt = Long.parseLong(parts[14].trim());
                if (checkedAt < 0) return null;
                evidence = new PaidRtpJournal.VerificationEvidence(parts[12], parts[13], checkedAt);
            }
            boolean everRefunded = false;
            if (parts.length == FIELDS) {
                String marker = parts[15].trim();
                if ("true".equals(marker)) everRefunded = true;
                else if (!"false".equals(marker)) return null;
            }
            if (id.isBlank() || !Double.isFinite(amount) || amount <= 0
                    || !Double.isFinite(balanceBefore) || !Double.isFinite(x)
                    || !Double.isFinite(y) || !Double.isFinite(z) || updatedAt < 0) {
                return null;
            }
            return new PaidRtpJournal.Operation(id, uuid, name, amount, balanceBefore, world,
                    x, y, z, state, updatedAt, credential, evidence, everRefunded);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static String clean(String value) {
        if (value == null) return "";
        return value.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
    }
}
