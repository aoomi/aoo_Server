package com.aoo.bcg.billing;

import java.sql.Connection;
import java.sql.Date;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Read-side companion to JdbcBillingQueries. Reports posted room-card movements, never balances. */
public final class JdbcRoomCardCostQuery {
    public static final int MAX_PAGE = 100;
    public static final int MAX_PAGE_SIZE = 50;
    public static final int MAX_DAYS = 31;

    @FunctionalInterface
    public interface Connections {
        Connection open() throws SQLException;
    }

    /** The source club is not the wallet scope: room cards always use the global wallet. */
    public record Filter(long sourceClubId, LocalDate from, LocalDate to, Long payerId, int page, int pageSize) {
        public Filter {
            if (sourceClubId < 0 || from == null || to == null || to.isBefore(from) || to.isAfter(from.plusDays(MAX_DAYS - 1))
                    || from.getYear() < 2000 || to.getYear() > 2100 || payerId != null && payerId <= 0
                    || page < 1 || page > MAX_PAGE || pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
                throw new IllegalArgumentException("invalid room-card ledger filter");
            }
        }
    }

    // Use decimal strings for identifiers and intact signed amounts across JS's 53-bit precision limit.
    public record Entry(String entryId, String payerId, String roomId, String clubId, String reason,
            String delta, String createdAt) {}
    public record Page(List<Entry> items, int page, int pageSize, boolean hasMore) {}

    private static final String SOURCE = """
            JOIN aoo_room_billing_intent_journal i
              ON i.operation_key=r.billing_operation_key AND i.room_id=r.room_id AND i.payer_id=r.account_id
            JOIN aoo_room_billing_source_binding b
              ON b.operation_key=i.operation_key AND b.source_namespace='HALL_CREATE' AND b.initiating_actor_id=i.actor_id
            """;
    private static final Set<String> REASONS = Set.of("ROOM_CARD_RESERVE", "ROOM_CARD_CHARGE", "ROOM_CARD_REFUND");
    private final Connections connections;

    public JdbcRoomCardCostQuery(Connections connections) {
        this.connections = Objects.requireNonNull(connections);
    }

    public Page list(Filter filter) throws SQLException {
        int start = (filter.page() - 1) * filter.pageSize();
        String scope = filter.sourceClubId() == 0 ? "i.billing_context='HALL'" : "i.billing_context IN ('CLUB','UNION')";
        String sql = """
                WITH target_ledger AS (
                    SELECT ledger_id,business_id,player_id,currency,reason_code,delta,created_at
                    FROM aoo_ledger
                    WHERE currency='ROOM_CARD' AND currency_scope_id=0 AND entry_status='POSTED'
                      AND reason_code IN ('ROOM_CARD_RESERVE','ROOM_CARD_REFUND')
                      AND created_at>=? AND created_at<?
                """ + (filter.payerId() == null ? "" : " AND player_id=? ") + """
                )
                SELECT page_prefix.* FROM (
                SELECT movement.ledger_id,movement.player_id,movement.room_id,movement.source_club_id,
                       movement.reason,movement.delta,movement.created_at,
                       ROW_NUMBER() OVER (ORDER BY movement.created_at DESC,movement.ledger_id DESC) AS page_ordinal
                FROM (
                    SELECT l.ledger_id,l.player_id,r.room_id,b.source_club_id,l.delta,l.created_at,
                           CASE WHEN r.state='RESERVED' THEN 'ROOM_CARD_RESERVE' ELSE 'ROOM_CARD_CHARGE' END AS reason
                    FROM target_ledger l
                    JOIN aoo_room_billing_reservation r
                      ON r.debit_business_id=l.business_id AND r.account_id=l.player_id AND r.currency_code=l.currency
                """ + SOURCE + """
                    WHERE l.reason_code='ROOM_CARD_RESERVE' AND l.delta<0 AND l.business_id=CONCAT('rcd:',i.operation_key)
                      AND r.amount=-CAST(l.delta AS DECIMAL(20,0))
                      AND r.state IN ('RESERVED','CONFIRMED','RELEASED')
                      AND b.source_club_id=? AND
                """ + scope + """
                    UNION ALL
                    SELECT l.ledger_id,l.player_id,r.room_id,b.source_club_id,l.delta,l.created_at,'ROOM_CARD_REFUND'
                    FROM target_ledger l
                    JOIN aoo_room_billing_refund f ON f.credit_business_id=l.business_id AND f.amount=l.delta AND l.business_id=CONCAT('rcr:',f.refund_id)
                    JOIN aoo_room_billing_reservation r
                      ON r.request_id=f.request_id AND r.account_id=l.player_id AND r.currency_code=l.currency
                """ + SOURCE + """
                    WHERE l.reason_code='ROOM_CARD_REFUND' AND l.delta>0 AND r.state='RELEASED'
                      AND b.source_club_id=? AND
                """ + scope + """
                ) movement
                ORDER BY movement.created_at DESC,movement.ledger_id DESC LIMIT ?
                ) page_prefix WHERE page_ordinal > ? ORDER BY page_ordinal
                """;
        var items = new ArrayList<Entry>(filter.pageSize());
        try (var connection = connections.open(); var query = connection.prepareStatement(sql)) {
            query.setQueryTimeout(4);
            int p = 1;
            // Ledger days follow the same SQL calendar dates as reconciliation.
            query.setDate(p++, Date.valueOf(filter.from()));
            query.setDate(p++, Date.valueOf(filter.to().plusDays(1)));
            if (filter.payerId() != null) query.setLong(p++, filter.payerId());
            query.setLong(p++, filter.sourceClubId());
            query.setLong(p++, filter.sourceClubId());
            query.setInt(p++, start + filter.pageSize() + 1);
            query.setInt(p, start);
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    if (items.size() == filter.pageSize()) {
                        return new Page(List.copyOf(items), filter.page(), filter.pageSize(), filter.page() < MAX_PAGE);
                    }
                    String reason = rows.getString("reason");
                    if (!REASONS.contains(reason)) throw new IllegalStateException("unknown room-card movement");
                    items.add(new Entry(Long.toString(rows.getLong("ledger_id")), Long.toString(rows.getLong("player_id")),
                            Long.toString(rows.getLong("room_id")), Long.toString(rows.getLong("source_club_id")), reason,
                            Long.toString(rows.getLong("delta")), rows.getObject("created_at", LocalDateTime.class).toString()));
                }
            }
        }
        return new Page(List.copyOf(items), filter.page(), filter.pageSize(), false);
    }
}
