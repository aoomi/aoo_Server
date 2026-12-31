package com.aoo.bcg.poker.cx;

import com.aoo.bcg.gamespi.CarryBillingEffectSource.Kind;
import com.aoo.bcg.gamespi.CarryBillingEffectSource.Stage;
import com.aoo.bcg.gamespi.GameCommandRequest;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

/** Module-level boundaries only. No simulated database commit is treated as a real receipt. */
final class CxCarryRecoveryTest {
    private final CxCycleTest table = new CxCycleTest();

    private GameCommandRequest request(String action, String id, long score) {
        return new GameCommandRequest("poker.chengdu2999." + action + "_req", id, 1, 1001,
            (int) table.view(1).get("round"), CxRules.VERSION, "1", table.seat(1), Map.of("carryScore", score));
    }

    private long score(long player) {
        return (long) ((Map<?, ?>) table.view(player).get("scores")).get(table.seat(player));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ROOM_ROUNDS", "PLAYER_ROUNDS", "PLAYER_TIME"})
    void discardedConfirmationCanBeRetriedFromReservationWithoutDuplicatingCredit(String mode) {
        table.create(mode, 2);
        table.game.sit(1L, 0, "reserve");
        var before = table.game.authoritativeState();
        var confirm = request("sit", "confirm", 200);
        assertEquals(Kind.CONFIRM, table.game.proposeCarry(confirm).orElseThrow().kind());
        assertEquals(before, table.game.authoritativeState());
        table.game.execute(confirm);
        var expected = table.game.pendingCarryEffects();
        assertEquals(List.of(Stage.REQUESTED, Stage.APPLIED),
            expected.effects().stream().map(e -> e.stage()).toList());

        // Discard the uncommitted instance. Restore only the last accepted state.
        table.game = CxSession.restore(before);
        assertEquals("RESERVED", table.view(1).get("viewerStatus"));
        assertTrue(table.game.pendingCarryEffects().effects().isEmpty());
        table.game.execute(confirm);
        assertEquals(200, score(1));
        assertEquals(expected, table.game.pendingCarryEffects());

        table.game = CxSession.restore(table.game.authoritativeState());
        var pending = table.game.authoritativeState();
        assertThrows(IllegalArgumentException.class, () ->
            table.game.acknowledgeCarryEffects(expected.throughOrdinal(), "wrong"));
        assertEquals(pending, table.game.authoritativeState());
        table.game.acknowledgeCarryEffects(expected.throughOrdinal(), expected.hash());
        var committed = table.game.authoritativeState();
        table.game = CxSession.restore(committed);
        table.game.acknowledgeCarryEffects(expected.throughOrdinal(), expected.hash());
        assertThrows(IllegalStateException.class, () -> table.game.execute(confirm));
        assertEquals(committed, table.game.authoritativeState());
        assertTrue(table.game.pendingCarryEffects().effects().isEmpty());
        assertFalse(table.view(1).containsKey("carryBilling"));
    }

    @Test void modernRebuyIsUsedOnceOnlyOnNextDeal() {
        table.create("PLAYER_ROUNDS", 2);
        table.take(1, 6);
        table.take(2, 200);
        table.deal();
        table.rest();
        var prior = table.game.pendingCarryEffects();
        table.game.acknowledgeCarryEffects(prior.throughOrdinal(), prior.hash());
        var session = table.cycle(1).get("sessionId");
        var rebuy = request("rebuy", "add", 100);
        assertEquals(Kind.REBUY, table.game.proposeCarry(rebuy).orElseThrow().kind());
        table.game.execute(rebuy);
        assertEquals(session, table.cycle(1).get("sessionId"));
        assertEquals(103, score(1));
        var batch = table.game.pendingCarryEffects();
        assertEquals(List.of(Stage.REQUESTED, Stage.APPLIED), batch.effects().stream().map(e -> e.stage()).toList());
        var restored = CxSession.restore(table.game.authoritativeState());
        assertEquals(batch, restored.pendingCarryEffects());
        assertThrows(IllegalStateException.class, () -> restored.execute(rebuy));
        assertEquals(table.game.authoritativeState(), restored.authoritativeState());
        table.game.acknowledgeCarryEffects(batch.throughOrdinal(), batch.hash());
        table.deal();
        table.rest();
        table.deal();
        var used = table.game.pendingCarryEffects().effects();
        assertEquals(1, used.size());
        assertEquals(Stage.USED, used.getFirst().stage());
        assertEquals(batch.effects().getFirst().attemptId(), used.getFirst().attemptId());
        assertEquals(100, used.getFirst().carryScore());
    }

    private Map<?, ?> firstReceipt() {
        var billing = (Map<?, ?>) table.game.authoritativeState().get("carryBilling");
        return (Map<?, ?>) ((List<?>) billing.get("attempts")).getFirst();
    }

    @Test void unusedReceiptCannotMutatePriorSnapshotsOrBecomeUsedAfterRestore() {
        table.create("PLAYER_ROUNDS", 2);
        table.take(1, 200);
        var applied = firstReceipt();
        table.stand(1);
        var ended = firstReceipt();
        assertEquals(false, applied.get("terminated"));
        assertEquals(true, ended.get("terminated"));
        assertEquals(false, ended.get("used"));
        assertEquals(applied.get("attemptId"), ended.get("attemptId"));
        assertThrows(UnsupportedOperationException.class, ended::clear);
        table.take(1, 100);
        table.take(2, 100);
        table.deal();
        var batch = table.game.pendingCarryEffects();
        table.game.acknowledgeCarryEffects(batch.throughOrdinal(), batch.hash());
        table.game = CxSession.restore(table.game.authoritativeState());
        assertEquals(ended, firstReceipt());
        assertTrue(table.game.pendingCarryEffects().effects().isEmpty());
    }

    @Test void rebuyTimeoutBalancesEachPlayersContributionWithoutPostingAnotherRound() {
        table.create("ROOM_ROUNDS", 2);
        table.take(1, 5);
        table.take(2, 5);
        table.deal();
        table.rest();
        assertEquals(1, table.game.scoredRoundForPersistence());
        var delta = (Map<?, ?>) table.view(1).get("lastDelta");
        assertEquals(6L, table.view(1).get("mangoPool"));
        for (long id : List.of(1L, 2L)) {
            assertEquals(-3L, delta.get(id));
            assertEquals(2, score(id));
        }
        table.tick(120_000);
        assertEquals("REBUY_TIMEOUT", table.view(1).get("endReason"));
        assertEquals(0L, table.view(1).get("mangoPool"));
        var refunds = (Map<?, ?>) table.view(1).get("poolRefunds");
        assertEquals(2, refunds.size());
        for (long id : List.of(1L, 2L)) {
            assertEquals(3L, refunds.get(id));
            long net = (long) delta.get(id) + (long) refunds.get(id);
            assertEquals(0, net);
            assertEquals(net, table.cycle(id).get("net"));
            assertEquals(5 + net, score(id));
        }
        var settled = table.game.authoritativeState();
        var restored = CxSession.restore(settled);
        assertEquals(0, restored.scoredRoundForPersistence());
        assertFalse(restored.tickLifecycle(table.time.instant().plusSeconds(120)));
        assertEquals(settled, restored.authoritativeState());
        assertEquals(refunds, restored.viewFor(1).get("poolRefunds"));
    }
}
