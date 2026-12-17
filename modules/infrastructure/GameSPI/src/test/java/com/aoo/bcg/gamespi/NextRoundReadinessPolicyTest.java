package com.aoo.bcg.gamespi;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.aoo.bcg.gamespi.NextRoundReadinessPolicy.CommittedSettlement;
import com.aoo.bcg.gamespi.NextRoundReadinessPolicy.CurrentSeat;
import com.aoo.bcg.gamespi.NextRoundReadinessPolicy.Phase;
import com.aoo.bcg.gamespi.NextRoundReadinessPolicy.Presence;
import com.aoo.bcg.gamespi.NextRoundReadinessPolicy.RoomWindow;
import com.aoo.bcg.gamespi.NextRoundReadinessPolicy.SeatLease;

class NextRoundReadinessPolicyTest {
    private static final long ROOM = 830001;
    private static final SeatLease FIRST = new SeatLease(0, 1001, "join-a");
    private static final SeatLease SECOND = new SeatLease(1, 1002, "join-b");
    private static final CommittedSettlement ROUND_ONE = new CommittedSettlement(
            ROOM, identity(20), 1, Set.of(FIRST, SECOND));
    private static final List<CurrentSeat> FILLED = List.of(present(SECOND), present(FIRST));

    @Test
    void initialFullRoomOrReconnectDoesNotBecomeManualReady() {
        var full = window(ROOM, identity(21), 0, Phase.INITIAL_WAITING, true, FILLED);
        assertTrue(NextRoundReadinessPolicy.plan(full, null, Set.of(), Set.of()).isEmpty());
        var staleAck = Set.of(ROUND_ONE.keyFor(FIRST), ROUND_ONE.keyFor(SECOND));
        assertTrue(NextRoundReadinessPolicy.plan(full, ROUND_ONE, staleAck, Set.of()).isEmpty());
    }

    @Test
    void settlementCommitAndConfirmedStayingAreBothNeeded() {
        var playing = window(ROOM, identity(20), 1, Phase.PLAYING, true, FILLED);
        var pending = window(ROOM, identity(20), 1, Phase.SETTLEMENT_PENDING, true, FILLED);
        var between = window(ROOM, identity(20), 1, Phase.BETWEEN_ROUNDS, true, FILLED);
        var onlyFirst = Set.of(ROUND_ONE.keyFor(FIRST));
        assertTrue(NextRoundReadinessPolicy.plan(playing, ROUND_ONE, onlyFirst, Set.of()).isEmpty());
        assertTrue(NextRoundReadinessPolicy.plan(pending, ROUND_ONE, onlyFirst, Set.of()).isEmpty());
        assertTrue(NextRoundReadinessPolicy.plan(between, null, onlyFirst, Set.of()).isEmpty());
        assertTrue(NextRoundReadinessPolicy.plan(between, ROUND_ONE, Set.of(), Set.of()).isEmpty());
        assertEquals(List.of(ROUND_ONE.keyFor(FIRST)), NextRoundReadinessPolicy.plan(between, ROUND_ONE, onlyFirst, Set.of()));
        assertEquals(List.of(ROUND_ONE.keyFor(FIRST), ROUND_ONE.keyFor(SECOND)),
                NextRoundReadinessPolicy.plan(between, ROUND_ONE,
                        Set.of(ROUND_ONE.keyFor(SECOND), ROUND_ONE.keyFor(FIRST)), Set.of()));
    }

    @Test
    void existingTerminalAndFamilyEligibilityCannotBeBypassed() {
        var ack = Set.of(ROUND_ONE.keyFor(FIRST));
        assertTrue(NextRoundReadinessPolicy.plan(window(ROOM, identity(21), 1, Phase.ENDING, true, FILLED),
                ROUND_ONE, ack, Set.of()).isEmpty());
        assertTrue(NextRoundReadinessPolicy.plan(window(ROOM, identity(21), 1, Phase.BETWEEN_ROUNDS, false, FILLED),
                ROUND_ONE, ack, Set.of()).isEmpty());
    }

    @Test
    void leavingDisconnectSpectatorsAndRobotsDoNotReceiveSyntheticReady() {
        var ack = Set.of(ROUND_ONE.keyFor(FIRST), ROUND_ONE.keyFor(SECOND));
        for (Presence presence : List.of(Presence.LEAVING, Presence.DISCONNECTED, Presence.SPECTATING, Presence.ROBOT)) {
            var seats = List.of(new CurrentSeat(FIRST, presence), present(SECOND));
            var current = window(ROOM, identity(20), 1, Phase.BETWEEN_ROUNDS, true, seats);
            assertEquals(List.of(ROUND_ONE.keyFor(SECOND)),
                    NextRoundReadinessPolicy.plan(current, ROUND_ONE, ack, Set.of()), presence.name());
        }
    }

    @Test
    void newSeatAdmissionsCannotInheritOldConfirmation() {
        var reseated = new SeatLease(0, FIRST.accountId(), "join-a-again");
        var seats = List.of(present(reseated), present(SECOND));
        var current = window(ROOM, identity(21), 1, Phase.BETWEEN_ROUNDS, true, seats);
        assertThrows(IllegalArgumentException.class, () -> ROUND_ONE.keyFor(reseated));
        assertTrue(NextRoundReadinessPolicy.plan(current, ROUND_ONE, Set.of(ROUND_ONE.keyFor(FIRST)), Set.of()).isEmpty());
        var successor = new SeatLease(0, 9001, "join-other-user");
        assertTrue(NextRoundReadinessPolicy.plan(window(ROOM, identity(22), 1, Phase.BETWEEN_ROUNDS, true,
                List.of(present(successor), present(SECOND))), ROUND_ONE, Set.of(ROUND_ONE.keyFor(FIRST)), Set.of()).isEmpty());
    }

    @Test
    void oldRoomGenerationUncommittedStateAndOldRoundAreRejected() {
        var ack = Set.of(ROUND_ONE.keyFor(FIRST));
        for (var current : List.of(
                window(ROOM + 1, identity(30), 1, Phase.BETWEEN_ROUNDS, true, FILLED),
                window(ROOM, new RoomRuntimeIdentity("other", 3, 4, 30), 1, Phase.BETWEEN_ROUNDS, true, FILLED),
                window(ROOM, new RoomRuntimeIdentity("room-a", 4, 4, 30), 1, Phase.BETWEEN_ROUNDS, true, FILLED),
                window(ROOM, new RoomRuntimeIdentity("room-a", 3, 5, 30), 1, Phase.BETWEEN_ROUNDS, true, FILLED),
                window(ROOM, identity(19), 1, Phase.BETWEEN_ROUNDS, true, FILLED),
                window(ROOM, identity(21), 2, Phase.BETWEEN_ROUNDS, true, FILLED))) {
            assertTrue(NextRoundReadinessPolicy.plan(current, ROUND_ONE, ack, Set.of()).isEmpty());
        }
    }

    @Test
    void reconnectPreservesTheSameKeyAndDurableReadyAcksAreNeverReapplied() {
        var first = ROUND_ONE.keyFor(FIRST);
        var second = ROUND_ONE.keyFor(SECOND);
        var ack = Set.of(first, second);
        assertEquals(List.of(first, second), NextRoundReadinessPolicy.plan(
                window(ROOM, identity(20), 1, Phase.BETWEEN_ROUNDS, true, FILLED), ROUND_ONE, ack, Set.of()));
        assertEquals(List.of(second), NextRoundReadinessPolicy.plan(
                window(ROOM, identity(30), 1, Phase.BETWEEN_ROUNDS, true, FILLED), ROUND_ONE, ack, Set.of(first)));
        assertTrue(NextRoundReadinessPolicy.plan(
                window(ROOM, identity(31), 1, Phase.BETWEEN_ROUNDS, true, FILLED), ROUND_ONE, ack, Set.of(first, second)).isEmpty());
        assertEquals(List.of(first, second), NextRoundReadinessPolicy.plan(
                window(ROOM, identity(32), 1, Phase.BETWEEN_ROUNDS, true, FILLED), ROUND_ONE, ack, Set.of()));
    }

    @Test
    void aNewSettledRoundNeedsItsOwnConfirmationsAndDoesNotReuseReadinessKeys() {
        var roundTwo = new CommittedSettlement(ROOM, identity(40), 2, Set.of(FIRST, SECOND));
        var current = window(ROOM, identity(40), 2, Phase.BETWEEN_ROUNDS, true, FILLED);
        assertTrue(NextRoundReadinessPolicy.plan(current, roundTwo, Set.of(ROUND_ONE.keyFor(FIRST)), Set.of()).isEmpty());
        assertEquals(List.of(roundTwo.keyFor(FIRST)), NextRoundReadinessPolicy.plan(current, roundTwo,
                Set.of(roundTwo.keyFor(FIRST)), Set.of(ROUND_ONE.keyFor(FIRST))));
    }

    @Test
    void duplicateAdmissionsFailClosed() {
        var duplicatePlayer = new SeatLease(2, FIRST.accountId(), "join-x");
        var duplicateSeat = new SeatLease(FIRST.seatId(), 1234, "join-y");
        var duplicateAdmission = new SeatLease(2, 5678, FIRST.admissionId());
        for (var duplicate : List.of(duplicatePlayer, duplicateSeat, duplicateAdmission)) {
            assertThrows(IllegalArgumentException.class,
                    () -> new CommittedSettlement(ROOM, identity(20), 1, Set.of(FIRST, duplicate)));
            assertThrows(IllegalArgumentException.class, () -> window(ROOM, identity(20), 1,
                    Phase.BETWEEN_ROUNDS, true, List.of(present(FIRST), present(duplicate))));
        }
    }

    private static CurrentSeat present(SeatLease lease) { return new CurrentSeat(lease, Presence.PRESENT_STAYING); }
    private static RoomRuntimeIdentity identity(long version) { return new RoomRuntimeIdentity("room-a", 3, 4, version); }
    private static RoomWindow window(long roomId, RoomRuntimeIdentity authority, int completed, Phase phase,
                                     boolean allowsAuto, List<CurrentSeat> seats) {
        return new RoomWindow(roomId, authority, completed, phase, allowsAuto, seats);
    }
}
