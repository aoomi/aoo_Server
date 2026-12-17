package com.aoo.bcg.lobby;

import com.aoo.bcg.hall.http.HallError;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RoomBaseScoreTest {
    @Test
    void advertisesOneWholePointAndOneDecimalDerivedRange() {
        assertEquals(Map.of("key", "baseScoreDisplay", "min", new BigDecimal("0.1"),
                "max", new BigDecimal("327.6"), "decimalPlaces", 1, "maxCharacters", 5,
                "defaultValue", 1), RoomBaseScore.input());
        assertEquals(100, RoomBaseScore.SCALE);
        assertEquals(100, RoomBaseScore.forDisplayOnlyRequest(Map.of("roundCount", 8)));
        assertEquals(Map.of("baseScoreDisplay", new BigDecimal("1.00"), "baseScore", 100, "scoreScale", 100),
                RoomBaseScore.lockedValues(RoomBaseScore.DEFAULT_MINOR));
    }

    @Test
    void preservesAbsentAndLegacyRawRequestsInsteadOfAssumingHundredths() {
        assertTrue(RoomBaseScore.readDisplayInput(Map.of()).isEmpty());
        var raw = Map.of("baseScore", 1, "roundCount", 8);
        assertTrue(RoomBaseScore.readDisplayInput(raw).isEmpty());
        assertEquals(1, raw.get("baseScore"));
        assertTrue(RoomBaseScore.readDisplayInput(Map.of("xmlGroup_20000003", 1)).isEmpty());
        assertRequestCode("HALL_RULE_UNKNOWN_FIELD", () -> RoomBaseScore.forDisplayOnlyRequest(raw));
    }

    @Test
    void parsesNumericInputAsExactHundredthsWithoutRounding() {
        assertEquals(OptionalInt.of(1), RoomBaseScore.readDisplayInput(Map.of("baseScoreDisplay", 0.01)));
        assertEquals(OptionalInt.of(100), RoomBaseScore.readDisplayInput(Map.of("baseScoreDisplay", 1)));
        assertEquals(115, RoomBaseScore.forDisplayOnlyRequest(Map.of("baseScoreDisplay", 1.15)));
        assertEquals(123, RoomBaseScore.minorUnits(new BigDecimal("1.2300")));
        assertEquals(32767, RoomBaseScore.forDisplayOnlyRequest(Map.of("baseScoreDisplay", 327.67)));
        assertEquals("0.01", RoomBaseScore.display(1));
        assertEquals("1", RoomBaseScore.display(100));
        assertEquals("1.15", RoomBaseScore.display(115));
        assertEquals("327.67", RoomBaseScore.display(32767));
        assertThrows(IllegalArgumentException.class, () -> RoomBaseScore.display(0));
        assertThrows(IllegalArgumentException.class, () -> RoomBaseScore.display(32768));
    }

    @Test
    void rejectsNullNonNumericNonFiniteOutOfRangeAndExtraPrecision() {
        for (Object invalid : List.of("1", true, List.of(1), Map.of("value", 1), 0, -1,
                0.009, 1.001, 327.671, 327.68, Long.MAX_VALUE, Double.NaN, Double.POSITIVE_INFINITY)) {
            assertRequestCode("HALL_RULE_VALUE_INVALID", () -> RoomBaseScore.minorUnits(invalid));
        }
        var explicitlyNull = new java.util.HashMap<String, Object>();
        explicitlyNull.put("baseScoreDisplay", null);
        var failure = assertThrows(HallError.class, () -> RoomBaseScore.forDisplayOnlyRequest(explicitlyNull));
        assertEquals(400, failure.status());
        assertEquals("HALL_RULE_VALUE_INVALID", failure.code());
    }

    @Test
    void rejectsAuthoritativeKeysEvenIfTheClientProvidedTheCorrectScaledValue() {
        assertRequestCode("HALL_RULE_UNKNOWN_FIELD", () -> RoomBaseScore.readDisplayInput(
                Map.of("baseScoreDisplay", 1.25, "baseScore", 125)));
        assertRequestCode("HALL_RULE_UNKNOWN_FIELD", () -> RoomBaseScore.readDisplayInput(
                Map.of("baseScoreDisplay", 1.25, "baseScore", 1)));
        assertRequestCode("HALL_RULE_UNKNOWN_FIELD", () -> RoomBaseScore.readDisplayInput(
                Map.of("baseScoreDisplay", 1.25, "scoreScale", 100)));
        assertRequestCode("HALL_RULE_UNKNOWN_FIELD", () -> RoomBaseScore.forDisplayOnlyRequest(Map.of("scoreScale", 1000)));
    }

    private static void assertRequestCode(String code, org.junit.jupiter.api.function.Executable call) {
        var failure = assertThrows(HallError.class, call);
        assertEquals(400, failure.status());
        assertEquals(code, failure.code());
    }
}
