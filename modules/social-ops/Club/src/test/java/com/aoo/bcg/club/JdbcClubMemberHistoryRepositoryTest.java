package com.aoo.bcg.club;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertThrows;

class JdbcClubMemberHistoryRepositoryTest {
    @Test
    void rejectsOrdinaryAndInactiveActorsBeforeLookingUpAnyProfile() throws SQLException {
        JdbcDataSource source = fixture();
        try (var connection = source.getConnection(); var statement = connection.createStatement()) {
            statement.executeUpdate("INSERT INTO aoo_club_member VALUES (1,7,'ACTIVE','MEMBER'),(1,8,'SUSPENDED','OWNER')");
        }
        // The profile tables deliberately do not exist: denial must happen before touching them.
        JdbcClubMemberHistoryRepository history = new JdbcClubMemberHistoryRepository(source);
        assertThrows(SecurityException.class, () -> history.read(7, 1, 9, 0, 1_000, 0, 20));
        assertThrows(SecurityException.class, () -> history.read(8, 1, 9, 0, 1_000, 0, 20));
        assertThrows(SecurityException.class, () -> history.read(9, 1, 9, 0, 1_000, 0, 20));
    }

    @Test
    void enclosesTargetLookupToSameClubAndActiveMembership() throws SQLException {
        JdbcDataSource source = fixture();
        try (var connection = source.getConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE aoo_account_identity(account_id BIGINT, identity_type VARCHAR(32), status VARCHAR(16), "
                    + "normalized_value VARCHAR(32), identity_id BIGINT)");
            statement.execute("CREATE TABLE player_profile(player_id BIGINT, nickname VARCHAR(32))");
            statement.executeUpdate("INSERT INTO aoo_club_member VALUES (1,7,'ACTIVE','ADMIN'),"
                    + "(2,8,'ACTIVE','MEMBER'),(1,9,'LEFT','MEMBER')");
        }
        // No match tables are created: neither unauthorized target can cause a settlement query.
        JdbcClubMemberHistoryRepository history = new JdbcClubMemberHistoryRepository(source);
        assertThrows(SecurityException.class, () -> history.read(7, 1, 8, 0, 1_000, 0, 20));
        assertThrows(SecurityException.class, () -> history.read(7, 1, 9, 0, 1_000, 0, 20));
    }

    private static JdbcDataSource fixture() throws SQLException {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:club_member_history_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        try (var connection = source.getConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE aoo_club_member(club_id BIGINT, player_id BIGINT, member_status VARCHAR(16), "
                    + "member_role VARCHAR(16), PRIMARY KEY(club_id,player_id))");
        }
        return source;
    }
}
