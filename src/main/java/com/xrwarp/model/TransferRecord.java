package com.xrwarp.model;

import java.util.UUID;

/** 跨服传送审计记录；只用于后台留痕和管理排查，不参与传送决策。 */
public record TransferRecord(String requestId, UUID playerUuid, String playerName,
                             String sourceServer, String targetServer,
                             State state, String detail, long createdAt, long updatedAt) {

    public enum State {
        REQUESTED,
        SENT,
        SUCCESS,
        FAILED,
        TIMEOUT
    }
}
