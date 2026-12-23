package com.aoo.bcg.poker;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class PdkRegionCatalogueTest {
    @Test void everyPublishedRegionHasOneProfileAndXmlRequiresTheHallLock() {
        assertEquals(28, PdkBusinessCodes.ALL.size());
        for (String code : PdkBusinessCodes.ALL) {
            var region = PdkRegionRules.require(code);
            assertEquals(code, region.gameCode());
            assertEquals(PdkBusinessCodes.XML_OPENINGS.contains(code), region.xml());
            if (region.xml()) {
                assertThrows(IllegalArgumentException.class,
                        () -> region.authoritativeRules(Map.of(), region.defaultPlayers()));
            } else {
                var fields = region.authoritativeRules(Map.of(), region.defaultPlayers());
                assertEquals(region.defaultCardsPerPlayer(), fields.get("cardsPerPlayer"), code);
                assertEquals(region.defaultDeckMode(), fields.get("deckMode"), code);
                assertTrue(((List<?>)fields.get("deckCards")).size()
                        >= region.defaultPlayers() * region.defaultCardsPerPlayer(), code);
            }
        }
    }

    @Test void selectionEffectsDoNotLeakAcrossRooms() {
        var region = PdkRegionRules.require(PdkBusinessCodes.ANYUE);
        var enabled = region.authoritativeRules(Map.of("playRule",
                List.of("four_threes_direct_win","four_with_two")), 2);
        assertEquals(List.of(List.of(105,205,305,405)), enabled.get("directWinPatterns"));
        assertEquals("SINGLES", enabled.get("fourAttachmentMode"));
        var disabled = region.authoritativeRules(Map.of(), 2);
        assertEquals(List.of(), disabled.get("directWinPatterns"));
        assertEquals("DISABLED", disabled.get("fourAttachmentMode"));
        assertEquals(105, disabled.get("requiredFirstCard"));
    }

    @Test void dealerAndBombSelectionsDoNotCoerceUnsupportedStringNumbers() {
        var region = PdkRegionRules.require(PdkBusinessCodes.MIANNING);
        var rules = region.authoritativeRules(Map.of("bombScore", 1, "robDealerRule",
                "first_round_no_compete"), 2);
        assertEquals(1, rules.get("bombScoreCap"));
        for (int cap : List.of(2, 3)) {
            assertEquals(cap, region.authoritativeRules(Map.of("bombScore", cap), 2).get("bombScoreCap"));
        }
        for (Number bad : List.of(0, 1.5, 4)) {
            assertThrows(IllegalArgumentException.class, () -> region.authoritativeRules(Map.of("bombScore", bad), 2));
        }
        assertEquals(true, rules.get("skipCompeteDealerFirstRound"));
        assertThrows(IllegalArgumentException.class,
                () -> region.authoritativeRules(Map.of("bombScore","1"), 2));
    }
}
