package com.aoo.bcg.gamespi;

import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

final class RoundStartAuthorityTest {
    private static final Instant DEAL_AT = Instant.parse("2026-12-12T16:00:00Z");
    private static RoomRuntimeIdentity lock(String id, long epoch, long fence, long version) {
        return new RoomRuntimeIdentity(id, epoch, fence, version);
    }

    @Test void nativeOnlyExactSingleStepCanReportOneRoundOpening() {
        var first = new RoundStartAuthority.Opening(0, 1, 5, DEAL_AT, Optional.of(Set.of(24L, 25L)));
        RoundStartAuthority nativeDeal = step -> Optional.of(first); // Retains old evidence in memory on reconnect.
        var before = lock("room", 3, 7, 4);
        var after = lock("room", 3, 7, 5);
        assertEquals(first, nativeDeal.forAuthorityTransition(before, after).orElseThrow());
        assertTrue(nativeDeal.forAuthorityTransition(after, lock("room", 3, 7, 6)).isEmpty()); // action, not a deal
        assertTrue(nativeDeal.forAuthorityTransition(after, after).isEmpty()); // reconnect snapshot
        assertTrue(nativeDeal.forAuthorityTransition(before, lock("room", 3, 8, 5)).isEmpty()); // stale authority
        assertTrue(nativeDeal.forAuthorityTransition(lock("room", 3, 7, 3), after).isEmpty()); // version gap
        assertTrue(nativeDeal.forAuthorityTransition(lock("another", 3, 7, 4), after).isEmpty()); // reused public room ID
        RoundStartAuthority waitingOrReconnect = step -> Optional.empty();
        assertTrue(waitingOrReconnect.forAuthorityTransition(before, after).isEmpty());
    }

    @Test void unknownRosterIsNotAKnownEmptyRoster() {
        var unknown = new RoundStartAuthority.Opening(0, 1, 1, DEAL_AT, Optional.empty());
        var botsOnly = new RoundStartAuthority.Opening(0, 1, 1, DEAL_AT, Optional.of(Set.of()));
        assertNotEquals(unknown, botsOnly);
        assertThrows(IllegalArgumentException.class, () ->
                new RoundStartAuthority.Opening(0, 2, 1, DEAL_AT, Optional.of(Set.of(-8L))));
    }
}
