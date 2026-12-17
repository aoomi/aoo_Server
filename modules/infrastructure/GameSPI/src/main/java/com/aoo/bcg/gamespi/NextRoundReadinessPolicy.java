package com.aoo.bcg.gamespi;

import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Pure planning for existing human members between rounds; never creates or executes a game command. */
public final class NextRoundReadinessPolicy {
    private NextRoundReadinessPolicy() {}

    public enum Phase {
        INITIAL_WAITING, PLAYING, SETTLEMENT_PENDING, BETWEEN_ROUNDS, ENDING
    }

    public enum Presence {
        PRESENT_STAYING, DISCONNECTED, LEAVING, SPECTATING, ROBOT
    }

    /**
     * The admission ID is supplied by the authoritative seat lifecycle, not a
     * socket ID: reconnecting keeps it, leaving and taking a new seat changes it.
     */
    public record SeatLease(int seatId, long accountId, String admissionId) {
        public SeatLease {
            if (seatId < 0 || accountId <= 0 || admissionId == null || admissionId.isBlank()) {
                throw new IllegalArgumentException("NEXT_ROUND_INVALID_SEAT_ADMISSION");
            }
        }
    }

    public record CurrentSeat(SeatLease lease, Presence presence) {
        public CurrentSeat {
            Objects.requireNonNull(lease, "seat lease");
            Objects.requireNonNull(presence, "seat presence");
        }
    }

    /** Scope for a confirmed acknowledgement and for idempotent durable application. */
    public record ReadinessKey(long roomId, String roomInstanceId, long lifecycleEpoch,
                               long fencingToken, int settledRound, SeatLease member) {
        public ReadinessKey {
            if (roomId <= 0 || roomInstanceId == null || roomInstanceId.isBlank()
                    || lifecycleEpoch <= 0 || fencingToken <= 0 || settledRound <= 0) {
                throw new IllegalArgumentException("NEXT_ROUND_INVALID_READINESS_SCOPE");
            }
            Objects.requireNonNull(member, "settled seat member");
        }
    }

    /** Snapshot of the original participants when the authority durably committed this settlement. */
    public record CommittedSettlement(long roomId, RoomRuntimeIdentity authority, int settledRound,
                                      Set<SeatLease> participants) {
        public CommittedSettlement {
            if (roomId <= 0 || settledRound <= 0) {
                throw new IllegalArgumentException("NEXT_ROUND_INVALID_SETTLEMENT");
            }
            Objects.requireNonNull(authority, "committed room authority identity");
            participants = Set.copyOf(participants);
            requireUniqueAdmissions(participants.stream().toList());
        }

        public ReadinessKey keyFor(SeatLease member) {
            if (!participants.contains(member)) {
                throw new IllegalArgumentException("NEXT_ROUND_NOT_A_SETTLEMENT_PARTICIPANT");
            }
            return new ReadinessKey(roomId, authority.roomInstanceId(), authority.lifecycleEpoch(),
                    authority.fencingToken(), settledRound, member);
        }
    }

    /** All fields come from the current authority while evaluating this specific room. */
    public record RoomWindow(long roomId, RoomRuntimeIdentity authority, int completedRounds,
                             Phase phase, boolean familyAllowsAutoReadiness, List<CurrentSeat> seats) {
        public RoomWindow {
            if (roomId <= 0 || completedRounds < 0) {
                throw new IllegalArgumentException("NEXT_ROUND_INVALID_ROOM_WINDOW");
            }
            Objects.requireNonNull(authority, "current room authority identity");
            Objects.requireNonNull(phase, "current room phase");
            seats = List.copyOf(seats);
            requireUniqueAdmissions(seats.stream().map(CurrentSeat::lease).toList());
        }
    }

    /**
     * Confirmations must already be authenticated, room/round-scoped records of
     * a player remaining at the table after settlement presentation. A connected
     * socket, occupied seat, or pushed snapshot is not a confirmation.
     *
     * The owner must recheck room generation, seat identity, permissions and
     * phase under its existing lock/transaction before applying a key once and
     * persisting it. Readying is not an instruction to deal, fund a seat, or
     * bypass the family's eligibility or settlement dismissal rules.
     */
    public static List<ReadinessKey> plan(RoomWindow current, CommittedSettlement committed,
                                          Set<ReadinessKey> confirmedStaying,
                                          Set<ReadinessKey> alreadyCommitted) {
        Objects.requireNonNull(current, "current room");
        var confirmed = Set.copyOf(confirmedStaying);
        var applied = Set.copyOf(alreadyCommitted);
        if (committed == null || current.phase() != Phase.BETWEEN_ROUNDS
                || !current.familyAllowsAutoReadiness() || current.completedRounds() == 0
                || current.roomId() != committed.roomId() || current.completedRounds() != committed.settledRound()
                || !current.authority().sameGeneration(committed.authority())
                || current.authority().stateVersion() < committed.authority().stateVersion()) {
            return List.of();
        }
        return current.seats().stream()
                .filter(seat -> seat.presence() == Presence.PRESENT_STAYING)
                .map(CurrentSeat::lease)
                .filter(committed.participants()::contains)
                .sorted(Comparator.comparingInt(SeatLease::seatId))
                .map(committed::keyFor)
                .filter(confirmed::contains)
                .filter(key -> !applied.contains(key))
                .toList();
    }

    private static void requireUniqueAdmissions(List<SeatLease> seats) {
        long count = seats.size();
        if (seats.stream().map(SeatLease::seatId).distinct().count() != count
                || seats.stream().map(SeatLease::accountId).distinct().count() != count
                || seats.stream().map(SeatLease::admissionId).distinct().count() != count) {
            throw new IllegalArgumentException("NEXT_ROUND_DUPLICATE_SEAT_ADMISSION");
        }
    }
}
