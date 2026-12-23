package com.aoo.bcg.mahjong;

import com.aoo.bcg.gamespi.AuthoritativeGameSession;
import com.aoo.bcg.gamespi.GameCategory;
import com.aoo.bcg.gamespi.GameCommandRequest;
import com.aoo.bcg.gamespi.GameDescriptor;
import com.aoo.bcg.gamespi.GameProvider;
import com.aoo.bcg.gamespi.RegionScope;
import com.aoo.bcg.gamespi.RoomCreationContext;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class MahjongPassedPongTest {
    private static final long ROOM=910083L;
    private static final String VERSION="mahjong1000-v1.0.0";
    private static final GameProvider PROVIDER=MahjongCatalogRuntimeRegistry.providerFor(new GameDescriptor(
            1000,"mahjong1000","成都麻将",GameCategory.MAHJONG,"mahjong:xue-zhan",
            RegionScope.CITY,"SC","CD",VERSION)).orElseThrow();
    private static final Map<Integer,List<Integer>> HANDS=Map.of(
            0,List.of(11,13,15,17,19,22,24,26,28,29,31,33,35,39),
            1,List.of(11,12,14,16,18,21,23,25,27,31,34,36,38),
            2,List.of(11,11,12,14,16,18,19,21,21,22,24,28,35));

    @Test void sameTileUnavailableBeforeOwnTouchEvenAfterJsonRecovery() throws Exception {
        var room=start(true);
        assertTrue(actions(room,2).contains("PENG"));
        send(room,2,"pass",Map.of());
        send(room,1,"draw",Map.of());
        assertFalse(room.viewFor(10).containsKey("passedPongTiles"));
        assertEquals(Map.of(2,List.of(11)),ledger(room).get("passedPongTiles"));
        var restored=reconnect(room);
        send(restored,1,"discard",Map.of("tile",11));
        assertEquals(List.of("DRAW"),actions(restored,2));
        assertThrows(IllegalStateException.class,()->peng(restored,11));
        send(restored,2,"draw",Map.of());
        assertFalse(ledger(restored).containsKey("passedPongTiles"));
    }

    @Test void scoringOrFutureTurnsDoNotReplaceActualDrawOrSuccessfulDifferentPong() {
        var room=start(true);
        send(room,2,"pass",Map.of());
        send(room,1,"draw",Map.of());
        send(room,1,"discard",Map.of("tile",21));
        assertTrue(actions(room,2).contains("PENG"),"passing 11 does not block 21");
        assertThrows(IllegalStateException.class,()->peng(room,11));
        assertEquals(Map.of(2,List.of(11)),ledger(room).get("passedPongTiles"),"failed claims are not a touch");
        peng(room,21);
        assertFalse(ledger(room).containsKey("passedPongTiles"),"clears immediately before discarding");
        assertEquals(List.of("DISCARD"),actions(room,2));
    }

    @Test void disabledKeepsPriorPengAndDoesNotWriteARestriction() {
        var room=start(false);
        send(room,2,"pass",Map.of());
        send(room,1,"draw",Map.of());
        send(room,1,"discard",Map.of("tile",11));
        assertTrue(actions(room,2).contains("PENG"));
        peng(room,11);
        assertFalse(ledger(room).containsKey("passedPongTiles"));
    }

    @SuppressWarnings("unchecked")
    private static AuthoritativeGameSession start(boolean enabled) {
        var types = new LinkedHashMap<String,Object>();
        Map.of(10,List.of(3,13,51009001,3),8,List.of(8,3),7,List.of(3),
                2,List.of(2),1,List.of(0),52,List.of(15)).forEach((type,array)->
                types.put(type.toString(),Map.of("array",array)));
        if(enabled) types.put("83",Map.of("ruleId",51008301,"array",List.of(1)));
        var locked=Map.of("source",MahjongRuleConfig.SOURCE,"gameId",1000,"valuesByType",types,
                "definitions",Map.of("51009001",Map.of("array",IntStream.range(0,27).boxed().toList()),
                    "51008301",Map.of("array",List.of(1))));
        var fixture=PROVIDER.createAuthoritativeSession(new RoomCreationContext(ROOM,10,
                Map.of("playerNum",3,"setCount",8,"mahjongReferenceRules",locked))).orElseThrow();
        var top=new LinkedHashMap<>(fixture.authoritativeState());
        var core=new LinkedHashMap<>((Map<String,Object>)top.get("mahjongAuthority"));
        core.put("state",new MahjongState(List.of(32,37,39,27,33,36),HANDS,0,true,-1,-1,
                MahjongOperationWindow.empty(),false,-1,Map.of(),Set.of(),39,
                MahjongRegionalRules.OpeningSelections.empty()));
        core.put("players",Map.of(0,10L,1,11L,2,12L));
        core.put("roundNo",1);
        top.put("phase","PLAYING");
        top.put("roundNo",1);
        top.put("mahjongAuthority",core);
        var room=PROVIDER.restoreAuthoritativeSession(top).orElseThrow();
        send(room,0,"discard",Map.of("tile",11));
        return room;
    }
    private static Map<?,?> ledger(AuthoritativeGameSession room){
        return (Map<?,?>)((Map<?,?>)room.authoritativeState().get("mahjongAuthority")).get("referenceLedger");
    }
    private static AuthoritativeGameSession reconnect(AuthoritativeGameSession room) throws Exception {
        ObjectMapper json=new ObjectMapper();
        Map<String,Object> saved=json.readValue(json.writeValueAsBytes(room.authoritativeState()),new TypeReference<>(){});
        return PROVIDER.restoreAuthoritativeSession(saved).orElseThrow();
    }
    private static List<?> actions(AuthoritativeGameSession room,int seat){
        return (List<?>)room.viewFor(10+seat).get("legalActions");
    }
    private static void peng(AuthoritativeGameSession room,int tile) {
        send(room,2,"peng",Map.of("consumedTiles",List.of(tile,tile)));
    }
    private static void send(AuthoritativeGameSession room,int seat,String action,Map<String,Object> payload) {
        long version=room.stateVersion();
        room.execute(new GameCommandRequest("mahjong.mahjong1000.dispatch",action+"-"+version,version+1,
                ROOM,1,VERSION,Long.toString(10L+seat),seat,Map.of("action",action,"payload",payload)));
    }
}
