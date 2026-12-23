package com.aoo.bcg.club;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.*;
import java.time.*;
import java.util.*;

/** The same qualified room/seat facts as ClubStatisticsReport, before grouping by subject or day. */
final class ClubSettledReport {
    private ClubSettledReport() {}
    record Seat(long room,long game,long player,LocalDate day,int rounds,BigDecimal points,boolean winner) {}
    static final class Total {
        long tables, rounds, wins;
        BigDecimal points=BigDecimal.ZERO;
        void accept(Seat seat) {
            tables++;
            rounds+=seat.rounds;
            if (seat.winner) wins++;
            points=points.add(seat.points);
        }
    }

    static List<Seat> read(DataSource source,long club,LocalDate start,LocalDate end) {
        return read(source,club,start,end,false);
    }

    static List<Seat> readForPromotion(DataSource source,long club,LocalDate day) {
        return read(source,club,day,day,true);
    }

    static String promotionPlannerHint(String product) {
        return "MySQL".equalsIgnoreCase(product) ? " /*+ SET_VAR(optimizer_search_depth=4) */" : "";
    }

    private static List<Seat> read(DataSource source,long club,LocalDate start,LocalDate end,boolean promotion) {
        var utc=Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        var lo=Timestamp.from(start.atStartOfDay(ClubDailyReport.ZONE).toInstant());
        var hi=Timestamp.from(end.plusDays(1).atStartOfDay(ClubDailyReport.ZONE).toInstant());
        try (var tx=source.getConnection()) {
            // Avoid the proof aggregation entirely on dates with no settlements.
            try (var probe=tx.prepareStatement("SELECT 1 FROM aoo_settlement WHERE created_at>=? AND created_at<? LIMIT 1")) {
                probe.setTimestamp(1,lo,utc);probe.setTimestamp(2,hi,utc);
                try (var rs=probe.executeQuery()) { if (!rs.next()) return List.of(); }
            }
            // The report CTE reuses proof joins. MySQL search at its default depth
            // spent ~500ms planning this small roster. Limit only this statement;
            // do not affect pooled connections or older/non-MySQL engines.
            String hint = promotion ? promotionPlannerHint(tx.getMetaData().getDatabaseProductName()) : "";
            String sql=ClubMatchStatsSql.base("?",false,false,false,false)+"""
                    SELECT%s q.room_id,q.game_id,x.player_id,q.played_at,q.round_count,x.points,x.big_winner
                    FROM qualified_rooms q JOIN scores x ON x.room_id=q.room_id
                    ORDER BY q.played_at DESC,q.room_id DESC,x.player_id
                    """.formatted(hint);
            var result=new ArrayList<Seat>();
            try (var q=tx.prepareStatement(sql)) {
                q.setLong(1,club);
                for(int i:new int[]{2,4}) {
                    q.setTimestamp(i,lo,utc);
                    q.setTimestamp(i+1,hi,utc);
                }
                try (var r=q.executeQuery()) {
                    while (r.next()) result.add(new Seat(r.getLong(1),r.getLong(2),r.getLong(3),
                            r.getTimestamp(4,utc).toInstant().atZone(ClubDailyReport.ZONE).toLocalDate(),
                            r.getInt(5),r.getBigDecimal(6),r.getBoolean(7)));
                }
            }
            return result;
        } catch(SQLException failure) {
            throw new IllegalStateException("亲友圈战绩暂不可用",failure);
        }
    }
}
