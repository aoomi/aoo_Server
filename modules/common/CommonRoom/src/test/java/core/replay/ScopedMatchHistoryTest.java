package core.replay;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import java.sql.Timestamp;
import java.time.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;
class ScopedMatchHistoryTest {
    @Test void hallHistorySharesDateScoreTiesAndScope() throws Exception {
        var ds=new JdbcDataSource();ds.setURL("jdbc:h2:mem:scoped_match;MODE=MySQL;DB_CLOSE_DELAY=-1");
        var zone=ZoneId.of("Asia/Shanghai");
        var day=LocalDate.now(zone).atStartOfDay(zone).toInstant();
        var end=day.plus(1,java.time.temporal.ChronoUnit.DAYS);
        try(var c=ds.getConnection();var s=c.createStatement()){
            for(var sql:new String[]{
                "CREATE TABLE replay_participant(room_id BIGINT,set_id INT,player_id BIGINT,granted_at TIMESTAMP)",
                "CREATE TABLE replay_participant_archive AS SELECT * FROM replay_participant WHERE 1=0",
                "CREATE TABLE aoo_hall_room(room_id BIGINT,club_id BIGINT,play_version VARCHAR,rules_json VARCHAR,state VARCHAR)",
                "CREATE TABLE aoo_settlement(settlement_id BIGINT,room_id BIGINT,round_no INT,created_at TIMESTAMP)",
                "CREATE TABLE aoo_settlement_score(settlement_id BIGINT,player_id BIGINT,score_reason VARCHAR,score_delta DECIMAL(20,2))",
                "CREATE TABLE aoo_game_catalog(game_id BIGINT,game_code VARCHAR,family_code VARCHAR)",
                "INSERT INTO aoo_game_catalog VALUES(1001,'chengdu1001','mahjong-xue-zhan')",
                "CREATE TABLE aoo_compiled_room_create_index(game_id BIGINT,region_code VARCHAR,play_version VARCHAR,release_id BIGINT,index_generation BIGINT,ui_schema VARCHAR)",
                "CREATE TABLE replay_short_code(short_code VARCHAR,room_id BIGINT,set_id INT,status VARCHAR,expires_at TIMESTAMP)",
                "CREATE TABLE replay_short_code_access(short_code VARCHAR,player_id BIGINT)",
                "CREATE TABLE player_profile(player_id BIGINT,nickname VARCHAR,avatar_asset_id BIGINT)",
                "INSERT INTO player_profile VALUES(11,'A',77),(22,'B',78),(33,'C',79),(44,'D',80)",
                "INSERT INTO aoo_hall_room VALUES (917594,4,'v1','{\"scoreScale\":100}','DISSOLVED'),(900,4,'v1','{}','FINISHED'),(901,4,'v1','{}','FINISHED'),(902,4,'v1','{}','PLAYING'),(903,9,'v1','{}','FINISHED'),(904,4,'v1','{}','DISSOLVED')",
                "INSERT INTO replay_participant VALUES(900,0,11,CURRENT_TIMESTAMP),(901,0,11,CURRENT_TIMESTAMP),(902,0,11,CURRENT_TIMESTAMP),(903,0,11,CURRENT_TIMESTAMP),(904,0,11,CURRENT_TIMESTAMP),(917594,0,11,CURRENT_TIMESTAMP),(917594,0,22,CURRENT_TIMESTAMP),(917594,0,33,CURRENT_TIMESTAMP),(917594,0,44,CURRENT_TIMESTAMP)",
                "INSERT INTO replay_participant_archive VALUES(917594,0,11,CURRENT_TIMESTAMP)"
            })s.execute(sql);
            s.execute("ALTER TABLE aoo_hall_room ADD COLUMN (game_id BIGINT DEFAULT 1001,classification_region_code VARCHAR DEFAULT '0',release_id BIGINT DEFAULT 1,index_generation BIGINT DEFAULT 1)");

            try(var q=c.prepareStatement("INSERT INTO aoo_settlement VALUES (?,?,?,?)")){
                long[] rs={917594,917594,900,901,902,903,904};
                for(int i=0;i<rs.length;i++){
                    q.setInt(1,i+1);q.setLong(2,rs[i]);q.setInt(3,i==1?2:1);
                    q.setTimestamp(4,Timestamp.from(day.plusSeconds(i==3?-1:i+1)));q.executeUpdate();
                }
            }
            s.execute("INSERT INTO aoo_settlement_score VALUES "+
                "(1,11,'ROUND',100),(1,22,'ROUND',-100),(1,11,'ROOM_CARD',888)," +
                "(2,11,'ROUND',-300),(2,22,'ROUND',300),"+
                "(3,11,'ROUND',0),(3,22,'ROUND',0),"+
                "(4,11,'ROUND',10),(4,22,'ROUND',-10),"+
                "(5,11,'ROUND',1000),(5,22,'ROUND',-1000),"+
                "(6,11,'ROUND',2000),(6,22,'ROUND',-2000),"+
                "(7,22,'ROUND',20),(7,33,'ROUND',-20)");
            s.execute("ALTER TABLE aoo_settlement ADD COLUMN (settlement_version VARCHAR DEFAULT 'v1',result_payload VARCHAR DEFAULT '[]')");
            s.execute("INSERT INTO replay_participant VALUES(917594,1,11,CURRENT_TIMESTAMP)");
            s.execute("INSERT INTO replay_short_code VALUES('scoped',917594,0,'ACTIVE',NULL)");
            s.execute("INSERT INTO replay_short_code_access VALUES('scoped',555)");

        }
        var records=new RecordReplayQueryService(ds,new ObjectMapper());
        long from=day.toEpochMilli(),to=end.toEpochMilli();
        var full=records.history(11,0,100,from,to,4);
        var small=records.history(11,0,1,from,to,4);
        var next=records.history(11,small.nextBeforeRoomId(),1,from,to,4);
        var recent=records.recentHistory(11,from,to,4,3);
        assertEquals(2,full.totalCount()); assertTrue(small.hasMore()); assertFalse(next.hasMore());
        assertEquals(917594,small.items().getFirst().roomId());
        assertEquals(-2,small.items().getFirst().settlement().path("entries").get(0).path("scoreDelta").asInt());
        assertEquals(2,small.items().getFirst().players().size());
        assertEquals(0,full.bigWinnerCount());assertEquals(full.bigWinnerCount(),next.bigWinnerCount());assertEquals(full.bigWinnerCount(),recent.bigWinnerCount());
        assertEquals("-2",full.matchSummary().netRecord());assertEquals(full.matchSummary(),next.matchSummary());
        assertEquals(full.matchSummary(),recent.matchSummary());
        assertEquals(1,records.history(11,0,100,day.minusSeconds(86400).toEpochMilli(),from,4).totalCount());
        assertEquals(0,records.history(222,0,100,from,to,4).totalCount());
        assertThrows(SecurityException.class,()->records.history(0,0,100,from,to,4));
        assertThrows(SecurityException.class,()->records.detail(999,917594));
        var detail=records.detail(11,917594);
        assertEquals(java.util.List.of(1,2),detail.rounds().stream().map(RecordReplayQueryService.RoundResult::roundNo).toList());
        assertEquals(new RecordReplayQueryService.MatchFinal(2,"-2",false,"COMPLETED_ROUND_LEDGER"),detail.matchFinal());
        var normal=records.detail(11,900);
        assertEquals(new RecordReplayQueryService.MatchFinal(1,"0",false,"COMPLETED_ROUND_LEDGER"),normal.matchFinal());
        assertEquals(1,records.detail(22,917594).rounds().size()); // other participant only has round 1
        assertNull(records.detail(22,917594).matchFinal());
        assertEquals(1,records.detail(555,917594).rounds().size()); // not a whole-room shared grant
        assertNull(records.detail(555,917594).matchFinal());
        assertFalse(new ObjectMapper().findAndRegisterModules().writeValueAsString(detail).contains("events"));

    }
}
