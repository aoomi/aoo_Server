package com.aoo.bcg.admin;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** Exact-club, read-only facts. No whole aggregate, session, or wallet ever leaves SQL. */
final class JdbcAdminClubOverview {
    private static final Pattern OWNER_PATH = Pattern.compile("\\$\\.(?:\"([1-9][0-9]{0,18})\"|([1-9][0-9]{0,18}))");
    private static final String SOURCE = """
            SELECT JSON_UNQUOTE(JSON_EXTRACT(state_json,'$.name')),
                JSON_UNQUOTE(JSON_EXTRACT(state_json,'$.status')),
                CASE WHEN JSON_TYPE(JSON_EXTRACT(state_json,'$.members'))='OBJECT'
                     THEN JSON_LENGTH(JSON_EXTRACT(state_json,'$.members')) END,
                JSON_UNQUOTE(JSON_SEARCH(JSON_EXTRACT(state_json,'$.members'),'all','OWNER')),
                JSON_UNQUOTE(JSON_EXTRACT(state_json,'$.settings.unionId')),
                JSON_UNQUOTE(JSON_EXTRACT(state_json,'$.settings.unionOwnerClubId')),
                JSON_UNQUOTE(JSON_EXTRACT(state_json,'$.settings.unionOwnerId'))
            FROM aoo_club_state WHERE club_id=?
            """;
    // Same session validity as ClubDispatchService.onlineMemberIds. Also
    // verify current aggregate membership before using its indexed projection.
    private static final String ACTIVE_SESSIONS = """
            SELECT COUNT(DISTINCT m.player_id) FROM aoo_club_member m
            JOIN aoo_club_state c ON c.club_id=m.club_id
            JOIN aoo_account_session s ON s.account_id=m.player_id
            JOIN aoo_account a ON a.account_id=s.account_id
            WHERE m.club_id=? AND m.member_status='ACTIVE' AND s.revoked_at IS NULL
                AND s.access_expires_at>CURRENT_TIMESTAMP AND s.auth_generation=a.auth_generation
                AND JSON_EXTRACT(c.state_json,CONCAT('$.members."',m.player_id,'"')) IS NOT NULL
            """;
    record Owner(String displayId, String nickname, String avatarAssetId) {}
    // These unsupported legacy fields intentionally remain null. There is no
    // per-club ROOM_CARD wallet, and the old free-time contract has no source.
    record Overview(String clubId, String name, String status, String affiliation, Owner owner,
                    Long memberCount, Long activeSessionMembers, String clubRoomCardBalance, String freeRoomCardPeriod) {}
    private record Base(String name, String status, Long count, Long ownerId, String affiliation) {}

    private final JdbcAdminResourceRepository.ConnectionFactory database;

    JdbcAdminClubOverview(JdbcAdminResourceRepository.ConnectionFactory database) {
        this.database = Objects.requireNonNull(database);
    }

    Optional<Overview> read(long clubId) throws SQLException {
        if (clubId < 1) throw new IllegalArgumentException("invalid club scope");
        try (var connection = database.open()) {
            connection.setReadOnly(true);
            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            connection.setAutoCommit(false);
            try {
                Base base = base(connection, clubId);
                if (base == null) return Optional.empty();
                Owner owner = base.ownerId() == null ? null : owner(connection, base.ownerId());
                Long sessionMembers = base.count() == null ? null
                        : optional(() -> activeSessions(connection, clubId));
                return Optional.of(new Overview(Long.toString(clubId), base.name(), base.status(), base.affiliation(), owner,
                        base.count(), sessionMembers, null, null));
            } finally {
                connection.rollback();
            }
        }
    }

    private static Base base(Connection connection, long clubId) throws SQLException {
        try (var q = connection.prepareStatement(SOURCE)) {
            q.setQueryTimeout(4);
            q.setLong(1, clubId);
            try (var row = q.executeQuery()) {
                if (!row.next()) return null;
                String status = row.getString(2);
                long count = row.getLong(3);
                Long memberCount = row.wasNull() ? null : count;
                return new Base(present(row.getString(1)), status != null && Set.of("ACTIVE", "DISSOLVED").contains(status)
                        ? status : "UNKNOWN", memberCount, ownerId(row.getString(4)),
                        affiliation(clubId, row.getString(5), row.getString(6), row.getString(7)));
            }
        }
    }

    /** JSON_SEARCH('all') returning multiple paths is not an owner proof. */
    private static Long ownerId(String path) {
        if (path == null) return null;
        var match = OWNER_PATH.matcher(path);
        if (!match.matches()) return null;
        return positive(match.group(1) == null ? match.group(2) : match.group(1));
    }

    private static String affiliation(long club, String union, String ownerClub, String allianceOwner) {
        if (zeroOrAbsent(union) && zeroOrAbsent(ownerClub) && zeroOrAbsent(allianceOwner)) return "CLUB";
        Long unionId = positive(union), ownerClubId = positive(ownerClub), owner = positive(allianceOwner);
        if (unionId == null || ownerClubId == null || owner == null) return null;
        return ownerClubId == club ? "ALLIANCE_OWNER" : "ALLIANCE_MEMBER";
    }

    private static Owner owner(Connection connection, long player) throws SQLException {
        String publicId = optional(() -> first(connection, """
                SELECT CASE WHEN COUNT(DISTINCT normalized_value)=1 THEN MIN(normalized_value) END
                FROM aoo_account_identity WHERE account_id=? AND identity_type='DISPLAY_ID' AND status='ACTIVE'
                """, player));
        // Keep the same public-profile visibility as the existing member directory.
        if (publicId == null) return null;
        String name = optional(() -> first(connection,
                "SELECT nickname FROM player_profile WHERE player_id=?", player));
        String avatar = optional(() -> first(connection, """
                SELECT m.id FROM player_profile p
                JOIN media_asset m ON m.id=p.avatar_asset_id AND m.kind='AVATAR' AND m.state='READY'
                WHERE p.player_id=?
                """, player));
        return new Owner(publicId, name, positive(avatar) != null ? avatar : null);
    }

    private static String first(Connection connection, String sql, long accountId) throws SQLException {
        try (var q = connection.prepareStatement(sql)) {
            q.setQueryTimeout(4);
            q.setLong(1, accountId);
            try (var row = q.executeQuery()) { return row.next() ? present(row.getString(1)) : null; }
        }
    }

    private static long activeSessions(Connection connection, long clubId) throws SQLException {
        try (var q = connection.prepareStatement(ACTIVE_SESSIONS)) {
            q.setQueryTimeout(4);
            q.setLong(1, clubId);
            try (var rows = q.executeQuery()) { rows.next(); return rows.getLong(1); }
        }
    }

    private static String present(String text) { return text == null || text.isBlank() ? null : text; }
    private static boolean zeroOrAbsent(String text) { return text == null || "0".equals(text) || "null".equals(text); }
    private static Long positive(String text) {
        if (text == null || !text.matches("[1-9][0-9]{0,18}")) return null;
        try { return Long.valueOf(text); } catch (NumberFormatException invalid) { return null; }
    }

    /** Missing optional projections are unavailable, never zero and never a partial write. */
    private static <T> T optional(SqlRead<T> read) throws SQLException {
        try { return read.get(); }
        catch (SQLException error) {
            if ("42S02".equals(error.getSQLState()) || "42S22".equals(error.getSQLState())
                    || error.getErrorCode() == 42102 || error.getErrorCode() == 42122) return null;
            throw error;
        }
    }

    @FunctionalInterface private interface SqlRead<T> { T get() throws SQLException; }
}
