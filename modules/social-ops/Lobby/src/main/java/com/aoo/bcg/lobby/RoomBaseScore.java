package com.aoo.bcg.lobby;

import com.aoo.bcg.hall.http.HallError;
import com.aoo.bcg.gamespi.RoomBaseScoreValue;
import com.aoo.bcg.gamespi.RoomBaseScoreEntryValue;
import java.util.Map;
import java.util.OptionalInt;

/** Common display-score input for explicitly enabled room creation and template editing. */
public final class RoomBaseScore {
    public static final String REQUEST_KEY = "baseScoreDisplay";
    public static final String UI_KEY = "baseScoreInput";
    public static final String RUNTIME_VALUE_KEY = "baseScore";
    public static final String RUNTIME_SCALE_KEY = "scoreScale";
    public static final int DECIMAL_PLACES = RoomBaseScoreEntryValue.DECIMAL_PLACES;
    public static final int SCALE = RoomBaseScoreValue.SCALE;
    public static final int MIN_MINOR = RoomBaseScoreValue.MIN_MINOR;
    public static final int MAX_MINOR = RoomBaseScoreValue.MAX_MINOR;
    public static final int DEFAULT_DISPLAY = RoomBaseScoreValue.DEFAULT_DISPLAY;
    public static final int DEFAULT_MINOR = RoomBaseScoreValue.DEFAULT_MINOR;

    private RoomBaseScore() {}

    /** UI metadata; only REQUEST_KEY belongs in the request. */
    public static Map<String, Object> input() {
        return Map.of("key", REQUEST_KEY, "min", RoomBaseScoreEntryValue.MIN, "max", RoomBaseScoreEntryValue.MAX,
                "decimalPlaces", DECIMAL_PLACES, "maxCharacters", RoomBaseScoreEntryValue.MAX.toPlainString().length(),
                "defaultValue", DEFAULT_DISPLAY);
    }

    /**
     * Detects a new display input on a surface that also accepts legacy requests.
     * Empty means the caller must keep its existing contract: raw SQL baseScore is
     * documented in whole units, while XML type 28 already has its own defaults and
     * scaling. In particular, raw legacy baseScore=1 is not inferred to be 100.
     * This is not a legacy validator or a reader for persisted room snapshots.
     */
    public static OptionalInt readDisplayInput(Map<?, ?> submitted) {
        rejectClientRuntimeScale(submitted);
        if (!submitted.containsKey(REQUEST_KEY)) return OptionalInt.empty();
        if (submitted.containsKey(RUNTIME_VALUE_KEY)) throw clientRuntimeField(RUNTIME_VALUE_KEY);
        return OptionalInt.of(minorUnits(submitted.get(REQUEST_KEY)));
    }

    /**
     * Only for ingress already known to use the display contract. A missing display
     * field here defaults to 1; rejecting raw baseScore prevents accidental migration.
     */
    public static int forDisplayOnlyRequest(Map<?, ?> submitted) {
        if (submitted.containsKey(RUNTIME_VALUE_KEY)) throw clientRuntimeField(RUNTIME_VALUE_KEY);
        return readDisplayInput(submitted).orElse(DEFAULT_MINOR);
    }

    public static int minorUnits(Object value) {
        try {
            return RoomBaseScoreValue.minorUnits(value);
        } catch (IllegalArgumentException invalid) {
            throw HallError.bad("HALL_RULE_VALUE_INVALID", invalid.getMessage());
        }
    }

    /** A single durable/echoed value contract after authoritative validation. */
    static Map<String,Object> lockedValues(int minor) {
        return Map.of(REQUEST_KEY, RoomBaseScoreValue.decimal(minor),
                RUNTIME_VALUE_KEY, minor, RUNTIME_SCALE_KEY, SCALE);
    }

    /** Formats trusted hundredths only; never call this with legacy whole-unit values. */
    public static String display(int minor) {
        return RoomBaseScoreValue.decimal(minor).stripTrailingZeros().toPlainString();
    }

    private static void rejectClientRuntimeScale(Map<?, ?> submitted) {
        if (submitted.containsKey(RUNTIME_SCALE_KEY)) throw clientRuntimeField(RUNTIME_SCALE_KEY);
    }

    private static HallError clientRuntimeField(String key) {
        return HallError.bad("HALL_RULE_UNKNOWN_FIELD", key + " is a server-derived value for display-score requests");
    }
}
