package com.aoo.bcg.gamespi;

import java.util.Map;
import java.util.Set;

/** Manual first-room gate. Admission is never evidence of a player's ready action. */
public final class FirstRoundReadiness {
    private FirstRoundReadiness() {}

    public static void record(Set<Integer> readySeats, Map<Integer, Long> eligible,
                              int seat, long authenticatedPlayer, boolean ready) {
        if (authenticatedPlayer <= 0 || !Long.valueOf(authenticatedPlayer).equals(eligible.get(seat)))
            throw new SecurityException("FIRST_ROUND_READY_SEAT_REQUIRED");
        if (!(ready ? readySeats.add(seat) : readySeats.remove(seat)))
            throw new IllegalStateException("FIRST_ROUND_READY_UNCHANGED");
    }

    public static boolean allReady(Set<Integer> readySeats, Set<Integer> eligibleSeats, int minimum) {
        return minimum >= 2 && eligibleSeats.size() >= minimum && readySeats.containsAll(eligibleSeats);
    }
}
