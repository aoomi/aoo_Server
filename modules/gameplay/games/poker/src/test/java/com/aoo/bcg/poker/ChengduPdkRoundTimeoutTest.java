package com.aoo.bcg.poker;

import static org.junit.jupiter.api.Assertions.*;

import com.aoo.bcg.gamespi.GameCommandRequest;
import com.aoo.bcg.gamespi.RoomCreationContext;
import com.aoo.bcg.gamespi.GameDescriptor;
import com.aoo.bcg.gamespi.GameCategory;
import com.aoo.bcg.gamespi.RegionScope;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

final class ChengduPdkRoundTimeoutTest {
    private static final long ROOM = 5241, OWNER = 20, GUEST = 21;
    private static final long ONE_DAY = 86_400_000L;
    private static final String CLOCK = "roundLimitAtEpochMillis";
    private static final String VERSION = "chengdu2001-v1.0.0";
    private static final PdkGameProvider CHENGDU = new PdkGameProvider(new GameDescriptor(2001,
            PdkBusinessCodes.CHENGDU, "成都跑得快", GameCategory.POKER, PaoDeKuaiFamily.CODE,
            RegionScope.CITY, "四川", "成都", VERSION));

    private static PokerAuthoritativeSession room(Map<String,Object> overrides) {
        return room(CHENGDU, overrides);
    }

    private static PokerAuthoritativeSession room(PdkGameProvider provider, Map<String,Object> overrides) {
        var rules = new LinkedHashMap<String,Object>(Map.of("playerCount", 2, "roundCount", 2,
                "declaredRoundTimeoutSeconds", 86_400, "operationTimeoutSeconds", 0,
                "playRule", List.of()));
        rules.putAll(overrides);
        return (PokerAuthoritativeSession) provider.roomFactory().create(provider==CHENGDU?XmlFixture.load(overrides.containsKey("operationTimeoutSeconds")?"chengdu2001-enabled":"chengdu2001",ROOM,OWNER):new RoomCreationContext(ROOM, OWNER, rules))
                .requireAuthoritativeSession();
    }

    private static PokerAuthoritativeSession restored(Map<String,Object> saved) {
        return (PokerAuthoritativeSession) CHENGDU.restoreAuthoritativeSession(saved).orElseThrow();
    }

    private static PokerAuthoritativeSession deal(PokerAuthoritativeSession room) {
        command(room, "join", GUEST, 1);
        command(room, "ready", OWNER, 0);
        command(room, "ready", GUEST, 1);
        return room;
    }

    private static void command(PokerAuthoritativeSession room, String op, long player, int seat) {
        command(room, op, player, seat, Map.of());
    }

    private static void command(PokerAuthoritativeSession room, String op, long player, int seat, Map<String,Object> body) {
        room.execute(new GameCommandRequest("poker." + op + "_req", op + "-" + room.stateVersion(),
                room.stateVersion() + 1, ROOM, 0, room.family().profile().version(), String.valueOf(player), seat, body));
    }

    private static long limit(PokerAuthoritativeSession room) {
        return ((Number) room.authoritativeState().get(CLOCK)).longValue();
    }

    private static Instant at(long millis) {
        return Instant.ofEpochMilli(millis);
    }

    private static long voteDeadline(PokerAuthoritativeSession room) {
        return ((Number) ((Map<?,?>) room.authoritativeState().get("dissolveVote")).get("deadlineEpochMillis")).longValue();
    }

    @Test void newDealUsesRealServerTimeAndReconnectCannotRefreshTheLimit() {
        var room = room(Map.of());
        assertFalse(room.authoritativeState().containsKey(CLOCK));
        assertFalse(room.tickLifecycle(Instant.now().plusSeconds(100_000)));
        assertFalse(room.isTerminal());
        long beforeDeal = System.currentTimeMillis();
        deal(room);
        long due = limit(room);
        assertTrue(due >= beforeDeal + ONE_DAY && due <= System.currentTimeMillis() + ONE_DAY);
        assertFalse(room.viewFor(OWNER).containsKey(CLOCK));
        assertTrue(room.operationDeadline().unlimited());

        var restored = restored(room.authoritativeState());
        assertEquals(due, limit(restored));
        long version = restored.stateVersion();
        assertFalse(restored.tickLifecycle(at(due - 1)));
        assertEquals(version, restored.stateVersion());
        assertTrue(restored.tickLifecycle(at(due)));
        assertEquals("ROUND_TIME_LIMIT", restored.terminalReason());
        assertEquals("DISSOLVED", restored.viewFor(OWNER).get("phase"));
        assertEquals(version + 1, restored.stateVersion());
        assertEquals(false, restored.authoritativeState().get("roundScored"));
        assertEquals(room.authoritativeState().get("totalScores"), restored.authoritativeState().get("totalScores"));
        assertEquals(room.authoritativeState().get("winCounts"), restored.authoritativeState().get("winCounts"));
        assertEquals(room.authoritativeState().get("loseCounts"), restored.authoritativeState().get("loseCounts"));
        assertEquals(room.authoritativeState().get("playHistory"), restored.authoritativeState().get("playHistory"));
        assertFalse(restored.authoritativeState().containsKey(CLOCK));
        assertFalse(restored.tickLifecycle(at(due + ONE_DAY)));
        assertEquals(version + 1, restored.stateVersion());
        assertTrue(restored(restored.authoritativeState()).isTerminal());
    }

    @Test void rejectsRetiredRawRoomRules() {
        assertThrows(IllegalArgumentException.class, () -> CHENGDU.roomFactory().create(new RoomCreationContext(ROOM,OWNER,Map.of())));
    }

    @Test void singleTurnClockStillWorksAndRoundCapDoesNotPlayOrCreateMisses() {
        var room = deal(room(Map.of("operationTimeoutSeconds", 20)));
        long due = limit(room);
        var turn = room.operationDeadline();
        assertFalse(turn.unlimited());
        assertTrue(room.tickLifecycle(turn.deadline()));
        assertEquals(due, limit(room));
        var missed = room.authoritativeState().get("missedOperations");
        var history = room.authoritativeState().get("playHistory");
        assertTrue(room.tickLifecycle(at(due)));
        assertEquals("ROUND_TIME_LIMIT", room.terminalReason());
        assertEquals(missed, room.authoritativeState().get("missedOperations"));
        assertEquals(history, room.authoritativeState().get("playHistory"));
    }

    @Test void aLatePlayIsRejectedBeforeTheSerialPersistenceTick() {
        var saved = new LinkedHashMap<>(deal(room(Map.of())).authoritativeState());
        saved.put(CLOCK, System.currentTimeMillis() - 1);
        var room = restored(saved);
        int seat = room.operationDeadline().seatId();
        var cards = ((PokerTurnState) room.authoritativeState().get("state")).hands().get(seat);
        long count = room.stateVersion();
        var rejection = assertThrows(IllegalStateException.class,
                () -> command(room, "play", OWNER + seat, seat, Map.of("cards", List.of(cards.getFirst()))));
        assertEquals("round time limit reached", rejection.getMessage());
        assertEquals(count, room.stateVersion());
        assertFalse(room.isTerminal());
        assertTrue(room.tickLifecycle(Instant.now()));
        assertTrue(room.isTerminal());
    }

    @Test void pendingVotesStillCanResolveAndTakePrecedenceOverTheAbsoluteLimit() {
        var started = deal(room(Map.of()));
        command(started, "dissolve", OWNER, 0);
        var saved = new LinkedHashMap<>(started.authoritativeState());
        saved.put(CLOCK, System.currentTimeMillis() - 1);
        var delayed = restored(saved);
        assertFalse(delayed.tickLifecycle(Instant.now()));
        assertFalse(delayed.isTerminal());
        command(delayed, "dissolve_agree", GUEST, 1);
        assertEquals("VOTE_APPROVED", delayed.terminalReason());

        var automatic = restored(saved);
        assertTrue(automatic.tickLifecycle(at(voteDeadline(automatic))));
        assertEquals("VOTE_TIMEOUT_APPROVED", automatic.terminalReason());

        var refused = restored(saved);
        command(refused, "dissolve_refuse", GUEST, 1);
        assertTrue(refused.tickLifecycle(Instant.now()));
        assertEquals("ROUND_TIME_LIMIT", refused.terminalReason());

        var rejectingVoteSnapshot = new LinkedHashMap<>(saved);
        var rejectingVote = new LinkedHashMap<Object,Object>((Map<?,?>) saved.get("dissolveVote"));
        rejectingVote.put("approveOnTimeout", false);
        rejectingVoteSnapshot.put("dissolveVote", rejectingVote);
        var rejectedOnTimeout = restored(rejectingVoteSnapshot);
        Instant expiredVote = at(voteDeadline(rejectedOnTimeout));
        assertTrue(rejectedOnTimeout.tickLifecycle(expiredVote));
        assertFalse(rejectedOnTimeout.isTerminal());
        assertEquals("VOTE_TIMEOUT_REJECTED", rejectedOnTimeout.authoritativeState().get("dissolveReason"));
        assertTrue(rejectedOnTimeout.tickLifecycle(expiredVote));
        assertEquals("ROUND_TIME_LIMIT", rejectedOnTimeout.terminalReason());
    }

    @Test void roundTimerDoesNotApplyToAnotherCatalogGame() {

        var otherProvider = new PdkGameProvider(new GameDescriptor(2009, "unrelated-pdk", "其他跑得快",
                GameCategory.POKER, PaoDeKuaiFamily.CODE, RegionScope.CITY, "四川", "其他", VERSION));
        var other = deal(room(otherProvider, Map.of()));
        assertFalse(other.authoritativeState().containsKey(CLOCK));
        assertFalse(other.tickLifecycle(Instant.now().plusSeconds(100_000)));
    }

    @Test void ordinarySettlementClearsTheClockAndTheNextDealRestartsItWithoutChangingSavedScores() {
        var active = deal(room(Map.of()));
        var saved = new LinkedHashMap<>(active.authoritativeState());
        // A consistent near-terminal fixture: all cards removed from the next
        // player's hand go to stock, keeping the restored room's deck complete.
        var turn = (PokerTurnState) saved.get("state");
        int seat = turn.currentSeat();
        var hands = new LinkedHashMap<>(turn.hands());
        var remaining = new ArrayList<>(hands.get(seat));
        var lastCard = remaining.removeFirst();
        hands.put(seat, List.of(lastCard));
        var stock = new ArrayList<Integer>();
        ((List<?>) saved.get("undealtCards")).forEach(card -> stock.add(((Number)card).intValue()));
        stock.addAll(remaining);
        saved.put("undealtCards", stock);
        saved.put("state", new PokerTurnState(hands, seat, null, -1, java.util.Set.of(), false, -1));
        saved.remove(CLOCK); // Simulate a room already in progress when upgraded.
        var room = restored(saved);
        command(room, "play", OWNER + seat, seat, Map.of("cards", List.of(lastCard),
                "expectedStateVersion", room.stateVersion(), "trickId", room.authoritativeState().get("trickId"),
                "operationId", room.operationDeadline().operationId()));
        assertEquals("FINISHED", room.viewFor(OWNER).get("phase"));
        assertEquals(true, room.authoritativeState().get("roundScored"));
        assertFalse(room.authoritativeState().containsKey(CLOCK));
        assertFalse(room.tickLifecycle(Instant.now().plusSeconds(100_000)));
        var settledScores = room.authoritativeState().get("totalScores");
        command(room, "continue", OWNER, 0);
        assertFalse(room.authoritativeState().containsKey(CLOCK));
        long beforeDeal = System.currentTimeMillis();
        command(room, "continue", GUEST, 1);
        assertEquals(2, room.viewFor(OWNER).get("roundNo"));
        long nextDue = limit(room);
        assertTrue(nextDue >= beforeDeal + ONE_DAY && nextDue <= System.currentTimeMillis() + ONE_DAY);
        assertTrue(room.tickLifecycle(at(nextDue)));
        assertEquals(settledScores, room.authoritativeState().get("totalScores"));
        assertEquals(false, room.authoritativeState().get("roundScored"));
    }
}
