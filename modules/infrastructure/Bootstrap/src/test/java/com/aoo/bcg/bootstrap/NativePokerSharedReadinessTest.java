package com.aoo.bcg.bootstrap;

import business.global.pk.zjh.ZjhGameProvider;
import com.aoo.bcg.gamespi.*;
import com.aoo.bcg.poker.cx.CxGameProvider;
import com.aoo.bcg.poker.cx.CxRules;
import com.aoo.bcg.poker.nn.NnPokerFamilyProviderFactory;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

final class NativePokerSharedReadinessTest {
    private static final long ROOM = 4321, OWNER = 101, GUEST = 202;
    private final AtomicLong sequence = new AtomicLong();
    private final ObjectMapper json = new ObjectMapper();

    private static GameDescriptor descriptor(int id, String code, String family, String version) {
        return new GameDescriptor(id, code, code, GameCategory.POKER, family, RegionScope.NATIONAL, "", "", version);
    }
    private static GameProvider nn() {
        return new NnPokerFamilyProviderFactory().create(descriptor(5,"quanguo2998","poker:betting","nn-v1.0.0")).orElseThrow();
    }
    static GameProvider cx() {
        var id = GameIdentityPolicy.currentById(2999).orElseThrow();
        var descriptor = new GameDescriptor(2999, id.gameCode(), "成都扯旋", GameCategory.POKER,
                id.family(), RegionScope.CITY, "SC", "CD", id.playVersion());
        var matches = ServiceLoader.load(com.aoo.bcg.poker.PokerFamilyProviderFactory.class).stream()
                .flatMap(entry -> entry.get().create(descriptor).stream()).toList();
        assertEquals(1, matches.size());
        return assertInstanceOf(CxGameProvider.class, matches.getFirst());
    }
    private GameCommandResult call(GameProvider p, GameRoomHandle room, String action, int round,
            long actor, int seat, Map<String,Object> payload) {
        long seq = sequence.incrementAndGet();
        String prefix = "poker." + p.descriptor().code() + ".";
        String msg = p instanceof ZjhGameProvider ? "common.room.dispatch" : prefix + "dispatch";
        return p.commandHandler().orElseThrow().handle(room,new GameCommandRequest(msg,"native-fixture-" + seq,seq,
                ROOM,round,room.playVersion(),Long.toString(actor),seat,
                Map.of("action",prefix + action + "_req","payload",payload,
                       "expectedStateVersion",room.requireAuthoritativeSession().stateVersion())));
    }
    private static GameRoomHandle newRoom(GameProvider p, Map<String,Object> options) {
        return p.roomFactory().create(new RoomCreationContext(ROOM, OWNER, options));
    }
    private static int cursor(AuthoritativeGameSession session) {
        var state = session.authoritativeState();
        return ((Number)state.getOrDefault("round",state.get("roundNo"))).intValue();
    }
    private static int seat(AuthoritativeGameSession session,long account) {
        return ((Map<?,?>)session.authoritativeState().get("players")).entrySet().stream()
                .filter(e -> ((Number)e.getValue()).longValue()==account).findFirst()
                .map(e -> Integer.parseInt(String.valueOf(e.getKey()))).orElseThrow();
    }
    private static void notReady(AuthoritativeGameSession session) {
        assertEquals(0,cursor(session));
        assertEquals(true,session.viewFor(OWNER).get("manualFirstReady"));
        assertEquals(List.of(),session.viewFor(OWNER).get("readySeats"));
        assertTrue(session.automaticNextRound().orElseThrow().settledRoundForAutomaticReadiness(Instant.now()).isEmpty());
    }

    @Test void nnCannotOpenFullTableOrStartUntilEachSeatExplicitlyReadyAndOwnerStarts() throws Exception {
        var p=nn(); var room=newRoom(p,Map.of("maxPlayers",8,"startPlayers",2)); var s=room.requireAuthoritativeSession();
        for (long actor : List.of(OWNER,GUEST,3L,4L,5L,6L,7L,8L)) call(p,room,"sit",0,actor,-1,Map.of());
        notReady(s);
        int a=seat(s,OWNER), b=seat(s,GUEST);
        assertThrows(IllegalStateException.class,()->call(p,room,"start",0,OWNER,a,Map.of()));
        assertThrows(RuntimeException.class,()->call(p,room,"ready",0,GUEST,a,Map.of("ready",true)));
        for (long actor : List.of(OWNER,GUEST,3L,4L,5L,6L,7L,8L)) {
            long before=s.stateVersion();
            call(p,room,"ready",0,actor,seat(s,actor),Map.of("ready",true));
            assertEquals(before+1,s.stateVersion());
        }
        assertEquals(0,cursor(s));
        assertEquals(true,s.viewFor(OWNER).get("firstRoundReady"));
        assertThrows(IllegalStateException.class,()->call(p,room,"start",0,GUEST,b,Map.of()));
        call(p,room,"start",0,OWNER,a,Map.of());
        assertEquals(1,cursor(s));
    }

    @Test void realNnAndZjhAdvanceOnceOnlyFromTheirOwnFrozenSmallSettlement() throws Exception {
        for (var p : List.of(nn(),new ZjhGameProvider())) {
            verifyFrozenSettlement(p,newRoom(p,Map.of()));
        }
    }

    @Test void cxLegacySnapshotAdvancesOnceOnlyFromFrozenSettlement() throws Exception {
        var p = cx();
        var prior = new com.aoo.bcg.poker.cx.CxSession(ROOM, OWNER, 77L, CxRules.from(Map.of()));
        var session = p.restoreAuthoritativeSession(roundTrip(prior)).orElseThrow();
        verifyFrozenSettlement(p, new GameRoomHandle(ROOM,2999,CxRules.VERSION,session,null,null));
    }

    private void verifyFrozenSettlement(GameProvider p, GameRoomHandle room) throws Exception {
        boolean isCx = p instanceof CxGameProvider, isZjh = p instanceof ZjhGameProvider;
        var s=room.requireAuthoritativeSession();
        var sit = isCx ? Map.<String,Object>of("carryScore",100L) : Map.<String,Object>of();
        call(p,room,"sit",0,OWNER,-1,sit); call(p,room,"sit",0,GUEST,-1,sit);
        notReady(s);
        int a=seat(s,OWNER),b=seat(s,GUEST);
        call(p,room,"ready",0,OWNER,a,Map.of("ready",true));
        assertEquals(0,cursor(s));
        // Persisted explicit readiness survives a restore; seat membership cannot recreate it.
        assertEquals(List.of(a),p.restoreAuthoritativeSession(roundTrip(s)).orElseThrow().viewFor(OWNER).get("readySeats"));
        call(p,room,"ready",0,GUEST,b,Map.of("ready",true));
        if (!isCx) {
            assertEquals(0,cursor(s));
            call(p,room,"start",0,OWNER,a,Map.of());
        }
        assertEquals(1,cursor(s));
        assertTrue(s.automaticNextRound().orElseThrow().settledRoundForAutomaticReadiness(Instant.now()).isEmpty());
        if (isZjh) {
            int seat = ((Number)s.authoritativeState().get("operatorSeat")).intValue();
            call(p,room,"fold",1,seat==a?OWNER:GUEST,seat,Map.of());
        } else if (isCx) {
            int seat = ((Number)s.authoritativeState().get("currentSeat")).intValue();
            long before=s.stateVersion();
            call(p,room,"bet",1,seat==a?OWNER:GUEST,seat,Map.of("action","DROP","amount",0));
            assertEquals(before+1,s.stateVersion());
            assertThrows(IllegalStateException.class,()->call(p,room,"timeout",1,OWNER,a,Map.of()));
        } else {
            call(p,room,"rob",1,OWNER,a,Map.of("multiplier",0));
            call(p,room,"rob",1,GUEST,b,Map.of("multiplier",0));
            int banker=((Number)s.authoritativeState().get("bankerSeat")).intValue();
            int other=banker==a?b:a;
            call(p,room,"bet",1,other==a?OWNER:GUEST,other,Map.of("multiplier",2));
            var hands=(Map<?,?>)s.authoritativeState().get("hands");
            for (int seat : List.of(a,b)) {
                var cards=(List<?>)hands.get(seat);
                call(p,room,"split",1,seat==a?OWNER:GUEST,seat,Map.of("cards",cards.subList(0,3)));
            }
        }
        var restored=p.restoreAuthoritativeSession(roundTrip(s)).orElseThrow();
        var now=Instant.now();
        var authority = restored.automaticNextRound().orElseThrow();
        assertEquals(1,authority.nativeSettledRound());
        var settled=authority.settledRoundForAutomaticReadiness(now).orElseThrow();
        assertEquals(Map.of(a,OWNER,b,GUEST),settled.originalSeats());
        long before=restored.stateVersion();
        var advance=authority.advanceAfterAutomaticReadiness(settled,now).orElseThrow();
        assertEquals(2,advance.nextRound());
        assertEquals(2,cursor(restored));
        assertEquals(before+1,restored.stateVersion());
        assertFalse(advance.scoredOnDeal());
        assertTrue(authority.advanceAfterAutomaticReadiness(settled,now).isEmpty());
        assertEquals(2,cursor(p.restoreAuthoritativeSession(roundTrip(restored)).orElseThrow()));
    }

    @SuppressWarnings("unchecked") private Map<String,Object> roundTrip(AuthoritativeGameSession session) throws Exception {
        return json.readValue(json.writeValueAsBytes(session.authoritativeState()),Map.class);
    }
}
