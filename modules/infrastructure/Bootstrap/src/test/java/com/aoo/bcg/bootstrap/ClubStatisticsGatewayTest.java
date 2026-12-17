package com.aoo.bcg.bootstrap;

import com.aoo.bcg.common.idempotency.InMemoryIdempotencyStore;
import com.aoo.bcg.common.settlement.JdbcSettlementRepository;
import com.aoo.bcg.common.settlement.SettlementEntry;
import com.aoo.bcg.common.settlement.SettlementExecutor;
import com.aoo.bcg.common.settlement.SettlementResult;
import com.aoo.bcg.gamespi.GameRegistryFactory;
import com.aoo.bcg.gateway.ConnectionIdentity;
import com.aoo.bcg.gateway.GameWebSocketRouter;
import com.aoo.bcg.gateway.GatewayWebSocketFrameHandler;
import com.aoo.bcg.gateway.WebSocketRequestGuard;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import javax.sql.DataSource;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** All principals, timestamps, Hall metadata and records are generated in this test. */
public final class ClubStatisticsGatewayTest {
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    private static final String ACTION = "club.CClubStatisticsReport";
    private static final Clock WS_CLOCK = Clock.fixed(Instant.parse("2026-12-15T04:00:00Z"), ZoneOffset.UTC);
    private static final String BEFORE = "2026-12-13T15:59:59.999Z";
    private static final String AT = "2026-12-13T16:00:00Z";
    private static final String AFTER = "2026-12-14T04:15:00Z";
    private static final String YESTERDAY = "2026-12-13", TODAY = "2026-12-14", EMPTY = "2026-12-15";
    private static final int OWNER = 7001, A = 7011, B = 7012, CAPTAIN = 7013, OTHER = 7051, SUSPENDED = 7052, ADMIN = 7014;
    private static final long ROOM_BEFORE = 740501L, ROOM_AFTER = 740502L, ROOM_FOREIGN = 740503L;
    private static final AtomicLong REQUESTS = new AtomicLong();

    @Test void realDurableWritesReachAuthenticatedGatewayAcrossTwoDatesAndEmpty() throws Exception {
        var f = new Fixture(); f.standard();
        JsonNode yesterday = body(f.query(OWNER, request("matches", YESTERDAY)));
        assertEquals(1, yesterday.path("totalRows").asInt()); assertEquals(ROOM_BEFORE, one(yesterday).path("roomId").asLong());
        assertEquals(BEFORE, one(yesterday).path("playedAt").asText());
        assertEquals("1.25", one(yesterday).path("seats").get(0).path("score").asText());
        JsonNode today = body(f.query(OWNER, request("matches", TODAY))); JsonNode room = one(today);
        assertEquals(1, today.path("totalRows").asInt()); assertEquals(ROOM_AFTER, room.path("roomId").asLong());
        assertEquals(AT, room.path("playedAt").asText()); assertEquals(2, room.path("settledRounds").asInt());
        assertEquals("1", room.path("seats").get(0).path("score").asText());
        assertEquals("-1", room.path("seats").get(1).path("score").asText());
        assertTrue(room.path("seats").get(0).path("bigWinner").asBoolean());
        assertFalse(room.path("seats").get(1).path("bigWinner").asBoolean());
        assertEquals("0", today.path("totals").path("totalScore").asText());
        assertEquals(1, today.path("totals").path("distinctMatches").asInt());
        assertEquals(2, today.path("totals").path("participations").asInt());
        JsonNode empty = body(f.query(OWNER, request("matches", EMPTY)));
        assertEquals(0, empty.path("totalRows").asInt()); assertTrue(empty.path("items").isEmpty());
        assertEquals("READY", empty.path("availability").asText());
        assertEquals(1, f.countSql("SELECT COUNT(*) FROM aoo_settlement WHERE business_id='round:740502:2:v1'"));
        assertFalse(room.has("replayCode")); assertFalse(room.has("accessToken"));
        assertFalse(room.path("seats").get(0).path("player").has("accountId"));
    }

    @Test void membersOnlyCurrentClubDecimalFilteringZeroAndScopeRejection() throws Exception {
        var f = new Fixture(); f.standard();
        var r = request("members", TODAY); r.put("displayId", "801101"); r.put("sort", "MATCHES_DESC");
        JsonNode out = body(f.query(ADMIN, r)); JsonNode player = one(out);
        assertEquals("1", player.path("totalScore").asText());
        assertEquals(1, player.path("bigWinners").asInt()); assertEquals(1, player.path("matches").asInt());
        assertEquals("801101", player.path("player").path("displayId").asText());
        assertEquals("83011", player.path("player").path("avatarAssetId").asText());
        assertEquals("1", out.path("totals").path("totalScore").asText());
        assertEquals(1, out.path("totals").path("distinctMatches").asInt());
        r.put("date", YESTERDAY); assertEquals("1.25", one(body(f.query(OWNER, r))).path("totalScore").asText());
        r.put("date", EMPTY); assertEquals("0", one(body(f.query(OWNER, r))).path("totalScore").asText());
        r.put("date", TODAY); r.put("displayId", "805101");
        assertEquals(0, body(f.query(OWNER, r)).path("totalRows").asInt());
        for (int unauthorized : List.of(A, CAPTAIN, OTHER, SUSPENDED)) denied(f.query(unauthorized, request("matches", TODAY)));
        var invalidClub = request("matches", TODAY); invalidClub.put("clubId", 12);
        denied(f.query(OWNER, invalidClub));
        var unknownClub = request("matches", TODAY); unknownClub.put("clubId", 13);
        denied(f.query(OWNER, unknownClub));
        var foreignRoom = request("matches", TODAY); foreignRoom.put("roomId", ROOM_FOREIGN);
        assertEquals(0, body(f.query(OWNER, foreignRoom)).path("totalRows").asInt());
        var forged = request("matches", TODAY); forged.put("actor", OWNER);
        assertNotEquals(0, f.query(CAPTAIN, forged).path("code").asInt());
        var crossScope = request("members", TODAY); crossScope.put("unionId", 901);
        assertNotEquals(0, f.query(OWNER, crossScope).path("code").asInt());
    }

    @Test void sameSearchIdentifierMatchesByRoomOrParticipantOnceBeforePaging() throws Exception {
        var f = new Fixture(); f.standard();
        // A's public ID also happens to be an actual room ID: a room-only hit, a player-only hit,
        // and a both-hit via 740502/B's own ID. Query is a single authorization+pagination transaction.
        f.sql("UPDATE aoo_account_identity SET normalized_value='740504' WHERE account_id="+A);
        f.sql("UPDATE aoo_account_identity SET normalized_value='740502' WHERE account_id="+B);
        f.room(740504,11,"FINISHED",2001,1,List.of(OWNER,CAPTAIN));
        f.persist(740504,1,AFTER,List.of(OWNER,CAPTAIN),30,-30);
        var r=request("matches",TODAY); r.put("searchId","740504");
        var out=body(f.query(OWNER,r)); assertEquals(2,out.path("totalRows").asInt());
        assertEquals(740504, out.path("items").get(0).path("roomId").asLong());
        assertEquals(ROOM_AFTER, out.path("items").get(1).path("roomId").asLong());
        assertEquals(4,out.path("totals").path("participations").asInt());
        r.put("searchId","740502"); out=body(f.query(OWNER,r));
        assertEquals(1,out.path("totalRows").asInt());
        r.put("roomId",ROOM_AFTER); assertNotEquals(0,f.query(OWNER,r).path("code").asInt());
        r.remove("roomId"); r.put("searchId","740503");
        assertEquals(0,body(f.query(OWNER,r)).path("totalRows").asInt());
    }

    @Test void allianceUnavailableIsNotZeroOrCrossCircleAndDateValidationFailsClosed() throws Exception {
        var f = new Fixture(); f.standard();
        var r = request("alliance", TODAY); r.put("unionId", 901);
        var out = body(f.query(OWNER, r));
        assertEquals("UNAVAILABLE", out.path("availability").asText());
        assertEquals("ALLIANCE_REPORT_FACTS_UNAVAILABLE", out.path("reasonCode").asText());
        assertTrue(out.path("totals").isNull()); assertTrue(out.path("totalRows").isNull());
        denied(f.query(ADMIN,r)); denied(f.query(OTHER,r));
        r.put("clubId",12); denied(f.query(OTHER,r));
        r.put("clubId",11); r.put("unionId",902); denied(f.query(OWNER,r));
        assertNotEquals(0, f.query(OWNER,request("matches","2026-02-30")).path("code").asInt());
    }

    @Test void gatewayPagesHaveStableTieBreakAndSameCompleteTotals() throws Exception {
        var f = new Fixture(); f.standard(); f.extraPages();
        var r=request("matches","2026-12-16");
        var page1=body(f.query(OWNER,r)); r.put("page",2); var page2=body(f.query(OWNER,r));
        assertEquals(24,page1.path("totalRows").asInt()); assertEquals(24,page2.path("totalRows").asInt());
        assertTrue(page1.path("hasMore").asBoolean()); assertFalse(page2.path("hasMore").asBoolean());
        assertEquals(20,page1.path("items").size()); assertEquals(4,page2.path("items").size());
        assertEquals(741023,page1.path("items").get(0).path("roomId").asLong());
        assertEquals(741003,page2.path("items").get(0).path("roomId").asLong());
        assertEquals(page1.path("totals"),page2.path("totals"));
        assertEquals(24,page1.path("totals").path("distinctMatches").asInt());
        assertEquals(48,page1.path("totals").path("participations").asInt());
        var members=request("members",TODAY);
        var m1=body(f.query(OWNER,members)); members.put("page",2); var m2=body(f.query(OWNER,members));
        assertEquals(29,m1.path("totalRows").asInt()); assertEquals(20,m1.path("items").size());
        assertEquals(9,m2.path("items").size()); assertEquals(m1.path("totals"),m2.path("totals"));
    }

    private static JsonNode body(JsonNode envelope) {
        assertEquals(0,envelope.path("code").asInt(-1),envelope.toPrettyString());
        return envelope.path("body");
    }

    private static void denied(JsonNode envelope) {
        assertEquals(3007,envelope.path("code").asInt(),envelope.toPrettyString());
        assertTrue(envelope.path("body").isEmpty(),envelope.toPrettyString());
    }

    private static JsonNode one(JsonNode data) {
        assertEquals(1,data.path("items").size(),data.toPrettyString());
        return data.path("items").get(0);
    }

    private static Map<String,Object> request(String view,String day){
        return new LinkedHashMap<>(Map.of("clubId",11,"view",view,"date",day,"page",1));
    }

    static final class Fixture {
        final DataSource source;
        final JdbcHallWebSocketDispatcher dispatch;
        final AtomicLong ids = new AtomicLong(101);
        Fixture() throws SQLException {
            var ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:fixture_report_"+UUID.randomUUID().toString().replace("-","")+";MODE=MySQL;DB_CLOSE_DELAY=-1");
            ds.setUser("sa");
            source=ds;
            sql("CREATE ALIAS JSON_EXTRACT FOR 'com.aoo.bcg.bootstrap.ClubStatisticsGatewayTest.extract'");
            sql("CREATE ALIAS JSON_UNQUOTE FOR 'com.aoo.bcg.bootstrap.ClubStatisticsGatewayTest.unquote'");
            dispatch = new JdbcHallWebSocketDispatcher(source,JSON,WS_CLOCK);
            sql("""
                CREATE TABLE aoo_club_state(club_id BIGINT PRIMARY KEY,state_json VARCHAR(4000),row_version BIGINT NOT NULL,updated_at TIMESTAMP NOT NULL);
                CREATE TABLE aoo_club_member(club_id BIGINT,player_id BIGINT,member_status VARCHAR(16),member_role VARCHAR(16),PRIMARY KEY(club_id,player_id));
                CREATE TABLE aoo_account_identity(account_id BIGINT,identity_type VARCHAR(32),status VARCHAR(16),normalized_value VARCHAR(32),identity_id BIGINT PRIMARY KEY,UNIQUE(identity_type,normalized_value));
                CREATE TABLE player_profile(player_id BIGINT PRIMARY KEY,nickname VARCHAR(100),avatar_asset_id BIGINT);
                CREATE TABLE aoo_hall_room(room_id BIGINT PRIMARY KEY,club_id BIGINT,scope_type VARCHAR(16),game_id BIGINT,play_version VARCHAR(32),state VARCHAR(16),rules_json VARCHAR(1000),club_template_code VARCHAR(32));
                CREATE TABLE aoo_hall_room_member(room_id BIGINT,account_id BIGINT,seat_no INT,PRIMARY KEY(room_id,account_id));
                CREATE TABLE aoo_room_snapshot(room_id BIGINT PRIMARY KEY,play_version VARCHAR(32),state_payload VARCHAR(1000));
                CREATE TABLE aoo_settlement(settlement_id BIGINT PRIMARY KEY,business_id VARCHAR(128) UNIQUE,room_id BIGINT,round_no INT,settlement_version VARCHAR(32),result_payload VARCHAR(5000),created_at TIMESTAMP(3));
                CREATE TABLE aoo_settlement_score(settlement_id BIGINT,player_id BIGINT,score_scale INTEGER,score_delta DECIMAL(38,9),score_after DECIMAL(38,9),multiplier DECIMAL(38,9),score_reason VARCHAR(16),calculation_hash VARCHAR(128),created_at TIMESTAMP(3),PRIMARY KEY(settlement_id,player_id))
                """);
            fixtureClub(11,OWNER, Map.of(""+OWNER,"OWNER",""+A,"MEMBER",""+B,"MEMBER",""+CAPTAIN,"MEMBER",""+ADMIN,"ADMIN"));
            fixtureClub(12,OWNER, Map.of(""+OTHER,"OWNER",""+SUSPENDED,"MEMBER"));
            int[] members={OWNER,A,B,CAPTAIN,ADMIN,OTHER,SUSPENDED};
            String[] displays={"800001","801101","801102","801103","801104","805101","805102"};
            int[] clubs={11,11,11,11,11,12,11};
            String[] roles={"OWNER","MEMBER","MEMBER","MEMBER","ADMIN","OWNER","ADMIN"};
            for(int i=0;i<members.length;i++){
                int p=members[i];
                sql("INSERT INTO aoo_club_member VALUES("+clubs[i]+","+p+",'"+(p==SUSPENDED?"SUSPENDED":"ACTIVE")+"','"+roles[i]+"')");
                sql("INSERT INTO aoo_account_identity VALUES("+p+",'DISPLAY_ID','ACTIVE','"+displays[i]+"',"+p+")");
                sql("INSERT INTO player_profile VALUES("+p+",'fixture-"+displays[i]+"',"+(76000+p)+")");
            }
        }
        void fixtureClub(int club,int unionOwner,Map<String,String> members)throws SQLException{
            String state="{\"id\":"+club+",\"name\":\"隔离圈\",\"status\":\"ACTIVE\",\"members\":"
                    +toJson(members)+",\"settings\":{\"unionId\":901,\"unionOwnerClubId\":11,\"unionOwnerId\":"+unionOwner
                    +"},\"memberExtras\":{},\"templates\":[],\"tables\":[],\"invites\":[],\"records\":[],\"ledger\":[],"
                    +"\"applications\":[],\"groupings\":[],\"roomBans\":{},\"viewedRooms\":[]}";
            try(var c=source.getConnection();var s=c.prepareStatement(
                "INSERT INTO aoo_club_state VALUES(?,?,0,CURRENT_TIMESTAMP)")){
                s.setInt(1,club);s.setString(2,state);s.executeUpdate();
            }
        }
        void sql(String value)throws SQLException{try(var c=source.getConnection();var s=c.createStatement()){s.execute(value);}}
        int countSql(String value)throws SQLException{try(var c=source.getConnection();var s=c.createStatement();var r=s.executeQuery(value)){r.next();return r.getInt(1);}}
        void room(long id,int club,String status,int game,int rounds,List<Integer> players)throws SQLException{
            sql("INSERT INTO aoo_hall_room VALUES("+id+","+club+",'CLUB',"+game+",'v1','"+status
                    +"','{\"playerCount\":"+players.size()+",\"roundCount\":"+rounds+",\"scoreScale\":100}','fixture-a')");
            for(int i=0;i<players.size();i++)sql("INSERT INTO aoo_hall_room_member VALUES("+id+","+players.get(i)+","+i+")");
        }
        void persist(long room,int round,String stamp,List<Integer> players,long... values){
            Clock writeClock=Clock.fixed(Instant.parse(stamp),ZoneOffset.UTC);
            JDBCWriter writer=new JDBCWriter(source,ids,writeClock);
            var seats=new java.util.ArrayList<SettlementEntry>();
            for(int i=0;i<players.size();i++)seats.add(new SettlementEntry(players.get(i),values[i],Map.of("game",values[i])));
            var result=new SettlementResult(room,round,"v1",List.copyOf(seats));
            assertEquals(result,writer.durable.persist(result));
        }
        void extraPages() throws SQLException {
            for(int i=0;i<24;i++){
                int player=7200+i;
                sql("INSERT INTO aoo_club_member VALUES(11,"+player+",'ACTIVE','MEMBER')");
                sql("INSERT INTO aoo_account_identity VALUES("+player+",'DISPLAY_ID','ACTIVE','802"+(100+i)+"',"+player+")");
                sql("INSERT INTO player_profile VALUES("+player+",'fixture-page-"+i+"',"+(88000+i)+")");
            }
            for(int i=0;i<24;i++){
                long id=741000+i;
                room(id,11,"FINISHED",2001,1,List.of(A,B));
                persist(id,1,"2026-12-16T04:00:00Z",List.of(A,B),i+1,-i-1);
            }
        }
        void standard()throws SQLException{
            room(ROOM_BEFORE,11,"FINISHED",1001,1,List.of(A,B));
            room(ROOM_AFTER,11,"FINISHED",1001,2,List.of(A,B));
            room(ROOM_FOREIGN,12,"FINISHED",2001,1,List.of(OTHER,SUSPENDED));
            persist(ROOM_BEFORE,1,BEFORE,List.of(A,B),125,-125);
            persist(ROOM_AFTER,1,BEFORE,List.of(A,B),25,-25);
            persist(ROOM_AFTER,2,AT,List.of(A,B),75,-75);
            persist(ROOM_AFTER,2,AFTER,List.of(A,B),75,-75); // retry may not change the original timestamp
            persist(ROOM_FOREIGN,1,AFTER,List.of(OTHER,SUSPENDED),901,-901);
            sql("INSERT INTO aoo_settlement(settlement_id,business_id,room_id,round_no,settlement_version,result_payload,created_at) VALUES(999,'final:740502:v1',740502,2,'v1','{}','2026-12-14 18:15:00')");
            sql("INSERT INTO aoo_settlement_score(settlement_id,player_id,score_delta,score_reason) VALUES(999,"+A+",10000,'ROUND'),(999,"+B+",-10000,'ROUND')");
        }
        JsonNode query(int actor,Map<String,Object> body)throws Exception{
            return gateway(actor,body);
        }
        JsonNode gateway(int actor, Map<String,Object> payload)throws Exception{
            var runtimeRouter=new GameWebSocketRouter(GameRegistryFactory.compatibility(),
                    id->{throw new AssertionError("report may not query game room authority");},
                    new WebSocketRequestGuard(WS_CLOCK,Duration.ofSeconds(30)),new InMemoryIdempotencyStore<>(WS_CLOCK),Duration.ofHours(24));
            var identity=new ConnectionIdentity(actor,"fixture-device","https://fixture.invalid","fixture-page");
            var handler = new GatewayWebSocketFrameHandler(identity,runtimeRouter,
                    (principal,frame)->{throw new AssertionError("report may not bind a room session");},
                    GatewayWebSocketFrameHandler.BroadcastSink.none(),dispatch,JSON,WS_CLOCK);
            var channel = new EmbeddedChannel(handler);
            try{
                String rid="fixture-"+REQUESTS.incrementAndGet();
                String request=toJson(Map.of("protocolVersion","2.0","msgId","club.dispatch","kind","req","requestId",rid,"seq",1,
                   "traceId",rid,"timestamp",WS_CLOCK.millis(),"body",Map.of("action",ACTION,"payload",payload)));
                channel.writeInbound(new TextWebSocketFrame(request));
                TextWebSocketFrame result=channel.readOutbound();
                assertNotNull(result);
                try {return JSON.readTree(result.text());}finally{result.release();}
            } finally {channel.finishAndReleaseAll();}
        }
    }

    private static final class JDBCWriter {
        final DurableGameSettlementService durable;
        JDBCWriter(DataSource source,AtomicLong ids,Clock clock){
            durable=new DurableGameSettlementService(GameRegistryFactory.compatibility(),
                    new SettlementExecutor(new JdbcSettlementRepository(source,JSON,ids::incrementAndGet,clock)));
        }
    }

    private static String toJson(Object value){try{return JSON.writeValueAsString(value);}catch(Exception e){throw new AssertionError(e);}}
    public static String extract(String source,String path)throws Exception{
        if(source==null)return null;
        var node=JSON.readTree(source);
        for(String part:path.substring(2).split("\\.")){node=node.path(part);}
        return node.isMissingNode()?null:node.toString();
    }
    public static String unquote(String value)throws Exception{
        if(value==null)return null;
        var n=JSON.readTree(value);return n.isTextual()?n.asText():n.toString();
    }
}
