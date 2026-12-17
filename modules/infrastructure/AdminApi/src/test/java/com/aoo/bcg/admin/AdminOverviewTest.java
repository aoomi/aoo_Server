package com.aoo.bcg.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class AdminOverviewTest {
    private static final Instant NOW = Instant.parse("2026-12-12T16:05:00Z");
    private static final Instant MIDNIGHT = Instant.parse("2026-12-12T16:00:00Z");
    private JdbcAdminResourceRepository.ConnectionFactory db;

    @BeforeEach void connect() {
        // In-memory synthetic rows only; no application environment or credentials.
        String url = "jdbc:h2:mem:overview_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
        db = () -> DriverManager.getConnection(url);
    }

    @Test void absentSourceStaysNullAndEmptyInstalledSourceReportsMeasuredZero() throws Exception {
        // Do not make this assertion with a database that accidentally has implicit test tables.
        var absent = snapshot();
        assertNull(absent.totals().registeredPlayers());
        assertNull(absent.totals().openRooms());
        assertNull(absent.today().newPlayers());
        assertNull(absent.today().roomCardConsumed());
        assertNull(absent.today().adminCardAdded());
        schema();
        var empty = snapshot();
        assertEquals(0L, empty.totals().registeredPlayers());
        assertEquals(0L, empty.totals().openRooms());
        assertEquals(0L, empty.totals().bannedPlayers());
        assertEquals(0L, empty.today().roomCardConsumed());
        assertEquals(0L, empty.today().adminCardAdded());
        assertEquals(0L, empty.today().newPlayers());
        assertNull(empty.byGame());
        assertNull(empty.today().roundStarts());
        assertNull(empty.today().activePlayers());
        assertNull(empty.totals().onlinePlayers());
        assertNull(empty.totals().seatedPlayers());
        assertNull(empty.totals().playingRooms());
        assertNull(empty.totals().agentCount());
        var json = new ObjectMapper().valueToTree(empty);
        assertTrue(json.path("today").path("roundStarts").isNull());
        assertTrue(json.path("byGame").isNull());
        assertFalse(json.toString().contains("account_id"));
    }

    @Test void chinaDateUsesHalfOpenBoundariesAndAFixedFourteenDayWindow() throws Exception {
        schema();
        account(1,false,MIDNIGHT.minusMillis(1),NOW);
        account(2,false,MIDNIGHT,NOW.plusMillis(1));
        account(3,true,MIDNIGHT.plusMillis(1),null);
        account(4,true,NOW,null);
        account(5,false,MIDNIGHT.minusSeconds(13*86400L).minusMillis(1),null);
        account(6,false,MIDNIGHT.minusSeconds(13*86400L),null);
        var snapshot = snapshot();
        assertEquals(NOW.toString(), snapshot.snapshotAt());
        assertEquals(14, snapshot.last14().size());
        assertEquals("2026-11-30", snapshot.last14().getFirst().date());
        assertEquals(1L,snapshot.last14().getFirst().newPlayers());
        assertEquals("2026-12-13", snapshot.today().date());
        assertEquals("2026-12-12", snapshot.yesterday().date());
        assertEquals(2L, snapshot.today().newPlayers(), "created guests count once as a new player");
        assertEquals(1L, snapshot.yesterday().newPlayers());
        assertEquals(4L, snapshot.totals().registeredPlayers(), "total uses current registered rather than guest account state");
        assertEquals(1L, snapshot.totals().bannedPlayers(), "ban exactly equal to now has expired");
    }

    @Test void appliesWalletScopeCountsOnlyLiveRoomsAndNetsEachRealRefundOnce() throws Exception {
        schema();
        account(1,false,MIDNIGHT.minusSeconds(100),null);
        account(2,true,MIDNIGHT.minusSeconds(100),null);
        sql("INSERT INTO aoo_currency_balance VALUES(1,'ROOM_CARD',0,25),(2,'ROOM_CARD',0,7)"
                + ",(1,'GOLD',0,100),(1,'ROOM_CARD',7,999),(99,'ROOM_CARD',0,400)");
        sql("INSERT INTO aoo_hall_room VALUES(1,'OPEN'),(2,'PLAYING'),(3,'OPEN'),(4,'FINISHED'),(5,'OPEN'),(6,'OPEN')");
        bind("INSERT INTO aoo_room_authority_route VALUES(?,?,?)", 1,"ACTIVE",NOW.plusSeconds(1));
        bind("INSERT INTO aoo_room_authority_route VALUES(?,?,?)", 2,"ACTIVE",NOW.plusSeconds(1));
        bind("INSERT INTO aoo_room_authority_route VALUES(?,?,?)", 3,"ACTIVE",NOW);
        bind("INSERT INTO aoo_room_authority_route VALUES(?,?,?)", 4,"ACTIVE",NOW.plusSeconds(1));
        bind("INSERT INTO aoo_room_authority_route VALUES(?,?,?)", 5,"RECOVERING",NOW.plusSeconds(1));

        charge("held",1,9,"RESERVED",null);
        charge("refunded-before-confirming",1,4,"RELEASED",null);
        charge("current",1,12,"CONFIRMED","invoice-c");
        charge("closed",2,6,"RELEASED","invoice-old");
        charge("bad-payer",2,20,"CONFIRMED","mismatch");
        refund("refund-one","closed",6,"rcr:refund-one");
        refund("zero-duplicate","closed",0,null);
        refund("void-release","refunded-before-confirming",4,"rcr:void-release");
        ledger("rcd:held",1,"ROOM_CARD",0,-9,"ROOM_CARD_RESERVE","POSTED",MIDNIGHT.plusSeconds(10));
        ledger("rcd:refunded-before-confirming",1,"ROOM_CARD",0,-4,"ROOM_CARD_RESERVE","POSTED",MIDNIGHT.minusSeconds(10));
        ledger("rcr:void-release",1,"ROOM_CARD",0,4,"ROOM_CARD_REFUND","POSTED",MIDNIGHT.plusSeconds(10));
        ledger("rcd:current",1,"ROOM_CARD",0,-12,"ROOM_CARD_RESERVE","POSTED",MIDNIGHT);
        ledger("rcd:closed",2,"ROOM_CARD",0,-6,"ROOM_CARD_RESERVE","POSTED",MIDNIGHT.minusMillis(1));
        ledger("rcr:refund-one",2,"ROOM_CARD",0,6,"ROOM_CARD_REFUND","POSTED",MIDNIGHT.plusSeconds(20));
        ledger("rcd:bad-payer",1,"ROOM_CARD",0,-20,"ROOM_CARD_RESERVE","POSTED",MIDNIGHT.plusSeconds(10));
        ledger("fake-refund",1,"ROOM_CARD",0,100,"ROOM_CARD_REFUND","POSTED",MIDNIGHT);
        ledger("admin-adjustment:real",1,"ROOM_CARD",0,7,"ADMIN_ADJUSTMENT","POSTED",MIDNIGHT);
        ledger("admin-adjustment:ignored-debit",1,"ROOM_CARD",0,-80,"ADMIN_ADJUSTMENT","POSTED",MIDNIGHT);
        ledger("admin-adjustment:ignored-currency",1,"GOLD",0,9,"ADMIN_ADJUSTMENT","POSTED",MIDNIGHT);
        ledger("admin-adjustment:ignored-scope",1,"ROOM_CARD",8,9,"ADMIN_ADJUSTMENT","POSTED",MIDNIGHT);
        ledger("admin-adjustment:ignored-status",1,"ROOM_CARD",0,9,"ADMIN_ADJUSTMENT","PENDING",MIDNIGHT);
        ledger("admin-adjustment:unowned",99,"ROOM_CARD",0,9,"ADMIN_ADJUSTMENT","POSTED",MIDNIGHT);
        ledger("welcome-gift",1,"ROOM_CARD",0,9,"WELCOME_GIFT","POSTED",MIDNIGHT);

        var snapshot = snapshot();
        assertEquals(32L, snapshot.totals().playerRoomCards());
        assertEquals(2L, snapshot.totals().openRooms());
        assertEquals(6L, snapshot.today().roomCardConsumed(), "today's measured 12 minus exactly one 6 refund");
        assertEquals(6L, snapshot.yesterday().roomCardConsumed(), "posted debit stays on its original day");
        assertEquals(7L, snapshot.today().adminCardAdded());
        assertEquals(0L, snapshot.yesterday().adminCardAdded());
    }

    @Test void missingReservationSourceDoesNotHideAvailableBalancesOrGiveFalseConsumptionZero() throws Exception {
        schema();
        sql("DROP TABLE aoo_room_billing_refund");
        assertNull(snapshot().today().roomCardConsumed());
        assertEquals(0L, snapshot().today().adminCardAdded());
        assertEquals(0L, snapshot().totals().playerRoomCards());
    }

    @Test void smallCacheIsBoundToChinaCalendarDay() throws Exception {
        schema();
        var mutable = new AdjustedClock(MIDNIGHT.minusMillis(1));
        var overview = new JdbcAdminOverview(db, mutable);
        var before = overview.snapshot();
        assertEquals("2026-12-12", before.today().date());
        assertSame(before, overview.snapshot());
        mutable.now = MIDNIGHT;
        assertEquals("2026-12-13", overview.snapshot().today().date());
    }

    @Test void routeIsFixedGetAndNotGrantableThroughExistingRoles() {
        var catalog = new AdminPermissionCatalog();
        assertTrue(AdminPermissionCatalog.ownerOnly(catalog.required("GET", JdbcAdminOverview.PATH)));
        assertEquals("control.denied", catalog.required("POST", JdbcAdminOverview.PATH));
        assertEquals("control.denied", catalog.required("GET", JdbcAdminOverview.PATH + "/export"));
        assertFalse(AdminPermissionCatalog.ownerOnly("player.read"));
    }

    private JdbcAdminOverview.Snapshot snapshot() throws SQLException {
        return new JdbcAdminOverview(db, Clock.fixed(NOW, ZoneOffset.UTC)).snapshot();
    }
    private void account(long id, boolean guest, Instant created, Instant ban) throws SQLException {
        bind("INSERT INTO aoo_account VALUES(?,?,?,?)",id,guest,created,ban);
    }
    private void charge(String id, long payer, int amount, String state, String confirmed) throws SQLException {
        bind("INSERT INTO aoo_room_billing_reservation VALUES(?,?,?,?,?,?,?,?,?)",
                id,id,123,payer,"ROOM_CARD",amount,state,"rcd:" + id,confirmed);
        bind("INSERT INTO aoo_room_billing_intent_journal VALUES(?,?,?)",id,123,payer);
    }
    private void refund(String id, String charge, int amount, String business) throws SQLException {
        bind("INSERT INTO aoo_room_billing_refund VALUES(?,?,?,?)",id,charge,amount,business);
    }
    private void ledger(String business, long payer, String currency, int scope, long delta,
                        String reason, String status, Instant time) throws SQLException {
        bind("INSERT INTO aoo_ledger VALUES(?,?,?,?,?,?,?,?)",business,payer,currency,scope,delta,reason,status,time);
    }
    private void schema() throws SQLException {
        for (String ddl : new String[]{
                "CREATE TABLE aoo_account(account_id BIGINT PRIMARY KEY,guest BOOLEAN,created_at TIMESTAMP(3),banned_until TIMESTAMP(3))",
                "CREATE TABLE aoo_currency_balance(player_id BIGINT,currency VARCHAR(32),currency_scope_id BIGINT,balance BIGINT)",
                "CREATE TABLE aoo_hall_room(room_id BIGINT PRIMARY KEY,state VARCHAR(16))",
                "CREATE TABLE aoo_room_authority_route(room_id BIGINT PRIMARY KEY,lifecycle_state VARCHAR(32),lease_expires_at DATETIME(3))",
                "CREATE TABLE aoo_ledger(business_id VARCHAR(128) PRIMARY KEY,player_id BIGINT,currency VARCHAR(32),currency_scope_id BIGINT,delta BIGINT,reason_code VARCHAR(64),entry_status VARCHAR(16),created_at DATETIME(3))",
                "CREATE TABLE aoo_room_billing_reservation(request_id VARCHAR(128) PRIMARY KEY,billing_operation_key VARCHAR(64) UNIQUE,room_id BIGINT,account_id BIGINT,currency_code VARCHAR(32),amount BIGINT,state VARCHAR(16),debit_business_id VARCHAR(128),confirmation_id VARCHAR(128))",
                "CREATE TABLE aoo_room_billing_intent_journal(operation_key VARCHAR(64) PRIMARY KEY,room_id BIGINT,payer_id BIGINT)",
                "CREATE TABLE aoo_room_billing_refund(refund_id VARCHAR(64) PRIMARY KEY,request_id VARCHAR(128),amount BIGINT,credit_business_id VARCHAR(128))"
        }) sql(ddl);
    }
    private void sql(String statement) throws SQLException {
        try (var connection=db.open(); var query=connection.createStatement()) { query.execute(statement); }
    }
    private void bind(String statement, Object... items) throws SQLException {
        try (var connection=db.open(); var query=connection.prepareStatement(statement)) {
            for (int index=0;index<items.length;index++) {
                if (items[index] instanceof Instant value) query.setTimestamp(index+1,Timestamp.from(value));
                else query.setObject(index+1,items[index]);
            }
            query.executeUpdate();
        }
    }
    private static final class AdjustedClock extends Clock {
        Instant now;
        AdjustedClock(Instant now) { this.now=now; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now,zone); }
        @Override public Instant instant() { return now; }
    }
}
