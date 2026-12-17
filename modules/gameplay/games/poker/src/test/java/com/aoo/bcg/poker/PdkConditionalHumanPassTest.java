package com.aoo.bcg.poker;

import com.aoo.bcg.gamespi.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

final class PdkConditionalHumanPassTest {
    static final long ROOM=507, OWNER=70, GUEST=80;
    static final String VERSION="liangshan2003-v1.0.0";

    @Test void exactReleasedRegionalAuthorityRejectsAutomaticPassWhenAnyLegalResponseExists() {
        var room=liangshanResponse(List.of(109,207));
        long version=room.stateVersion();
        assertThrows(IllegalStateException.class,()->request(room,1,"pass",automatic(room)));
        assertEquals(version,room.stateVersion());
        assertEquals(1,turn(room).currentSeat());
        request(room,1,"play",Map.of("cards",List.of(109)));
        assertEquals(1,turn(room).hands().get(1).size(),"ordinary legal card remains manually playable");
    }

    @Test void noLegalResponseAcceptsExactlyOneCurrentConditionalPassAndRejectsStaleIdentity() {
        var room=liangshanResponse(List.of(107,207));
        long version=room.stateVersion();
        assertThrows(SecurityException.class,()->request(room,0,"pass",automatic(room),GUEST));
        var stale=new HashMap<>(automatic(room));stale.put("trickId",99);
        assertThrows(IllegalStateException.class,()->request(room,1,"pass",stale));
        assertEquals(version,room.stateVersion());
        var previous=automatic(room);
        request(room,1,"pass",previous);
        assertEquals(version+1,room.stateVersion());
        assertNull(turn(room).previous());
        assertThrows(IllegalStateException.class,()->request(room,1,"pass",previous));
        assertThrows(IllegalStateException.class,()->request(room,0,"pass",automatic(room)));
        assertEquals(version+1,room.stateVersion());
    }

    @Test void regionalServerTimerPassesAnUnconnectedSeatOnlyWhenNoLegalCardExists() {
        var room=liangshanResponse(List.of(107,207));
        var due=room.operationDeadline().deadline();long version=room.stateVersion();
        assertTrue(room.tickLifecycle(due));
        assertEquals(version+1,room.stateVersion());
        assertEquals(0,turn(room).currentSeat());assertNull(turn(room).previous());
        assertEquals(List.of(107,207),turn(room).hands().get(1));
        assertFalse(room.tickLifecycle(due),"the same due timestamp cannot act again");
    }

    @Test void differentlySizedBombIsStillALegalResponse() {
        var room=liangshanResponse(List.of(107,207,307,407));
        assertThrows(IllegalStateException.class,()->request(room,1,"pass",automatic(room)),
                "four-card bomb can beat a single; pruning cannot only check the same length");
        request(room,1,"play",Map.of("cards",List.of(107,207,307,407)));
        assertTrue(turn(room).hands().get(1).isEmpty());
    }

    @Test void measureLongestPublishedNoResponseSearch() {
        var identity=GameIdentityPolicy.currentById(2002).orElseThrow();
        var options=Map.<String,Object>of("playerCount",2,"roundCount",8,"operationTime",10,"playRule",List.of());
        var previous=new CardCombination("STRAIGHT",14,List.of(107,108,109,110,111,112,113,114));
        var room=publishedResponse(identity,options,List.of(104,204,304),
                List.of(105,205,307,407,309,409,311,411,313,413,314,115,106,206,305,306),previous);
        assertEquals(16,turn(room).hands().get(1).size());
        long start=System.nanoTime();request(room,1,"pass",automatic(room));long nanos=System.nanoTime()-start;
        assertNull(turn(room).previous());
        System.out.printf(Locale.ROOT,"[PdkHumanPassFixture] published16 no-response straight8 wallClockMs=%.2f%n",nanos/1e6);
        assertTrue(nanos < 2_000_000_000L,"bounded search should not monopolize the ordered room queue");
    }

    @Test void timedOrdinaryHumanWithCardsRetainsTheSameHandAndMayManuallyPassOnTheOpenTurn() {
        var room=liangshanResponse(List.of(109,207));
        var original=turn(room);var due=room.operationDeadline().deadline();
        assertTrue(room.tickLifecycle(due));
        assertEquals(original,turn(room));
        assertTrue(room.operationDeadline().deadline().isAfter(due));
        assertFalse(room.tickLifecycle(due));
        request(room,1,"pass",Map.of());
        assertEquals(0,turn(room).currentSeat(),"the existing manual PASS is not reinterpreted as an automatic pass");
    }

    @Test void canStillManuallyPlayAfterOrdinaryTimerExpires() {
        var room=liangshanResponse(List.of(109,207));
        var due=room.operationDeadline().deadline(); var remaining=turn(room).hands().get(1).size();
        assertTrue(room.tickLifecycle(due));assertEquals(remaining,turn(room).hands().get(1).size());
        request(room,1,"play",Map.of("cards",List.of(109)));
        assertEquals(remaining-1,turn(room).hands().get(1).size());
    }

    @Test void nativeRegistryPublishesTheCheckedPassMarkerForEachOf28PdkPlayVersions() {
        for(int id=2001;id<=2028;id++) {
            var identity=GameIdentityPolicy.currentById(id).orElseThrow();
            var provider=provider(identity);
            var room=provider.roomFactory().create(id==2001||id==2003?XmlFixture.load(identity.gameCode(),ROOM,OWNER):new RoomCreationContext(ROOM,OWNER,Map.of())).requireAuthoritativeSession();
            assertEquals(true,room.viewFor(OWNER).get("authoritativeAutomaticPass"),identity.playVersion());
        }
    }

    private static PokerAuthoritativeSession liangshanResponse(List<Integer> responseHand) {
        var options=Map.<String,Object>of("playerCount",2,"roundCount",8,"operationTime",15,
                "robDealerRule","no_compete","roomRestriction",List.of(),"directWinPatterns",List.of());
        return publishedResponse(GameIdentityPolicy.currentById(2003).orElseThrow(),options,
                List.of(114,214,314),responseHand,new CardCombination("SINGLE",8,List.of(108)));
    }

    private static PokerAuthoritativeSession publishedResponse(GameIdentityPolicy.PublishedIdentity identity,
            Map<String,Object> options,List<Integer> leadingHand,List<Integer> responseHand,CardCombination previous) {
        var provider=provider(identity);
        var fresh=(PokerAuthoritativeSession)provider.roomFactory().create(identity.gameId()==2003?XmlFixture.load("liangshan2003-plain",ROOM,OWNER):identity.gameId()==2001?XmlFixture.load("chengdu2001-enabled",ROOM,OWNER):new RoomCreationContext(ROOM,OWNER,options)).requireAuthoritativeSession();
        request(fresh,1,"join",Map.of());
        request(fresh,0,"ready",Map.of());request(fresh,1,"ready",Map.of());
        Map<String,Object> saved=new LinkedHashMap<>(fresh.authoritativeState());
        // Controlled physical cards and comparison in a genuine authority
        // restored through the published provider. No synthetic legality oracle.
        saved.put("state",new PokerTurnState(Map.of(0,leadingHand,1,responseHand),1,previous,0,Set.of(),false,-1));
        saved.put("plays",Map.of(0,1,1,0));saved.put("trickId",7);
        saved.put("playedCards",List.of(previous));
        saved.put("playedCardsBySeat",Map.of(0,previous.cards()));
        saved.put("playedCardCounts",Map.of(0,previous.cards().size(),1,0));
        var undealt = new ArrayList<Integer>();
        for (Object card : (Collection<?>)saved.get("undealtCards")) undealt.add((Integer)card);
        for (var hand : turn(fresh).hands().values()) undealt.addAll(hand);
        for (var zone : List.of(leadingHand, responseHand, previous.cards()))
            for (Integer card : zone) assertTrue(undealt.remove(card), "fixture card outside deck");
        saved.put("undealtCards", undealt);
        saved.put("operationDeadline",Map.of("operationId","fixture-current","seatId",1,
                "deadlineEpochMillis",fresh.operationDeadline().deadline().toEpochMilli()));
        saved.remove("activeRequiredFirstCard");
        return (PokerAuthoritativeSession)provider.restoreAuthoritativeSession(saved).orElseThrow();
    }

    private static GameProvider provider(GameIdentityPolicy.PublishedIdentity id) {
        return PokerCatalogRuntimeRegistry.providerFor(new GameDescriptor(id.gameId(),id.gameCode(),id.gameCode(),
                GameCategory.POKER,id.family(),RegionScope.CITY,"sichuan","",id.playVersion())).orElseThrow();
    }

    private static Map<String,Object> automatic(PokerAuthoritativeSession room) {
        return Map.of("automaticPass",true,"expectedStateVersion",room.stateVersion(),
                "trickId",room.authoritativeState().get("trickId"),"operationId",room.operationDeadline().operationId());
    }
    private static PokerTurnState turn(PokerAuthoritativeSession room) {return (PokerTurnState)room.authoritativeState().get("state");}
    private static void request(PokerAuthoritativeSession room,int seat,String action,Map<String,Object> body) {
        request(room,seat,action,body,seat==0?OWNER:GUEST);
    }
    private static void request(PokerAuthoritativeSession room,int seat,String action,Map<String,Object> body,long actor) {
        long seq=room.stateVersion()+1;
        room.execute(new GameCommandRequest("common.room."+action+"_req","fixture-"+seq,seq,ROOM,1,
                String.valueOf(room.authoritativeState().get("ruleVersion")),Long.toString(actor),seat,body));
    }
}
