package com.aoo.bcg.admin;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Read-only projection of the current public player identity. Never query account credential columns. */
final class JdbcAdminPlayerDirectory {
    private static final int MAX_PAGE = 1000;
    private static final int MAX_PAGE_SIZE = 50;
    private static final Set<String> FILTERS = Set.of("displayId", "nickname", "page", "pageSize");
    private final JdbcAdminResourceRepository.ConnectionFactory database;

    record Player(String displayId, String nickname, String registrationStatus) {}
    record Page(List<Player> items, int page, int pageSize, boolean hasMore) {}

    record Query(String displayId, String nickname, int page, int pageSize) {
        Query {
            displayId = displayId == null ? "" : displayId.strip();
            nickname = nickname == null ? "" : nickname.strip();
            if (!displayId.isEmpty() && !displayId.matches("[1-9][0-9]{5,254}"))
                throw new IllegalArgumentException("invalid player ID");
            if (nickname.codePointCount(0, nickname.length()) > 96 || nickname.codePoints().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException("invalid nickname");
            if (page < 1 || page > MAX_PAGE || pageSize < 1 || pageSize > MAX_PAGE_SIZE)
                throw new IllegalArgumentException("invalid page size or number");
        }

        static Query from(String rawQuery) {
            var values = new HashMap<String, String>();
            if (rawQuery != null && !rawQuery.isEmpty()) {
                if (rawQuery.length() > 2048) throw new IllegalArgumentException("invalid player query");
                for (String pair : rawQuery.split("&", -1)) {
                    String[] item = pair.split("=", 2);
                    if (item.length != 2 || !FILTERS.contains(item[0]) || values.containsKey(item[0]))
                        throw new IllegalArgumentException("invalid player filter");
                    values.put(item[0], URLDecoder.decode(item[1], StandardCharsets.UTF_8));
                }
            }
            return new Query(values.get("displayId"), values.get("nickname"),
                    numeric(values.get("page"), 1), numeric(values.get("pageSize"), 20));
        }

        private static int numeric(String value, int fallback) {
            if (value == null) return fallback;
            if (!value.matches("[1-9][0-9]{0,3}")) throw new IllegalArgumentException("invalid page number");
            return Integer.parseInt(value);
        }
    }

    JdbcAdminPlayerDirectory(JdbcAdminResourceRepository.ConnectionFactory database) {
        this.database = Objects.requireNonNull(database);
    }

    Page list(Query query) throws SQLException {
        boolean byId = !query.displayId().isEmpty();
        boolean byNickname = !query.nickname().isEmpty();
        String statement = """
                SELECT page_prefix.* FROM (
                SELECT i.normalized_value, p.nickname, a.guest,
                       ROW_NUMBER() OVER (ORDER BY i.identity_id DESC) AS page_ordinal
                FROM aoo_account_identity i
                JOIN aoo_account a ON a.account_id=i.account_id
                LEFT JOIN player_profile p ON p.player_id=a.account_id
                WHERE i.identity_type='DISPLAY_ID' AND i.status='ACTIVE'
                """
                + (byId ? " AND i.active_value_hash=? AND i.normalized_value=?" : "")
                + (byNickname ? " AND p.nickname LIKE ? ESCAPE '!'" : "")
                + " ORDER BY i.identity_id DESC LIMIT ?) page_prefix WHERE page_ordinal > ? ORDER BY page_ordinal";
        var players = new ArrayList<Player>(query.pageSize());
        try (var connection = database.open(); var select = connection.prepareStatement(statement)) {
            select.setQueryTimeout(4);
            int parameter = 1;
            if (byId) {
                select.setString(parameter++, displayIdDigest(query.displayId()));
                select.setString(parameter++, query.displayId());
            }
            if (byNickname) select.setString(parameter++, prefix(query.nickname()));
            select.setInt(parameter++, query.page() * query.pageSize() + 1);
            select.setInt(parameter, (query.page() - 1) * query.pageSize());
            try (var rows = select.executeQuery()) {
                while (rows.next()) {
                    if (players.size() == query.pageSize())
                        return new Page(List.copyOf(players), query.page(), query.pageSize(), query.page() < MAX_PAGE);
                    players.add(new Player(rows.getString(1), Objects.requireNonNullElse(rows.getString(2), ""),
                            rows.getBoolean(3) ? "GUEST" : "REGISTERED"));
                }
            }
        }
        return new Page(List.copyOf(players), query.page(), query.pageSize(), false);
    }

    private static String prefix(String value) {
        return value.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
    }

    private static String displayIdDigest(String value) {
        // Same index key used by the authoritative account display-ID service.
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }
}
