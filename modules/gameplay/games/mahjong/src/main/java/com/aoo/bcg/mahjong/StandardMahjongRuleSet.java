package com.aoo.bcg.mahjong;

import java.util.List;
import java.util.Set;

public final class StandardMahjongRuleSet implements MahjongRuleSet<MahjongState> {
    private final StandardMahjongConfig config;
    private final StandardMahjongWinDetector wins = new StandardMahjongWinDetector();
    public StandardMahjongRuleSet(StandardMahjongConfig config) { this.config = java.util.Objects.requireNonNull(config); }

    @Override public Set<MahjongOperation> allowedOperations(int seatId, MahjongState state) {
        if (seatId == state.lastDiscardSeat() || state.lastDiscard() == 0) return Set.of();
        return MahjongDiscardResponses.allowed(seatId, state, this, config.allowChi(),
                config.allowPeng(), config.allowExposedGang());
    }
    @Override public boolean canWin(int seatId, List<Integer> concealedTiles, int winningTile, MahjongState state) {
        MahjongSuit forbidden = state.openingSelections().missingSuits().get(seatId);
        if (forbidden != null && concealedTiles.stream().anyMatch(forbidden::contains)) return false;
        if (forbidden != null && concealedTiles.size() % 3 == 1 && forbidden.contains(winningTile)) return false;
        return wins.isWinning(concealedTiles, winningTile);
    }
    @Override public boolean continueAfterWin() { return config.continueAfterWin(); }
    @Override public boolean requireOpeningSelections() { return config.requireOpeningSelections(); }
}
