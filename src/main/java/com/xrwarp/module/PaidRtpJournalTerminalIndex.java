package com.xrwarp.module;

import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Map;

/** 收费 WAL 终态记录的有界索引：终态硬上限、保留窗口淘汰与压缩需求判定。 */
final class PaidRtpJournalTerminalIndex {

    private final LinkedHashSet<String> order = new LinkedHashSet<>();
    private final int maxTerminalRecords;
    private final long terminalRetentionMillis;
    private int terminalRecords;

    PaidRtpJournalTerminalIndex(int maxTerminalRecords, long terminalRetentionMillis) {
        this.maxTerminalRecords = Math.max(1, maxTerminalRecords);
        this.terminalRetentionMillis = Math.max(0L, terminalRetentionMillis);
    }

    void clear() {
        order.clear();
        terminalRecords = 0;
    }

    boolean remove(String operationId) {
        if (!order.remove(operationId)) return false;
        terminalRecords = Math.max(0, terminalRecords - 1);
        return true;
    }

    void add(String operationId) {
        if (order.add(operationId)) terminalRecords++;
    }

    int count() {
        return terminalRecords;
    }

    void prune(Map<String, PaidRtpJournal.Operation> records, long now) {
        long cutoff = now - terminalRetentionMillis;
        Iterator<String> iterator = order.iterator();
        while (iterator.hasNext()) {
            String id = iterator.next();
            PaidRtpJournal.Operation operation = records.get(id);
            if (operation == null) {
                iterator.remove();
                terminalRecords = Math.max(0, terminalRecords - 1);
                continue;
            }
            boolean stale = terminalRetentionMillis >= 0 && operation.updatedAt() < cutoff;
            if (terminalRecords <= maxTerminalRecords && !stale) break;
            iterator.remove();
            records.remove(id);
            terminalRecords = Math.max(0, terminalRecords - 1);
        }
    }

    boolean needsCompaction(Map<String, PaidRtpJournal.Operation> records, long now) {
        if (terminalRecords > maxTerminalRecords) return true;
        long cutoff = now - terminalRetentionMillis;
        for (String id : order) {
            PaidRtpJournal.Operation operation = records.get(id);
            if (operation != null && operation.state().terminal()
                    && operation.updatedAt() < cutoff) return true;
        }
        return false;
    }
}
