package com.aoo.bcg.bootstrap;

import com.aoo.bcg.gamespi.AuthoritativeGameSession;
import com.aoo.bcg.gamespi.RoomOrchestrator;
import com.aoo.bcg.gamespi.StatePayload;
import com.aoo.bcg.gateway.GatewayRoomBroadcastHub;
import com.aoo.bcg.gateway.ProtocolValuePolicy;
import java.util.LinkedHashMap;
import java.util.Map;

/** Builds a reconnect response only after the caller has authenticated the room seat. */
final class ReconnectViewerSnapshot {
    private ReconnectViewerSnapshot() { }

    static StatePayload project(AuthoritativeGameSession session, long accountId,
                                RoomOrchestrator.RoomIdentity identity, boolean requirePublicView) {
        if (accountId <= 0) throw new SecurityException("ROOM_ORCHESTRATOR_RECONNECT_PERMISSION_DENIED");
        long version = identity.stateVersion();
        if (session.stateVersion() != version) throw versionConflict(null);
        Map<String, Object> view = session.viewFor(accountId);
        if (view == null || view.isEmpty()) {
            throw new IllegalStateException("ROOM_ORCHESTRATOR_RECONNECT_VIEW_REQUIRED");
        }
        Object publishedVersion = view.get("stateVersion");
        if (publishedVersion != null) {
            try {
                if (ProtocolValuePolicy.parseCanonicalLong(publishedVersion, "stateVersion", false) != version) {
                    throw versionConflict(null);
                }
            } catch (IllegalArgumentException invalid) {
                throw versionConflict(invalid);
            }
        }
        Map<String, Object> projected = new LinkedHashMap<>(
                GatewayRoomBroadcastHub.withCommonRoom(view, session, accountId, requirePublicView));
        if (session.stateVersion() != version) throw versionConflict(null);
        projected.put("stateVersion", version);
        return StatePayload.copyOf(projected);
    }

    private static IllegalStateException versionConflict(Throwable cause) {
        return new IllegalStateException("ROOM_ORCHESTRATOR_RECONNECT_SNAPSHOT_VERSION_CONFLICT", cause);
    }
}
