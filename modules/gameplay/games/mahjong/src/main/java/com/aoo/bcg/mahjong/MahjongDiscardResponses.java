package com.aoo.bcg.mahjong;

import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/** Shared discard window. The rule set retains its eligibility and winning-hand policy. */
final class MahjongDiscardResponses {
    private MahjongDiscardResponses() {}

    static Set<MahjongOperation> allowed(int seat, MahjongState state, MahjongRuleSet<MahjongState> rules,
            boolean chi, boolean peng, boolean exposedGang) {
        List<Integer> hand = state.hands().get(seat);
        if (hand == null) return Set.of();
        int tile = state.lastDiscard();
        int copies = Collections.frequency(hand, tile);
        EnumSet<MahjongOperation> result = EnumSet.noneOf(MahjongOperation.class);
        if (peng && copies >= 2) result.add(MahjongOperation.PENG);
        if (exposedGang && copies >= 3) result.add(MahjongOperation.GANG);
        if (chi && isNextSeat(state, seat) && canChi(hand, tile)) result.add(MahjongOperation.CHI);
        if (rules.canWin(seat, hand, tile, state)) result.add(MahjongOperation.HU);
        if (!result.isEmpty()) result.add(MahjongOperation.PASS);
        return Set.copyOf(result);
    }

    private static boolean isNextSeat(MahjongState state, int seat) {
        List<Integer> seats = state.hands().keySet().stream().sorted().toList(); int from = seats.indexOf(state.lastDiscardSeat());
        return seats.get((from + 1) % seats.size()) == seat;
    }
    private static boolean canChi(List<Integer> hand, int tile) {
        return contains(hand, tile - 2, tile - 1, tile) || contains(hand, tile - 1, tile + 1, tile) || contains(hand, tile + 1, tile + 2, tile);
    }
    private static boolean contains(List<Integer> hand, int first, int second, int offered) {
        return first / 10 == offered / 10 && second / 10 == offered / 10 && hand.contains(first) && hand.contains(second);
    }
}
