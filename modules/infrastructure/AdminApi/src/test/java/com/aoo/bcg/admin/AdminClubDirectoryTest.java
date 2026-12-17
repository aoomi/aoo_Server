package com.aoo.bcg.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.DriverManager;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

public final class AdminClubDirectoryTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private JdbcAdminClubDirectory clubs;

    @BeforeEach void schema() throws Exception {
        String url = "jdbc:h2:mem:clubs_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
        JdbcAdminResourceRepository.ConnectionFactory db = () -> DriverManager.getConnection(url);
        try (var c = db.open(); var sql = c.createStatement()) {
            sql.execute("CREATE ALIAS JSON_EXTRACT FOR 'com.aoo.bcg.admin.AdminClubDirectoryTest.extract'");
            sql.execute("CREATE ALIAS JSON_UNQUOTE FOR 'com.aoo.bcg.admin.AdminClubDirectoryTest.unquote'");
            for (String statement : List.of(
                    "CREATE TABLE aoo_club_state(club_id BIGINT PRIMARY KEY, state_json VARCHAR(9000))",
                    "CREATE TABLE aoo_club_member(club_id BIGINT,player_id BIGINT,member_role VARCHAR(16),member_status VARCHAR(16),profile_payload VARCHAR(240),PRIMARY KEY(club_id,player_id))",
                    "CREATE TABLE aoo_account_identity(identity_id BIGINT PRIMARY KEY, account_id BIGINT, identity_type VARCHAR(24), status VARCHAR(16), normalized_value VARCHAR(255))",
                    "CREATE TABLE player_profile(player_id BIGINT PRIMARY KEY,nickname VARCHAR(96),private_note VARCHAR(120))",
                    "CREATE TABLE aoo_hall_room(room_id BIGINT PRIMARY KEY, game_id BIGINT, state VARCHAR(16), scope_type VARCHAR(16), club_id BIGINT, updated_at TIMESTAMP, rules_json VARCHAR(120), route_endpoint VARCHAR(120))",
                    "CREATE TABLE aoo_game_catalog(game_id BIGINT PRIMARY KEY, display_name VARCHAR(120))",
                    """
                    INSERT INTO aoo_club_state VALUES
                    (100001,'{"name":"样例俱乐部 A","status":"ACTIVE","invites":[{"token":"secret-invite"}],"ledger":[{"sensitive":true}]}'),
                    (100002,'{"name":"样例俱乐部 B","status":"DISSOLVED","settings":{"private":"never read"}}')
                    """,
                    "INSERT INTO aoo_club_member VALUES(100001,7,'OWNER','ACTIVE','secret-private-owner'),(100001,8,'MEMBER','LEFT','secret-left'),(100002,9,'MANAGER','ACTIVE','secret-other'),(100001,10,'MEMBER','SUSPENDED','secret-no-public-id')",
                    "INSERT INTO aoo_account_identity VALUES(1,7,'DISPLAY_ID','ACTIVE','600701'),(2,7,'PHONE','ACTIVE','secret-phone'),(3,7,'DISPLAY_ID','DISABLED','600702'),(4,8,'DISPLAY_ID','ACTIVE','600801'),(5,9,'DISPLAY_ID','ACTIVE','600901')",
                    "INSERT INTO player_profile VALUES(7,'合成圈主','secret-note'),(8,'已离开','removed'),(9,'其他圈','private-note')",
                    "INSERT INTO aoo_game_catalog VALUES(1001,'样例麻将')",
                    """
                    INSERT INTO aoo_hall_room VALUES
                    (500001,1001,'PLAYING','CLUB',100001,CURRENT_TIMESTAMP,'secret-rules','secret-endpoint'),
                    (500002,1001,'OPEN','PERSONAL',100001,CURRENT_TIMESTAMP,'not-a-club','fixture-endpoint'),
                    (500003,1001,'OPEN','CLUB',100002,CURRENT_TIMESTAMP,'other-club','fixture-endpoint'),
                    (500004,1001,'CREATING','CLUB',100001,CURRENT_TIMESTAMP,'incomplete','fixture-endpoint'),
                    (500005,1001,'FINISHED','CLUB',100001,CURRENT_TIMESTAMP,'old-metadata','fixture-endpoint')
                    """)) sql.execute(statement);
        }
        clubs = new JdbcAdminClubDirectory(db);
    }

    @Test void clubNameAndStatusOnlyWithBoundedPagination() throws Exception {
        var exact = clubs.clubs(JdbcAdminClubDirectory.Query.from("clubId=100001", true));
        assertEquals(List.of(new JdbcAdminClubDirectory.Club("100001", "样例俱乐部 A", "ACTIVE")), exact.items());
        var json = JSON.valueToTree(exact).path("items").path(0);
        keys(json, Set.of("clubId", "name", "status"));
        assertFalse(json.toString().contains("secret"));
        assertTrue(clubs.clubs(JdbcAdminClubDirectory.Query.from("page=1&pageSize=1", true)).hasMore());
        assertFalse(clubs.clubs(JdbcAdminClubDirectory.Query.from("page=2&pageSize=1", true)).hasMore());
        assertTrue(clubs.clubs(JdbcAdminClubDirectory.Query.from("clubId=999999", true)).items().isEmpty());
    }

    @Test void membersAreScopedAndOnlyCurrentPublicIdsAreProjected() throws Exception {
        var a = clubs.members(100001, JdbcAdminClubDirectory.Query.from(null, false));
        var b = clubs.members(100002, JdbcAdminClubDirectory.Query.from(null, false));
        assertEquals(List.of(new JdbcAdminClubDirectory.Member("600701", "合成圈主", "OWNER", "ACTIVE")), a.items());
        assertEquals("600901", b.items().getFirst().displayId());
        keys(JSON.valueToTree(a).path("items").path(0), Set.of("displayId", "nickname", "role", "status"));
    }

    @Test void tablesUseHallClubAuthorityAndDoNotExposeRulesOrRouting() throws Exception {
        var result = clubs.tables(100001, JdbcAdminClubDirectory.Query.from(null, false));
        assertEquals(Set.of("500001", "500005"), Set.copyOf(result.items().stream().map(JdbcAdminClubDirectory.Table::roomId).toList()));
        assertTrue(result.items().stream().allMatch(row -> row.gameName().equals("样例麻将")));
        keys(JSON.valueToTree(result).path("items").path(0), Set.of("roomId", "gameId", "gameName", "status"));
        assertTrue(clubs.tables(100002, JdbcAdminClubDirectory.Query.from(null, false)).items().stream()
                .allMatch(row -> row.roomId().equals("500003")));
    }

    @Test void validatedClubScopeCannotReadAnotherClubOrAddedSensitiveFilters() {
        var catalog = new AdminPermissionCatalog();
        var route = catalog.route("GET", "/api/v2/admin/clubs/100001/members").orElseThrow();
        assertEquals("club.read", route.permission());
        assertEquals("CLUB_DIRECTORY", route.targetType());
        assertTrue(catalog.route("POST", "/api/v2/admin/clubs/100001/members").isEmpty());
        assertTrue(catalog.route("GET", "/api/v2/admin/clubs/100001/bots").isEmpty());
        Set<String> grants = Set.of("club.read", "scope.CLUB_DIRECTORY.100001", "appeal.read");
        AdminAuthorizationService scope = (id, permission) -> id == 7 && grants.contains(permission);
        assertTrue(scope.allowed(7, "club.read", route.targetType(), "100001"));
        assertFalse(scope.allowed(7, "club.read", route.targetType(), "100002"));
        assertFalse(scope.allowed(7, "club.read", route.targetType(), "*"));
        assertFalse(scope.allowed(7, "appeal.read", "CLUB", "100001"));
        assertThrows(IllegalArgumentException.class, () -> JdbcAdminClubDirectory.Query.from("clubId=100002", false));
        assertThrows(IllegalArgumentException.class, () -> JdbcAdminClubDirectory.Query.from("clubId=100001&clubId=100002", true));
        assertThrows(IllegalArgumentException.class, () -> JdbcAdminClubDirectory.Query.from("pageSize=51", true));
        assertThrows(IllegalArgumentException.class, () -> JdbcAdminClubDirectory.Query.from("phone=fixture", true));
    }

    // H2 lacks MySQL JSON functions; the simulated functions support only the
    // exact scalar operations used by the production SELECT.
    public static String extract(String json, String path) throws Exception {
        if (!Set.of("$.name", "$.status").contains(path)) throw new IllegalArgumentException("unexpected projection");
        return JSON.readTree(json).path(path.substring(2)).toString();
    }
    public static String unquote(String json) throws Exception { return JSON.readTree(json).asText(); }
    private static void keys(com.fasterxml.jackson.databind.JsonNode item, Set<String> expected) {
        var keys = new java.util.HashSet<String>();item.fieldNames().forEachRemaining(keys::add);
        assertEquals(expected, keys);
    }
}
