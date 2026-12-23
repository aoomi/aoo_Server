package com.aoo.bcg.lobby;

import com.aoo.bcg.gamespi.*;
import com.aoo.bcg.mahjong.MahjongCatalogRuntimeRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

final class ChengduSplitOpeningTest {
    private final XmlGameConfigurationRepository repo=new XmlGameConfigurationRepository(
        SharedTrusteeAndExchangeOpeningTest.findConfig(),
        SharedTrusteeAndExchangeOpeningTest.findConfig().resolve("chessGame_1_allgame.xml"),new ObjectMapper());

    @Test void opensEveryPublishedTableShapeAndPreservesPrices() {
        var catalog=repo.catalog("CN-51-01","3.8.8");
        for(var identity:List.of(MahjongIdentity.FOUR,MahjongIdentity.THREE,MahjongIdentity.TWO)){
            int n=identity.fixedPlayers();
            assertEquals("血战"+n+"人",catalog.stream().filter(g->((Number)g.get("gameId")).intValue()==identity.gameId()).findFirst().orElseThrow().get("displayName"));
            var game=repo.require(identity.gameId(),null,identity.playVersion(),"3.8.8");
            var deck=SharedTrusteeAndExchangeOpeningTest.field(game,"xmlGroup_10000002");
            var choices=SharedTrusteeAndExchangeOpeningTest.rows(deck,"options");
            for(var choice:choices){
                assertEquals(n,((List<?>)choice.get("parameters")).getFirst());
                for(int roundIndex:List.of(2,3,4)){
                    var locked=repo.normalize(game,Map.of("xmlGroup_10000002",choice.get("value"),"xmlGroup_10000001",roundIndex));
                    assertEquals(n,locked.get("playerNum"));
                    assertEquals(n+roundIndex,locked.get("xmlRoomCardCost"));
                    assertEquals(game.id(),((Number)SharedTrusteeAndExchangeOpeningTest.map(MahjongIdentity.referenceRules(locked)).get("gameId")).longValue());
                }
            }
            assertThrows(RuntimeException.class,()->repo.normalize(game,Map.of("xmlGroup_10000002",choices.size())));
        }
    }

    @Test void allThreeRealAuthoritiesCanJoinStartAndRestoreWithoutChangingIdentity() {
        long room=33000;
        for(var identity:List.of(MahjongIdentity.FOUR,MahjongIdentity.THREE,MahjongIdentity.TWO)){
            long roomId=++room;
            var game=repo.require(identity.gameId(),null,identity.playVersion(),"3.8.8");
            var locked=repo.normalize(game, Map.of());
            var descriptor=descriptor(identity,identity.gameCode());
            var provider=MahjongCatalogRuntimeRegistry.providerFor(descriptor).orElseThrow();
            var wrong=new LinkedHashMap<String,Object>(locked);wrong.put("playerNum",1);
            assertThrows(IllegalArgumentException.class,()->provider.createAuthoritativeSession(
                    new RoomCreationContext(roomId,10,RulePayload.copyOf(wrong))));
            var table=provider.createAuthoritativeSession(new RoomCreationContext(roomId,10,RulePayload.copyOf(locked))).orElseThrow();
            int n=identity.fixedPlayers();
            for(int i=0;i<n;i++){
                table.execute(command(identity,roomId,i,"join",i*2L+1));
                table.execute(command(identity,roomId,i,"ready",i*2L+2));
            }
            table.execute(command(identity,roomId,0,"start",100));
            var restored=provider.restoreAuthoritativeSession(table.authoritativeState()).orElseThrow();
            assertEquals(1,restored.viewFor(10).get("roundNo"));
            assertEquals(table.stateVersion(),restored.stateVersion());
            assertEquals(((Number)table.viewFor(10).get("gameId")).intValue(),identity.gameId());
            var beforeView=new LinkedHashMap<>(table.viewFor(10));
            var afterView=new LinkedHashMap<>(restored.viewFor(10));
            // The reported wall clock is sampled at each request; the stored operation deadline is not.
            beforeView.remove("serverEpochMillis");afterView.remove("serverEpochMillis");
            assertEquals(beforeView,afterView);
        }
    }

    @Test void legacyAndReusedIdsCannotBeMistakenForNewTables() {
        assertTrue(MahjongCatalogRuntimeRegistry.providerFor(descriptor(MahjongIdentity.NUMBERED,"mahjong1000")).isPresent());
        assertTrue(MahjongCatalogRuntimeRegistry.providerFor(descriptor(MahjongIdentity.THREE,"chengdu1001")).isEmpty());
        assertThrows(RuntimeException.class,()->repo.require(1001,null,"chengdu1001-v1.0.0","3.8.8"));
        assertThrows(RuntimeException.class,()->MahjongCreateAdmission.check(1001,"chengdu1001-v1.0.0",null));
    }
    @Test void frozenParentLiangshanMoveDoesNotChangeAnyRuleOrCost() {
        var baseline=System.getProperty("xml.baseline");
        org.junit.jupiter.api.Assumptions.assumeTrue(baseline!=null,"requires frozen generation-37 input");
        var root=java.nio.file.Path.of(baseline);
        var original=new XmlGameConfigurationRepository(root,root.resolve("chessGame_1_allgame.xml"),new ObjectMapper());
        var before=original.require(2003,null,"liangshan2003-v1.0.0","3.8.8");
        var after=repo.require(2003,null,"liangshan2003-v1.0.0","3.8.8");
        var oldData=SharedTrusteeAndExchangeOpeningTest.map(before.configuration().get("xmlGroupData"));
        var newData=SharedTrusteeAndExchangeOpeningTest.map(after.configuration().get("xmlGroupData"));
        for(String key:List.of("fields","groups","definitions","roomCardCosts")) assertEquals(oldData.get(key),newData.get(key),key);
        var expected=new LinkedHashMap<>(SharedTrusteeAndExchangeOpeningTest.map(original.normalize(before,Map.of())));
        var actual=new LinkedHashMap<>(SharedTrusteeAndExchangeOpeningTest.map(repo.normalize(after,Map.of())));
        var oldPdk=new LinkedHashMap<>(SharedTrusteeAndExchangeOpeningTest.map(expected.get("_pdkOpeningV1")));
        var newPdk=new LinkedHashMap<>(SharedTrusteeAndExchangeOpeningTest.map(actual.get("_pdkOpeningV1")));
        // The mapped filename changes the signed identity metadata, not the playable rules.
        oldPdk.remove("sourceHash");newPdk.remove("sourceHash");
        expected.put("_pdkOpeningV1",oldPdk);actual.put("_pdkOpeningV1",newPdk);
        assertEquals(expected,actual);
    }
    private static GameDescriptor descriptor(MahjongIdentity id,String code){
        return new GameDescriptor(id.gameId(),code,code,GameCategory.MAHJONG,MahjongIdentity.FAMILY,RegionScope.CITY,"SC","CD",id.playVersion());
    }
    private static GameCommandRequest command(MahjongIdentity id,long room,int seat,String action,long seq){
        return new GameCommandRequest(MahjongIdentity.DISPATCH,"split-"+seq,seq,room,0,id.playVersion(),
            Integer.toString((seat+1)*10),seat,Map.of("action",action,"payload",Map.of()));
    }
}
