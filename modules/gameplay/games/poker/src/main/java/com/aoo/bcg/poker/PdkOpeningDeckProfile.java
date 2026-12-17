package com.aoo.bcg.poker;

import java.util.ArrayList;
import java.util.List;

/** Ordered deck projection shared by PDK rules; all differences are profile parameters. */
record PdkOpeningDeckProfile(int lowestRank, List<Integer> highestRankBySuit,
                            int maximumPlayers, int maximumHandSize) {
    PdkOpeningDeckProfile {
        highestRankBySuit = List.copyOf(highestRankBySuit);
        if (lowestRank < 3 || lowestRank > 15 || highestRankBySuit.size() != 4
                || highestRankBySuit.stream().anyMatch(rank -> rank < lowestRank || rank > 15)
                || maximumPlayers < 2 || maximumPlayers > 4 || maximumHandSize < 1) {
            throw new IllegalArgumentException("invalid PDK opening deck profile");
        }
    }

    List<Integer> deck() {
        var cards = new ArrayList<Integer>();
        for (int suit = 1; suit <= highestRankBySuit.size(); suit++) {
            for (int rank = lowestRank; rank <= highestRankBySuit.get(suit - 1); rank++) {
                cards.add(100 * suit + rank);
            }
        }
        return List.copyOf(cards);
    }

    PokerRuleProfile baseProfile(String version, List<Integer> orderedDeck) {
        return new PokerRuleProfile(version, orderedDeck.size(), 2, maximumPlayers,
                PokerRuleProfile.FirstLead.MINIMUM_CARD_HOLDER, null,
                5, 2, false, false, true, true, 1, 16, 2, maximumHandSize, orderedDeck);
    }
}
