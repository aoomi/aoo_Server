package com.aoo.bcg.mahjong;

import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

import static com.aoo.bcg.mahjong.JianyangRegionalRules.FanCap.*;
import static com.aoo.bcg.mahjong.JianyangRegionalRules.PiaoMode.*;
import static org.junit.jupiter.api.Assertions.*;

class JianyangRegionalRulesTest {
    private static final String VERSION = "jianyang-isolated-rule-fixture";

    private static JianyangRegionalRules rules(int players, JianyangRegionalRules.FanCap cap,
            JianyangRegionalRules.PiaoMode piao, int multiplier) {
        return new JianyangRegionalRules("scjymj", VERSION, players, cap, piao, multiplier, 8);
    }

    @Test void originalWallForEachSupportedSeatCountHasOnlyBambooAndDots() {
        for (int players : List.of(2, 3, 4)) {
            MahjongTileSet set = rules(players, FOUR, NONE, 1).tileSet();
            List<Integer> wall = set.createWall();
            assertEquals(VERSION, set.playVersion());
            assertEquals(72, wall.size());
            assertEquals(18, set.copiesByTile().size());
            assertEquals(36, wall.stream().filter(MahjongSuit.TIAO::contains).count());
            assertEquals(36, wall.stream().filter(MahjongSuit.TONG::contains).count());
            for (int rank = 1; rank <= 9; rank++) {
                assertEquals(4, Collections.frequency(wall, 20 + rank));
                assertEquals(4, Collections.frequency(wall, 30 + rank));
            }
            assertTrue(set.flowerTiles().isEmpty());
            assertFalse(set.contains(11));
            assertFalse(set.contains(41));
            assertFalse(set.contains(60));
            assertFalse(set.contains(6001));
        }
    }

    @Test void matchesTenObservedOriginalScjymjPiaoAndCapResults() {
        // Golden observations from the original SCJYMJCalcPosEnd#calcFengDing implementation,
        // with actual SCJYMJRoom enum reads and bottom multiplier one.
        record Example(JianyangRegionalRules.FanCap cap, JianyangRegionalRules.PiaoMode mode,
                int raw, int factor, int expected) {}
        List<Example> original = List.of(
                new Example(FOUR, SELECTED_INSIDE, 20, 2, 16),
                new Example(FOUR, SELECTED_OUTSIDE, 20, 2, 32),
                new Example(FOUR, SEATED_INSIDE, 20, 2, 16),
                new Example(FOUR, SEATED_OUTSIDE, 20, 2, 32),
                new Example(FOUR, NONE, 20, 1, 16),
                new Example(FOUR, SELECTED_INSIDE, 6, 2, 12),
                new Example(FOUR, SELECTED_OUTSIDE, 6, 2, 12),
                new Example(FIVE, SELECTED_INSIDE, 20, 2, 32),
                new Example(FIVE, SELECTED_OUTSIDE, 20, 2, 40),
                new Example(LEGACY_FINITE_TWENTY, NONE, 2_000_000, 1, 1_048_576));
        for (Example e : original) {
            assertEquals(e.expected(), rules(3, e.cap(), e.mode(), 1)
                    .scoreAfterPiaoAndCap(e.raw(), e.factor()), e::toString);
        }
    }

    @Test void requiresExplicitRegionAndAValidConfiguration() {
        assertThrows(IllegalArgumentException.class,
                () -> new JianyangRegionalRules("mahjong1000", VERSION, 3, FOUR, NONE, 1, 8));
        for (String version : new String[] { null, "", " 	", " " + VERSION }) {
            assertThrows(IllegalArgumentException.class,
                    () -> new JianyangRegionalRules("scjymj", version, 3, FOUR, NONE, 1, 8));
        }
        assertThrows(IllegalArgumentException.class, () -> rules(1, FOUR, NONE, 1));
        assertThrows(IllegalArgumentException.class, () -> rules(5, FOUR, NONE, 1));
        assertThrows(IllegalArgumentException.class, () -> rules(3, null, NONE, 1));
        assertThrows(IllegalArgumentException.class, () -> rules(3, FOUR, null, 1));
        assertThrows(IllegalArgumentException.class, () -> rules(3, FOUR, NONE, 0));
        assertThrows(IllegalArgumentException.class, () -> rules(3, FOUR, NONE, -1));
    }

    @Test void eachApprovedMatchContinuesUntilItsExactLastRound() {
        assertEquals(List.of(8, 12, 16), JianyangRegionalRules.ROUND_OPTIONS);
        for (int limit : JianyangRegionalRules.ROUND_OPTIONS) {
            var rules = new JianyangRegionalRules("scjymj", VERSION, 3, FOUR, NONE, 1, limit);
            var progress = rules.newMatchProgress();
            for (int round = 1; round <= limit; round++) {
                assertFalse(progress.isComplete());
                assertEquals(round, progress.nextRoundNumber());
                var resumed = rules.restoreMatchProgress(limit, progress.settledRounds());
                assertEquals(progress, resumed);
                progress = resumed.afterRoundSettled(round);
            }
            assertTrue(progress.isComplete());
            assertEquals(limit, progress.settledRounds());
            assertEquals(progress, rules.restoreMatchProgress(limit, limit));
            assertThrows(IllegalStateException.class, progress::nextRoundNumber);
            var completed = progress;
            assertThrows(IllegalStateException.class, () -> completed.afterRoundSettled(limit + 1));
        }
    }

    @Test void rejectsUnsupportedLimitsAndDuplicateSkippedOrMismatchedSettlements() {
        for (int limit : List.of(0, 4, 10, 13, 17, 32)) {
            assertThrows(IllegalArgumentException.class,
                    () -> new JianyangRegionalRules("scjymj", VERSION, 4, FOUR, NONE, 1, limit));
        }

        var rules = new JianyangRegionalRules("scjymj", VERSION, 4, FOUR, NONE, 1, 12);
        var progress = rules.restoreMatchProgress(12, 8);
        assertFalse(progress.isComplete());
        assertEquals(9, progress.nextRoundNumber());
        assertEquals(9, progress.afterRoundSettled(9).settledRounds());
        assertThrows(IllegalArgumentException.class, () -> progress.afterRoundSettled(8));
        assertThrows(IllegalArgumentException.class, () -> progress.afterRoundSettled(10));
        assertThrows(IllegalArgumentException.class, () -> rules.restoreMatchProgress(8, 8));
        assertThrows(IllegalArgumentException.class, () -> rules.restoreMatchProgress(12, -1));
        assertThrows(IllegalArgumentException.class, () -> rules.restoreMatchProgress(12, 13));
    }

    @Test void restrictsPiaoFactorsAndNeverWrapsPointArithmetic() {
        var selected = rules(3, FOUR, SELECTED_INSIDE, 2);
        assertEquals(32, selected.scoreAfterPiaoAndCap(20, 4));
        assertEquals(16, selected.scoreAfterPiaoAndCap(4, 4));
        assertEquals(0, selected.scoreAfterPiaoAndCap(0, 2));
        assertEquals(32, selected.scoreAfterPiaoAndCap(Integer.MAX_VALUE, 4));
        assertThrows(IllegalArgumentException.class, () -> selected.scoreAfterPiaoAndCap(-1, 2));
        for (int factor : new int[] { -1, 0, 3, 5, Integer.MAX_VALUE }) {
            assertThrows(IllegalArgumentException.class, () -> selected.scoreAfterPiaoAndCap(10, factor));
        }
        assertThrows(IllegalArgumentException.class, () -> rules(3, FOUR, NONE, 1).scoreAfterPiaoAndCap(10, 2));
        var maximum = rules(3, LEGACY_FINITE_TWENTY, SELECTED_OUTSIDE, Integer.MAX_VALUE);
        assertEquals(Integer.MAX_VALUE, maximum.scoreAfterPiaoAndCap(Integer.MAX_VALUE, 1));
        assertThrows(ArithmeticException.class, () -> maximum.scoreAfterPiaoAndCap(Integer.MAX_VALUE, 4));
    }
}
