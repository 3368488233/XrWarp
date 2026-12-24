package com.xrwarp.module;

/** 收费 RTP WAL 的单一状态迁移规则与重复退款防护判定。 */
final class PaidRtpJournalStateMachine {

    private PaidRtpJournalStateMachine() {
    }

    /** 正常运行期间的允许迁移；终态不可回退，人工覆盖走 journal.overrideTerminal 审计通道。 */
    static boolean allowed(PaidRtpJournal.State from, PaidRtpJournal.State to) {
        return switch (from) {
            case BEGIN -> to == PaidRtpJournal.State.PAID
                    || to == PaidRtpJournal.State.FAILED
                    || to == PaidRtpJournal.State.REFUNDED;
            case PAID -> to == PaidRtpJournal.State.SUCCESS
                    || to == PaidRtpJournal.State.REFUNDED
                    || to == PaidRtpJournal.State.FAILED
                    || to == PaidRtpJournal.State.REFUNDING;
            case REFUNDING -> to == PaidRtpJournal.State.REFUNDED
                    || to == PaidRtpJournal.State.PAID;
            case SUCCESS, REFUNDED, FAILED -> false;
        };
    }

    /** 当前为 REFUNDED 或持久化曾进入过 REFUNDED 的记录，任何再次标记 REFUNDED 都必须拒绝。 */
    static boolean duplicateRefund(PaidRtpJournal.Operation current, PaidRtpJournal.State target) {
        return target == PaidRtpJournal.State.REFUNDED
                && (current.state() == PaidRtpJournal.State.REFUNDED || current.everRefunded());
    }
}
