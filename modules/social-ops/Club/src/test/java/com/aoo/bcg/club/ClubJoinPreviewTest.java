package com.aoo.bcg.club;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

class ClubJoinPreviewTest {
    private static final long OWNER = 20;
    private static final long AUTHORIZED = 21;
    private static final long APPLICANT = 22;
    private static final long CLUB = 456789;
    private static final String ACTION = "club.CClubJoinPreview";

    @Test void previewReadsOnlyOneActiveCircleAndDoesNotGrantOrRevealPrivateOwnerMedia() throws Exception {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        try (var connection = source.getConnection(); var sql = connection.createStatement()) {
            sql.execute("CREATE TABLE aoo_club_state (club_id BIGINT PRIMARY KEY, state_json CLOB)");
            sql.execute("CREATE TABLE player_profile (player_id BIGINT PRIMARY KEY, avatar_asset_id BIGINT)");
            sql.execute("CREATE TABLE media_asset (id BIGINT PRIMARY KEY, kind VARCHAR(24), state VARCHAR(24))");
            sql.execute("CREATE TABLE media_asset_access (asset_id BIGINT, owner_id BIGINT, PRIMARY KEY(asset_id,owner_id))");
            sql.execute("INSERT INTO player_profile VALUES (20, 987)");
            sql.execute("INSERT INTO media_asset VALUES (987, 'AVATAR', 'READY')");
            sql.execute("INSERT INTO media_asset_access VALUES (987, 21)");
            try (var insert = connection.prepareStatement("INSERT INTO aoo_club_state VALUES (?,?)")) {
                for (long id : new long[]{CLUB, 556789}) {
                    insert.setLong(1, id);
                    insert.setString(2, """
                        {"id":%d,"name":"隔离测试圈","status":"%s","members":{"20":"OWNER"}}
                        """.formatted(id, id == CLUB ? "ACTIVE" : "CLOSED"));
                    insert.executeUpdate();
                }
            }
        }
        var service = new ClubDispatchService(source, new ObjectMapper().findAndRegisterModules(),
                Clock.fixed(Instant.parse("2026-12-13T15:00:00Z"), ZoneOffset.UTC));
        assertThrows(SecurityException.class, () -> service.dispatch(0, "x", ACTION, Map.of("clubSign", "456789")));
        assertEquals(Map.of("clubSign", CLUB, "clubName", "隔离测试圈"),
                service.dispatch(APPLICANT, "r1", ACTION, Map.of("clubSign", "456789")));
        assertEquals(Map.of("clubSign", CLUB, "clubName", "隔离测试圈", "ownerAvatarAssetId", 987L),
                service.dispatch(AUTHORIZED, "r2", ACTION, Map.of("clubSign", "456789")));
        for (Object bad : new Object[] {456789, "45678", "0456789", "4567890", " 456789", "４56789", "556789", "654321"}) {
            assertEquals(Map.of(), service.dispatch(APPLICANT, "bad", ACTION, Map.of("clubSign", bad)));
        }
        for (int attempt = 0; attempt < 25; attempt++)
            service.dispatch(APPLICANT, "x" + attempt, ACTION, Map.of("clubSign", "654321"));
        assertEquals(Map.of(), service.dispatch(APPLICANT, "limited", ACTION, Map.of("clubSign", "456789")));
        try (var connection = source.getConnection(); var sql = connection.createStatement()) {
            try (var rs = sql.executeQuery("SELECT state_json FROM aoo_club_state WHERE club_id=456789")) {
                assertTrue(rs.next());
                assertFalse(rs.getString(1).contains("22"), "read must not add membership/application");
            }
            try (var rs = sql.executeQuery("SELECT COUNT(*) FROM media_asset_access")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1), "read must not grant access");
            }
        }
    }
}
