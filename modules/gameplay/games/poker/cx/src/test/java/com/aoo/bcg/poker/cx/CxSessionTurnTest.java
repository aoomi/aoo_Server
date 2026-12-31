package com.aoo.bcg.poker.cx;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.aoo.bcg.gamespi.GameCommandRequest;
import com.aoo.bcg.gamespi.time.AuthoritativeTimeSource;
import com.aoo.bcg.common.random.SeededGameRandomSource;
import com.aoo.bcg.common.room.AuthoritativeRandomSeatAllocator;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class CxSessionTurnTest {
    // Existing turn tests use physical seats to describe ordering. Choose a fixed
    // authority RNG stream that allocates 0..5; the submitted seat values do not select them.
    private static final long SEQUENTIAL_SEAT_SEED = sequentialSeatSeed();

    private static long sequentialSeatSeed() {
        var allocator = new AuthoritativeRandomSeatAllocator();
        for (long seed = 0; seed < 1_000_000L; seed++) {
            Set<Integer> occupied = new java.util.HashSet<>();
            boolean sequential = true;
            for (int seat = 0; seat < 6; seat++) {
                int assigned = allocator.allocate(8, Set.copyOf(occupied),
                        new SeededGameRandomSource(CxSession.seatDrawSeed(seed, seat)));
                if (assigned != seat) { sequential = false; break; }
                occupied.add(assigned);
            }
            if (sequential) return seed;
        }
        throw new AssertionError("no sequential CX seat fixture seed");
    }
    @Test
    void completeRoundDealsTwoThenThirdThenFourthBeforeSplitAndSettlement() {
        CxSession session = bettingSession(2, 48L);
        assertHandSizes(session, 2, 2);

        followAll(session, "first");
        assertTurn(session, "BETTING", 0);
        assertHandSizes(session, 3, 3);

        followAll(session, "second");
        assertTurn(session, "BETTING", 0);
        assertHandSizes(session, 4, 4);

        followAll(session, "third");
        assertTurn(session, "SPLITTING", 0);
        assertHandSizes(session, 4, 4);

        session.split(0, legalSplit(hand(session, 0)), "split-0");
        assertTurn(session, "SPLITTING", 1);
        session.split(1, legalSplit(hand(session, 1)), "split-1");
        assertEquals("ROUND_SETTLEMENT", state(session).get("phase"));
        assertEquals(-1, state(session).get("currentSeat"));
        assertEquals(2, ((Map<?, ?>) state(session).get("lastDelta")).size());
        Map<?, ?> wins = (Map<?, ?>) state(session).get("winCounts");
        Map<?, ?> losses = (Map<?, ?>) state(session).get("loseCounts");
        assertEquals(1L, wins.values().stream().mapToInt(value -> ((Number) value).intValue()).sum());
        assertEquals(1L, losses.values().stream().mapToInt(value -> ((Number) value).intValue()).sum());
        assertEquals(state(session), CxSession.restore(state(session)).authoritativeState());
    }

    @Test
    void middleSeatDropDoesNotEndBettingBeforeRemainingPlayersAct() {
        CxSession session = bettingSession(4, 40L);
        session.bet(0, CxSession.BetAction.FOLLOW, 0, "bet-0");
        session.bet(1, CxSession.BetAction.DROP, 0, "drop-1");
        assertTurn(session, "BETTING", 2);
        assertEquals(2, state(session).get("currentSeat"), "middle drop must leave seat 2 to act");

        session.bet(2, CxSession.BetAction.FOLLOW, 0, "bet-2");
        assertTurn(session, "BETTING", 3);
        session.bet(3, CxSession.BetAction.FOLLOW, 0, "bet-3");
        assertTurn(session, "BETTING", 0);
        assertHandSizes(session, 3, 2, 3, 3);
    }

    @Test
    void firstSeatDropContinuesAtNextStableSeat() {
        CxSession session = bettingSession(4, 41L);
        session.bet(0, CxSession.BetAction.DROP, 0, "drop-0");
        assertTurn(session, "BETTING", 1);
        assertEquals(List.of(0), state(session).get("droppedSeats"), "first seat remains dropped while seat 1 acts");
    }

    @Test
    void consecutiveDropsWaitForEveryRemainingRealPlayer() {
        CxSession session = bettingSession(6, 42L);
        session.bet(0, CxSession.BetAction.FOLLOW, 0, "bet-0");
        session.bet(1, CxSession.BetAction.DROP, 0, "drop-1");
        session.bet(2, CxSession.BetAction.DROP, 0, "drop-2");
        assertTurn(session, "BETTING", 3);
        assertEquals(3, state(session).get("currentSeat"), "two drops cannot skip the next real player");
        session.bet(3, CxSession.BetAction.FOLLOW, 0, "bet-3");
        session.bet(4, CxSession.BetAction.FOLLOW, 0, "bet-4");
        assertTurn(session, "BETTING", 5);
        session.bet(5, CxSession.BetAction.FOLLOW, 0, "bet-5");
        assertTurn(session, "BETTING", 3);
        assertHandSizes(session, 3, 2, 2, 3, 3, 3);
    }

    @Test
    void finalTwoDropsSettleAsSoonAsOneRealPlayerRemains() {
        CxSession session = bettingSession(4, 43L);
        session.bet(0, CxSession.BetAction.DROP, 0, "drop-0");
        assertTurn(session, "BETTING", 1);
        session.bet(1, CxSession.BetAction.DROP, 0, "drop-1");
        assertTurn(session, "BETTING", 2);
        session.bet(2, CxSession.BetAction.DROP, 0, "drop-2");
        assertEquals("ROUND_SETTLEMENT", state(session).get("phase"));
    }

    @Test
    void reconnectViewKeepsAuthoritativeCurrentSeat() {
        CxSession session = bettingSession(4, 44L);
        session.bet(0, CxSession.BetAction.FOLLOW, 0, "bet-0");
        session.bet(1, CxSession.BetAction.DROP, 0, "drop-1");
        assertEquals(2, session.viewFor(100L).get("currentSeat"));
        assertEquals(2, session.viewFor(103L).get("currentSeat"));
    }

    @Test
    void actingSeatBecomingThreeFlowerDoesNotSkipOtherPlayers() {
        boolean verified = false;
        for (long seed = 1; seed <= 10_000 && !verified; seed++) {
            CxSession session = bettingSession(4, seed);
            session.bet(0, CxSession.BetAction.FOLLOW, 0, "bet-0");
            session.bet(1, CxSession.BetAction.FOLLOW, 0, "bet-1");
            session.bet(2, CxSession.BetAction.FOLLOW, 0, "bet-2");
            session.bet(3, CxSession.BetAction.FOLLOW, 0, "bet-3");
            @SuppressWarnings("unchecked")
            java.util.List<Integer> flowers = (java.util.List<Integer>) state(session).get("threeFlowerSeats");
            if (flowers.contains(0)) {
                assertEquals(3, hand(session, 1).size());
                verified = true;
            }
        }
        assertTrue(verified, "test seeds must include a seat-0 three-flower deal");
    }

    @Test
    void raiseReopensBettingForPlayersWhoAlreadyActed() {
        CxSession session = bettingSession(4, 45L);
        session.bet(0, CxSession.BetAction.FOLLOW, 0, "follow-0");
        session.bet(1, CxSession.BetAction.FOLLOW, 0, "follow-1");
        session.bet(2, CxSession.BetAction.RAISE, 23, "raise-2");
        assertTurn(session, "BETTING", 3);
        session.bet(3, CxSession.BetAction.FOLLOW, 0, "follow-3");
        assertTurn(session, "BETTING", 0);
        session.bet(0, CxSession.BetAction.FOLLOW, 0, "refollow-0");
        assertTurn(session, "BETTING", 1);
        assertEquals(1, state(session).get("currentSeat"), "raise must reopen seat 1 after seat 0 refollows");
    }

    @Test
    void restMustFollowRestWithinSameBettingRound() {
        CxSession session = bettingSession(4, 46L);
        session.bet(0, CxSession.BetAction.REST, 0, "rest-0");
        session.bet(1, CxSession.BetAction.FOLLOW, 0, "follow-1");
        assertThrows(IllegalArgumentException.class,
                () -> session.bet(2, CxSession.BetAction.REST, 0, "rest-2-bad-order"));
    }

    @Test
    void allRestEndsRoundAndCarriesMangoWithoutComparingTwoCardHands() {
        CxSession session = bettingSession(2, 47L);
        session.bet(0, CxSession.BetAction.REST, 0, "rest-0");
        session.bet(1, CxSession.BetAction.REST, 0, "rest-1");
        Map<String, Object> state = state(session);
        assertEquals("ROUND_SETTLEMENT", state.get("phase"));
        assertEquals(6L, state.get("mangoPool"));
    }

    @Test
    void firstBankerIsAuthoritativeAndFollowingRoundRotatesToNextOccupiedSeat() {
        CxSession session = bettingSession(4, 47L);
        int first = ((Number) state(session).get("bankerSeat")).intValue();
        assertTrue(first >= 0 && first <= 3);
        for (int seat = 0; seat < 4; seat++) {
            session.bet(seat, CxSession.BetAction.REST, 0, "banker-rest-" + seat);
        }
        execute(session, "poker.chengdu2999.continue_req", "banker-continue", 0, 100L, Map.of());
        assertEquals((first + 1) % 4, state(session).get("bankerSeat"));
        assertEquals(11, state(session).get("schemaVersion"));
        assertEquals(state(session), CxSession.restore(state(session)).authoritativeState());
    }

    @Test
    void restMangoRaisesNextRoundAndLateJoinerCatchesUpLikeXqp() {
        CxSession session = bettingSessionWithCarry(2, 147L, 100L);
        session.bet(0, CxSession.BetAction.REST, 0, "rest-0");
        session.bet(1, CxSession.BetAction.REST, 0, "rest-1");
        assertEquals(1, state(session).get("upMangoLevel"));
        assertEquals("REST", state(session).get("lastMangoEvent"));

        session.sit(2, 102L, 100L, "late-sit-2");
        execute(session, "poker.chengdu2999.continue_req", "continue", 0, 100L, Map.of());
        @SuppressWarnings("unchecked") Map<Integer, Integer> required =
                (Map<Integer, Integer>) state(session).get("requiredMangos");
        assertEquals(6, required.get(0));
        assertEquals(6, required.get(1));
        assertEquals(6, required.get(2));
        assertEquals(9, ((Map<?, ?>) state(session).get("mangos")).get(2));
        assertEquals(6, ((Map<?, ?>) state(session).get("mangos")).get(0));
    }

    @Test
    void firstRoundRaiseFollowedByAllOtherDropsTriggersBeatMango() {
        CxSession session = bettingSessionWithCarry(4, 148L, 100L);
        session.bet(0, CxSession.BetAction.RAISE, 11, "raise-0");
        session.bet(1, CxSession.BetAction.DROP, 0, "drop-1");
        session.bet(2, CxSession.BetAction.DROP, 0, "drop-2");
        session.bet(3, CxSession.BetAction.DROP, 0, "drop-3");
        assertEquals("ROUND_SETTLEMENT", state(session).get("phase"));
        assertEquals("BEAT", state(session).get("lastMangoEvent"));
        assertEquals(1, state(session).get("upMangoLevel"));
    }

    @Test
    void insufficientScoreCannotFollowOrRaiseAndMustUseAllIn() {
        CxSession session = bettingSessionWithCarry(2, 149L, 5L);
        @SuppressWarnings("unchecked") List<String> allowed =
                (List<String>) session.viewFor(100L).get("allowedBetActions");
        assertFalse(allowed.contains("FOLLOW"));
        assertFalse(allowed.contains("RAISE"));
        assertTrue(allowed.contains("ALL_IN"));
        assertThrows(IllegalArgumentException.class,
                () -> session.bet(0, CxSession.BetAction.FOLLOW, 0, "cannot-follow"));
        session.bet(0, CxSession.BetAction.ALL_IN, 0, "short-all-in");
        assertEquals(1, ((Map<?, ?>) state(session).get("bets")).get(0));
    }

    @Test
    void quickRaiseTargetsMatchXqpDynamicMultipliers() {
        CxSession session = bettingSessionWithCarry(2, 249L, 100L);
        Map<String, Object> view = session.viewFor(100L);
        assertEquals(5, view.get("followAmount"));
        assertEquals(5, view.get("minimumRaiseTarget"));
        // N=max(openingBet=3, two players' mango total=6); when 休 is legal XQP shows 1x/2x/4x; the wire excludes the ante.
        assertEquals(List.of(5, 11, 23), view.get("quickRaiseTargets"));
        assertEquals(96L, view.get("viewerAvailableScore"));

        session.bet(0, CxSession.BetAction.RAISE, 6, "quick-big-1");
        Map<String, Object> follower = session.viewFor(101L);
        assertEquals(6, follower.get("followAmount"));
        assertEquals(List.of(13, 27, 55), follower.get("quickRaiseTargets"));
    }

    @Test
    void splitDelayChargesOnlyTheVerifiedOperationAtTheFrozenRate() {
        MutableClock clock = new MutableClock(Instant.parse("2026-09-20T00:00:00Z"));
        var rules=CxRules.from(Map.of("startPlayers",2,"roundCount",10,"splitExtensionRoomCards",4));
        assertEquals(4,CxRules.restoreFrom(rules.toMap()).splitExtensionRoomCards());
        assertEquals(0,CxRules.restoreFrom(Map.of("roundCount",10)).splitExtensionRoomCards());
        var session=new CxSession(9299L,100L,299L,rules,new AuthoritativeTimeSource(clock),SEQUENTIAL_SEAT_SEED);
        session.sit(0,100L,100L,"sit-0");
        session.sit(1,101L,100L,"sit-1");
        open(session,clock);
        for(int i=1;i<=3;i++) followAll(session,"round-"+i);
        String action="poker.chengdu2999.delay_split_req";
        var request=new com.aoo.bcg.gamespi.GameCommandRequest(action,"extend",1,9299L,1,
                CxRules.VERSION,"100",0,Map.of("splitExtensionRoomCards",0));
        assertThrows(IllegalStateException.class,()->session.confirmedSplitDelayCost(request));
        session.execute(request);
        assertEquals(4,session.confirmedSplitDelayCost(request));
        var envelope=new com.aoo.bcg.gamespi.GameCommandRequest("poker.chengdu2999.dispatch","extend",
                1,9299L,1,CxRules.VERSION,"100",0,Map.of("action",action,"payload",Map.of()));
        assertEquals(4,session.confirmedSplitDelayCost(envelope));
        assertThrows(IllegalStateException.class,()->session.execute(request));
        assertThrows(IllegalStateException.class,()->session.delaySplit(0,"again"));
    }

    @Test
    void splitIsConcurrentAndEachPlayerOwnsAnIndependentDeadline() {
        MutableClock clock = new MutableClock(Instant.parse("2026-09-20T00:00:00Z"));
        CxRules rules = CxRules.from(Map.of("startPlayers", 2, "roundCount", 10));
        CxSession session = new CxSession(9299L, 100L, 299L, rules,
                new AuthoritativeTimeSource(clock), SEQUENTIAL_SEAT_SEED);
        session.sit(0, 100L, 100L, "sit-0"); session.sit(1, 101L, 100L, "sit-1");
        open(session, clock);

        followAll(session, "round-1"); followAll(session, "round-2"); followAll(session, "round-3");
        assertEquals("SPLITTING", state(session).get("phase"));
        @SuppressWarnings("unchecked") Map<Integer, Long> deadlines =
                (Map<Integer, Long>) state(session).get("splitDeadlineEpochMillis");
        assertEquals(Set.of(0, 1), deadlines.keySet());

        // Seat 1 may finish before seat 0; splitting is not a turn queue.
        var dealt = List.copyOf(hand(session, 1));
        session.split(1, legalSplit(dealt), "split-1-first");
        assertEquals("SPLITTING", state(session).get("phase"));
        assertEquals(List.of(1), state(session).get("splitSeats"));
        @SuppressWarnings("unchecked") List<Integer> hiddenOpponentSplit =
                (List<Integer>) ((Map<?, ?>) session.viewFor(100L).get("hands")).get(1);
        assertEquals(List.of(0, 0, dealt.get(2), dealt.get(3)), hiddenOpponentSplit);
        assertEquals(hand(session, 1), ((Map<?, ?>) session.viewFor(101L).get("hands")).get(1));
        session.delaySplit(0, "delay-seat-0");
        @SuppressWarnings("unchecked") Map<Integer, Long> extended =
                (Map<Integer, Long>) state(session).get("splitDeadlineEpochMillis");
        assertEquals(deadlines.get(0) + 30_000L, extended.get(0));
        session.split(0, legalSplit(hand(session, 0)), "split-0-last");
        assertEquals("ROUND_SETTLEMENT", state(session).get("phase"));
        assertEquals(hand(session, 1), ((Map<?, ?>) session.viewFor(100L).get("hands")).get(1));
    }

    @Test
    void xqpBaseAndMangoAreServerAssignedBeforeFirstBet() {
        CxSession session = bettingSession(2, 301L);
        Map<String, Object> state = state(session);
        assertEquals(Map.of(0, 1, 1, 1), state.get("bases"));
        assertEquals(Map.of(0, 3, 1, 3), state.get("mangos"));
        assertEquals(Map.of(0, 4, 1, 4), state.get("committed"));
        assertEquals(2, ((List<?>) ((Map<?, ?>) state.get("hands")).get(0)).size());
    }

    @Test
    void xqpPresetDropExecutesOnlyWhenThatPlayersTurnArrives() {
        CxSession session = bettingSession(4, 302L);
        session.presetBet(2, 2, "pre-drop-2");
        assertTurn(session, "BETTING", 0);
        session.bet(0, CxSession.BetAction.FOLLOW, 0, "follow-0");
        session.bet(1, CxSession.BetAction.FOLLOW, 0, "follow-1");
        assertTurn(session, "BETTING", 3);
        assertEquals("DROP", ((Map<?, ?>) state(session).get("lastBetActions")).get(2));
    }

    @Test
    void opponentsSeeOnlyFaceUpCardsBeforeTheRoundReveal() {
        CxSession session = bettingSession(2, 303L);
        followAll(session, "first-round");
        @SuppressWarnings("unchecked") List<Integer> opponent =
                (List<Integer>) ((Map<?, ?>) session.viewFor(100L).get("hands")).get(1);
        assertEquals(3, opponent.size());
        assertEquals(List.of(0, 0, hand(session, 1).get(2)), opponent);
    }

    @Test
    void nextRoundIsBlockedWhenOnlyOnePlayerCanAffordBaseAndMango() {
        CxSession settled = bettingSessionWithCarry(2, 150L, 100L);
        settled.bet(0, CxSession.BetAction.REST, 0, "rest-0");
        settled.bet(1, CxSession.BetAction.REST, 0, "rest-1");
        Map<String, Object> saved = new java.util.LinkedHashMap<>(settled.authoritativeState());
        saved.put("scores", Map.of(0, 100L, 1, 4L));
        CxSession restored = CxSession.restore(saved);
        var before = state(restored);
        assertThrows(IllegalStateException.class, () -> execute(restored, "poker.chengdu2999.continue_req",
                "continue-last-funded", 0, 100L, Map.of()));
        assertEquals(before, state(restored));
        assertTrue(restored.automaticNextRound().orElseThrow().settledRoundForAutomaticReadiness(Instant.now()).isEmpty());
    }

    @Test
    void seatedPlayerCanAdvanceSettlementWhenRoomOwnerIsOnlySpectating() {
        CxRules rules = CxRules.from(Map.of("startPlayers", 2, "roundCount", 10));
        MutableClock clock = new MutableClock(Instant.parse("2026-09-20T00:00:00Z"));
        CxSession session = new CxSession(92990L, 999L, 299L, rules,
                new AuthoritativeTimeSource(clock), SEQUENTIAL_SEAT_SEED);
        session.sit(0, 100L, 100L, "sit-0");
        session.sit(1, 101L, 100L, "sit-1");
        open(session, clock);
        session.bet(0, CxSession.BetAction.REST, 0, "rest-0");
        session.bet(1, CxSession.BetAction.REST, 0, "rest-1");
        assertEquals("ROUND_SETTLEMENT", state(session).get("phase"));

        execute(session, "poker.chengdu2999.continue_req", "continue-by-player", 1, 101L, Map.of());

        assertEquals("BETTING", state(session).get("phase"));
        assertEquals(2, state(session).get("round"));
    }

    @Test
    void spectatorCannotAdvanceSettlement() {
        CxSession session = bettingSession(2, 151L);
        session.bet(0, CxSession.BetAction.REST, 0, "rest-0");
        session.bet(1, CxSession.BetAction.REST, 0, "rest-1");

        assertThrows(IllegalArgumentException.class,
                () -> execute(session, "poker.chengdu2999.continue_req", "continue-by-spectator", 0, 999L, Map.of()));
        assertEquals("ROUND_SETTLEMENT", state(session).get("phase"));
    }

    @Test
    void terminalPlayersChooseNewCarryBeforeSameRoomSeriesRestarts() {
        CxSession session = terminalSession(Long.MAX_VALUE);
        execute(session, "poker.chengdu2999.restart_req", "restart-0", 0, 100L, Map.of("carryScore", 200L));
        assertEquals("FINISHED", state(session).get("phase"));
        assertEquals(Map.of(0, 200L), state(session).get("restartCarryScores"));

        execute(session, "poker.chengdu2999.restart_req", "restart-1", 1, 101L, Map.of("carryScore", 300L));
        assertEquals("BETTING", state(session).get("phase"));
        assertEquals(1, state(session).get("round"));
        assertEquals(Map.of(0, 200L, 1, 300L), state(session).get("carryScores"));
        assertEquals(Map.of(0, 200L, 1, 300L), state(session).get("scores"));
        assertEquals(0L, state(session).get("terminalDeadlineEpochMillis"));
    }

    @Test
    void finalRoundOpensRetentionWithoutDoubleAdvancingSettlementVersion() {
        Instant now = Instant.parse("2026-09-23T12:00:00Z");
        MutableClock clock = new MutableClock(now);
        CxRules rules = CxRules.from(Map.of("startPlayers", 2, "roundCount", 10));
        CxSession session = new CxSession(92991L, 100L, 299L, rules,
                new AuthoritativeTimeSource(clock), SEQUENTIAL_SEAT_SEED);
        session.sit(0, 100L, 600L, "sit-0");
        session.sit(1, 101L, 600L, "sit-1");
        open(session, clock);
        for (int completed = 1; completed < 10; completed++) {
            session.bet((completed - 1) % 2, CxSession.BetAction.DROP, 0, "pre-final-drop-" + completed);
            execute(session, "poker.chengdu2999.continue_req", "pre-final-continue-" + completed,
                    0, 100L, Map.of());
        }
        long beforeFinalAction = session.stateVersion();

        session.bet(1, CxSession.BetAction.DROP, 0, "final-drop");

        Map<String, Object> terminal = state(session);
        assertEquals("FINISHED", terminal.get("phase"));
        assertEquals(clock.instant().plusSeconds(120).toEpochMilli(), terminal.get("terminalDeadlineEpochMillis"));
        // A bet and its synchronous settlement form one authoritative mutation.
        assertEquals(beforeFinalAction + 1, session.stateVersion());
        assertEquals(2, ((Map<?, ?>) terminal.get("lastDelta")).size());
        assertEquals(10, terminal.get("round"));
        execute(session, "poker.chengdu2999.restart_req", "restart-before-expiry", 0, 100L,
                Map.of("carryScore", 200L));
        assertEquals(Map.of(0, 200L), state(session).get("restartCarryScores"));
    }

    @Test
    void terminalStandRemovesOnlyAuthenticatedSeatAndExpiredRetentionRejectsRestart() {
        CxSession session = terminalSession(Long.MAX_VALUE);
        execute(session, "poker.chengdu2999.stand_req", "stand-1", 1, 101L, Map.of());
        assertEquals(Map.of(0, 100L), state(session).get("players"));
        assertEquals(Map.of(0, 100L), state(session).get("carryScores"));
        assertEquals(Map.of(0, 100L), state(session).get("scores"));
        assertEquals(Map.of(0, ((Map<?, ?>) state(session).get("hands")).get(0)), state(session).get("hands"));
        assertEquals("SPECTATOR", session.viewFor(101L).get("viewerRole"));

        CxSession expired = terminalSession(1L);
        assertThrows(IllegalStateException.class, () -> execute(expired,
                "poker.chengdu2999.restart_req", "expired", 0, 100L, Map.of("carryScore", 100L)));
    }

    @Test
    void commonRoomCanAutomaticallyStartNextRoundExactlyOnce() {
        MutableClock clock = new MutableClock(Instant.parse("2026-09-23T13:00:00Z"));
        CxSession session = new CxSession(92992L, 100L, 300L,
                CxRules.from(Map.of("startPlayers", 2, "roundCount", 10)),
                new AuthoritativeTimeSource(clock), SEQUENTIAL_SEAT_SEED);
        session.sit(0, 100L, 600L, "sit-0");
        session.sit(1, 101L, 600L, "sit-1");
        open(session, clock);
        session.bet(0, CxSession.BetAction.REST, 0, "rest-0");
        session.bet(1, CxSession.BetAction.REST, 0, "rest-1");

        Map<String, Object> settlement = state(session);
        assertEquals("ROUND_SETTLEMENT", settlement.get("phase"));
        assertEquals(-1, settlement.get("roundSettlementTriggerSeat"));
        assertEquals(0L, settlement.get("roundSettlementDeadlineEpochMillis"));
        var authority = session.automaticNextRound().orElseThrow();
        var offer = authority.settledRoundForAutomaticReadiness(clock.instant()).orElseThrow();
        assertEquals(Map.of(0,100L,1,101L), offer.originalSeats());
        clock.advance(Duration.ofSeconds(2));
        assertEquals(2, authority.advanceAfterAutomaticReadiness(offer, clock.instant()).orElseThrow().nextRound());
        assertTrue(authority.advanceAfterAutomaticReadiness(offer, clock.instant()).isEmpty());
        assertEquals("BETTING", state(session).get("phase"));
        assertEquals(2, state(session).get("round"));
        assertEquals(0L, state(session).get("roundSettlementDeadlineEpochMillis"));
        assertEquals(-1, state(session).get("roundSettlementTriggerSeat"));
        assertThrows(IllegalStateException.class,
                () -> execute(session, "poker.chengdu2999.timeout_req", "duplicate-auto-next", 0, 100L, Map.of()));
    }

    @Test
    void depletedSeatCanRebuyDuringItsOwnRetentionWindow() {
        CxSession live = bettingSession(2, 301L);
        live.bet(0, CxSession.BetAction.REST, 0, "rest-0");
        live.bet(1, CxSession.BetAction.REST, 0, "rest-1");
        Map<String, Object> saved = new java.util.LinkedHashMap<>(live.authoritativeState());
        saved.put("scores", Map.of(0, 100L, 1, 0L));
        saved.put("seatRetentionDeadlineEpochMillis", Map.of(1, Long.MAX_VALUE));
        saved.put("roundSettlementDeadlineEpochMillis", 0L);
        saved.put("roundSettlementTriggerSeat", -1);
        CxSession restored = CxSession.restore(saved);

        execute(restored, "poker.chengdu2999.rebuy_req", "rebuy-1", 1, 101L, Map.of("carryScore", 250L));

        assertEquals(250L, ((Map<?, ?>) state(restored).get("scores")).get(1));
        assertEquals(250L, ((Map<?, ?>) state(restored).get("carryScores")).get(1));
        assertEquals(Map.of(), state(restored).get("seatRetentionDeadlineEpochMillis"));
        assertEquals(-1, state(restored).get("roundSettlementTriggerSeat"));
        assertEquals(0L, state(restored).get("roundSettlementDeadlineEpochMillis"));
        assertTrue(restored.automaticNextRound().orElseThrow().settledRoundForAutomaticReadiness(Instant.now()).isPresent());
    }

    @Test
    void expiredSettlementSeatKeepsAuthoritativeRoundDisplayForReconnect() {
        MutableClock clock = new MutableClock(Instant.parse("2026-09-28T08:00:00Z"));
        CxSession session = depletedSettlementSession(clock, 330L);
        Map<String, Object> beforeExpiry = state(session);
        long versionBeforeExpiry = session.stateVersion();

        clock.advance(Duration.ofSeconds(120));
        execute(session, "poker.chengdu2999.timeout_req", "expire-settled-seat-0", 0, 100L, Map.of());

        Map<String, Object> afterExpiry = state(session);
        assertTrue(session.stateVersion() > versionBeforeExpiry);
        assertFalse(((Map<?, ?>) afterExpiry.get("players")).containsKey(0));
        assertFalse(((Map<?, ?>) afterExpiry.get("seatRetentionDeadlineEpochMillis")).containsKey(0));
        assertEquals(((Map<?, ?>) beforeExpiry.get("hands")).get(0),
                ((Map<?, ?>) afterExpiry.get("hands")).get(0));
        assertEquals(((Map<?, ?>) beforeExpiry.get("bets")).get(0),
                ((Map<?, ?>) afterExpiry.get("bets")).get(0));
        assertEquals(((List<?>) beforeExpiry.get("splitSeats")).contains(0),
                ((List<?>) afterExpiry.get("splitSeats")).contains(0));
        assertTrue(((List<?>) afterExpiry.get("roundSeats")).contains(0));
        Map<String, Object> reconnectView = session.viewFor(101L);
        assertTrue(((Map<?, ?>) reconnectView.get("hands")).containsKey(0));
        assertEquals("SEATED", reconnectView.get("viewerRole"));
        assertEquals(List.of(), session.invariantViolations());
    }

    @Test
    void nextRoundClearsExpiredSeatsRetainedDisplayState() {
        MutableClock clock = new MutableClock(Instant.parse("2026-09-28T09:00:00Z"));
        CxSession session = depletedSettlementSession(clock, 331L);
        execute(session, "poker.chengdu2999.rebuy_req", "rebuy-seat-1", 1, 101L, Map.of("carryScore", 100L));
        session.sit(102L, 100L, "sit-replacement");

        clock.advance(Duration.ofSeconds(120));
        session.timeout(0, "expire-before-next-round");
        clock.advance(Duration.ofSeconds(2));
        execute(session, "poker.chengdu2999.continue_req", "start-next-round", 1, 101L, Map.of());

        Map<String, Object> nextRound = state(session);
        assertEquals("BETTING", nextRound.get("phase"));
        assertEquals(2, nextRound.get("round"));
        assertFalse(((Map<?, ?>) nextRound.get("hands")).containsKey(0));
        assertFalse(((Map<?, ?>) nextRound.get("bets")).containsKey(0));
        assertFalse(((Map<?, ?>) nextRound.get("committed")).containsKey(0));
        assertFalse(((List<?>) nextRound.get("splitSeats")).contains(0));
        assertFalse(((List<?>) nextRound.get("droppedSeats")).contains(0));
        assertFalse(((List<?>) nextRound.get("roundSeats")).contains(0));
        assertEquals(Map.of(), nextRound.get("lastBetActions"));
        assertEquals(List.of(), session.invariantViolations());
    }

    @Test
    void fundedSpectatorSittingDuringSettlementRequiresExplicitContinue() {
        MutableClock clock = new MutableClock(Instant.now());
        CxSession live = new CxSession(93312L, 100L, 312L,
                CxRules.from(Map.of("startPlayers", 2, "roomDurationMinutes", 30)),
                new AuthoritativeTimeSource(clock), SEQUENTIAL_SEAT_SEED);
        live.sit(0, 100L, 600L, "sit-0");
        live.sit(1, 101L, 600L, "sit-1");
        open(live, clock);
        live.bet(0, CxSession.BetAction.REST, 0, "rest-0");
        live.bet(1, CxSession.BetAction.REST, 0, "rest-1");
        execute(live, "poker.chengdu2999.stand_req", "stand-1", 1, 101L, Map.of());

        Map<String, Object> saved = new java.util.LinkedHashMap<>(live.authoritativeState());
        saved.put("roundSettlementDeadlineEpochMillis", 0L);
        saved.put("roundSettlementTriggerSeat", -1);
        CxSession restored = CxSession.restore(saved);
        restored.sit(2, 102L, 600L, "sit-2");

        assertEquals("ROUND_SETTLEMENT", state(restored).get("phase"));
        assertEquals(-1, state(restored).get("roundSettlementTriggerSeat"));
        assertEquals(0L, state(restored).get("roundSettlementDeadlineEpochMillis"));
        assertTrue(restored.automaticNextRound().orElseThrow().settledRoundForAutomaticReadiness(Instant.now()).isEmpty());
        execute(restored, "poker.chengdu2999.continue_req", "next-with-new-player", 0, 100L, Map.of());
        int assigned = (int) restored.viewFor(102L).get("viewerSeat");
        assertEquals(Set.of(0, assigned), Set.copyOf((List<?>) state(restored).get("roundSeats")));
        assertEquals(Map.of(0, 100L, assigned, 102L), state(restored).get("players"));
    }

    @Test
    void seatUnableToFundNextBaseAndMangoWaitsForRebuyInsteadOfFinishingDurationRoom() {
        MutableClock clock = new MutableClock(Instant.parse("2026-09-24T07:00:00Z"));
        CxSession live = new CxSession(93311L, 100L, 311L,
                CxRules.from(Map.of("startPlayers", 2, "roomDurationMinutes", 30)),
                new AuthoritativeTimeSource(clock), SEQUENTIAL_SEAT_SEED);
        live.sit(0, 100L, 8L, "sit-0");
        live.sit(1, 101L, 8L, "sit-1");
        open(live, clock);
        live.bet(0, CxSession.BetAction.REST, 0, "rest-0");
        live.bet(1, CxSession.BetAction.REST, 0, "rest-1");

        Map<String, Object> state = state(live);
        assertEquals("ROUND_SETTLEMENT", state.get("phase"));
        assertEquals(1, state.get("round"));
        assertEquals(Set.of(0, 1), ((Map<?, ?>) state.get("seatRetentionDeadlineEpochMillis")).keySet());
        assertEquals(0L, state.get("roundSettlementDeadlineEpochMillis"));
        assertThrows(IllegalStateException.class,
                () -> execute(live, "poker.chengdu2999.rebuy_req", "rebuy-too-small", 0, 100L,
                        Map.of("carryScore", 7L)));
        execute(live, "poker.chengdu2999.rebuy_req", "rebuy-0", 0, 100L, Map.of("carryScore", 100L));
        execute(live, "poker.chengdu2999.rebuy_req", "rebuy-1", 1, 101L, Map.of("carryScore", 100L));
        assertEquals(Map.of(), state(live).get("seatRetentionDeadlineEpochMillis"));
        assertEquals(-1, state(live).get("roundSettlementTriggerSeat"));
        assertTrue(live.automaticNextRound().orElseThrow().settledRoundForAutomaticReadiness(clock.instant()).isPresent());
    }

    @Test
    void standIsAllowedBetweenHandsButRejectedDuringAnActiveHand() {
        CxSession waiting = new CxSession(92993L, 100L, 302L,
                CxRules.from(Map.of("startPlayers", 4, "roundCount", 10)),
                AuthoritativeTimeSource.systemUtc(), SEQUENTIAL_SEAT_SEED);
        waiting.sit(0, 100L, 100L, "sit-0");
        waiting.sit(1, 101L, 100L, "sit-1");
        execute(waiting, "poker.chengdu2999.stand_req", "stand-waiting", 0, 100L, Map.of());
        assertEquals("SPECTATOR", waiting.viewFor(100L).get("viewerRole"));
        assertEquals(Map.of(1, 101L), state(waiting).get("players"));

        CxSession active = bettingSession(2, 303L);
        assertThrows(IllegalStateException.class,
                () -> execute(active, "poker.chengdu2999.stand_req", "stand-active", 0, 100L, Map.of()));
        assertEquals("SEATED", active.viewFor(100L).get("viewerRole"));
    }

    @Test
    void zeroCarryReservesSeatFor120SecondsUntilConfirmCancelOrExpiry() {
        MutableClock clock = new MutableClock(Instant.parse("2026-09-24T10:00:00Z"));
        CxSession session = new CxSession(92994L, 100L, 304L,
                CxRules.from(Map.of("startPlayers", 2, "roundCount", 10)), new AuthoritativeTimeSource(clock));

        session.sit(3, 100L, 0L, "reserve-3");
        int reservedSeat = ((Number) session.viewFor(100L).get("viewerSeat")).intValue();
        assertEquals(Map.of(reservedSeat, 100L), state(session).get("players"));
        assertEquals(clock.millis() + 120_000L,
                ((Map<?, ?>) state(session).get("seatRetentionDeadlineEpochMillis")).get(reservedSeat));
        assertEquals("SEATED", session.viewFor(100L).get("viewerRole"));

        session.sit(3, 100L, 100L, "confirm-3");
        assertEquals(Map.of(), state(session).get("seatRetentionDeadlineEpochMillis"));
        assertEquals(reservedSeat, session.viewFor(100L).get("viewerSeat"));
        assertEquals(100L, ((Map<?, ?>) state(session).get("scores")).get(reservedSeat));

        execute(session, "poker.chengdu2999.stand_req", "cancel-confirmed-3", reservedSeat, 100L, Map.of());
        session.sit(5, 100L, 0L, "reserve-5");
        int expiringSeat = ((Number) session.viewFor(100L).get("viewerSeat")).intValue();
        clock.advance(Duration.ofSeconds(120));
        session.timeout(expiringSeat, "expire-5");
        assertEquals(Map.of(), state(session).get("players"));
        assertEquals("SPECTATOR", session.viewFor(100L).get("viewerRole"));
    }

    private static CxSession terminalSession(long deadline) {
        CxSession live = bettingSession(2, 909L);
        Map<String,Object> saved = new java.util.LinkedHashMap<>(live.authoritativeState());
        saved.put("phase", "FINISHED");
        saved.put("terminalDeadlineEpochMillis", deadline);
        saved.put("operationDeadline", Map.of());
        return CxSession.restore(saved);
    }

    @Test
    void sixPlayerDropRaiseAndAllInAutoDealsFourthCardThenSplits() {
        CxSession session = bettingSessionWithCarry(6, 49L, 100L);
        for (int seat = 0; seat < 6; seat++) session.bet(seat, CxSession.BetAction.FOLLOW, 0, "first-follow-" + seat);
        assertHandSizes(session, 3, 3, 3, 3, 3, 3);

        int first = (int) state(session).get("currentSeat");
        int raiser = (first + 1) % 6, third = (first + 3) % 6, fourth = (first + 4) % 6;
        session.bet(first, CxSession.BetAction.DROP, 0, "drop-first");
        session.bet(raiser, CxSession.BetAction.RAISE, 35, "raise");
        session.bet((first + 2) % 6, CxSession.BetAction.DROP, 0, "drop-second");
        session.bet(third, CxSession.BetAction.ALL_IN, 0, "all-in-third");
        session.bet(fourth, CxSession.BetAction.ALL_IN, 0, "all-in-fourth");
        session.bet((first + 5) % 6, CxSession.BetAction.DROP, 0, "drop-last");
        session.bet(raiser, CxSession.BetAction.ALL_IN, 0, "all-in-raiser");

        Set<Integer> survivors = Set.of(raiser, third, fourth);
        assertEquals("SPLITTING", state(session).get("phase"));
        assertTrue(survivors.contains(state(session).get("currentSeat")));
        assertEquals(survivors, Set.copyOf((List<Integer>) state(session).get("allInSeats")));
        for (int seat = 0; seat < 6; seat++) {
            assertEquals(survivors.contains(seat) ? 4 : 3, hand(session, seat).size());
            if (survivors.contains(seat)) assertEquals(96, ((Map<?, ?>) state(session).get("bets")).get(seat));
        }
    }

    @Test
    void humanDeadlineNeverBetsAndStillAcceptsTheAuthenticatedManualBet() {
        MutableClock clock = new MutableClock(Instant.parse("2026-09-19T00:00:00Z"));
        CxRules rules = CxRules.from(Map.of("startPlayers", 2, "operationSeconds", 15, "roundCount", 10));
        CxSession session = new CxSession(9099L, 100L, 99L, rules,
                new AuthoritativeTimeSource(clock), SEQUENTIAL_SEAT_SEED);
        session.sit(0, 100L, 100L, "sit-0");
        session.sit(1, 101L, 100L, "sit-1");
        open(session, clock);
        Map<String, Object> before = state(session);
        assertThrows(IllegalStateException.class,
                () -> execute(session, "poker.chengdu2999.timeout_req", "early", 0, 100L, Map.of()));

        clock.advance(Duration.ofSeconds(15));
        for (int i = 0; i < 5; i++) {
            final String id = "expired-" + i;
            assertThrows(IllegalStateException.class,
                    () -> execute(session, "poker.chengdu2999.timeout_req", id, 0, 100L, Map.of()));
        }
        assertThrows(IllegalArgumentException.class,
                () -> execute(session, "poker.chengdu2999.bet_req", "wrong-account", 0, 101L, Map.of("action", "FOLLOW")));
        assertThrows(IllegalStateException.class,
                () -> execute(session, "poker.chengdu2999.bet_req", "wrong-turn", 1, 101L, Map.of("action", "FOLLOW")));
        assertEquals(before, state(session), "no timeout or invalid identity changes chips, operations, hosting or version");

        execute(session, "poker.chengdu2999.bet_req", "late-bet", 0, 100L, Map.of("action", "FOLLOW", "amount", 0));
        assertTurn(session, "BETTING", 1);
        assertEquals("FOLLOW", ((Map<?, ?>) state(session).get("lastBetActions")).get(0));
    }

    @Test
    void legacyImplicitHostingFlagCannotAuthorizeTimeoutAndFinishedNeverPlays() {
        var old = new java.util.LinkedHashMap<>(state(bettingSession(2, 99L)));
        old.put("hostingSeats", List.of(0));
        old.put("timeoutCounts", Map.of(0, 4));
        old.put("operationDeadline", Map.of("open", true, "seatId", 0, "operationId", "historical",
                "deadlineEpochMillis", 1L));
        CxSession restored = CxSession.restore(old);
        var before = state(restored);
        assertThrows(IllegalStateException.class,
                () -> execute(restored, "poker.chengdu2999.timeout_req", "from-old-client", 0, 100L, Map.of()));
        assertEquals(before, state(restored));

        CxSession finished = terminalSession(1L);
        var terminal = state(finished);
        assertThrows(IllegalStateException.class,
                () -> execute(finished, "poker.chengdu2999.timeout_req", "terminal-timeout", 0, 100L, Map.of()));
        assertThrows(IllegalStateException.class,
                () -> execute(finished, "poker.chengdu2999.bet_req", "terminal-bet", 0, 100L, Map.of("action", "FOLLOW")));
        assertEquals(terminal, state(finished));
    }

    @Test
    void humanSplitDeadlineNeverReordersCardsAndStillAcceptsTheAuthenticatedSplit() {
        MutableClock clock = new MutableClock(Instant.parse("2026-09-20T00:00:00Z"));
        CxRules rules = CxRules.from(Map.of("startPlayers", 2, "roundCount", 10));
        CxSession session = new CxSession(9299L, 100L, 299L, rules,
                new AuthoritativeTimeSource(clock), SEQUENTIAL_SEAT_SEED);
        session.sit(0, 100L, 100L, "sit-0"); session.sit(1, 101L, 100L, "sit-1");
        open(session, clock);
        followAll(session, "bet-1"); followAll(session, "bet-2"); followAll(session, "bet-3");
        assertTurn(session, "SPLITTING", 0);
        Map<String, Object> before = state(session);
        assertThrows(IllegalStateException.class,
                () -> execute(session, "poker.chengdu2999.timeout_req", "early-split", 0, 100L, Map.of()));
        clock.advance(Duration.ofSeconds(rules.splitSeconds()));
        assertThrows(IllegalStateException.class,
                () -> execute(session, "poker.chengdu2999.timeout_req", "expired-split", 0, 100L, Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> execute(session, "poker.chengdu2999.split_req", "wrong-hand", 0, 100L, Map.of("cards", hand(session, 1))));
        assertEquals(before, state(session));

        execute(session, "poker.chengdu2999.split_req", "late-split", 1, 101L,
                Map.of("cards", legalSplit(hand(session, 1))));
        assertEquals(List.of(1), state(session).get("splitSeats"));
        execute(session, "poker.chengdu2999.split_req", "last-split", 0, 100L,
                Map.of("cards", legalSplit(hand(session, 0))));
        assertEquals("ROUND_SETTLEMENT", state(session).get("phase"));
    }

    private static CxSession bettingSession(int players, long seed) {
        return bettingSessionWithCarry(players, seed, 100L);
    }

    private static CxSession depletedSettlementSession(MutableClock clock, long seed) {
        CxSession session = new CxSession(93000L + seed, 100L, seed,
                CxRules.from(Map.of("startPlayers", 2, "roomDurationMinutes", 30)),
                new AuthoritativeTimeSource(clock), SEQUENTIAL_SEAT_SEED);
        session.sit(0, 100L, 8L, "sit-0");
        session.sit(1, 101L, 8L, "sit-1");
        open(session, clock);
        session.bet(0, CxSession.BetAction.REST, 0, "rest-0");
        session.bet(1, CxSession.BetAction.REST, 0, "rest-1");
        assertEquals("ROUND_SETTLEMENT", state(session).get("phase"));
        assertEquals(Set.of(0, 1), ((Map<?, ?>) state(session).get("seatRetentionDeadlineEpochMillis")).keySet());
        return session;
    }

    private static CxSession bettingSessionWithCarry(int players, long seed, long carryScore) {
        CxRules rules = CxRules.from(Map.of("startPlayers", players - players % 2, "roundCount", 10));
        MutableClock clock = new MutableClock(Instant.parse("2026-09-20T00:00:00Z"));
        CxSession session = new CxSession(9000L + seed, 100L, seed, rules,
                new AuthoritativeTimeSource(clock), SEQUENTIAL_SEAT_SEED);
        for (int seat = 0; seat < players; seat++) session.sit(seat, 100L + seat, carryScore, "sit-" + seat);
        open(session, clock);
        assertTurn(session, "BETTING", 0);
        return session;
    }

    // Choose a deterministic opening banker so that the first actor is seat zero.
    private static void open(CxSession session, MutableClock clock) {
        var state = state(session);
        long seed = ((Number) state.get("seed")).longValue();
        int count = ((Map<?, ?>) state.get("players")).size();
        long limit = clock.millis() + 60_000;
        while (new java.util.Random(seed ^ clock.millis()).nextInt(count) != count - 1) {
            assertTrue(clock.millis() < limit, "no matching banker for test table");
            clock.advance(Duration.ofMillis(1));
        }
        CxTestTable.readyAll(session);
        assertTurn(session, "BETTING", 0);
    }

    private static void assertTurn(CxSession session, String phase, int seat) {
        Map<String, Object> state = state(session);
        assertEquals(phase, state.get("phase"));
        assertEquals(seat, state.get("currentSeat"));
    }

    private static void followAll(CxSession session, String stage) {
        int first = (int) state(session).get("currentSeat");
        session.bet(first, CxSession.BetAction.FOLLOW, 0, stage + "-follow-" + first);
        session.bet(1-first, CxSession.BetAction.FOLLOW, 0, stage + "-follow-" + (1-first));
    }

    private static void assertHandSizes(CxSession session, int... expected) {
        for (int seat = 0; seat < expected.length; seat++) {
            assertEquals(expected[seat], hand(session, seat).size(), "seat=" + seat);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Integer> hand(CxSession session, int seat) {
        return (List<Integer>) ((Map<Integer, List<Integer>>) state(session).get("hands")).get(seat);
    }

    private static List<Integer> legalSplit(List<Integer> cards) {
        CxHandEvaluator evaluator = new CxHandEvaluator();
        for (int a = 0; a < cards.size(); a++) for (int b = a + 1; b < cards.size(); b++) {
            List<Integer> ordered = new java.util.ArrayList<>();
            ordered.add(cards.get(a)); ordered.add(cards.get(b));
            for (int index = 0; index < cards.size(); index++) if (index != a && index != b) ordered.add(cards.get(index));
            try { evaluator.split(ordered, true); return List.copyOf(ordered); }
            catch (IllegalArgumentException ignored) { /* Try the next two-card head. */ }
        }
        throw new AssertionError("no legal split for " + cards);
    }

    private static Map<String, Object> state(CxSession session) {
        return session.authoritativeState();
    }

    private static void execute(CxSession session, String action, String requestId,
            int seat, long playerId, Map<String, Object> body) {
        session.execute(new GameCommandRequest(action, requestId, session.stateVersion() + 1,
                ((Number) state(session).get("roomId")).longValue(), 0, CxRules.VERSION,
                String.valueOf(playerId), seat, body));
    }

    private static final class MutableClock extends Clock {
        private Instant current;
        private MutableClock(Instant current) { this.current = current; }
        private void advance(Duration duration) { current = current.plus(duration); }
        @Override public ZoneId getZone() { return ZoneId.of("UTC"); }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return current; }
    }
}
