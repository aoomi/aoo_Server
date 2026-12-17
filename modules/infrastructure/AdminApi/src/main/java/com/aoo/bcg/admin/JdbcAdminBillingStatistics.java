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
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Aggregate-only Admin read model; the app must authorize the specific surface/scope before calling it. */
final class JdbcAdminBillingStatistics {
    static final String RECHARGE_PATH = "/api/v2/admin/billing/recharge";
    static final String RECHARGE_READ = "billing.recharge.read";
    static final String RECHARGE_BUTTON = "billing-recharge-list";
    static final String CONSUMPTION_PATH = "/api/v2/admin/billing/consumption";
    static final String CONSUMPTION_BUTTON = "billing-consumption-list";
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final int MAX_DAYS = 31;
    private static final int QUERY_TIMEOUT_SECONDS = 3;
    // States follow the signed payment/delivery path. REFUNDED is asset recovery in this
    // Billing implementation, not evidence of a fiat refund; gross paid is not a net amount.
    // Provider paid_at may legitimately be ahead of the delivery clock by up to five minutes.
    private static final String RECHARGE_EVIDENCE = """
          o.state IN ('DELIVERED','REFUND_PENDING','REFUNDED')
          AND o.paid_at>=o.created_at AND o.delivered_at>=o.created_at AND o.delivered_at<=?
          AND o.amount_minor>0 AND o.asset_units>0
          AND EXISTS (
              SELECT 1 FROM aoo_ledger l
              WHERE l.business_id=CONCAT('payment:',o.order_id,':deliver')
                AND l.player_id=o.buyer_player_id AND l.currency=o.asset_currency
                AND l.currency_scope_id=o.asset_scope_id AND l.entry_status='POSTED'
                AND l.reason_code='PAYMENT_DELIVER' AND l.delta=o.asset_units
                AND l.created_at>=o.created_at AND l.created_at<=?
          )
          """;
    private static final String ROOM_CARD_SOURCE = """
          JOIN aoo_room_billing_intent_journal i
            ON i.operation_key=r.billing_operation_key AND i.room_id=r.room_id AND i.payer_id=r.account_id
          JOIN aoo_room_billing_source_binding b
            ON b.operation_key=i.operation_key AND b.source_namespace='HALL_CREATE' AND b.initiating_actor_id=i.actor_id
          WHERE b.source_club_id=? AND (%s)
            AND r.account_id=l.player_id AND r.currency_code=l.currency AND r.confirmation_id IS NOT NULL
          """;

    record Range(LocalDate from, LocalDate to) {
        Range {
            if (from == null || to == null || to.isBefore(from) || to.isAfter(from.plusDays(MAX_DAYS - 1))
                    || from.getYear() < 2000 || to.getYear() > 2100) {
                throw new IllegalArgumentException("invalid billing statistics date range (maximum 31 days)");
            }
        }

        int days() {
            return Math.toIntExact(ChronoUnit.DAYS.between(from, to) + 1);
        }
    }

    // Integers are exact decimal strings (JavaScript Number does not represent all DB order amounts).
    record RechargeRow(String date, String fiatCurrency, String paidOrderCount, String grossMinor) {}
    record ConsumptionRow(String date, String chargedCards, String refundedCards, String netCards) {}
    /** Null items denotes unavailable/not readable source; empty items means a query succeeded with no data. */
    record Report<T>(String from, String to, List<T> items) {}

    private final JdbcAdminResourceRepository.ConnectionFactory database;
    private final Clock clock;

    JdbcAdminBillingStatistics(JdbcAdminResourceRepository.ConnectionFactory database, Clock clock) {
        this.database = Objects.requireNonNull(database);
        this.clock = Objects.requireNonNull(clock);
    }

    static Range range(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty() || rawQuery.length() > 128) {
            throw new IllegalArgumentException("billing statistics from/to dates are required");
        }
        LocalDate from = null;
        LocalDate to = null;
        for (String field : rawQuery.split("&", -1)) {
            String[] parts = field.split("=", -1);
            if (parts.length != 2 || !parts[1].matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
                throw new IllegalArgumentException("invalid billing statistics query");
            }
            try {
                if ("from".equals(parts[0]) && from == null) from = LocalDate.parse(parts[1]);
                else if ("to".equals(parts[0]) && to == null) to = LocalDate.parse(parts[1]);
                else throw new IllegalArgumentException("invalid billing statistics query");
            } catch (DateTimeParseException invalid) {
                throw new IllegalArgumentException("invalid billing statistics date", invalid);
            }
        }
        return new Range(from, to);
    }

    Report<RechargeRow> recharge(Range range) throws SQLException {
        Instant now = clock.instant();
        Instant end = end(range, now);
        String sql = "SELECT " + dayBucket("o.paid_at", range.days()) + " " + """
                AS day_bucket,o.fiat_currency,COUNT(*),SUM(o.amount_minor)
                FROM aoo_payment_order o
                WHERE o.paid_at>=? AND o.paid_at<? AND (
                """ + RECHARGE_EVIDENCE + """
                ) GROUP BY day_bucket,o.fiat_currency ORDER BY day_bucket DESC,o.fiat_currency
                """;
        var result = new ArrayList<RechargeRow>();
        try (Connection c = database.open()) {
            c.setReadOnly(true);
            try (PreparedStatement q = c.prepareStatement(sql)) {
                q.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
                int p = bindRange(q, range, end);
                q.setTimestamp(p++, Timestamp.from(now));
                q.setTimestamp(p, Timestamp.from(now));
                try (var rows = q.executeQuery()) {
                    while (rows.next()) {
                        String currency = rows.getString(2);
                        if (!currency.matches("[A-Z]{3}")) throw new SQLException("invalid aggregate fiat currency");
                        result.add(new RechargeRow(range.from().plusDays(rows.getInt(1)).toString(),
                                currency, exact(rows.getBigDecimal(3)), exact(rows.getBigDecimal(4))));
                    }
                }
            }
        } catch (SQLException error) {
            if (unavailable(error)) return report(range, null);
            throw error;
        }
        return report(range, List.copyOf(result));
    }

    Report<ConsumptionRow> consumption(String scope, Range range) throws SQLException {
        if (!AdminRoomCardCost.validScope(scope)) throw new IllegalArgumentException("invalid room-card scope");
        long sourceClub = "hall".equals(scope) ? 0 : Long.parseLong(scope.substring(5));
        Instant end = end(range, clock.instant());
        String context = sourceClub == 0 ? "i.billing_context='HALL'" : "i.billing_context IN ('CLUB','UNION')";
        String source = ROOM_CARD_SOURCE.formatted(context);
        // Each row in the ledger is unique. EXISTS qualifies it without multiplying it by evidence
        // rows. Reserve without confirmation (and release of that reserve) is not consumption.
        String sql = "SELECT " + dayBucket("l.created_at", range.days()) + " " + """
                AS day_bucket,
                   SUM(CASE WHEN l.delta<0 THEN -CAST(l.delta AS DECIMAL(20,0)) ELSE 0 END),
                   SUM(CASE WHEN l.delta>0 THEN l.delta ELSE 0 END)
                FROM aoo_ledger l
                WHERE l.created_at>=? AND l.created_at<?
                  AND l.currency='ROOM_CARD' AND l.currency_scope_id=0 AND l.entry_status='POSTED'
                  AND (
                    (l.reason_code='ROOM_CARD_RESERVE' AND l.delta<0 AND EXISTS (
                      SELECT 1 FROM aoo_room_billing_reservation r
                """ + source + """
                        AND r.billing_operation_key=SUBSTRING(l.business_id,5)
                        AND r.debit_business_id=l.business_id AND l.business_id=CONCAT('rcd:',i.operation_key)
                        AND r.state IN ('CONFIRMED','RELEASED') AND r.amount=-CAST(l.delta AS DECIMAL(20,0))
                    )) OR
                    (l.reason_code='ROOM_CARD_REFUND' AND l.delta>0 AND EXISTS (
                      SELECT 1 FROM aoo_room_billing_refund f
                      JOIN aoo_room_billing_reservation r ON r.request_id=f.request_id
                """ + source + """
                        AND f.refund_id=SUBSTRING(l.business_id,5) AND f.credit_business_id=l.business_id
                        AND l.business_id=CONCAT('rcr:',f.refund_id) AND f.amount=l.delta AND r.state='RELEASED'
                    ))
                  )
                GROUP BY day_bucket ORDER BY day_bucket DESC
                """;
        var result = new ArrayList<ConsumptionRow>(range.days());
        try (Connection c = database.open()) {
            c.setReadOnly(true);
            try (PreparedStatement q = c.prepareStatement(sql)) {
                q.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
                int p = bindRange(q, range, end);
                q.setLong(p++, sourceClub);
                q.setLong(p, sourceClub);
                try (var rows = q.executeQuery()) {
                    while (rows.next()) {
                        BigDecimal charged = rows.getBigDecimal(2), refunded = rows.getBigDecimal(3);
                        result.add(new ConsumptionRow(range.from().plusDays(rows.getInt(1)).toString(),
                                exact(charged), exact(refunded), exact(charged.subtract(refunded))));
                    }
                }
            }
        } catch (SQLException error) {
            if (unavailable(error)) return report(range, null);
            throw error;
        }
        return report(range, List.copyOf(result));
    }

    private static <T> Report<T> report(Range range, List<T> result) {
        return new Report<>(range.from().toString(), range.to().toString(), result);
    }

    private static Instant end(Range range, Instant now) {
        if (range.to().isAfter(now.atZone(ZONE).toLocalDate())) {
            throw new IllegalArgumentException("billing statistics cannot include a future date");
        }
        Instant midnight = start(range.to().plusDays(1));
        return midnight.isBefore(now) ? midnight : now;
    }

    private static Instant start(LocalDate day) {
        return day.atStartOfDay(ZONE).toInstant();
    }

    // Time predicates are independent of bucket expressions, allowing date indexes to be used.
    // One SELECT per request groups in SQL; no individual order/ledger row goes to the app.
    private static String dayBucket(String column, int days) {
        if (days == 1) return "CASE WHEN " + column + " IS NOT NULL THEN 0 ELSE 0 END";
        var sql = new StringBuilder("CASE ");
        for (int day = 0; day < days - 1; day++) {
            sql.append("WHEN ").append(column).append("<? THEN ").append(day).append(' ');
        }
        return sql.append("ELSE ").append(days - 1).append(" END").toString();
    }

    private static int bindRange(PreparedStatement query, Range range, Instant end) throws SQLException {
        int p = 1;
        for (int day = 1; day < range.days(); day++) {
            query.setTimestamp(p++, Timestamp.from(start(range.from().plusDays(day))));
        }
        // Use the same timestamp binding as the authoritative JDBC writers.
        query.setTimestamp(p++, Timestamp.from(start(range.from())));
        query.setTimestamp(p++, Timestamp.from(end));
        return p;
    }

    private static String exact(BigDecimal amount) {
        return amount.toBigIntegerExact().toString();
    }

    private static boolean unavailable(SQLException error) {
        int code = error.getErrorCode();
        return "42S02".equals(error.getSQLState()) || "42S22".equals(error.getSQLState())
                || code == 1142 || code == 1143 || code == 42102 || code == 42103
                || code == 42104 || code == 42122;
    }
}
