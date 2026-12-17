package com.aoo.bcg.admin;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** SELECT-only control-plane views over canonical club, membership and Hall room storage. */
final class JdbcAdminClubDirectory {
    private static final int MAX_PAGE = 1000;
    private final JdbcAdminResourceRepository.ConnectionFactory database;

    record Club(String clubId, String name, String status) {}
    record Member(String displayId, String nickname, String role, String status) {}
    record Table(String roomId, String gameId, String gameName, String status) {}
    record Page<T>(List<T> items, int page, int pageSize, boolean hasMore) {}

    record Query(Long clubId, int page, int pageSize) {
        Query {
            if (clubId != null && clubId < 1 || page < 1 || page > MAX_PAGE || pageSize < 1 || pageSize > 50)
                throw new IllegalArgumentException("invalid directory page");
        }

        static Query from(String raw, boolean listing) {
            Set<String> keys = listing ? Set.of("clubId", "page", "pageSize") : Set.of("page", "pageSize");
            var values = new HashMap<String, String>();
            if (raw != null && !raw.isEmpty()) {
                if (raw.length() > 128) throw new IllegalArgumentException("invalid club query");
                for (String pair : raw.split("&", -1)) {
                    String[] item = pair.split("=", 2);
                    if (item.length != 2 || !keys.contains(item[0]) || values.putIfAbsent(item[0], item[1]) != null)
                        throw new IllegalArgumentException("invalid club query");
                }
            }
            return new Query(values.containsKey("clubId") ? id(values.get("clubId")) : null,
                    values.containsKey("page") ? Math.toIntExact(id(values.get("page"), 4)) : 1,
                    values.containsKey("pageSize") ? Math.toIntExact(id(values.get("pageSize"), 2)) : 20);
        }

        static long id(String value) { return id(value, 19); }

        private static long id(String value, int digits) {
            if (value == null || !value.matches("[1-9][0-9]{0," + (digits - 1) + "}"))
                throw new IllegalArgumentException("invalid club directory parameter");
            return Long.parseLong(value);
        }
    }

    JdbcAdminClubDirectory(JdbcAdminResourceRepository.ConnectionFactory database) {
        this.database = Objects.requireNonNull(database);
    }

    Page<Club> clubs(Query query) throws SQLException {
        // Do not read state_json itself: the aggregate also stores invitations, settings and financial history.
        String sql = """
                SELECT page_prefix.* FROM (
                SELECT club_id, JSON_UNQUOTE(JSON_EXTRACT(state_json, '$.name')) AS club_name,
                    JSON_UNQUOTE(JSON_EXTRACT(state_json, '$.status')) AS club_status,
                    ROW_NUMBER() OVER (ORDER BY club_id DESC) AS page_ordinal
                FROM aoo_club_state
                """ + (query.clubId() == null ? "" : " WHERE club_id=?")
                + " ORDER BY club_id DESC LIMIT ?) page_prefix WHERE page_ordinal > ? ORDER BY page_ordinal";
        return page(sql, query.clubId(), query, row -> new Club(row.getString(1), orEmpty(row.getString(2)),
                known(row.getString(3), Set.of("ACTIVE", "DISSOLVED"))));
    }

    Page<Member> members(long clubId, Query query) throws SQLException {
        String sql = """
                SELECT page_prefix.* FROM (
                SELECT i.normalized_value, p.nickname, m.member_role, m.member_status,
                       ROW_NUMBER() OVER (ORDER BY m.player_id, i.identity_id) AS page_ordinal
                FROM aoo_club_member m
                JOIN aoo_club_state c ON c.club_id=m.club_id
                JOIN aoo_account_identity i ON i.account_id=m.player_id AND i.identity_type='DISPLAY_ID' AND i.status='ACTIVE'
                LEFT JOIN player_profile p ON p.player_id=m.player_id
                WHERE m.club_id=? AND m.member_status IN ('ACTIVE','SUSPENDED')
                ORDER BY m.player_id, i.identity_id LIMIT ?
                ) page_prefix WHERE page_ordinal > ? ORDER BY page_ordinal
                """;
        return page(sql, clubId, query, row -> new Member(row.getString(1), orEmpty(row.getString(2)),
                known(row.getString(3), Set.of("OWNER", "MANAGER", "MEMBER")),
                known(row.getString(4), Set.of("ACTIVE", "SUSPENDED"))));
    }

    Page<Table> tables(long clubId, Query query) throws SQLException {
        String sql = """
                SELECT page_prefix.* FROM (
                SELECT h.room_id, h.game_id, g.display_name, h.state,
                       ROW_NUMBER() OVER (ORDER BY h.updated_at DESC, h.room_id DESC) AS page_ordinal
                FROM aoo_hall_room h
                JOIN aoo_club_state c ON c.club_id=h.club_id
                LEFT JOIN aoo_game_catalog g ON g.game_id=h.game_id
                WHERE h.scope_type='CLUB' AND h.club_id=? AND h.state IN ('OPEN','PLAYING','FINISHED','DISSOLVED')
                ORDER BY h.updated_at DESC, h.room_id DESC LIMIT ?
                ) page_prefix WHERE page_ordinal > ? ORDER BY page_ordinal
                """;
        return page(sql, clubId, query, row -> new Table(row.getString(1), row.getString(2), orEmpty(row.getString(3)),
                known(row.getString(4), Set.of("OPEN", "PLAYING", "FINISHED", "DISSOLVED"))));
    }

    private <T> Page<T> page(String sql, Long club, Query query, RowMapper<T> mapper) throws SQLException {
        var result = new ArrayList<T>(query.pageSize());
        try (var connection = database.open()) {
            connection.setReadOnly(true);
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setQueryTimeout(4);
                int parameter = 1;
                if (club != null) statement.setLong(parameter++, club);
                // Bound the legacy numbered-page prefix; only the tail is projected to the caller.
                statement.setInt(parameter++, query.page() * query.pageSize() + 1);
                statement.setInt(parameter, (query.page() - 1) * query.pageSize());
                try (ResultSet row = statement.executeQuery()) {
                    while (row.next()) {
                        if (result.size() == query.pageSize())
                            return new Page<>(List.copyOf(result), query.page(), query.pageSize(), query.page() < MAX_PAGE);
                        result.add(mapper.read(row));
                    }
                }
            }
        }
        return new Page<>(List.copyOf(result), query.page(), query.pageSize(), false);
    }

    private static String orEmpty(String value) { return Objects.requireNonNullElse(value, ""); }

    private static String known(String value, Set<String> allowed) {
        return value != null && allowed.contains(value) ? value : "UNKNOWN";
    }

    @FunctionalInterface private interface RowMapper<T> { T read(ResultSet row) throws SQLException; }
}
