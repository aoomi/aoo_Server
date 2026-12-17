package com.aoo.bcg.bootstrap;

import com.aoo.bcg.mahjong.MahjongCatalogRuntimeRegistry;
import javax.sql.DataSource;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Closes only the durable, scored final round. A small settlement is never a deadline. */
final class FinalSettlementExpiry {
    static final String REASON = "FINAL_SETTLEMENT_EXPIRED";
    private static final String PREFIX = "room-final-settlement-expiration-";
    private static final Duration SUMMARY_WINDOW = Duration.ofSeconds(30);

    record Candidate(long roomId,long fence,long stateVersion,Instant capturedAt) {
        String requestId(){return PREFIX+roomId+'-'+stateVersion;}
    }
    private FinalSettlementExpiry() {}

    static List<Candidate> due(DataSource dataSource,String node,Instant now)throws SQLException{
        var pilot = com.aoo.bcg.club.TerminalFeeAuthorizedRollout.acceptingNewTerminalFees()
                ? com.aoo.bcg.club.TerminalFeeAuthorizedRollout.approved() : null;
        String personal = """
                  (h.scope_type='PERSONAL' AND h.club_id IS NULL
                   AND h.game_id=a.game_id AND h.play_version=a.play_version
                   AND EXISTS (SELECT 1 FROM aoo_room_rule_lock l
                       WHERE l.room_id=h.room_id AND l.game_id=h.game_id AND l.play_version=h.play_version
                         AND l.region_code=h.classification_region_code AND l.index_generation=h.index_generation
                         AND l.release_id=h.release_id)
                   AND JSON_EXTRACT(s.state_payload,'$.gameId')=h.game_id
                   AND JSON_EXTRACT(s.state_payload,'$.roomId')=h.room_id
                   AND JSON_UNQUOTE(JSON_EXTRACT(s.state_payload,'$.mahjongAuthority.playVersion'))=h.play_version
                   AND JSON_UNQUOTE(JSON_EXTRACT(s.state_payload,'$.phase'))='SETTLED'
                   AND JSON_EXTRACT(s.state_payload,'$.roomFinished')=true
                   AND JSON_UNQUOTE(JSON_EXTRACT(s.state_payload,'$.roomState'))='FINISHED'
                   AND JSON_EXTRACT(s.state_payload,'$.totalRounds')>0
                   AND JSON_EXTRACT(s.state_payload,'$.completedRounds')=JSON_EXTRACT(s.state_payload,'$.totalRounds')
                   AND JSON_EXTRACT(s.state_payload,'$.roundNo')=JSON_EXTRACT(s.state_payload,'$.totalRounds'))
                """;
        String existing = """
                  (JSON_EXTRACT(s.state_payload,'$.mahjongAuthority') IS NULL AND JSON_EXTRACT(s.state_payload,'$.state.finished')=true
                  AND CAST(JSON_UNQUOTE(JSON_EXTRACT(s.state_payload,'$.roundLimit')) AS UNSIGNED)>0
                  AND CAST(JSON_UNQUOTE(JSON_EXTRACT(s.state_payload,'$.roundNo')) AS UNSIGNED)>=
                      CAST(JSON_UNQUOTE(JSON_EXTRACT(s.state_payload,'$.roundLimit')) AS UNSIGNED))
                """;
        // A malformed pilot snapshot must not fall through to legacy closure.
        if (pilot != null) existing += " AND NOT (h.scope_type='CLUB' AND h.club_id=? AND h.game_id=1000 AND h.play_version='mahjong1000-v1.0.0')";
        String sealed = pilot == null ? "" : """
                  OR (h.scope_type='CLUB' AND h.club_id=? AND h.game_id=1000 AND h.play_version='mahjong1000-v1.0.0'
                  AND h.created_at>=? AND JSON_EXTRACT(s.state_payload,'$.roomFinished')=true
                  AND JSON_UNQUOTE(JSON_EXTRACT(s.state_payload,'$.roomState'))='FINISHED'
                  AND JSON_EXTRACT(s.state_payload,'$.totalRounds')>0
                  AND JSON_EXTRACT(s.state_payload,'$.completedRounds')=JSON_EXTRACT(s.state_payload,'$.totalRounds')
                  AND EXISTS (SELECT 1 FROM aoo_hall_room_entry_policy p
                     WHERE p.room_id=h.room_id AND p.club_id=h.club_id AND p.union_id=?
                       AND p.terminal_fee_due_at IS NULL
                       AND JSON_UNQUOTE(JSON_EXTRACT(p.terminal_fee_proof,'$.approvedDomain'))=?
                       AND JSON_UNQUOTE(JSON_EXTRACT(p.terminal_fee_proof,'$.instance'))=i.room_instance_id
                       AND JSON_EXTRACT(p.terminal_fee_proof,'$.epoch')=i.lifecycle_epoch
                       AND JSON_UNQUOTE(JSON_EXTRACT(p.terminal_fee_proof,'$.kind'))='FINISHED'
                       AND JSON_EXTRACT(p.terminal_fee_proof,'$.version')=s.state_version
                       AND JSON_EXTRACT(p.terminal_fee_proof,'$.rounds')=JSON_EXTRACT(s.state_payload,'$.completedRounds')))
                """;
        try(var c=dataSource.getConnection();var q=c.prepareStatement("""
                SELECT a.room_id,a.fencing_token,s.state_version,s.captured_at
                FROM aoo_room_authority_route a
                JOIN aoo_hall_room h ON h.room_id=a.room_id AND h.state IN ('OPEN','PLAYING')
                JOIN aoo_room_snapshot s ON s.room_id=a.room_id AND s.fencing_token=a.fencing_token
                JOIN aoo_room_runtime_identity_authority i ON i.room_id=a.room_id
                    AND i.fencing_token=s.fencing_token AND i.state_version=s.state_version
                    AND i.lifecycle_state='ACTIVE'
                WHERE a.node_id=? AND a.lifecycle_state='ACTIVE' AND s.captured_at<=?
                  AND NOT COALESCE(JSON_EXTRACT(s.state_payload,'$.dissolved')=true,false)
                  AND NOT COALESCE(JSON_EXTRACT(s.state_payload,'$.mahjongAuthority.referenceTerminal')=true,false)
                  AND JSON_EXTRACT(s.state_payload,'$.roundScored')=true
                  AND (%s)
                ORDER BY s.captured_at,a.room_id LIMIT 64
                """.formatted(personal + " OR (" + existing + ")" + sealed))){
            if (pilot != null) {
                pilot.verify(c);
                q.setLong(3,pilot.club());
                q.setLong(4,pilot.club());
                q.setTimestamp(5,Timestamp.from(pilot.cutoff()));
                q.setLong(6,pilot.union());
                q.setString(7,pilot.fingerprint());
            }
            q.setString(1,node);q.setTimestamp(2,Timestamp.from(now.minus(SUMMARY_WINDOW)));
            var out=new ArrayList<Candidate>();
            try(var r=q.executeQuery()){
                while(r.next())out.add(new Candidate(r.getLong(1),r.getLong(2),r.getLong(3),r.getTimestamp(4).toInstant()));
            }
            return out;
        }
    }

    static boolean claim(DataSource source,String node,Candidate c,String requestId)throws SQLException{
        // An accepted rematch/action changes the saved snapshot version or route generation.
        // The stale timeout cannot close its successor, even if a play reuses the room number.
        try(var conn=source.getConnection();var q=conn.prepareStatement("""
                UPDATE aoo_room_authority_route SET lifecycle_state='REMOVING',last_request_id=?,
                    trace_id=?,updated_at=CURRENT_TIMESTAMP(3)
                WHERE room_id=? AND node_id=? AND fencing_token=? AND lifecycle_state='ACTIVE'
                  AND EXISTS(SELECT 1 FROM aoo_room_snapshot s WHERE s.room_id=aoo_room_authority_route.room_id
                    AND s.fencing_token=? AND s.state_version=? AND s.captured_at=?)
                  AND EXISTS(SELECT 1 FROM aoo_room_runtime_identity_authority i
                    WHERE i.room_id=aoo_room_authority_route.room_id AND i.fencing_token=?
                    AND i.state_version=? AND i.lifecycle_state='ACTIVE')
                """)){
            q.setString(1,requestId);q.setString(2,requestId);q.setLong(3,c.roomId());
            q.setString(4,node);q.setLong(5,c.fence());q.setLong(6,c.fence());
            q.setLong(7,c.stateVersion());q.setTimestamp(8,Timestamp.from(c.capturedAt()));
            q.setLong(9,c.fence());q.setLong(10,c.stateVersion());return q.executeUpdate()==1;
        }
    }

    static boolean scoredFinal(Map<String,Object> snapshot){
        if (Boolean.TRUE.equals(snapshot.get("dissolved"))
                || !Boolean.TRUE.equals(snapshot.get("roundScored"))
                || (snapshot.get("mahjongAuthority") instanceof Map<?,?> authority
                    && Boolean.TRUE.equals(authority.get("referenceTerminal")))) return false;
        if (snapshot.containsKey("mahjongAuthority")) {
            return snapshot.get("gameId") instanceof Number game
                    && game.longValue()==game.intValue()
                    && snapshot.get("gameCode") instanceof String code
                    && snapshot.get("mahjongAuthority") instanceof Map<?,?> mahjong
                    && mahjong.get("playVersion") instanceof String version
                    && MahjongCatalogRuntimeRegistry.supportsTableSettlement(game.intValue(),code,version)
                    && "SETTLED".equals(snapshot.get("phase"))
                    && Boolean.TRUE.equals(snapshot.get("roomFinished")) && "FINISHED".equals(snapshot.get("roomState"))
                    && snapshot.get("totalRounds") instanceof Number total && total.longValue()>0
                    && snapshot.get("roundNo") instanceof Number current && current.longValue()==total.longValue()
                    && snapshot.get("completedRounds") instanceof Number completed && completed.longValue()==total.longValue();
        }
        return snapshot.get("state") instanceof Map<?,?> round && Boolean.TRUE.equals(round.get("finished"))
                && snapshot.get("roundLimit") instanceof Number limit && limit.longValue()>0
                && snapshot.get("roundNo") instanceof Number roundNo && roundNo.longValue()>=limit.longValue();
    }

    static boolean matchingRecovery(String requestId,long room,Map<String,Object> snapshot){
        return requestId.startsWith(PREFIX) && scoredFinal(snapshot)
                && snapshot.get("stateVersion") instanceof Number version
                && requestId.equals(PREFIX+room+'-'+version.longValue());
    }
}
