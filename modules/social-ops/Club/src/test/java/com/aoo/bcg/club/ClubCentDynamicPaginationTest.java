package com.aoo.bcg.club;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class ClubCentDynamicPaginationTest {
    static final long CLUB = 77, OWNER = 11, MEMBER = 21, OTHER = 22;
    static final String ACTION = "club.CClubSportsPointDynamicByPid";
    static final List<String> ALIASES = List.of(ACTION, "club.CClubSportsPointMemberDynamicByPid",
            "union.CUnionSportsPointMemberDynamicByPid", "club.CClubCentDynamicByPid",
            "club.CClubCentMemberDynamicByPid", "club.CClubCentChangeRecordByPid");
    static final Instant NOW = Instant.parse("2026-12-10T02:15:30Z");

    @Test void allSixAliasesPreserveTheExistingOrderAndDoOnlyPageProfileReads() throws Exception {
        try (Fixture fixture = new Fixture(1_000, true)) {
            for (String alias : ALIASES) {
                fixture.reset();
                var first = fixture.rows(MEMBER, alias, Map.of("pageNum", 1));
                assertEquals(fixture.ids(0, 20, MEMBER), first.stream().map(row -> row.get("id")).toList());
                assertEquals(1, fixture.clubReads);
                assertEquals(40, fixture.profileReads);
                assertEquals(41, fixture.connections);
                Map<?, ?> row = first.getFirst();
                assertEquals(Map.ofEntries(Map.entry("id", "entry-0"), Map.entry("pid", MEMBER),
                        Map.entry("execPid", OWNER), Map.entry("execName", "圈主样本"), Map.entry("playerName", "成员样本"),
                        Map.entry("execType", 114), Map.entry("createTime", NOW.toString()), Map.entry("time", NOW.toString()),
                        Map.entry("value", BigDecimal.valueOf(5, 1)), Map.entry("clubCent", BigDecimal.valueOf(5, 1)),
                        Map.entry("winLoseValue", BigDecimal.valueOf(5, 1)), Map.entry("consumeValue", 0),
                        Map.entry("eliminatePoint", 0), Map.entry("pidCurValue", BigDecimal.valueOf(35, 1))), row);
                assertEquals("成员样本",first.get(1).get("playerName"));
                assertEquals(115, first.get(1).get("execType"));
            }
            fixture.reset();
            var second = fixture.rows(MEMBER, ACTION, Map.of("pageNum", 2));
            assertEquals(fixture.ids(20, 40, MEMBER), second.stream().map(row -> row.get("id")).toList());
            assertEquals(40, fixture.profileReads);
        }
    }

    @Test void memberFilteringHappensBeforeSelectionAndRejectsUnauthorizedTargets() throws Exception {
        try (Fixture fixture = new Fixture(102, true)) {
            for (Map<String, Object> filters : List.of(
                    Map.<String, Object>of("pid", Long.toString(MEMBER), "pageNum", 2),
                    Map.<String, Object>of("opPid", MEMBER, "pageNum", 2),
                    Map.<String, Object>of("pid", MEMBER, "opPid", MEMBER, "pageNum", 2))) {
                fixture.reset();
                assertThrows(SecurityException.class,()->fixture.rows(OTHER,ACTION,filters));
                var rows = fixture.rows(OWNER, ACTION, filters);
                assertEquals(fixture.ids(20, 40, MEMBER), rows.stream().map(row -> row.get("id")).toList());
                assertEquals(28, fixture.profileReads, "14 final results only");
            }
            fixture.reset();
            assertThrows(SecurityException.class, () -> fixture.rows(999, ACTION, Map.of("pid", MEMBER)));
            assertEquals(1, fixture.clubReads);
            assertEquals(0, fixture.profileReads);
        }
        try (Fixture inactive = new Fixture(21, false)) {
            assertThrows(SecurityException.class, () -> inactive.rows(OWNER, ACTION, Map.of()));
            assertEquals(0, inactive.profileReads);
        }
    }

    @Test void noProfileReadsForEmptyOrPastEndAndNonpositivePageStillUsesTheFirstPage() throws Exception {
        try (Fixture fixture = new Fixture(25, true)) {
            for (Map<String, Object> filter : List.of(Map.<String, Object>of("pageNum", 3),
                    Map.<String, Object>of("pageNum",Integer.MAX_VALUE,"opPid",MEMBER))) {
                fixture.reset();
                assertTrue(fixture.rows(MEMBER, ACTION, filter).isEmpty());
                assertEquals(1, fixture.clubReads);
                assertEquals(0, fixture.profileReads);
            }
            fixture.reset();
            for (long target:List.of(-1L,12345L,OTHER))
                assertThrows(SecurityException.class,()->fixture.rows(MEMBER,ACTION,Map.of("pid",target)));
            assertThrows(SecurityException.class,()->fixture.rows(OWNER,ACTION,Map.of("pid",MEMBER,"opPid",OTHER)));
            var first = fixture.rows(MEMBER,ACTION,Map.of("pageNum",-3,"pid",0));
            assertEquals(fixture.ids(0, 20, MEMBER), first.stream().map(row -> row.get("id")).toList());
            assertEquals(18, fixture.profileReads);
            fixture.reset();
            var partial = fixture.rows(MEMBER, ACTION, Map.of("pageNum", 2));
            assertEquals(0, partial.size());
            assertEquals(0, fixture.profileReads);
        }
        try (Fixture blank = new Fixture(0, true)) {
            assertTrue(blank.rows(OWNER, ACTION, Map.of()).isEmpty());
            assertEquals(0, blank.profileReads);
        }
    }

    @Test void combinedDynamicKeepsItsPreviousApplicationMergeAndOrdering() throws Exception {
        try (Fixture fixture = new Fixture(30, true)) {
            var combined = fixture.rows(MEMBER, "club.CClubDynamic", Map.of("pageNum", 1));
            assertEquals(11, combined.size());
            assertEquals(30, combined.getFirst().get("execType"), "newest application is still before ledger rows");
            assertEquals(22,fixture.profileReads);
            assertTrue(combined.stream().allMatch(r->r.get("pid").equals(MEMBER)));
        }
    }

    // Real in-memory JDBC (no network), capturing actual executions without altering their results.
    static final class Fixture implements AutoCloseable {
        final JdbcDataSource storage = new JdbcDataSource();
        final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
        final ClubDispatchService dispatch;
        final List<JdbcClubService.LedgerState> ledger = new ArrayList<>();
        final int snapshotBytes;
        int clubReads, profileReads, connections;

        Fixture(int count, boolean active) throws Exception {
            storage.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
            for (int i = 0; i < count; i++) {
                // Deliberately not time-sorted: this route uses snapshot encounter order.
                Instant timestamp = NOW.minusSeconds(i % 7);
                ledger.add(new JdbcClubService.LedgerState("entry-" + i, i % 3 == 0 ? MEMBER : OTHER,
                        BigDecimal.valueOf(i % 2 == 0 ? 5 : -13, 1), "test-only", timestamp));
            }
            var members = Map.of(OWNER, "OWNER", MEMBER, "MEMBER", OTHER, "MEMBER");
            var extras = Map.of(MEMBER, new JdbcClubService.MemberExtraState("",
                    false, 0, BigDecimal.valueOf(35,1), BigDecimal.ZERO, BigDecimal.ZERO, 0));
            var app = new JdbcClubService.ApplicationState(MEMBER, "JOIN", "APPROVED", NOW.plusSeconds(30));
            var state = new JdbcClubService.State(CLUB, "无真实数据", active ? "ACTIVE" : "DISSOLVED", members,
                    List.of(), List.of(), List.of(), List.of(), ledger, Map.of(), List.of(app), extras,
                    List.of(), Map.of(), Set.of());
            String raw = json.writeValueAsString(state);
            snapshotBytes = raw.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
            try (var c = storage.getConnection(); var sql = c.createStatement()) {
                sql.execute("CREATE TABLE aoo_club_state(club_id BIGINT PRIMARY KEY, state_json CLOB NOT NULL)");
                sql.execute("CREATE TABLE aoo_account_identity(account_id BIGINT, identity_type VARCHAR(24),"
                        + " status VARCHAR(24), normalized_value VARCHAR(32))");
                sql.execute("CREATE INDEX idx_account_identity_owner ON aoo_account_identity(account_id,status,identity_type)");
                sql.execute("CREATE TABLE player_profile(player_id BIGINT PRIMARY KEY, nickname VARCHAR(32),"
                        + " avatar_asset_id BIGINT, gender_code VARCHAR(16))");
                sql.execute("INSERT INTO aoo_account_identity VALUES (11,'DISPLAY_ID','ACTIVE','311'),(21,'DISPLAY_ID','ACTIVE','321')");
                sql.execute("INSERT INTO player_profile VALUES (11,'圈主样本',NULL,NULL),(21,'成员样本',NULL,NULL)");
                try (var insert = c.prepareStatement("INSERT INTO aoo_club_state VALUES (?,?)")) {
                    insert.setLong(1, CLUB);
                    insert.setString(2, raw);
                    insert.executeUpdate();
                }
            }
            var tracking = proxy(DataSource.class, (method, args) -> {
                Object answer = invoke(storage, method, args);
                if (!method.getName().equals("getConnection")) return answer;
                ++connections;
                return tracked((Connection) answer);
            });
            dispatch = new ClubDispatchService(tracking, json, Clock.fixed(NOW, ZoneOffset.UTC));
        }

        private Connection tracked(Connection real) {
            return proxy(Connection.class, (method, args) -> {
                var answer = invoke(real, method, args);
                if (!method.getName().equals("prepareStatement")) return answer;
                String statement = (String) args[0];
                return proxy(PreparedStatement.class, (call, data) -> {
                    if (call.getName().equals("executeQuery")) {
                        if (statement.startsWith("SELECT state_json")) ++clubReads;
                        else if (statement.contains("FROM aoo_account_identity")) ++profileReads;
                        else throw new AssertionError("Unrecognized read: " + statement);
                    }
                    return invoke(answer, call, data);
                });
            });
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows(long actor, String action, Map<String, Object> fields) {
            return (List<Map<String, Object>>) read(actor, action, fields);
        }

        Object read(long actor, String action, Map<String, Object> fields) {
            var payload = new LinkedHashMap<>(fields);
            payload.put("clubId", CLUB);
            return dispatch.dispatch(actor, "synthetic-test", action, payload);
        }

        List<String> ids(int first, int last, long pid) {
            return ledger.stream().filter(row -> pid <= 0 || row.playerId() == pid)
                    .skip(first).limit(last - first).map(JdbcClubService.LedgerState::businessKey).toList();
        }
        void reset() { clubReads = profileReads = connections = 0; }

        @Override public void close() throws Exception {
            try (var c = storage.getConnection(); var sql = c.createStatement()) { sql.execute("SHUTDOWN"); }
        }
    }

    @FunctionalInterface private interface Invocation { Object apply(Method method, Object[] args) throws Throwable; }

    private static <T> T proxy(Class<T> type, Invocation fn) {
        return type.cast(Proxy.newProxyInstance(ClubCentDynamicPaginationTest.class.getClassLoader(),
                new Class<?>[]{type}, (self, method, args) -> fn.apply(method, args)));
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try { return method.invoke(target, args); }
        catch (InvocationTargetException error) { throw error.getCause(); }
    }
}
