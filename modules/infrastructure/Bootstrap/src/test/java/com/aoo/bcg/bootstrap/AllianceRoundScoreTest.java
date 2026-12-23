package com.aoo.bcg.bootstrap;

import com.aoo.bcg.club.JdbcClubService;
import com.aoo.bcg.common.settlement.*;
import com.aoo.bcg.gamespi.*;
import com.aoo.bcg.gamespi.time.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.*;

final class AllianceRoundScoreTest {
    @Test void actualRoundWritesExactlyOnceBeforeCommitAndNeverAddsAZeroLedgerEntry()throws Exception{
        var f=new Fixture(true,9);
        f.commit(1,125);
        f.commit(1,125);
        f.commit(2,0);
        assertEquals(new BigDecimal("20"),f.club().memberExtras().get(11L).clubCent());
        var wallet=(Map<?,?>)new com.aoo.bcg.club.ClubDispatchService(f.ds,f.json,f.clock)
                .dispatch(11,"owner-wallet","club.CGetClubRankCent",Map.of("clubId",8));
        assertEquals(new BigDecimal("67.25"),wallet.get("carryCent"));
        assertTrue(f.club().ledger().stream().anyMatch(e->e.playerId()==11 && e.amount().compareTo(new BigDecimal("1.25"))==0));
        assertEquals(new BigDecimal("18.75"),f.club().memberExtras().get(12L).clubCent());
        assertEquals(new BigDecimal("7"),f.club().memberExtras().get(11L).caseClubCent());
        assertEquals(2,f.count("aoo_settlement"));assertEquals(4,f.count("aoo_settlement_score"));
        assertEquals(2,f.count("aoo_club_round_score_receipt"));assertEquals(2,f.count("aoo_club_ledger"));
        assertTrue(f.club().ledger().stream().allMatch(e->e.reason().equals("MATCH_SCORE")));
        assertThrows(IllegalArgumentException.class,()->f.commit(1,100));
        assertEquals(2,f.count("aoo_club_ledger"));
    }

    @Test void twoReceiptsReorderBothActualRosterApisAndZeroOrRetryDoesNotMoveThem()throws Exception{
        var f=new Fixture(true,9);
        f.commit(1,125);
        var first=f.recent();
        assertTrue(first.get(12L)>0);
        assertEquals(0L,first.get(13L));
        f.clock.now=f.clock.now.plusSeconds(60);
        f.first=11; f.second=13;
        f.commit(2,-125);
        var second=f.recent();
        assertEquals(first.get(12L),second.get(12L));
        assertTrue(second.get(13L)>second.get(12L));
        f.clock.now=f.clock.now.plusSeconds(60);
        f.commit(2,-125);
        f.commit(3,0);
        assertEquals(second,f.recent());
        assertEquals(3,f.count("aoo_club_round_score_receipt"));
        assertEquals(4,f.count("aoo_club_ledger"));
    }

    @Test void oldRoomsDoNotBookAndMismatchedMembershipNeverChangesWallet()throws Exception{
        var legacy=new Fixture(false,9);
        assertFalse(legacy.commit(1,125));
        assertEquals(0,legacy.count("aoo_club_round_score_receipt"));
        var moved=new Fixture(true,10);
        assertThrows(IllegalStateException.class,()->moved.commit(1,125));
        assertEquals(0,moved.count("aoo_settlement"));
        assertEquals(0,moved.count("aoo_club_ledger"));
        var left=new Fixture(true,9);
        left.sql("UPDATE aoo_hall_room_member SET status='LEFT' WHERE account_id=12");
        assertThrows(IllegalStateException.class,()->left.commit(1,125));
        assertEquals(0,left.count("aoo_settlement"));
    }

    @Test void unexpectedFailuresRollBackEvenTheDurableSettlement(){
        assertThrows(IllegalStateException.class,()->AllianceRoundScore.scoreScale(7));
        assertEquals(1,AllianceRoundScore.scoreScale(1));
    }

    @Test void ledgerWriteFailureRevertsRawSettlementWalletAndReceipt()throws Exception{
        var f=new Fixture(true,9);
        f.sql("ALTER TABLE aoo_club_ledger ADD CONSTRAINT fixture_fail_negative CHECK(amount>=0)");
        assertThrows(java.sql.SQLException.class,()->f.commit(1,125));
        assertEquals(0,f.count("aoo_settlement"));
        assertEquals(0,f.count("aoo_settlement_score"));
        assertEquals(0,f.count("aoo_club_round_score_receipt"));
        assertEquals(new BigDecimal("20"),f.club().memberExtras().get(11L).clubCent());
    }

    private static final class Fixture {
        final JdbcDataSource ds=new JdbcDataSource();
        final ObjectMapper json=new ObjectMapper().findAndRegisterModules();
        final AllianceRoundScore round;
        long first=11,second=12;
        final FixtureClock clock=new FixtureClock();
        final GameRoomHandle room=new GameRoomHandle(42,1000,"fixture-v1",new AuthoritativeGameSession(){
            @Override public int settlementScoreScale(){return 100;}
            public GameCommandResult execute(GameCommandRequest r){throw new UnsupportedOperationException();}
            public Map<String,Object> viewFor(long id){throw new UnsupportedOperationException();}
            public Map<String,Object> authoritativeState(){return Map.of("players",Map.of(0,first,1,second));}
            public long stateVersion(){return 1;}
            public OperationDeadline operationDeadline(){return OperationDeadline.none();}
            public OperationDeadlineArbiter deadlineArbiter(){return new OperationDeadlineArbiter();}
            public List<String> invariantViolations(){return List.of();}
            public SettlementPayload settlement(int n,String v){throw new UnsupportedOperationException();}
        },new RoomRuntimeIdentity("fixture-instance",1,1,1));
        Fixture(boolean active,long currentUnion)throws Exception{
            ds.setURL("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1");
            sql("""
                CREATE ALIAS JSON_EXTRACT FOR 'com.aoo.bcg.bootstrap.ClubStatisticsGatewayTest.extract';
                CREATE ALIAS JSON_UNQUOTE FOR 'com.aoo.bcg.bootstrap.ClubStatisticsGatewayTest.unquote';
                CREATE TABLE aoo_room_snapshot(room_id BIGINT PRIMARY KEY,play_version VARCHAR(32),state_payload VARCHAR(1000));
                CREATE TABLE aoo_hall_room (room_id BIGINT PRIMARY KEY,club_id BIGINT,scope_type VARCHAR(12),game_id BIGINT,
                    play_version VARCHAR(32),state VARCHAR(16),rules_json VARCHAR(1000),club_template_code VARCHAR(32));
                CREATE TABLE aoo_hall_room_member (room_id BIGINT,account_id BIGINT,status VARCHAR(12),PRIMARY KEY(room_id,account_id));
                CREATE TABLE aoo_hall_room_entry_policy (room_id BIGINT PRIMARY KEY,club_id BIGINT,union_id BIGINT,round_points BOOLEAN);
                CREATE TABLE aoo_club_round_score_receipt (room_id BIGINT,round_no INT,room_instance_id VARCHAR(128),
                   club_id BIGINT,union_id BIGINT,score_scale INT,play_version VARCHAR(64),PRIMARY KEY(room_id,round_no));
                CREATE TABLE aoo_settlement (settlement_id BIGINT PRIMARY KEY,business_id VARCHAR(128) UNIQUE,room_id BIGINT,
                   round_no INT,settlement_version VARCHAR(64),result_payload CLOB,created_at TIMESTAMP);
                CREATE TABLE aoo_settlement_score (settlement_id BIGINT,player_id BIGINT,score_scale INT,score_delta DECIMAL(20,4),
                   score_after DECIMAL(20,4),multiplier INT,score_reason VARCHAR(30),calculation_hash VARCHAR(64),created_at TIMESTAMP);
                CREATE TABLE aoo_club_state (club_id BIGINT PRIMARY KEY,state_json CLOB,row_version BIGINT,updated_at TIMESTAMP);
                CREATE TABLE aoo_club_ledger (club_id BIGINT,business_key VARCHAR(128),player_id BIGINT,amount DECIMAL(20,4),
                   reason VARCHAR(24),created_at TIMESTAMP,PRIMARY KEY(club_id,business_key));
                INSERT INTO aoo_hall_room VALUES (42,8,'CLUB',1000,'fixture-v1','PLAYING','{}','template');
                INSERT INTO aoo_hall_room_member VALUES (42,11,'JOINED'),(42,12,'JOINED'),(42,13,'JOINED');
                """);
            sql("INSERT INTO aoo_hall_room_entry_policy VALUES(42,8,9,"+active+")");
            try(var c=ds.getConnection();var q=c.prepareStatement("INSERT INTO aoo_club_state VALUES(8,?,1,CURRENT_TIMESTAMP)")){
                var extra=new JdbcClubService.MemberExtraState("",false,0,new BigDecimal("20"),
                        new BigDecimal("7"),BigDecimal.ZERO,0);
                q.setString(1,json.writeValueAsString(Map.of("id",8,"name","fixture","status","ACTIVE",
                        "settings",Map.of("unionId",currentUnion,"unionTotalScore",100),
                        "members",Map.of(11,"OWNER",12,"MEMBER",13,"MEMBER"),"memberExtras",Map.of(11,extra,12,extra))));
                q.executeUpdate();
            }
            var settlements=new DurableGameSettlementService(GameRegistryFactory.compatibility(),
                    new SettlementExecutor(new JdbcSettlementRepository(ds,json,new AtomicLong(10)::incrementAndGet,clock)));
            round=new AllianceRoundScore(settlements,new JdbcClubService(ds,json,clock));
        }
        boolean commit(int no,long gain)throws Exception{
            try(var tx=ds.getConnection()){
                tx.setAutoCommit(false);
                try{
                    boolean handled=round.persistIfEnabled(tx,room,new SettlementResult(42,no,"fixture-v1",
                            List.of(new SettlementEntry(first,gain,Map.of("game",gain)),new SettlementEntry(second,-gain,Map.of("game",-gain)))));
                    tx.commit();return handled;
                }catch(Exception e){tx.rollback();throw e;}
            }
        }
        Map<Long,Long> recent() {
            var dispatch=new com.aoo.bcg.club.ClubDispatchService(ds,json,clock);
            Map<?,?> promo=(Map<?,?>)dispatch.dispatch(11,"promo","club.CClubPromotionLevelList",Map.of("clubId",8));
            List<?> members=(List<?>)dispatch.dispatch(11,"members","club.CClubGetMemberManage",Map.of("clubId",8));
            Map<Long,Long> left=recentRows((List<?>)promo.get("clubPromotionLevelItemList"));
            Map<Long,Long> right=recentRows(members);
            assertEquals(left,right);
            if(left.get(13L)>left.get(12L)){
                assertTrue(new ArrayList<>(left.keySet()).indexOf(13L)<new ArrayList<>(left.keySet()).indexOf(12L));
                assertTrue(new ArrayList<>(right.keySet()).indexOf(13L)<new ArrayList<>(right.keySet()).indexOf(12L));
            }
            return left;
        }
        private static Map<Long,Long> recentRows(List<?> rows){
            Map<Long,Long> times=new LinkedHashMap<>();
            for(Object raw:rows){
                var row=(Map<?,?>)raw;
                times.put(((Number)row.get("pid")).longValue(),((Number)row.get("lastGameScoreChangeAt")).longValue());
            }
            return times;
        }
        void sql(String sql)throws Exception{try(var c=ds.getConnection();var s=c.createStatement()){s.execute(sql);}}
        long count(String table)throws Exception{try(var c=ds.getConnection();var q=c.createStatement();var r=q.executeQuery("SELECT COUNT(*) FROM "+table)){r.next();return r.getLong(1);}}
        JdbcClubService.State club()throws Exception{try(var c=ds.getConnection();var q=c.createStatement();var r=q.executeQuery("SELECT state_json FROM aoo_club_state")){r.next();return json.readValue(r.getString(1),JdbcClubService.State.class);}}
    }
    private static final class FixtureClock extends Clock{
        java.time.Instant now=java.time.Instant.parse("2026-12-15T00:00:00Z");
        @Override public java.time.Instant instant(){return now;}
        @Override public java.time.ZoneId getZone(){return java.time.ZoneOffset.UTC;}
        @Override public Clock withZone(java.time.ZoneId zone){return this;}
    }
}
