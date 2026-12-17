package com.aoo.bcg.club;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import java.time.Clock;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class ClubHallSeatRosterTest {
    @Test void hallLeaveRemovesOnlyItsExactSeatWithoutRewritingTheSnapshot() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:hall-seat-roster;MODE=MySQL;DB_CLOSE_DELAY=-1");
        var service = new ClubDispatchService(source, new ObjectMapper(), Clock.systemUTC());
        String snapshot = "{\"players\":{\"0\":\"11\",\"1\":12,\"2\":13,\"3\":14,\"4\":16}}";
        try (var conn = source.getConnection(); var sql = conn.createStatement()) {
            sql.execute("CREATE TABLE aoo_room_snapshot(room_id BIGINT PRIMARY KEY,state_payload VARCHAR(1000))");
            sql.execute("CREATE TABLE aoo_hall_room_member(room_id BIGINT,account_id BIGINT,seat_no INT,status VARCHAR(20))");
            sql.execute("INSERT INTO aoo_room_snapshot VALUES(244208,'" + snapshot + "')");
            sql.execute("INSERT INTO aoo_hall_room_member VALUES "
                    + "(244208,11,0,'JOINED'),(244208,12,1,'JOINED'),(244208,13,2,'JOINING'),"
                    + "(244208,14,4,'JOINED'),(244208,15,8,'JOINED'),(244208,16,NULL,'JOINED'),"
                    + "(244209,14,3,'JOINED')");
            assertEquals(List.of(11L, 12L), service.queryHallRoomPositions(conn, 244208)
                    .stream().map(row -> row.get("pid")).toList());
            sql.executeUpdate("UPDATE aoo_hall_room_member SET status='LEFT' WHERE room_id=244208 AND account_id=11");
            var waiting = service.queryHallRoomPositions(conn, 244208);
            assertEquals(1, waiting.size());
            assertEquals(12L, waiting.getFirst().get("pid"));
            assertEquals(1, waiting.getFirst().get("pos"));
            try (var row = sql.executeQuery("SELECT state_payload FROM aoo_room_snapshot WHERE room_id=244208")) {
                assertTrue(row.next());
                assertEquals(snapshot, row.getString(1));
            }
            sql.executeUpdate("UPDATE aoo_hall_room_member SET status='LEFT' WHERE room_id=244208 AND account_id=12");
            assertTrue(service.queryHallRoomPositions(conn, 244208).isEmpty());
        }
    }
    @Test void carriedRosterKeepsAvatarsOnSuccessorAndDropsExactReleasedChair() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:hall-club-carried-roster;MODE=MySQL");
        var service = new ClubDispatchService(source, new ObjectMapper(), Clock.systemUTC());
        try(var conn=source.getConnection();var sql=conn.createStatement()){
            sql.execute("CREATE TABLE aoo_hall_club_terminal_seat(source_room_id BIGINT,display_room_id BIGINT,account_id BIGINT,seat_no INT,released_at TIMESTAMP)");
            sql.execute("INSERT INTO aoo_hall_club_terminal_seat VALUES(244207,244208,11,0,NULL),(244207,244208,12,1,NULL),(244207,244208,13,2,CURRENT_TIMESTAMP),(244207,244209,15,2,NULL)");
            var list=new java.util.ArrayList<java.util.Map<String,Object>>();
            list.add(java.util.Map.of("pid",11L,"pos",0));
            service.appendClubTerminalPositions(conn,244208,3,list);
            assertEquals(List.of(11L,12L),list.stream().map(item->item.get("pid")).toList());
            assertEquals(244207L,list.get(1).get("heldSourceRoomId"));
            sql.execute("UPDATE aoo_hall_club_terminal_seat SET released_at=CURRENT_TIMESTAMP WHERE account_id=12");
            list.removeLast();
            service.appendClubTerminalPositions(conn,244208,3,list);
            assertEquals(1,list.size());
        }
    }

}
