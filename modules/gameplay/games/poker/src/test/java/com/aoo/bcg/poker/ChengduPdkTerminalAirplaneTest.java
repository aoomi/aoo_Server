package com.aoo.bcg.poker;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ChengduPdkTerminalAirplaneTest {
    private static final List<Integer> ONE_WING = List.of(108,208,308,109,209,309,110);
    private static final List<Integer> THREE_WINGS = List.of(108,208,308,109,209,309,110,210,111);
    private static final List<Integer> BARE = List.of(108,208,308,109,209,309);
    private static final List<Integer> TARGET = List.of(105,205,305,106,206,306,112,113);
    private static final List<Integer> TARGET_TWO = List.of(105,205,305,106,206,306,111,211,112,212);

    @Test void leadAndResponseAcceptShortWingsOnlyAsTheExactLastHand() {
        var off = rules(false);
        var on = rules(true);
        assertThrows(IllegalArgumentException.class, () -> off.recognize(ONE_WING, context(ONE_WING)));
        assertThrows(IllegalArgumentException.class, () -> off.recognize(THREE_WINGS, context(THREE_WINGS)));
        assertEquals("AIRPLANE_TERMINAL", on.recognize(ONE_WING, context(ONE_WING)).type());
        assertEquals("AIRPLANE_TERMINAL", on.recognize(THREE_WINGS, context(THREE_WINGS)).type());
        var larger = new ArrayList<>(ONE_WING);
        larger.add(413);
        assertThrows(IllegalArgumentException.class, () -> on.recognize(ONE_WING, context(larger)));
        var wrong = new ArrayList<>(ONE_WING);
        wrong.set(6, 411);
        assertThrows(IllegalArgumentException.class, () -> on.recognize(ONE_WING, context(wrong)));

        var previous = on.recognize(TARGET, context(TARGET));
        var previousTwo = on.recognize(TARGET_TWO, context(TARGET_TWO));
        var shortPlay = on.recognize(ONE_WING, context(ONE_WING));
        assertTrue(on.canBeat(shortPlay, previous, context(ONE_WING)));
        assertTrue(on.canBeat(on.recognize(THREE_WINGS, context(THREE_WINGS)), previousTwo, context(THREE_WINGS)));
        assertFalse(on.canBeat(shortPlay, previous, context(larger)));
        assertFalse(on.canBeat(shortPlay, on.recognize(List.of(103,203,303,403), null), context(ONE_WING)));
        assertFalse(on.canBeat(shortPlay, on.recognize(List.of(110,210,310,111,211,311,112,113), null), context(ONE_WING)));
        var threeGroups = List.of(103,203,303,104,204,304,105,205,305,110,111,112);
        assertFalse(on.canBeat(shortPlay, on.recognize(threeGroups, null), context(ONE_WING)));
        assertTrue(on.couldBeatWithCardCount(7, previous, 7, false));
        assertFalse(on.couldBeatWithCardCount(7, previous, 8, false));
        assertFalse(off.couldBeatWithCardCount(7, previous, 7, false));
        assertEquals("AIRPLANE", on.recognize(BARE, context(BARE)).type());
        assertEquals("AIRPLANE", off.recognize(BARE, context(BARE)).type());
        assertFalse(on.canBeat(on.recognize(BARE, context(BARE)), previous, context(BARE)),
                "the separate existing naked-airplane rule is not widened");
    }

    @Test void onlyEnabledRoomsPublishTheCapabilityAndOldRuleSnapshotsStayUnchanged() {
        assertFalse(PdkPublishedRuleOptions.snapshot(rules(false).config()).containsKey("allowTerminalAirplaneFewerWings"));
        assertEquals(true, PdkPublishedRuleOptions.snapshot(rules(true).config()).get("allowTerminalAirplaneFewerWings"));
        assertFalse(rules(true).config().allowTerminalAttachmentShortage());
    }

    private static PaoDeKuaiContext context(List<Integer> hand) {
        return new PaoDeKuaiContext(false, 8, hand);
    }

    private static PaoDeKuaiRuleSet rules(boolean enabled) {
        var opening = (Map<?, ?>) XmlFixture.load("chengdu2001", 700318, 100)
                .immutableRules().asMap().get(PdkFrozenOpening.KEY);
        var types = new LinkedHashMap<Object, Object>((Map<?, ?>) opening.get("valuesByType"));
        types.put("157", Map.of("ruleId", 52003702, "type", 157, "array", List.of(1)));
        types.put("182", Map.of("ruleId", 52003901, "type", 182, "array", List.of(1)));
        if (enabled) types.put("187", Map.of("ruleId", 52005601, "type", 187, "array", List.of(0)));
        var options = PdkXmlOpeningParameters.read(types, (Map<?, ?>) opening.get("definitions"));
        return new PaoDeKuaiRuleSet(PdkPublishedRuleOptions.apply(options, PdkStandardRules.defaults()));
    }
}
