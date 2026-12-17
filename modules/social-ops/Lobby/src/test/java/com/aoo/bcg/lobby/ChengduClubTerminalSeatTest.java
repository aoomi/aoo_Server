package com.aoo.bcg.lobby;

import com.aoo.bcg.hall.http.HallError;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import java.sql.Connection;
import java.time.Instant;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

class ChengduClubTerminalSeatTest {
    private static final long SOURCE=312100, TARGET=312101;
    private static final String KEY="chengdu-rematch:312100:1";

    @Test void actualRosterSurvivesCloseAndSuccessorThenReleasesOnlyOnExitOrRealJoin() throws Exception {
        var db=new JdbcDataSource();db.setURL("jdbc:h2:mem:terminal-club-holds;MODE=MySQL");
        try(var c=db.getConnection()){
            fixture(c,"VOTE_APPROVED","JOINED");
            ChengduClubTerminalSeat.retain(c,SOURCE,new ObjectMapper());
            assertEquals(Set.of(10L,11L),ChengduClubTerminalSeat.holders(c,SOURCE));
            assertEquals("HALL_ALREADY_IN_ANOTHER_ROOM",assertThrows(HallError.class,
                    ()->ChengduClubTerminalSeat.guardDifferentTable(c,312102,11,"other")).code());
            ChengduClubTerminalSeat.guardDifferentTable(c,TARGET,10,KEY); // confirmed creator claim only
            assertThrows(HallError.class,()->ChengduClubTerminalSeat.guardDifferentTable(c,TARGET,11,"wrong-operation"));
            try(var q=c.createStatement()){q.executeUpdate("UPDATE aoo_hall_chengdu_rematch_intent SET target_room_id=312101 WHERE source_room_id=312100");}
            ChengduClubTerminalSeat.transferByIntent(c,KEY,TARGET);
            assertTrue(ChengduClubTerminalSeat.holders(c,SOURCE).isEmpty());
            assertEquals(Set.of(11L),ChengduClubTerminalSeat.holders(c,TARGET));
            assertFalse(ChengduClubTerminalSeat.holding(c,SOURCE,10));
            assertFalse(ChengduClubTerminalSeat.released(c,SOURCE,10)); // creator transfer was not quit
            assertEquals("HALL_ROOM_FULL",assertThrows(HallError.class,()->ChengduRematchAdmission.guard(c,TARGET,
                    99,"newcomer",false,true,2,Instant.parse("2029-01-01T00:00:00Z"))).code());
            assertFalse(ChengduClubTerminalSeat.release(c,SOURCE,99));
            assertTrue(ChengduClubTerminalSeat.release(c,SOURCE,11));
            assertFalse(ChengduClubTerminalSeat.release(c,SOURCE,11));
            assertTrue(ChengduClubTerminalSeat.released(c,SOURCE,11));
            assertTrue(ChengduClubTerminalSeat.holders(c,TARGET).isEmpty());
            assertDoesNotThrow(()->ChengduRematchAdmission.guard(c,TARGET,99,"available",false,true,2,
                    Instant.parse("2029-01-01T00:00:00Z")));
            // Retrying an old internal close cannot revive a genuinely released seat.
            ChengduClubTerminalSeat.retain(c,SOURCE,new ObjectMapper());
            assertTrue(ChengduClubTerminalSeat.holders(c,SOURCE).isEmpty());
        }
    }

    @Test void ownerLeaveAndUnconfirmedMemberDoNotManufactureSeats() throws Exception {
        var db=new JdbcDataSource();db.setURL("jdbc:h2:mem:terminal-club-nonhold;MODE=MySQL");
        try(var c=db.getConnection()){
            fixture(c,"OWNER_LEFT","JOINED");
            ChengduClubTerminalSeat.retain(c,SOURCE,new ObjectMapper());
            assertTrue(ChengduClubTerminalSeat.holders(c,SOURCE).isEmpty());
        }
        db.setURL("jdbc:h2:mem:terminal-club-joining;MODE=MySQL");
        try(var c=db.getConnection()){
            fixture(c,"OWNER_DISSOLVED","JOINED");
            ChengduClubTerminalSeat.retain(c,SOURCE,new ObjectMapper());
            assertTrue(ChengduClubTerminalSeat.holders(c,SOURCE).isEmpty());
        }
        db.setURL("jdbc:h2:mem:terminal-club-partial;MODE=MySQL");
        try(var c=db.getConnection()){
            fixture(c,"VOTE_APPROVED","JOINING");
            ChengduClubTerminalSeat.retain(c,SOURCE,new ObjectMapper());
            assertEquals(Set.of(10L),ChengduClubTerminalSeat.holders(c,SOURCE));
        }
    }

    @Test void terminalDeadlineExpiresOnlyUncontinuedSourceSeatsAndDoesNotTouchNewRoom() throws Exception {
        var db=new JdbcDataSource();db.setURL("jdbc:h2:mem:club-final-deadline;MODE=MySQL");
        try(var c=db.getConnection()){
            fixture(c,"VOTE_APPROVED","JOINED");
            try(var sql=c.createStatement()){
                sql.execute("CREATE TABLE aoo_hall_room(room_id BIGINT PRIMARY KEY,state VARCHAR,updated_at TIMESTAMP(3))");
            }
            try(var q=c.prepareStatement("INSERT INTO aoo_hall_room VALUES(312100,'DISSOLVED',?),(312101,'OPEN',?)")){
                q.setTimestamp(1,java.sql.Timestamp.from(Instant.parse("2026-12-13T12:00:00Z")));
                q.setTimestamp(2,java.sql.Timestamp.from(Instant.parse("2026-12-13T12:00:01Z")));
                q.executeUpdate();
            }
            ChengduClubTerminalSeat.retain(c,SOURCE,new ObjectMapper());
            assertEquals(0,ChengduClubTerminalSeat.expireUncontinued(c,SOURCE,Instant.parse("2026-12-13T12:00:29.999Z")));
            try(var sql=c.createStatement()){
                sql.execute("UPDATE aoo_hall_chengdu_rematch_intent SET expires_at=NULL WHERE source_room_id=312100");
            }
            assertEquals(0,ChengduClubTerminalSeat.expireUncontinued(c,SOURCE,Instant.parse("2026-12-13T12:00:30Z")));
            try(var sql=c.createStatement()){
                sql.execute("DELETE FROM aoo_hall_chengdu_rematch_intent");
                sql.execute("UPDATE aoo_hall_club_terminal_seat SET display_room_id=312101 WHERE account_id=11");
            }
            assertEquals(1,ChengduClubTerminalSeat.expireUncontinued(c,SOURCE,Instant.parse("2026-12-13T12:00:30Z")));
            assertTrue(ChengduClubTerminalSeat.holders(c,SOURCE).isEmpty());
            assertEquals(Set.of(11L),ChengduClubTerminalSeat.holders(c,TARGET));
            assertTrue(ChengduClubTerminalSeat.released(c,SOURCE,10));
            assertFalse(ChengduClubTerminalSeat.released(c,SOURCE,11));
            assertEquals(0,ChengduClubTerminalSeat.expireUncontinued(c,SOURCE,Instant.parse("2026-12-13T12:00:31Z")));
        }
    }

    private static void fixture(Connection c,String reason,String memberStatus)throws Exception{
        c.setAutoCommit(false);
        String snapshot="{\"players\":{\"0\":10,\"1\":11},\"mahjongAuthority\":{\"referenceTerminal\":true,\"referenceTerminalReason\":\""
                + reason + "\",\"players\":{\"0\":10,\"1\":11}}}";
        try(var s=c.createStatement()){
            s.execute("CREATE TABLE aoo_room_snapshot(room_id BIGINT,game_id INT,state_payload VARCHAR,fencing_token BIGINT,state_version BIGINT)");
            s.execute("CREATE TABLE aoo_room_runtime_identity_authority(room_id BIGINT,fencing_token BIGINT,state_version BIGINT)");
            s.execute("CREATE TABLE aoo_room_authority_route(room_id BIGINT,fencing_token BIGINT,lifecycle_state VARCHAR)");
            s.execute("CREATE TABLE aoo_hall_room_member(room_id BIGINT,account_id BIGINT,seat_no INT,status VARCHAR)");
            s.execute("CREATE TABLE aoo_hall_club_terminal_seat(source_room_id BIGINT, account_id BIGINT,display_room_id BIGINT,seat_no INT,released_at TIMESTAMP,release_kind VARCHAR,PRIMARY KEY(source_room_id,account_id))");
            s.execute("CREATE TABLE aoo_hall_chengdu_rematch_intent(source_room_id BIGINT,target_room_id BIGINT,creator_account_id BIGINT,operation_key VARCHAR,expires_at TIMESTAMP)");
            s.execute("CREATE TABLE aoo_room_idempotent_allocation(request_id VARCHAR,account_id BIGINT,room_id BIGINT)");
            s.execute("INSERT INTO aoo_room_idempotent_allocation VALUES('"+KEY+"',10,312101)");
            s.execute("CREATE TABLE aoo_hall_chengdu_rematch_reservation(source_room_id BIGINT,account_id BIGINT,session_id VARCHAR,status VARCHAR)");
            s.execute("INSERT INTO aoo_room_snapshot VALUES(312100,1000,'"+snapshot+"',5,20)");
            s.execute("INSERT INTO aoo_room_runtime_identity_authority VALUES(312100,5,20)");
            s.execute("INSERT INTO aoo_room_authority_route VALUES(312100,5,'REMOVING')");
            s.execute("INSERT INTO aoo_hall_room_member VALUES(312100,10,0,'JOINED'),(312100,11,1,'"+memberStatus+"'),(312100,12,2,'JOINED'),(312101,10,0,'JOINED')");
            s.execute("INSERT INTO aoo_hall_chengdu_rematch_intent VALUES(312100,NULL,10,'"+KEY+"',TIMESTAMP '2026-01-01 00:00:00')");
        }
    }
}
