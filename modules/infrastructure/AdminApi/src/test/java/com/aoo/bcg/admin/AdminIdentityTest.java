package com.aoo.bcg.admin;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.sql.DriverManager;
import java.time.Clock;
import java.util.Set;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class AdminIdentityTest {
    JdbcAdminResourceRepository.ConnectionFactory db;
    JdbcAdminIdentity identity;
    JdbcAdminSessionService sessions;

    @BeforeEach void schema() throws Exception {
        // Ephemeral synthetic database: no deployment variables, user records, or network.
        String url = "jdbc:h2:mem:admin_identity_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
        db = () -> DriverManager.getConnection(url);
        identity = new JdbcAdminIdentity(db,Clock.systemUTC(),new AdminPermissionCatalog());
        sessions = new JdbcAdminSessionService(db,Clock.systemUTC());
        try (var c = db.open();var s=c.createStatement()) {
            for (String sql : new String[]{
                    "CREATE TABLE admin_operator_account(operator_id BIGINT PRIMARY KEY,username VARCHAR_IGNORECASE(64) UNIQUE,credential_verifier VARCHAR(512),enabled BOOLEAN,password_changed_at TIMESTAMP)",
                    "CREATE TABLE admin_root_owner(singleton_id TINYINT PRIMARY KEY CHECK(singleton_id=1),operator_id BIGINT UNIQUE REFERENCES admin_operator_account(operator_id),bound_at TIMESTAMP)",
                    "CREATE TABLE admin_browser_session(session_hash VARCHAR(64) PRIMARY KEY,operator_id BIGINT,csrf_hash VARCHAR(64),created_at TIMESTAMP,expires_at TIMESTAMP,last_seen_at TIMESTAMP,revoked_at TIMESTAMP)",
                    "CREATE TABLE admin_role(role_code VARCHAR(64) PRIMARY KEY,display_name VARCHAR(128),enabled BOOLEAN,created_at TIMESTAMP)",
                    "CREATE TABLE admin_managed_role(role_code VARCHAR(64) PRIMARY KEY REFERENCES admin_role(role_code),created_by BIGINT)",
                    "CREATE TABLE admin_role_permission(role_code VARCHAR(64),permission_code VARCHAR(96),granted_at TIMESTAMP,PRIMARY KEY(role_code,permission_code))",
                    "CREATE TABLE admin_operator_role(operator_id BIGINT,role_code VARCHAR(64),enabled BOOLEAN,granted_by BIGINT,granted_at TIMESTAMP,PRIMARY KEY(operator_id,role_code))",
                    "CREATE TABLE admin_operator_permission(operator_id BIGINT,permission_code VARCHAR(96),enabled BOOLEAN)"}) s.execute(sql);
        }
    }

    @Test void ownerIsBoundOnlyOnceAndCannotBeAssignedOrEdited() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> identity.bootstrap("short".toCharArray()));
        identity.bootstrap("synthetic-owner-only-1234".toCharArray());
        long root = root();
        assertTrue(identity.isOwner(root));
        assertFalse(identity.isOwner(root+1));
        assertThrows(SecurityException.class, () -> identity.list(root+1));
        assertThrows(IllegalStateException.class, () -> identity.bootstrap("synthetic-second-owner-1".toCharArray()));
        assertThrows(IllegalArgumentException.class, () -> identity.editAccount(root,root,false,Set.of()));
        assertThrows(IllegalArgumentException.class, () -> identity.resetPassword(root,root,"synthetic-invalid-target-1".toCharArray()));
        assertThrows(IllegalArgumentException.class, () -> identity.createAccount(root,"AOO","synthetic-reserved-name-1".toCharArray(),true,Set.of()));
        assertThrows(IllegalArgumentException.class, () -> identity.saveRole(root,"support","support",Set.of("identity.manage"),true));
        assertTrue(identity.list(root).accounts().getFirst().owner());
        assertFalse(identity.list(root).permissions().stream().anyMatch(p -> p.code().equals(JdbcAdminIdentity.ACCESS)));
        assertTrue(identity.list(root).permissions().stream().anyMatch(p -> p.code().equals("game-profile.activate") && p.risk().equals("HIGH")));
    }

    @Test void roleGrantsReadScopeAndEditsAndPasswordsRevokeSessions() throws Exception {
        identity.bootstrap("synthetic-owner-only-1234".toCharArray());
        long root = root();
        identity.saveRole(root,"desk-support","Desk",Set.of("appeal.read"),true);
        identity.createAccount(root,"synthetic-staff","test-staff-password-1".toCharArray(),true,Set.of("desk-support"));
        var staff = sessions.login("synthetic-staff","test-staff-password-1".toCharArray());
        assertNotNull(staff);
        long id = staff.operatorId();
        assertTrue(sessions.csrfMatches(sessions.authenticate(staff.sessionToken()),staff.csrfToken()));
        assertNull(sessions.login("synthetic-staff","wrong-credentials".toCharArray()));
        assertFalse(identity.isOwner(id));
        var auth = new JdbcAdminAuthorizationService(db);
        assertTrue(auth.allowed(id,"appeal.read","CLUB","11"));
        assertFalse(auth.allowed(id,"appeal.resolve","CLUB","11"));
        assertThrows(SecurityException.class, () -> identity.editAccount(id,id,true,Set.of("desk-support")));
        identity.saveRole(root,"desk-support","Audit",Set.of("game-investigation.read"),false);
        assertNull(sessions.authenticate(staff.sessionToken()));
        assertFalse(auth.allowed(id,"appeal.read","CLUB","11"));
        assertTrue(auth.allowed(id,"game-investigation.read","ROOM","22"));
        var previous = sessions.login("synthetic-staff","test-staff-password-1".toCharArray());
        identity.resetPassword(root,id,"test-staff-password-2".toCharArray());
        assertNull(sessions.authenticate(previous.sessionToken()));
        assertNull(sessions.login("synthetic-staff","test-staff-password-1".toCharArray()));
        var current = sessions.login("synthetic-staff","test-staff-password-2".toCharArray());
        assertNotNull(current);
        identity.editAccount(root,id,false,Set.of());
        assertNull(sessions.authenticate(current.sessionToken()));
        assertNull(sessions.login("synthetic-staff","test-staff-password-2".toCharArray()));
        assertFalse(auth.allowed(id,"game-investigation.read","ROOM","22"));
    }

    @Test void grantingPlayerReadDoesNotAddWildcardGlobalScope() throws Exception {
        identity.bootstrap("synthetic-owner-only-1234".toCharArray());
        long root = root();
        identity.saveRole(root, "player-support", "Players", Set.of("player.read"), true);
        identity.createAccount(root, "fixture-player-support", "synthetic-player-role-12".toCharArray(),
                true, Set.of("player-support"));
        var login = sessions.login("fixture-player-support", "synthetic-player-role-12".toCharArray());
        assertNotNull(login);
        assertTrue(login.permissions().containsAll(Set.of("player.read", "scope.GLOBAL.players")));
        assertFalse(login.permissions().contains("scope.GLOBAL.*"));
        assertTrue(new JdbcAdminAuthorizationService(db).allowed(login.operatorId(), "player.read", "GLOBAL", "players"));
    }

    private long root() {
        var login = sessions.login("aoo","synthetic-owner-only-1234".toCharArray());
        assertNotNull(login);
        return login.operatorId();
    }
}
