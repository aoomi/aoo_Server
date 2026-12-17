package com.aoo.bcg.lobby;

import com.aoo.bcg.hall.http.HallError;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;

/** A first continuous seat, and two independent user acknowledgements, not gameplay actions. */
public final class RoomOnboardingStore {
    private static final String FEATURE = "first_room";
    private static final Set<String> KEYS = Set.of("open_room_rules", "room_dissolve");
    private static final Set<String> TERMINAL = Set.of("CLOSED", "DESTROYED", "DISSOLVED", "ENDED", "FINISHED", "REMOVED", "TERMINATED");
    private static final Duration LEASE = Duration.ofSeconds(120);
    private final DataSource dataSource;
    private final ObjectMapper json;
    private final Clock clock;

    RoomOnboardingStore(DataSource dataSource, ObjectMapper json, Clock clock) {
        this.dataSource = dataSource;
        this.json = json;
        this.clock = clock;
    }

    enum Operation {
        CLAIM("granted"), ACKNOWLEDGE("acknowledged"), RELEASE("released");
        final String outcome;
        Operation(String outcome) { this.outcome = outcome; }
    }

    private record Instance(String id, long epoch) { }
    private record First(long room, Instance instance, boolean ended) { }
    private record Hint(String tokenHash, Instant leasedUntil, boolean acknowledged) { }

    /** Invoked only in an existing successful seat/confirmation transaction; never from the UI. */
    public static void recordSeat(Connection c, ObjectMapper json, long account, long room, Instant now)
            throws SQLException {
        Optional<Instant> activated = activation(c);
        if (activated.isEmpty() || !now.isAfter(activated.get())) return;
        var first = first(c, account, false);
        if (first != null) return;
        try (var q = c.prepareStatement("SELECT created_at FROM aoo_account WHERE account_id=? AND created_at>? AND created_at<=?")) {
            q.setLong(1, account);
            q.setTimestamp(2, Timestamp.from(activated.get()));
            q.setTimestamp(3, Timestamp.from(now));
            try (var row = q.executeQuery()) { if (!row.next()) return; }
        }
        if (!registeredAfter(c, account, activated.get(), now)) return;
        Instance instance = currentSeat(c, json, account, room, now);
        if (instance == null) return;
        try (var q = c.prepareStatement("""
                INSERT INTO aoo_room_onboarding_first(account_id,room_id,room_instance_id,lifecycle_epoch,seated_at)
                VALUES (?,?,?,?,?) ON DUPLICATE KEY UPDATE account_id=aoo_room_onboarding_first.account_id
                """)) {
            q.setLong(1, account);
            q.setLong(2, room);
            q.setString(3, instance.id());
            q.setLong(4, instance.epoch());
            q.setTimestamp(5, Timestamp.from(now));
            q.executeUpdate();
        }
    }

    /** Native poker reserves admission in Hall before the authenticated authority allocates a real chair. */
    public static void committedNativeSeat(Connection c, ObjectMapper json,
            com.aoo.bcg.gamespi.GameCommandRequest request, Map<String,Object> state, Instant now) throws SQLException {
        String action = request.msgId();
        if ("common.room.dispatch".equals(action) || action.startsWith("poker.") && action.endsWith(".dispatch")) {
            if (!(request.body().get("action") instanceof String dispatched)) return;
            action = dispatched;
        }
        boolean entering = action.startsWith("poker.") && (action.endsWith(".sit_req") || action.endsWith(".join_req"));
        boolean leaving = action.equals("common.room.leave_req")
                || action.startsWith("poker.") && (action.endsWith(".stand_req") || action.endsWith(".leave_req"));
        if (!entering && !leaving) return;
        long account;
        try { account = Long.parseLong(request.authenticatedUserId()); }
        catch (NumberFormatException invalid) { return; }
        if (account <= 0) return;
        JsonNode authority = json.valueToTree(state);
        if (entering && isSeated(authority, account)) recordSeat(c, json, account, request.roomId(), now);
        if (leaving && roster(authority).isObject() && seatCount(roster(authority), account) == 0)
            endSeat(c, account, request.roomId(), now);
    }

    /** Actual release of Hall membership or a committed native chair; never socket disconnect. */
    public static void endSeat(Connection c, long account, long room, Instant now) throws SQLException {
        if (activation(c).isEmpty()) return;
        try (var q = c.prepareStatement("""
                UPDATE aoo_room_onboarding_first SET ended_at=?
                WHERE account_id=? AND room_id=? AND ended_at IS NULL
                """)) {
            q.setTimestamp(1, Timestamp.from(now));
            q.setLong(2, account);
            q.setLong(3, room);
            q.executeUpdate();
        }
    }

    Map<String, Object> handle(long account, long room, Operation operation, Map<String, Object> body) {
        if (room <= 0 || !(body.get("key") instanceof String key) || !KEYS.contains(key))
            throw HallError.bad("HALL_INVALID_REQUEST", "invalid room onboarding key or room");
        String tokenHash = null;
        if (operation == Operation.CLAIM) {
            if (!body.keySet().equals(Set.of("key")))
                throw HallError.bad("HALL_INVALID_REQUEST", "unexpected room onboarding field");
        } else {
            if (!body.keySet().equals(Set.of("key", "token")) || !(body.get("token") instanceof String token)
                    || !validToken(token))
                throw HallError.bad("HALL_INVALID_REQUEST", "invalid room onboarding token");
            tokenHash = digest(token);
        }
        try (Connection c = dataSource.getConnection()) {
            c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            c.setAutoCommit(false);
            try {
                var result = act(c, account, room, operation, key, tokenHash);
                c.commit();
                return result;
            } catch (SQLException | RuntimeException failure) {
                c.rollback();
                throw failure;
            }
        } catch (SQLException failure) {
            throw new IllegalStateException("cannot persist room onboarding", failure);
        }
    }

    private Map<String, Object> act(Connection c, long account, long room, Operation op, String key, String tokenHash)
            throws SQLException {
        Map<String, Object> denied = Map.of(op.outcome, false);
        if (activation(c).isEmpty()) return denied;
        // The single account row serializes both hint leases and acknowledgement with seat release.
        First first = first(c, account, true);
        if (first == null || first.room() != room) return denied;
        Hint hint = hint(c, account, key);
        boolean matching = hint != null && MessageDigest.isEqual(
                hint.tokenHash().getBytes(StandardCharsets.US_ASCII),
                (tokenHash == null ? "" : tokenHash).getBytes(StandardCharsets.US_ASCII));
        if (op == Operation.ACKNOWLEDGE && matching && hint.acknowledged())
            return Map.of(op.outcome, true); // Lost retry after the exact confirmation already committed.
        if (hint != null && hint.acknowledged()) return denied;
        if (op == Operation.RELEASE) {
            if (!matching) return denied; // A dismissal cannot steal or confirm the other device's permit.
            try (var q = c.prepareStatement("DELETE FROM aoo_room_onboarding_hint WHERE account_id=? AND hint_key=?")) {
                q.setLong(1, account);
                q.setString(2, key);
                q.executeUpdate();
            }
            return Map.of(op.outcome, true);
        }
        Instant now = clock.instant();
        if (first.ended() || !first.instance().equals(currentSeat(c, json, account, room, now))) return denied;
        if (op == Operation.ACKNOWLEDGE) {
            if (!matching) return denied;
            try (var q = c.prepareStatement("UPDATE aoo_room_onboarding_hint SET acknowledged_at=? WHERE account_id=? AND hint_key=?")) {
                q.setTimestamp(1, Timestamp.from(now));
                q.setLong(2, account);
                q.setString(3, key);
                q.executeUpdate();
            }
            return Map.of(op.outcome, true);
        }
        if (hint != null && hint.leasedUntil().isAfter(now)) return denied;
        String token = UUID.randomUUID().toString();
        Instant expires = now.plus(LEASE);
        String sql = hint == null
                ? "INSERT INTO aoo_room_onboarding_hint(token_hash,leased_until,account_id,hint_key) VALUES(?,?,?,?)"
                : "UPDATE aoo_room_onboarding_hint SET token_hash=?,leased_until=? WHERE account_id=? AND hint_key=?";
        try (var q = c.prepareStatement(sql)) {
            q.setString(1, digest(token));
            q.setTimestamp(2, Timestamp.from(expires));
            q.setLong(3, account);
            q.setString(4, key);
            q.executeUpdate();
        }
        return Map.of(op.outcome, true, "token", token, "expiresAt", expires.toEpochMilli());
    }

    private static Optional<Instant> activation(Connection c) throws SQLException {
        try (var q = c.prepareStatement("SELECT activated_at FROM aoo_room_onboarding_rollout WHERE feature_key=?")) {
            q.setString(1, FEATURE);
            try (var row = q.executeQuery()) {
                return row.next() ? Optional.ofNullable(row.getTimestamp(1)).map(Timestamp::toInstant) : Optional.empty();
            }
        } catch (SQLException failure) {
            // Only a specifically missing installation is optional; don't misreport outages as success.
            if ("42S02".equals(failure.getSQLState()) || failure.getErrorCode() == 42102) return Optional.empty();
            throw failure;
        }
    }

    private static boolean registeredAfter(Connection c, long account, Instant start, Instant now) throws SQLException {
        // Only the real account registration transaction emits these. Do not guess from login, zero rounds,
        // imported rows, profile timestamps, or client-provided registration evidence.
        try (var q = c.prepareStatement("""
                SELECT 1 FROM aoo_account_audit WHERE account_id=?
                  AND action_name IN ('ACCOUNT_REGISTERED','GUEST_REGISTERED') AND occurred_at>? AND occurred_at<=?
                """)) {
            q.setLong(1, account);
            q.setTimestamp(2, Timestamp.from(start));
            q.setTimestamp(3, Timestamp.from(now));
            try (var row = q.executeQuery()) { return row.next(); }
        }
    }

    private static First first(Connection c, long account, boolean lock) throws SQLException {
        try (var q = c.prepareStatement("""
                SELECT room_id,room_instance_id,lifecycle_epoch,ended_at FROM aoo_room_onboarding_first WHERE account_id=?
                """ + (lock ? " FOR UPDATE" : ""))) {
            q.setLong(1, account);
            try (var row = q.executeQuery()) {
                return row.next() ? new First(row.getLong(1), new Instance(row.getString(2), row.getLong(3)), row.getTimestamp(4) != null) : null;
            }
        }
    }

    private static Hint hint(Connection c, long account, String key) throws SQLException {
        try (var q = c.prepareStatement("""
                SELECT token_hash,leased_until,acknowledged_at FROM aoo_room_onboarding_hint WHERE account_id=? AND hint_key=?
                """)) {
            q.setLong(1, account);
            q.setString(2, key);
            try (var row = q.executeQuery()) {
                return row.next() ? new Hint(row.getString(1), row.getTimestamp(2).toInstant(), row.getTimestamp(3) != null) : null;
            }
        }
    }

    private static Instance currentSeat(Connection c, ObjectMapper json, long account, long room, Instant now) throws SQLException {
        // JOINED is admission, not sufficient proof for native-chair poker. Verify the fenced
        // room snapshot roster, not the Hall's reserved seat number or a public/ replay view.
        try (var q = c.prepareStatement("""
                SELECT i.room_instance_id,i.lifecycle_epoch,s.state_payload
                FROM aoo_hall_room h
                JOIN aoo_hall_room_member m ON m.room_id=h.room_id
                JOIN aoo_room_runtime_identity_authority i ON i.room_id=h.room_id
                JOIN aoo_room_authority_route a ON a.room_id=h.room_id AND a.fencing_token=i.fencing_token
                JOIN aoo_room_snapshot s ON s.room_id=h.room_id AND s.fencing_token=i.fencing_token
                    AND s.last_event_sequence=i.state_version
                WHERE h.room_id=? AND m.account_id=? AND m.status='JOINED'
                  AND h.state IN ('OPEN','PLAYING') AND i.lifecycle_state='ACTIVE'
                  AND a.lifecycle_state='ACTIVE' AND a.lease_expires_at>?
                  AND h.game_id=a.game_id AND h.play_version=a.play_version
                  AND h.game_id=s.game_id AND h.play_version=s.play_version
                """)) {
            q.setLong(1, room);
            q.setLong(2, account);
            q.setTimestamp(3, Timestamp.from(now));
            try (var row = q.executeQuery()) {
                if (!row.next() || row.getLong(2) <= 0) return null;
                var id = row.getString(1);
                if (id == null || id.isBlank()) return null;
                JsonNode state;
                try { state = json.readTree(row.getString(3)); }
                catch (com.fasterxml.jackson.core.JsonProcessingException invalidSnapshot) { return null; }
                return isSeated(state, account) ? new Instance(id, row.getLong(2)) : null;
            }
        }
    }

    public static boolean isSeated(JsonNode state, long account) {
        if (state == null || !state.isObject() || terminal(state)) return false;
        if (state.path("mahjongAuthority").isObject() && terminal(state.path("mahjongAuthority"))) return false;
        // Raw authoritative maps are keyed by seat and contain authenticated numeric IDs.
        // Mahjong wrapper snapshots may carry the same canonical roster inside mahjongAuthority.
        return seatCount(roster(state), account) == 1;
    }

    private static JsonNode roster(JsonNode state) {
        JsonNode players = state.path("players");
        return players.isMissingNode() ? state.path("mahjongAuthority").path("players") : players;
    }

    private static int seatCount(JsonNode players, long account) {
        if (!players.isObject()) return 0;
        int matched = 0;
        for (var entry : players.properties()) {
            if (entry.getKey().matches("(0|[1-9][0-9]*)")
                    && Long.toString(account).equals(entry.getValue().asText())) matched++;
        }
        return matched;
    }

    private static boolean terminal(JsonNode state) {
        return state.path("roomFinished").asBoolean(false) || state.path("referenceTerminal").asBoolean(false)
                || TERMINAL.contains(state.path("phase").asText()) || TERMINAL.contains(state.path("roomState").asText())
                || TERMINAL.contains(state.path("state").asText());
    }

    private static boolean validToken(String token) {
        if (token.length() != 36) return false;
        try { return UUID.fromString(token).toString().equals(token); }
        catch (IllegalArgumentException invalid) { return false; }
    }

    private static String digest(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
}
