package com.aoo.bcg.gamespi;

import java.time.Duration;
import java.util.Objects;

/** Room-locked small settlement presentation. A floating result occupies 200 + 1000 ms. */
public enum RoundSettlementPresentation {
    FLOATING(Duration.ofMillis(1200)),
    POPUP(Duration.ofSeconds(15));

    private final Duration displayDuration;

    RoundSettlementPresentation(Duration displayDuration) {
        this.displayDuration = displayDuration;
    }

    public Duration displayDuration() { return displayDuration; }

    public static RoundSettlementPresentation fromLockedMode(Object mode, RoundSettlementPresentation fallback) {
        if (mode == null) return Objects.requireNonNull(fallback);
        if (mode instanceof String value) return valueOf(value);
        throw new IllegalArgumentException("INVALID_ROOM_SETTLEMENT_PRESENTATION");
    }
}
