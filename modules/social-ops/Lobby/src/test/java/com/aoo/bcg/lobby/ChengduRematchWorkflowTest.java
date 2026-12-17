package com.aoo.bcg.lobby;

import com.aoo.bcg.hall.http.HallError;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ChengduRematchWorkflowTest {
    private static final long SOURCE=105026,TARGET=205026;
    private static final ChengduRematchPolicy.Viewer A=new ChengduRematchPolicy.Viewer(100,"session-A");
    private static final ChengduRematchPolicy.Viewer B=new ChengduRematchPolicy.Viewer(101,"session-B");
    private static final ChengduRematchPolicy.Origin ORIGIN=new ChengduRematchPolicy.Origin(
            new LobbyRoomCreateSaga.Scope("CLUB",33,"template-33"),7);

    private static final class TestClock extends Clock {
        Instant now=Instant.now();
        @Override public ZoneId getZone(){return ZoneOffset.UTC;}
        @Override public Clock withZone(ZoneId zone){return this;}
        @Override public Instant instant(){return now;}
    }

    private static final class Fixture implements ChengduRematchWorkflow.Authority {
        final ChengduRematchSourceReaderTest.Fixture source;
        final ChengduRematchPolicy.Origin origin;
        final TestClock clock=new TestClock();
        final ChengduRematchLeaseStore leases=new ChengduRematchLeaseStore();
        final Set<String> ready=ConcurrentHashMap.newKeySet();
        final Set<String> exited=ConcurrentHashMap.newKeySet();
        final AtomicInteger bills=new AtomicInteger();
        final AtomicInteger closes=new AtomicInteger();
        final AtomicInteger joins=new AtomicInteger();
        final LobbyRoomCreateSaga saga;
        final ChengduRematchWorkflow workflow;

        Fixture() throws Exception{this(false);}
        Fixture(boolean personal) throws Exception{
            source=new ChengduRematchSourceReaderTest.Fixture(personal);
            origin=personal?new ChengduRematchPolicy.Origin(LobbyRoomCreateSaga.Scope.parse(null),0):ORIGIN;
            Path migration=Path.of("database/migrations/V20261211_01__chengdu_rematch_intent_and_reservations.sql").toAbsolutePath();
            if(!Files.isRegularFile(migration)){
                Path current=Path.of("").toAbsolutePath();
                while(current!=null&&!Files.isRegularFile(current.resolve("database/migrations/V20261211_01__chengdu_rematch_intent_and_reservations.sql")))current=current.getParent();
                assertNotNull(current);
                migration=current.resolve("database/migrations/V20261211_01__chengdu_rematch_intent_and_reservations.sql");
            }
            String sql=Files.readString(migration).replace(" ENGINE=InnoDB","");
            for(String statement:sql.split(";"))if(!statement.isBlank())source.sql(statement);
            source.sql("ALTER TABLE aoo_hall_room ADD state VARCHAR DEFAULT 'OPEN'");
            source.sql("CREATE TABLE aoo_hall_room_member(room_id BIGINT,account_id BIGINT,status VARCHAR,seat_no INTEGER,PRIMARY KEY(room_id,account_id))");
            if(personal){
                source.sql("CREATE TABLE aoo_room_authority_route(room_id BIGINT PRIMARY KEY,game_id INT,play_version VARCHAR,fencing_token BIGINT,lifecycle_state VARCHAR)");
                source.sql("INSERT INTO aoo_room_authority_route VALUES(105026,1000,'mahjong1000-v1.0.0',27,'ACTIVE')");
            }
            extra(c->{leases.captureOrigin(c,SOURCE,origin);return null;});
            saga=new LobbyRoomCreateSaga(source.store,new LobbyRoomCreateSaga.BillingPort(){
                public void reserve(LobbyRoomCreateSaga.Command c){bills.incrementAndGet();}
                public void confirm(LobbyRoomCreateSaga.Command c){assertEquals(1,bills.get());}
                public void release(LobbyRoomCreateSaga.Command c){fail("no real compensation");}
            },new LobbyRoomCreateSaga.RoomPort(){
                public void register(LobbyRoomCreateSaga.Command c){
                    must(()->extra(tx->{
                        try(var put=tx.prepareStatement("INSERT INTO aoo_hall_room VALUES (205026,1000,'mahjong1000-v1.0.0','CN-51-01',2,3,?,'CLUB',33,'template-33','OPEN')")){
                            put.setLong(1,c.accountId());put.executeUpdate();
                        }
                        try(var put=tx.prepareStatement("INSERT INTO aoo_hall_room_member(room_id,account_id,status,seat_no) VALUES(205026,?,'JOINED',0)")){
                            put.setLong(1,c.accountId());put.executeUpdate();
                        }
                        if(personal)try(var update=tx.createStatement()){
                            update.execute("UPDATE aoo_hall_room SET scope_type='PERSONAL',club_id=NULL,club_template_code=NULL WHERE room_id=205026");
                        }
                        leases.captureOrigin(tx,TARGET,origin);
                        return null;
                    }));
                }
                public Map<String,Object> confirm(LobbyRoomCreateSaga.Command c,long v){
                    must(()->extra(tx->{
                        leases.lockRoom(tx,TARGET);
                        leases.lockTargetBeforeOpen(tx,c.requestId(),c.accountId(),c.roomId());
                        assertCode("HALL_REMATCH_PENDING",()->ChengduRematchAdmission.guard(tx,TARGET,888,"normal-join",false,true,2,clock.instant()));
                        return null;
                    }));
                    return Map.of("roomId",TARGET);
                }
                public void remove(LobbyRoomCreateSaga.Command c){fail("no fixture removal");}
            },c->{throw new AssertionError("normalized source must never be sent back through public normalizer");},
            new LobbyRoomCreateSaga.AuthorityPort(){
                public Map<String,Object> create(LobbyRoomCreateSaga.Command c){
                    assertEquals(TARGET,c.roomId());
                    assertEquals(origin.scope(),c.scope());
                    return Map.of("roomId",TARGET,"gameId",1000,"playVersion","mahjong1000-v1.0.0","fencingToken",4);
                }
                public Map<String,Object> recover(LobbyRoomCreateSaga.Command c){return create(c);}
                public Map<String,Object> destroy(LobbyRoomCreateSaga.Command c,Map<String,Object> lease){fail("unexpected destroy");return Map.of();}
            });
            workflow=new ChengduRematchWorkflow(source.ds,clock,source.reader,this);
        }

        @Override public Authorization authorizeCreate(java.sql.Connection c,ChengduRematchPolicy.Source p,ChengduRematchPolicy.Viewer actor){
            return new Authorization(origin,source.revision,true);
        }
        @Override public boolean authorizePresence(java.sql.Connection c,ChengduRematchPolicy.Source p,ChengduRematchPolicy.Viewer actor){
            return actor.equals(A)||actor.equals(B);
        }
        @Override public void create(ChengduRematchPolicy.Plan p,ChengduRematchPolicy.Viewer actor,Map<String,Object> input){
            saga.createVerifiedChengduContinuation(p,TARGET,input,"fixture-continuation");
        }
        @Override public Admission join(long target,long old,ChengduRematchPolicy.Viewer actor,String key,Map<String,Object> input){
            try{return extra(tx->{
                leases.lockRoom(tx,target);
                ChengduRematchAdmission.guard(tx,target,actor.accountId(),key,true,true,2,clock.instant());
                try(var row=tx.prepareStatement("SELECT seat_no FROM aoo_hall_room_member WHERE room_id=? AND account_id=?")){
                    row.setLong(1,target);row.setLong(2,actor.accountId());
                    try(var found=row.executeQuery()){if(found.next())return new Admission(target,actor.accountId(),found.getInt(1));}
                }
                try(var insert=tx.prepareStatement("INSERT INTO aoo_hall_room_member(room_id,account_id,status,seat_no) VALUES(?,?,'JOINED',1)")){
                    insert.setLong(1,target);insert.setLong(2,actor.accountId());insert.executeUpdate();joins.incrementAndGet();
                }
                ChengduClubTerminalSeat.joined(tx,target,actor.accountId());
                return new Admission(target,actor.accountId(),1);
            });}catch(RuntimeException e){throw e;}catch(Exception e){throw new IllegalStateException(e);}
        }
        @Override public String armFirstReady(Admission seat,ChengduRematchPolicy.Viewer actor,String key){
            assertEquals(TARGET,seat.room());assertEquals(actor.accountId(),seat.account());ready.add(key);
            return ChengduRematchSocketAuthority.readyId(SOURCE,TARGET,actor.accountId());
        }
        @Override public boolean expireOld(long room,ChengduRematchPolicy.Viewer actor,String key){
            assertEquals(SOURCE,room);assertEquals(B,actor);
            if(exited.add(key))closes.incrementAndGet();return true;
        }
        @FunctionalInterface interface Tx<T>{T use(java.sql.Connection c)throws Exception;}
        <T>T extra(Tx<T> op)throws Exception{
            try(var c=source.ds.getConnection()){
                c.setAutoCommit(false);
                try{T result=op.use(c);c.commit();return result;}catch(Exception e){c.rollback();throw e;}
            }
        }
    }

    private static final long OTHER=305026;

    private static JdbcLobbyRepository actualHallJoin(Fixture f, AtomicInteger admitted,
                                                     java.util.concurrent.atomic.AtomicBoolean reject)throws Exception{
        f.source.sql("ALTER TABLE aoo_hall_room ADD route_endpoint VARCHAR DEFAULT '/fixture'");
        f.source.sql("ALTER TABLE aoo_hall_room ADD rules_json CLOB DEFAULT '{\"playerNum\":2}'");
        f.source.sql("ALTER TABLE aoo_hall_room_member ADD joined_at TIMESTAMP");
        f.source.sql("ALTER TABLE aoo_hall_room_member ADD left_at TIMESTAMP");
        f.source.sql("CREATE TABLE aoo_game_catalog(game_id INT PRIMARY KEY,game_code VARCHAR,display_name VARCHAR)");
        f.source.sql("INSERT INTO aoo_game_catalog VALUES(1000,'mahjong1000',' fixture ')");
        f.source.sql("CREATE TABLE IF NOT EXISTS aoo_room_authority_route(room_id BIGINT PRIMARY KEY,game_id INT,play_version VARCHAR,fencing_token BIGINT,lifecycle_state VARCHAR)");
        f.source.sql("INSERT INTO aoo_room_authority_route VALUES(205026,1000,'mahjong1000-v1.0.0',27,'ACTIVE'),(305026,1000,'mahjong1000-v1.0.0',27,'ACTIVE')");
        f.source.sql("CREATE TABLE aoo_club_member(club_id BIGINT,player_id BIGINT,member_status VARCHAR)");
        f.source.sql("INSERT INTO aoo_club_member VALUES(33,100,'ACTIVE'),(33,101,'ACTIVE'),(33,700,'ACTIVE')");
        f.source.sql("CREATE TABLE aoo_club_state(club_id BIGINT PRIMARY KEY,state_json CLOB)");
        f.source.sql("INSERT INTO aoo_club_state VALUES(33,'{\"id\":33,\"status\":\"ACTIVE\",\"settings\":{}}')");
        f.source.sql("CREATE TABLE aoo_hall_game_ticket(room_id BIGINT,account_id BIGINT)");
        f.source.sql("CREATE TABLE aoo_hall_idempotency(account_id BIGINT,idempotency_key VARCHAR,operation VARCHAR,response_json CLOB,created_at TIMESTAMP,PRIMARY KEY(account_id,idempotency_key))");
        f.source.sql("INSERT INTO aoo_hall_room(room_id,game_id,play_version,classification_region_code,release_id,index_generation,owner_account_id,scope_type,club_id,club_template_code,state) "
                + "VALUES(305026,1000,'mahjong1000-v1.0.0','CN-51-01',2,3,700,'CLUB',33,'template-33','OPEN')");
        f.source.sql("UPDATE aoo_hall_room SET state='DISSOLVED' WHERE room_id=105026");
        return new JdbcLobbyRepository(f.source.ds,f.source.json,f.clock,new LobbyMembershipAuthorityPort(){
            @Override public Map<String,Object> join(long room,long account,int seat,String version,String key,String trace,Map<String,Object> admission){
                if(reject.get())throw new LobbyRoomAuthorityRejected(409,"ROOM_FULL", "fixture full");
                admitted.incrementAndGet();
                return Map.of("roomId",room,"accountId",account,"seatNo",seat);
            }
            @Override public Map<String,Object> leave(long room,long account,String version,String key,String trace,Map<String,Object> identity){
                fail("ordinary entry must not leave or modify an old authority");return Map.of();
            }
        });
    }

    @Test void personalNonOwnerReplayAfterRealHallLeave()throws Exception{
        try(var flag=new InstalledForIsolation()){
            var f=new Fixture(true);
            f.workflow.present(SOURCE,A);f.workflow.present(SOURCE,B);
            f.workflow.continueFrom(SOURCE,A,Map.of());
            var admitted=new AtomicInteger();
            var hall=actualHallJoin(f,admitted,new java.util.concurrent.atomic.AtomicBoolean(false));
            f.source.sql("UPDATE aoo_hall_room SET state='PLAYING' WHERE room_id=105026");
            f.source.sql("INSERT INTO aoo_hall_room_member(room_id,account_id,status,seat_no) VALUES(105026,101,'JOINED',1)");
            f.extra(tx->f.leases.step(tx,SOURCE,B,"RESERVED","JOINING"));
            f.source.sql("CREATE TABLE aoo_account(account_id BIGINT PRIMARY KEY, auth_generation BIGINT, banned_until TIMESTAMP(3))");
            f.source.sql("CREATE TABLE aoo_account_device(account_id BIGINT, device_id VARCHAR,revoked_at TIMESTAMP(3),PRIMARY KEY(account_id,device_id))");
            f.source.sql("CREATE TABLE aoo_account_session(session_id VARCHAR PRIMARY KEY,account_id BIGINT,device_id VARCHAR,auth_generation BIGINT,access_expires_at TIMESTAMP(3),revoked_at TIMESTAMP(3))");
            f.source.sql("INSERT INTO aoo_account VALUES(101,2,NULL)");
            f.source.sql("INSERT INTO aoo_account_device VALUES(101,'d',NULL)");
            f.source.sql("INSERT INTO aoo_account_session VALUES('session-B',101,'d',2,TIMESTAMP '2099-12-12 00:00:00',NULL)");
            f.source.sql("INSERT INTO aoo_account_session VALUES('new-session-B',101,'d',2,TIMESTAMP '2099-12-12 00:00:00',NULL)");
            f.source.sql("CREATE TABLE aoo_connection_generation(user_id VARCHAR,room_id BIGINT,seat_id INTEGER,generation BIGINT,PRIMARY KEY(user_id,room_id,seat_id))");
            f.source.sql("INSERT INTO aoo_connection_generation VALUES('101',105026,1,3)");
            f.source.sql("CREATE TABLE aoo_hall_chengdu_summary_socket(source_room_id BIGINT,account_id BIGINT,session_id VARCHAR,seat_no INT,lifecycle_epoch BIGINT,connection_id VARCHAR,generation BIGINT,expires_at TIMESTAMP,PRIMARY KEY(source_room_id,account_id))");
            var sockets=new ChengduRematchSocketAuthority(f.source.ds,f.clock,f.source.json);
            var socket=new ChengduRematchSocketAuthority.Binding(SOURCE,B.accountId(),B.accountSessionId(),1,"mahjong1000-v1.0.0","original",3);
            assertTrue(sockets.renewSummary(socket));
            var releases=new AtomicInteger();
            var adapter=new ChengduRematchAuthorityAdapter(hall,f.saga,new ChengduRematchAuthorityAdapter.ContinuationAuthority(){
                public boolean currentTemplateAllowed(java.sql.Connection c,ChengduRematchPolicy.Origin o,ChengduRematchPolicy.Viewer v){return false;}
                public boolean currentSummaryConnection(java.sql.Connection c,long r,long e,ChengduRematchPolicy.Viewer v){return false;}
                public boolean releaseTerminalSeat(long room,ChengduRematchPolicy.Viewer actor,String operation){
                    releases.incrementAndGet();
                    return sockets.oldSeatReleased(room,actor);
                }
                public String armFirstReady(ChengduRematchWorkflow.Authority.Admission a,ChengduRematchPolicy.Viewer v,String k){throw new AssertionError();}
            });
            var key=ChengduRematchAdmission.joinKey(SOURCE,B.accountId());
            var initial=adapter.join(TARGET,SOURCE,B,key,Map.of());
            assertEquals(1,initial.seat());
            f.extra(tx->{
                try(var q=tx.createStatement();var rs=q.executeQuery("SELECT m.status,m.left_at,h.state FROM aoo_hall_room_member m JOIN aoo_hall_room h ON h.room_id=m.room_id WHERE m.room_id=105026 AND m.account_id=101")){
                    assertTrue(rs.next());assertEquals("LEFT",rs.getString(1));assertNotNull(rs.getTimestamp(2));assertEquals("PLAYING",rs.getString(3));
                }
                return null;
            });
            assertTrue(sockets.renewSummary(socket));
            assertEquals(initial,adapter.join(TARGET,SOURCE,B,key,Map.of()));
            f.extra(tx->f.leases.step(tx,SOURCE,B,"JOINING","JOINED"));
            assertEquals(initial,adapter.join(TARGET,SOURCE,B,key,Map.of()));
            assertEquals(1,releases.get());
            var otherSocket=new ChengduRematchSocketAuthority.Binding(SOURCE,B.accountId(),"new-session-B",1,
                    "mahjong1000-v1.0.0","replacement",3);
            assertThrows(HallError.class,()->sockets.renewSummary(otherSocket));
            assertThrows(HallError.class,()->adapter.join(TARGET,SOURCE,A,key,Map.of()));
            f.source.sql("UPDATE aoo_hall_idempotency SET operation='LEAVE' WHERE account_id=101");
            assertCode("HALL_IDEMPOTENCY_CONFLICT",()->adapter.join(TARGET,SOURCE,B,key,Map.of()));
            f.source.sql("UPDATE aoo_hall_idempotency SET operation='JOIN' WHERE account_id=101");
            f.source.sql("UPDATE aoo_hall_room_member SET joined_at=TIMESTAMP '2099-01-01 00:00:00' WHERE room_id=205026 AND account_id=101");
            assertCode("HALL_REMATCH_JOIN_MISMATCH",()->adapter.join(TARGET,SOURCE,B,key,Map.of()));
            f.source.sql("UPDATE aoo_hall_room_member SET joined_at=TIMESTAMP '2020-01-01 00:00:00' WHERE room_id=205026 AND account_id=101");
            assertThrows(HallError.class,()->adapter.join(TARGET,SOURCE,new ChengduRematchPolicy.Viewer(101,"another"),key,Map.of()));
            assertThrows(HallError.class,()->adapter.join(OTHER,SOURCE,B,key,Map.of()));
            assertThrows(HallError.class,()->adapter.join(TARGET,SOURCE,B,key+"-different",Map.of()));
            f.source.sql("UPDATE aoo_hall_room_member SET status='LEFT' WHERE room_id=205026 AND account_id=101");
            assertThrows(HallError.class,()->adapter.join(TARGET,SOURCE,B,key,Map.of()));
            assertEquals(1,admitted.get());assertEquals(1,f.bills.get());
        }
    }

    @Test void ordinaryClubClickAfterLeavingUsesItsOwnSoftHoldNotAnothers()throws Exception{
        try(var flag=new InstalledForIsolation()){
            var f=new Fixture();
            f.workflow.present(SOURCE,A);f.workflow.present(SOURCE,B);
            f.workflow.continueFrom(SOURCE,A,Map.of());
            var admitted=new AtomicInteger();
            var hall=actualHallJoin(f,admitted,new java.util.concurrent.atomic.AtomicBoolean(false));
            assertCode("HALL_CLUB_MEMBERSHIP_REQUIRED",()->hall.join(777,"no-club-membership",TARGET,"trace"));
            assertCode("HALL_REMATCH_SEATS_HELD",()->hall.join(700,"other-club-member",TARGET,"trace"));
            assertEquals("RESERVED",f.workflow.status(SOURCE,B).status());
            assertEquals(0,admitted.get());

            var accepted=hall.join(B.accountId(),"normal-selected-desk",TARGET,"trace");
            assertEquals(TARGET,accepted.get("roomId"));
            assertEquals(1,accepted.get("seatNo"));
            assertEquals("EXITED",f.workflow.status(SOURCE,B).status());
            assertEquals(TARGET,((Number)hall.join(B.accountId(),"normal-selected-desk",TARGET,"trace").get("roomId")).longValue());
            assertCode("HALL_IDEMPOTENCY_CONFLICT",()->hall.join(B.accountId(),"normal-selected-desk",OTHER,"trace"));
            assertCode("HALL_ALREADY_IN_ANOTHER_ROOM",()->hall.join(B.accountId(),"cannot-take-two-seats",OTHER,"trace"));
            assertCode("HALL_ROOM_FULL",()->hall.join(700,"now-really-full",TARGET,"trace"));
            assertEquals(1,admitted.get());assertEquals(1,f.bills.get());
            assertEquals("EXITED",f.workflow.continueFrom(SOURCE,B,Map.of()).status());
            var resumed=hall.join(B.accountId(),"same-real-seat-again",TARGET,"trace");
            assertEquals(accepted,resumed);
            assertEquals(2,admitted.get());
            assertEquals(0,f.closes.get());
        }
    }

    @Test void anotherAuthorizedDeskDoesNotWaitAndOnlySuccessDropsOldSoftHold()throws Exception{
        try(var flag=new InstalledForIsolation()){
            var f=new Fixture();
            f.workflow.present(SOURCE,A);f.workflow.present(SOURCE,B);
            f.workflow.continueFrom(SOURCE,A,Map.of());
            var reject=new java.util.concurrent.atomic.AtomicBoolean(true);
            var admitted=new AtomicInteger();
            var hall=actualHallJoin(f,admitted,reject);
            assertCode("HALL_ROOM_FULL",()->hall.join(B.accountId(),"target-authority-full",OTHER,"trace"));
            assertEquals("RESERVED",f.workflow.status(SOURCE,B).status());
            reject.set(false);
            assertEquals(OTHER,hall.join(B.accountId(),"other-open-desk",OTHER,"trace").get("roomId"));
            assertEquals("EXITED",f.workflow.status(SOURCE,B).status());
            assertEquals(TARGET,hall.join(700,"freed-seat-for-club-member",TARGET,"trace").get("roomId"));
            assertEquals(2,admitted.get());assertEquals(1,f.bills.get());
        }
    }

    @Test void stillConfirmingExplicitContinueCannotBeStolenByOrdinaryClick()throws Exception{
        try(var flag=new InstalledForIsolation()){
            var f=new Fixture();
            f.workflow.present(SOURCE,A);f.workflow.present(SOURCE,B);
            f.workflow.continueFrom(SOURCE,A,Map.of());
            var hall=actualHallJoin(f,new AtomicInteger(),new java.util.concurrent.atomic.AtomicBoolean(false));
            f.extra(tx->{leasesLock(f,tx);assertTrue(f.leases.step(tx,SOURCE,B,"RESERVED","JOINING"));return null;});
            assertCode("HALL_REMATCH_JOIN_IN_PROGRESS",()->hall.join(B.accountId(),"race-club-click",TARGET,"trace"));
            f.source.sql("INSERT INTO aoo_hall_room_member(room_id,account_id,status,seat_no) VALUES (205026,101,'JOINING',1)");
            assertCode("HALL_REMATCH_JOIN_IN_PROGRESS",()->hall.join(B.accountId(),"race-while-gateway-receipt-pending",TARGET,"trace"));
            f.source.sql("DELETE FROM aoo_hall_room_member WHERE room_id=205026 AND account_id=101");
            assertCode("HALL_REQUEST_ID_CONFLICT",()->hall.join(B.accountId(),ChengduRematchAdmission.joinKey(SOURCE,B.accountId()),TARGET,"trace"));
            assertEquals(TARGET,f.workflow.continueFrom(SOURCE,B,Map.of()).targetRoom());
            assertEquals("JOINED",f.workflow.status(SOURCE,B).status());
            assertEquals(TARGET,hall.join(B.accountId(),"reconnect-confirmed-seat",TARGET,"trace").get("roomId"));
            assertEquals(1,f.bills.get());
        }
    }

    @Test void approvedDissolveBeforeScoringCreatesOneNewTableAndPreservesTheOtherViewerSeat() throws Exception {
        try (var flag=new InstalledForIsolation()) {
            Fixture f=new Fixture();
            f.source.dissolved("VOTE_APPROVED",1,0,"PLAYING");
            f.workflow.present(SOURCE,A);
            f.workflow.present(SOURCE,B);
            var first=f.workflow.continueFrom(SOURCE,A,Map.of());
            assertEquals("JOINED",first.status());
            assertEquals(TARGET,first.targetRoom());
            assertNotEquals(SOURCE,first.targetRoom());
            assertEquals(first,f.workflow.continueFrom(SOURCE,A,Map.of()));
            assertEquals(1,f.bills.get());
            assertEquals("RESERVED",f.workflow.status(SOURCE,B).status());
            assertEquals(TARGET,f.workflow.continueFrom(SOURCE,B,Map.of()).targetRoom());
            assertEquals(1,f.joins.get());
        }
    }

    private static void hardClubHolds(Fixture f)throws Exception{
        f.source.sql("CREATE TABLE aoo_hall_club_terminal_seat(source_room_id BIGINT,account_id BIGINT,display_room_id BIGINT,"
                +"seat_no SMALLINT,released_at TIMESTAMP,release_kind VARCHAR(12),PRIMARY KEY(source_room_id,account_id))");
        f.source.sql("INSERT INTO aoo_hall_club_terminal_seat(source_room_id,account_id,display_room_id,seat_no)"
                +" VALUES(105026,100,105026,0),(105026,101,105026,1)");
    }

    @Test void dissolveInitiatorCanPresentLateAndJoinTheOneSuccessorAfterThirtySeconds()throws Exception {
        try(var flag=new InstalledForIsolation()){
            for(var reason:java.util.List.of("VOTE_TIMEOUT_APPROVED","VOTE_APPROVED")){
                var f=new Fixture();

                f.source.dissolved(reason,1,0,"PLAYING");
                hardClubHolds(f);
                var http=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
                ChengduRematchHttp.mount(http,e->{
                    var viewer=switch(e.getRequestHeaders().getFirst("Authorization")){
                        case "creator-continues-first"->B;
                        case "dissolve-initiator-late"->A;
                        case "other-session"->new ChengduRematchPolicy.Viewer(A.accountId(),"wrong-session");
                        default->new ChengduRematchPolicy.Viewer(700,"outsider");
                    };
                    return new LobbyRequestAuthenticator.Principal(viewer.accountId(),viewer.accountSessionId());
                },f.workflow,f.source.json,e->Map.of());
                http.start();
                try {
                    assertEquals(200,call(http,"present","creator-continues-first").statusCode());
                    var first=call(http,"continue","creator-continues-first");
                    assertEquals(200,first.statusCode(),first.body());
                    assertEquals(TARGET,f.workflow.status(SOURCE,B).targetRoom());
                    f.clock.now=f.workflow.status(SOURCE,B).expiresAt().plusSeconds(45);
                    f.extra(tx->{
                        leasesLock(f,tx);
                        assertEquals(Set.of(A.accountId()),ChengduClubTerminalSeat.holders(tx,TARGET));
                        assertCode("HALL_ROOM_FULL",()->ChengduRematchAdmission.guard(tx,TARGET,700,
                                "ordinary-outsider",false,true,2,f.clock.instant()));
                        return null;
                    });
                    assertEquals(403,call(http,"present","other-session").statusCode());
                    assertEquals(403,call(http,"present","outsider").statusCode());
                    assertEquals(200,call(http,"present","dissolve-initiator-late").statusCode());
                    assertEquals("RESERVED",f.workflow.status(SOURCE,A).status());
                    f.workflow.sweep(SOURCE);
                    assertEquals("RESERVED",f.workflow.status(SOURCE,A).status());
                    var continued=call(http,"continue","dissolve-initiator-late");
                    assertEquals(200,continued.statusCode(),continued.body());
                    assertTrue(continued.body().contains("\"roomId\":205026"),continued.body());
                    assertEquals(403,call(http,"continue","other-session").statusCode());
                    assertTrue(f.extra(tx->ChengduClubTerminalSeat.holders(tx,TARGET)).isEmpty());
                    assertEquals(1,f.bills.get());assertEquals(1,f.joins.get());assertEquals(0,f.closes.get());
                }finally{http.stop(0);}
            }
        }
    }

    @Test void explicitTerminalSeatLeaveSurvivesAnOldSummaryAndCannotUndoASuccessorJoin()throws Exception {
        try(var flag=new InstalledForIsolation()){
            var f=new Fixture();f.source.dissolved("VOTE_APPROVED",1,0,"PLAYING");hardClubHolds(f);
            f.workflow.present(SOURCE,A);f.workflow.present(SOURCE,B);
            assertEquals(TARGET,f.workflow.continueFrom(SOURCE,A,Map.of()).targetRoom());
            assertFalse(f.workflow.leaveTerminalSeat(999999,B));
            assertFalse(f.workflow.leaveTerminalSeat(SOURCE,new ChengduRematchPolicy.Viewer(700,"outsider")));
            assertTrue(f.<Boolean>extra(tx->f.leases.step(tx,SOURCE,B,"RESERVED","JOINING")));
            assertCode("HALL_REMATCH_JOIN_IN_PROGRESS",()->f.workflow.leaveTerminalSeat(SOURCE,B));
            assertTrue(f.<Boolean>extra(tx->f.leases.step(tx,SOURCE,B,"JOINING","RESERVED")));
            assertTrue(f.workflow.leaveTerminalSeat(SOURCE,new ChengduRematchPolicy.Viewer(B.accountId(),"same-account-new-session")));
            assertFalse(f.workflow.leaveTerminalSeat(SOURCE,B));
            assertCode("HALL_REMATCH_PARTICIPANT_REQUIRED",()->f.workflow.present(SOURCE,B));
            assertEquals("EXITED",f.workflow.status(SOURCE,B).status());
            assertEquals("EXITED",f.workflow.continueFrom(SOURCE,B,Map.of()).status());
            f.extra(tx->{
                leasesLock(f,tx);
                assertTrue(ChengduClubTerminalSeat.holders(tx,TARGET).isEmpty());
                ChengduRematchAdmission.guard(tx,TARGET,700,"ordinary-after-leave",false,true,2,f.clock.instant());
                return null;
            });
            assertEquals(0,f.joins.get());assertEquals(0,f.closes.get());
            var g=new Fixture();g.source.dissolved("VOTE_APPROVED",1,0,"PLAYING");hardClubHolds(g);
            g.workflow.present(SOURCE,A);g.workflow.present(SOURCE,B);
            g.workflow.continueFrom(SOURCE,A,Map.of());g.workflow.continueFrom(SOURCE,B,Map.of());
            assertFalse(g.workflow.leaveTerminalSeat(SOURCE,B));
            assertEquals("JOINED",g.workflow.status(SOURCE,B).status());
        }
    }

    @Test void exactAuthenticatedHttpCreatesOnceAndReservedPlayerAloneCanFillTheSecondSeat() throws Exception{
        try(var flag=new InstalledForIsolation()){
            var f=new Fixture();
            var http=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            ChengduRematchHttp.mount(http,e->{
                String user=e.getRequestHeaders().getFirst("Authorization");
                var v=switch(user==null?"":user){case "demo-A"->A;case "demo-B"->B;default->throw new HallError(401,"DENIED","denied");};
                return new LobbyRequestAuthenticator.Principal(v.accountId(),v.accountSessionId());
            },f.workflow,f.source.json,e->Map.of());
            http.start();
            try{
                assertEquals(401,call(http,"present",null).statusCode());
                assertEquals(200,call(http,"present","demo-A").statusCode());
                assertEquals(200,call(http,"present","demo-B").statusCode());
                var created=call(http,"continue","demo-A");
                assertEquals(200,created.statusCode(),created.body());
                assertTrue(created.body().contains("\"roomId\":205026"));
                assertEquals(1,f.bills.get());
                assertEquals(1,f.ready.size());
                f.extra(tx->{
                    leasesLock(f,tx);
                    assertCode("HALL_REMATCH_SEATS_HELD",()->ChengduRematchAdmission.guard(tx,TARGET,700,"normal-join",false,true,2,f.clock.instant()));
                    assertCode("HALL_REMATCH_ACCEPT_REQUIRED",()->ChengduRematchAdmission.guard(tx,TARGET,B.accountId(),
                            ChengduRematchAdmission.joinKey(SOURCE,B.accountId()),false,false,2,f.clock.instant()));
                    return null;
                });
                assertEquals(200,call(http,"continue","demo-B").statusCode());
                assertEquals(200,call(http,"continue","demo-A").statusCode());
                assertEquals(200,call(http,"continue","demo-B").statusCode());
                assertEquals(1,f.bills.get());assertEquals(1,f.joins.get());assertEquals(2,f.ready.size());
                f.clock.now=f.workflow.status(SOURCE,B).expiresAt().plusSeconds(1);
                f.workflow.sweep(SOURCE);
                assertEquals("JOINED",f.workflow.status(SOURCE,B).status());
                assertEquals(0,f.closes.get());
            }finally{http.stop(0);}
        }
    }

    @Test void idleExpiryOnlyEndsTheOldSummaryAndFreesPinnedCapacityAtThirtySeconds()throws Exception{
        try(var flag=new InstalledForIsolation()){
            var f=new Fixture();
            f.workflow.present(SOURCE,A);f.workflow.present(SOURCE,B);
            var result=f.workflow.continueFrom(SOURCE,A,Map.of());
            assertEquals("JOINED",result.status());
            var worker = new ChengduRematchExpiryWorker(f.source.ds,f.clock,f.workflow);
            f.clock.now=result.expiresAt().minusMillis(1);
            worker.runBatch();
            assertEquals("RESERVED",f.workflow.status(SOURCE,B).status());
            assertEquals(0,f.closes.get());
            f.clock.now=result.expiresAt();
            worker.runBatch();
            var recoveredWorker = new ChengduRematchExpiryWorker(f.source.ds,f.clock,f.workflow);
            recoveredWorker.runBatch();
            var outcome=f.workflow.status(SOURCE,B);
            assertEquals("EXITED",outcome.status());assertEquals("你已退出房间",outcome.message());
            assertEquals(1,f.closes.get());assertEquals(0,f.joins.get());assertEquals(1,f.bills.get());
            assertEquals("EXITED",f.workflow.continueFrom(SOURCE,B,Map.of()).status());
            f.extra(tx->{leasesLock(f,tx);ChengduRematchAdmission.guard(tx,TARGET,700,"ordinary",false,true,2,f.clock.instant());return null;});
        }
    }

    @Test void lostReceiptCommitsTheSameSagaAfterRecoveryWithoutAnotherReserveOrOpening() throws Exception {
        try(var flag=new InstalledForIsolation()){
            var f=new Fixture();
            f.workflow.present(SOURCE,A);f.workflow.present(SOURCE,B);
            f.source.ds.receiptTouched=false;
            f.source.ds.fault="before";
            assertThrows(LobbyRoomCreateSaga.FinalConfirmationRecoveryException.class,()->f.workflow.continueFrom(SOURCE,A,Map.of()));
            assertEquals(1,f.bills.get()); assertTrue(f.ready.isEmpty());
            assertEquals("PENDING",f.workflow.status(SOURCE,B).status());
            f.source.sql("UPDATE aoo_room_create_saga SET updated_at=DATEADD('SECOND',-20,CURRENT_TIMESTAMP(3)) WHERE room_id=205026");
            var report=f.saga.recoverPending(4);
            assertEquals(1,report.completed(),report.failures().toString());
            assertEquals(0,report.pending());
            assertEquals("JOINED",f.workflow.continueFrom(SOURCE,A,Map.of()).status());
            assertEquals(1,f.bills.get());assertEquals(1,f.ready.size());
            assertEquals("RESERVED",f.workflow.status(SOURCE,B).status());
        }
    }

    @Test void simultaneousExplicitContinuesReuseTheOneRoomAndDoNotBillTheWaitingPlayer() throws Exception {
        try(var flag=new InstalledForIsolation();var tasks=java.util.concurrent.Executors.newFixedThreadPool(2)){
            var f=new Fixture();
            f.workflow.present(SOURCE,A);f.workflow.present(SOURCE,B);
            var barrier=new java.util.concurrent.CountDownLatch(1);
            var replyA=tasks.submit(()->{barrier.await();return f.workflow.continueFrom(SOURCE,A,Map.of());});
            var replyB=tasks.submit(()->{barrier.await();return f.workflow.continueFrom(SOURCE,B,Map.of());});
            barrier.countDown();
            for(var reply:java.util.List.of(replyA,replyB)){
                var r=reply.get(5,java.util.concurrent.TimeUnit.SECONDS);
                assertTrue(Set.of("PENDING","JOINED").contains(r.status()),r.status());
                if("JOINED".equals(r.status())) assertEquals(TARGET,r.targetRoom());
            }
            assertEquals(TARGET,f.workflow.continueFrom(SOURCE,A,Map.of()).targetRoom());
            assertEquals(TARGET,f.workflow.continueFrom(SOURCE,B,Map.of()).targetRoom());
            assertEquals(1,f.bills.get());assertEquals(1,f.joins.get());assertEquals(2,f.ready.size());
        }
    }

    @Test void flagAbsentDoesNotMountAnythingOrStartTheLiveHooks() throws Exception {
        String key="aoo.hall.chengdu-rematch.enabled";
        String old=System.getProperty(key);
        System.clearProperty(key);
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        try{
            assertFalse(ChengduRematchHttp.mountIfEnabled(server,null,null,null,null));
            assertFalse(ChengduRematchFeature.enabled());
        }finally{
            server.stop(0);
            if(old!=null)System.setProperty(key,old);
        }
    }

    private static void leasesLock(Fixture f,java.sql.Connection tx)throws Exception{f.leases.lockRoom(tx,TARGET);}
    private static HttpResponse<String> call(HttpServer s,String endpoint,String actor)throws Exception{
        var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+s.getAddress().getPort()+"/api/v2/hall/chengdu-rematch/105026/"+endpoint))
                .POST(HttpRequest.BodyPublishers.noBody());
        if(actor!=null)request.header("Authorization",actor);
        return HttpClient.newHttpClient().send(request.build(),HttpResponse.BodyHandlers.ofString());
    }
    private static void assertCode(String code,org.junit.jupiter.api.function.Executable action){assertEquals(code,assertThrows(HallError.class,action).code());}
    private static void must(org.junit.jupiter.api.function.Executable action){try{action.execute();}catch(Throwable e){throw new AssertionError(e);}}
    private static final class InstalledForIsolation implements AutoCloseable{
        final String old=System.getProperty("aoo.hall.chengdu-rematch.enabled");
        InstalledForIsolation(){System.setProperty("aoo.hall.chengdu-rematch.enabled","true");ChengduRematchFeature.installed();}
        @Override public void close(){if(old==null)System.clearProperty("aoo.hall.chengdu-rematch.enabled");else System.setProperty("aoo.hall.chengdu-rematch.enabled",old);}
    }
}
