package com.aoo.bcg.poker;

import com.aoo.bcg.gamespi.GameCommandRequest;
import java.util.*;

/** One hosted turn. Only the current hand, public target and frozen rules enter the decision. */
final class PdkHostedDecision {
    private final List<Integer> hand;
    private final PaoDeKuaiRuleSet rules;
    private final CardCombination previous;
    private final PaoDeKuaiContext turn;
    private final PdkVariantPolicy policy;
    private final GameCommandRequest probe;
    private final int[] ranks = new int[18];
    private final int required;
    private final boolean protect;
    private int best, bestSingles, bestBody, bestWings;
    private boolean bestBomb;
    // A four-of-a-kind can also be generated as a triple with its fourth
    // card attached. Larger planes can likewise have several possible bodies.
    private Set<Integer> seenGroups;

    PdkHostedDecision(PdkVariantPolicy policy, CardCombination previous,
                      PaoDeKuaiContext turn, GameCommandRequest probe) {
        this.policy = policy;
        this.rules = policy.family().rules();
        this.previous = previous;
        this.turn = turn;
        this.probe = probe;
        hand = new ArrayList<>(turn.handBeforePlay());
        hand.sort(Comparator.comparingInt(PokerCardCodec::rank).thenComparingInt(c -> -PokerCardCodec.suit(c)).thenComparingInt(Integer::intValue));
        for (int i = 0; i < hand.size(); i++) ranks[PokerCardCodec.rank(hand.get(i))] |= 1 << i;
        Integer first = turn.authoritativeRequiredFirstCard();
        required = turn.firstPlay() && first != null ? 1 << hand.indexOf(first) : 0;
        protect = rules.config().advancedRules().bombScore().mode() != PdkAdvancedRules.BombMode.DISABLED;
    }

    List<Integer> choose() {
        if (hand.isEmpty()) return null;
        // Whole-hand exceptions (including short wings) are authoritative.
        if (legal(hand) != null) return List.copyOf(hand);
        for (int copies = 1; copies <= 4; copies++) {
            for (int low = 3; low < ranks.length; low++) {
                int body = 0;
                for (int high = low; high < ranks.length; high++) {
                    int group = take(ranks[high], copies);
                    if (group == 0) break;
                    body |= group;
                    int span = high - low + 1;
                    if (span == 1 || span >= minimumRun(copies)) consider(body, copies >= 3);
                    if (copies == 3 && (span == 1 || span >= policy.family().profile().minimumPlaneLength())) {
                        wings(body, span);
                        wings(body, 2 * span);
                    } else if (copies == 4 && span == 1) {
                        for (int n = 1; n <= 4; n++) wings(body, n);
                    }
                    if (copies == 4 && !rules.config().allowConsecutiveBomb()) break;
                }
            }
        }
        return best == 0 ? null : cards(best);
    }

    private int minimumRun(int copies) {
        return switch (copies) {
            case 1 -> rules.config().minimumStraightLength();
            case 2 -> rules.config().minimumPairRunLength();
            case 3 -> policy.family().profile().minimumPlaneLength();
            default -> 2;
        };
    }

    private int take(int available, int count) {
        if (Integer.bitCount(available) < count) return 0;
        int mask = available & required;
        while (Integer.bitCount(mask) < count) mask |= Integer.lowestOneBit(available & ~mask);
        return mask;
    }

    private boolean eligible(int size) {
        if (size >= hand.size()) return false;
        if (previous == null) return size >= Integer.bitCount(best);
        return rules.couldBeatWithCardCount(size, previous, hand.size(), true);
    }

    private void wings(int body, int count) {
        if (eligible(Integer.bitCount(body) + count)) attach(body, count, 3);
    }

    // Enumerate rank multiplicities once. Same-rank cards follow a stable physical order.
    private void attach(int mask, int left, int from) {
        if (left == 0) { consider(mask, true); return; }
        for (int r = from; r < ranks.length; r++) {
            int available = ranks[r] & ~mask;
            for (int n = 1; n <= Math.min(left, Integer.bitCount(available)); n++)
                attach(mask | take(available, n), left - n, r + 1);
        }
    }

    private List<Integer> cards(int mask) {
        var out = new ArrayList<Integer>(Integer.bitCount(mask));
        for (; mask != 0; mask &= mask - 1) out.add(hand.get(Integer.numberOfTrailingZeros(mask)));
        return out;
    }

    private CardCombination legal(List<Integer> selected) {
        return PokerAuthoritativeSession.legalPlay(policy, previous, turn, probe, selected);
    }

    private void consider(int mask, boolean grouped) {
        int count = Integer.bitCount(mask);
        if ((mask & required) != required || !eligible(count)) return;
        if (grouped && count >= 4) {
            if (seenGroups == null) seenGroups = new HashSet<>();
            if (!seenGroups.add(mask)) return;
        }
        int singles = 0;
        for (int r = 3; r < ranks.length; r++) {
            int remaining = Integer.bitCount(ranks[r] & ~mask);
            if (remaining == 1) singles++;
            if (!protect || remaining == 0 || (mask & ranks[r]) == 0) continue;
            int n = Integer.bitCount(ranks[r]);
            if (n == 4 || n == 3 && rules.config().specialTripleBombRanks().contains(r)) return;
        }
        var move = legal(cards(mask));
        if (move == null) return;
        boolean bomb = rules.isBomb(move);
        int body = move.primaryRank(), attachments = 0;
        switch (move.type()) {
            case "TRIPLE_WITH_TWO" -> attachments = mask & ~take(mask & ranks[body], 3);
            case "STRAIGHT" -> body -= count - 1;
            case "CONSECUTIVE_PAIRS" -> body -= count / 2 - 1;
            case "CONSECUTIVE_BOMB" -> body -= count / 4 - 1;
            case "AIRPLANE" -> body -= count / 3 - 1;
            case "AIRPLANE_WITH_SINGLES", "AIRPLANE_WITH_PAIRS", "AIRPLANE_WITH_TWO" -> {
                body -= count / (move.type().equals("AIRPLANE_WITH_SINGLES") ? 4 : 5) - 1;
                attachments = mask;
                for (int r = body; r <= move.primaryRank(); r++) attachments &= ~ranks[r];
            }
            default -> attachments = mask & ~ranks[body];
        }
        if (best != 0) {
            int order = previous == null ? Integer.compare(Integer.bitCount(best), count)
                    : Boolean.compare(bomb, bestBomb);
            if (order == 0) order = Integer.compare(singles, bestSingles);
            if (order == 0) order = Integer.compare(body, bestBody);
            if (order == 0) order = compare(attachments, bestWings, false);
            if (order == 0) order = compare(mask, best, true);
            if (order >= 0) return;
        }
        best = mask;
        bestSingles = singles;
        bestBody = body;
        bestWings = attachments;
        bestBomb = bomb;
    }

    private int compare(int a, int b, boolean physical) {
        while (a != 0 && b != 0) {
            int i = Integer.numberOfTrailingZeros(a), j = Integer.numberOfTrailingZeros(b);
            int order = physical ? Integer.compare(i, j)
                    : Integer.compare(PokerCardCodec.rank(hand.get(i)), PokerCardCodec.rank(hand.get(j)));
            if (order != 0) return order;
            a &= a - 1;
            b &= b - 1;
        }
        return Integer.compare(a, b);
    }
}
