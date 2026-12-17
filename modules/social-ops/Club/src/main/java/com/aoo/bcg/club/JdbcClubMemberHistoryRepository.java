package com.aoo.bcg.club;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import javax.sql.DataSource;

/** Read-only historical scores for a selected member of this Club, not a replay grant. */
public final class JdbcClubMemberHistoryRepository {
    // Check both indexed (club_id, player_id) memberships in the same consistent snapshot.
    // The Club aggregate projects suspension, leaving and role changes transactionally here.
    private static final String AUTHORIZE = """
            SELECT 1 FROM aoo_club_member
             WHERE club_id=? AND player_id=? AND member_status='ACTIVE'
               AND member_role IN ('OWNER','ADMIN','MANAGER')
            """;
    private static final String TARGET = """
            SELECT display.normalized_value, profile.nickname
              FROM aoo_club_member target
              LEFT JOIN aoo_account_identity display ON display.account_id=target.player_id
                 AND display.identity_type='DISPLAY_ID' AND display.status='ACTIVE'
              LEFT JOIN player_profile profile ON profile.player_id=target.player_id
             WHERE target.club_id=? AND target.player_id=? AND target.member_status='ACTIVE'
             ORDER BY display.identity_id DESC LIMIT 1
            """;

    // Candidate window uses the score ledger's (player_id, created_at, settlement_id)
    // index. Only these qualified same-club rooms contribute to any MATCH aggregate.
    // A room may cross midnight: once selected by this player's last settled round,
    // sum all their actual rounds in that room rather than chopping one match at midnight.
    private static final String TARGET_ROOMS = """
            WITH candidates AS (
                SELECT DISTINCT settled.room_id
                  FROM aoo_settlement_score own
                  JOIN aoo_settlement settled ON settled.settlement_id=own.settlement_id
                  JOIN aoo_hall_room club_room ON club_room.room_id=settled.room_id
                 WHERE own.player_id=? AND own.created_at>=? AND own.created_at<?
                   AND club_room.scope_type='CLUB' AND club_room.club_id=?
                   AND (club_room.state IN ('FINISHED','DISSOLVED')
                        OR EXISTS (SELECT 1 FROM aoo_club_write_idempotency committed
                                    WHERE committed.scope_key=CONCAT('club-match:',club_room.club_id,':',club_room.room_id))
                        OR EXISTS (SELECT 1 FROM aoo_room_snapshot finished
                                    WHERE finished.room_id=club_room.room_id
                                      AND JSON_EXTRACT(finished.state_payload,'$.state.finished')=true
                                      AND CAST(JSON_UNQUOTE(JSON_EXTRACT(finished.state_payload,'$.roundNo')) AS UNSIGNED)>=
                                          CAST(JSON_UNQUOTE(JSON_EXTRACT(finished.state_payload,'$.roundLimit')) AS UNSIGNED)))
            ), target_rooms AS (
                SELECT candidates.room_id, club_room.play_version,
                       MAX(own.created_at) AS played_at, MAX(settled.round_no) AS last_round,
                       SUM(own.score_delta) AS target_raw_score,
                       CASE WHEN JSON_UNQUOTE(JSON_EXTRACT(club_room.rules_json,'$.scoreScale'))='100'
                            THEN 1 ELSE 0 END AS is_hundredths
                  FROM candidates
                  JOIN aoo_hall_room club_room ON club_room.room_id=candidates.room_id
                  JOIN aoo_settlement settled ON settled.room_id=candidates.room_id
                  JOIN aoo_settlement_score own ON own.settlement_id=settled.settlement_id AND own.player_id=?
                 GROUP BY candidates.room_id, club_room.play_version, is_hundredths
                HAVING MAX(own.created_at)>=? AND MAX(own.created_at)<?
            )
            """;
    private static final String PAGE = TARGET_ROOMS + """
            SELECT room_id, play_version, played_at, last_round, target_raw_score, is_hundredths
              FROM target_rooms WHERE (?=0 OR room_id<?) ORDER BY room_id DESC LIMIT ?
            """;
    // Other seats are used only for the count of tied positive match winners.
    // Their ids, scores and all settlement/replay payloads stay in the database.
    private static final String TOTALS = TARGET_ROOMS + """
            , seat_totals AS (
                SELECT target_rooms.room_id, score.player_id, SUM(score.score_delta) AS match_score
                  FROM target_rooms
                  JOIN aoo_settlement settled ON settled.room_id=target_rooms.room_id
                  JOIN aoo_settlement_score score ON score.settlement_id=settled.settlement_id
                 GROUP BY target_rooms.room_id, score.player_id
            ), winners AS (
                SELECT room_id, MAX(match_score) AS high_score FROM seat_totals GROUP BY room_id
            )
            SELECT COUNT(*),
                   COALESCE(SUM(CASE WHEN target_rooms.target_raw_score>0
                          AND target_rooms.target_raw_score=winners.high_score THEN 1 ELSE 0 END),0),
                   COALESCE(SUM(CASE WHEN target_rooms.is_hundredths=1
                          THEN target_rooms.target_raw_score*0.01 ELSE target_rooms.target_raw_score END),0)
              FROM target_rooms JOIN winners ON winners.room_id=target_rooms.room_id
            """;

    private final DataSource source;

    public JdbcClubMemberHistoryRepository(DataSource source) { this.source=Objects.requireNonNull(source); }

    public Page read(long actor,long clubId,long target,long start,long end,long before,int limit) throws SQLException {
        try (Connection c=source.getConnection()) {
            c.setReadOnly(true);
            c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            c.setAutoCommit(false);
            try {
                Player player=authorize(c,actor,clubId,target);
                List<Match> rows=new ArrayList<>();
                try (PreparedStatement q=c.prepareStatement(PAGE)) {
                    bindScope(q,clubId,target,start,end);
                    q.setLong(8,before);q.setLong(9,before);q.setInt(10,limit+1);
                    try (var result=q.executeQuery()) {
                        while(result.next()) {
                            BigDecimal raw=result.getBigDecimal(5);
                            rows.add(new Match(result.getLong(1),Math.max(0,result.getInt(4)-1),
                                    result.getTimestamp(3).toInstant().toString(),result.getString(2),
                                    result.getBoolean(6)?raw.movePointLeft(2):raw));
                        }
                    }
                }
                long totalCount, bigWinnerCount; BigDecimal totalTargetScore;
                try (PreparedStatement q=c.prepareStatement(TOTALS)) {
                    bindScope(q,clubId,target,start,end);
                    try (var result=q.executeQuery()) {
                        if(!result.next()) throw new SQLException("missing club member history totals");
                        totalCount=result.getLong(1);bigWinnerCount=result.getLong(2);totalTargetScore=result.getBigDecimal(3);
                    }
                }
                boolean more=rows.size()>limit;
                if(more) rows.removeLast();
                c.commit();
                return new Page("CLUB_MEMBER",clubId,Long.toString(target),player,List.copyOf(rows),
                        rows.isEmpty()?before:rows.getLast().roomId(),more,totalCount,bigWinnerCount,totalTargetScore);
            } catch (SQLException|RuntimeException failure) {
                try { c.rollback(); } catch (SQLException suppressed) { failure.addSuppressed(suppressed); }
                throw failure;
            }
        }
    }

    private static Player authorize(Connection c,long actor,long clubId,long target) throws SQLException {
        try (PreparedStatement q=c.prepareStatement(AUTHORIZE)) {
            q.setLong(1,clubId);q.setLong(2,actor);
            try (var result=q.executeQuery()) {
                if(!result.next()) throw forbidden();
            }
        }
        // An unauthorized actor must not even cause a lookup of the target profile.
        try (PreparedStatement q=c.prepareStatement(TARGET)) {
            q.setLong(1,clubId);q.setLong(2,target);
            try (var result=q.executeQuery()) {
                if(!result.next()) throw forbidden();
                return new Player(Objects.toString(result.getString(1),""),Objects.toString(result.getString(2),""));
            }
        }
    }

    private static SecurityException forbidden(){return new SecurityException("无权查看该成员在本圈的战绩");}

    private static void bindScope(PreparedStatement q,long clubId,long target,long start,long end) throws SQLException {
        Timestamp from=Timestamp.from(Instant.ofEpochMilli(start)),to=Timestamp.from(Instant.ofEpochMilli(end));
        q.setLong(1,target);q.setTimestamp(2,from);q.setTimestamp(3,to);q.setLong(4,clubId);
        q.setLong(5,target);q.setTimestamp(6,from);q.setTimestamp(7,to);
    }

    public record Player(String displayId,String nickname){}
    public record Match(long roomId,int lastSetId,String playedAt,String playVersion,BigDecimal targetScore){}
    public record Page(String scope,long clubId,String targetAccountId,Player player,List<Match> items,
                       long nextBeforeRoomId,boolean hasMore,long totalCount,long bigWinnerCount,BigDecimal totalTargetScore){}
}
