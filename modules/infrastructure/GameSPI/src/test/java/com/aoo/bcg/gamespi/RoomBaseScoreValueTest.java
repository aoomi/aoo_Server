package com.aoo.bcg.gamespi;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RoomBaseScoreValueTest {
    @Test void exactHundredthsRoundTripThroughTheInclusiveRange() {
        for (int minor : new int[]{1, 100, 250, 32767}) {
            assertEquals(minor, RoomBaseScoreValue.minorUnits(RoomBaseScoreValue.decimal(minor)));
        }
        assertEquals(new BigDecimal("2.50"), RoomBaseScoreValue.decimal(250));
    }

    @Test void neverRoundsClampsOrCoercesNonNumericInput() {
        for (Object value : new Object[]{0, 327.68, Double.NaN, "2.50", null,
                    new BigDecimal("1.00000000000000001"), new BigDecimal("0.009")}) {
            assertThrows(IllegalArgumentException.class, () -> RoomBaseScoreValue.minorUnits(value));
        }
        assertThrows(IllegalArgumentException.class, () -> RoomBaseScoreValue.decimal(32768));
    }

    @Test void newInputIsOneDecimalButExactTrailingZerosAndHistoricalUnitsAreUnchanged() {
        for (String raw : java.util.List.of("1", "1.0", "1.00", "1.0000")) {
            assertEquals(100, RoomBaseScoreEntryValue.minorUnits(new BigDecimal(raw)));
        }
        assertEquals(10, RoomBaseScoreEntryValue.minorUnits(new BigDecimal("0.100000")));
        assertEquals(32760, RoomBaseScoreEntryValue.minorUnits(new BigDecimal("327.600")));
        assertEquals(120, RoomBaseScoreEntryValue.minorUnits(new BigDecimal("1.200")));
        for(String raw:java.util.List.of("0.01","0.09","1.23","1.200000000000001","327.61","327.67","327.7")){
            var denied=assertThrows(IllegalArgumentException.class,
                    ()->RoomBaseScoreEntryValue.minorUnits(new BigDecimal(raw)));
            org.junit.jupiter.api.Assertions.assertTrue(denied.getMessage().contains("最多一位小数"));
        }
        assertEquals(123, RoomBaseScoreValue.minorUnits(new BigDecimal("1.230")));
        assertEquals(new BigDecimal("327.67"), RoomBaseScoreValue.decimal(32767));
    }
}
