package com.aoo.bcg.bootstrap;

import com.aoo.bcg.gamespi.RoomRuntimeIdentity;
import java.sql.*;
import java.util.Map;

/** Only a confirmed pre-deal release can retire an empty waiting room. Never a timeout. */
final class VacatedWaitingRoom {
    private VacatedWaitingRoom() {}

    static String request(long room, long version) {
        return "waiting-vacated-"+room+"-"+version;
    }

    static boolean empty(Map<String,Object> state) {
        if (!(state.get("players") instanceof Map<?,?> players) || !players.isEmpty()
                || !"0".equals(String.valueOf(state.get("roundNo")))
                || !Boolean.FALSE.equals(state.get("roundScored"))
                || Boolean.TRUE.equals(state.get("dissolved"))) return false;
        if (!state.containsKey("mahjongAuthority")) return "WAITING".equals(state.get("state"));
        return state.get("mahjongAuthority") instanceof Map<?,?> core
                && "WAITING".equals(core.get("state")) && players.equals(core.get("players"))
                && Boolean.FALSE.equals(core.get("referenceTerminal"))
                && !core.containsKey("referenceVote")
                && "LOBBY".equals(state.get("phase")) && "WAITING".equals(state.get("roomState"))
                && "0".equals(String.valueOf(state.get("completedRounds")))
                && Boolean.FALSE.equals(state.get("roomFinished"));
    }

    static boolean unreserved(Connection c, long room) throws SQLException {
        try(var q=c.prepareStatement("""
                SELECT status,left_at FROM aoo_hall_room_member WHERE room_id=? FOR UPDATE
                """)) {
            q.setLong(1,room);
            try(var r=q.executeQuery()) {
                if(!r.next())return false;
                do {
                    if(!"LEFT".equals(r.getString(1)) || r.getTimestamp(2)==null)return false;
                } while(r.next());
            }
        }
        for(String sql:new String[]{
                "SELECT 1 FROM aoo_spectator_admission WHERE room_id=? AND left_at IS NULL AND status IN ('PENDING','AUTHORIZED','ACTIVE','APPROVED','JOINED') FOR UPDATE",
                """
                SELECT 1 FROM aoo_hall_chengdu_rematch_intent i
                JOIN aoo_hall_chengdu_rematch_reservation r ON r.source_room_id=i.source_room_id
                WHERE i.target_room_id=? AND (r.status='JOINING' OR (r.status='RESERVED'
                  AND (i.expires_at IS NULL OR i.expires_at>CURRENT_TIMESTAMP(3)))) FOR UPDATE
                """}) {
            try(var q=c.prepareStatement(sql)) {
                q.setLong(1,room);
                try(var r=q.executeQuery()){if(r.next())return false;}
            }
        }
        return true;
    }

    static String closedClubRequest(long room,long version){return "club-waiting-closed-"+room+"-"+version;}

    static void claimClosedClub(Connection c,String node,long room,RoomRuntimeIdentity id)throws SQLException{
        try(var q=c.prepareStatement("""
                UPDATE aoo_room_authority_route SET lifecycle_state='REMOVING',last_request_id=?,trace_id=?,
                    updated_at=CURRENT_TIMESTAMP(3)
                WHERE room_id=? AND node_id=? AND lifecycle_state='ACTIVE' AND fencing_token=?
                    AND first_round_started_at IS NULL AND lease_expires_at>CURRENT_TIMESTAMP(3)
                """)){
            var key=closedClubRequest(room,id.stateVersion());
            q.setString(1,key);q.setString(2,key);q.setLong(3,room);q.setString(4,node);q.setLong(5,id.fencingToken());
            if(q.executeUpdate()!=1)throw new SQLException("CLUB_WAITING_CLOSE_CONFLICT");
        }
    }

    /** Called in the same transaction as the validated membership release and snapshot CAS. */
    static void claim(Connection c, String node, long room, RoomRuntimeIdentity id, boolean recovering) throws SQLException {

        try(var q=c.prepareStatement("""
                UPDATE aoo_room_authority_route a
                JOIN aoo_room_runtime_identity_authority i ON i.room_id=a.room_id
                JOIN aoo_room_snapshot s ON s.room_id=a.room_id AND s.game_id=a.game_id
                    AND s.play_version=a.play_version AND s.fencing_token=i.fencing_token
                    AND s.state_version=i.state_version AND s.last_event_sequence=s.state_version
                JOIN aoo_hall_room h ON h.room_id=a.room_id AND h.game_id=a.game_id
                    AND h.play_version=a.play_version AND h.release_id=s.release_id
                SET a.lifecycle_state='REMOVING',a.last_request_id=?,a.trace_id=?,a.updated_at=CURRENT_TIMESTAMP(3)
                WHERE a.node_id=? AND a.room_id=? AND a.lifecycle_state=?
                  AND a.first_round_started_at IS NULL AND a.lease_expires_at>CURRENT_TIMESTAMP(3)
                  AND a.fencing_token=i.fencing_token AND i.lifecycle_state='ACTIVE'
                  AND i.room_instance_id=? AND i.lifecycle_epoch=? AND i.fencing_token=? AND i.state_version=?
                  AND (h.state='OPEN' OR (h.scope_type='CLUB' AND h.state='DISSOLVED'))
                  AND JSON_TYPE(JSON_EXTRACT(s.state_payload,'$.players'))='OBJECT'
                  AND JSON_LENGTH(s.state_payload,'$.players')=0 AND JSON_EXTRACT(s.state_payload,'$.roundNo')=0
                """)) {
            String key=request(room,id.stateVersion());
            q.setString(1,key);q.setString(2,key);q.setString(3,node);q.setLong(4,room);
            q.setString(5,recovering?"RECOVERING":"ACTIVE");
            q.setString(6,id.roomInstanceId());q.setLong(7,id.lifecycleEpoch());
            q.setLong(8,id.fencingToken());q.setLong(9,id.stateVersion());
            if(q.executeUpdate()!=1)throw new SQLException("WAITING_VACANCY_CONFLICT");
        }
    }
}
