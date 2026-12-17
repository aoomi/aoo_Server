package com.aoo.bcg.bootstrap;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

final class FinalSettlementExpiryTest {
    @Test void numberedMahjongReleasesOnlyScoredNormalFinals() {
        var state=new java.util.HashMap<String,Object>(Map.of("gameId",1000,"stateVersion",737,
                "roomFinished",true,"roomState","FINISHED","totalRounds",8,"completedRounds",8,"roundScored",true));
        state.put("gameCode","mahjong1000");
        state.put("mahjongAuthority",Map.of("playVersion","mahjong1000-v1.0.0"));
        state.put("phase","SETTLED");
        state.put("roundNo",8);
        assertTrue(FinalSettlementExpiry.scoredFinal(state));
        for(String key : java.util.List.of("roundNo","gameCode","phase","roomState","roomFinished","totalRounds",
                "completedRounds","roundScored","mahjongAuthority")){
            var invalid=new java.util.HashMap<>(state);
            invalid.remove(key);
            assertFalse(FinalSettlementExpiry.scoredFinal(invalid),key);
        }
        for(var override : Map.<String,Object>of("gameId",1001,"gameCode","mahjong1001","phase","PLAYING",
                "roomState","SETTLING","dissolved",true,"roomFinished",false,"roundScored",false).entrySet()){
            var invalid=new java.util.HashMap<>(state);
            invalid.put(override.getKey(),override.getValue());
            assertFalse(FinalSettlementExpiry.scoredFinal(invalid),override.getKey());
        }
        state.put("roundNo",7);
        assertFalse(FinalSettlementExpiry.scoredFinal(state));
        state.put("roundNo",8);
        state.put("mahjongAuthority",Map.of("playVersion","mahjong1001-v1.0.0"));
        assertFalse(FinalSettlementExpiry.scoredFinal(state));
        state.put("mahjongAuthority",Map.of("playVersion","mahjong1000-v1.0.0"));
        assertTrue(FinalSettlementExpiry.matchingRecovery("room-final-settlement-expiration-751420-737",751420,state));
        state.put("completedRounds",7);
        assertFalse(FinalSettlementExpiry.scoredFinal(state));
        state.put("completedRounds",8);
        state.put("mahjongAuthority",Map.of("playVersion","mahjong1000-v1.0.0","referenceTerminal",true));
        assertFalse(FinalSettlementExpiry.scoredFinal(state));
    }

    @Test void onlyScoredNormalLastRoundOwnsAFinalExit() {
        var finalRound=Map.<String,Object>of("state",Map.of("finished",true),"roundScored",true,
                "roundNo",8,"roundLimit",8,"stateVersion",42);
        assertTrue(FinalSettlementExpiry.scoredFinal(finalRound));
        assertTrue(FinalSettlementExpiry.matchingRecovery("room-final-settlement-expiration-700001-42",700001,finalRound));
        assertFalse(FinalSettlementExpiry.matchingRecovery("room-final-settlement-expiration-700002-42",700001,finalRound));
        assertFalse(FinalSettlementExpiry.matchingRecovery("room-final-settlement-expiration-700001-41",700001,finalRound));
        assertFalse(FinalSettlementExpiry.scoredFinal(Map.of("state",Map.of("finished",true),
                "roundScored",true,"roundNo",1,"roundLimit",8)));
        var changed=new java.util.HashMap<>(finalRound);
        changed.put("roundScored",false);
        assertFalse(FinalSettlementExpiry.scoredFinal(changed));
        changed.put("roundScored",true);
        changed.put("mahjongAuthority",Map.of("referenceTerminal",true));
        assertFalse(FinalSettlementExpiry.scoredFinal(changed));
        changed.remove("mahjongAuthority");
        changed.put("dissolved",true);
        assertFalse(FinalSettlementExpiry.scoredFinal(changed));
    }

    @Test void timedOldSnapshotCannotClaimAnAcceptedContinuationOrAnotherNode() throws Exception {
        var ds=new JdbcDataSource();ds.setURL("jdbc:h2:mem:final-expiry-fencing;MODE=MySQL;DB_CLOSE_DELAY=-1");
        Instant terminal=Instant.parse("2026-12-13T16:00:00Z");
        try(var c=ds.getConnection();var sql=c.createStatement()){
            sql.execute("CREATE TABLE aoo_room_authority_route(room_id BIGINT PRIMARY KEY,fencing_token BIGINT,lifecycle_state VARCHAR,node_id VARCHAR,last_request_id VARCHAR,trace_id VARCHAR,updated_at TIMESTAMP(3))");
            sql.execute("CREATE TABLE aoo_room_snapshot(room_id BIGINT PRIMARY KEY,fencing_token BIGINT,state_version BIGINT,captured_at TIMESTAMP(3),state_payload VARCHAR)");
            sql.execute("CREATE TABLE aoo_room_runtime_identity_authority(room_id BIGINT PRIMARY KEY,fencing_token BIGINT,state_version BIGINT,lifecycle_state VARCHAR)");
            sql.execute("INSERT INTO aoo_room_authority_route VALUES(700001,7,'ACTIVE','auth',NULL,NULL,CURRENT_TIMESTAMP)");
            sql.execute("INSERT INTO aoo_room_runtime_identity_authority VALUES(700001,7,42,'ACTIVE')");
            try(var q=c.prepareStatement("INSERT INTO aoo_room_snapshot VALUES(700001,7,42,?,'last-round-archive')")){
                q.setTimestamp(1,Timestamp.from(terminal));q.executeUpdate();
            }
            var old=new FinalSettlementExpiry.Candidate(700001,7,42,terminal);
            assertFalse(FinalSettlementExpiry.claim(ds,"other-node",old,old.requestId()));
            sql.execute("UPDATE aoo_room_snapshot SET state_version=43 WHERE room_id=700001");
            assertFalse(FinalSettlementExpiry.claim(ds,"auth",old,old.requestId()));
            sql.execute("UPDATE aoo_room_snapshot SET state_version=42 WHERE room_id=700001");
            assertTrue(FinalSettlementExpiry.claim(ds,"auth",old,old.requestId()));
            assertFalse(FinalSettlementExpiry.claim(ds,"auth",old,old.requestId()));
            try(var r=sql.executeQuery("SELECT lifecycle_state,state_payload FROM aoo_room_authority_route JOIN aoo_room_snapshot USING(room_id)")){
                assertTrue(r.next());assertEquals("REMOVING",r.getString(1));assertEquals("last-round-archive",r.getString(2));
            }
        }
    }
}
