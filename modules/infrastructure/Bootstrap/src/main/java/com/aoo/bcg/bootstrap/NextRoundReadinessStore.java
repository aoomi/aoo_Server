package com.aoo.bcg.bootstrap;

import com.aoo.bcg.gamespi.AutomaticNextRoundAuthority.SettledRound;
import com.aoo.bcg.gamespi.GameRoomHandle;
import com.aoo.bcg.gamespi.NextRoundReadinessPolicy;
import com.aoo.bcg.gamespi.RoomRuntimeIdentity;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/** Shared durable readiness marker; locked by the same version/identity as the native snapshot. */
final class NextRoundReadinessStore {
    static final String FIELD = "automaticNextRoundReadiness";
    static final String LEGACY_MAHJONG_FIELD = "chengdu1001AutoReadiness";
    static final String LEGACY_PDK_FIELD = "ordinaryPdkPopupAutoReadiness";
    private static final List<String> COMPATIBLE_FIELDS = List.of(FIELD, LEGACY_MAHJONG_FIELD, LEGACY_PDK_FIELD);
    private final ObjectMapper json;

    NextRoundReadinessStore(ObjectMapper json) { this.json = Objects.requireNonNull(json); }

    record SeatAdmission(int seat, long account, long joinedAtMs) {
        NextRoundReadinessPolicy.SeatLease lease() {
            return new NextRoundReadinessPolicy.SeatLease(seat, account, account + "@" + seat + ":" + joinedAtMs);
        }
    }
    record Window(long roomId, String roomInstance, long epoch, long fence, int round,
                  List<SeatAdmission> original, long settlementObservedAtMs,
                  Map<Integer,String> connectionLeases) {
        boolean matches(GameRoomHandle room, RoomRuntimeIdentity identity, int completed) {
            return roomId == room.roomId() && roomInstance.equals(identity.roomInstanceId())
                    && epoch == identity.lifecycleEpoch() && fence == identity.fencingToken() && round == completed;
        }
    }
    record Decision(boolean armed, boolean ready, Instant nextUsefulRead) {
        static Decision waitForProof() { return new Decision(false, false, null); }
    }

    Map<String,Object> preserveOrCapture(Connection db, GameRoomHandle room, RoomRuntimeIdentity previous,
                                         Map<String,Object> state, SettledRound offer, int queuedRound, boolean nativeSnapshot,
                                         java.util.function.Predicate<Map<String,Object>> newlySettled) throws Exception {
        if (previous == null || room.runtimeIdentity() == null || !previous.sameGeneration(room.runtimeIdentity()))
            return state;
        ObjectNode snapshot = lockedSnapshot(db, room, previous);
        if (snapshot == null) return state;
        int round = offer.number();
        Window window = window(snapshot);
        if (window == null || !window.matches(room, previous, round)) {
            if ((window != null && (window.round >= round || !window.matches(room, previous, window.round)))
                    || (!nativeSnapshot && (queuedRound != round || resultAlreadyEnqueued(db, room, round))))
                return state;
            Map<String,Object> oldState = json.convertValue(snapshot, new com.fasterxml.jackson.core.type.TypeReference<>() {});
            // A restored finished snapshot, retry, or later administrative save is not a new small settlement.
            if (!newlySettled.test(stripProviderMarkers(oldState))) return state;
            var seats = seatAdmissions(db, room.roomId(), offer.originalSeats(), nativeSnapshot);
            if (!offer.originalSeats().equals(accounts(seats))) return state;
            window = new Window(room.roomId(), previous.roomInstanceId(), previous.lifecycleEpoch(),
                    previous.fencingToken(), round, seats, 0, null);
        }
        if (!offer.originalSeats().equals(accounts(window.original))) return state;
        Map<String,Object> persisted = new LinkedHashMap<>(state);
        persisted.put(FIELD, window);
        return persisted;
    }

    /** Reserved metadata is written by this store only; a provider cannot seed its own timer. */
    static Map<String,Object> stripProviderMarkers(Map<String,Object> state) {
        if (COMPATIBLE_FIELDS.stream().noneMatch(state::containsKey)) return state;
        var clean = new LinkedHashMap<>(state);
        COMPATIBLE_FIELDS.forEach(clean::remove);
        return clean;
    }

    Decision inspect(Connection db, GameRoomHandle room, SettledRound offer, Instant now,
                     boolean nativeSnapshot, Map<Integer,String> liveConnections, Duration displayDuration) throws Exception {
        if (displayDuration.isNegative() || displayDuration.isZero() || displayDuration.compareTo(Duration.ofSeconds(30)) > 0)
            throw new IllegalArgumentException("AUTO_READY_BAD_SETTLEMENT_DURATION");
        var identity = room.runtimeIdentity();
        int round = offer.number();
        ObjectNode snapshot = lockedSnapshot(db, room, identity);
        Window marker = snapshot == null ? null : window(snapshot);
        if (marker == null || !marker.matches(room, identity, round)
                || !accounts(marker.original).equals(offer.originalSeats())) return Decision.waitForProof();

        // Score is the committed original native snapshot for declared native-ledger rooms;
        // other rooms must wait for the separate score result, not merely the outbox.
        if (!offer.retainedSeatsPresent()) {
            if (nativeSnapshot) return Decision.waitForProof();
        }
        if (!nativeSnapshot && !hasDurableResult(db, room, round)) return Decision.waitForProof();
        if (nativeSnapshot && !liveConnections.keySet().equals(offer.originalSeats().keySet()))
            return Decision.waitForProof();
        if (marker.settlementObservedAtMs == 0) {
            long observedAtMs = Math.addExact(now.toEpochMilli(), now.getNano() % 1_000_000 == 0 ? 0 : 1);
            Window armed = new Window(marker.roomId, marker.roomInstance, marker.epoch, marker.fence,
                    marker.round, marker.original, observedAtMs, nativeSnapshot ? Map.copyOf(liveConnections) : null);
            COMPATIBLE_FIELDS.forEach(snapshot::remove);
            snapshot.set(FIELD, json.valueToTree(armed));
            try (var save = db.prepareStatement(
                    "UPDATE aoo_room_snapshot SET state_payload=? WHERE room_id=? AND fencing_token=? AND state_version=?")) {
                save.setString(1, json.writeValueAsString(snapshot));
                save.setLong(2, room.roomId());
                save.setLong(3, identity.fencingToken());
                save.setLong(4, identity.stateVersion());
                if (save.executeUpdate() != 1) throw new IllegalStateException("AUTO_READY_ARM_LOST");
            }
            return new Decision(true, false, Instant.ofEpochMilli(observedAtMs).plus(displayDuration));
        }
        Instant readyAt = Instant.ofEpochMilli(marker.settlementObservedAtMs).plus(displayDuration);
        if (now.isBefore(readyAt)) return new Decision(false, false, readyAt);
        if (!offer.retainedSeatsPresent() || (nativeSnapshot && !liveConnections.equals(marker.connectionLeases)))
            return Decision.waitForProof();
        var current = seatAdmissions(db, room.roomId(), offer.originalSeats(), nativeSnapshot);
        if (!marker.original.equals(current)) return Decision.waitForProof();

        var settlement = new NextRoundReadinessPolicy.CommittedSettlement(room.roomId(), identity, round,
                marker.original.stream().map(SeatAdmission::lease).collect(java.util.stream.Collectors.toUnmodifiableSet()));
        var live = current.stream().map(seat -> new NextRoundReadinessPolicy.CurrentSeat(
                seat.lease(), NextRoundReadinessPolicy.Presence.PRESENT_STAYING)).toList();
        var verified = live.stream().map(member -> settlement.keyFor(member.lease()))
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
        var roomWindow = new NextRoundReadinessPolicy.RoomWindow(room.roomId(), identity, round,
                NextRoundReadinessPolicy.Phase.BETWEEN_ROUNDS, true, live);
        return new Decision(false,
                NextRoundReadinessPolicy.plan(roomWindow, settlement, verified, Set.of()).size() == current.size(), null);
    }

    private ObjectNode lockedSnapshot(Connection db, GameRoomHandle room, RoomRuntimeIdentity identity) throws Exception {
        try (var query = db.prepareStatement("""
                SELECT state_payload FROM aoo_room_snapshot
                WHERE room_id=? AND game_id=? AND play_version=? AND fencing_token=? AND state_version=? FOR UPDATE
                """)) {
            query.setLong(1, room.roomId());
            query.setInt(2, room.gameId());
            query.setString(3, room.playVersion());
            query.setLong(4, identity.fencingToken());
            query.setLong(5, identity.stateVersion());
            try (var rows = query.executeQuery()) {
                return rows.next() && json.readTree(rows.getString(1)) instanceof ObjectNode object ? object : null;
            }
        }
    }

    private Window window(ObjectNode snapshot) throws Exception {
        var fields = COMPATIBLE_FIELDS.stream().filter(snapshot::has).toList();
        if (fields.size() != 1) return null;
        var value = snapshot.get(fields.getFirst());
        if (!value.isObject()) return null;
        Window window = json.treeToValue(value, Window.class);
        if (window.roomId <= 0 || window.round <= 0 || window.roomInstance == null || window.original == null
                || window.original.size() < 2 || window.settlementObservedAtMs < 0) return null;
        return window;
    }

    private static List<SeatAdmission> seatAdmissions(Connection db, long roomId,
            Map<Integer,Long> nativeSeats, boolean nativeSnapshot) throws Exception {
        try (var query = db.prepareStatement("""
                SELECT m.seat_no,m.account_id,m.joined_at
                FROM aoo_hall_room_member m JOIN aoo_hall_room h ON h.room_id=m.room_id
                WHERE m.room_id=? AND m.status='JOINED' AND h.state IN ('OPEN','PLAYING')
                ORDER BY m.seat_no FOR UPDATE
                """)) {
            query.setLong(1, roomId);
            try (var rows = query.executeQuery()) {
                List<SeatAdmission> admissions = new ArrayList<>();
                while (rows.next()) {
                    int seat = rows.getInt(1);
                    long account = rows.getLong(2);
                    var joined = rows.getTimestamp(3);
                    if (seat < 0 || account <= 0 || joined == null) return List.of();
                    admissions.add(new SeatAdmission(seat, account, joined.toInstant().toEpochMilli()));
                }
                if (!nativeSnapshot) return List.copyOf(admissions);
                // A spectator can have a Hall admission without occupying a native poker seat.
                // Bind each authoritative player to exactly one current Hall membership lease.
                List<SeatAdmission> matched = new ArrayList<>();
                for (var entry : new TreeMap<>(nativeSeats).entrySet()) {
                    var candidates = admissions.stream().filter(a -> a.account == entry.getValue()).toList();
                    if (candidates.size() != 1) return List.of();
                    matched.add(new SeatAdmission(entry.getKey(), entry.getValue(), candidates.getFirst().joinedAtMs));
                }
                return List.copyOf(matched);
            }
        }
    }

    private static Map<Integer,Long> accounts(List<SeatAdmission> admissions) {
        Map<Integer,Long> result = new TreeMap<>();
        for (var seat : admissions)
            if (result.putIfAbsent(seat.seat, seat.account) != null) return Map.of();
        return Map.copyOf(result);
    }

    private static String businessId(GameRoomHandle room, int round) {
        return "round:" + room.roomId() + ':' + round + ':' + room.playVersion();
    }
    private static boolean hasDurableResult(Connection db, GameRoomHandle room, int round) throws Exception {
        try (var query = db.prepareStatement("""
                SELECT 1 FROM aoo_settlement WHERE business_id=? AND room_id=? AND round_no=? AND settlement_version=?
                """)) {
            query.setString(1, businessId(room, round));
            query.setLong(2, room.roomId());
            query.setInt(3, round);
            query.setString(4, room.playVersion());
            try (var rows = query.executeQuery()) { return rows.next(); }
        }
    }
    private static boolean resultAlreadyEnqueued(Connection db, GameRoomHandle room, int round) throws Exception {
        if (hasDurableResult(db, room, round)) return true;
        try (var query = db.prepareStatement("SELECT 1 FROM aoo_settlement_outbox WHERE business_id=?")) {
            query.setString(1, businessId(room, round));
            try (var rows = query.executeQuery()) { return rows.next(); }
        }
    }
}
