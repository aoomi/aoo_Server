package com.aoo.bcg.gamespi;

import java.util.Map;

public record GameCommandRequest(String msgId, String requestId, long sequence, long roomId,
                                 int roundNo, String playVersion, String authenticatedUserId,
                                 int seatId, CommandPayload body) {
    public GameCommandRequest(String msgId, String requestId, long sequence, long roomId,
                              int roundNo, String playVersion, String authenticatedUserId,
                              int seatId, Map<String, Object> body) {
        this(msgId, requestId, sequence, roomId, roundNo, playVersion, authenticatedUserId,
                seatId, CommandPayload.copyOf(body));
    }
    public GameCommandRequest {
        if (msgId == null || msgId.isBlank() || requestId == null || requestId.isBlank()
                || sequence <= 0 || roomId <= 0 || roundNo < 0 || playVersion == null
                || playVersion.isBlank() || authenticatedUserId == null
                || authenticatedUserId.isBlank() || seatId < -1) {
            throw new IllegalArgumentException("invalid game command request");
        }
        body = body == null ? CommandPayload.empty() : body;
    }

    /**
     * Only the authored text, preset text and face expressions use this
     * message/action pair. Other room commands retain gameplay commit semantics.
     */
    public static boolean isEphemeralRoomChat(String msgId, Map<String, Object> body) {
        return "common.room.dispatch".equals(msgId) && "quick_text".equals(body.get("action"));
    }

    public boolean isEphemeralRoomChat() {
        return isEphemeralRoomChat(msgId, body.asMap());
    }

    public static long expectedResultStateVersion(String msgId, Map<String, Object> body, long previousVersion) {
        return isEphemeralRoomChat(msgId, body) ? previousVersion : Math.addExact(previousVersion, 1L);
    }

    public long expectedResultStateVersion(long previousVersion) {
        return expectedResultStateVersion(msgId, body.asMap(), previousVersion);
    }

    public PlayerSeatIdentity playerSeatIdentity() {
        return new PlayerSeatIdentity(authenticatedUserId, seatId);
    }
}
