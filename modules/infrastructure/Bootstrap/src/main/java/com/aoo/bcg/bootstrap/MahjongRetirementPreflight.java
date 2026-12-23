package com.aoo.bcg.bootstrap;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.Objects;

/** Read-only live-room check before retiring the historical Chengdu provider. */
final class MahjongRetirementPreflight {
    private MahjongRetirementPreflight() { }
    static final class Proof {
        private final String manifestSha256;
        private Proof(String manifestSha256) { this.manifestSha256 = manifestSha256; }
        boolean matches(com.aoo.bcg.gamespi.RuntimeMetadataProjection projection) {
            return projection.trust() == com.aoo.bcg.gamespi.RuntimeMetadataProjection.Trust.SIGNED_CANONICAL
                    && manifestSha256.equals(projection.manifestSha256());
        }
    }

    static Proof requireIfNumbered(DataSource source,
            com.aoo.bcg.gamespi.RuntimeMetadataProjection projection) {
        Objects.requireNonNull(projection, "projection");
        var entries = com.aoo.bcg.gamespi.MahjongIdentity.numberedIdentities().stream().map(id ->
                projection.find(id.gameId(),id.gameCode(),com.aoo.bcg.gamespi.MahjongIdentity.FAMILY,
                        id.playVersion(),com.aoo.bcg.gamespi.MahjongIdentity.REGION))
                .filter(Objects::nonNull).toList();
        if (!entries.isEmpty()) {
            if (projection.trust() != com.aoo.bcg.gamespi.RuntimeMetadataProjection.Trust.SIGNED_CANONICAL) {
                throw new IllegalStateException("CHENGDU_1000_REQUIRES_SIGNED_PUBLICATION");
            }
            try (var connection = source.getConnection()) {
                connection.setAutoCommit(false);
                try {
                    try (var query = connection.prepareStatement("SELECT enabled,projection_sha256 "
                            + "FROM aoo_chengdu1001_opening_fence WHERE id=1 FOR SHARE");
                         var rows = query.executeQuery()) {
                        if (!rows.next() || rows.getInt(1) != 1
                                || !projection.manifestSha256().equals(rows.getString(2))) {
                            throw new IllegalStateException("CHENGDU_1000_RETIREMENT_FENCE_UNVERIFIED");
                        }
                    }
                    if (count(connection, "SELECT COUNT(*) FROM aoo_hall_room WHERE game_id=1001 "
                            + "AND play_version='chengdu1001-v1.0.0' AND state IN ('CREATING','OPEN','PLAYING')") != 0
                            || count(connection, "SELECT COUNT(*) FROM aoo_room_authority_route a "
                            + "JOIN aoo_hall_room h ON h.room_id=a.room_id WHERE h.game_id=1001 "
                            + "AND h.play_version='chengdu1001-v1.0.0' AND a.lifecycle_state='ACTIVE'") != 0
                            || count(connection, "SELECT COUNT(*) FROM aoo_compiled_index_active WHERE game_id=1001 "
                            + "AND region_code='CN-51-01' AND play_version='chengdu1001-v1.0.0'") != 0) {
                        throw new IllegalStateException("CHENGDU_1000_RETIREMENT_PROOF_MISMATCH");
                    }
                    for (var entry : entries) {
                        try (var query=connection.prepareStatement("SELECT COUNT(*) FROM aoo_compiled_index_active WHERE game_id=? "
                                + "AND region_code='CN-51-01' AND play_version=? AND release_id=? AND index_generation=?")) {
                            query.setInt(1,entry.gameId());
                            query.setString(2,entry.playVersion());
                            query.setLong(3,entry.releaseId());
                            query.setLong(4,entry.indexGeneration());
                            try(var rows=query.executeQuery()){
                                if(!rows.next()||rows.getInt(1)!=1)
                                    throw new IllegalStateException("CHENGDU_1000_RETIREMENT_PROOF_MISMATCH");
                            }
                        }
                    }
                    connection.commit();
                } catch (RuntimeException | SQLException error) {
                    connection.rollback();
                    throw error;
                }
            } catch (SQLException error) {
                throw new IllegalStateException("CHENGDU_1000_RETIREMENT_FENCE_CHECK_FAILED", error);
            }
            return new Proof(projection.manifestSha256());
        }
        return null;
    }

    private static long count(java.sql.Connection connection, String sql) throws SQLException {
        try (var query = connection.prepareStatement(sql); var rows = query.executeQuery()) {
            if (!rows.next()) throw new SQLException("missing count row");
            return rows.getLong(1);
        }
    }

    static void requireNoLiveLegacyRooms(DataSource source) {
        Objects.requireNonNull(source, "source");
        try (var connection = source.getConnection();
             var query = connection.prepareStatement("SELECT COUNT(*) FROM aoo_hall_room "
                     + "WHERE game_id=1001 AND play_version='chengdu1001-v1.0.0' "
                     + "AND state IN ('CREATING','OPEN','PLAYING')");
             var rows = query.executeQuery()) {
            if (!rows.next() || rows.getLong(1) != 0) {
                throw new IllegalStateException("CHENGDU_1000_LEGACY_ROOMS_STILL_ACTIVE");
            }
            try (var routes = connection.prepareStatement("SELECT COUNT(*) FROM aoo_room_authority_route a "
                    + "JOIN aoo_hall_room h ON h.room_id=a.room_id "
                    + "WHERE h.game_id=1001 AND h.play_version='chengdu1001-v1.0.0' "
                    + "AND a.lifecycle_state='ACTIVE'");
                 var routeRows = routes.executeQuery()) {
                if (!routeRows.next() || routeRows.getLong(1) != 0) {
                    throw new IllegalStateException("CHENGDU_1000_LEGACY_ROUTES_STILL_ACTIVE");
                }
            }
        } catch (SQLException error) {
            throw new IllegalStateException("CHENGDU_1000_LEGACY_ROOM_CHECK_FAILED", error);
        }
    }
}
