package com.aoo.bcg.poker;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Shared baseline for providers using the standard or shortened deck. */
final class PdkStandardRules {
    private static final PdkOpeningDeckProfile STANDARD_DECK_PROFILE =
            new PdkOpeningDeckProfile(3, List.of(15, 14, 14, 13), 3, 16);
    private static final List<Integer> STANDARD_DECK = STANDARD_DECK_PROFILE.deck();
    private static final PdkOpeningDeckProfile CUT_DECK_PROFILE =
            new PdkOpeningDeckProfile(5, List.of(15, 14, 14, 13), 2, 16);
    private static final List<Integer> CUT_DECK = CUT_DECK_PROFILE.deck();

    private PdkStandardRules() { }

    static List<Integer> standardDeck() { return STANDARD_DECK; }
    static List<Integer> cutDeck() { return CUT_DECK; }

    static PaoDeKuaiConfig defaults() {
        PdkAdvancedRules advanced = new PdkAdvancedRules(
                1, 0, null, false,
                new PdkAdvancedRules.ScoreRule(PdkAdvancedRules.ScoreMode.HAND_TABLE,
                        2, Integer.MAX_VALUE, true),
                new PdkAdvancedRules.ScoreRule(PdkAdvancedRules.ScoreMode.HAND_TABLE,
                        2, 999, false),
                handScoreTable(),
                new PdkAdvancedRules.BombScore(PdkAdvancedRules.BombMode.FIXED_POINTS,
                        0, 5),
                new PdkAdvancedRules.DealerRule(false, false, false, false, false),
                Set.of(), Set.of(), 0, 3, 0,
                List.of(Set.of(103, 203, 303, 403)),
                10, 5,
                new PdkAdvancedRules.RoomGovernance(PdkAdvancedRules.PayerMode.OWNER,
                        60, false, 1800, false, 0, true, false,
                        PdkAdvancedRules.SettlementPresentation.POPUP,
                        PdkAdvancedRules.EntryMode.PARTICIPANT, List.of(), true, true));
        return new PaoDeKuaiConfig(5, true, true, false, null, true,
                null, false, false, 1, 2, 1, false, 2,
                PaoDeKuaiConfig.AttachmentMode.EITHER,
                PaoDeKuaiConfig.AttachmentMode.EITHER,
                PaoDeKuaiConfig.AttachmentMode.EITHER,
                PaoDeKuaiConfig.PlayTiming.ANYTIME,
                PaoDeKuaiConfig.PlayTiming.ANYTIME,
                true, false, false, true, true, 16, false, Set.of(),
                PaoDeKuaiConfig.PlayedCardVisibility.LAST_ONLY, advanced);
    }

    static PokerRuleProfile profile(String playVersion, boolean cut) {
        List<Integer> deck = cut ? CUT_DECK : STANDARD_DECK;
        return (cut ? CUT_DECK_PROFILE : STANDARD_DECK_PROFILE).baseProfile(playVersion, deck);
    }

    private static List<PdkAdvancedRules.HandScoreBand> handScoreTable() {
        ArrayList<PdkAdvancedRules.HandScoreBand> bands = new ArrayList<>();
        bands.add(new PdkAdvancedRules.HandScoreBand(1, 0));
        for (int cards = 2; cards <= 17; cards++)
            bands.add(new PdkAdvancedRules.HandScoreBand(cards, cards));
        return List.copyOf(bands);
    }
}
