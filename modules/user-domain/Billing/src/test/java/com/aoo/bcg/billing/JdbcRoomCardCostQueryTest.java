package com.aoo.bcg.billing;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

final class JdbcRoomCardCostQueryTest {
    private static final LocalDate DAY = LocalDate.of(2026, 12, 12);

    @Test
    void ledgerMovementsMustProveSameSourcePayerCurrencySignAndDay() throws Exception {
        var data = new JdbcDataSource();
        data.setURL("jdbc:h2:mem:room_card_cost_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        try (var c = data.getConnection(); var s = c.createStatement()) {
            s.execute("CREATE TABLE aoo_ledger(ledger_id BIGINT PRIMARY KEY,business_id VARCHAR,player_id BIGINT,currency VARCHAR,currency_scope_id BIGINT,reason_code VARCHAR,entry_status VARCHAR,delta BIGINT,created_at TIMESTAMP)");
            s.execute("CREATE TABLE aoo_room_billing_reservation(request_id VARCHAR PRIMARY KEY,billing_operation_key VARCHAR UNIQUE,room_id BIGINT,account_id BIGINT,currency_code VARCHAR,amount BIGINT,debit_business_id VARCHAR,state VARCHAR)");
            s.execute("CREATE TABLE aoo_room_billing_refund(refund_id VARCHAR PRIMARY KEY,request_id VARCHAR,credit_business_id VARCHAR,amount BIGINT)");
            s.execute("CREATE TABLE aoo_room_billing_intent_journal(operation_key VARCHAR PRIMARY KEY,room_id BIGINT,payer_id BIGINT,actor_id BIGINT,billing_context VARCHAR)");
            s.execute("CREATE TABLE aoo_room_billing_source_binding(operation_key VARCHAR PRIMARY KEY,source_namespace VARCHAR,source_club_id BIGINT,initiating_actor_id BIGINT)");
            s.execute("""
                    INSERT INTO aoo_room_billing_reservation VALUES
                    ('a','a',200,9007199254740993,'ROOM_CARD',4,'rcd:a','RELEASED'),
                    ('b','b',201,77,'ROOM_CARD',3,'rcd:b','CONFIRMED'),
                    ('h','h',202,77,'ROOM_CARD',7,'rcd:h','RESERVED'),
                    ('l','l',203,77,'ROOM_CARD',2,'rcd:l','CONFIRMED'),
                    ('o','o',204,77,'ROOM_CARD',5,'rcd:o','CONFIRMED'),
                    ('s','s',205,77,'ROOM_CARD',5,'rcd:s','CONFIRMED'),
                    ('x','x',206,77,'ROOM_CARD',1,'rcd:b','CONFIRMED'),
                    ('u','u',207,77,'ROOM_CARD',5,'rcd:u','CONFIRMED'),
                    ('p','p',208,77,'ROOM_CARD',5,'rcd:p','CONFIRMED'),
                    ('z','z',209,77,'ROOM_CARD',5,'rcd:z','CONFIRMED')
                    """);
            s.execute("INSERT INTO aoo_room_billing_refund VALUES ('aa','a','rcr:aa',4),('fraud','b','rcr:fraud',3)");
            s.execute("""
                    INSERT INTO aoo_room_billing_intent_journal VALUES
                    ('a',200,9007199254740993,12,'CLUB'), ('b',201,77,12,'CLUB'),
                    ('h',202,77,12,'HALL'), ('l',203,77,12,'HALL'),
                    ('o',204,77,12,'UNION'), ('s',205,77,12,'CLUB'), ('x',206,77,12,'CLUB'),
                    ('u',207,77,12,'CLUB'), ('p',208,77,12,'CLUB'), ('z',209,77,12,'CLUB')
                    """);
            s.execute("""
                    INSERT INTO aoo_room_billing_source_binding VALUES
                    ('a','HALL_CREATE',11,12),('b','HALL_CREATE',22,12),('h','HALL_CREATE',0,12),
                    ('o','HALL_CREATE',11,12),('s','HALL_CREATE',11,12),('x','HALL_CREATE',11,12),
                    ('u','HALL_CREATE',11,12),('p','HALL_CREATE',11,12),('z','HALL_CREATE',11,99)
                    """);
            s.execute("""
                    INSERT INTO aoo_ledger VALUES
                    (1,'rcd:a',9007199254740993,'ROOM_CARD',0,'ROOM_CARD_RESERVE','POSTED',-4,'2026-12-12 00:00:00'),
                    (2,'rcr:aa',9007199254740993,'ROOM_CARD',0,'ROOM_CARD_REFUND','POSTED',4,'2026-12-12 23:59:59.999'),
                    (3,'rcd:b',77,'ROOM_CARD',0,'ROOM_CARD_RESERVE','POSTED',-3,'2026-12-12 10:00:00'),
                    (4,'rcd:h',77,'ROOM_CARD',0,'ROOM_CARD_RESERVE','POSTED',-7,'2026-12-12 11:00:00'),
                    (5,'rcd:l',77,'ROOM_CARD',0,'ROOM_CARD_RESERVE','POSTED',-2,'2026-12-12 10:00:00'),
                    (6,'rcd:o',77,'ROOM_CARD',0,'ROOM_CARD_RESERVE','POSTED',-5,'2026-12-13 00:00:00'),
                    (7,'rcd:s',77,'ROOM_CARD',11,'ROOM_CARD_RESERVE','POSTED',-5,'2026-12-12 10:00:00'),
                    (8,'gift',77,'ROOM_CARD',0,'GIFT','POSTED',5,'2026-12-12 10:00:00'),
                    (9,'rcr:fraud',77,'ROOM_CARD',0,'ROOM_CARD_REFUND','POSTED',3,'2026-12-12 10:00:00'),
                    (10,'rcd:u',77,'GOLD',0,'ROOM_CARD_RESERVE','POSTED',-5,'2026-12-12 10:00:00'),
                    (11,'rcd:p',77,'ROOM_CARD',0,'ROOM_CARD_RESERVE','PENDING',-5,'2026-12-12 10:00:00'),
                    (12,'rcd:z',77,'ROOM_CARD',0,'ROOM_CARD_RESERVE','POSTED',-5,'2026-12-12 10:00:00')
                    """);
        }

        var query = new JdbcRoomCardCostQuery(data::getConnection);
        var first = query.list(new JdbcRoomCardCostQuery.Filter(11, DAY, DAY, null, 1, 1));
        assertTrue(first.hasMore());
        assertEquals("4", first.items().getFirst().delta());
        assertEquals("9007199254740993", first.items().getFirst().payerId());
        assertEquals("ROOM_CARD_REFUND", first.items().getFirst().reason());
        assertEquals("2026-12-12T23:59:59.999", first.items().getFirst().createdAt());
        var second = query.list(new JdbcRoomCardCostQuery.Filter(11, DAY, DAY, null, 2, 1));
        assertFalse(second.hasMore());
        assertEquals("-4", second.items().getFirst().delta());
        assertEquals("ROOM_CARD_CHARGE", second.items().getFirst().reason());
        assertEquals("11", second.items().getFirst().clubId());
        assertEquals("200", second.items().getFirst().roomId());
        assertEquals(List.of(), query.list(new JdbcRoomCardCostQuery.Filter(11, DAY, DAY, 77L, 1, 10)).items());
        assertEquals(List.of("3"), query.list(new JdbcRoomCardCostQuery.Filter(22, DAY, DAY, 77L, 1, 10)).items()
                .stream().map(JdbcRoomCardCostQuery.Entry::entryId).toList());
        assertEquals(List.of("4"), query.list(new JdbcRoomCardCostQuery.Filter(0, DAY, DAY, null, 1, 50)).items()
                .stream().map(JdbcRoomCardCostQuery.Entry::entryId).toList());
        assertEquals(List.of("6"), query.list(new JdbcRoomCardCostQuery.Filter(11, DAY.plusDays(1), DAY.plusDays(1), null, 1, 10)).items()
                .stream().map(JdbcRoomCardCostQuery.Entry::entryId).toList());
    }

    @Test
    void malformedAndUnboundedFiltersFailBeforeQuery() {
        assertThrows(IllegalArgumentException.class, () -> new JdbcRoomCardCostQuery.Filter(0, DAY, DAY.plusDays(31), null, 1, 10));
        assertThrows(IllegalArgumentException.class, () -> new JdbcRoomCardCostQuery.Filter(0, DAY, DAY.minusDays(1), null, 1, 10));
        assertThrows(IllegalArgumentException.class, () -> new JdbcRoomCardCostQuery.Filter(-1, DAY, DAY, null, 1, 10));
        assertThrows(IllegalArgumentException.class, () -> new JdbcRoomCardCostQuery.Filter(0, DAY, DAY, 0L, 1, 10));
        assertThrows(IllegalArgumentException.class, () -> new JdbcRoomCardCostQuery.Filter(0, DAY, DAY, null, 1, 51));
    }
}
