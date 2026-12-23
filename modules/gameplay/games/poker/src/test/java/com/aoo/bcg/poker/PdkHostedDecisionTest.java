package com.aoo.bcg.poker;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class PdkHostedDecisionTest {
    private final PaoDeKuaiFamily family = new PaoDeKuaiFamily(PaoDeKuaiConfig.defaults());
    private final PaoDeKuaiRuleSet rules = family.rules();
    private boolean legal(List<Integer> cards, PaoDeKuaiContext c, CardCombination target) {
        try {
            rules.validatePlay(cards, c);
            CardCombination move = rules.recognize(cards, c);
            PdkVariantPolicy.standard(family).validatePattern(null, move, c);
            return rules.canBeat(move, target, c);
        } catch (IllegalArgumentException | IllegalStateException e) { return false; }
    }

    private List<Integer> choose(List<Integer> hand, CardCombination target, Integer required, int next) {
        var c = new PaoDeKuaiContext(required != null, next, hand, required, true, target != null);
        var result = new PdkHostedDecision(PdkVariantPolicy.standard(family), target, c, null).choose();
        if (result != null) {
            assertTrue(legal(result, c, target));
            var left = new ArrayList<>(hand);
            for (Integer card : result) assertTrue(left.remove(card));
        } else {
            for (int m = 1; m < (1 << hand.size()); m++) {
                var cards = new ArrayList<Integer>();
                for (int i = 0; i < hand.size(); i++) if ((m & 1<<i) != 0) cards.add(hand.get(i));
                assertFalse(legal(cards, c, target), cards.toString());
            }
        }
        return result;
    }

    @Test void noFalsePassAgainstSubsetOracle() {
        var random = new Random(20261221);
        var deck = new ArrayList<>(family.profile().deck());
        var shapes = List.of(List.of(108), List.of(106,206), List.of(104,204,304,105,205),
                List.of(103,104,105,106,107), List.of(106,206,306,406));
        for (int n = 0; n < 500; n++) {
            Collections.shuffle(deck, random);
            var target = rules.recognize(shapes.get(n % shapes.size()), null);
            choose(List.copyOf(deck.subList(0, 2 + random.nextInt(8))), target, null, 1 + n % 8);
        }
    }

    @Test void preservesStraightAndForcedPhysicalCard() {
        var hand = List.of(104,105,106,107,108,109,110,113,114,214);
        assertEquals(hand.subList(0,7), choose(hand.reversed(), null, null, 7));
        assertEquals(hand.subList(0,7), choose(hand, null, null, 7));
        assertTrue(choose(hand, null, 214, 5).contains(214));
        assertEquals(List.of(214), choose(hand, rules.recognize(List.of(109), null), null, 1));
    }

    @Test void tripleWithTwoLooseCards() {
        var hand = List.of(115,314,214,312,212,211,409,209,109,208,108,405,305,304,403,203);
        assertEquals(List.of(304,409,209,109,211), choose(hand, null, null, 7));
    }

    @Test void ordinaryResponseBeforeBombAndStableCardOrder() {
        var hand = List.of(108,208,308,408,110,210,105,104);
        assertEquals(List.of(210), choose(hand, rules.recognize(List.of(107), null), null, 4));
        assertEquals(List.of(408,308,208,108), choose(hand, rules.recognize(List.of(111), null), null, 4));
    }

    @Test void looseCardsBeforeBreakingPairAndSmallerRankOnTie() {
        var hand = List.of(107,207,110,113,104);
        assertEquals(List.of(110), choose(hand, rules.recognize(List.of(106), null), null, 4));
    }

    @Test void fourthSameRankCardIsARealWingInTripleWithTwo() {
        var config = PdkPublishedRuleOptions.apply(Map.of("fourAttachmentMode", "DISABLED",
                "allowFourBombWithOne", false, "bombScoreMode", "DISABLED"), PaoDeKuaiConfig.defaults());
        var variant = new PaoDeKuaiFamily(config);
        var seen = new HashSet<Set<Integer>>();
        var policy = new PdkVariantPolicy(variant.profile().version(), variant,
                (request, move, context) -> assertTrue(seen.add(Set.copyOf(move.cards())),
                        () -> "duplicate validation " + move.cards()),
                PdkScoringPolicy.standard());
        var hand = List.of(109,209,309,409,104,204);
        var turn = new PaoDeKuaiContext(false, 5, hand, null, true, false);
        // Both 999+94 and 9999+4 describe exactly the same physical selection.
        // Wings 4,4 still take precedence over 4,9.
        assertEquals(List.of(204,104,409,309,209), new PdkHostedDecision(policy, null, turn, null).choose());
        assertTrue(seen.contains(Set.of(204,409,309,209,109)));
    }
}
