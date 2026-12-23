package com.aoo.bcg.poker;

import com.aoo.bcg.gamespi.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

final class PdkConditionalHumanPassTest {
    static final long ROOM=507, OWNER=70, GUEST=80;
    static final String VERSION="liangshan2003-v1.0.0";

    @Test void cancelWhileOthersCompeteLeavesTheirDealerWindowUntouched() {
        var room = dealerWithAutoSeat();
        int first = room.operationDeadline().seatId();
        assertTrue(room.tickLifecycle(room.operationDeadline().deadline()));
        int other = 1-first;
        var due = room.operationDeadline();
        assertEquals(other,due.seatId());
        assertEquals(true,room.authoritativeState().get("competeDealerPhase"));
        assertThrows(SecurityException.class,()->request(room,first,"trusteeship",
                Map.of("trusteeship",false),other==0?OWNER:GUEST));
        assertThrows(IllegalStateException.class,()->request(room,other,"trusteeship",Map.of("trusteeship",true)));
        request(room,first,"trusteeship",Map.of("trusteeship",false));
        assertEquals(due,room.operationDeadline());
        assertTrue(((Collection<?>)room.authoritativeState().get("hostingSeats")).isEmpty());
        var restored = (PokerAuthoritativeSession)XmlFixture.provider("liangshan2003")
                .restoreAuthoritativeSession(room.authoritativeState()).orElseThrow();
        assertEquals(due.toMap(),restored.operationDeadline().toMap());
        var saved = restored.authoritativeState();
        assertThrows(IllegalStateException.class,()->request(restored,first,"trusteeship",Map.of("trusteeship",false)));
        assertEquals(saved,restored.authoritativeState());
        assertFalse(restored.tickLifecycle(due.deadline().minusMillis(1)));
        assertTrue(restored.tickLifecycle(due.deadline()));
        assertEquals(other,restored.operationDeadline().seatId());
        assertNotEquals(due.operationId(),restored.operationDeadline().operationId());
        assertFalse(restored.tickLifecycle(due.deadline()));
    }

    @Test void cancelOwnDealerTrusteeRestoresManualTimeoutAndLetsOwnerDecide() {
        var room = dealerWithAutoSeat();
        // Move the synthetic three-expiry clock back to the real cancellation instant.
        var saved = new LinkedHashMap<>(room.authoritativeState());
        var active = new LinkedHashMap<String,Object>(room.operationDeadline().toMap());
        active.put("deadlineEpochMillis",System.currentTimeMillis()+1000);
        saved.put("operationDeadline",active);
        room=(PokerAuthoritativeSession)XmlFixture.provider("liangshan2003")
                .restoreAuthoritativeSession(saved).orElseThrow();
        var old = room.operationDeadline();
        var start = java.time.Instant.now();
        request(room,old.seatId(),"trusteeship",Map.of("trusteeship",false));
        var next = room.operationDeadline();
        assertEquals(old.seatId(),next.seatId());
        assertNotEquals(old.operationId(),next.operationId());
        assertFalse(next.deadline().isBefore(start.plusSeconds(14)));
        assertFalse(next.deadline().isAfter(java.time.Instant.now().plusSeconds(15)));
        assertEquals(true,room.authoritativeState().get("competeDealerPhase"));
        assertFalse(room.tickLifecycle(old.deadline()));
        request(room,old.seatId(),"rob_dealer",Map.of("compete",false));
        assertEquals(1-old.seatId(),room.operationDeadline().seatId());
    }

    private static PokerAuthoritativeSession dealerWithAutoSeat() {
        var ctx = XmlFixture.load("liangshan2003-plain",ROOM,OWNER);
        var rules = new LinkedHashMap<String,Object>(ctx.immutableRules().asMap());
        var book = new LinkedHashMap<Object,Object>((Map<?,?>)rules.get(PdkFrozenOpening.KEY));
        var types = new LinkedHashMap<Object,Object>((Map<?,?>)book.get("valuesByType"));
        var defaults = XmlFixture.load("liangshan2003",ROOM,OWNER);
        var from = (Map<?,?>)defaults.immutableRules().asMap().get(PdkFrozenOpening.KEY);
        types.put("102", ((Map<?,?>)from.get("valuesByType")).get("102"));
        types.put("52",Map.of("type",52,"array",List.of(15)));
        book.put("valuesByType",types);
        rules.put(PdkFrozenOpening.KEY,book);
        var context = new RoomCreationContext(ROOM,OWNER,rules,null,ctx.snapshotMetadataSource());
        var room = (PokerAuthoritativeSession)XmlFixture.provider("liangshan2003")
                .roomFactory().create(context).requireAuthoritativeSession();
        request(room,1,"join",Map.of());
        request(room,0,"ready",Map.of());
        request(room,1,"ready",Map.of());
        for(int i=0;i<3;i++) assertTrue(room.tickLifecycle(room.operationDeadline().deadline()));
        assertEquals(true,room.authoritativeState().get("competeDealerPhase"));
        assertTrue(((Collection<?>)room.authoritativeState().get("hostingSeats")).contains(room.operationDeadline().seatId()));
        return room;
    }

    @Test void offTurnCancellationPreservesPendingActionAcrossRestore() {
        for(int game : List.of(2031,2003)) for(String op : List.of("pass","play")) {
            var identity = GameIdentityPolicy.currentById(game).orElseThrow();
            var room = publishedResponse(identity,Map.of(),List.of(114,214,314),
                    op.equals("pass")?List.of(107,207):List.of(109,207),new CardCombination("SINGLE",8,List.of(108)));
            var timer = room.operationDeadline();
            request(room,0,"trusteeship",Map.of("trusteeship",true));
            var pending = manual(room,op.equals("play") ? List.of(109) : List.of());
            request(room,0,"trusteeship",Map.of("trusteeship",false));
            assertEquals(timer,room.operationDeadline());
            var saved = room.authoritativeState();
            var restored = (PokerAuthoritativeSession)provider(identity).restoreAuthoritativeSession(saved).orElseThrow();
            assertEquals(timer,restored.operationDeadline());
            assertThrows(IllegalStateException.class,()->request(restored,0,"trusteeship",Map.of("trusteeship",false)));
            assertEquals(saved,restored.authoritativeState());
            for(long version:List.of(room.stateVersion()-3,room.stateVersion()+1)) {
                var bad = new HashMap<>(pending);
                bad.put("expectedStateVersion",version);
                assertThrows(IllegalStateException.class,()->request(restored,1,op,bad));
            }
            request(restored,1,op,pending);
            assertEquals(room.stateVersion()+1,restored.stateVersion());
            assertNotEquals(timer.operationId(),restored.operationDeadline().operationId());
            assertFalse(restored.authoritativeState().containsKey("preservedTurnVersion"));
            assertThrows(IllegalStateException.class,()->request(restored,1,op,pending));
            request(room,1,"trusteeship",Map.of("trusteeship",true));
            assertNotEquals(timer.operationId(),room.operationDeadline().operationId());
            assertThrows(IllegalStateException.class,()->request(room,1,op,pending));
        }
    }

    @Test void explicitRankTracksHandSizeAndLeavesScoreBandsAndFrozenDecksIntact() {
        for (int variant: List.of(0,1)) {
            var ctx = XmlFixture.load("liangshan2003-"+variant+"-0",ROOM,OWNER);
            var envelope = (Map<?,?>)ctx.immutableRules().asMap().get(PdkFrozenOpening.KEY);
            var selected = new HashMap<Object,Object>((Map<?,?>)envelope.get("valuesByType"));
            var defs = (Map<?,?>)envelope.get("definitions");
            var locked = PdkXmlOpeningParameters.read(selected,defs);
            assertEquals(List.of(variant==0 ? 7 : 5),locked.get("fourOfKindPatternRanks"));
            selected.put("107", Map.of("type",107,"array",List.of(8,7,10,5)));
            var current = PdkXmlOpeningParameters.read(selected,defs);
            assertEquals(locked,current);
            assertFalse(current.containsKey("mustBeatWhenPossible"),"XML hand-pattern parsing must not set the pass policy");
            assertEquals(9999,current.get("initialHandPatternLimit"));
            for(var mapping : List.of(List.of(8,7,10),List.of(8,7,8,5),List.of(10,3,8,3))) {
                selected.put("107", Map.of("type",107,"array",mapping));
                assertThrows(IllegalArgumentException.class,()->PdkXmlOpeningParameters.read(selected,defs));
            }
        }
    }

    @Test void exactReleasedRegionalAuthorityRejectsAutomaticPassWhenAnyLegalResponseExists() {
        var room=liangshanResponse(List.of(109,207));
        long version=room.stateVersion();
        assertThrows(IllegalStateException.class,()->request(room,1,"pass",automatic(room)));
        assertEquals(version,room.stateVersion());
        assertEquals(1,turn(room).currentSeat());
        request(room,1,"play",manual(room,List.of(109)));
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
        request(room,1,"play",manual(room,List.of(107,207,307,407)));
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
        var historical = new LinkedHashMap<>(liangshanResponse(List.of(109,207)).authoritativeState());
        historical.remove("openingPassPolicy");
        var room = (PokerAuthoritativeSession) XmlFixture.provider("liangshan2003")
                .restoreAuthoritativeSession(historical).orElseThrow();
        var original=turn(room);var due=room.operationDeadline().deadline();
        assertTrue(room.tickLifecycle(due));
        assertEquals(original,turn(room));
        assertTrue(room.operationDeadline().deadline().isAfter(due));
        assertFalse(room.tickLifecycle(due));
        request(room,1,"pass",manual(room,List.of()));
        assertEquals(0,turn(room).currentSeat(),"the existing manual PASS is not reinterpreted as an automatic pass");
    }

    @Test void newDefaultRoomRejectsVoluntaryPassAndAutoPassesTheNextUnbeatableTurn() {
        var id = GameIdentityPolicy.currentById(2003).orElseThrow();
        var room = publishedResponse(id, Map.of(), List.of(107,307), List.of(109,207),
                new CardCombination("SINGLE",8,List.of(108)));
        assertEquals(true, room.authoritativeState().get("openingPassPolicy"));
        var before = room.authoritativeState();
        assertThrows(IllegalStateException.class, () -> request(room,1,"pass",manual(room,List.of())));
        assertEquals(before,room.authoritativeState());
        request(room,1,"play",manual(room,List.of(109)));
        assertNull(turn(room).previous());
        assertEquals(1,turn(room).currentSeat());
        assertEquals(List.of(107,307),turn(room).hands().get(0));
        var operations = (List<?>) room.authoritativeState().get("tableOperations");
        assertEquals(List.of("play","pass"),operations.stream().map(x -> ((Map<?,?>)x).get("action")).toList());
        assertEquals(0,((Map<?,?>)operations.getLast()).get("seat"));
        assertEquals(room.authoritativeState(),provider(id).restoreAuthoritativeSession(room.authoritativeState())
                .orElseThrow().authoritativeState());
    }

    @Test void explicitlySelectedRegionalMayPassRemainsOptional() {
        var id = GameIdentityPolicy.currentById(2008).orElseThrow();
        var room = provider(id).roomFactory().create(new RoomCreationContext(ROOM,OWNER,
                Map.of("playRule",List.of("may_pass")))).requireAuthoritativeSession();
        var options = (Map<?,?>) room.authoritativeState().get("pdkRuleOptions");
        assertEquals(true,options.get("allowPassByRoomRule"));
        assertEquals(false,options.get("mustBeatWhenPossible"));
    }

    @Test void newRoomCannotEnablePassWithAnIndependentBackendFlag() {
        var id = GameIdentityPolicy.currentById(2008).orElseThrow();
        var room = provider(id).roomFactory().create(new RoomCreationContext(ROOM,OWNER,Map.of(
                "roomBeatWhenPossible",false,"mustBeatWhenPossible",false,"allowPassByRoomRule",true)))
                .requireAuthoritativeSession();
        var options = (Map<?,?>) room.authoritativeState().get("pdkRuleOptions");
        assertEquals(false,options.get("allowPassByRoomRule"));
        assertEquals(true,options.get("mustBeatWhenPossible"));
    }

    @Test void manualPassCheckboxOnlyAllowsPassingAnUnbeatableResponseAndSurvivesRestore() {
        var id = GameIdentityPolicy.currentById(2012).orElseThrow(); // Gushi actually publishes manual_pass.
        var choice = Map.<String,Object>of("playRule",List.of("manual_pass"),"operationTimeoutSeconds",30);
        var previous = new CardCombination("SINGLE",8,List.of(108));
        var waiting = publishedResponse(id,choice,List.of(107,307),List.of(105,205),previous);
        assertEquals(true,waiting.viewFor(GUEST).get("manualPassAvailable"));
        assertEquals(false,waiting.viewFor(OWNER).get("manualPassAvailable"));
        assertEquals(false,waiting.viewFor(GUEST).get("authoritativeAutomaticPass"));
        assertThrows(IllegalStateException.class,()->request(waiting,1,"pass",automatic(waiting)));
        request(waiting,1,"pass",manual(waiting,List.of()));
        assertEquals(0,turn(waiting).currentSeat());

        var playable = publishedResponse(id,choice,List.of(107,307),List.of(109,207),previous);
        assertEquals(false,playable.viewFor(GUEST).get("manualPassAvailable"));
        assertThrows(IllegalStateException.class,()->request(playable,1,"pass",manual(playable,List.of())));
        request(playable,1,"play",manual(playable,List.of(109)));
        assertEquals(0,turn(playable).currentSeat(),"explicit manual choice must not auto-skip the next seat");
        assertEquals(true,playable.viewFor(OWNER).get("manualPassAvailable"));
        assertEquals(true,playable.authoritativeState().get("manualPassWhenUnbeatable"));
        var restored = provider(id).restoreAuthoritativeSession(playable.authoritativeState()).orElseThrow();
        assertEquals(playable.authoritativeState(),restored.authoritativeState());
        assertEquals(true,restored.viewFor(OWNER).get("manualPassAvailable"));
    }

    @Test void canStillManuallyPlayAfterOrdinaryTimerExpires() {
        var room=liangshanResponse(List.of(109,207));
        var due=room.operationDeadline().deadline(); var remaining=turn(room).hands().get(1).size();
        assertTrue(room.tickLifecycle(due));assertEquals(remaining,turn(room).hands().get(1).size());
        request(room,1,"play",manual(room,List.of(109)));
        assertEquals(remaining-1,turn(room).hands().get(1).size());
    }

    @Test void nativeRegistryPublishesTheCheckedPassMarkerForEachPdkPlayVersion() {
        for(int id : java.util.stream.IntStream.concat(java.util.stream.IntStream.rangeClosed(2001,2028), java.util.stream.IntStream.of(2031)).toArray()) {
            var identity=GameIdentityPolicy.currentById(id).orElseThrow();
            var provider=provider(identity);
            var room=provider.roomFactory().create(id==2001||id==2031?XmlFixture.load("current-"+id,ROOM,OWNER):id==2003?XmlFixture.load(identity.gameCode(),ROOM,OWNER):new RoomCreationContext(ROOM,OWNER,Map.of())).requireAuthoritativeSession();
            assertEquals(true,room.viewFor(OWNER).get("authoritativeAutomaticPass"),identity.playVersion());
            var options=(Map<?,?>)room.authoritativeState().get("pdkRuleOptions");
            assertEquals(true,options.get("mustBeatWhenPossible"),identity.playVersion());
            assertEquals(false,options.get("allowPassByRoomRule"),identity.playVersion());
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
        var fresh=(PokerAuthoritativeSession)provider.roomFactory().create(identity.gameId()==2003?XmlFixture.load("liangshan2003-plain",ROOM,OWNER):identity.gameId()==2031?XmlFixture.load("current-2031",ROOM,OWNER):new RoomCreationContext(ROOM,OWNER,options)).requireAuthoritativeSession();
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
                GameCategory.POKER,id.family(),RegionScope.CITY,"SC","CD",id.playVersion())).orElseThrow();
    }

    private static Map<String,Object> manual(PokerAuthoritativeSession room,List<Integer> cards) {
        var body = new HashMap<>(automatic(room));
        body.remove("automaticPass");
        body.put("cards",cards);
        return body;
    }

    @Test void rejectedManualIntentCannotChangeTheTableOrTurn() {
        for(int id : List.of(2031,2003)) {
            var identity = GameIdentityPolicy.currentById(id).orElseThrow();
            var room = publishedResponse(identity,Map.of(),List.of(114,214,314),
                    List.of(109,207),new CardCombination("SINGLE",8,List.of(108)));
            var before = room.authoritativeState();
            for (String command : List.of("play","pass")) {
                for (String key : List.of("expectedStateVersion","trickId","operationId")) {
                    var body = manual(room,List.of(109));
                    body.remove(key);
                    assertThrows(IllegalStateException.class,()->request(room,1,command,body));
                    body.put(key, "operationId".equals(key) ? "previous" : -1);
                    assertThrows(IllegalStateException.class,()->request(room,1,command,body));
                    assertEquals(before,room.authoritativeState());
                }
            }
            var malformed = manual(room,List.of(109));
            malformed.put("expectedStateVersion", room.stateVersion() + .5);
            assertThrows(IllegalStateException.class,()->request(room,1,"play",malformed));
            var ambiguous = manual(room,List.of(109));
            ambiguous.put("automaticPass",true);
            assertThrows(IllegalArgumentException.class,()->request(room,1,"play",ambiguous));
            assertThrows(IllegalStateException.class,()->request(room,1,"pass",ambiguous));
            assertEquals(before,room.authoritativeState());
            request(room,1,"play",manual(room,List.of(109)));
            var leading = room.authoritativeState();
            assertThrows(IllegalStateException.class,()->request(room,1,"pass",manual(room,List.of())));
            assertEquals(leading,room.authoritativeState());
            var restored = provider(identity).restoreAuthoritativeSession(leading).orElseThrow();
            assertEquals(leading.get("tableOperations"),restored.authoritativeState().get("tableOperations"));
        }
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
