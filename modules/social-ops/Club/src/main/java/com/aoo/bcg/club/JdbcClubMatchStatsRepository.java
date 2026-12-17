package com.aoo.bcg.club;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TimeZone;
import javax.sql.DataSource;

/** Durable read-only club results; this query never grants replay or mutates score, room or membership state. */
public final class JdbcClubMatchStatsRepository {
    public static final int PAGE_SIZE=20;
    private static final int BATCH=200;
    private static final ZoneId CLUB_DAY=ZoneId.of("Asia/Shanghai");
    private static final Set<String> DISSOLUTION=Set.of("OWNER_DISSOLVED","OWNER_LEFT","VOTE_APPROVED","VOTE_TIMEOUT_APPROVED",
        "OFFLINE_VOTE_APPROVED","ROUND_TIME_LIMIT","EMPTY_ROOM");
    private static final String MANAGER_SQL = """
        SELECT JSON_UNQUOTE(JSON_EXTRACT(c.state_json,'$.settings.unionId')),
               JSON_UNQUOTE(JSON_EXTRACT(c.state_json,'$.settings.unionOwnerClubId'))
          FROM aoo_club_member m JOIN aoo_club_state c ON c.club_id=m.club_id
         WHERE m.club_id=? AND m.player_id=? AND m.member_status='ACTIVE'
           AND m.member_role IN ('OWNER','ADMIN','MANAGER')
           AND JSON_UNQUOTE(JSON_EXTRACT(c.state_json,'$.status'))='ACTIVE'
        """;
    private static final String PROFILES = """
        SELECT i.account_id,i.normalized_value,p.nickname,p.avatar_asset_id
          FROM aoo_account_identity i LEFT JOIN player_profile p ON p.player_id=i.account_id
         WHERE i.identity_type='DISPLAY_ID' AND i.status='ACTIVE' AND %s
         ORDER BY i.identity_id DESC
        """;
    private final DataSource source;

    public JdbcClubMatchStatsRepository(DataSource source){this.source=Objects.requireNonNull(source);}

    /** Treat callerClubId as an untrusted selector; authorization is re-proven in the stats transaction. */
    public record Scope(long callerClubId,long unionId,long onlyClubId){
        public static Scope club(long clubId){return new Scope(clubId,0,clubId);}
        public static Scope alliance(long ownerClubId,long unionId,long onlyClubId){
            return new Scope(ownerClubId,unionId,onlyClubId);
        }
    }
    public enum Sort { SCORE_DESC,SCORE_ASC,WINNERS_DESC,WINNERS_ASC,MATCHES_DESC,MATCHES_ASC,DISPLAY_ID }
    public record MatchQuery(LocalDate day,int page,String displayId,Long roomId,String searchId) {
        public MatchQuery(LocalDate day,int page,String displayId,Long roomId){this(day,page,displayId,roomId,null);}
    }
    public record StatsQuery(LocalDate day,int page,String displayId,Long roomId,Sort sort) {}
    public record Player(String displayId,String nickname,String avatarAssetId) {}
    public record Seat(Player player,Integer seatNo,BigDecimal score,boolean bigWinner) {}
    public record Match(long roomId,long clubId,long gameId,String playVersion,String playedAt,
                        int settledRounds,String endType,String endReason,List<Seat> seats) {}
    public record MemberStats(long clubId,Player player,BigDecimal totalScore,long bigWinners,long matches) {}
    public record Totals(BigDecimal totalScore,long bigWinners,long activePlayers,long distinctMatches,
                         long participations,long memberRows) {}
    public record Page<T>(String date,int page,int pageSize,long totalRows,boolean hasMore,
                          List<T> items,Totals totals) {}

    void requireClubReportPermission(long actor,long clubId)throws SQLException{
        read(c->authorize(c,actor,Scope.club(clubId)));
    }

    public Page<Match> matches(long actor,Scope scope,MatchQuery query)throws SQLException{
        Window window=matchWindow(query);
        return read(c->{
            List<Long> allowed=authorize(c,actor,scope);
            String sql=base(allowed,scope,window)+ClubMatchStatsSql.MATCHES;
            List<RawMatch> candidates=new ArrayList<>();
            Set<Long> publicProfiles=new HashSet<>();
            Totals totals;
            try(var statement=c.prepareStatement(sql)){
                int p=bindBase(statement,allowed,scope,window);
                bindPage(statement,p,window);
                try(var rows=statement.executeQuery()){
                    if(!rows.next())throw new SQLException("missing match totals");
                    totals=new Totals(rows.getBigDecimal(2),rows.getLong(3),rows.getLong(4),
                        rows.getLong(1),rows.getLong(5),0);
                    RawMatch selected=null;
                    do{
                        long id=rows.getLong(6);
                        if(rows.wasNull())break;
                        if(selected==null||selected.id()!=id){
                            boolean referenceDissolved=rows.getBoolean(17),pokerDissolved=rows.getBoolean(19);
                            boolean hallClosed="DISSOLVED".equals(rows.getString(12));
                            String reason=referenceDissolved?rows.getString(18):pokerDissolved?rows.getString(20):null;
                            if(reason!=null&&!DISSOLUTION.contains(reason))reason=null;
                            selected=new RawMatch(id,rows.getLong(7),rows.getLong(8),rows.getString(9),
                                    rows.getTimestamp(10,utc()).toInstant().toString(),rows.getInt(11),
                                    referenceDissolved||pokerDissolved?"DISSOLVED":hallClosed?"CLOSED":"FINISHED",
                                    reason,new ArrayList<>());
                            candidates.add(selected);
                        }
                        long player=rows.getLong(13);
                        int seat=rows.getInt(16);boolean noSeat=rows.wasNull();
                        selected.seats().add(new RawSeat(player,noSeat||seat<0?null:seat,rows.getBigDecimal(14),rows.getBoolean(15)));
                        publicProfiles.add(player);
                    }while(rows.next());
                }
            }
            Map<Long,Player> identities=profiles(c,publicProfiles);
            List<Match> items=candidates.stream().map(m->new Match(m.id(),m.clubId(),m.gameId(),m.playVersion(),
                m.playedAt(),m.settledRounds(),m.endType(),m.endReason(),m.seats().stream()
                    .map(seat->new Seat(identities.getOrDefault(seat.player(),new Player("","","")),
                        seat.seatNo(),seat.score(),seat.winner())).toList())).toList();
            return result(window,totals.distinctMatches(),items,totals);
        });
    }

    public Page<MemberStats> stats(long actor,Scope scope,StatsQuery query)throws SQLException{
        Window window=window(query.day(),query.page(),query.displayId(),query.roomId());
        Sort sort=query.sort()==null?Sort.SCORE_DESC:query.sort();
        return read(c->{
            List<Long> allowed=authorize(c,actor,scope);
            boolean wholeAlliance=scope.unionId()>0&&scope.onlyClubId()==0;
            String sql=base(allowed,scope,window)+ClubMatchStatsSql.stats(parameters(allowed.size()),wholeAlliance,
                window.roomId()!=null,!window.displayId().isEmpty(),sort);
            List<MemberStats> items=new ArrayList<>();
            Totals totals;long totalRows;
            try(var statement=c.prepareStatement(sql)){
                int p=bindBase(statement,allowed,scope,window);
                for(long club:allowed)statement.setLong(p++,club);
                if(!window.displayId().isEmpty())statement.setString(p++,window.displayId());
                bindPage(statement,p,window);
                try(var rows=statement.executeQuery()){
                    if(!rows.next())throw new SQLException("missing member statistics totals");
                    totalRows=rows.getLong(1);
                    totals=new Totals(rows.getBigDecimal(2),rows.getLong(3),rows.getLong(4),
                        rows.getLong(5),rows.getLong(6),totalRows);
                    do {
                        rows.getLong(8);if(rows.wasNull())break;
                        items.add(new MemberStats(rows.getLong(7),new Player(rows.getString(9),blank(rows.getString(10)),
                            blank(rows.getString(11))),rows.getBigDecimal(12),rows.getLong(13),rows.getLong(14)));
                    }while(rows.next());
                }
            }
            return result(window,totalRows,List.copyOf(items),totals);
        });
    }

    private static String base(List<Long> allowed,Scope scope,Window window){
        return ClubMatchStatsSql.base(parameters(allowed.size()),scope.unionId()>0,window.roomId()!=null,!window.displayId().isEmpty(),window.either());
    }
    private static int bindBase(PreparedStatement q,List<Long> allowed,Scope scope,Window w)throws SQLException{
        int p=1;
        if(scope.unionId()>0)q.setLong(p++,scope.unionId());
        for(long club:allowed)q.setLong(p++,club);
        q.setTimestamp(p++,Timestamp.from(w.from()),utc());q.setTimestamp(p++,Timestamp.from(w.to()),utc());
        if(w.roomId()!=null)q.setLong(p++,w.roomId());
        if(!w.displayId().isEmpty())q.setString(p++,w.displayId());
        q.setTimestamp(p++,Timestamp.from(w.from()),utc());q.setTimestamp(p++,Timestamp.from(w.to()),utc());
        return p;
    }
    private static void bindPage(PreparedStatement q,int p,Window w)throws SQLException{
        long start=((long)w.page()-1)*PAGE_SIZE;
        q.setLong(p,start+PAGE_SIZE);q.setLong(p+1,start);
    }

    private static List<Long> authorize(Connection c,long actor,Scope scope)throws SQLException{
        if(actor<=0||scope.callerClubId()<=0||scope.unionId()<0||scope.onlyClubId()<0) throw denied();
        try(var q=c.prepareStatement(MANAGER_SQL)){
            q.setLong(1,scope.callerClubId());q.setLong(2,actor);
            try(var r=q.executeQuery()){
                if(!r.next())throw denied();
                if(scope.unionId()==0){
                    if(scope.onlyClubId()!=0&&scope.onlyClubId()!=scope.callerClubId())throw denied();
                    return List.of(scope.callerClubId());
                }
                if(!Long.toString(scope.unionId()).equals(r.getString(1))
                        || !Long.toString(scope.callerClubId()).equals(r.getString(2)))throw denied();
            }
        }
        try(var q=c.prepareStatement("""
            SELECT club_id FROM aoo_club_state
             WHERE JSON_UNQUOTE(JSON_EXTRACT(state_json,'$.status'))='ACTIVE'
               AND JSON_UNQUOTE(JSON_EXTRACT(state_json,'$.settings.unionId'))=?
               AND JSON_UNQUOTE(JSON_EXTRACT(state_json,'$.settings.unionOwnerClubId'))=?
               AND (?=0 OR club_id=?) ORDER BY club_id
            """)){
            q.setString(1,Long.toString(scope.unionId()));q.setString(2,Long.toString(scope.callerClubId()));
            q.setLong(3,scope.onlyClubId());q.setLong(4,scope.onlyClubId());
            List<Long> ids=new ArrayList<>();
            try(var r=q.executeQuery()){while(r.next())ids.add(r.getLong(1));}
            if(ids.isEmpty())throw denied(); // same error for foreign, inactive and nonexistent.
            return ids;
        }
    }

    private static SecurityException denied(){return new SecurityException("无权查看此亲友圈或联盟范围的战绩");}

    private static Map<Long,Player> profiles(Connection c,Set<Long> ids)throws SQLException{
        List<Long> ordered=List.copyOf(ids);var found=new HashMap<Long,Player>();
        for(int i=0;i<ordered.size();i+=BATCH){
            var batch=ordered.subList(i,Math.min(ordered.size(),i+BATCH));
            try(var q=c.prepareStatement(PROFILES.formatted("i.account_id IN ("+parameters(batch.size())+")"))){
                int p=1;for(long id:batch)q.setLong(p++,id);
                try(var r=q.executeQuery()){
                    while(r.next())found.putIfAbsent(r.getLong(1),new Player(r.getString(2),blank(r.getString(3)),blank(r.getString(4))));
                }
            }
        }
        return found;
    }

    private <T> T read(Checked<T> body)throws SQLException{
        try(Connection c=source.getConnection()){
            c.setReadOnly(true);c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);c.setAutoCommit(false);
            try{T out=body.get(c);c.commit();return out;}
            catch(SQLException|RuntimeException e){try{c.rollback();}catch(SQLException failure){e.addSuppressed(failure);}throw e;}
        }
    }

    private static Window window(LocalDate day,int page,String displayId,Long roomId){
        return window(day,page,displayId,roomId,false);
    }

    private static Window matchWindow(MatchQuery q){
        if(q.searchId()==null) return window(q.day(),q.page(),q.displayId(),q.roomId());
        if(q.roomId()!=null||!blank(q.displayId()).isBlank()||!q.searchId().matches("[0-9]{1,20}"))
            throw new IllegalArgumentException("无效查询或重复查询字段");
        Long room=q.searchId().matches("[1-9][0-9]{5}")?Long.valueOf(q.searchId()):null;
        return window(q.day(),q.page(),q.searchId(),room,room!=null);
    }

    private static Window window(LocalDate day,int page,String displayId,Long roomId,boolean either){
        if(day==null||day.getYear()<2000||day.getYear()>9998||page<=0
                ||roomId!=null&&(roomId<100_000||roomId>999_999))throw new IllegalArgumentException("无效日期、页码或房号");
        String id=blank(displayId).trim();
        if(!id.isEmpty()&&!id.matches("[0-9]{1,20}"))throw new IllegalArgumentException("请输入公开玩家ID");
        return new Window(day,page,day.atStartOfDay(CLUB_DAY).toInstant(),
                          day.plusDays(1).atStartOfDay(CLUB_DAY).toInstant(),id,roomId,either);
    }

    private static <T> Page<T> result(Window w,long count,List<T> items,Totals totals){
        return new Page<>(w.day().toString(),w.page(),PAGE_SIZE,count,(long)w.page()*PAGE_SIZE<count,items,totals);
    }
    private static String parameters(int size){return String.join(",",java.util.Collections.nCopies(size,"?"));}
    private static Calendar utc(){return Calendar.getInstance(TimeZone.getTimeZone("UTC"));}
    private static String blank(String s){return s==null?"":s;}
    private record Window(LocalDate day,int page,Instant from,Instant to,String displayId,Long roomId,boolean either){}
    private interface Checked<T>{T get(Connection c)throws SQLException;}
    private record RawMatch(long id,long clubId,long gameId,String playVersion,String playedAt,int settledRounds,
           String endType,String endReason,List<RawSeat> seats){}
    private record RawSeat(long player,Integer seatNo,BigDecimal score,boolean winner){}
}
