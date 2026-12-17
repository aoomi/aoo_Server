package com.aoo.bcg.gamespi;

import java.util.Map;

/** Only detached provider state, never an operation exposed over WS or HTTP. */
public interface WaitingSeatAuthority {
    /** A room with a frozen opening and a Hall-owned waiting roster. */
    boolean usesFrozenWaitingRoster();

    /** Immutable seat-to-account bindings, empty outside initial undealt waiting. */
    Map<Integer, Long> waitingSeats();
    /** Remove exactly these bindings. Keep the original creator and payment source. */
    void releaseWaitingSeats(Map<Integer, Long> departures);
}
