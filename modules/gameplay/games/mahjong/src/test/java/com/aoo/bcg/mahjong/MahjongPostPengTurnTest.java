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
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class MahjongPostPengTurnTest {
    private static final long ROOM = 100151L;
    private static final String VERSION = "mahjong1000-v1.0.0";
    private static final List<Integer> WALL = List.of(39,37,38,36,27,28,31,33);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int CLAIM = 11, QUAD = 15;
    private static final Map<Integer,List<Integer>> HANDS = Map.of(
        0,List.of(11,12,14,16,18,21,22,24,26,28,31,32,34,35),
        1,List.of(11,11,11,15,15,15,15,13,17,19,23,25,33),
        2,List.of(12,14,16,18,21,23,25,27,29,31,33,35,36),
        3,List.of(13,17,19,22,24,26,28,29,32,34,36,37,38));
    private static final GameProvider PROVIDER = MahjongCatalogRuntimeRegistry.providerFor(new GameDescriptor(
        1000,"mahjong1000","成都麻将",GameCategory.MAHJONG,"mahjong:xue-zhan",RegionScope.CITY,"SC","CD",VERSION))
        .orElseThrow();

    @Test void pengAllowsOnlyDiscardEvenWithTwoSelfKongShapesAndAfterJsonReconnect() throws Exception {
        for(int n=2;n<=4;n++) {
            var room=offered(n);
            long offered=room.stateVersion();
            assertTrue(actions(room.viewFor(11)).containsAll(List.of("GANG","PENG","PASS")));
            assertEquals(List.of(candidate(2,CLAIM)),room.viewFor(11).get("gangCandidates"));
            var after=peng(room);
            assertTrue(Boolean.TRUE.equals(after.get("currentSeatHasDrawn")), "eligible to discard, not a draw");
            assertEquals(0,after.get("lastDrawnTile"));
            assertEquals(List.of("DISCARD"),actions(after));
            assertEquals(List.of(),after.get("gangCandidates"));
            assertEquals(WALL.size(),after.get("wallRemaining"));
            assertEquals(List.of(),room.viewFor(10).get("gangCandidates"));
            assertThrows(IllegalStateException.class,()->send(room,1,"gang",gang(2,CLAIM,offered)));
            var saved=room.authoritativeState();
            assertThrows(IllegalStateException.class,()->send(room,1,"gang",gang(3,CLAIM,room.stateVersion())));
            assertThrows(IllegalStateException.class,()->send(room,1,"gang",gang(4,QUAD,room.stateVersion())));
            assertThrows(IllegalStateException.class,()->send(room,1,"draw",Map.of()));
            assertThrows(IllegalStateException.class,()->send(room,1,"pass",Map.of("selfOption",true,"stateVersion",room.stateVersion())));
            assertEquals(saved,room.authoritativeState());
            var reconnect=restore(room);
            assertEquals(List.of("DISCARD"),actions(reconnect.viewFor(11)));
            assertEquals(List.of(),reconnect.viewFor(11).get("gangCandidates"));
            assertThrows(IllegalStateException.class,()->send(reconnect,1,"gang",gang(3,CLAIM,reconnect.stateVersion())));
            assertDoesNotThrow(()->send(reconnect,1,"discard",Map.of("tile",13)));
        }
    }

    @Test void nextRealDrawReturnsBothKongTypesAndReplacementCanStillChain() {
        for(int n=2;n<=4;n++) {
            var room=ownNextDraw(n);
            var viewed=room.viewFor(11);
            assertEquals(WALL.get(n-1),viewed.get("lastDrawnTile"));
            assertEquals(List.of(candidate(3,CLAIM),candidate(4,QUAD)),viewed.get("gangCandidates"));
            var added=send(room,1,"gang",gang(3,CLAIM,room.stateVersion()));
            assertEquals(WALL.getLast(),added.get("lastDrawnTile"));
            assertEquals(List.of(candidate(4,QUAD)),added.get("gangCandidates"));
            var concealed=send(room,1,"gang",gang(4,QUAD,room.stateVersion()));
            assertEquals(List.of(),concealed.get("gangCandidates"));
            assertEquals(WALL.size()-n-2,concealed.get("wallRemaining"));
            List<?> sets=(List<?>)((Map<?,?>)concealed.get("melds")).get(1);
            assertEquals(2,sets.size());
            assertEquals(0,((Map<?,?>)sets.getFirst()).get("sourceSeat"));
            assertEquals(1,((Map<?,?>)sets.getLast()).get("sourceSeat"));
        }
    }

    @Test void acceptedConcealedKongShowsOnlyItsRealTopToTheOtherSeatedPlayers() throws Exception {
        for(int n=2;n<=4;n++) {
            var room=ownNextDraw(n);
            var before=room.viewFor(10);
            send(room,1,"gang",gang(3,CLAIM,room.stateVersion()));
            send(room,1,"gang",gang(4,QUAD,room.stateVersion()));
            var own=room.viewFor(11);
            assertEquals(List.of(QUAD,QUAD,QUAD,QUAD),lastMeldTiles(own,1));
            assertEquals(List.of(0,0,0,0),lastMeldTiles(room.viewFor(0),1));
            assertEquals(List.of(0,0,0,0),lastMeldTiles(room.viewFor(98765),1));
            var restored=restore(room);
            for(int seat=0;seat<n;seat++) {
                if(seat==1) continue;
                long viewer=10L+seat;
                var projected=room.viewFor(viewer);
                assertEquals(List.of(0,0,0,QUAD),lastMeldTiles(projected,1));
                assertEquals(projected.get("melds"),restored.viewFor(viewer).get("melds"));
                for(var other:((Map<?,?>)projected.get("seats")).entrySet()){
                    if(other.getKey().equals(seat)) continue;
                    List<?> hidden=(List<?>)((Map<?,?>)other.getValue()).get("cards");
                    assertTrue(hidden.stream().allMatch(tile->tile.equals(0)));
                }
            }
            assertFalse(Boolean.TRUE.equals(before.get("finished")));
            assertFalse(Boolean.TRUE.equals(own.get("finished")));
        }
    }

    private static List<?> lastMeldTiles(Map<String,Object> view,int seat) {
        var slot=(List<?>)((Map<?,?>)view.get("melds")).get(seat);
        return (List<?>)((Map<?,?>)slot.getLast()).get("tiles");
    }

    @Test void bothGangAndSelfPassRejectLossyVersionWithoutMutation(){
        var offer=offered(3);
        var draw=ownNextDraw(3);
        for(var room:List.of(offer,draw)){
            long version=room.stateVersion();
            for(Number bad:List.of(version+0.5,new java.math.BigDecimal(version+".0000000000000000001"),java.math.BigInteger.ONE.shiftLeft(64).add(java.math.BigInteger.valueOf(version)),version-1)){
                var payload=new LinkedHashMap<String,Object>();
                if(room==offer)payload.putAll(gang(2,CLAIM,version));else payload.put("selfOption",true);
                payload.put("stateVersion",bad);
                assertThrows(IllegalStateException.class,()->send(room,1,room==offer?"gang":"pass",payload));
                assertEquals(version,room.stateVersion());
            }
        }
    }
    @Test void originalPointKongStillWorksBeforePengAndDoesNotBlockReplacementWindow() {
        for(int n=2;n<=4;n++) {
            var room=offered(n);
            var after=send(room,1,"gang",gang(2,CLAIM,room.stateVersion()));
            assertEquals(WALL.getLast(),after.get("lastDrawnTile"));
            assertEquals(WALL.size()-1,after.get("wallRemaining"));
            assertEquals(List.of(candidate(4,QUAD)),after.get("gangCandidates"));
            List<?> sets=(List<?>)((Map<?,?>)after.get("melds")).get(1);
            assertEquals(List.of(Map.of("operation","GANG","sourceSeat",0,"tiles",List.of(11,11,11,11))),sets);
        }
    }

    @Test void establishedSelfPassStillDeclinesTheRealDrawOptionsAndRestoresIt() throws Exception {
        var room=ownNextDraw(3);
        assertTrue(actions(room.viewFor(11)).containsAll(List.of("GANG","PASS")));
        send(room,1,"pass",Map.of("selfOption",true,"stateVersion",room.stateVersion()));
        var restored=restore(room);
        assertEquals(List.of("DISCARD"),actions(restored.viewFor(11)));
        assertEquals(List.of(),restored.viewFor(11).get("gangCandidates"));
        assertThrows(IllegalStateException.class,()->send(restored,1,"gang",gang(4,QUAD,restored.stateVersion())));
        assertDoesNotThrow(()->send(restored,1,"discard",Map.of("tile",23)));
    }

    @Test void simultaneousRequestsHaveZeroWinnersAfterPengAndOneOnARealDraw() throws Exception {
        var pending=offered(4);
        peng(pending);
        var before=pending.authoritativeState();
        assertEquals(0,race(pending));
        assertEquals(before,pending.authoritativeState(),"both invalid commands leave every authority field untouched");
        var normal=ownNextDraw(4);
        long start=normal.stateVersion();
        assertEquals(1,race(normal));
        assertEquals(start+1,normal.stateVersion());
        assertEquals(WALL.size()-5,normal.viewFor(11).get("wallRemaining"),"one and only one replacement drawn");
    }

    @Test void engineIndependentlyRequiresRealDrawForChengduButLeavesStandardFamilyUnchanged() {
        var chengdu=new ConfiguredMahjongRuleSet(new MahjongRuleConfig(types(2),definitions()));
        var regular=new StandardMahjongFamily(StandardMahjongConfig.defaults()).ruleSet();
        var engine=new MahjongCoreEngine();
        var offer=new MahjongState(WALL,Map.of(0,HANDS.get(0),1,HANDS.get(1)),0,false,CLAIM,0,
            new MahjongOperationWindow(Map.of(1,Set.of(MahjongOperation.PENG,MahjongOperation.GANG,MahjongOperation.PASS))),
            false,-1);
        var after=engine.execute(offer,new MahjongCommand(1,MahjongOperation.PENG,CLAIM,List.of(CLAIM,CLAIM)),chengdu);
        var add=new MahjongCommand(1,MahjongOperation.GANG,CLAIM,List.of(),3);
        var dark=new MahjongCommand(1,MahjongOperation.GANG,QUAD,List.of(),4);
        assertThrows(IllegalStateException.class,()->engine.execute(after,add,chengdu));
        assertThrows(IllegalStateException.class,()->engine.execute(after,dark,chengdu));
        assertDoesNotThrow(()->engine.execute(after,add,regular));
        assertDoesNotThrow(()->engine.execute(after,dark,regular));
        var firstDealer=after.replaceAll(after.wall(),after.hands(),1,true,-1,-1,after.window(),false,-1,
            after.melds(),after.winners(),13,after.openingSelections());
        assertDoesNotThrow(()->engine.execute(firstDealer,dark,chengdu),"opening dealer's real extra tile can still kong");
    }

    private static Map<Integer,List<Integer>> definitions() {
        return Map.of(520028,IntStream.range(0,27).boxed().toList());
    }
    private static Map<Integer,List<Integer>> types(int seats) {
        return Map.of(10,List.of(seats,13,520028,3),8,List.of(8,3),7,List.of(seats),
            2,List.of(2),1,List.of(1),52,List.of(10));
    }
    private static Map<String,Object> rows(Map<Integer,List<Integer>> values) {
        return values.entrySet().stream().collect(Collectors.toMap(e->e.getKey().toString(),e->Map.of("array",e.getValue())));
    }

    @SuppressWarnings("unchecked")
    private static AuthoritativeGameSession offered(int seats) {
        var rules=Map.of("source",MahjongRuleConfig.SOURCE,"gameId",1000,
            "valuesByType",rows(types(seats)),"definitions",rows(definitions()));
        var room=PROVIDER.createAuthoritativeSession(new RoomCreationContext(ROOM, 10,
            Map.of("playerNum",seats,"setCount",8,"mahjongReferenceRules",rules))).orElseThrow();
        var top=new LinkedHashMap<>(room.authoritativeState());
        var core=new LinkedHashMap<>((Map<String,Object>) top.get("mahjongAuthority"));
        var hands=new LinkedHashMap<Integer,List<Integer>>();
        var players=new LinkedHashMap<Integer,Long>();
        for(int i=0;i<seats;i++) {hands.put(i,HANDS.get(i));players.put(i,10L+i);}
        core.put("state",new MahjongState(WALL,hands,0,true,-1,-1,MahjongOperationWindow.empty(),false,-1,
            Map.of(),Set.of(),35,MahjongRegionalRules.OpeningSelections.empty()));
        core.put("roundNo",1);
        core.put("players",players);
        top.put("phase","PLAYING");
        top.put("roundNo",1);
        top.put("mahjongAuthority",core);
        var restored=PROVIDER.restoreAuthoritativeSession(top).orElseThrow();
        send(restored,0,"discard",Map.of("tile",CLAIM));
        return restored;
    }
    private static AuthoritativeGameSession ownNextDraw(int seats) {
        var room=offered(seats);
        peng(room);
        send(room,1,"discard",Map.of("tile",13));
        for(int i=0;i<seats-1;i++) {
            int seat=(2+i)%seats;
            assertEquals(List.of("DRAW"),actions(room.viewFor(10+seat)));
            var next=send(room,seat,"draw",Map.of());
            send(room,seat,"discard",Map.of("tile",next.get("lastDrawnTile")));
        }
        send(room,1,"draw",Map.of());
        return room;
    }
    private static int race(AuthoritativeGameSession room) throws Exception {
        long token=room.stateVersion();
        var barrier=new CyclicBarrier(2);
        try(var tasks=Executors.newFixedThreadPool(2)){
            var a=tasks.submit(()->attempt(room,barrier,gang(3,CLAIM,token)));
            var b=tasks.submit(()->attempt(room,barrier,gang(4,QUAD,token)));
            return a.get(5,TimeUnit.SECONDS)+b.get(5,TimeUnit.SECONDS);
        }
    }
    private static int attempt(AuthoritativeGameSession room,CyclicBarrier barrier,Map<String,Object> payload) throws Exception {
        barrier.await(5,TimeUnit.SECONDS);
        try {
            send(room,1,"gang",payload);
            return 1;
        } catch(IllegalStateException expected) {
            assertTrue(List.of("stale gang candidate","gang candidate is not available").contains(expected.getMessage()),expected::getMessage);
            return 0;
        }
    }
    private static AuthoritativeGameSession restore(AuthoritativeGameSession room) throws Exception {
        Map<String,Object> saved=JSON.readValue(JSON.writeValueAsBytes(room.authoritativeState()),new TypeReference<>(){});
        return PROVIDER.restoreAuthoritativeSession(saved).orElseThrow();
    }
    private static Map<String,Object> peng(AuthoritativeGameSession room) {
        return send(room,1,"peng",Map.of("consumedTiles",List.of(CLAIM,CLAIM)));
    }
    private static List<?> actions(Map<String,Object> view){return (List<?>)view.get("legalActions");}
    private static Map<String,Object> candidate(int type,int tile){return Map.of("type",type,"mahjongId",tile);}
    private static Map<String,Object> gang(int type,int tile,long version){return Map.of("type",type,"mahjongId",tile,"stateVersion",version);}
    private static Map<String,Object> send(AuthoritativeGameSession room,int seat,String action,Map<String,Object> payload) {
        long version=room.stateVersion();
        return room.execute(new GameCommandRequest("mahjong.mahjong1000.dispatch",
            action+"-"+version+"-"+payload.getOrDefault("type",0),version+1,ROOM,1,VERSION,
            Long.toString(10L+seat),seat,Map.of("action",action,"payload",payload))).body().asMap();
    }
}
