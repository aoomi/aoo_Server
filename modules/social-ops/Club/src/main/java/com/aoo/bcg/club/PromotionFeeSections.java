package com.aoo.bcg.club;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Room-net registration-fee bands; independent of the mode that charged the players. */
final class PromotionFeeSections {
    private static final BigDecimal ZERO = new BigDecimal("0.00");
    private static final int[] EDGES = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 20, 50, 100, 500, 1000};
    private static final List<Band> BANDS = bandsFromEdges();

    private PromotionFeeSections() {}

    record Band(int id, int begin, int end) {
        boolean openEnded() { return end == -1; }
        BigDecimal allocationCeiling() {
            return BigDecimal.valueOf(openEnded() ? begin : end);
        }
        boolean matches(BigDecimal net) {
            return net.compareTo(BigDecimal.valueOf(begin)) > 0
                    && (openEnded() || net.compareTo(BigDecimal.valueOf(end)) <= 0);
        }
    }

    record RoomPool(BigDecimal gross, BigDecimal reserve, BigDecimal net) {}

    static List<Band> bands() {
        return BANDS;
    }

    private static List<Band> bandsFromEdges() {
        List<Band> bands = new ArrayList<>(EDGES.length);
        for (int i = 0; i < EDGES.length; i++) {
            bands.add(new Band(i + 1, EDGES[i], i + 1 == EDGES.length ? -1 : EDGES[i + 1]));
        }
        return List.copyOf(bands);
    }

    /** Use the sum of the actual player charges as gross, not the configured nominal charge. */
    static RoomPool roomPool(BigDecimal gross, BigDecimal requestedReserve) {
        BigDecimal collected = points(gross);
        BigDecimal reserve = points(requestedReserve).min(collected);
        return new RoomPool(collected, reserve, collected.subtract(reserve));
    }

    static Optional<Band> select(BigDecimal net) {
        Objects.requireNonNull(net, "net fee");
        return BANDS.stream().filter(band -> band.matches(net)).findFirst();
    }

    /** Selector parity with the reference, but the whole room can never allocate more than its net. */
    static BigDecimal perSeatBudget(Band band, BigDecimal net, int playerCount) {
        if (!band.matches(net)) throw new IllegalArgumentException("net fee is outside the selected band");
        return perSeat(band.allocationCeiling().min(net), playerCount);
    }

    static BigDecimal take(BigDecimal configuredRoomValue, int playerCount, BigDecimal remainingSeatBudget) {
        return perSeat(points(configuredRoomValue), playerCount).min(points(remainingSeatBudget));
    }

    static BigDecimal allowedAtDepth(Band band, Iterable<BigDecimal> ancestorValues) {
        BigDecimal allowed = band.allocationCeiling().setScale(2);
        for (BigDecimal ancestorValue : ancestorValues) allowed = allowed.subtract(points(ancestorValue));
        return allowed.max(ZERO);
    }

    private static BigDecimal perSeat(BigDecimal value, int playerCount) {
        if (playerCount <= 0) throw new IllegalArgumentException("positive participant count required");
        return value.divide(BigDecimal.valueOf(playerCount), 2, RoundingMode.DOWN);
    }

    private static BigDecimal points(BigDecimal value) {
        return Objects.requireNonNull(value, "points").max(ZERO).setScale(2, RoundingMode.DOWN);
    }
}
