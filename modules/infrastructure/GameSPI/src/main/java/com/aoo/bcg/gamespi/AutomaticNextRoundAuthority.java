package com.aoo.bcg.gamespi;

import java.time.Instant;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Optional, server-only room capability. An enabled provider supplies its real small
 * settlement, live retained players and native next-round transition. The framework
 * owns the window, durable result, membership, fencing, idempotency and publication.
 * Never invoke this from a player command, first waiting room, carry/payment action,
 * terminal result, or as a substitute for joining or authenticating a seat.
 */
public interface AutomaticNextRoundAuthority {
    /** No offer for initial wait, playing, an unresolved vote, or any terminal result. */
    Optional<SettledRound> settledRoundForAutomaticReadiness(Instant now);

    /** Recheck the same retained native round under the room lock before advancing once. */
    Optional<Advance> advanceAfterAutomaticReadiness(SettledRound verified, Instant now);

    /**
     * Provider-native balances (including shared pools) are already stored by the fenced
     * snapshot transaction. Do not mirror these through the generic player-only score ledger.
     * These rooms assign seats after transport admission, so Hall seats are admission leases,
     * not the native seat indices. Gateway must prove uninterrupted live socket generations.
     */
    default boolean nativeSnapshotSettlement() { return false; }
    /** A provider retains its established small-result dwell; Gateway owns the clock. */
    default Duration settlementDisplayDuration() { return RoundSettlementPresentation.POPUP.displayDuration(); }

    /** Frozen result in this snapshot, even if everyone is ineligible or the room is terminal. */
    default int nativeSettledRound() { return 0; }

    static AutomaticNextRoundAuthority nativeSettlement(
            java.util.function.Function<Instant,Optional<SettledRound>> offer,
            java.util.function.BiFunction<SettledRound,Instant,Optional<Advance>> advance,
            java.util.function.IntSupplier settledRound) {
        return nativeSettlement(offer, advance, settledRound, RoundSettlementPresentation.POPUP);
    }

    static AutomaticNextRoundAuthority nativeSettlement(
            java.util.function.Function<Instant,Optional<SettledRound>> offer,
            java.util.function.BiFunction<SettledRound,Instant,Optional<Advance>> advance,
            java.util.function.IntSupplier settledRound, RoundSettlementPresentation presentation) {
        return register(offer, advance, Objects.requireNonNull(settledRound), Objects.requireNonNull(presentation));
    }

    /** One-line registration when the native lifecycle already exposes these two callbacks. */
    static AutomaticNextRoundAuthority register(java.util.function.Function<Instant,Optional<SettledRound>> offer,
            java.util.function.BiFunction<SettledRound,Instant,Optional<Advance>> advance) {
        return register(offer, advance, null, RoundSettlementPresentation.POPUP);
    }

    private static AutomaticNextRoundAuthority register(java.util.function.Function<Instant,Optional<SettledRound>> offer,
            java.util.function.BiFunction<SettledRound,Instant,Optional<Advance>> advance, java.util.function.IntSupplier settledRound, RoundSettlementPresentation presentation) {
        Objects.requireNonNull(offer);
        Objects.requireNonNull(advance);
        return new AutomaticNextRoundAuthority() {
            @Override public Duration settlementDisplayDuration() { return presentation.displayDuration(); }
            @Override public boolean nativeSnapshotSettlement() { return settledRound != null; }
            @Override public int nativeSettledRound() { return settledRound == null ? 0 : settledRound.getAsInt(); }
            @Override public Optional<SettledRound> settledRoundForAutomaticReadiness(Instant now) {
                return offer.apply(now);
            }
            @Override public Optional<Advance> advanceAfterAutomaticReadiness(SettledRound verified, Instant now) {
                return advance.apply(verified, now);
            }
        };
    }

    record SettledRound(int number, Map<Integer,Long> originalSeats, boolean retainedSeatsPresent) {
        public SettledRound {
            originalSeats = seats(originalSeats);
            if (number <= 0) throw new IllegalArgumentException("AUTO_READY_REQUIRES_SETTLED_ROUND");
        }
    }

    /** Report actual post-transition state; retained seats do not change when advancing. */
    record Advance(int nextRound, Map<Integer,Long> seats, boolean scoredOnDeal, ReplayFrame replay) {
        public Advance {
            seats = AutomaticNextRoundAuthority.seats(seats);
            if (nextRound <= 1) throw new IllegalArgumentException("AUTO_READY_CANNOT_START_FIRST_ROUND");
            Objects.requireNonNull(replay);
        }
    }

    /** Let a provider preserve its current replay protocol, not fork the readiness transaction. */
    record ReplayFrame(int setId, String messageId, ReplayView view) {
        public ReplayFrame {
            if (setId < 0 || messageId == null || !messageId.startsWith("replay."))
                throw new IllegalArgumentException("AUTO_READY_INVALID_REPLAY_FRAME");
            Objects.requireNonNull(view);
        }
    }

    enum ReplayView { SEAT_PRIVATE, CARD_TABLE_PRIVATE }

    private static Map<Integer,Long> seats(Map<Integer,Long> seats) {
        var copy = Map.copyOf(seats);
        if (copy.size() < 2 || copy.entrySet().stream().anyMatch(seat -> seat.getKey() < 0 || seat.getValue() <= 0)
                || copy.values().stream().distinct().count() != copy.size())
            throw new IllegalArgumentException("AUTO_READY_REQUIRES_REAL_DISTINCT_SEATS");
        return copy;
    }
}
