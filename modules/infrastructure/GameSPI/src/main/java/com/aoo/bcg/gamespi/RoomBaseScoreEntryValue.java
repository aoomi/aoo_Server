package com.aoo.bcg.gamespi;

import java.math.BigDecimal;

/** Creation/editor policy only. Locked games, saved templates and replay still use exact hundredths. */
public final class RoomBaseScoreEntryValue {
    public static final int DECIMAL_PLACES = 1;
    public static final int STEP_MINOR = RoomBaseScoreValue.SCALE / 10;
    public static final int MIN_MINOR = ((RoomBaseScoreValue.MIN_MINOR + STEP_MINOR - 1) / STEP_MINOR) * STEP_MINOR;
    public static final int MAX_MINOR = (RoomBaseScoreValue.MAX_MINOR / STEP_MINOR) * STEP_MINOR;
    public static final BigDecimal MIN = RoomBaseScoreValue.decimal(MIN_MINOR).stripTrailingZeros();
    public static final BigDecimal MAX = RoomBaseScoreValue.decimal(MAX_MINOR).stripTrailingZeros();

    private RoomBaseScoreEntryValue() {}

    public static int minorUnits(Object value) {
        int minor;
        try { minor = RoomBaseScoreValue.minorUnits(value); }
        catch (IllegalArgumentException invalid) { throw new IllegalArgumentException(message(), invalid); }
        if (minor % STEP_MINOR != 0) throw new IllegalArgumentException(message());
        return minor;
    }

    public static String message() {
        return "房间底分须为 " + MIN.toPlainString() + " 到 " + MAX.toPlainString() + "，最多一位小数";
    }
}
