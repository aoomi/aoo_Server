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
        if (!state.containsKey("state") && !state.containsKey("mahjongAuthority"))
            return initialUnseated(state);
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

    // Hall close remains the only business/fee operation. Seal the already-claimed
    // vacancy and identity in one transaction before evicting the in-memory room.
    static void seal(javax.sql.DataSource db,com.aoo.bcg.config.RoomRuntimeIdentityStore store,
                     String node,long room,RoomRuntimeIdentity id,String key) {
        if(!request(room,id.stateVersion()).equals(key) && !closedClubRequest(room,id.stateVersion()).equals(key))
            throw new IllegalArgumentException("WAITING_CLAIM_REQUIRED");
        try(var c=db.getConnection()){
            c.setAutoCommit(false);
            try{
                boolean done;
                try(var q=c.prepareStatement("""
                    SELECT a.lifecycle_state,i.lifecycle_state,a.node_id,a.last_request_id,i.room_instance_id
                    FROM aoo_room_authority_route a
                    JOIN aoo_hall_room h ON h.room_id=a.room_id AND h.game_id=a.game_id AND h.play_version=a.play_version
                    JOIN aoo_room_snapshot s ON s.room_id=a.room_id AND s.game_id=a.game_id AND s.play_version=a.play_version
                        AND s.fencing_token=a.fencing_token AND s.release_id=h.release_id AND s.last_event_sequence=s.state_version
                    JOIN aoo_room_runtime_identity_authority i ON i.room_id=a.room_id
                        AND i.fencing_token=a.fencing_token AND i.state_version=s.state_version
                    WHERE a.room_id=? AND a.fencing_token=? AND i.lifecycle_epoch=? AND i.state_version=?
                        AND a.first_round_started_at IS NULL AND h.state='DISSOLVED'
                    FOR UPDATE
                    """)){
                    q.setLong(1,room);q.setLong(2,id.fencingToken());q.setLong(3,id.lifecycleEpoch());q.setLong(4,id.stateVersion());
                    try(var r=q.executeQuery()){
                        if(!r.next() || !node.equals(r.getString(3)) || !key.equals(r.getString(4))
                                || !id.roomInstanceId().equals(r.getString(5)))throw new SecurityException("WAITING_AUTHORITY_MISMATCH");
                        done="REMOVED".equals(r.getString(1));
                        if(!(done?"DESTROYED":"ACTIVE").equals(r.getString(2)) ||
                                (!done && !"REMOVING".equals(r.getString(1))) || r.next())
                            throw new SecurityException("WAITING_PHASE_MISMATCH");
                    }
                }
                if(!unreserved(c,room))throw new SecurityException("WAITING_MEMBERS_REMAIN");
                try(var q=c.prepareStatement("SELECT 1 FROM aoo_hall_game_ticket WHERE room_id=? FOR UPDATE")){
                    q.setLong(1,room);
                    try(var r=q.executeQuery()){if(r.next())throw new SecurityException("WAITING_TICKETS_REMAIN");}
                }
                if(!done){
                    store.destroy(c,room,id,new com.aoo.bcg.config.RoomRuntimeIdentityStore.AuditContext(key,"VacatedWaitingRoom.seal"));
                    try(var q=c.prepareStatement("""
                            UPDATE aoo_room_authority_route SET lifecycle_state='REMOVED',
                                lease_expires_at=CURRENT_TIMESTAMP(3),updated_at=CURRENT_TIMESTAMP(3)
                            WHERE room_id=? AND node_id=? AND fencing_token=? AND last_request_id=?
                                AND first_round_started_at IS NULL AND lifecycle_state='REMOVING'
                            """)){
                        q.setLong(1,room);q.setString(2,node);q.setLong(3,id.fencingToken());q.setString(4,key);
                        if(q.executeUpdate()!=1)throw new SQLException("WAITING_ROUTE_CAS_CONFLICT");
                    }
                }
                c.commit();
            }catch(Exception failure){
                c.rollback();throw new IllegalStateException("WAITING_SEAL_FAILED",failure);
            }
        }catch(SQLException failure){throw new IllegalStateException("WAITING_SEAL_STORAGE_FAILED",failure);}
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
        claim(c,node,room,id,recovering,false);
    }

    static void claim(Connection c,String node,long room,RoomRuntimeIdentity id,boolean recovering,
                      boolean departedCreator) throws SQLException {
        claim(c,node,room,id,recovering,departedCreator,null);
    }

    // Every persisted logical player must be an original Hall member with a
    // committed leave for this instance, even when its seat number differs.
    static boolean departedRoster(Connection c,long room,RoomRuntimeIdentity id,
            com.fasterxml.jackson.databind.JsonNode state) throws SQLException {
        return departedRoster(c,room,id,state,java.util.Set.of());
    }

    static boolean departedRoster(Connection c,long room,RoomRuntimeIdentity id,
            com.fasterxml.jackson.databind.JsonNode state,java.util.Set<Long> viewers) throws SQLException {
        if (!FirstSettlementEvidence.waitingView(state) || !unreserved(c,room))return false;
        var pending=new java.util.HashSet<Long>();
        pending.addAll(viewers);
        // A persisted owner-view is distinct from a live socket. Require its
        // actual member leave as well as all transient viewers' departures.
        for (var entry:state.path("observers").properties())
            pending.add(Long.parseLong(entry.getKey()));
        pending.add(state.path("ownerId").longValue());
        for(var account:state.path("players"))pending.add(account.longValue());
        try(var q=c.prepareStatement("""
            SELECT m.account_id,EXISTS(
                SELECT 1 FROM aoo_hall_idempotency a
                WHERE a.account_id=m.account_id AND a.operation='LEAVE'
                  AND a.created_at>=m.left_at AND a.created_at>=i.created_at
                  AND JSON_UNQUOTE(a.response_json->'$.status')='LEFT'
                  AND JSON_UNQUOTE(a.response_json->'$.roomId')=CAST(m.room_id AS CHAR)
                  AND JSON_UNQUOTE(a.response_json->'$.accountId')=CAST(m.account_id AS CHAR)
                  AND NOT COALESCE(a.response_json->'$._alreadyLeft'=TRUE,FALSE))
            FROM aoo_hall_room_member m JOIN aoo_room_runtime_identity_authority i USING(room_id)
            WHERE m.room_id=? AND m.status='LEFT' AND m.left_at>=m.joined_at
              AND i.room_instance_id=? AND i.lifecycle_epoch=? AND i.fencing_token=? AND i.state_version=?
            FOR UPDATE
            """)){
            q.setLong(1,room);q.setString(2,id.roomInstanceId());q.setLong(3,id.lifecycleEpoch());
            q.setLong(4,id.fencingToken());q.setLong(5,id.stateVersion());
            try(var rows=q.executeQuery()){while(rows.next()){
                if(!rows.getBoolean(2))return false;
                pending.remove(rows.getLong(1));
            }}
        }
        return pending.isEmpty();
    }

    static void claim(Connection c,String node,long room,RoomRuntimeIdentity id,boolean recovering,
            boolean departedCreator,com.fasterxml.jackson.databind.JsonNode roster) throws SQLException {
        if(roster!=null && (departedCreator || recovering || !departedRoster(c,room,id,roster)))
            throw new SQLException("WAITING_ROSTER_CONFLICT");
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
                  AND ((JSON_EXTRACT(s.state_payload,'$.roundNo')=0
                  AND (JSON_LENGTH(s.state_payload,'$.players')=0
                    OR (?=1 AND h.scope_type='PERSONAL' AND s.state_version=0
                      AND JSON_LENGTH(s.state_payload,'$.players')=1
                      AND JSON_EXTRACT(s.state_payload,'$.players."0"')=h.owner_account_id)))
                    OR ((h.scope_type='PERSONAL' OR (h.scope_type='CLUB' AND JSON_LENGTH(s.state_payload,'$.players')=0))
                      AND s.state_payload=CAST(? AS JSON)))
                """)) {
            String key=request(room,id.stateVersion());
            q.setString(1,key);q.setString(2,key);q.setString(3,node);q.setLong(4,room);
            q.setString(5,recovering?"RECOVERING":"ACTIVE");
            q.setString(6,id.roomInstanceId());q.setLong(7,id.lifecycleEpoch());
            q.setLong(8,id.fencingToken());q.setLong(9,id.stateVersion());
            q.setInt(10,departedCreator ? 1 : 0);
            q.setString(11,roster==null ? null : roster.toString());
            if(q.executeUpdate()!=1)throw new SQLException("WAITING_VACANCY_CONFLICT");
        }
    }

    static boolean initialUnseated(Map<String,Object> state) {
        return "WAITING".equals(state.get("phase")) && Boolean.FALSE.equals(state.get("started"))
                && Boolean.FALSE.equals(state.get("roundScored"))
                && !state.containsKey("state") && !state.containsKey("mahjongAuthority")
                && !Boolean.TRUE.equals(state.get("dissolved"))
                && state.get("players") instanceof Map<?,?> players && players.isEmpty()
                && state.get("handPlayers") instanceof Map<?,?> hand && hand.isEmpty()
                && state.get("roundSeats") instanceof java.util.List<?> seats && seats.isEmpty()
                && state.get("lastDelta") instanceof Map<?,?> delta && delta.isEmpty()
                && state.get("carryBilling") instanceof Map<?,?> carry
                && carry.get("attempts") instanceof java.util.List<?> attempts
                && state.get("stateVersion") instanceof Number v && v.longValue()>=0
                && (v.longValue()==0 ? attempts.isEmpty() :
                    carry.get("effects") instanceof java.util.List<?> effects && effects.isEmpty()
                    && carry.get("pendingBySeat") instanceof Map<?,?> pending && pending.isEmpty()
                    && carry.get("appliedBySeat") instanceof Map<?,?> applied && applied.isEmpty()
                    && carry.get("throughOrdinal") instanceof Number ordinal
                    && ordinal.equals(carry.get("ackThroughOrdinal"))
                    && attempts.stream().allMatch(a -> a instanceof Map<?,?> row
                        && Boolean.FALSE.equals(row.get("used")) && Boolean.TRUE.equals(row.get("terminated"))))
                && java.util.List.of("round","roundNo","roomStartedAtEpochMillis").stream()
                    .allMatch(k -> Integer.valueOf(0).equals(state.get(k)) || Long.valueOf(0).equals(state.get(k)));
    }
}
