package com.aoo.bcg.bootstrap;

import com.aoo.bcg.common.settlement.*;
import com.aoo.bcg.gamespi.*;
import com.aoo.bcg.lobby.LobbyRoomRuleSchemaValidator;
import com.aoo.bcg.poker.cx.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CxCyclePersistenceTest {
    final ObjectMapper json=new ObjectMapper();

    @Test void actualXmlCreatesEachSupportedRoomType() {
        Path root=Path.of("").toAbsolutePath();
        while(root!=null&&!Files.isDirectory(root.resolve("config/xml")))root=root.getParent();
        Path xml=Objects.requireNonNull(root).resolve("config/xml");
        var repo=new com.aoo.bcg.lobby.XmlGameConfigurationRepository(xml,xml.resolve("chessGame_1_allgame.xml"),json);
        var active=repo.require(2999,"CN-51-01",CxRules.VERSION,"3.8.8");
        assertEquals("100",((Map<?,?>)active.configuration().get("carryPolicy")).get("scorePerStep"));
        for(String selection:List.of("ROOM_ROUNDS:10","PLAYER_TIME:45","PLAYER_ROUNDS:30")){
            var rules=CxRules.forCreation(repo.normalize(active,Map.of("cxCycle",selection)));
            assertEquals(selection,rules.endMode()+":"+rules.endValue());
            assertTrue(rules.spectatorEntry());
        }
    }

    @Test void legacyOpeningChoicesValidateThePublishedCountForPersonalPlay(){
        var schema=Map.of("fields",List.of(Map.of("key","roomEndSelection","control","radio",
                "options",List.of(Map.of("value","ROUND_COUNT:10")))));
        var input=Map.of("settlementMode","PLAYER_ROUNDS","playerRoundCount",10);
        var result=LobbyRoomRuleSchemaValidator.validate(schema,input,2999,CxRules.VERSION);
        assertEquals(10,result.get("playerRoundCount"));
        assertFalse(result.containsKey("roundCount"));
        assertThrows(RuntimeException.class,()->LobbyRoomRuleSchemaValidator.validate(schema,input,1001,"mahjong1001-v1.0.0"));
        assertThrows(RuntimeException.class,()->LobbyRoomRuleSchemaValidator.validate(schema,
                Map.of("settlementMode","PLAYER_ROUNDS","playerRoundCount",20),2999,CxRules.VERSION));
    }

    @Test void outboxRoundTripValidatesMangoAndDoesNotChangeOtherGames() throws Exception {
        var entries=List.of(new SettlementEntry(8,-3,Map.of("game",-3L)),new SettlementEntry(9,-3,Map.of("game",-3L)));
        var adjustment=Map.of("poolChange",6L,"baseRefund",0L,"unallocated",0L);
        var cx=new SettlementResult(10,1,CxRules.VERSION,entries,adjustment);
        var restored=json.readValue(json.writeValueAsBytes(cx),SettlementResult.class);
        assertEquals(cx,restored);
        assertEquals(SettlementBalancePolicy.NON_ZERO_SUM,DurableGameSettlementService.balance(restored));
        var mj=new SettlementResult(10,1,"mahjong1001-v1.0.0",entries);
        assertFalse(json.writeValueAsString(mj).contains("tableAdjustments"));
        assertEquals(SettlementBalancePolicy.ZERO_SUM,DurableGameSettlementService.balance(mj));
        assertThrows(IllegalArgumentException.class,()->DurableGameSettlementService.balance(
                new SettlementResult(10,1,mj.playVersion(),entries,adjustment)));
        assertThrows(IllegalStateException.class,()->DurableGameSettlementService.balance(
                new SettlementResult(10,1,CxRules.VERSION,entries,Map.of("poolChange",5L,"baseRefund",0L,"unallocated",0L))));
    }

    @Test void spectatorCreatorTimedDealAndIdempotentPersonalHistory() throws Exception {
        var provider=new CxGameProvider(new GameDescriptor(2999,CxRules.GAME_CODE,"成都扯旋",GameCategory.POKER,
                CxRules.FAMILY,RegionScope.CITY,"sichuan","chengdu",CxRules.VERSION));
        var room=provider.roomFactory().create(new RoomCreationContext(1001,999,Map.of(
                "settlementMode","PLAYER_ROUNDS","playerRoundCount",10,"standPolicy","EVERYONE")));
        var s=(CxSession)room.requireAuthoritativeSession();
        assertEquals("SPECTATOR",s.viewFor(999).get("viewerRole"));
        for(long player:List.of(8L,9L,10L)){
            s.sit(player,0L,"reserve-"+player);
            s.sit(player,100L,"confirm-"+player);
        }
        for(int i=0;i<3;i++)assertTrue(s.tickLifecycle(Instant.now().plusSeconds(10+i*3)));
        int seat=(int)s.viewFor(8).get("viewerSeat");
        s.execute(new GameCommandRequest("poker.chengdu2999.stand_req","stand",10,1001,1,CxRules.VERSION,"8",seat,Map.of()));
        for(int i=0;i<3;i++)s.bet((int)s.viewFor(999).get("currentSeat"),CxSession.BetAction.REST,0,"rest"+i);
        var state=s.authoritativeState();
        assertEquals(1,JdbcGatewayGameCommandCommitter.completedRound(room,state));
        assertEquals(3,s.handParticipants().size());
        assertEquals("SPECTATOR",s.viewFor(8).get("viewerRole"));
        var restored=CxSession.restore(json.readValue(json.writeValueAsBytes(state),Map.class));
        assertEquals(s.handParticipants(),restored.handParticipants());
        assertEquals(json.valueToTree(s.viewFor(8).get("playerSettlement")),json.valueToTree(restored.viewFor(8).get("playerSettlement")));
        assertNull(restored.viewFor(9).get("playerSettlement"));
        Path root=Path.of("").toAbsolutePath();
        while(root!=null&&!Files.isDirectory(root.resolve("database/migrations")))root=root.getParent();
        assertNotNull(root);
        try(var db=DriverManager.getConnection("jdbc:h2:mem:cx_cycle;MODE=MySQL");var stmt=db.createStatement()){
            stmt.execute(Files.readString(root.resolve("database/migrations/V20261226_01__cx_player_settlement.sql")));
            db.setAutoCommit(false);
            CxCycleHistory.append(db,json,state);
            db.rollback();
            CxCycleHistory.append(db,json,state);
            CxCycleHistory.append(db,json,restored.authoritativeState());
            db.commit();
            try(var rows=stmt.executeQuery("SELECT player_id,played_hands,net_score FROM aoo_cx_player_settlement")){
                assertTrue(rows.next());assertEquals(8,rows.getLong(1));assertEquals(1,rows.getInt(2));
                assertEquals(-3,rows.getLong(3));assertFalse(rows.next());
            }
        }
    }
}
