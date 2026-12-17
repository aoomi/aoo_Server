package com.aoo.bcg.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class AdminPlayerDirectoryTest {
    private JdbcAdminResourceRepository.ConnectionFactory db;
    private JdbcAdminPlayerDirectory players;

    @BeforeEach void schema() throws Exception {
        String local = "jdbc:h2:mem:players_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
        db = () -> DriverManager.getConnection(local);
        players = new JdbcAdminPlayerDirectory(db);
        try (var c = db.open(); var s = c.createStatement()) {
            s.execute("CREATE TABLE aoo_account(account_id BIGINT PRIMARY KEY,guest BOOLEAN NOT NULL,password_hash VARCHAR(80),balance BIGINT)");
            s.execute("CREATE TABLE player_profile(player_id BIGINT PRIMARY KEY,nickname VARCHAR(96),private_note VARCHAR(80))");
            s.execute("""
                    CREATE TABLE aoo_account_identity(identity_id BIGINT PRIMARY KEY, identity_type VARCHAR(24),
                    normalized_value VARCHAR(255), value_hash CHAR(64), status VARCHAR(16), account_id BIGINT,
                    active_value_hash CHAR(64) GENERATED ALWAYS AS (CASE WHEN status='ACTIVE' THEN value_hash ELSE NULL END),
                    UNIQUE(identity_type,active_value_hash))
                    """);
            s.execute("INSERT INTO aoo_account VALUES(13,TRUE,'password-not-projected',599),(14,FALSE,'other-secret',899),(15,FALSE,NULL,2),(16,FALSE,NULL,300)");
            s.execute("INSERT INTO player_profile VALUES(13,'样例玩家','note-not-projected'),(14,'样例%_!·二','note'),(16,'不展示','note')");
        }
        identity(1, "DISPLAY_ID", "600013", "ACTIVE", 13);
        identity(2, "DISPLAY_ID", "600014", "ACTIVE", 14);
        identity(3, "DISPLAY_ID", "600015", "ACTIVE", 15);
        identity(4, "DISPLAY_ID", "600016", "DISABLED", 16);
        identity(5, "PHONE", "synthetic-phone-value", "ACTIVE", 16);
        identity(6, "ALIAS", "synthetic-alias", "ACTIVE", 16);
    }

    @Test void onlyProjectsPublicIdNicknameAndRegistrationStatus() throws Exception {
        var result = players.list(q("displayId=600013"));
        assertEquals(List.of(new JdbcAdminPlayerDirectory.Player("600013", "样例玩家", "GUEST")), result.items());
        var json = new ObjectMapper().valueToTree(result);
        var item = json.path("items").path(0);
        var keys = new java.util.HashSet<String>();
        item.fieldNames().forEachRemaining(keys::add);
        assertEquals(Set.of("displayId", "nickname", "registrationStatus"), keys);
        assertFalse(json.toString().contains("not-projected"));
        assertFalse(json.toString().contains("synthetic-phone"));
        assertTrue(players.list(q("displayId=600016")).items().isEmpty());
        assertEquals("", players.list(q("displayId=600015")).items().getFirst().nickname());
    }

    @Test void nicknamePrefixUsesLiteralWildcardCharactersAndCanCombineWithId() throws Exception {
        assertEquals(List.of("600014", "600013"), ids("nickname=%E6%A0%B7%E4%BE%8B"));
        assertEquals(List.of("600014"), ids("nickname=%E6%A0%B7%E4%BE%8B%25_%21"));
        assertEquals(List.of("600014"), ids("displayId=600014&nickname=%E6%A0%B7%E4%BE%8B"));
        assertTrue(ids("displayId=600015&nickname=%E6%A0%B7%E4%BE%8B").isEmpty());
        assertTrue(ids("nickname=%27+or+1%3D1").isEmpty());
    }

    @Test void boundedPaginationDoesNotReturnSensitiveIdentitiesOrInventATotal() throws Exception {
        var first = players.list(q("page=1&pageSize=2"));
        var second = players.list(q("page=2&pageSize=2"));
        assertTrue(first.hasMore());
        assertEquals(List.of("600015", "600014"), first.items().stream().map(JdbcAdminPlayerDirectory.Player::displayId).toList());
        assertEquals(List.of("600013"), second.items().stream().map(JdbcAdminPlayerDirectory.Player::displayId).toList());
        assertFalse(second.hasMore());
        assertFalse(players.list(q("page=3&pageSize=2")).hasMore());
    }

    @Test void allowlistsInputsAndBoundsQueries() {
        assertEquals(20, q(null).pageSize());
        for (String value : List.of("ip=fixture", "nickname=a&nickname=b", "nickname=%00aa", "nickname=%ZZ",
                "displayId=000001", "displayId=12345", "page=0", "page=1001", "pageSize=51",
                "pageSize=1&pageSize=2", "nickname=" + "x".repeat(97), "nickname=a&"))
            assertThrows(IllegalArgumentException.class, () -> q(value), value);
    }

    @Test void catalogAndScopedAuthorizationDenyAdjacentResourcesAndMutations() {
        var c = new AdminPermissionCatalog();
        var read = c.route("GET", "/api/v2/admin/players").orElseThrow();
        assertEquals("player.read", read.permission());
        assertEquals("scope.GLOBAL.players", read.scopePermission());
        assertEquals(AdminAccessPolicy.Risk.NORMAL, read.risk());
        assertTrue(c.route("POST", "/api/v2/admin/players").isEmpty());
        assertTrue(c.route("GET", "/api/v2/admin/players/600013").isEmpty());
        Set<String> grants = Set.of("player.read", "scope.GLOBAL.players", "appeal.read");
        AdminAuthorizationService auth = (id, permission) -> id == 1 && grants.contains(permission);
        assertTrue(auth.allowed(1, "player.read", "GLOBAL", "players"));
        assertFalse(auth.allowed(2, "player.read", "GLOBAL", "players"));
        assertFalse(auth.allowed(1, "player.read", "GLOBAL", "billing"));
        assertFalse(auth.allowed(1, "appeal.read", "CLUB", "3"));
    }

    private static JdbcAdminPlayerDirectory.Query q(String raw) {
        return JdbcAdminPlayerDirectory.Query.from(raw);
    }

    private List<String> ids(String raw) throws Exception {
        return players.list(q(raw)).items().stream().map(JdbcAdminPlayerDirectory.Player::displayId).toList();
    }

    private void identity(long identityId, String type, String value, String status, long player) throws Exception {
        try (var c = db.open(); var p = c.prepareStatement("""
                INSERT INTO aoo_account_identity(identity_id,identity_type,normalized_value,value_hash,status,account_id)
                VALUES(?,?,?,?,?,?)
                """)) {
            p.setLong(1, identityId);
            p.setString(2, type);
            p.setString(3, value);
            p.setString(4, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))));
            p.setString(5, status);
            p.setLong(6, player);
            p.executeUpdate();
        }
    }
}
