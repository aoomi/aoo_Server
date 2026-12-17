package com.aoo.bcg.mahjong;

import com.aoo.bcg.gamespi.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class MahjongTableLifecycleTest {
    private static final long ROOM = 621309;
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    @Test void configuredProfileDoesNotDependOnTheCityOrItsWireRoute() {
        var source=MahjongRegionRuntimeProfiles.find("mahjong1000").orElseThrow();
        var other=new MahjongRegionRuntimeProfile(1800,"fixture",source.family(),source.archetype(),
                "CITY/TEST/TEST",Set.of("table-settlement"),source.lifecycleComponents(),source.sourceStatus(),
                source.sourceEvidence(),source.allowedCreateFields(),source.configSchemaHash());
        assertTrue(other.usesTableSettlement());
        assertEquals("mahjong.fixture.dispatch",CatalogMahjongFamilyProvider.dispatch(other,"fixture-v1"));
        var rows=Map.of("10",Map.of("array",List.of(2,7,520045,2)), "8",Map.of("array",List.of(8,3)),
                "7",Map.of("array",List.of(4)),"2",Map.of("array",List.of(2)),
                "1",Map.of("array",List.of(1)),"52",Map.of("array",List.of(10)));
        var data=new HashMap<String,Object>();
        data.put("gameId",1800);
        data.put("source",MahjongRuleConfig.SOURCE);
        data.put("valuesByType",rows);
        data.put("definitions",Map.of("520045",Map.of("array",java.util.stream.IntStream.range(0,18).boxed().toList())));
        var rules=Map.<String,Object>of("chengduReferenceRules",data);
        assertInstanceOf(ConfiguredMahjongRuleSet.class,new ProfiledMahjongRuleFamily(other,rules).ruleSet());
        assertThrows(IllegalArgumentException.class,()->new ProfiledMahjongRuleFamily(source,rules));
    }

    @Test void currentAndHistoricalRoundsRestoreAndReplayForEverySeatCount() throws Exception {
        for(int seats=2;seats<=4;seats++){
            var expected=play(ChengduMahjongIdentity.NUMBERED,seats);
            assertEquals(expected,play(ChengduMahjongIdentity.HISTORICAL,seats));
        }
    }

    @SuppressWarnings("unchecked")
    private Map<Long,Long> play(ChengduMahjongIdentity id,int seats) throws Exception {
        var desc=new GameDescriptor(id.gameId(),id.gameCode(),"fixture",GameCategory.MAHJONG,
                ChengduMahjongIdentity.FAMILY,RegionScope.CITY,"SC","CD",id.playVersion());
        var provider=(CatalogMahjongFamilyProvider)MahjongCatalogRuntimeRegistry.providerFor(desc).orElseThrow();
        var profile=provider.profile();
        var rules=RulePayload.copyOf(Map.of("playerNum",seats,"shuffleSeed",31,"setCount",2));
        var context=new RoomCreationContext(ROOM,10,rules);
        CatalogMahjongFamilySession game;
        if(id.equals(ChengduMahjongIdentity.HISTORICAL)){
            assertThrows(IllegalArgumentException.class,()->provider.roomFactory().create(context));
            var saved=new CatalogMahjongFamilySession(ROOM,10,rules,profile,id.playVersion()).authoritativeState();
            game=(CatalogMahjongFamilySession)provider.restoreAuthoritativeSession(saved).orElseThrow();
        }else game=(CatalogMahjongFamilySession)provider.createAuthoritativeSession(context).orElseThrow();
        long seq=1;
        for(int i=0;i<seats;i++)game.execute(step(profile,ROOM,seq++,1,i,10L*(i+1),"join",Map.of()));
        for(int i=0;i<seats;i++)game.execute(step(profile,ROOM,seq++,0,i,10L*(i+1),"ready",Map.of()));
        game.execute(step(profile,ROOM,seq++,1,0,10,"start",Map.of()));
        Map<Long,Long> totals=new TreeMap<>();
        for(int round=1;round<=2;round++){
            game=reconnect(provider,game,seats);
            var base=StatePayload.copyOf(game.authoritativeState());
            seq=playRoundToSettlement(game,profile,ROOM,round,seq);
            var view=game.viewFor(10);
            assertEquals(true,view.get("roundScored"));
            assertEquals(round==2,view.get("roomFinished"));
            assertEquals(round,view.get("completedRounds"));
            ((Map<Long,Long>)view.get("roundScoreDelta")).forEach((k,v)->totals.merge(k,v,Long::sum));
            assertEquals(totals,view.get("totalScore"));
            assertEquals(0L,totals.values().stream().mapToLong(Long::longValue).sum());
            assertEquals(game.authoritativeState(),provider.eventReplayProvider().orElseThrow().replay(base,game.recordedEvents()).asMap());
            game=reconnect(provider,game,seats);
            if(round==1)for(int i=0;i<seats;i++){
                game.execute(step(profile,ROOM,seq++,round,i,10L*(i+1),"continue",Map.of()));
                game=reconnect(provider,game,seats);
                assertEquals(i+1==seats?2:1,game.viewFor(10).get("roundNo"));
            }
        }
        return totals;
    }
    @SuppressWarnings("unchecked")
    private CatalogMahjongFamilySession reconnect(GameProvider provider,CatalogMahjongFamilySession game,int seats) throws Exception {
        Map<String,Object> state=JSON.readValue(JSON.writeValueAsBytes(game.authoritativeState()),Map.class);
        var restored=(CatalogMahjongFamilySession)provider.restoreAuthoritativeSession(state).orElseThrow();
        for(int i=1;i<=seats;i++)assertEquals(game.viewFor(i*10L),restored.viewFor(i*10L));
        return restored;
    }
    private static GameCommandRequest step(MahjongRegionRuntimeProfile p,long room,long seq,int round,int seat,long player,String action,Map<String,Object>payload){
        var id=p.gameId()==1000?ChengduMahjongIdentity.NUMBERED:ChengduMahjongIdentity.HISTORICAL;
        return new GameCommandRequest(ChengduMahjongIdentity.DISPATCH,"request"+seq,seq,room,round,id.playVersion(),String.valueOf(player),seat,Map.of("action",action,"payload",payload));
    }
    static long playRoundToSettlement(AuthoritativeGameSession session, MahjongRegionRuntimeProfile profile,
                                      long room, int round, long sequence) {
        var wins = new StandardMahjongWinDetector();
        for (int attempt=0; attempt<600; attempt++) {
            var authority = (Map<?,?>) session.authoritativeState().get("mahjongAuthority");
            var state = (MahjongState) authority.get("state");
            if (state.finished()) return sequence;
            int seat = state.currentSeat();
            String action;
            Map<String,Object> payload = Map.of();
            if (!state.window().isEmpty()) {
                var candidates = state.window().candidates();
                var winner = candidates.entrySet().stream()
                        .filter(entry -> entry.getValue().contains(MahjongOperation.HU))
                        .map(Map.Entry::getKey).min(Integer::compare);
                seat = winner.orElseGet(() -> Collections.min(candidates.keySet()));
                action = winner.isPresent() ? "hu" : "pass";
                if (winner.isPresent()) payload = Map.of("tile",state.lastDiscard());
            } else if (state.currentSeatHasDrawn()) {
                var hand = state.hands().get(seat);
                boolean won = wins.isWinning(hand,state.lastDrawnTile());
                action = won ? "hu" : "discard";
                payload = Map.of("tile", won ? state.lastDrawnTile() : hand.getLast());
            } else {
                assertFalse(state.wall().isEmpty(),"wall exhausted before settlement");
                action = "draw";
            }
            session.execute(step(profile,room,sequence++,round,seat,10L*(seat+1),action,payload));
        }
        return fail("round did not settle within command bound");
    }
}
