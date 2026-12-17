package com.aoo.bcg.admin;

import java.sql.SQLException;
import java.time.LocalDate;
import java.sql.Timestamp;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Set;

/** Redacted authorization decisions only. No raw URL, request ID, username or request payload is loaded. */
final class JdbcAdminAuditDirectory {
    static final String READ = "audit-log.read";
    private static final int MAX_PAGE = 200;
    private static final Set<String> METHODS = Set.of("GET", "POST", "PUT");
    private static final Set<String> DECISIONS = Set.of("ALLOWED", "DENIED");
    private final JdbcAdminResourceRepository.ConnectionFactory db;

    record Entry(String occurredAt, String operatorId, String method, String area, String decision) {}
    record Page(List<Entry> items, int page, int pageSize, boolean hasMore) {}
    record Query(LocalDate from, LocalDate to, Long operatorId, String method, String decision, int page, int pageSize) {
        private static final Set<String> FIELDS = Set.of("from", "to", "operatorId", "method", "decision", "page", "pageSize");

        Query {
            if (from == null || to == null || from.getYear() < 2000 || to.getYear() > 2099
                    || from.isAfter(to) || ChronoUnit.DAYS.between(from, to) >= 31
                    || operatorId != null && operatorId < 0 || method != null && !METHODS.contains(method)
                    || decision != null && !DECISIONS.contains(decision)
                    || page < 1 || page > MAX_PAGE || pageSize < 1 || pageSize > 50)
                throw new IllegalArgumentException("invalid audit filters");
        }

        static Query from(String raw) {
            var values = new HashMap<String, String>();
            if (raw == null || raw.isEmpty() || raw.length() > 256)
                throw new IllegalArgumentException("audit dates are required");
            for (String pair : raw.split("&", -1)) {
                String[] item = pair.split("=", 2);
                if (item.length != 2 || !FIELDS.contains(item[0]) || values.putIfAbsent(item[0], item[1]) != null)
                    throw new IllegalArgumentException("invalid audit filter");
            }
            return new Query(date(values.get("from")), date(values.get("to")),
                    values.containsKey("operatorId") ? operator(values.get("operatorId")) : null,
                    values.get("method"), values.get("decision"),
                    number(values.get("page"), 1), number(values.get("pageSize"), 20));
        }

        private static LocalDate date(String value) {
            if (value == null || !value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"))
                throw new IllegalArgumentException("invalid audit date");
            try {
                return LocalDate.parse(value);
            } catch (java.time.DateTimeException error) {
                throw new IllegalArgumentException("invalid audit date", error);
            }
        }

        private static long operator(String value) {
            if (!value.matches("0|[1-9][0-9]{0,18}")) throw new IllegalArgumentException("invalid operator ID");
            return Long.parseLong(value);
        }

        private static int number(String value, int fallback) {
            if (value == null) return fallback;
            if (!value.matches("[1-9][0-9]{0,2}")) throw new IllegalArgumentException("invalid audit paging");
            return Integer.parseInt(value);
        }
    }

    JdbcAdminAuditDirectory(JdbcAdminResourceRepository.ConnectionFactory db) { this.db = db; }

    Page find(Query query) throws SQLException {
        String sql = """
                SELECT page_prefix.* FROM (
                SELECT operator_id, permission_code, http_method, decision, occurred_at,
                       ROW_NUMBER() OVER (ORDER BY occurred_at DESC, audit_id DESC) AS page_ordinal
                FROM admin_authorization_audit
                WHERE occurred_at>=? AND occurred_at<? AND permission_code<>?
                """ + (query.operatorId() != null ? " AND operator_id=?" : "")
                + (query.method() != null ? " AND http_method=?" : "")
                + (query.decision() != null ? " AND decision=?" : "")
                + " ORDER BY occurred_at DESC, audit_id DESC LIMIT ?) page_prefix WHERE page_ordinal > ? ORDER BY page_ordinal";
        var items = new ArrayList<Entry>(query.pageSize());
        try (var connection = db.open()) {
            connection.setReadOnly(true);
            try (var statement = connection.prepareStatement(sql)) {
                statement.setQueryTimeout(4);
                int at = 1;
                // Use the same JDBC timestamp conversion as the audit writer.
                statement.setTimestamp(at++, Timestamp.from(query.from().atStartOfDay().toInstant(ZoneOffset.UTC)));
                statement.setTimestamp(at++, Timestamp.from(query.to().plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC)));
                // Each read is still audited by the common gate. Exclude these records from the
                // display, so refreshing or moving to the next page does not shift its own list.
                statement.setString(at++, READ);
                if (query.operatorId() != null) statement.setLong(at++, query.operatorId());
                if (query.method() != null) statement.setString(at++, query.method());
                if (query.decision() != null) statement.setString(at++, query.decision());
                statement.setInt(at++, query.page() * query.pageSize() + 1);
                statement.setInt(at, (query.page() - 1) * query.pageSize());
                try (var row = statement.executeQuery()) {
                    while (row.next()) {
                        if (items.size() == query.pageSize())
                            return new Page(List.copyOf(items), query.page(), query.pageSize(), query.page() < MAX_PAGE);
                        items.add(new Entry(row.getTimestamp(5).toInstant().toString(),
                                row.getString(1), known(row.getString(3), METHODS), area(row.getString(2)),
                                known(row.getString(4), DECISIONS)));
                    }
                }
            }
        }
        return new Page(List.copyOf(items), query.page(), query.pageSize(), false);
    }

    private static String known(String value, Set<String> names) {
        return value != null && names.contains(value) ? value : "OTHER";
    }

    private static String area(String value) {
        if (value == null) return "OTHER";
        return switch (value.split("\\.", 2)[0]) {
            case "identity" -> "IDENTITY";
            case "player" -> "PLAYER";
            case "club" -> "CLUB";
            case "room-card-cost", "reconciliation" -> "BILLING";
            case "game-profile", "game-investigation" -> "GAME";
            case "appeal" -> "APPEAL";
            case "operation-switch", "lifecycle", "sensitive-export", "map" -> "OPERATIONS";
            case "control" -> "ACCESS";
            default -> "OTHER";
        };
    }
}
