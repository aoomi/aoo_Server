package com.aoo.bcg.mahjong;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Map;
import org.junit.jupiter.api.Test;

class MahjongMatchSettlementStateTest {
  @Test
  void accumulatesSequentialRoundsAndRestoresExactly() {
    MahjongMatchSettlementState state = new MahjongMatchSettlementState(2);
    assertTrue(state.record(9, 1, "op-1", Map.of(10L, 4L, 20L, -4L)));
    assertFalse(state.roomFinished());
    assertTrue(state.record(9, 2, "op-2", Map.of(10L, -1L, 20L, 1L)));
    assertEquals(Map.of(10L, 3L, 20L, -3L), state.totalScore());
    assertTrue(state.roomFinished());

    MahjongMatchSettlementState restored = MahjongMatchSettlementState.restore(state.snapshot());
    assertEquals(state.snapshot(), restored.snapshot());
    assertEquals(Map.of(10L, -1L, 20L, 1L), restored.roundScoreDelta(2));
  }

  @Test
  void exactRetryIsIdempotentButConflictsAndGapsAreRejected() {
    MahjongMatchSettlementState state = new MahjongMatchSettlementState(3);
    Map<Long, Long> first = Map.of(10L, 2L, 20L, -2L);
    assertTrue(state.record(9, 1, "op-1", first));
    assertFalse(state.record(9, 1, "op-1", first));
    assertEquals(first, state.totalScore());
    assertThrows(IllegalStateException.class, () -> state.record(9, 1, "different", first));
    assertThrows(
        IllegalStateException.class, () -> state.record(9, 3, "op-3", Map.of(10L, 1L, 20L, -1L)));
    assertThrows(
        IllegalArgumentException.class, () -> state.record(9, 2, "op-2", Map.of(10L, 1L, 20L, 1L)));
  }

  @Test
  void restoreRejectsTamperedCumulativeTotals() {
    MahjongMatchSettlementState state = new MahjongMatchSettlementState(1);
    state.record(9, 1, "op-1", Map.of(10L, 2L, 20L, -2L));
    Map<String, Object> tampered = new java.util.LinkedHashMap<>(state.snapshot());
    tampered.put("totalScore", Map.of(10L, 99L, 20L, -2L));
    assertThrows(
        IllegalArgumentException.class, () -> MahjongMatchSettlementState.restore(tampered));
  }

  @Test
  void restoredReceiptMustMatchItsOrdinalAndHaveExactAmounts() {
    var base = Map.of(10L, 1L, 20L, -1L);
    var valid = Map.of("roomId", 1, "roundNo", 1, "operationId", "ok", "scoreDelta", base);
    for (var receipts :
        java.util.List.of(
            Map.of("2", valid),
            Map.of("1", Map.of("roomId", 1, "roundNo", 1, "scoreDelta", base)),
            Map.of(
                "1",
                Map.of(
                    "roomId",
                    1,
                    "roundNo",
                    1,
                    "operationId",
                    "bad",
                    "scoreDelta",
                    Map.of(10L, 1.25, 20L, -1.25))))) {
      assertThrows(
          IllegalArgumentException.class,
          () ->
              MahjongMatchSettlementState.restore(
                  Map.of("totalRounds", 2, "rounds", receipts, "totalScore", base)));
    }
  }
}
