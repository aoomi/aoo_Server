package com.aoo.bcg.lobby;

import org.junit.jupiter.api.Test;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import static org.junit.jupiter.api.Assertions.*;

final class MahjongRematchSocketAuthorityTest {
    private static final long SOURCE=105026,TARGET=205026,ACCOUNT=100;
    private static final String VERSION="mahjong1000-v1.0.0",SESSION="session-100";
    private static final MahjongRematchPolicy.Viewer PLAYER=new MahjongRematchPolicy.Viewer(ACCOUNT,SESSION);

    private static final class Fixture {
        final MahjongRematchSourceReaderTest.Fixture source;
        final Clock clock=Clock.fixed(Instant.parse("2026-12-11T00:00:00Z"),ZoneOffset.UTC);
        final MahjongRematchSocketAuthority sockets;
        Fixture()throws Exception{this(false);}
        Fixture(boolean personal)throws Exception{
            source=new MahjongRematchSourceReaderTest.Fixture(personal);
            sockets=new MahjongRematchSocketAuthority(source.ds,clock,source.json);
            Path path=Path.of("").toAbsolutePath();
            while(path!=null && !Files.isDirectory(path.resolve("database/migrations")))path=path.getParent();
            assertNotNull(path);
            for(String name:new String[]{"V20261211_01__chengdu_rematch_intent_and_reservations.sql","V20261211_02__chengdu_rematch_socket_and_ready.sql"}){
                for(String sql:Files.readString(path.resolve("database/migrations").resolve(name)).replaceAll("(?m)^--.*$", "").replace(" ENGINE=InnoDB","").split(";"))
                    if(!sql.isBlank())source.sql(sql);
            }
            source.sql("ALTER TABLE aoo_hall_room ADD state VARCHAR DEFAULT 'OPEN'");
            source.sql("UPDATE aoo_hall_room SET state='DISSOLVED' WHERE room_id=105026");
            source.sql("CREATE TABLE aoo_hall_room_member(room_id BIGINT,account_id BIGINT,status VARCHAR,seat_no INTEGER,joined_at TIMESTAMP(3),left_at TIMESTAMP(3),PRIMARY KEY(room_id,account_id))");
            source.sql("INSERT INTO aoo_hall_room_member VALUES(105026,100,'LEFT',0,CURRENT_TIMESTAMP(3),CURRENT_TIMESTAMP(3))");
            source.sql("CREATE TABLE aoo_account(account_id BIGINT PRIMARY KEY, auth_generation BIGINT, banned_until TIMESTAMP(3))");
            source.sql("CREATE TABLE aoo_account_device(account_id BIGINT, device_id VARCHAR,revoked_at TIMESTAMP(3),PRIMARY KEY(account_id,device_id))");
            source.sql("CREATE TABLE aoo_account_session(session_id VARCHAR PRIMARY KEY,account_id BIGINT,device_id VARCHAR,auth_generation BIGINT,access_expires_at TIMESTAMP(3),revoked_at TIMESTAMP(3))");
            source.sql("INSERT INTO aoo_account VALUES(100,2,NULL)");
            source.sql("INSERT INTO aoo_account_device VALUES(100,'d',NULL)");
            source.sql("INSERT INTO aoo_account_session VALUES('session-100',100,'d',2,TIMESTAMP '2099-12-12 00:00:00',NULL)");
            source.sql("INSERT INTO aoo_account_session VALUES('new-session-100',100,'d',2,TIMESTAMP '2099-12-12 00:00:00',NULL)");
            source.sql("CREATE TABLE aoo_connection_generation(user_id VARCHAR,room_id BIGINT,seat_id INTEGER,generation BIGINT,PRIMARY KEY(user_id,room_id,seat_id))");
            source.sql("INSERT INTO aoo_connection_generation VALUES('100',105026,0,3)");
            if(personal){
                source.sql("CREATE TABLE aoo_room_authority_route(room_id BIGINT PRIMARY KEY,game_id INT,play_version VARCHAR,fencing_token BIGINT,lifecycle_state VARCHAR)");
                source.sql("INSERT INTO aoo_room_authority_route VALUES(105026,1000,'"+VERSION+"',27,'ACTIVE')");
                source.sql("UPDATE aoo_hall_room SET state='OPEN'");
                source.sql("UPDATE aoo_hall_room_member SET status='JOINED',left_at=NULL");
                return;
            }
            try(var tx=source.ds.getConnection()){
                tx.setAutoCommit(false);
                new MahjongRematchLeaseStore().captureOrigin(tx,SOURCE,new MahjongRematchPolicy.Origin(
                        new LobbyRoomCreateSaga.Scope("CLUB",33,"template-33"),7));
                tx.commit();
            }
        }
        void acceptedTarget()throws Exception{
            source.sql("INSERT INTO aoo_hall_room VALUES (205026,1000,'mahjong1000-v1.0.0','CN-51-01',2,3,100,'CLUB',33,'template-33','OPEN')");
            source.sql("INSERT INTO aoo_hall_room_member VALUES(205026,100,'JOINED',0,TIMESTAMP '2026-12-11 00:00:09',NULL)");
            source.sql("INSERT INTO aoo_connection_generation VALUES('100',205026,0,1)");
            source.sql("INSERT INTO aoo_hall_chengdu_rematch_intent VALUES(105026,100,'session-100','mahjong-rematch:105026:9',205026,TIMESTAMP '2026-12-11 00:00:30')");
        }
        boolean visible(long epoch,MahjongRematchPolicy.Viewer viewer)throws Exception{
            try(var c=source.ds.getConnection()){return sockets.currentSummary(c,SOURCE,epoch,viewer);}
        }
    }
    private static MahjongRematchSocketAuthority.Binding binding(long room,String authSession,String id,long generation){
        return new MahjongRematchSocketAuthority.Binding(room,ACCOUNT,authSession,0,VERSION,id,generation);
    }

    @Test void personalFinalUsesOnlyBoundOriginalSeatAndCurrentSessionBeforeAndAfterExpiry()throws Exception {
        Fixture f=new Fixture(true);
        var binding=binding(SOURCE,SESSION,"real",3);
        assertFalse(f.sockets.oldSeatReleased(SOURCE,PLAYER));
        assertFalse(f.sockets.renewSummary(binding(SOURCE,"forged","real",3)));
        assertFalse(f.sockets.renewSummary(new MahjongRematchSocketAuthority.Binding(SOURCE,101,SESSION,1,VERSION,"real",3)));
        assertTrue(f.sockets.renewSummary(binding));
        assertTrue(f.sockets.oldSeatReleased(SOURCE,PLAYER));
        var source=f.source.read(null);
        MahjongRematchAuthorityAdapter.requireVerifiedTransfer(source);
        var plan=MahjongRematchPolicy.plan(source,PLAYER,source.persistedOrigin(),f.source.revision,true);
        assertEquals("mahjong-rematch:105026:9",plan.operationKey());
        assertThrows(com.aoo.bcg.hall.http.HallError.class,()->MahjongRematchPolicy.plan(source,PLAYER,source.persistedOrigin(),f.source.revision,false));
        f.source.sql("UPDATE aoo_hall_room_member SET seat_no=1");
        assertFalse(f.sockets.oldSeatReleased(SOURCE,PLAYER));
        f.source.sql("UPDATE aoo_hall_room_member SET seat_no=0,status='LEFT',left_at=CURRENT_TIMESTAMP");
        assertFalse(f.sockets.renewSummary(binding));
        f.source.sql("UPDATE aoo_hall_room SET state='FINISHED'");
        f.source.sql("UPDATE aoo_room_authority_route SET lifecycle_state='REMOVED'");
        assertTrue(f.sockets.renewSummary(binding));
        assertTrue(f.sockets.oldSeatReleased(SOURCE,PLAYER));
        f.source.sql("UPDATE aoo_connection_generation SET generation=4");
        assertFalse(f.sockets.oldSeatReleased(SOURCE,PLAYER));
    }

    @Test void partialSettlementStaleRouteAndMissingRuleLockCannotAuthorizePersonalSummary()throws Exception{
        Fixture f=new Fixture(true);
        var binding=binding(SOURCE,SESSION,"real",3);
        f.source.sql("UPDATE aoo_room_authority_route SET fencing_token=26");
        assertThrows(com.aoo.bcg.hall.http.HallError.class,()->f.sockets.renewSummary(binding));
        f.source.sql("UPDATE aoo_room_authority_route SET fencing_token=27");
        f.source.sql("DELETE FROM aoo_settlement WHERE round_no=3");
        assertThrows(com.aoo.bcg.hall.http.HallError.class,()->f.sockets.renewSummary(binding));
        f.source.sql("INSERT INTO aoo_settlement VALUES('round:105026:3:"+VERSION+"',105026,3,'"+VERSION+"')");
        assertTrue(f.sockets.renewSummary(binding));
        f.source.sql("DELETE FROM aoo_room_rule_lock");
        assertThrows(com.aoo.bcg.hall.http.HallError.class,()->f.sockets.renewSummary(binding));
    }

    @Test void exactAuthenticatedSummaryExpiresAndLateCloseCannotRevokeItsReplacement()throws Exception{
        Fixture f=new Fixture();
        var old=binding(SOURCE,SESSION,"old",3);
        assertFalse(f.sockets.renewSummary(binding(SOURCE,"forged","id",3)));
        assertTrue(f.sockets.renewSummary(old));
        assertTrue(f.visible(9,PLAYER));
        assertFalse(f.visible(8,PLAYER));
        assertFalse(f.visible(9,new MahjongRematchPolicy.Viewer(ACCOUNT,"new-session-100")));
        f.source.sql("UPDATE aoo_connection_generation SET generation=4 WHERE room_id=105026");
        assertFalse(f.visible(9,PLAYER));
        var replacement=binding(SOURCE,SESSION,"next",4);
        assertTrue(f.sockets.renewSummary(replacement));
        f.sockets.closeSummary(old);
        assertTrue(f.visible(9,PLAYER));
        var future=new MahjongRematchSocketAuthority(f.source.ds,Clock.offset(f.clock,java.time.Duration.ofSeconds(15)),f.source.json);
        try(var tx=f.source.ds.getConnection()){assertFalse(future.currentSummary(tx,SOURCE,9,PLAYER));}
        f.sockets.closeSummary(replacement);
        assertFalse(f.visible(9,PLAYER));
        assertTrue(f.sockets.oldSeatReleased(SOURCE,PLAYER),"no repeat leave RPC after terminal close");
        f.source.sql("UPDATE aoo_hall_room_member SET status='JOINED' WHERE room_id=105026");
        assertFalse(f.sockets.oldSeatReleased(SOURCE,PLAYER));
        assertFalse(f.sockets.renewSummary(replacement));
    }

    @Test void earlyDissolveUsesTheSameOldSeatAndAuthenticatedPresentSocket() throws Exception {
        Fixture f=new Fixture();
        f.source.dissolved("VOTE_APPROVED",1,0,"PLAYING");
        assertTrue(f.sockets.renewSummary(binding(SOURCE,SESSION,"real",3)));
        assertTrue(f.visible(9,PLAYER));
        assertTrue(f.sockets.oldSeatReleased(SOURCE,PLAYER));
        assertFalse(f.sockets.renewSummary(binding(SOURCE,"forged","fake",3)));
        f.source.sql("UPDATE aoo_hall_room_member SET status='JOINED' WHERE room_id=105026");
        assertFalse(f.sockets.renewSummary(binding(SOURCE,SESSION,"real",3)));
        assertFalse(f.sockets.oldSeatReleased(SOURCE,PLAYER));
    }

    @Test void readyGrantReusesExactRequestAndRejectsForeignSessionOrNewMembership()throws Exception{
        Fixture f=new Fixture();f.acceptedTarget();
        var real=binding(TARGET,SESSION,"ready",1);
        String expected=MahjongRematchSocketAuthority.readyId(SOURCE,TARGET,ACCOUNT);
        assertFalse(f.sockets.permitsReady(real,expected),"membership alone does not authorize auto-preparation");
        var seat=new MahjongRematchWorkflow.Authority.Admission(TARGET,ACCOUNT,0);
        assertThrows(com.aoo.bcg.hall.http.HallError.class,()->f.sockets.armReady(seat,new MahjongRematchPolicy.Viewer(ACCOUNT,"new-session-100")));
        assertEquals(expected,f.sockets.armReady(seat,PLAYER));
        assertEquals(expected,f.sockets.armReady(seat,PLAYER));
        assertTrue(f.sockets.permitsReady(real,expected));
        assertFalse(f.sockets.permitsReady(binding(TARGET,"new-session-100","other",1),expected));
        assertFalse(f.sockets.permitsReady(real,MahjongRematchSocketAuthority.readyId(SOURCE,TARGET,101)));
        f.source.sql("UPDATE aoo_connection_generation SET generation=2 WHERE room_id=205026");
        assertFalse(f.sockets.permitsReady(real,expected));
        assertTrue(f.sockets.permitsReady(binding(TARGET,SESSION,"reconnect",2),expected));
        f.source.sql("UPDATE aoo_hall_room_member SET joined_at=TIMESTAMP '2026-12-11 00:00:15' WHERE room_id=205026");
        assertFalse(f.sockets.permitsReady(binding(TARGET,SESSION,"reconnect",2),expected));
    }
}
