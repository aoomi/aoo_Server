package com.aoo.bcg.club;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;

/** Rankings use the same qualified terminal scores as club statistics. */
final class UnionManagementReport {
    private UnionManagementReport() {}
    private static final ZoneId ZONE=ZoneId.of("Asia/Shanghai");

    static List<Map<String,Object>> read(DataSource source, Clock clock, long union, List<Long> clubs,
                                         Map<String,Object> packet, int size, long page) {
        LocalDate today=LocalDate.now(clock.withZone(ZONE));
        LocalDate from=date(packet,"startDate",today), to=date(packet,"endDate",today);
        if (from.isAfter(to)) throw new IllegalArgumentException("开始日期不能晚于结束日期");
        String order=switch (Objects.toString(packet.get("sort"),"")) {
            case "wins" -> "wins";
            case "score" -> "score";
            case "rounds","" -> "rounds";
            default -> throw new IllegalArgumentException("联盟数据排序无效");
        };
        String search=Objects.toString(packet.get("query"),"").strip();
        String ids=String.join(",",Collections.nCopies(clubs.size(),"?"));
        String sql=ClubMatchStatsSql.base(ids,false,false,false,false)+"""
            , totals AS (
              SELECT x.club_id,x.player_id,COUNT(*) AS rounds,SUM(x.big_winner) AS wins,SUM(x.points) AS score
              FROM scores x JOIN aoo_hall_room_entry_policy policy
                ON policy.room_id=x.room_id AND policy.club_id=x.club_id AND policy.union_id=?
              GROUP BY x.club_id,x.player_id
            ), ranked AS (
              SELECT ROW_NUMBER() OVER (ORDER BY t.%s DESC,i.normalized_value,t.club_id) AS pos,
                     i.normalized_value AS display_id,p.nickname,p.avatar_asset_id,t.club_id,
                     JSON_UNQUOTE(JSON_EXTRACT(c.state_json,'$.name')) AS club_name,t.rounds,t.wins,t.score
              FROM totals t JOIN aoo_club_state c ON c.club_id=t.club_id
              JOIN aoo_account_identity i ON i.account_id=t.player_id AND i.identity_type='DISPLAY_ID' AND i.status='ACTIVE'
              LEFT JOIN player_profile p ON p.player_id=t.player_id
            )
            SELECT * FROM ranked WHERE (?='' OR display_id=? OR LOCATE(?,nickname)>0) AND pos>?
            ORDER BY pos LIMIT ?
            """.formatted(order);
        try (var db=source.getConnection(); var q=db.prepareStatement(sql)) {
            int n=1;
            for (long club:clubs) q.setLong(n++,club);
            var utc=Calendar.getInstance(TimeZone.getTimeZone("UTC"));
            for(int i=0;i<2;i++) {
                q.setTimestamp(n++,Timestamp.from(from.atStartOfDay(ZONE).toInstant()),utc);
                q.setTimestamp(n++,Timestamp.from(to.plusDays(1).atStartOfDay(ZONE).toInstant()),utc);
            }
            q.setLong(n++,union);
            for (int i=0;i<3;i++) q.setString(n++,search);
            q.setLong(n++,Math.multiplyExact(size,page-1));
            q.setInt(n,size);
            List<Map<String,Object>> rows=new ArrayList<>();
            try (var rs=q.executeQuery()) {
                while (rs.next()) rows.add(Map.of("rank",rs.getLong(1),"pid",rs.getLong(2),
                    "name",Objects.toString(rs.getString(3),""),"avatarAssetId",Objects.toString(rs.getString(4),""),
                    "clubId",rs.getLong(5),"clubName",rs.getString(6),"rounds",rs.getLong(7),
                    "wins",rs.getLong(8),"score",rs.getBigDecimal(9)));
            }
            return rows;
        } catch (SQLException e) {throw new IllegalStateException("查询联盟数据失败",e);}
    }

    private static LocalDate date(Map<String,Object> packet,String key,LocalDate fallback) {
        String value=Objects.toString(packet.get(key),"").strip();
        try {return value.isEmpty()?fallback:LocalDate.parse(value);}
        catch (DateTimeException invalid) {throw new IllegalArgumentException("日期格式应为 yyyy-MM-dd");}
    }
}
