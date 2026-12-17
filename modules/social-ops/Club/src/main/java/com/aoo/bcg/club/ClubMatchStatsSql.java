package com.aoo.bcg.club;

import static com.aoo.bcg.club.JdbcClubMatchStatsRepository.Sort;

/** Predicates run over exact settled score, before any pagination or roster/filter projection. */
final class ClubMatchStatsSql {
    private ClubMatchStatsSql() {}
    private static final String JSON_TRUE = " IN ('true','1')";
    private static final String ORIGIN = """
          JOIN aoo_hall_chengdu_rematch_origin origin ON origin.source_room_id=h.room_id
           AND origin.scope_type='CLUB' AND origin.club_id=h.club_id
           AND origin.template_code=h.club_template_code AND origin.union_id=?
        """;
    private static final String MEMBER_FILTER = """
         EXISTS(SELECT 1 FROM aoo_settlement member_round
             JOIN aoo_settlement_score member_score ON member_score.settlement_id=member_round.settlement_id
                  AND member_score.score_reason='ROUND'
             JOIN aoo_account_identity public_id ON public_id.account_id=member_score.player_id
                  AND public_id.identity_type='DISPLAY_ID' AND public_id.status='ACTIVE'
            WHERE member_round.room_id=h.room_id AND member_round.settlement_version=h.play_version
              AND member_round.business_id=CONCAT('round:',h.room_id,':',member_round.round_no,':',h.play_version)
              AND public_id.normalized_value=?)
        """;

    static String base(String clubs,boolean alliance,boolean byRoom,boolean byPublicId,boolean either){
        return """
             WITH dated AS (
                SELECT DISTINCT h.room_id
                  FROM aoo_hall_room h
                  %s
                  JOIN aoo_settlement s ON s.room_id=h.room_id
                   AND s.settlement_version=h.play_version
                   AND s.business_id=CONCAT('round:',h.room_id,':',s.round_no,':',h.play_version)
                 WHERE h.scope_type='CLUB' AND h.club_id IN (%s)
                   AND h.state IN ('OPEN','PLAYING','FINISHED','DISSOLVED')
                   AND s.created_at>=? AND s.created_at<?
                   %s
             ), locked_rooms AS (
                SELECT h.room_id,h.club_id,h.game_id,h.play_version,h.state AS hall_state,
                       COALESCE(NULLIF(%s,'null'),'1') AS score_scale,
                       %s AS locked_players,
                       %s AS locked_rounds
                  FROM dated JOIN aoo_hall_room h ON h.room_id=dated.room_id
             ), round_facts AS (
                SELECT h.room_id,s.settlement_id,s.round_no,s.created_at,
                       COUNT(*) AS seat_count,SUM(x.score_delta) AS raw_sum,MIN(x.player_id) AS first_player
                  FROM locked_rooms h
                  JOIN aoo_settlement s ON s.room_id=h.room_id AND s.settlement_version=h.play_version
                     AND s.business_id=CONCAT('round:',h.room_id,':',s.round_no,':',h.play_version)
                  JOIN aoo_settlement_score x ON x.settlement_id=s.settlement_id AND x.score_reason='ROUND'
                 GROUP BY h.room_id,s.settlement_id,s.round_no,s.created_at
             ), room_facts AS (
                SELECT room_id,MAX(created_at) AS played_at,COUNT(*) AS round_count,MAX(seat_count) AS seat_count
                  FROM round_facts
                 GROUP BY room_id
                HAVING MIN(round_no)=1 AND COUNT(*)=MAX(round_no)
                   AND MIN(seat_count)=MAX(seat_count) AND MIN(seat_count) BETWEEN 2 AND 16
                   AND MAX(ABS(raw_sum))=0 AND MIN(first_player)>0
                   AND MAX(created_at)>=? AND MAX(created_at)<?
             ), proof_rooms AS (
                SELECT a.room_id,h.club_id,h.game_id,h.play_version,h.hall_state,h.score_scale,a.played_at,a.round_count,a.seat_count
                  FROM room_facts a JOIN locked_rooms h ON h.room_id=a.room_id
                  LEFT JOIN aoo_room_snapshot snap ON snap.room_id=a.room_id AND snap.play_version=h.play_version
                      AND h.hall_state IN ('OPEN','PLAYING') AND (h.locked_rounds=0 OR h.locked_rounds=a.round_count)
                 WHERE h.score_scale IN ('1','100') AND (h.locked_players=0 OR h.locked_players=a.seat_count)
                   AND (h.hall_state='DISSOLVED'
                    OR ((h.locked_rounds=0 OR h.locked_rounds=a.round_count) AND (
                       h.hall_state='FINISHED'
                       OR (NOT COALESCE(%s,FALSE)
                           AND NOT COALESCE(%s,FALSE) AND (
                              (%s AND %s=a.round_count AND %s=a.round_count)
                           OR (%s AND %s AND %s=a.round_count AND %s=a.round_count)
                       ))
                    )))
             ), raw_seats AS (
                SELECT h.room_id,x.player_id,COUNT(*) AS player_rounds,SUM(x.score_delta) AS raw_score
                  FROM proof_rooms h JOIN round_facts r ON r.room_id=h.room_id
                  JOIN aoo_settlement_score x ON x.settlement_id=r.settlement_id AND x.score_reason='ROUND'
                 GROUP BY h.room_id,x.player_id
             ), checked_players AS (
                SELECT room_id,COUNT(*) AS confirmed_seats,MIN(player_rounds) AS confirmed_rounds,
                       MAX(raw_score) AS high_score FROM raw_seats GROUP BY room_id
             ), qualified_rooms AS (
                SELECT p.*,p2.high_score FROM proof_rooms p
                  JOIN checked_players p2 ON p2.room_id=p.room_id
                     AND p2.confirmed_seats=p.seat_count AND p2.confirmed_rounds=p.round_count
             ), scores AS (
                SELECT q.room_id,q.club_id,x.player_id,
                  CASE WHEN q.score_scale='100' THEN x.raw_score*0.01 ELSE x.raw_score END AS points,
                  CASE WHEN q.high_score>0 AND x.raw_score=q.high_score THEN 1 ELSE 0 END AS big_winner
                  FROM qualified_rooms q JOIN raw_seats x ON x.room_id=q.room_id
             )
            """.formatted(alliance?ORIGIN:"",clubs,search(byRoom,byPublicId,either),
            json("h.rules_json","$.scoreScale"),
            positive("COALESCE("+json("h.rules_json","$.playerCount")+","+json("h.rules_json","$.playerNum")+")"),
            positive("COALESCE("+json("h.rules_json","$.roundCount")+","+json("h.rules_json","$.setCount")+")"),
            flag("$.mahjongAuthority.referenceTerminal"),flag("$.dissolved"),
            flag("$.roomFinished"),snapNumber("$.completedRounds"),snapNumber("$.totalRounds"),
            flag("$.roundScored"),flag("$.state.finished"),snapNumber("$.roundNo"),snapNumber("$.roundLimit"));
    }

    private static String search(boolean byRoom,boolean byPublicId,boolean either){
        if(either) return " AND (h.room_id=? OR "+MEMBER_FILTER+")";
        return (byRoom?" AND h.room_id=?":"")+(byPublicId?" AND "+MEMBER_FILTER:"");
    }

    static final String MATCHES = """
        , totals AS (
             SELECT COUNT(DISTINCT room_id) AS total_rows,COALESCE(SUM(points),0) AS total_score,
                    COALESCE(SUM(big_winner),0) AS total_winners,COUNT(DISTINCT player_id) AS active_players,
                    COUNT(*) AS participations
               FROM scores
        ), page_prefix AS (
             SELECT room_id,club_id,game_id,play_version,hall_state,played_at,round_count,
                    ROW_NUMBER() OVER (ORDER BY played_at DESC,room_id DESC) AS page_ordinal
               FROM qualified_rooms
              ORDER BY played_at DESC,room_id DESC LIMIT ?
        ), page_rows AS (
             SELECT * FROM page_prefix WHERE page_ordinal > ?
        )
        SELECT t.total_rows,t.total_score,t.total_winners,t.active_players,t.participations,
               p.room_id,p.club_id,p.game_id,p.play_version,p.played_at,p.round_count,p.hall_state,
               x.player_id,x.points,x.big_winner,m.seat_no,
               %s,%s,%s,%s
          FROM totals t LEFT JOIN page_rows p ON 1=1
          LEFT JOIN scores x ON x.room_id=p.room_id
          LEFT JOIN aoo_hall_room_member m ON m.room_id=p.room_id AND m.account_id=x.player_id
          LEFT JOIN aoo_room_snapshot snap ON snap.room_id=p.room_id AND snap.play_version=p.play_version
                          AND p.hall_state='DISSOLVED'
         ORDER BY p.played_at DESC,p.room_id DESC,m.seat_no IS NULL,m.seat_no,x.player_id
        """.formatted(flag("$.mahjongAuthority.referenceTerminal"),json("snap.state_payload","$.mahjongAuthority.referenceTerminalReason"),
                      flag("$.dissolved"),json("snap.state_payload","$.dissolveReason"));

    static String stats(String clubs,boolean wholeAlliance,boolean byRoom,boolean byPublicId,Sort sort){
        String scope=wholeAlliance?"0":"m.club_id";
        String pref=wholeAlliance?"":" AND r.club_id=x.club_id";
        String filter=byPublicId?"""
               AND EXISTS(SELECT 1 FROM aoo_account_identity player_id_lookup
                   WHERE player_id_lookup.account_id=m.player_id
                     AND player_id_lookup.identity_type='DISPLAY_ID' AND player_id_lookup.status='ACTIVE'
                     AND player_id_lookup.normalized_value=?)
            """:"";
        String order=switch(sort){
            case SCORE_DESC -> "points DESC,";
            case SCORE_ASC -> "points ASC,";
            case WINNERS_DESC -> "big_winners DESC,";
            case WINNERS_ASC -> "big_winners ASC,";
            case MATCHES_DESC -> "matches DESC,";
            case MATCHES_ASC -> "matches ASC,";
            case DISPLAY_ID -> "";
        };
        return """
            , roster AS (
                 SELECT DISTINCT %s AS club_id,m.player_id
                   FROM aoo_club_member m
                  WHERE m.member_status='ACTIVE' AND m.club_id IN (%s)
                    %s
            ), visible_scores AS (
                 SELECT r.club_id,x.room_id,x.player_id,x.points,x.big_winner
                   FROM scores x JOIN roster r ON r.player_id=x.player_id %s
            ), visible_facts AS (
                 SELECT club_id,player_id,SUM(points) AS points,SUM(big_winner) AS big_winners,COUNT(*) AS matches
                   FROM visible_scores GROUP BY club_id,player_id
            ), totals AS (
                 SELECT COALESCE(SUM(points),0) AS total_score,
                        COALESCE(SUM(big_winner),0) AS total_winners,COUNT(DISTINCT player_id) AS active_players,
                        COUNT(DISTINCT room_id) AS distinct_matches,COUNT(*) AS participations
                   FROM visible_scores
            ), member_rows AS (
                 SELECT r.club_id,r.player_id,COALESCE(i.normalized_value,'') AS display_id,
                        COALESCE(f.points,0) AS points,COALESCE(f.big_winners,0) AS big_winners,COALESCE(f.matches,0) AS matches
                   FROM roster r
                   LEFT JOIN visible_facts f ON f.club_id=r.club_id AND f.player_id=r.player_id
                   LEFT JOIN aoo_account_identity i ON i.identity_id=(
                       SELECT MAX(display.identity_id) FROM aoo_account_identity display
                        WHERE display.account_id=r.player_id AND display.identity_type='DISPLAY_ID' AND display.status='ACTIVE')
                   %s
            ), row_count AS (
                 SELECT COUNT(*) AS total_rows FROM member_rows
            ), page_prefix AS (
                 SELECT member_rows.*, ROW_NUMBER() OVER (ORDER BY %s display_id,club_id,player_id) AS page_ordinal
                   FROM member_rows ORDER BY %s display_id,club_id,player_id LIMIT ?
            ), page_rows AS (
                 SELECT * FROM page_prefix WHERE page_ordinal > ?
            )
            SELECT n.total_rows,t.total_score,t.total_winners,t.active_players,t.distinct_matches,t.participations,
                   p.club_id,p.player_id,p.display_id,profile.nickname,profile.avatar_asset_id,p.points,p.big_winners,p.matches
              FROM totals t CROSS JOIN row_count n LEFT JOIN page_rows p ON 1=1
              LEFT JOIN player_profile profile ON profile.player_id=p.player_id
             ORDER BY %s p.display_id,p.club_id,p.player_id
            """.formatted(scope,clubs,filter,pref,byRoom?"WHERE f.player_id IS NOT NULL":"",order,order,
                order.isEmpty()?"":"p."+order);
    }

    private static String json(String column,String path){return "JSON_UNQUOTE(JSON_EXTRACT("+column+",'"+path+"'))";}
    private static String flag(String path){return json("snap.state_payload",path)+JSON_TRUE;}
    private static String positive(String expression){
        return "CASE WHEN "+expression+" REGEXP '^[0-9]{1,9}$' THEN CAST("+expression+" AS DECIMAL(9,0)) ELSE 0 END";
    }
    private static String snapNumber(String path){return positive(json("snap.state_payload",path));}
}
