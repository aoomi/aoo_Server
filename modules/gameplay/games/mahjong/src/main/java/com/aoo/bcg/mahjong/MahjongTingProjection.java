package com.aoo.bcg.mahjong;

import java.util.HashMap;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;

/** Private wait preview, never a game action or a read of the hidden wall/opponent hand. */
final class MahjongTingProjection {
    record Wait(int tile, int unseen) {
        Map<String, Object> view() { return Map.of("tile", tile, "unseen", unseen); }
    }

    static Map<String, Object> forSeat(int own, MahjongState state, ConfiguredMahjongRuleSet rules,
                                     MahjongTileSet inventory, Map<Integer, List<Integer>> rivers) {
        if (state.finished() || state.winners().contains(own)) return Map.of();
        List<Integer> hand = state.hands().get(own);
        if (hand == null || hand.isEmpty() || hand.stream().anyMatch(tile -> !inventory.contains(tile))) return Map.of();
        var missing = rules.discardConstraint(own, state);
        if (missing != null && missing.hasTiles()) return Map.of();

        Map<Integer, Integer> seen = new HashMap<>();
        hand.forEach(tile -> count(seen, tile));
        // Claimed tiles are removed from reference rivers at acceptance; the
        // current-discard pointer is not a second tile and is never counted.
        rivers.values().forEach(played -> played.forEach(tile -> count(seen, tile)));
        state.melds().forEach((seat, groups) -> groups.forEach(meld -> {
            boolean hidden = seat != own && meld.operation() == MahjongOperation.GANG && meld.sourceSeat() == seat;
            if (!hidden) meld.tiles().forEach(tile -> count(seen, tile));
        }));
        // A prior winner's concealed hand is still private in this round.
        // Including it here would reveal its contents through unseen counts.
        if (seen.entrySet().stream().anyMatch(entry -> entry.getValue() > inventory.copiesByTile().getOrDefault(entry.getKey(), 0)))
            return Map.of();

        if (hand.size() % 3 == 1) {
            List<Map<String, Object>> waiting = waits(own, hand, state, rules, inventory, seen);
            return waiting.isEmpty() ? Map.of() : Map.of("seatId", own, "waiting", waiting);
        }
        if (state.currentSeat() != own || !state.currentSeatHasDrawn() || !state.window().isEmpty()
                || hand.size() % 3 != 2) return Map.of();

        Map<Integer, List<Map<String, Object>>> afterDiscard = new LinkedHashMap<>();
        for (int discard : hand.stream().distinct().sorted().toList()) {
            var after = state.mutableHand(own);
            after.remove(Integer.valueOf(discard));
            // One tile moves from the player's hand to public river. It was
            // already seen before the hypothetical discard, so counts stay the same.
            var waiting = waits(own, after, state, rules, inventory, seen);
            if (!waiting.isEmpty()) afterDiscard.put(discard, waiting);
        }
        return afterDiscard.isEmpty() ? Map.of() : Map.of("seatId", own, "afterDiscard", Map.copyOf(afterDiscard));
    }

    private static List<Map<String, Object>> waits(int seat, List<Integer> hand, MahjongState state,
                                                   ConfiguredMahjongRuleSet rules, MahjongTileSet inventory,
                                                   Map<Integer, Integer> seen) {
        return inventory.copiesByTile().entrySet().stream()
                .filter(entry -> java.util.Collections.frequency(hand, entry.getKey()) < entry.getValue())
                .filter(entry -> rules.canWin(seat, hand, entry.getKey(), state))
                .map(entry -> new Wait(entry.getKey(), entry.getValue() - seen.getOrDefault(entry.getKey(), 0)).view())
                .toList();
    }

    private static void count(Map<Integer, Integer> seen, int tile) { seen.merge(tile, 1, Integer::sum); }
}
