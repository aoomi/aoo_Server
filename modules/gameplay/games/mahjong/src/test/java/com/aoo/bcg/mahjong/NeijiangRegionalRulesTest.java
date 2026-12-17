package com.aoo.bcg.mahjong;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.aoo.bcg.gamespi.RoomCreationContext;
import com.aoo.bcg.gamespi.RulePayload;
import com.aoo.bcg.mahjong.NeijiangRegionalRules.AfterSettlement;
import com.aoo.bcg.mahjong.NeijiangRegionalRules.ChaDaJiaoRound;
import com.aoo.bcg.mahjong.NeijiangRegionalRules.SeatAssessment;

class NeijiangRegionalRulesTest {
    private static final String CODE = NeijiangRegionalRules.GAME_CODE;

    @Test
    void archivedDrawDeckIsExactlyTwoSuitsAndScopedToExactNeijiangIdentity() {
        var deck = NeijiangRegionalRules.tileSet(CODE, "fixture-v1");
        assertEquals(72, deck.createWall().size());
        assertEquals(18, deck.copiesByTile().size());
        assertTrue(deck.flowerTiles().isEmpty());
        for (int rank = 1; rank <= 9; rank++) {
            assertEquals(4, deck.copiesByTile().get(20 + rank));
            assertEquals(4, deck.copiesByTile().get(30 + rank));
            assertFalse(deck.contains(10 + rank));
        }
        for (String other : List.of("njmj", "neijiang2002", "mahjong1000", "scjymj", "SCNJMJ", "scnjmj ")) {
            assertFalse(NeijiangRegionalRules.supports(other));
            assertThrows(IllegalArgumentException.class, () -> NeijiangRegionalRules.tileSet(other, "fixture-v1"));
            assertThrows(IllegalArgumentException.class, () -> NeijiangRegionalRules.settleChaDaJiao(other,
                    eligible(waiting(0, 4), notListening(1))));
        }
        assertTrue(NeijiangRegionalRules.supports(CODE));
    }

    @Test
    void oneWaitingSeatReceivesItsVerifiedAmountFromBothNonListeningSeats() {
        // Arrangement reproduced by the scratch end-state fixture: only seat 0 waits on 39.
        // 4 is a supplied, synthetic verified score for this test, not a regional default.
        var result = NeijiangRegionalRules.settleChaDaJiao(CODE,
                eligible(notListening(2), waiting(0, 4), notListening(1)));
        assertEquals(Map.of(0, 8L, 1, -4L, 2, -4L), result.totals());
        assertEquals(List.of(1, 2), result.lines().stream().map(MahjongRegionalRules.SettlementLine::payer).toList());
        assertTrue(result.lines().stream().allMatch(line -> line.receiver() == 0
                && line.points() == 4 && line.category().equals("CHA_DA_JIAO")));
    }

    @Test
    void differentListeningSeatsUseTheirOwnVerifiedAmountAndSettlementIsConserved() {
        var result = NeijiangRegionalRules.settleChaDaJiao(CODE,
                eligible(waiting(0, 3), notListening(1), waiting(2, 11), notListening(3)));
        assertEquals(Map.of(0, 6L, 1, -14L, 2, 22L, 3, -14L), result.totals());
        assertEquals(0, result.totals().values().stream().mapToLong(Long::longValue).sum());
        assertEquals(4, result.lines().size());
    }

    @Test
    void disabledWinnerOrHigherPriorityChaGuanSiProduceNoTransfers() {
        var seats = List.of(waiting(0, 4), notListening(1), notListening(2));
        for (var round : List.of(
                new ChaDaJiaoRound(true, false, false, false, seats),
                new ChaDaJiaoRound(true, true, true, false, seats),
                new ChaDaJiaoRound(true, true, false, true, seats))) {
            var result = NeijiangRegionalRules.settleChaDaJiao(CODE, round);
            assertTrue(result.lines().isEmpty());
            assertEquals(Map.of(0, 0L, 1, 0L, 2, 0L), result.totals());
        }
    }

    @Test
    void noMixedReadinessMeansNoSettlementLineEvenWithoutVerifiedMaximums() {
        var all = NeijiangRegionalRules.settleChaDaJiao(CODE,
                eligible(waiting(0, 0), waiting(1, 0)));
        var none = NeijiangRegionalRules.settleChaDaJiao(CODE, eligible(notListening(0), notListening(1)));
        assertEquals(Map.of(0, 0L, 1, 0L), all.totals());
        assertEquals(all, none);
        assertTrue(all.lines().isEmpty());
    }

    @Test
    void unfinishedMissingOrUnsupportedScoringEvidenceFailsClosed() {
        var seats = List.of(waiting(0, 3), notListening(1));
        assertThrows(IllegalStateException.class, () -> NeijiangRegionalRules.settleChaDaJiao(CODE,
                new ChaDaJiaoRound(false, true, false, false, seats)));
        assertThrows(IllegalArgumentException.class, () -> NeijiangRegionalRules.settleChaDaJiao(CODE,
                eligible(waiting(0, 0), notListening(1))));
        assertThrows(IllegalStateException.class, () -> NeijiangRegionalRules.settleChaDaJiao(CODE,
                eligible(waiting(0, 3), new SeatAssessment(1, false, 0, true))));
        assertThrows(IllegalArgumentException.class, () -> eligible(waiting(0, 2), notListening(0)));
        assertThrows(IllegalArgumentException.class, () -> new SeatAssessment(1, false, 4, false));
        assertThrows(IllegalArgumentException.class, () -> new SeatAssessment(4, false, 0, false));
        assertThrows(ArithmeticException.class, () -> NeijiangRegionalRules.settleChaDaJiao(CODE,
                eligible(waiting(0, Long.MAX_VALUE), notListening(1), notListening(2))));
    }

    @Test
    void matchCreateRequiresSpecificCanonicalRoundChoiceForNeijiang() {
        assertEquals(List.of(8, 12, 16), NeijiangRegionalRules.ROUND_COUNTS);
        assertEquals(8, limitWith(8).roundCount());
        assertEquals(12, limitWith(12L).roundCount());
        assertEquals(16, limitWith(new java.math.BigDecimal("16")).roundCount());
        for (Object invalid : List.of(0, 7, 9, 10, 13, 20, 32, 8.5, Double.NaN, "8", true,
                4_294_967_304L)) {
            assertThrows(IllegalArgumentException.class, () -> limitWith(invalid), String.valueOf(invalid));
        }
        for (var invalid : List.<Map<String, ?>>of(
                Map.of(), Map.of("setCount", 8), Map.of("roomDurationMinutes", 8),
                Map.of("roundCount", 8, "setCount", 32), Map.of("roundCount", 8, "roomDurationMinutes", 10),
                Map.of("roomEndSelection", "ROUND_COUNT:8"))) {
            assertThrows(IllegalArgumentException.class,
                    () -> NeijiangRegionalRules.requireMatchRoundLimit(CODE, RulePayload.copyOf(invalid)));
        }
        assertThrows(IllegalArgumentException.class,
                () -> NeijiangRegionalRules.requireMatchRoundLimit("mahjong1000", RulePayload.copyOf(Map.of("roundCount", 8))));
    }

    @Test
    void lockedRoomCreationInputDoesNotInheritAnEditedDefault() {
        var draft = new java.util.LinkedHashMap<String, Object>();
        draft.put("roundCount", 12);
        var context = new RoomCreationContext(1386007L, 830101L, draft);
        draft.put("roundCount", 32);
        var locked = NeijiangRegionalRules.requireMatchRoundLimit(CODE, context.immutableRules());
        assertEquals(12, locked.roundCount());
        assertThrows(IllegalArgumentException.class,
                () -> NeijiangRegionalRules.requireMatchRoundLimit(CODE, RulePayload.copyOf(draft)));
    }

    @Test
    void eachApprovedLimitControlsBothContinueAndFinalSettlementWithoutAnExtraRound() {
        for (int total : List.of(8, 12, 16)) {
            var limit = limitWith(total);
            assertDoesNotThrow(() -> limit.requireRoundToStart(0, 1));
            assertThrows(IllegalStateException.class, () -> limit.afterVerifiedSettlement(0));
            assertThrows(IllegalStateException.class, () -> limit.afterVerifiedSettlement(-1));
            assertThrows(IllegalStateException.class, () -> limit.requireRoundToStart(0, 2));
            assertThrows(IllegalStateException.class, () -> limit.requireRoundToStart(-1, 1));
            for (int completed = 1; completed < total; completed++) {
                int committed = completed;
                assertEquals(AfterSettlement.CONTINUE, limit.afterVerifiedSettlement(committed));
                assertDoesNotThrow(() -> limit.requireRoundToStart(committed, committed + 1));
                assertThrows(IllegalStateException.class, () -> limit.requireRoundToStart(committed, committed));
                assertThrows(IllegalStateException.class, () -> limit.requireRoundToStart(committed, committed + 2));
            }
            assertEquals(AfterSettlement.END_MATCH, limit.afterVerifiedSettlement(total));
            assertThrows(IllegalStateException.class, () -> limit.afterVerifiedSettlement(total + 1));
            assertThrows(IllegalStateException.class, () -> limit.requireRoundToStart(total, total + 1));
        }
    }

    private static NeijiangRegionalRules.MatchRoundLimit limitWith(Object roundCount) {
        return NeijiangRegionalRules.requireMatchRoundLimit(CODE, RulePayload.copyOf(Map.of("roundCount", roundCount)));
    }

    private static SeatAssessment waiting(int seatId, long verifiedHuPoints) {
        return new SeatAssessment(seatId, true, verifiedHuPoints, false);
    }

    private static SeatAssessment notListening(int seatId) {
        return new SeatAssessment(seatId, false, 0, false);
    }

    private static ChaDaJiaoRound eligible(SeatAssessment... seats) {
        return new ChaDaJiaoRound(true, true, false, false, List.of(seats));
    }
}
