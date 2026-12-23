package com.aoo.bcg.lobby;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.*;
import java.time.LocalDateTime;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

public final class WaitingExitProofTest {
    private static final ObjectMapper JSON=new ObjectMapper();
    public static String room(String value,String path) throws Exception {
        assertEquals("$.roomId",path);
        return JSON.readTree(value).path("roomId").asText();
    }
    public static String unquote(String value) { return value; }

    @Test void threeSeats() throws Exception { testReleases(3); }
    @Test void fourSeats() throws Exception { testReleases(4); }

    private static void testReleases(int seats) throws Exception {
        try(var tx=DriverManager.getConnection("jdbc:h2:mem:;MODE=MySQL");var s=tx.createStatement()) {
            s.execute("CREATE ALIAS JSON_EXTRACT FOR 'com.aoo.bcg.lobby.WaitingExitProofTest.room'");
            s.execute("CREATE ALIAS JSON_UNQUOTE FOR 'com.aoo.bcg.lobby.WaitingExitProofTest.unquote'");
            s.execute("CREATE TABLE aoo_hall_room_member (account_id BIGINT,seat_no INT,room_id BIGINT,status VARCHAR,joined_at TIMESTAMP,left_at TIMESTAMP)");
            s.execute("CREATE TABLE aoo_hall_idempotency (account_id BIGINT,operation VARCHAR,idempotency_key VARCHAR,response_json VARCHAR,created_at TIMESTAMP)");
            s.execute("CREATE TABLE aoo_room_snapshot (room_id BIGINT,state_version BIGINT,fencing_token BIGINT,last_event_sequence BIGINT,state_payload VARCHAR)");
            int version=seats+1;
            var admitted=LocalDateTime.of(2026,1,1,1,0);
            Map<String,Object> fresh=Map.of("roomId","7","lifecycleEpoch","4","roomInstanceId","r","stateVersion",""+version,"fencingToken","18");
            var stale=new HashMap<>(fresh);
            stale.put("stateVersion","2");
            var state=Map.of("players",Map.of("0",10),"roundNo",0,"stateVersion",version);
            s.execute("INSERT INTO aoo_room_snapshot VALUES (7,"+version+",18,"+version+",'"+JSON.writeValueAsString(state)+"')");
            for(int i=1;i<seats;i++) {
                assertNull(WaitingExitProof.advance(tx,JSON,stale,fresh,10,0,admitted));
                var proof=Map.of("request","k"+i,"seat",i,"instance","r","epoch","4","fence","18","version",""+(1+i));
                var receipt=Map.of("roomId",7,"status","LEFT","accountId",10+i,"_authorityDeparture",proof);
                s.execute("INSERT INTO aoo_hall_room_member VALUES("+(10+i)+","+i+",7,'LEFT','2026-01-01 01:00:00','2026-01-01 01:05:00')");
                s.execute("INSERT INTO aoo_hall_idempotency VALUES("+(10+i)+",'LEAVE','k"+i+"','"+JSON.writeValueAsString(receipt)+"','2026-01-01 01:05:01')");
            }
            assertEquals(""+version,WaitingExitProof.advance(tx,JSON,stale,fresh,10,0,admitted));
            assertNull(WaitingExitProof.advance(tx,JSON,stale,fresh,12,0,admitted));
            assertNull(WaitingExitProof.advance(tx,JSON,stale,fresh,10,0,admitted.plusMinutes(10)));
            for (String key:List.of("roomId","lifecycleEpoch","roomInstanceId","fencingToken")) {
                var changed=new HashMap<>(stale);changed.put(key,"999");
                assertNull(WaitingExitProof.advance(tx,JSON,changed,fresh,10,0,admitted));
            }
        }
    }
}
