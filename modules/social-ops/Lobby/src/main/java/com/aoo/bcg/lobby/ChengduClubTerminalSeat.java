package com.aoo.bcg.lobby;

import com.aoo.bcg.hall.http.HallError;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** An ended Club desk can retain actual occupants without keeping the old game or its tickets alive. */
final class ChengduClubTerminalSeat {
    static final Duration FINAL_VISIBILITY = Duration.ofSeconds(30);
    private static final Set<String> DISSOLVE = Set.of("VOTE_APPROVED","VOTE_TIMEOUT_APPROVED");
    private record Seat(long account,int index) {}

    private ChengduClubTerminalSeat() {}

    static void retain(Connection c,long room,ObjectMapper json) throws Exception {
        // Close is called by the owning Gateway after durable terminal state and under the Hall room lock.
        List<Seat> occupied = new ArrayList<>();
        try(var q=c.prepareStatement("""
                SELECT s.state_payload,m.account_id,m.seat_no
                FROM aoo_room_snapshot s
                JOIN aoo_room_runtime_identity_authority i ON i.room_id=s.room_id
                    AND i.fencing_token=s.fencing_token AND i.state_version=s.state_version
                JOIN aoo_room_authority_route r ON r.room_id=s.room_id AND r.fencing_token=s.fencing_token
                    AND r.lifecycle_state IN ('REMOVING','REMOVED')
                JOIN aoo_hall_room_member m ON m.room_id=s.room_id AND m.status='JOINED'
                WHERE s.room_id=? AND s.game_id=1000
                """)){
            q.setLong(1,room);
            try(var rows=q.executeQuery()){
                if(!rows.next())return;
                var snapshot=json.readValue(rows.getString(1),new TypeReference<Map<String,Object>>(){});
                if(!(snapshot.get("mahjongAuthority") instanceof Map<?,?> authority)
                        || !Boolean.TRUE.equals(authority.get("referenceTerminal"))
                        || !(authority.get("referenceTerminalReason") instanceof String reason) || !DISSOLVE.contains(reason)
                        || !(snapshot.get("players") instanceof Map<?,?> players)
                        || !players.equals(authority.get("players")))return;
                do {
                    int seat=rows.getInt(3);
                    long account=rows.getLong(2);
                    if(account>0 && seat>=0 && seat<4
                            && Long.toString(account).equals(String.valueOf(players.get(Integer.toString(seat)))))
                        occupied.add(new Seat(account,seat));
                } while(rows.next());
            }
        }
        if(occupied.isEmpty())return;
        try(var insert=c.prepareStatement("""
                INSERT INTO aoo_hall_club_terminal_seat(source_room_id,account_id,display_room_id,seat_no)
                VALUES(?,?,?,?) ON DUPLICATE KEY UPDATE source_room_id=source_room_id
                """)){
            for(var seat:occupied){
                insert.setLong(1,room);insert.setLong(2,seat.account());insert.setLong(3,room);insert.setInt(4,seat.index());insert.addBatch();
            }
            insert.executeBatch();
        }
    }

    static boolean holding(Connection c,long source,long account)throws SQLException {
        try(var q=c.prepareStatement("""
                SELECT 1 FROM aoo_hall_club_terminal_seat
                WHERE source_room_id=? AND account_id=? AND released_at IS NULL
                """)){
            q.setLong(1,source);q.setLong(2,account);
            try(var r=q.executeQuery()){return r.next();}
        }catch(SQLException ex){if(missingTable(ex))return false;throw ex;}
    }

    static boolean released(Connection c,long source,long account)throws SQLException {
        try(var q=c.prepareStatement("""
                SELECT 1 FROM aoo_hall_club_terminal_seat
                WHERE source_room_id=? AND account_id=? AND release_kind='EXIT'
                """)){
            q.setLong(1,source);q.setLong(2,account);
            try(var r=q.executeQuery()){return r.next();}
        }catch(SQLException ex){if(missingTable(ex))return false;throw ex;}
    }

    static boolean closedMember(Connection c,long source,long account)throws SQLException {
        try(var q=c.prepareStatement("""
                SELECT 1 FROM aoo_hall_room r JOIN aoo_hall_room_member m ON m.room_id=r.room_id
                WHERE r.room_id=? AND m.account_id=? AND r.state IN ('FINISHED','DISSOLVED')
                    AND m.status='LEFT'
                """)){
            q.setLong(1,source);q.setLong(2,account);
            try(var r=q.executeQuery()){return r.next();}
        }
    }

    static Set<Long> holders(Connection c,long displayRoom)throws SQLException {
        try(var q=c.prepareStatement("""
                SELECT DISTINCT account_id FROM aoo_hall_club_terminal_seat
                WHERE display_room_id=? AND released_at IS NULL
                """)){
            q.setLong(1,displayRoom);
            try(var r=q.executeQuery()){
                Set<Long> out=new HashSet<>();
                while(r.next())out.add(r.getLong(1));
                return out;
            }
        }catch(SQLException ex){if(missingTable(ex))return Set.of();throw ex;}
    }

    static boolean release(Connection c,long source,long account)throws SQLException {
        try(var q=c.prepareStatement("""
                UPDATE aoo_hall_club_terminal_seat SET released_at=CURRENT_TIMESTAMP(3),release_kind='EXIT'
                WHERE source_room_id=? AND account_id=? AND released_at IS NULL
                """)){
            q.setLong(1,source);q.setLong(2,account);return q.executeUpdate()>0;
        }catch(SQLException ex){if(missingTable(ex))return false;throw ex;}
    }

    /** Caller holds the source Hall room lock, exactly as the Continue path does. */
    static int expireUncontinued(Connection c,long source,Instant now)throws SQLException {
        try(var q=c.prepareStatement("""
                UPDATE aoo_hall_club_terminal_seat SET released_at=?,release_kind='EXIT'
                WHERE source_room_id=? AND display_room_id=source_room_id AND released_at IS NULL
                  AND EXISTS(SELECT 1 FROM aoo_hall_room r WHERE r.room_id=source_room_id
                      AND r.state='DISSOLVED' AND r.updated_at<=?)
                  AND NOT EXISTS(SELECT 1 FROM aoo_hall_chengdu_rematch_intent i
                      WHERE i.source_room_id=aoo_hall_club_terminal_seat.source_room_id
                      AND i.expires_at IS NULL)
                """)){
            q.setTimestamp(1,Timestamp.from(now));q.setLong(2,source);
            q.setTimestamp(3,Timestamp.from(now.minus(FINAL_VISIBILITY)));
            return q.executeUpdate();
        }
    }

    static void guardDifferentTable(Connection c,long target,long account,String key)throws SQLException {
        // Guard only actual old occupants. For the accepted successor, either join the same
        // table or use the specifically claimed creator operation while it is being created.
        try(var q=c.prepareStatement("""
                SELECT 1 FROM aoo_hall_club_terminal_seat h
                WHERE h.account_id=? AND h.released_at IS NULL AND h.display_room_id<>?
                  AND NOT EXISTS(SELECT 1 FROM aoo_hall_chengdu_rematch_intent i
                    JOIN aoo_room_idempotent_allocation claim ON claim.request_id=i.operation_key
                        AND claim.account_id=i.creator_account_id
                    WHERE i.source_room_id=h.display_room_id AND claim.room_id=?
                      AND i.creator_account_id=? AND i.operation_key=?
                      AND (i.target_room_id IS NULL OR i.target_room_id=claim.room_id))
                FOR UPDATE
                """)){
            q.setLong(1,account);q.setLong(2,target);q.setLong(3,target);q.setLong(4,account);q.setString(5,key);
            try(var r=q.executeQuery()){
                if(r.next())throw HallError.conflict("HALL_ALREADY_IN_ANOTHER_ROOM","你仍在原桌占座，请先离开原桌");
            }
        }catch(SQLException ex){if(!missingTable(ex))throw ex;}
    }

    static void confirmOrdinaryReturn(Connection c,long target,long account)throws SQLException {
        // Only a real admission can advance a session-bound reservation. Keep unrelated reservations separate.
        try(var q=c.prepareStatement("""
                UPDATE aoo_hall_chengdu_rematch_reservation SET status='JOINED'
                WHERE account_id=? AND status='RESERVED' AND source_room_id IN(
                    SELECT source_room_id FROM aoo_hall_chengdu_rematch_intent WHERE target_room_id=?)
                  AND source_room_id IN(SELECT source_room_id FROM aoo_hall_club_terminal_seat
                    WHERE display_room_id=? AND account_id=? AND released_at IS NULL)
                """)){
            q.setLong(1,account);q.setLong(2,target);q.setLong(3,target);q.setLong(4,account);q.executeUpdate();
        }catch(SQLException ex){if(!missingTable(ex))throw ex;}
    }

    static void joined(Connection c,long target,long account)throws SQLException {
        try(var q=c.prepareStatement("""
                UPDATE aoo_hall_club_terminal_seat SET released_at=CURRENT_TIMESTAMP(3),release_kind='TRANSFER'
                WHERE display_room_id=? AND account_id=? AND released_at IS NULL AND source_room_id<>?
                """)){
            q.setLong(1,target);q.setLong(2,account);q.setLong(3,target);q.executeUpdate();
        }catch(SQLException ex){if(!missingTable(ex))throw ex;}
    }

    static void transferByIntent(Connection c,String operation,long target)throws SQLException {
        try(var q=c.prepareStatement("""
                SELECT source_room_id,creator_account_id FROM aoo_hall_chengdu_rematch_intent
                WHERE operation_key=? AND target_room_id=? AND expires_at IS NOT NULL
                """)){
            q.setString(1,operation);q.setLong(2,target);
            try(var r=q.executeQuery()){
                if(!r.next())return;
                long source=r.getLong(1),owner=r.getLong(2);
                try(var move=c.prepareStatement("""
                        UPDATE aoo_hall_club_terminal_seat SET display_room_id=?
                        WHERE display_room_id=? AND released_at IS NULL
                        """)){
                    move.setLong(1,target);move.setLong(2,source);move.executeUpdate();
                }
                joined(c,target,owner); // The confirmed create transaction already proved owner at seat zero.
            }
        }catch(SQLException ex){if(!missingTable(ex))throw ex;}
    }

    private static boolean missingTable(SQLException e){
        return "42S02".equals(e.getSQLState())||e.getErrorCode()==42102;
    }
}
