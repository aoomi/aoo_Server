package com.aoo.bcg.poker.cx;

import com.aoo.bcg.gamespi.*;
import com.aoo.bcg.gamespi.time.AuthoritativeTimeSource;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CxAuthorityRegressionTest {
    private CxCycleTest table(int rounds, int seats, int trustee, Map<String,Object> overrides) {
        var t = new CxCycleTest();
        var rules = new HashMap<String,Object>(overrides);
        rules.put("roundCount", rounds);
        t.game = new CxSession(1001, 91, 17, CxRules.forCreation(rules),
                new AuthoritativeTimeSource(t.time), 57).withTimeoutTrustee(trustee);
        for (long id=1; id<=seats; id++) t.take(id, 100);
        t.deal();
        return t;
    }

    private int turn(CxCycleTest t) { return (int)t.view(91).get("currentSeat"); }

    private void assertWaiting(CxCycleTest t) {
        var before = t.game.authoritativeState();
        t.time.ms += 65_000;
        assertFalse(t.game.tickLifecycle(t.time.instant()));
        assertFalse(t.game.tickLifecycle(t.time.instant()));
        assertEquals(before, t.game.authoritativeState());
    }

    @Test void disabledWaitsOnEveryFixedLengthEvenAfterRaiseOrStaleHostedSnapshot() {
        for (int rounds : List.of(10,20,30)) {
            var t = table(rounds,2,-1,Map.of());
            assertWaiting(t);
            t.game.bet(turn(t),CxSession.BetAction.RAISE,5,"raise");
            assertWaiting(t);
            var saved = new LinkedHashMap<>(t.game.authoritativeState());
            saved.put("hostingSeats",List.of(turn(t)));
            saved.put("timeoutCounts",Map.of(turn(t),3));
            var restored=CxSession.restore(saved);
            assertFalse(restored.tickLifecycle(t.time.instant().plusSeconds(120)));
            assertEquals("BETTING",restored.viewFor(91).get("phase"));
            assertEquals(List.of(),restored.viewFor(91).get("hostingSeats"));
        }
    }

    @Test void disabledWaitsForManualSplitsIncludingDelayedSeatAndPreservesCards() {
        for (int seats=2; seats<=8; seats++) {
            var t=table(10,seats,0,Map.of());
            for (int i=0;i<seats && "BETTING".equals(t.view(91).get("phase"));i++)
                t.game.bet(turn(t),CxSession.BetAction.ALL_IN,0,"all-"+i);
            assertEquals("SPLITTING",t.view(91).get("phase"));
            t.game.delaySplit(turn(t),"extend");
            assertWaiting(t);
            var dealt=(Map<?,?>)t.game.authoritativeState().get("hands");
            var unique=new HashSet<>();
            for (var cards:dealt.values()) unique.addAll((List<?>)cards);
            assertEquals(seats*4,unique.size());
            for (int i=0;i<seats && "SPLITTING".equals(t.view(91).get("phase"));i++) {
                int seat=turn(t);
                var cards=((List<?>)dealt.get(seat)).stream().map(Integer.class::cast).toList();
                t.game.split(seat,cards,"manual-"+seat);
            }
            assertEquals("ROUND_SETTLEMENT",t.view(91).get("phase"));
            assertEquals(1,t.game.scoredRoundForPersistence());
        }
    }

    @Test void disabledAllowsOnlyTheExplicitLegalPreset() {
        var t=table(10,2,0,Map.of());
        int next=turn(t)==t.seat(1)?t.seat(2):t.seat(1);
        t.game.presetBet(next,2,"drop-when-ready");
        t.game.bet(turn(t),CxSession.BetAction.RAISE,5,"raise");
        t.tick(1);
        assertEquals("DROP",((Map<?,?>)t.view(91).get("lastBetActions")).get(next));
        assertEquals("ROUND_SETTLEMENT",t.view(91).get("phase"));
    }

    @Test void mandatoryOpeningOnlyFollowsForTheFirstSeat() {
        var t=table(10,2,0,Map.of("eachPlayerMustFollow",true));
        long actor=turn(t)==t.seat(1)?1:2;
        assertEquals(List.of("FOLLOW"),t.view(actor).get("allowedBetActions"));
        t.tick(1);
        assertNotEquals(t.seat(actor),turn(t));
        assertTrue(((List<?>)t.view(3-actor).get("allowedBetActions")).containsAll(List.of("DROP","FOLLOW","RAISE")));
        assertEquals(List.of(),t.view(actor).get("hostingSeats"));
        assertWaiting(t);
    }

    @Test void illegalRestPresetCannotBecomeAnImplicitDropOrFollow() {
        var t=table(10,2,0,Map.of());
        int next=turn(t)==t.seat(1)?t.seat(2):t.seat(1);
        t.game.presetBet(next,1,"rest-only");
        t.game.bet(turn(t),CxSession.BetAction.RAISE,5,"raise");
        assertWaiting(t);
        assertEquals(next,turn(t));
        assertTrue(((Map<?,?>)t.view(91).get("presetBetTypes")).isEmpty());
    }

    @Test void restoredHandsKeepTheirOriginalOrderAndRemainPlayableAfterTimeout() {
        var t=table(10,2,0,Map.of());
        var original=t.game;
        var restored=CxSession.restore(original.authoritativeState());
        assertFalse(restored.tickLifecycle(t.time.instant().plusSeconds(90)));
        for(var session:List.of(original,restored)){
            for(int n=0;n<2;n++){
                int seat=(int)session.viewFor(91).get("currentSeat");
                long actor=(long)((Map<?,?>)session.viewFor(91).get("players")).get(seat);
                session.execute(new GameCommandRequest("poker.chengdu2999.bet_req","all"+n,n+1,
                        1001,1,CxRules.VERSION,String.valueOf(actor),seat,Map.of("action","ALL_IN")));
            }
        }
        assertEquals("SPLITTING",restored.viewFor(91).get("phase"));
        for(String key:List.of("hands","deck","deckCursor","committed","allInSeats"))
            assertEquals(original.authoritativeState().get(key),restored.authoritativeState().get(key),key);
    }

    @Test void enabledStillResolvesOnlyDueTurnsAndSplits() {
        var t=table(10,2,3,Map.of("firstRoundCanRest",false));
        assertFalse(t.game.tickLifecycle(t.time.instant().plusMillis(9999)));
        t.tick(10000);
        assertEquals("ROUND_SETTLEMENT",t.view(91).get("phase"));
        t=table(10,2,3,Map.of());
        t.game.bet(turn(t),CxSession.BetAction.ALL_IN,0,"all1");
        t.game.bet(turn(t),CxSession.BetAction.ALL_IN,0,"all2");
        int seat=turn(t);
        t.game.delaySplit(seat,"extend");
        t.tick(30_000);
        assertEquals(seat,turn(t));
        assertFalse(t.game.tickLifecycle(t.time.instant()));
        t.tick(30_000);
        assertEquals("ROUND_SETTLEMENT",t.view(91).get("phase"));
    }

    @Test void modernCarryReservationConfirmationReplayAndDuplicateReceipts() {
        var t=new CxCycleTest();
        t.create("ROOM_ROUNDS",2);
        t.game.sit(1L,0,"reserve");
        assertTrue(t.game.pendingCarryEffects().effects().isEmpty());
        var request=new GameCommandRequest("poker.chengdu2999.sit_req","confirm",1,1001,0,
                CxRules.VERSION,"1",t.seat(1),Map.of("carryScore",200));
        var base=StatePayload.copyOf(t.game.authoritativeState());
        t.game.execute(request);
        var snapshot=t.game.authoritativeState();
        assertEquals(snapshot,CxSession.replay(base,t.game.recordedEvents()).asMap());
        var batch=t.game.pendingCarryEffects();
        assertEquals(List.of("REQUESTED","APPLIED"),batch.effects().stream().map(e->e.stage().name()).toList());
        assertTrue(batch.effects().stream().allMatch(e->e.carryScore()==200));
        assertThrows(IllegalStateException.class,()->t.game.execute(request));
        assertEquals(snapshot,t.game.authoritativeState());
        t.game.acknowledgeCarryEffects(batch.throughOrdinal(),batch.hash());
        t.game.acknowledgeCarryEffects(batch.throughOrdinal(),batch.hash());
        assertTrue(t.game.pendingCarryEffects().effects().isEmpty());
        assertEquals(200L,((Map<?,?>)t.view(1).get("scores")).get(t.seat(1)));
    }

    @Test void freshRoomEntropyIsPrivateAndExistingSnapshotsRemainAuthoritative() {
        var descriptor=new GameDescriptor(2999,CxRules.GAME_CODE,"扯旋",GameCategory.POKER,
                CxRules.FAMILY,RegionScope.CITY,"SC","CD",CxRules.VERSION);
        var provider=new CxGameProvider(descriptor);
        var ctx=new RoomCreationContext(1001,91,Map.of());
        var a=provider.createAuthoritativeSession(ctx).orElseThrow();
        var b=provider.roomFactory().create(ctx).requireAuthoritativeSession();
        assertNotEquals(a.authoritativeState().get("seed"),b.authoritativeState().get("seed"));
        var t=table(10,2,0,Map.of());
        var old=t.game.authoritativeState();
        var restored=provider.restoreAuthoritativeSession(old).orElseThrow();
        assertEquals(old,restored.authoritativeState());
        for (var session:List.of(a,b,restored)) {
            for (long viewer:List.of(1L,91L))
                for (String field:List.of("seed","seatRandomSeed","seatRandomSequence","deck","deckCursor",
                        "carryBilling","sceneProgress","splitDealOrder","cxTable","operations","phaseActedSeats"))
                    assertFalse(session.viewFor(viewer).containsKey(field),field);
        }
    }
}
