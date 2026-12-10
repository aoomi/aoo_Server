package com.aoo.bcg.gamespi;

import java.math.BigDecimal;
import java.util.Map;

/** Separate room input; the XML type 28 selection remains the default rule. */
public final class ChengduMahjongBaseScore {
    public static final long GAME_ID = 1001;
    public static final String GAME_CODE = "chengdu1001";
    public static final String REQUEST_KEY = "baseScoreDisplay";
    public static final String UI_KEY = "baseScoreInput";
    public static final int MAX_ROUNDS = 16;
    public static final int MAX_PLAYERS = 4;
    private static final int SCALE = 100;
    private static final long MAX_SAFE_CLIENT_INTEGER = (1L << 53) - 1;
    // 16 rounds; 4 seats yield at most 12 win and 4 not-ready→ready
    // transfers per round. Even uncapped fan clamps to 30; self-draw may
    // add one base. Up to 27 distinct kongs each have up to 3 payments,
    // allowing the original 2 bases plus up to 4 bases of refunds/transfer.
    private static final long MAX_MATCH_UNITS =
            MAX_ROUNDS * (16 * ((1L << 30) + 1) + 27 * 3 * 6);
    private static final int MAX_MINOR = (int) (MAX_SAFE_CLIENT_INTEGER / MAX_MATCH_UNITS);
    private static final BigDecimal MIN = BigDecimal.valueOf(1, 2);
    private static final BigDecimal MAX = BigDecimal.valueOf(MAX_MINOR, 2);

    private ChengduMahjongBaseScore() {}

    public static Map<String, Object> input(int defaultScore) {
        return Map.of("key", REQUEST_KEY, "min", MIN, "max", MAX, "decimalPlaces", 2,
                "maxCharacters", 6, "defaultValue", defaultScore);
    }

    public static int minorUnits(Object value) {
        try {
            if (!(value instanceof Number)) throw new NumberFormatException();
            BigDecimal score = new BigDecimal(value.toString());
            if (score.compareTo(MIN) < 0 || score.compareTo(MAX) > 0) throw new NumberFormatException();
            return score.multiply(BigDecimal.valueOf(SCALE)).intValueExact();
        } catch (NumberFormatException | ArithmeticException invalid) {
            throw new IllegalArgumentException("房间底分须为 " + MIN + " 到 " + MAX + "，最多两位小数");
        }
    }

    public static String display(int minor) {
        return BigDecimal.valueOf(minor, 2).stripTrailingZeros().toPlainString();
    }
}
