package com.aoo.bcg.admin;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/** Read-only cross-platform operations snapshot. Unknown and measured zero are distinct. */
final class JdbcAdminOverview {
    static final String PATH = "/api/v2/admin/overview";
    static final String READ = "overview.read";
    static final String BUTTON = "overview-read";
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final int DAYS = 14;
    private static final long MAX_EXACT_WEB_INTEGER = 9_007_199_254_740_991L;
    private static final long CACHE_NANOS = TimeUnit.SECONDS.toNanos(15);
    private static final int STATEMENT_TIMEOUT_SECONDS = 3;
    private static final String OPEN_ROOMS = """
            SELECT COUNT(*)
            FROM aoo_room_authority_route route
            JOIN aoo_hall_room room ON room.room_id=route.room_id
            WHERE route.lifecycle_state='ACTIVE' AND route.lease_expires_at>?
              AND room.state IN ('OPEN','PLAYING')
            """;
    private static final String PLAYER_CARDS = """
            SELECT COALESCE(SUM(b.balance),0)
            FROM aoo_currency_balance b
            WHERE b.currency='ROOM_CARD' AND b.currency_scope_id=0
              AND EXISTS (SELECT 1 FROM aoo_account a WHERE a.account_id=b.player_id)
            """;
    private static final String POSTED_GLOBAL_ROOM_CARD = """
            l.currency='ROOM_CARD' AND l.currency_scope_id=0 AND l.entry_status='POSTED'
            """;
    private static final String CONFIRMED_ROOM_CARDS = POSTED_GLOBAL_ROOM_CARD + """
            AND (
                (l.reason_code='ROOM_CARD_RESERVE' AND l.delta<0 AND EXISTS (
                    SELECT 1 FROM aoo_room_billing_reservation r
                    JOIN aoo_room_billing_intent_journal i
                      ON i.operation_key=r.billing_operation_key AND i.room_id=r.room_id AND i.payer_id=r.account_id
                    WHERE r.billing_operation_key=SUBSTRING(l.business_id,5)
                      AND r.debit_business_id=l.business_id AND l.business_id=CONCAT('rcd:',i.operation_key)
                      AND r.account_id=l.player_id AND r.currency_code=l.currency
                      AND r.confirmation_id IS NOT NULL AND r.state IN ('CONFIRMED','RELEASED')
                      AND r.amount=-CAST(l.delta AS DECIMAL(20,0))
                ))
                OR (l.reason_code='ROOM_CARD_REFUND' AND l.delta>0 AND EXISTS (
                    SELECT 1 FROM aoo_room_billing_refund f
                    JOIN aoo_room_billing_reservation r ON r.request_id=f.request_id
                    JOIN aoo_room_billing_intent_journal i
                      ON i.operation_key=r.billing_operation_key AND i.room_id=r.room_id AND i.payer_id=r.account_id
                    WHERE f.refund_id=SUBSTRING(l.business_id,5)
                      AND f.credit_business_id=l.business_id AND l.business_id=CONCAT('rcr:',f.refund_id)
                      AND f.amount=l.delta AND r.account_id=l.player_id AND r.currency_code=l.currency
                      AND r.confirmation_id IS NOT NULL AND r.state='RELEASED'
                ))
            )
            """;
    private static final String ADMIN_ADDITIONS = POSTED_GLOBAL_ROOM_CARD + """
            AND l.reason_code='ADMIN_ADJUSTMENT' AND l.delta>0 AND l.business_id LIKE 'admin-adjustment:%'
            AND EXISTS (SELECT 1 FROM aoo_account a WHERE a.account_id=l.player_id)
            """;

    record Totals(Long registeredPlayers, Long onlinePlayers, Long seatedPlayers, Long openRooms,
                  Long playingRooms, Long agentCount, Long playerRoomCards, Long bannedPlayers) { }
    record Day(String date, Long newPlayers, Long roundStarts, Long activePlayers,
               Long roomCardConsumed, Long adminCardAdded) { }
    record Game(long gameId, String gameName, Long roundStarts) { }
    record Snapshot(String snapshotAt, Totals totals, Day today, Day yesterday, List<Day> last14,
                    List<Game> byGame) { }
    private record Cached(Snapshot snapshot, LocalDate day, long fetchedAt) { }

    private final JdbcAdminResourceRepository.ConnectionFactory database;
    private final Clock clock;
    private Cached cache;

    JdbcAdminOverview(JdbcAdminResourceRepository.ConnectionFactory database, Clock clock) {
        this.database = Objects.requireNonNull(database);
        this.clock = Objects.requireNonNull(clock);
    }

    synchronized Snapshot snapshot() throws SQLException {
        Instant now = clock.instant();
        LocalDate today = now.atZone(ZONE).toLocalDate();
        if (cache != null && cache.day().equals(today)
                && System.nanoTime() - cache.fetchedAt() < CACHE_NANOS) {
            return cache.snapshot();
        }

        Snapshot result;
        try (Connection connection = database.open()) {
            connection.setReadOnly(true);
            connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            connection.setAutoCommit(false);
            try {
                result = load(connection, now, today);
            } finally {
                // Only SELECTs are issued. Do not leave any transaction open.
                connection.rollback();
            }
        }
        cache = new Cached(result, today, System.nanoTime());
        return result;
    }

    private static Snapshot load(Connection connection, Instant now, LocalDate today) throws SQLException {
        var totals = new Totals(
                scalar(connection,"SELECT COUNT(*) FROM aoo_account WHERE guest=FALSE"),
                null, null, scalar(connection,OPEN_ROOMS, now), null, null,
                scalar(connection,PLAYER_CARDS),
                scalar(connection,"SELECT COUNT(*) FROM aoo_account WHERE banned_until>?",now));
        LocalDate first = today.minusDays(DAYS - 1L);
        // New account IDs count all newly created player accounts (including guest creates).
        // A guest upgrade does not create another player. Registered total excludes current guests.
        Long[] created = series(connection, "aoo_account a", "a.created_at", "1", "1=1", first, now);
        // Net posted global ROOM_CARD movement only. An unconfirmed reservation and its release
        // are excluded; a confirmed debit and any genuine refund each appear once on their own day.
        Long[] consumed = series(connection, "aoo_ledger l", "l.created_at", "-CAST(l.delta AS DECIMAL(20,0))",
                CONFIRMED_ROOM_CARDS, first, now);
        Long[] added = series(connection, "aoo_ledger l", "l.created_at", "l.delta", ADMIN_ADDITIONS, first, now);
        var days = new ArrayList<Day>(DAYS);
        for (int offset = 0; offset < DAYS; offset++) {
            days.add(new Day(first.plusDays(offset).toString(), created[offset], null, null,
                    consumed[offset], added[offset]));
        }
        // No certified, cross-play per-round-start, live presence, native seating, live
        // game phase, daily active-player or global reseller/agent projection exists here.
        return new Snapshot(now.toString(), totals, days.getLast(), days.get(DAYS - 2),
                List.copyOf(days), null);
    }

    private static Long scalar(Connection connection, String sql, Instant... instants) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(sql)) {
            query.setQueryTimeout(STATEMENT_TIMEOUT_SECONDS);
            for (int index=0; index<instants.length; index++)
                // The existing Account and Billing writers persist the same JDBC timestamp type.
                query.setTimestamp(index+1, Timestamp.from(instants[index]));
            try (var rows = query.executeQuery()) {
                if (!rows.next()) throw new SQLException("overview aggregate missing result");
                return exact(rows.getBigDecimal(1));
            }
        } catch (SQLException error) {
            if (unavailable(error)) return null;
            throw error;
        }
    }

    /** One bounded and indexable range scan per source; grouping is SQL-only (no player rows leave JDBC). */
    private static Long[] series(Connection connection, String table, String timeColumn, String amount,
                                 String condition, LocalDate first, Instant now) throws SQLException {
        var sql = new StringBuilder("SELECT CASE");
        for (int offset=0; offset<DAYS-1; offset++) {
            sql.append(" WHEN ").append(timeColumn).append("<? THEN ").append(offset);
        }
        sql.append(" ELSE ").append(DAYS-1).append(" END day_bucket,SUM(").append(amount)
                .append(") FROM ").append(table).append(" WHERE ")
                .append(timeColumn).append(">=? AND ").append(timeColumn).append("<? AND (")
                .append(condition).append(") GROUP BY day_bucket");
        Long[] results = new Long[DAYS];
        try (PreparedStatement query = connection.prepareStatement(sql.toString())) {
            query.setQueryTimeout(STATEMENT_TIMEOUT_SECONDS);
            for (int offset=0; offset<DAYS-1; offset++) {
                query.setTimestamp(offset+1, Timestamp.from(startOf(first.plusDays(offset+1))));
            }
            query.setTimestamp(DAYS, Timestamp.from(startOf(first)));
            query.setTimestamp(DAYS+1, Timestamp.from(now));
            try (var rows = query.executeQuery()) {
                java.util.Arrays.fill(results, 0L);
                while (rows.next()) results[rows.getInt(1)] = exact(rows.getBigDecimal(2));
                return results;
            }
        } catch (SQLException error) {
            if (unavailable(error)) return new Long[DAYS];
            throw error;
        }
    }

    private static Instant startOf(LocalDate date) { return date.atStartOfDay(ZONE).toInstant(); }

    private static Long exact(BigDecimal value) {
        if (value == null) return null;
        try {
            long result = value.longValueExact();
            return result >= -MAX_EXACT_WEB_INTEGER && result <= MAX_EXACT_WEB_INTEGER ? result : null;
        } catch (ArithmeticException range) {
            // Intentionally omit values the web client cannot represent exactly.
            return null;
        }
    }

    private static boolean unavailable(SQLException error) {
        String state = error.getSQLState();
        int mysqlError = error.getErrorCode();
        return "42S02".equals(state) || "42S22".equals(state)
                || mysqlError == 1142 || mysqlError == 1143
                || mysqlError == 42102 || mysqlError == 42103 || mysqlError == 42104 || mysqlError == 42122;
    }
}
