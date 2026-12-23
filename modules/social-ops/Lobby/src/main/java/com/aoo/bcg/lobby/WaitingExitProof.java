package com.aoo.bcg.lobby;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.*;
import java.time.LocalDateTime;
import java.util.*;

/** A rejected explicit exit is never itself proof of release. */
final class WaitingExitProof {
    private WaitingExitProof() {}

    static String advance(Connection tx,ObjectMapper json,Map<String,Object> original,Map<String,Object> current,
                          long actor,int seat,LocalDateTime admitted) throws Exception {
        for (var e:current.entrySet()) {
            if (!"stateVersion".equals(e.getKey())
                    && !e.getValue().equals(String.valueOf(original.get(e.getKey())))) return null;
        }
        long from=Long.parseLong((String)original.get("stateVersion"));
        long to=Long.parseLong((String)current.get("stateVersion"));
        if (to<=from || to-from>3) return null;
        long room=Long.parseLong((String)current.get("roomId"));
        var proven=new HashSet<Long>();
        try (var q=tx.prepareStatement("""
                SELECT a.response_json,a.idempotency_key,m.account_id,m.seat_no,s.state_payload
                  FROM aoo_hall_room_member m
                  JOIN aoo_hall_idempotency a ON a.account_id=m.account_id AND a.operation='LEAVE'
                   AND a.created_at>=m.left_at
                   AND JSON_UNQUOTE(JSON_EXTRACT(a.response_json,'$.roomId'))=CAST(m.room_id AS CHAR)
                  JOIN aoo_room_snapshot s ON s.room_id=m.room_id AND s.state_version=?
                   AND s.fencing_token=? AND s.last_event_sequence=s.state_version
                 WHERE m.room_id=? AND m.account_id<>? AND m.status='LEFT' AND m.left_at>?
                   AND m.joined_at<=m.left_at AND m.seat_no<>?
                """)) {
            q.setLong(1,to);
            q.setLong(2,Long.parseLong((String)current.get("fencingToken")));
            q.setLong(3,room);
            q.setLong(4,actor);
            q.setObject(5,admitted);
            q.setInt(6,seat);
            try (var rows=q.executeQuery()) {
                while (rows.next()) {
                    var state=json.readTree(rows.getString(5));
                    var players=state.path("players");
                    int departed=rows.getInt(4);
                    if (state.path("roundNo").asInt(-1)!=0 || state.path("stateVersion").asLong(-1)!=to
                            || players.path(Integer.toString(seat)).asLong(-1)!=actor
                            || players.has(Integer.toString(departed))) continue;
                    var receipt=json.readTree(rows.getString(1));
                    var proof=receipt.path("_authorityDeparture");
                    if (!"LEFT".equals(receipt.path("status").asText())
                            || receipt.path("accountId").asLong(-1)!=rows.getLong(3)
                            || !rows.getString(2).equals(proof.path("request").asText())
                            || proof.path("seat").asInt(-1)!=departed
                            || !current.get("roomInstanceId").equals(proof.path("instance").asText())
                            || !current.get("lifecycleEpoch").equals(proof.path("epoch").asText())
                            || !current.get("fencingToken").equals(proof.path("fence").asText())) continue;
                    long version=proof.path("version").asLong(-1);
                    if (version>=from && version<to) proven.add(version);
                }
            }
        }
        return proven.size()==to-from ? Long.toString(to) : null;
    }
}
