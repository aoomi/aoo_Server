package com.aoo.bcg.gamespi;

import java.math.BigDecimal;

/** Exact decimal input for room policies whose provider already uses hundredths. */
public final class RoomBaseScoreValue {
    public static final int DECIMAL_PLACES = 2;
    public static final int SCALE = 100;
    public static final int MIN_MINOR = 1;
    public static final int MAX_MINOR = 32767;
    public static final int DEFAULT_DISPLAY = 1;
    public static final int DEFAULT_MINOR = DEFAULT_DISPLAY * SCALE;
    public static final BigDecimal MIN = BigDecimal.valueOf(MIN_MINOR, DECIMAL_PLACES);
    public static final BigDecimal MAX = BigDecimal.valueOf(MAX_MINOR, DECIMAL_PLACES);

    private RoomBaseScoreValue() {}

    public static int minorUnits(Object value) {
        if (value instanceof Number number) {
            try {
                BigDecimal decimal = number instanceof BigDecimal precise
                        ? precise : new BigDecimal(number.toString());
                if (decimal.compareTo(MIN) >= 0 && decimal.compareTo(MAX) <= 0) {
                    return decimal.movePointRight(DECIMAL_PLACES).intValueExact();
                }
            } catch (NumberFormatException | ArithmeticException invalid) {
                // Non-finite input or non-zero precision beyond the two allowed digits.
            }
        }
        throw new IllegalArgumentException("房间底分须为 " + MIN + " 到 " + MAX + "，最多两位小数");
    }

    /** An authoritative hundredths value, never a historical raw SQL score. */
    public static BigDecimal decimal(int minor) {
        if (minor < MIN_MINOR || minor > MAX_MINOR) {
            throw new IllegalArgumentException("base score is out of the display contract range");
        }
        return BigDecimal.valueOf(minor, DECIMAL_PLACES);
    }
}
