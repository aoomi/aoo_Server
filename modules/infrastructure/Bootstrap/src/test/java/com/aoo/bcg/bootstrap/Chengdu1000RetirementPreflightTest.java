package com.aoo.bcg.bootstrap;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class Chengdu1000RetirementPreflightTest {
    @Test void dissolvedRoomsAllowRetirementButLiveRoomsBlockIt() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        try (var connection = source.getConnection(); var sql = connection.createStatement()) {
            sql.execute("CREATE TABLE aoo_hall_room(room_id BIGINT PRIMARY KEY, game_id INT, play_version VARCHAR(128), state VARCHAR(32))");
            sql.execute("CREATE TABLE aoo_room_authority_route(room_id BIGINT PRIMARY KEY, lifecycle_state VARCHAR(32))");
            sql.execute("INSERT INTO aoo_hall_room VALUES(1,1001,'chengdu1001-v1.0.0','DISSOLVED')");
            sql.execute("INSERT INTO aoo_room_authority_route VALUES(1,'REMOVED')");
            assertDoesNotThrow(() -> Chengdu1000RetirementPreflight.requireNoLiveLegacyRooms(source));
            sql.execute("UPDATE aoo_room_authority_route SET lifecycle_state='ACTIVE' WHERE room_id=1");
            assertThrows(IllegalStateException.class,
                    () -> Chengdu1000RetirementPreflight.requireNoLiveLegacyRooms(source));
            sql.execute("UPDATE aoo_room_authority_route SET lifecycle_state='REMOVED' WHERE room_id=1");
            sql.execute("INSERT INTO aoo_hall_room VALUES(2,1001,'chengdu1001-v1.0.0','PLAYING')");
            assertThrows(IllegalStateException.class,
                    () -> Chengdu1000RetirementPreflight.requireNoLiveLegacyRooms(source));
        }
    }
}
