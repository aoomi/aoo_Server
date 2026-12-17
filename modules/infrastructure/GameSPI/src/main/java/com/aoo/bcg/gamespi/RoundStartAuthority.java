package com.aoo.bcg.gamespi;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Optional native deal evidence. A provider reports this only for the revision
 * that actually opened a round, never for waiting/ready, reconnect, settlement,
 * an in-round turn, or an observed round number.
 */
public interface RoundStartAuthority {
    Optional<Opening> openingAtRevision(long revision);

    default Optional<Opening> forAuthorityTransition(RoomRuntimeIdentity before, RoomRuntimeIdentity after) {
        if (before == null || !before.sameGeneration(after) || after.stateVersion() <= before.stateVersion()
                || after.stateVersion() - before.stateVersion() != 1) return Optional.empty();
        return Objects.requireNonNull(openingAtRevision(after.stateVersion()))
                .filter(opening -> opening.stateVersion() == after.stateVersion());
    }

    /**
     * unknown people != no people. A known set contains real authenticated
     * participants at the native deal, excluding robots and spectators by
     * explicit authority proof. Time is captured once, not reissued on replay.
     * Providers that restart round numbers inside an instance must supply
     * their durable native series ordinal; single-series rooms use zero.
     */
    record Opening(long seriesOrdinal, int roundNo, long stateVersion, Instant startedAt, Optional<Set<Long>> playerAccounts) {
        public Opening {
            if (seriesOrdinal < 0 || roundNo <= 0 || stateVersion <= 0) throw new IllegalArgumentException("invalid native round opening");
            Objects.requireNonNull(startedAt);
            playerAccounts = Objects.requireNonNull(playerAccounts).map(Set::copyOf);
            if (playerAccounts.stream().flatMap(Set::stream).anyMatch(id -> id <= 0))
                throw new IllegalArgumentException("invalid participant account");
        }
    }
}
