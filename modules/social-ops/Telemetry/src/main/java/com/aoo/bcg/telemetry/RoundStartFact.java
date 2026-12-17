package com.aoo.bcg.telemetry;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** Durable ROUND_STARTED fact, constructed only from a verified native deal in the authority transaction. */
public record RoundStartFact(String roomInstanceId, long roomId, int gameId, long seriesOrdinal, int roundNo, Instant startedAt,
                             Optional<Set<Long>> playerAccounts) {
    public RoundStartFact {
        if (roomInstanceId == null || roomInstanceId.isBlank() || roomInstanceId.length() > 128
                || !roomInstanceId.equals(roomInstanceId.strip()) || roomId <= 0 || gameId <= 0 || seriesOrdinal < 0 || roundNo <= 0)
            throw new IllegalArgumentException("invalid round start identity");
        startedAt = Objects.requireNonNull(startedAt).truncatedTo(ChronoUnit.MILLIS);
        if (startedAt.isBefore(Instant.EPOCH)) throw new IllegalArgumentException("invalid round start time");
        startedAt.toEpochMilli();
        playerAccounts = Objects.requireNonNull(playerAccounts).map(Set::copyOf);
        if (playerAccounts.filter(accounts -> accounts.size() > 32 || accounts.stream().anyMatch(id -> id <= 0)).isPresent())
            throw new IllegalArgumentException("invalid round start participant proof");
    }
}
