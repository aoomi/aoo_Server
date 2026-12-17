package com.aoo.bcg.lobby;

import static com.aoo.bcg.lobby.RoomOnboardingStore.Operation.*;
import static org.junit.jupiter.api.Assertions.*;

import com.aoo.bcg.gamespi.GameCommandRequest;
import com.aoo.bcg.hall.http.HallError;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.h2.jdbcx.JdbcDataSource;
import org.h2.tools.RunScript;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

final class RoomOnboardingStoreTest {
    static final String RULES="open_room_rules", DISSOLVE="room_dissolve";
    static final Instant CUT=Instant.parse("2027-01-01T00:00:00Z");
    final ObjectMapper json=new ObjectMapper();
    final JdbcDataSource source=new JdbcDataSource();
    final MutableClock clock=new MutableClock();
    RoomOnboardingStore store;

    @BeforeEach void setup() throws Exception {
        source.setURL("jdbc:h2:mem:onboarding-"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=5000");
        exec("""
                CREATE TABLE aoo_account(account_id BIGINT PRIMARY KEY,created_at TIMESTAMP(3),auth_generation BIGINT DEFAULT 0,banned_until TIMESTAMP(3));
                CREATE TABLE aoo_account_session(session_id VARCHAR(40),account_id BIGINT,access_hash CHAR(64),
                    access_expires_at TIMESTAMP(3),auth_generation BIGINT,revoked_at TIMESTAMP(3));
                CREATE TABLE aoo_account_audit(account_id BIGINT,action_name VARCHAR(64),occurred_at TIMESTAMP(3));
                CREATE TABLE aoo_hall_room(room_id BIGINT PRIMARY KEY,game_id BIGINT,play_version VARCHAR(64),state VARCHAR(16));
                CREATE TABLE aoo_hall_room_member(room_id BIGINT,account_id BIGINT,seat_no INT,status VARCHAR(16),PRIMARY KEY(room_id,account_id));
                CREATE TABLE aoo_room_runtime_identity_authority(room_id BIGINT PRIMARY KEY,room_instance_id VARCHAR(128),
                    lifecycle_epoch BIGINT,fencing_token BIGINT,state_version BIGINT,lifecycle_state VARCHAR(16));
                CREATE TABLE aoo_room_authority_route(room_id BIGINT PRIMARY KEY,game_id BIGINT,play_version VARCHAR(64),
                    fencing_token BIGINT,lifecycle_state VARCHAR(16),lease_expires_at TIMESTAMP(3));
                CREATE TABLE aoo_room_snapshot(room_id BIGINT PRIMARY KEY,game_id BIGINT,play_version VARCHAR(64),
                    fencing_token BIGINT,last_event_sequence BIGINT,state_payload VARCHAR(8192))
                """);
        Path path=Path.of("database/migrations/V20261214_02__first_room_onboarding.sql");
        if(!Files.exists(path))path=Path.of("../../../").resolve(path);
        try(var c=source.getConnection();var sql=Files.newBufferedReader(path)){RunScript.execute(c,sql);}
        store=new RoomOnboardingStore(source,json,clock);
    }

    @Test void migrationIsInertAndPriorOrUnprovenRegistrationStaysExcluded() throws Exception {
        account(101,-1,true);account(102,4,false);account(103,5,true);
        room(901,1001,101,102,103);record(103,901);
        assertFalse(granted(claim(103,901,RULES)));
        activate();
        for(int id=101;id<=103;id++)record(id,901);
        assertFalse(granted(claim(101,901,RULES)));assertFalse(granted(claim(102,901,RULES)));
        assertTrue(granted(claim(103,901,RULES)));assertEquals(1,count("aoo_room_onboarding_first"));
        exec("DROP TABLE aoo_room_onboarding_rollout");
        assertDoesNotThrow(()->record(103,901));
        assertFalse(granted(claim(103,901,DISSOLVE)));
    }

    @Test void provisionalDeniedSpectatorAndUnfencedSnapshotCannotPin() throws Exception {
        activate();account(101,5,true);room(901,1001,101);
        exec("UPDATE aoo_hall_room SET state='CREATING'");record(101,901);
        exec("UPDATE aoo_hall_room SET state='OPEN'; UPDATE aoo_hall_room_member SET status='JOINING'");record(101,901);
        exec("UPDATE aoo_hall_room_member SET status='JOINED'");
        snapshot(901,Map.of("players",Map.of("0",404),"spectators",Map.of("1",101),"phase","WAITING"));record(101,901);
        snapshot(901,state(Map.of(0,101L)));
        exec("UPDATE aoo_room_snapshot SET fencing_token=5");record(101,901);
        assertFalse(granted(claim(101,901,RULES)));assertEquals(0,count("aoo_room_onboarding_first"));
    }

    @Test void acknowledgementIsExplicitIndependentAccountWideAndNeverMovesWithSecondGame() throws Exception {
        activate();account(101,5,true);account(102,6,true);
        room(901,1001,101,102);record(101,901);record(102,901);
        String one=token(claim(101,901,RULES));
        assertFalse(granted(claim(101,901,RULES)));
        assertFalse(ack(102,901,RULES,one));assertFalse(ack(101,901,DISSOLVE,one));
        assertTrue(ack(101,901,RULES,one));assertTrue(ack(101,901,RULES,one));
        assertTrue(granted(claim(102,901,RULES)));
        assertTrue(ack(101,901,DISSOLVE,token(claim(101,901,DISSOLVE))));
        assertFalse(granted(claim(101,901,DISSOLVE)));
        leave(101,901);room(902,2001,101);record(101,902);
        assertFalse(granted(claim(101,902,RULES)));assertFalse(granted(claim(101,902,DISSOLVE)));
        assertFalse(granted(claim(101,991,RULES)));
    }

    @Test void closeFailureAndLeaseExpiryNeverAcknowledge() throws Exception {
        activate();account(101,5,true);room(901,1001,101);record(101,901);
        String first=token(claim(101,901,RULES));assertTrue(release(101,901,RULES,first));
        assertFalse(ack(101,901,RULES,first));
        String second=token(claim(101,901,RULES));assertNotEquals(first,second);
        clock.add(121);String third=token(claim(101,901,RULES));
        assertFalse(ack(101,901,RULES,second));assertFalse(release(101,901,RULES,second));
        assertEquals(0,count("aoo_room_onboarding_hint WHERE acknowledged_at IS NOT NULL"));
        clock.add(121);assertTrue(ack(101,901,RULES,third));
    }

    @Test void reconnectKeepsPermitButRealLeaveAndReenterDoNotRestoreTheHint() throws Exception {
        activate();account(101,5,true);room(901,1001,101);record(101,901);
        String permit=token(claim(101,901,RULES));
        exec("UPDATE aoo_room_authority_route SET fencing_token=2; UPDATE aoo_room_runtime_identity_authority SET fencing_token=2,state_version=4; UPDATE aoo_room_snapshot SET fencing_token=2,last_event_sequence=4");
        assertTrue(ack(101,901,RULES,permit));
        String pending=token(claim(101,901,DISSOLVE));
        leave(101,901);assertFalse(ack(101,901,DISSOLVE,pending));
        exec("UPDATE aoo_hall_room_member SET status='JOINED'");record(101,901);
        assertFalse(granted(claim(101,901,DISSOLVE)));
        assertEquals(1,count("aoo_room_onboarding_hint WHERE acknowledged_at IS NOT NULL"));
    }

    @Test void onlyCommittedNativeChairPinsAndStandConsumesNoAcknowledgement() throws Exception {
        activate();account(101,5,true);room(901,2999,101);
        var sitting=state(Map.of(2,101L));var standing=state(Map.of());snapshot(901,standing);
        nativeSeat("poker.chengdu2999.sit_req",sitting);
        assertEquals(0,count("aoo_room_onboarding_first"));
        snapshot(901,sitting);nativeSeat("poker.chengdu2999.sit_req",sitting);
        assertTrue(granted(claim(101,901,RULES))); // Chair 2; Hall reservation seat 0 is not authority.
        snapshot(901,standing);nativeSeat("poker.chengdu2999.stand_req",standing);
        snapshot(901,sitting);nativeSeat("poker.chengdu2999.sit_req",sitting);
        assertFalse(granted(claim(101,901,DISSOLVE)));
        assertEquals(0,count("aoo_room_onboarding_hint WHERE acknowledged_at IS NOT NULL"));
    }

    @Test void transactionFailureRollsBackSeatAndReleaseAndRoomIdentityCannotBeReused() throws Exception {
        activate();account(101,5,true);room(901,1001,101);
        try(var c=source.getConnection()) {
            c.setAutoCommit(false);RoomOnboardingStore.recordSeat(c,json,101,901,clock.instant());c.rollback();
        }
        assertFalse(granted(claim(101,901,RULES)));record(101,901);
        try(var c=source.getConnection()) {
            c.setAutoCommit(false);RoomOnboardingStore.endSeat(c,101,901,clock.instant());c.rollback();
        }
        assertTrue(granted(claim(101,901,RULES)));
        exec("UPDATE aoo_room_runtime_identity_authority SET room_instance_id='replacement',lifecycle_epoch=2");
        assertFalse(granted(claim(101,901,DISSOLVE)));
    }

    @Test void concurrentDevicesOnlyOnePermitEachAndOnlyThePermitCanAcknowledge() throws Exception {
        activate();account(101,5,true);room(901,1001,101);record(101,901);
        try(var pool=Executors.newFixedThreadPool(2)) {
            CountDownLatch gate=new CountDownLatch(1);
            var a=pool.submit(()->{gate.await();return claim(101,901,RULES);});
            var b=pool.submit(()->{gate.await();return claim(101,901,RULES);});
            gate.countDown();
            var first=a.get(6,TimeUnit.SECONDS);var second=b.get(6,TimeUnit.SECONDS);
            assertNotEquals(granted(first),granted(second));
            assertTrue(ack(101,901,RULES,token(granted(first)?first:second)));
            assertFalse(granted(claim(101,901,RULES)));
        }
    }

    @Test void payloadDoesNotAcceptCallerIdentityOrUnknownHint() {
        assertThrows(HallError.class,()->claim(101,901,"unknown"));
        assertThrows(HallError.class,()->store.handle(101,901,CLAIM,Map.of("key",RULES,"accountId",102)));
        assertThrows(HallError.class,()->ack(101,901,RULES,"invalid"));
    }

    @Test void realHallRouteRequiresBearerAndUsesExplicitAcknowledgementOnly() throws Exception {
        activate();account(101,5,true);account(102,6,true);room(901,1001,101,102);record(101,901);record(102,901);
        for(int account : new int[]{101,102}) {
            String token="fixture-bearer-"+account;
            String hash=HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            try(var c=source.getConnection();var q=c.prepareStatement("INSERT INTO aoo_account_session VALUES(?,?,?,?,0,NULL)")){
                q.setString(1,"test-"+account);q.setInt(2,account);q.setString(3,hash);
                q.setTimestamp(4,Timestamp.from(Instant.now().plusSeconds(600)));q.executeUpdate();
            }
        }
        var repository=new JdbcLobbyRepository(source,json,clock,new LobbyMembershipAuthorityPort(){
            public Map<String,Object> join(long r,long a,int s,String v,String i,String t,Map<String,Object> p){throw new AssertionError("claim cannot join");}
            public Map<String,Object> leave(long r,long a,String v,String i,String t,Map<String,Object> p){throw new AssertionError("claim cannot leave");}
        });
        var saga=new LobbyRoomCreateSaga(new LobbyRoomCreateSagaStore(source,json),new LobbyRoomCreateSaga.BillingPort(){
            public void reserve(LobbyRoomCreateSaga.Command c){throw new AssertionError("claim cannot bill");}
            public void confirm(LobbyRoomCreateSaga.Command c){throw new AssertionError("claim cannot bill");}
            public void release(LobbyRoomCreateSaga.Command c){throw new AssertionError("claim cannot bill");}
        },new LobbyRoomCreateSaga.RoomPort(){
            public void register(LobbyRoomCreateSaga.Command c){throw new AssertionError("claim cannot create");}
            public Map<String,Object> confirm(LobbyRoomCreateSaga.Command c,long v){throw new AssertionError("claim cannot confirm a room");}
            public void remove(LobbyRoomCreateSaga.Command c){throw new AssertionError("claim cannot remove a room");}
        }, c->c,new LobbyRoomCreateSaga.AuthorityPort(){
            public Map<String,Object> create(LobbyRoomCreateSaga.Command c){throw new AssertionError("claim cannot mutate authority");}
            public Map<String,Object> recover(LobbyRoomCreateSaga.Command c){throw new AssertionError("claim cannot mutate authority");}
            public Map<String,Object> destroy(LobbyRoomCreateSaga.Command c,Map<String,Object> l){throw new AssertionError("claim cannot mutate authority");}
        });
        var server=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
        LobbyHttpRoutes.mount(server,repository,new LobbyRequestAuthenticator(source,clock),json,saga,
                new core.replay.RecordReplayQueryService(source,json),
                new core.replay.ReplayCodeService(new core.replay.JdbcReplayCodeRepository(source)),"test-internal-secret-0000000000000000");
        server.start();
        try(var client=java.net.http.HttpClient.newHttpClient()){
            int port=server.getAddress().getPort();
            var noAuth=post(client,port,"claim",null,Map.of("key",RULES));
            assertEquals(401,noAuth.statusCode());
            assertEquals(400,post(client,port,"claim","fixture-bearer-101",Map.of("key",RULES,"accountId",102)).statusCode());
            var granted=json.readTree(post(client,port,"claim","fixture-bearer-101",Map.of("key",RULES)).body()).path("data");
            assertTrue(granted.path("granted").asBoolean());
            assertEquals("false",json.readTree(post(client,port,"acknowledge","fixture-bearer-102",
                    Map.of("key",RULES,"token",granted.path("token").asText())).body()).path("data").path("acknowledged").asText());
            assertEquals(0,count("aoo_room_onboarding_hint WHERE acknowledged_at IS NOT NULL"));
            var done=post(client,port,"acknowledge","fixture-bearer-101",Map.of("key",RULES,"token",granted.path("token").asText()));
            assertEquals(200,done.statusCode());assertTrue(json.readTree(done.body()).path("data").path("acknowledged").asBoolean());
            assertFalse(json.readTree(post(client,port,"claim","fixture-bearer-101",Map.of("key",RULES)).body()).path("data").path("granted").asBoolean());
        } finally {server.stop(0);}
    }

    private java.net.http.HttpResponse<String> post(java.net.http.HttpClient client,int port,String operation,String bearer,
            Map<String,Object> body) throws Exception {
        var path="http://127.0.0.1:"+port+"/api/v2/hall/rooms/901/onboarding/"+operation;
        var request=java.net.http.HttpRequest.newBuilder(java.net.URI.create(path)).timeout(Duration.ofSeconds(4))
                .header("Content-Type","application/json").POST(java.net.http.HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        if(bearer!=null)request.header("Authorization","Bearer "+bearer);
        return client.send(request.build(),java.net.http.HttpResponse.BodyHandlers.ofString());
    }

    private void nativeSeat(String message,Map<String,Object> state) throws SQLException {
        try(var c=source.getConnection()) {
            c.setAutoCommit(false);
            RoomOnboardingStore.committedNativeSeat(c,json,new GameCommandRequest(message,"req",4L,901L,0,
                    "test","101",-1,Map.of()),state,clock.instant());
            c.commit();
        }
    }
    private static Map<String,Object> state(Map<Integer,Long> players){return Map.of("players",players,"phase","WAITING");}
    private void activate() throws SQLException {
        try(var c=source.getConnection();var q=c.prepareStatement("UPDATE aoo_room_onboarding_rollout SET activated_at=?")){
            q.setTimestamp(1,Timestamp.from(CUT));q.executeUpdate();
        }
    }
    private void account(long id,long relative,boolean registered) throws SQLException {
        try(var c=source.getConnection();var q=c.prepareStatement("INSERT INTO aoo_account(account_id,created_at) VALUES (?,?)")){
            q.setLong(1,id);q.setTimestamp(2,Timestamp.from(CUT.plusSeconds(relative)));q.executeUpdate();
            if(registered)try(var e=c.prepareStatement("INSERT INTO aoo_account_audit VALUES (?,'ACCOUNT_REGISTERED',?)")){
                e.setLong(1,id);e.setTimestamp(2,Timestamp.from(CUT.plusSeconds(relative)));e.executeUpdate();
            }
        }
    }
    private void room(long id,long game,long... accounts) throws Exception {
        exec("INSERT INTO aoo_hall_room VALUES ("+id+","+game+",'test','OPEN')"
                +"; INSERT INTO aoo_room_runtime_identity_authority VALUES ("+id+",'room-"+id+"',1,1,3,'ACTIVE')"
                +"; INSERT INTO aoo_room_authority_route VALUES ("+id+","+game+",'test',1,'ACTIVE',TIMESTAMP '2027-01-02 00:00:00')"
                +"; INSERT INTO aoo_room_snapshot VALUES ("+id+","+game+",'test',1,3,'{}')");
        Map<Integer,Long> players=new LinkedHashMap<>();
        for(int s=0;s<accounts.length;s++){
            players.put(s,accounts[s]);exec("INSERT INTO aoo_hall_room_member VALUES("+id+","+accounts[s]+","+s+",'JOINED')");
        }
        snapshot(id,state(players));
    }
    private void snapshot(long room,Map<String,Object> state) throws Exception {
        try(var c=source.getConnection();var q=c.prepareStatement("UPDATE aoo_room_snapshot SET state_payload=? WHERE room_id=?")){
            q.setString(1,json.writeValueAsString(state));q.setLong(2,room);q.executeUpdate();
        }
    }
    private void record(long account,long room) throws SQLException {
        try(var c=source.getConnection()){
            c.setAutoCommit(false);RoomOnboardingStore.recordSeat(c,json,account,room,clock.instant());c.commit();
        }
    }
    private void leave(long account,long room) throws SQLException {
        try(var c=source.getConnection();var q=c.prepareStatement("UPDATE aoo_hall_room_member SET status='LEFT' WHERE room_id=? AND account_id=?")){
            c.setAutoCommit(false);q.setLong(1,room);q.setLong(2,account);q.executeUpdate();
            RoomOnboardingStore.endSeat(c,account,room,clock.instant());c.commit();
        }
    }
    private Map<String,Object> claim(long a,long r,String k){return store.handle(a,r,CLAIM,Map.of("key",k));}
    private boolean ack(long a,long r,String k,String t){return Boolean.TRUE.equals(store.handle(a,r,ACKNOWLEDGE,Map.of("key",k,"token",t)).get("acknowledged"));}
    private boolean release(long a,long r,String k,String t){return Boolean.TRUE.equals(store.handle(a,r,RELEASE,Map.of("key",k,"token",t)).get("released"));}
    private static boolean granted(Map<String,Object> p){return Boolean.TRUE.equals(p.get("granted"));}
    private static String token(Map<String,Object> p){assertTrue(granted(p));return (String)p.get("token");}
    private int count(String table) throws SQLException{
        try(var c=source.getConnection();var q=c.createStatement();var r=q.executeQuery("SELECT COUNT(*) FROM "+table)){
            r.next();return r.getInt(1);
        }
    }
    private void exec(String sql)throws SQLException{try(var c=source.getConnection()){RunScript.execute(c,new StringReader(sql));}}
    static final class MutableClock extends Clock{
        volatile Instant now=CUT.plusSeconds(10);
        public ZoneId getZone(){return ZoneOffset.UTC;}
        public Clock withZone(ZoneId z){return this;}
        public Instant instant(){return now;}
        void add(long s){now=now.plusSeconds(s);}
    }
}
