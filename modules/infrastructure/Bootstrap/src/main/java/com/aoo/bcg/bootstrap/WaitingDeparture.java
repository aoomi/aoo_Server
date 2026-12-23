package com.aoo.bcg.bootstrap;

import com.aoo.bcg.gamespi.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.*;

/** A disconnect or a vacated Hall slot is not evidence of an intentional exit. */
final class WaitingDeparture {
    private WaitingDeparture() {}

    static boolean confirmed(Connection c, ObjectMapper json, GameRoomHandle room,
                             long owner, long account, int seat, RoomRuntimeIdentity acknowledged) throws Exception {
        var id = room.runtimeIdentity();
        if (!id.roomInstanceId().equals(acknowledged.roomInstanceId())
                || id.lifecycleEpoch() != acknowledged.lifecycleEpoch()
                || id.stateVersion() != acknowledged.stateVersion()
                || !(id.fencingToken() == acknowledged.fencingToken()
                    || id.fencingToken() == Math.addExact(acknowledged.fencingToken(), 1))) return false;
        try (var q = c.prepareStatement("""
                SELECT a.idempotency_key,a.operation,a.response_json,m.status,m.seat_no,
                       m.left_at IS NOT NULL AND m.joined_at<=m.left_at AND m.left_at<=a.created_at,
                       s.state_payload,h.scope_type
                FROM aoo_hall_room h
                JOIN aoo_room_authority_route r ON r.room_id=h.room_id AND r.game_id=h.game_id
                JOIN aoo_room_runtime_identity_authority i ON i.room_id=h.room_id
                JOIN aoo_room_snapshot s ON s.room_id=h.room_id AND s.game_id=h.game_id
                  AND s.release_id=h.release_id AND s.play_version=h.play_version
                JOIN aoo_hall_idempotency a ON a.account_id=?
                  AND a.created_at>=h.created_at AND a.created_at>=i.created_at
                  AND a.created_at>=s.captured_at AND a.operation IN ('JOIN','LEAVE')
                  AND (a.operation='JOIN' OR NOT COALESCE(JSON_EXTRACT(a.response_json,'$._alreadyLeft')=TRUE,FALSE))
                  AND JSON_UNQUOTE(JSON_EXTRACT(a.response_json,'$.roomId'))=CAST(h.room_id AS CHAR)
                  AND JSON_UNQUOTE(JSON_EXTRACT(a.response_json,'$.accountId'))=CAST(a.account_id AS CHAR)
                LEFT JOIN aoo_hall_room_member m ON m.room_id=h.room_id AND m.account_id=a.account_id
                WHERE h.room_id=? AND (h.state='OPEN' OR (h.scope_type='CLUB' AND h.state='DISSOLVED')) AND h.owner_account_id=?
                  AND r.lifecycle_state=? AND r.first_round_started_at IS NULL
                  AND r.lease_expires_at>CURRENT_TIMESTAMP(3) AND r.fencing_token=i.fencing_token
                  AND i.room_instance_id=? AND i.lifecycle_epoch=? AND i.fencing_token=?
                  AND i.lifecycle_state='ACTIVE' AND i.state_version=? AND s.fencing_token=i.fencing_token
                  AND s.state_version=i.state_version AND s.last_event_sequence=s.state_version
                ORDER BY a.created_at DESC, CASE WHEN a.operation='JOIN' THEN 0 ELSE 1 END
                LIMIT 1 FOR UPDATE
                """)) {
            q.setLong(1,account); q.setLong(2,room.roomId()); q.setLong(3,owner);
            q.setString(4,id.fencingToken()==acknowledged.fencingToken()?"ACTIVE":"RECOVERING");
            q.setString(5,id.roomInstanceId());
            q.setLong(6,id.lifecycleEpoch()); q.setLong(7,id.fencingToken()); q.setLong(8,id.stateVersion());
            try (var rs = q.executeQuery()) {
                if (!rs.next() || !"LEAVE".equals(rs.getString(2))) return false;
                var member = rs.getString(4);
                if (member != null && (!"LEFT".equals(member) || rs.getInt(5)!=seat || !rs.getBoolean(6))) return false;
                var persisted = json.readTree(rs.getString(7));
                if (persisted.path("players").path(Integer.toString(seat)).asLong(-1)!=account
                        || persisted.path("ownerId").asLong(-1)!=owner || persisted.path("roundNo").asInt(-1)!=0
                        || persisted.path("stateVersion").asLong(-1)!=id.stateVersion()) return false;
                var receipt = json.readTree(rs.getString(3));
                if (persisted.has("mahjongAuthority") && (member==null || ("CLUB".equals(rs.getString(8))
                        && room.gameId()==1000 && !com.fasterxml.jackson.databind.node.BooleanNode.TRUE.equals(receipt.path("_explicitWaitingExit"))))) return false;
                if (!"LEFT".equals(receipt.path("status").asText())) return false;
                var stamp=receipt.path("_authorityDeparture");
                return rs.getString(1).equals(stamp.path("request").asText())
                        && Integer.toString(seat).equals(stamp.path("seat").asText())
                        && acknowledged.roomInstanceId().equals(stamp.path("instance").asText())
                        && Long.toString(acknowledged.lifecycleEpoch()).equals(stamp.path("epoch").asText())
                        && Long.toString(acknowledged.fencingToken()).equals(stamp.path("fence").asText())
                        && Long.toString(acknowledged.stateVersion()).equals(stamp.path("version").asText());
            }
        }
    }
}
