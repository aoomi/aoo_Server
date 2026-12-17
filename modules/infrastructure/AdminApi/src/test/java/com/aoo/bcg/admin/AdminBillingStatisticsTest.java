package com.aoo.bcg.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class AdminBillingStatisticsTest {
    private static final String FROM = "from=2026-12-12&to=2026-12-14";
    private static final String SAME_DAY = "from=2026-12-14&to=2026-12-14";
    private static final Instant NOW = Instant.parse("2026-12-14T07:35:00Z");
    private static final String PREVIOUS = "2026-12-13T15:59:59.999Z";
    private static final String MIDNIGHT = "2026-12-13T16:00:00Z";
    private JdbcDataSource database;
    private JdbcAdminBillingStatistics statistics;

    @BeforeEach void setup() throws SQLException {
        database = new JdbcDataSource();
        database.setURL("jdbc:h2:mem:admin-billing-" + UUID.randomUUID()
                + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        statistics = new JdbcAdminBillingStatistics(database::getConnection,
                Clock.fixed(NOW, ZoneId.of("America/Los_Angeles")));
        // Fixtures intentionally do not contain provider identifiers, raw callbacks/evidence,
        // names, avatar, balance, contact columns or other out-of-contract data.
        sql("CREATE TABLE aoo_payment_order(order_id VARCHAR(128) PRIMARY KEY,"
                + "buyer_player_id BIGINT,asset_currency VARCHAR(32),asset_scope_id BIGINT,"
                + "asset_units BIGINT,fiat_currency CHAR(3),amount_minor DECIMAL(20,0),state VARCHAR(24),"
                + "created_at DATETIME(3),paid_at DATETIME(3),delivered_at DATETIME(3))");
        sql("CREATE TABLE aoo_ledger(business_id VARCHAR(128) PRIMARY KEY,player_id BIGINT,"
                + "currency VARCHAR(32),currency_scope_id BIGINT,delta BIGINT,reason_code VARCHAR(32),"
                + "entry_status VARCHAR(16),created_at DATETIME(3))");
        sql("CREATE TABLE aoo_room_billing_reservation(request_id VARCHAR(128) PRIMARY KEY,"
                + "billing_operation_key VARCHAR(64),room_id BIGINT,account_id BIGINT,currency_code VARCHAR(32),"
                + "amount BIGINT,state VARCHAR(16),confirmation_id VARCHAR(64),debit_business_id VARCHAR(128))");
        sql("CREATE TABLE aoo_room_billing_refund(refund_id VARCHAR(64) PRIMARY KEY,"
                + "request_id VARCHAR(128),amount BIGINT,credit_business_id VARCHAR(128))");
        sql("CREATE TABLE aoo_room_billing_intent_journal(operation_key VARCHAR(64) PRIMARY KEY,"
                + "room_id BIGINT,payer_id BIGINT,actor_id BIGINT,billing_context VARCHAR(16))");
        // Deliberately permit duplicate source evidence in the fixture; it may never multiply totals.
        sql("CREATE TABLE aoo_room_billing_source_binding(operation_key VARCHAR(64),"
                + "source_namespace VARCHAR(32),initiating_actor_id BIGINT,source_club_id BIGINT)");
    }

    @Test void timeWindowAndCurrencyAreExactAndPaymentTotalsNeverCombineCurrencies() throws Exception {
        order("small", "DELIVERED", "CNY", "250", PREVIOUS, MIDNIGHT);
        delivered("small", MIDNIGHT);
        order("large", "DELIVERED", "CNY", "9007199254740993", MIDNIGHT, MIDNIGHT);
        delivered("large", MIDNIGHT);
        order("other", "DELIVERED", "USD", "1500", MIDNIGHT, MIDNIGHT);
        delivered("other", MIDNIGHT);
        order("same", "DELIVERED", "CNY", "30", MIDNIGHT, MIDNIGHT);
        delivered("same", MIDNIGHT);
        order("future", "DELIVERED", "CNY", "16", NOW.plusMillis(1).toString(), NOW.plusMillis(1).toString());
        delivered("future", NOW.plusMillis(1).toString());
        var report = statistics.recharge(JdbcAdminBillingStatistics.range(FROM));
        assertEquals(List.of(
                new JdbcAdminBillingStatistics.RechargeRow("2026-12-14", "CNY", "2", "9007199254741023"),
                new JdbcAdminBillingStatistics.RechargeRow("2026-12-14", "USD", "1", "1500"),
                new JdbcAdminBillingStatistics.RechargeRow("2026-12-13", "CNY", "1", "250")), report.items());
        var json = new ObjectMapper().writeValueAsString(report);
        for (String excluded : List.of("\"orderId\"", "buyer", "balance", "callback", "provider", "refundMinor")) {
            assertFalse(json.contains(excluded), excluded);
        }
    }

    @Test void cashPaidCountsOnlyCompletedPostedDeliveriesAndNeverNetsAssetRefunds() throws Exception {
        order("approved", "DELIVERED", "CNY", "89", MIDNIGHT, MIDNIGHT);
        delivered("approved", MIDNIGHT);
        assertThrows(SQLException.class, () -> delivered("approved", MIDNIGHT)); // replay uses one ledger business key
        order("asset-recovered", "REFUNDED", "CNY", "60", MIDNIGHT, MIDNIGHT);
        delivered("asset-recovered", MIDNIGHT);
        movement("payment:asset-recovered:refund", 1, "ROOM_CARD", 0, -10, "PAYMENT_REFUND", "POSTED", MIDNIGHT);
        order("asset-pending", "REFUND_PENDING", "CNY", "17", MIDNIGHT, MIDNIGHT);
        delivered("asset-pending", MIDNIGHT);
        order("uncredited", "PAID", "CNY", "19", MIDNIGHT, null);
        order("reviewed", "REVIEW", "CNY", "21", MIDNIGHT, MIDNIGHT);
        delivered("reviewed", MIDNIGHT);
        order("skewed-provider", "DELIVERED", "CNY", "110", MIDNIGHT, PREVIOUS);
        delivered("skewed-provider", PREVIOUS); // Billing allows a provider clock ahead of local delivery.
        order("invalid-time", "DELIVERED", "CNY", "30", MIDNIGHT, "2026-12-11T16:55:00Z");
        delivered("invalid-time", MIDNIGHT);
        order("wrong-payer", "DELIVERED", "CNY", "29", MIDNIGHT, MIDNIGHT);
        movement("payment:wrong-payer:deliver", 2, "ROOM_CARD", 0, 10, "PAYMENT_DELIVER", "POSTED", MIDNIGHT);
        order("wrong-wallet-scope", "DELIVERED", "CNY", "25", MIDNIGHT, MIDNIGHT);
        movement("payment:wrong-wallet-scope:deliver", 1, "ROOM_CARD", 51, 10, "PAYMENT_DELIVER", "POSTED", MIDNIGHT);
        order("wrong-units", "DELIVERED", "CNY", "24", MIDNIGHT, MIDNIGHT);
        movement("payment:wrong-units:deliver", 1, "ROOM_CARD", 0, 100, "PAYMENT_DELIVER", "POSTED", MIDNIGHT);
        order("without-proof", "DELIVERED", "CNY", "26", MIDNIGHT, MIDNIGHT);
        order("gift-not-cash", "DELIVERED", "CNY", "69", MIDNIGHT, MIDNIGHT);
        movement("payment:gift-not-cash:deliver", 1, "ROOM_CARD", 0, 10, "ADMIN_ADJUSTMENT", "POSTED", MIDNIGHT);
        order("not-posted", "DELIVERED", "CNY", "25", MIDNIGHT, MIDNIGHT);
        movement("payment:not-posted:deliver", 1, "ROOM_CARD", 0, 10, "PAYMENT_DELIVER", "PENDING", MIDNIGHT);
        order("wrong-currency", "DELIVERED", "CNY", "19", MIDNIGHT, MIDNIGHT);
        movement("payment:wrong-currency:deliver", 1, "GOLD", 0, 10, "PAYMENT_DELIVER", "POSTED", MIDNIGHT);
        assertEquals(List.of(new JdbcAdminBillingStatistics.RechargeRow("2026-12-14", "CNY", "4", "276")),
                statistics.recharge(JdbcAdminBillingStatistics.range(SAME_DAY)).items());
    }

    @Test void roomCardPagesSeparateSourceScopesAndNeverDoubleCountRefundOrReserveRelease() throws Exception {
        reserve("prior", 1, 30, "RELEASED", "c1", 6, "CLUB", PREVIOUS);
        refund("partial", "prior", 12, MIDNIGHT);
        refund("rest", "prior", 18, MIDNIGHT);
        refund("retry-with-no-credit", "prior", 0, MIDNIGHT);
        assertThrows(SQLException.class, () -> refund("rest", "prior", 18, MIDNIGHT));
        reserve("sameday", 2, 4, "CONFIRMED", "c2", 6, "UNION", MIDNIGHT);
        insert("INSERT INTO aoo_room_billing_source_binding VALUES(?,?,?,?)", "sameday", "HALL_CREATE", 2, 6);
        reserve("other", 3, 42, "CONFIRMED", "c3", 7, "CLUB", MIDNIGHT);
        reserve("hall", 4, 2, "CONFIRMED", "c4", 0, "HALL", MIDNIGHT);
        reserve("hall wrong context", 5, 77, "CONFIRMED", "c5", 0, "CLUB", MIDNIGHT);
        reserve("wrong role", 6, 81, "CONFIRMED", "c6", 6, "HALL", MIDNIGHT);
        reserve("still-reserved", 7, 900, "RESERVED", null, 6, "CLUB", MIDNIGHT);
        reserve("released-unconfirmed", 8, 210, "RELEASED", null, 6, "CLUB", MIDNIGHT);
        refund("only-preauth", "released-unconfirmed", 210, MIDNIGHT);
        reserve("no-source", 9, 53, "CONFIRMED", "c7", 6, "CLUB", MIDNIGHT);
        insert("DELETE FROM aoo_room_billing_source_binding WHERE operation_key=?", "no-source");
        reserve("bad-source", 10, 60, "CONFIRMED", "c10", 6, "CLUB", MIDNIGHT);
        insert("UPDATE aoo_room_billing_source_binding SET initiating_actor_id=1 WHERE operation_key=?", "bad-source");
        reserve("city-currency", 11, 80, "CONFIRMED", "c11", 6, "CLUB", MIDNIGHT);
        insert("UPDATE aoo_ledger SET currency_scope_id=51 WHERE business_id=?", "rcd:city-currency");
        reserve("wrong-post", 12, 12, "CONFIRMED", "c12", 6, "CLUB", MIDNIGHT);
        insert("UPDATE aoo_ledger SET entry_status='VOID' WHERE business_id=?", "rcd:wrong-post");
        movement("gift", 1, "ROOM_CARD", 0, 77, "ADMIN_ADJUSTMENT", "POSTED", MIDNIGHT);
        movement("rcr:fake", 1, "ROOM_CARD", 0, 14, "ROOM_CARD_REFUND", "POSTED", MIDNIGHT);
        var range = JdbcAdminBillingStatistics.range(FROM);
        assertEquals(List.of(
                new JdbcAdminBillingStatistics.ConsumptionRow("2026-12-14", "4", "30", "-26"),
                new JdbcAdminBillingStatistics.ConsumptionRow("2026-12-13", "30", "0", "30")),
                statistics.consumption("club-6", range).items());
        assertEquals(List.of(new JdbcAdminBillingStatistics.ConsumptionRow("2026-12-14", "42", "0", "42")),
                statistics.consumption("club-7", range).items());
        assertEquals(List.of(new JdbcAdminBillingStatistics.ConsumptionRow("2026-12-14", "2", "0", "2")),
                statistics.consumption("hall", range).items());
    }

    @Test void workingButEmptyAndUnavailableAreDistinct() throws Exception {
        var range = JdbcAdminBillingStatistics.range(FROM);
        assertEquals(List.of(), statistics.recharge(range).items());
        assertEquals(List.of(), statistics.consumption("club-2", range).items());
        sql("DROP TABLE aoo_payment_order");
        sql("DROP TABLE aoo_room_billing_source_binding");
        assertNull(statistics.recharge(range).items());
        assertNull(statistics.consumption("club-2", range).items());
        var denied = new JdbcAdminBillingStatistics(() -> { throw new SQLException("denied", "42000", 1142); },
                Clock.fixed(NOW, ZoneId.of("UTC")));
        assertNull(denied.recharge(range).items());
        assertNull(denied.consumption("club-2", range).items());
        var broken = new JdbcAdminBillingStatistics(() -> { throw new SQLException("unrelated", "42000", 1064); },
                Clock.fixed(NOW, ZoneId.of("UTC")));
        assertThrows(SQLException.class, () -> broken.recharge(range));
    }

    @Test void strictQueryAndScopeRejectExpansion() {
        for (String invalid : List.of("", "from=2026-12-12", FROM + "&role=owner", FROM + "&from=2026-01-01",
                "from=2026-11-01&to=2026-12-14", "from=2026-02-29&to=2026-12-14",
                "from=2026-12-14&to=2026-12-12", "from=1999-12-31&to=2000-01-01")) {
            assertThrows(IllegalArgumentException.class, () -> JdbcAdminBillingStatistics.range(invalid), invalid);
        }
        for (String scope : List.of("all", "*", "club-0", "club-1/else", "club-+2", "club-9223372036854775808")) {
            assertThrows(IllegalArgumentException.class,
                    () -> statistics.consumption(scope, JdbcAdminBillingStatistics.range(FROM)), scope);
        }
        var future = JdbcAdminBillingStatistics.range("from=2026-12-13&to=2026-12-15");
        assertThrows(IllegalArgumentException.class, () -> statistics.recharge(future));
        assertThrows(IllegalArgumentException.class, () -> statistics.consumption("hall", future));
    }

    private void order(String id, String state, String fiat, String minor, String paid, String delivered)
            throws SQLException {
        insert("INSERT INTO aoo_payment_order VALUES(?,?,?,?,?,?,?,?,?,?,?)", id, 1, "ROOM_CARD", 0,
                10, fiat, new BigDecimal(minor), state, timestamp("2026-12-11T17:00:00Z"),
                timestamp(paid), timestamp(delivered));
    }

    private void delivered(String order, String utc) throws SQLException {
        movement("payment:" + order + ":deliver", 1, "ROOM_CARD", 0, 10, "PAYMENT_DELIVER", "POSTED", utc);
    }

    private void movement(String business, long player, String currency, long scope, long delta,
                          String reason, String status, String utc) throws SQLException {
        insert("INSERT INTO aoo_ledger VALUES(?,?,?,?,?,?,?,?)",
                business, player, currency, scope, delta, reason, status, timestamp(utc));
    }

    private void reserve(String op, long player, long amount, String state, String confirmation,
                         long club, String context, String utc) throws SQLException {
        insert("INSERT INTO aoo_room_billing_reservation VALUES(?,?,?,?,?,?,?,?,?)",
                op, op, player + 100, player, "ROOM_CARD", amount, state, confirmation, "rcd:" + op);
        insert("INSERT INTO aoo_room_billing_intent_journal VALUES(?,?,?,?,?)",
                op, player + 100, player, player, context);
        insert("INSERT INTO aoo_room_billing_source_binding VALUES(?,?,?,?)", op, "HALL_CREATE", player, club);
        movement("rcd:" + op, player, "ROOM_CARD", 0, -amount, "ROOM_CARD_RESERVE", "POSTED", utc);
    }

    private void refund(String id, String op, long amount, String utc) throws SQLException {
        insert("INSERT INTO aoo_room_billing_refund VALUES(?,?,?,?)",
                id, op, amount, amount > 0 ? "rcr:" + id : null);
        if (amount > 0) {
            try (var c = database.getConnection();
                    var q = c.prepareStatement("SELECT account_id FROM aoo_room_billing_reservation WHERE request_id=?")) {
                q.setString(1, op);
                try (var rows = q.executeQuery()) {
                    assertTrue(rows.next());
                    movement("rcr:" + id, rows.getLong(1), "ROOM_CARD", 0, amount, "ROOM_CARD_REFUND", "POSTED", utc);
                }
            }
        }
    }

    private static Timestamp timestamp(String utc) {
        return utc == null ? null : Timestamp.from(Instant.parse(utc));
    }

    private void sql(String sql) throws SQLException {
        try (var c = database.getConnection(); var s = c.createStatement()) { s.execute(sql); }
    }

    private void insert(String sql, Object... values) throws SQLException {
        try (var c = database.getConnection(); var s = c.prepareStatement(sql)) {
            for (int i = 0; i < values.length; i++) s.setObject(i + 1, values[i]);
            s.executeUpdate();
        }
    }
}
