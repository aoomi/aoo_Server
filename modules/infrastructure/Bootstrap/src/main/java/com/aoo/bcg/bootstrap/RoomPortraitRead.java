package com.aoo.bcg.bootstrap;

import com.aoo.bcg.gamespi.AuthenticatedViewerScope;
import com.aoo.bcg.gamespi.CommonRoomPublicView;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/** Internal port for a ticket-authenticated, current room occurrence. No public URL or generic media grant. */
final class RoomPortraitRead {
    static final int MAX_BYTES = 5 * 1024 * 1024;
    private static final Set<String> CONTENT_TYPES = Set.of("image/png", "image/jpeg", "image/webp");

    enum Role { SEATED, OBSERVER }
    record Binding(AuthenticatedViewerScope viewer, String playVersion,
                   String roomInstanceId, long lifecycleEpoch, long fencingToken) {
        Binding {
            Objects.requireNonNull(viewer);
            if (playVersion == null || playVersion.isBlank() || roomInstanceId == null || roomInstanceId.isBlank() || lifecycleEpoch <= 0
                    || fencingToken <= 0) throw new IllegalArgumentException("invalid portrait scope");
        }
    }

    // Authority resolves this immediately against the original ticket, active connection and
    // current roster. Merely reserving a Hall seat or having a generic login is not a View.
    record View(Binding binding, Role role, Map<Integer, Long> occupied) {
        View {
            Objects.requireNonNull(binding);
            Objects.requireNonNull(role);
            occupied = Map.copyOf(occupied);
            if (occupied.size() > 10 || occupied.entrySet().stream().anyMatch(e ->
                    e.getKey() < 0 || e.getKey() > 9 || e.getValue() <= 0)
                    || Set.copyOf(occupied.values()).size() != occupied.size())
                throw new IllegalArgumentException("invalid occupied seat projection");
            var viewer = binding.viewer();
            if ((role == Role.SEATED && !Objects.equals(occupied.get(viewer.seatId()), viewer.playerId()))
                    || (role == Role.OBSERVER && occupied.containsValue(viewer.playerId())))
                throw new SecurityException("ambiguous portrait viewer");
        }
    }

    /**
     * The common room supplies only occupied public seats. The live room ticket
     * verifier, independently, supplies the role; a no-seat projection by itself
     * is not evidence that a caller is authorized to watch.
     */
    static View fromVerifiedPublicView(Binding verified, Role currentRole, CommonRoomPublicView room) {
        if (verified == null || currentRole == null || room == null) throw denied();
        int expectedLocal = currentRole == Role.SEATED ? verified.viewer().seatId() : -1;
        if (room.localSeatId() != expectedLocal) throw denied();
        Map<Integer, Long> occupied = new LinkedHashMap<>();
        for (var seat : room.seats()) if (seat.occupied()) occupied.put(seat.seatId(), seat.playerId());
        try {
            return new View(verified, currentRole, occupied);
        } catch (IllegalArgumentException invalid) {
            throw denied();
        }
    }

    record Photo(String mime, byte[] bytes) {
        Photo {
            if (!CONTENT_TYPES.contains(mime) || bytes == null || bytes.length == 0 || bytes.length > MAX_BYTES)
                throw new IllegalArgumentException("invalid media result");
            bytes = bytes.clone();
        }
        @Override public byte[] bytes() { return bytes.clone(); }
    }

    @FunctionalInterface interface CurrentRoom {
        Optional<View> findCurrent(Binding trustedBinding);
    }

    @FunctionalInterface interface PublishedMedia {
        // Owner is the *current authorized* roster result, never a request parameter.
        Optional<Photo> forOwner(long ownerInCurrentRoom);
    }

    private final CurrentRoom rooms;
    private final PublishedMedia media;

    RoomPortraitRead(CurrentRoom rooms, PublishedMedia media) {
        this.rooms = Objects.requireNonNull(rooms);
        this.media = Objects.requireNonNull(media);
    }

    Optional<Photo> read(Binding verified, int seat) {
        if (verified == null) throw denied();
        if (seat < 0 || seat > 9) throw new IllegalArgumentException("invalid portrait seat");
        View start = current(verified);
        Long target = start.occupied().get(seat);
        if (target == null) return Optional.empty();
        Optional<Photo> photo = media.forOwner(target);
        // Defend the asynchronous storage gap: a replaced connection, visible side change,
        // target seat reuse or room migration cannot send the old photo on the stale request.
        View end = current(verified);
        if (end.role() != start.role() || !Objects.equals(target, end.occupied().get(seat))) throw denied();
        return photo;
    }

    private View current(Binding expected) {
        return rooms.findCurrent(expected).filter(view -> expected.equals(view.binding())).orElseThrow(RoomPortraitRead::denied);
    }

    private static SecurityException denied() { return new SecurityException("room portrait unavailable"); }
}
