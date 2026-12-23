package com.aoo.bcg.poker;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ChengduPdkFourWithThreeRulesTest {
    @Test void onlyTheOptedInRoomRecognizesFourWithThreeAsANormalPlay() {
        var opening = (Map<?, ?>) XmlFixture.load("chengdu2001", 700314, 100)
                .immutableRules().asMap().get(PdkFrozenOpening.KEY);
        var types = new LinkedHashMap<Object, Object>((Map<?, ?>) opening.get("valuesByType"));
        var defs = (Map<?, ?>) opening.get("definitions");
        var low = List.of(104, 204, 304, 404, 109, 110, 111);
        var high = List.of(105, 205, 305, 405, 106, 206, 107);
        var hand = new PaoDeKuaiContext(false, 2, high);
        var old = new PaoDeKuaiRuleSet(PdkPublishedRuleOptions.apply(
                PdkXmlOpeningParameters.read(types, defs), PdkStandardRules.defaults()));
        assertThrows(IllegalArgumentException.class, () -> old.recognize(high, hand));
        types.put("185", Map.of("ruleId", 52004901, "type", 185, "array", List.of(0)));
        var next = new PaoDeKuaiRuleSet(PdkPublishedRuleOptions.apply(
                PdkXmlOpeningParameters.read(types, defs), PdkStandardRules.defaults()));
        var lowPlay = next.recognize(low, new PaoDeKuaiContext(false, 2, low));
        var highPlay = next.recognize(high, hand);
        assertEquals("FOUR_WITH_THREE", lowPlay.type());
        assertEquals("FOUR_WITH_THREE", highPlay.type());
        assertTrue(next.canBeat(highPlay, lowPlay, hand));
        var bombCards = List.of(103, 203, 303, 403);
        var bomb = next.recognize(bombCards, new PaoDeKuaiContext(false, 2, bombCards));
        assertTrue(next.canBeat(bomb, highPlay, hand));
        assertFalse(next.canBeat(highPlay, bomb, hand));
    }
}
