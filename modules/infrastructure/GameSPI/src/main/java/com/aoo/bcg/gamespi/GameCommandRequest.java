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
     * Authenticated chat and magic gestures do not advance game state or enter
     * the game replay. Other commands retain their existing commit semantics.
     */
    public static boolean isEphemeralRoomChat(String msgId, Map<String, Object> body) {
        return RoomSocialDispatch.Action.fromDispatch(msgId, body) != null;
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
