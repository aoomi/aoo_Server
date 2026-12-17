package com.aoo.bcg.mahjong;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Verified fragments of the original Jianyang rules: the 72-tile wall and the piao/cap score.
 * The match length follows the project choice (8, 12, 16). No room provider, pricing or defaults.
 */
public record JianyangRegionalRules(String gameCode, String playVersion, int playerCount,
        FanCap fanCap, PiaoMode piaoMode, int baseMultiplier, int roundLimit) {
    public static final String GAME_CODE = "scjymj";
    public static final List<Integer> ROUND_OPTIONS = List.of(8, 12, 16);

    private static final Map<Integer, Integer> TILE_COPIES = tileCopies();

    public enum FanCap {
        FOUR(4),
        FIVE(5),
        /** Historical finite 2^20 cap; not equivalent to the draft label “不封顶”. */
        LEGACY_FINITE_TWENTY(20);

        private final int exponent;

        FanCap(int exponent) {
            this.exponent = exponent;
        }
    }

    public enum PiaoMode {
        SELECTED_INSIDE(true),
        SELECTED_OUTSIDE(false),
        SEATED_INSIDE(true),
        SEATED_OUTSIDE(false),
        NONE(false);

        private final boolean insideCap;

        PiaoMode(boolean insideCap) {
            this.insideCap = insideCap;
        }
    }

    public JianyangRegionalRules {
        if (!GAME_CODE.equals(gameCode)) {
            throw new IllegalArgumentException("Jianyang rules require the scjymj game code");
        }
        if (playVersion == null || playVersion.isBlank() || !playVersion.equals(playVersion.strip())) {
            throw new IllegalArgumentException("Jianyang rules require an exact playVersion");
        }
        if (playerCount < 2 || playerCount > 4) {
            throw new IllegalArgumentException("Jianyang wall is verified for two to four players");
        }
        if (fanCap == null || piaoMode == null || baseMultiplier < 1) {
            throw new IllegalArgumentException("Jianyang requires an explicit finite cap, piao mode and positive multiplier");
        }
        requireRoundLimit(roundLimit);
    }

    /** Starts an empty settlement cursor bound to the immutable room rule. */
    public MatchProgress newMatchProgress() {
        return new MatchProgress(roundLimit, 0);
    }

    /** Rejects a saved cursor for a different match length, rather than reinterpreting it. */
    public MatchProgress restoreMatchProgress(int savedRoundLimit, int settledRounds) {
        if (savedRoundLimit != roundLimit) {
            throw new IllegalArgumentException("saved Jianyang round limit does not match the room rule");
        }
        return new MatchProgress(roundLimit, settledRounds);
    }

    /**
     * The number of already settled rounds, not the most recently dealt round.
     * A room provider must commit this progress with its round settlement before allowing
     * continuation, and publish the match settlement only when this cursor is complete.
     */
    public record MatchProgress(int roundLimit, int settledRounds) {
        public MatchProgress {
            requireRoundLimit(roundLimit);
            if (settledRounds < 0 || settledRounds > roundLimit) {
                throw new IllegalArgumentException("settled Jianyang rounds are outside the match");
            }
        }

        public boolean isComplete() {
            return settledRounds == roundLimit;
        }

        public int nextRoundNumber() {
            if (isComplete()) {
                throw new IllegalStateException("Jianyang match is already complete");
            }
            return settledRounds + 1;
        }

        public MatchProgress afterRoundSettled(int roundNumber) {
            if (roundNumber != nextRoundNumber()) {
                throw new IllegalArgumentException("Jianyang round settlement is duplicate or out of order");
            }
            return new MatchProgress(roundLimit, roundNumber);
        }
    }

    private static void requireRoundLimit(int roundLimit) {
        if (!ROUND_OPTIONS.contains(roundLimit)) {
            throw new IllegalArgumentException("Jianyang round limit must be 8, 12 or 16");
        }
    }

    /** The original wall is nine ranks of bamboo and dots, four copies each, with no other tiles. */
    public MahjongTileSet tileSet() {
        return new MahjongTileSet(playVersion, TILE_COPIES, Set.of());
    }

    /**
     * Applies the SCJYMJCalcPosEnd cap branch to a non-negative, already computed hand score.
     * The caller supplies the authoritative factor (each of the two participants contributes
     * zero or one piao). This is not a complete settlement or a piao-selection state machine.
     */
    public int scoreAfterPiaoAndCap(int rawHandPoints, int piaoFactor) {
        if (rawHandPoints < 0) {
            throw new IllegalArgumentException("hand points must be non-negative");
        }
        if ((piaoFactor != 1 && piaoFactor != 2 && piaoFactor != 4)
                || (piaoMode == PiaoMode.NONE && piaoFactor != 1)) {
            throw new IllegalArgumentException("invalid piao factor for the configured Jianyang mode");
        }

        long cap = (1L << fanCap.exponent) * baseMultiplier;
        // Use widened arithmetic, then reject an unrepresentable result instead of wrapping.
        long score = piaoMode.insideCap
                ? Math.min((long) rawHandPoints * piaoFactor, cap)
                : Math.min(rawHandPoints, cap) * piaoFactor;
        return Math.toIntExact(score);
    }

    private static Map<Integer, Integer> tileCopies() {
        var copies = new LinkedHashMap<Integer, Integer>();
        for (int rank = 1; rank <= 9; rank++) {
            copies.put(20 + rank, 4);
            copies.put(30 + rank, 4);
        }
        return Map.copyOf(copies);
    }
}
