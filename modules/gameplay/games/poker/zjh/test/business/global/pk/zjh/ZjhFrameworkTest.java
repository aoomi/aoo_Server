package business.global.pk.zjh;

import com.aoo.bcg.gamespi.RoomCreationContext;
import com.aoo.bcg.gamespi.GameCommandRequest;
import com.aoo.bcg.common.concurrency.RoomTrusteeClock;
import com.aoo.bcg.gamespi.RoundSettlementPresentation;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ZjhFrameworkTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static ZjhAuthoritativeSession create(Map<String,Object> locked) {
        var session = (ZjhAuthoritativeSession) new ZjhGameProvider()
                .createAuthoritativeSession(new RoomCreationContext(29097, 101, locked)).orElseThrow();
        session.bindPlayerOwner(101, true);
        var table = (ZjhTable) session.legacyRoom();
        int count = (Integer) locked.getOrDefault("minimumPlayers", 2);
        for (int i = 0; i < count; i++) table.sit(101L + i);
        ZjhReadyFixture.start(table);
        return session;
    }

    private static ZjhAuthoritativeSession reconnect(ZjhAuthoritativeSession live) throws Exception {
        Map<String,Object> state = JSON.readValue(JSON.writeValueAsBytes(live.authoritativeState()),
                new com.fasterxml.jackson.core.type.TypeReference<>() {});
        var restored = ZjhAuthoritativeSession.restore(state);
        com.aoo.bcg.common.room.RoomOwnerBinding.copyVerified(live, restored);
        assertEquals(live.viewFor(101), restored.viewFor(101));
        return restored;
    }

    @Test void allFixedMatchesUseLockedPresentationAndNativeSettlement() throws Exception {
        int total = 0;
        for (var mode : RoundSettlementPresentation.values())
            for (int capacity : new int[]{8,10})
                for (int players : new int[]{2,4,6})
                    for (int rounds : new int[]{10,20,30}) {
                        var session = create(Map.of("settlementPresentation", mode.name(), "seatLimit", capacity,
                                "minimumPlayers", players, "totalRounds", rounds));
                        for (int round = 1; round <= rounds; round++) {
                            var game = (ZjhTable) session.legacyRoom();
                            assertEquals(round, game.roundNo());
                            assertEquals(0, session.scoredRoundForPersistence());
                            assertEquals(mode.name(), session.viewFor(101).get("settlementPresentation"));
                            while (game.state() == ZjhTable.State.PLAYING) game.fold(game.operatorSeat());
                            if (round == 1 || round == rounds) session = reconnect(session);
                            var finished = (ZjhTable) session.legacyRoom();
                            assertEquals(round, session.scoredRoundForPersistence());
                            var service = new ZjhSettlementService();
                            var before = session.authoritativeState();
                            assertEquals(service.settle(finished, round), service.settle(finished, round));
                            assertEquals(before, session.authoritativeState());
                            assertEquals(0L, finished.cumulativeScoreDeltas().values().stream().mapToLong(Long::longValue).sum());
                            var next = session.automaticNextRound().orElseThrow();
                            assertEquals(mode.displayDuration(), next.settlementDisplayDuration());
                            var now = Instant.now();
                            var offer = next.settledRoundForAutomaticReadiness(now);
                            assertEquals(round < rounds, offer.isPresent());
                            if (offer.isPresent()) {
                                assertTrue(next.advanceAfterAutomaticReadiness(offer.get(), now).isPresent());
                                assertTrue(next.advanceAfterAutomaticReadiness(offer.get(), now).isEmpty());
                            }
                            total++;
                        }
                    }
        assertEquals(720, total);
    }

    @Test void newRoomsWithoutPresentationInheritFloatingAndExplicitPopupSurvivesRestore() throws Exception {
        var fresh = create(Map.of());
        assertEquals("FLOATING", fresh.viewFor(101).get("settlementPresentation"));
        assertEquals("FLOATING", fresh.authoritativeState().get("settlementPresentation"));
        assertEquals(RoundSettlementPresentation.FLOATING.displayDuration(),
                reconnect(fresh).automaticNextRound().orElseThrow().settlementDisplayDuration());
        var popup = reconnect(create(Map.of("settlementPresentation", "POPUP")));
        assertEquals("POPUP", popup.viewFor(101).get("settlementPresentation"));
        assertEquals(RoundSettlementPresentation.POPUP.displayDuration(),
                popup.automaticNextRound().orElseThrow().settlementDisplayDuration());
    }

    @Test void oldSnapshotsKeepPopupAndUnknownModesAreRejected() {
        var old = new LinkedHashMap<>(create(Map.of()).authoritativeState());
        old.remove("settlementPresentation");
        var restored = ZjhAuthoritativeSession.restore(old);
        assertEquals("POPUP", restored.viewFor(101).get("settlementPresentation"));
        assertThrows(IllegalArgumentException.class, () -> create(Map.of("settlementPresentation", "BOGUS")));
    }

    private static ZjhAuthoritativeSession timed(int threshold, int participants) {
        var locked = new LinkedHashMap<String,Object>();
        RoomTrusteeClock.lock(locked, threshold, 10);
        locked.put("minimumPlayers", participants);
        locked.put("_timeoutTrusteeV1", threshold);
        return create(locked);
    }

    private static GameCommandRequest cancel(ZjhAuthoritativeSession session, int player, int seat, long version) {
        var table = (ZjhTable) session.legacyRoom();
        return new GameCommandRequest(ZjhCommandHandler.DISPATCH, "cancel-" + version, 100 + version,
                table.roomId(), table.roundNo(), ZjhGameProvider.PLAY_VERSION, Integer.toString(player), seat,
                Map.of("action", ZjhCommandHandler.CANCEL_HOSTING, "payload", Map.of("trusteeship", false),
                        "expectedStateVersion", version));
    }

    @Test void onlyArchivedTablesMayUseTheLegacyTimeoutSwitch() {
        for (var flag : Map.<String,Object>of("timeoutTrusteeEnabled", true, "_timeoutTrusteeV1", 3).entrySet()) {
            var fresh = create(Map.of(flag.getKey(), flag.getValue()));
            assertFalse(fresh.operationDeadline().open());
            assertFalse(fresh.tickLifecycle(Instant.now().plusSeconds(100)));
            var old = new LinkedHashMap<>(fresh.authoritativeState());
            old.put(flag.getKey(), flag.getValue());
            var restored = ZjhAuthoritativeSession.restore(old);
            var deadline = restored.operationDeadline();
            assertTrue(deadline.open());
            assertTrue(restored.tickLifecycle(deadline.deadline()));
            assertFalse(restored.tickLifecycle(deadline.deadline()));
        }
    }

    @Test void noHostWaitsForManualActionEvenAfterExpiry() throws Exception {
        var session = reconnect(create(Map.of("_timeoutTrusteeV1", -1)));
        var table = (ZjhTable) session.legacyRoom();
        assertFalse(session.operationDeadline().open());
        var before = session.authoritativeState();
        assertFalse(session.tickLifecycle(Instant.now().plusSeconds(100)));
        assertEquals(before, session.authoritativeState());
        table.bet(table.operatorSeat(), 1);
        assertEquals(3, table.pot());
    }

    @Test void threeDistinctTimeoutsFoldOnceEachAndHostingSurvivesReconnect() throws Exception {
        var session = timed(3, 2);
        for (int n = 1; n <= 4; n++) {
            var table = (ZjhTable) session.legacyRoom();
            var window = session.operationDeadline();
            assertEquals(table.seatOf(101), window.seatId());
            assertEquals(n >= 4, session.viewFor(101).get("hosting"));
            if (n == 4) assertTrue(window.deadline().isBefore(Instant.now().plusSeconds(2)));
            long version = session.stateVersion();
            assertFalse(session.tickLifecycle(window.deadline().minusMillis(1)));
            assertTrue(session.tickLifecycle(window.deadline()));
            assertFalse(session.tickLifecycle(window.deadline()));
            assertEquals(version + 1, session.stateVersion());
            assertEquals(n, session.scoredRoundForPersistence());
            assertEquals(table.seatOf(102), table.winnerSeat());
            assertEquals(Map.of(String.valueOf(window.seatId()), Math.min(n, 3)), session.viewFor(101).get("timeoutCounts"));
            assertEquals(n >= 3, session.viewFor(101).get("hosting"));
            assertEquals(false, session.viewFor(102).get("hosting"));
            assertEquals(false, session.viewFor(999).get("hosting"));
            assertFalse(session.viewFor(101).containsKey(RoomTrusteeClock.LOCK));
            table.continueRound();
            var original = session.operationDeadline();
            session = reconnect(session);
            assertEquals(original, session.operationDeadline());
        }
    }

    @Test void validManualBetClearsCountsButInvalidRequestsDoNot() {
        var session = timed(3, 2);
        var table = (ZjhTable) session.legacyRoom();
        assertTrue(session.tickLifecycle(session.operationDeadline().deadline()));
        table.continueRound();
        var prior = session.authoritativeState();
        assertThrows(IllegalArgumentException.class, () -> table.bet(table.operatorSeat(), 0));
        assertEquals(prior, session.authoritativeState());
        table.bet(table.operatorSeat(), 1);
        assertEquals(Map.of(),session.viewFor(101).get("timeoutCounts"));
    }

    private static GameCommandRequest betRequest(ZjhAuthoritativeSession session, Number version, Number amount) {
        var table = (ZjhTable) session.legacyRoom();
        return new GameCommandRequest(ZjhCommandHandler.DISPATCH, "bet-" + version, 900, table.roomId(),
                table.roundNo(), ZjhGameProvider.PLAY_VERSION, "101", table.seatOf(101),
                Map.of("action", ZjhCommandHandler.BET, "payload", Map.of("amount", amount),
                        "expectedStateVersion", version));
    }

    @Test void invalidOrReplayedDispatchCannotClearConsecutiveMisses() throws Exception {
        var live = timed(3, 2);
        var table = (ZjhTable) live.legacyRoom();
        var first = betRequest(live, live.stateVersion(), 1);
        live.execute(first);
        table.fold(table.operatorSeat());
        for (int n = 0; n < 2; n++) {
            table.continueRound();
            assertTrue(live.tickLifecycle(live.operationDeadline().deadline()));
        }
        table.continueRound();
        var restored = reconnect(live);
        String seat = Integer.toString(table.seatOf(101));
        var prior = restored.authoritativeState();
        long version = restored.stateVersion();
        assertEquals(Map.of(seat, 2), prior.get("timeoutCounts"));
        assertThrows(SecurityException.class, () -> restored.execute(first));
        assertThrows(SecurityException.class, () -> restored.execute(betRequest(restored, version + 0.5, 1)));
        for (Number amount : java.util.List.of(0, -1, 51, 1.5, 4294967297L)) {
            assertThrows(IllegalArgumentException.class, () -> restored.execute(betRequest(restored, version, amount)));
        }
        assertEquals(prior, restored.authoritativeState());
        var accepted = betRequest(restored, version, 1L);
        restored.execute(accepted);
        var after = restored.authoritativeState();
        assertEquals(Map.of(), after.get("timeoutCounts"));
        assertThrows(SecurityException.class, () -> restored.execute(accepted));
        assertEquals(after, restored.authoritativeState());
        var next = (ZjhTable) restored.legacyRoom();
        next.fold(next.operatorSeat());
        next.continueRound();
        assertTrue(restored.tickLifecycle(restored.operationDeadline().deadline()));
        assertEquals(Map.of(seat, 1), restored.viewFor(101).get("timeoutCounts"));
        assertEquals(false, restored.viewFor(101).get("hosting"));
    }

    @Test void manualLookFoldAndCompareResetOnlyAfterAcceptance() {
        for (String action : java.util.List.of("look", "fold", "compare")) {
            var locked = new LinkedHashMap<String,Object>();
            RoomTrusteeClock.lock(locked, 3, 10);
            locked.put("mustBlindRounds", 0);
            locked.put("compareStartRound", 1);
            var session = create(locked);
            var game = (ZjhTable) session.legacyRoom();
            int seat = game.seatOf(101);
            assertTrue(session.tickLifecycle(session.operationDeadline().deadline()));
            game.continueRound();
            var before = session.authoritativeState();
            assertEquals(Map.of(Integer.toString(seat), 1), before.get("timeoutCounts"));
            assertThrows(IllegalArgumentException.class, () -> game.compare(seat, seat));
            assertThrows(IllegalStateException.class, () -> game.fold(game.seatOf(102)));
            assertEquals(before, session.authoritativeState());
            switch (action) {
                case "look" -> game.look(seat);
                case "fold" -> game.fold(seat);
                case "compare" -> game.compare(seat, game.seatOf(102));
            }
            assertEquals(Map.of(), session.viewFor(101).get("timeoutCounts"), action);
        }
    }

    @Test void onlyCurrentOwnerCanCancelAndOtherHostedSeatsRemainUntouched() throws Exception {
        var session = timed(1, 4);
        var table = (ZjhTable) session.legacyRoom();
        int owner = table.seatOf(101);
        assertTrue(session.tickLifecycle(session.operationDeadline().deadline()));
        int other = table.operatorSeat();
        assertTrue(session.tickLifecycle(session.operationDeadline().deadline()));
        assertTrue(session.tickLifecycle(session.operationDeadline().deadline()));
        table.continueRound();
        var restored = reconnect(session);
        long version = restored.stateVersion();
        var before = restored.authoritativeState();
        assertThrows(SecurityException.class, () -> restored.execute(cancel(restored,102,owner,version)));
        assertThrows(SecurityException.class, () -> restored.execute(cancel(restored,101,owner,version-1)));
        assertEquals(before,restored.authoritativeState());
        Instant hostedDue = restored.operationDeadline().deadline();
        var request = cancel(restored,101,owner,version);
        assertEquals(false,restored.execute(request).body().get("hosting"));
        assertTrue(((java.util.List<?>)restored.viewFor(101).get("hostingSeats")).contains(other));
        assertThrows(SecurityException.class, () -> restored.execute(request));
        assertFalse(restored.tickLifecycle(hostedDue));
        assertTrue(restored.operationDeadline().deadline().isAfter(hostedDue));
        assertEquals(version+1,restored.stateVersion());
    }

    @Test void consecutiveAuthorityRebuildsPreserveEverySeatAcrossAllRoundCounts() throws Exception {
        var provider = new ZjhGameProvider();
        for (int players : new int[]{2,4,6,8,10}) {
            for (int rounds : new int[]{10,20,30}) {
                var session = (ZjhAuthoritativeSession) provider.createAuthoritativeSession(
                        new RoomCreationContext(29097, 101, Map.of("seatLimit", players == 10 ? 10 : 8,
                                "totalRounds", rounds))).orElseThrow();
                session.bindPlayerOwner(101, true);
                var live = (ZjhTable) session.legacyRoom();
                for (int i = 0; i < players; i++) live.sit(101L + i);
                ZjhReadyFixture.start(live);
                var fork = reconnect(session);
                for (int round = 1; round <= rounds; round++) {
                    var restored = (ZjhTable) fork.legacyRoom();
                    assertEquals(live.authoritativeSnapshot().get("seats"),
                            restored.authoritativeSnapshot().get("seats"), players + " seats, round " + round);
                    while (live.state() == ZjhTable.State.PLAYING) {
                        assertEquals(live.operatorSeat(), restored.operatorSeat());
                        live.fold(live.operatorSeat());
                        restored.fold(restored.operatorSeat());
                    }
                    assertEquals(live.finishedRoundDeltas(), restored.finishedRoundDeltas());
                    if (round == rounds) break;
                    fork = reconnect(reconnect(fork));
                    live.continueRound();
                    ((ZjhTable) fork.legacyRoom()).continueRound();
                }
            }
        }
    }

    @Test void malformedRoundCannotDriveUnboundedDealRecovery() {
        var state = new LinkedHashMap<>(create(Map.of()).authoritativeState());
        for (Number round : new Number[]{-1, 1.5, 11, Long.MAX_VALUE}) {
            state.put("roundNo", round);
            assertThrows(IllegalArgumentException.class, () -> ZjhAuthoritativeSession.restore(state));
        }
    }

    @Test void factoryRequiresPublishedDescriptorIncludingVersionAndId() {
        var factory = new ZjhPokerFamilyProviderFactory();
        var d = new ZjhGameProvider().descriptor();
        for (int id : new int[]{d.gameId(), 999}) {
            for (String version : new String[]{d.version(), "zjh-xqp-v2.0.0-candidate"}) {
                var candidate = new com.aoo.bcg.gamespi.GameDescriptor(id, d.code(), d.displayName(), d.category(),
                        d.family(), d.regionScope(), d.provinceCode(), d.cityCode(), version);
                assertEquals(d.equals(candidate), factory.create(candidate).isPresent());
            }
        }
    }

    private static Object preBet(Map<String,Object> view, int seat) {
        return ((Map<?,?>) ((Map<?,?>) view.get("seats")).get(seat)).get("preBet");
    }

    @Test void queuedBetIsPrivateSurvivesRecoveryAndChargesOnce() throws Exception {
        var session = create(Map.of());
        var game = (ZjhTable) session.legacyRoom();
        int current = game.operatorSeat();
        int other = game.seatOf(102);
        var before = session.authoritativeState();
        assertThrows(IllegalStateException.class, () -> game.preBet(current, 8));
        assertEquals(before, session.authoritativeState());
        game.preBet(other, 8);
        assertEquals(8, preBet(session.viewFor(102), other));
        assertEquals(0, preBet(session.viewFor(101), other));
        assertEquals(0, preBet(session.viewFor(999), other));
        var rebuilt = reconnect(session);
        assertEquals(8, preBet(rebuilt.viewFor(102), other));
        var restored = (ZjhTable) rebuilt.legacyRoom();
        assertEquals(11, restored.bet(current, 1));
        assertEquals(0, preBet(rebuilt.viewFor(102), other));
        assertEquals(current, restored.operatorSeat());
    }

    @Test void exceedingLookedCapLeavesFoldAvailableWithoutCharging() {
        var session = create(Map.of("maximumBet", 10, "compareStartRound", 1, "mustBlindRounds", 0));
        var game = (ZjhTable) session.legacyRoom();
        int first = game.operatorSeat();
        game.bet(first, 10);
        int next = game.operatorSeat();
        game.look(next);
        var afterLook = session.authoritativeState();
        assertEquals(20, session.viewFor(102).get("minimumBet"));
        assertThrows(IllegalArgumentException.class, () -> game.bet(next, 10));
        assertThrows(IllegalStateException.class, () -> game.compare(next, first));
        assertEquals(afterLook, session.authoritativeState());
        game.fold(next);
        assertEquals(ZjhTable.State.ROUND_FINISHED, game.state());
    }

    @Test void historicalFrameWithoutDealPositionIsViewableButNeverRedealt() {
        var s = create(Map.of());
        var game = (ZjhTable) s.legacyRoom();
        game.fold(game.operatorSeat());
        var old = new LinkedHashMap<>(game.authoritativeSnapshot());
        old.remove("roundNo");
        var restored = ZjhTable.restore(game.roomId(), old);
        assertEquals(game.viewFor(101).get("seats"), restored.viewFor(101).get("seats"));
        assertEquals(game.finishedRoundDeltas(), restored.finishedRoundDeltas());
        assertThrows(IllegalStateException.class, restored::continueRound);
    }

    @Test void chainedQueuedBetsAdvanceOncePerSeatAndStopOnManualTurn() {
        var session = create(Map.of("minimumPlayers", 6));
        var table = (ZjhTable) session.legacyRoom();
        int first = table.operatorSeat();
        for (long player = 102; player <= 106; player++) table.preBet(table.seatOf(player), 2);
        long prior = table.stateVersion();
        assertEquals(18, table.bet(first, 2));
        assertEquals(first, table.operatorSeat());
        assertEquals(prior + 6, table.stateVersion());
        assertEquals(2, session.viewFor(101).get("bettingRound"));
    }

    @Test void onlyAnExecutedPreBetBreaksTheTimeoutStreak() {
        for (boolean valid : new boolean[]{false, true}) {
            var session = timed(3, 2);
            var game = (ZjhTable) session.legacyRoom();
            int first = game.operatorSeat();
            int other = game.seatOf(102);
            for (int count = 1; count <= 2; count++) {
                game.bet(first, 1);
                assertTrue(session.tickLifecycle(session.operationDeadline().deadline()));
                game.continueRound();
            }
            var misses = Map.of(Integer.toString(other), 2);
            game.preBet(other, 1);
            assertEquals(misses, session.viewFor(102).get("timeoutCounts"));
            game.bet(first, valid ? 1 : 2);
            assertEquals(valid ? Map.of() : misses, session.viewFor(102).get("timeoutCounts"));
            assertEquals(valid ? first : other, game.operatorSeat());
        }
    }
}
