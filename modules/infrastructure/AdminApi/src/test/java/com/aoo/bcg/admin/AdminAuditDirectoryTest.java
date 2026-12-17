package com.aoo.bcg.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class AdminAuditDirectoryTest {
    private JdbcAdminAuditDirectory logs;

    @BeforeEach void setup() throws Exception {
        String local = "jdbc:h2:mem:admin_audit_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1";
        JdbcAdminResourceRepository.ConnectionFactory db = () -> DriverManager.getConnection(local);
        try (var c = db.open(); var schema = c.createStatement()) {
            schema.execute("""
                    CREATE TABLE admin_authorization_audit(
                        audit_id BIGINT AUTO_INCREMENT PRIMARY KEY,request_id VARCHAR(128),operator_id BIGINT,
                        permission_code VARCHAR(96),http_method VARCHAR(8),request_path VARCHAR(256),
                        decision VARCHAR(16),occurred_at TIMESTAMP(3))
                    """);
        }
        var audit = new JdbcAdminAuthorizationAudit(db);
        audit.record("synthetic-request-1", 17, "player.read", "GET", "/secret-test-account", true, Instant.parse("2026-12-12T10:00:00Z"));
        audit.record("synthetic-request-2", 21, "identity.manage", "PUT", "/synthetic-private-operator", false, Instant.parse("2026-12-12T11:00:00Z"));
        audit.record("synthetic-request-3", 21, "synthetic-permission-sentinel", "POST", "/192.0.2.1", true, Instant.parse("2026-12-12T11:00:00Z"));
        audit.record("synthetic-request-4", 17, JdbcAdminAuditDirectory.READ, "GET", "/api/v2/admin/audit-logs", true, Instant.parse("2026-12-12T12:00:00Z"));
        audit.record("synthetic-request-5", 17, "club.read", "GET", "/top", true, Instant.parse("2026-12-13T00:00:00Z"));
        logs = new JdbcAdminAuditDirectory(db);
    }

    @Test void projectsOnlySanitizedPermissionDecisionAndTime() throws Exception {
        var result = logs.find(query(""));
        assertEquals(List.of("OTHER", "IDENTITY", "PLAYER"), result.items().stream().map(JdbcAdminAuditDirectory.Entry::area).toList());
        assertEquals("2026-12-12T11:00:00Z", result.items().getFirst().occurredAt());
        var data = new ObjectMapper().valueToTree(result);
        var fields = new java.util.HashSet<String>();
        data.path("items").path(0).fieldNames().forEachRemaining(fields::add);
        assertEquals(Set.of("operatorId", "occurredAt", "method", "area", "decision"), fields);
        assertFalse(data.toString().contains("192.0.2.1"));
        assertFalse(data.toString().contains("synthetic-"));
        assertFalse(data.toString().contains("secret-test-account"));
    }

    @Test void filtersAndPagesWithinDateBounds() throws Exception {
        assertEquals("DENIED", logs.find(query("&operatorId=21&decision=DENIED&method=PUT")).items().getFirst().decision());
        assertTrue(logs.find(query("&operatorId=999")).items().isEmpty());
        var first = logs.find(query("&page=1&pageSize=2"));
        var second = logs.find(query("&page=2&pageSize=2"));
        assertTrue(first.hasMore());
        assertFalse(second.hasMore());
        assertEquals("17", second.items().getFirst().operatorId());
        assertEquals("GET", second.items().getFirst().method());
    }

    @Test void refusesUnboundedQueryOrUnsupportedFields() {
        for (String invalid : List.of("", "from=2026-01-01&to=2026-02-01", "from=2026-02-30&to=2026-03-02", "from=2026-12-13&to=2026-12-12",
                "from=2026-12-12&to=2026-12-12&requestId=anything", "from=2026-12-12&to=2026-12-12&method=OPTIONS"))
            assertThrows(IllegalArgumentException.class, () -> JdbcAdminAuditDirectory.Query.from(invalid), invalid);
        assertThrows(IllegalArgumentException.class, () -> query("&operatorId=-1"));
        assertThrows(IllegalArgumentException.class, () -> query("&page=201"));
        assertThrows(IllegalArgumentException.class, () -> query("&pageSize=51"));
        assertThrows(IllegalArgumentException.class, () -> query("&page=1&page=2"));
    }

    @Test void registersOnlyTheOwnerReadRoute() {
        var catalog = new AdminPermissionCatalog();
        assertEquals(JdbcAdminAuditDirectory.READ, catalog.required("GET", "/api/v2/admin/audit-logs"));
        assertTrue(AdminPermissionCatalog.ownerOnly(JdbcAdminAuditDirectory.READ));
        assertEquals("control.denied", catalog.required("POST", "/api/v2/admin/audit-logs"));
        assertEquals("control.denied", catalog.required("GET", "/api/v2/admin/audit-logs/raw"));
    }

    private JdbcAdminAuditDirectory.Query query(String rest) {
        return JdbcAdminAuditDirectory.Query.from("from=2026-12-12&to=2026-12-12" + rest);
    }
}
