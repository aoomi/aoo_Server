package com.aoo.bcg.lobby;

import com.aoo.bcg.hall.http.HallError;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.sql.Connection;
import java.sql.ResultSet;
import java.util.Map;
import java.util.Objects;

import static com.aoo.bcg.lobby.MahjongRematchPolicy.TerminalKind.AUTHORIZED_DISSOLVE;

/** Internal evidence reader only. The caller retains the old-room lock when it records a durable successor intent. */
final class MahjongRematchSourceReader {
    private static final TypeReference<Map<String, Object>> RECORD = new TypeReference<>() {};
    private final ObjectMapper json;

    MahjongRematchSourceReader(ObjectMapper json) {
        this.json = Objects.requireNonNull(json);
    }

    /**
     * For Club rooms, historicalOrigin must be the proven original union mapping,
     * not the current guild membership, a caller-provided number or a default 0.
     * Viewers are already authenticated sessions explicitly present on this summary.
     */
    MahjongRematchPolicy.Source load(Connection tx, long roomId, MahjongRematchPolicy.Origin historicalOrigin,
                                    Map<Long, MahjongRematchPolicy.Viewer> viewers) throws Exception {
        if (roomId < 100000 || roomId > 999999 || tx.getAutoCommit()) throw new IllegalArgumentException("rematch source requires a room transaction");
        var command = RoomCreateConfirmedEvidence.read(tx, roomId, json).orElseThrow(MahjongRematchSourceReader::unavailable);
        var revision = command.ruleRevision();
        if (revision == null || command.gameId() != 1000) throw unavailable();
        try (var query = tx.prepareStatement("""
                SELECT owner_account_id,game_id,play_version,classification_region_code,
                       release_id,index_generation,scope_type,club_id,club_template_code
                FROM aoo_hall_room WHERE room_id=? FOR UPDATE
                """)) {
            query.setLong(1, roomId);
            try (var rows = query.executeQuery()) {
                if (!rows.next() || !sameSource(rows, command)) throw unavailable();
            }
        }
        var origin = historicalOrigin;
        if (!command.scope().club()) origin = new MahjongRematchPolicy.Origin(command.scope(), 0);
        if (origin == null || !origin.scope().equals(command.scope())) throw unavailable();

        Map<String, Object> authority;
        long epoch, fence;
        try (var query = tx.prepareStatement("""
                SELECT s.state_payload,r.lifecycle_epoch,r.fencing_token,l.immutable_rules
                FROM aoo_room_snapshot s
                JOIN aoo_room_runtime_identity_authority r ON r.room_id=s.room_id
                     AND r.fencing_token=s.fencing_token AND r.state_version=s.state_version
                JOIN aoo_room_rule_lock l ON l.room_id=s.room_id AND l.game_id=s.game_id
                     AND l.play_version=s.play_version AND l.release_id=s.release_id
                     AND l.rule_hash=s.rule_content_hash AND l.component_hash=s.component_content_hash
                WHERE s.room_id=? AND s.game_id=? AND s.play_version=? AND s.release_id=?
                      AND l.region_code=? AND l.index_generation=? AND l.source_hash=?
                      AND r.lifecycle_epoch>0 AND r.fencing_token>0
                """)) {
            query.setLong(1, roomId);
            query.setLong(2, command.gameId());
            query.setString(3, command.playVersion());
            query.setLong(4, revision.releaseId());
            query.setString(5, revision.classificationRegionCode());
            query.setLong(6, revision.indexGeneration());
            query.setString(7, revision.sourceHash());
            try (var rows = query.executeQuery()) {
                if (!rows.next()) throw unavailable();
                var locked=Map.copyOf(json.readValue(rows.getString("immutable_rules"),RECORD));
                if (command.rules().size() != locked.size()
                        || !RoomCreateConfirmedEvidence.sameRuleValues(command.rules(),locked)) throw unavailable();
                authority = Map.copyOf(json.readValue(rows.getString("state_payload"), RECORD));
                epoch = rows.getLong("lifecycle_epoch");
                fence = rows.getLong("fencing_token");
            }
        }
        if (authority.get("mahjongAuthority") instanceof Map<?, ?> nativeState
                && Boolean.TRUE.equals(nativeState.get("referenceTerminal"))) {
            int completed = MahjongRematchPolicy.dissolvedCompletedRounds(command, authority);
            if (completed < 0 || !removedByAuthority(tx, command, fence)) throw unavailable();
            requireCommittedRounds(tx, command, completed);
            return new MahjongRematchPolicy.Source(command, origin, authority, completed,
                    Map.copyOf(viewers), epoch, AUTHORIZED_DISSOLVE);
        }
        if (!(authority.get("roundNo") instanceof Integer round) || round <= 0) throw unavailable();
        if (!command.scope().club()) {
            // A personal summary is visible before the expiry worker retires the route.
            // Require the same final hand, complete ledger and generation in either state.
            if (!"SETTLED".equals(authority.get("phase")) || Boolean.TRUE.equals(authority.get("dissolved"))
                    || !round.equals(command.rules().get("setCount"))
                    || !(authority.get("mahjongAuthority") instanceof Map<?,?> table)
                    || !command.playVersion().equals(table.get("playVersion"))
                    || !Objects.equals(table.get("players"),authority.get("players"))
                    || !(table.get("state") instanceof Map<?,?> hand) || !Boolean.TRUE.equals(hand.get("finished")))
                throw unavailable();
            try (var q=tx.prepareStatement("""
                    SELECT 1 FROM aoo_hall_room h JOIN aoo_room_authority_route a
                      ON a.room_id=h.room_id AND a.game_id=h.game_id AND a.play_version=h.play_version
                    WHERE h.room_id=? AND a.fencing_token=? AND
                      ((h.state IN ('OPEN','PLAYING') AND a.lifecycle_state='ACTIVE')
                        OR (h.state='FINISHED' AND a.lifecycle_state='REMOVED'))
                    """)) {
                q.setLong(1,roomId); q.setLong(2,fence);
                try(var row=q.executeQuery()){if(!row.next())throw unavailable();}
            }
            requireCommittedRounds(tx,command,round);
            var source=new MahjongRematchPolicy.Source(command,origin,authority,round,Map.copyOf(viewers),epoch);
            MahjongRematchPolicy.verifiedTerminalAccounts(source);
            return source;
        }
        try (var query = tx.prepareStatement("""
                SELECT 1 FROM aoo_settlement
                WHERE business_id=? AND room_id=? AND round_no=? AND settlement_version=?
                """)) {
            query.setString(1, "round:" + roomId + ':' + round + ':' + command.playVersion());
            query.setLong(2, roomId);
            query.setInt(3, round);
            query.setString(4, command.playVersion());
            try (var rows = query.executeQuery()) {
                if (!rows.next()) throw unavailable();
            }
        }
        return new MahjongRematchPolicy.Source(command, origin, authority, round, Map.copyOf(viewers), epoch);
    }

    // The same locked Hall room was closed and Gateway completed removal under this snapshot fence.
    // Neither observation alone authorizes a rematch: stale routes and ordinary cleanup are not enough.
    private static boolean removedByAuthority(Connection tx, LobbyRoomCreateSaga.Command command,
                                               long fence) throws Exception {
        try (var query = tx.prepareStatement("""
                SELECT 1 FROM aoo_hall_room h
                JOIN aoo_room_authority_route a ON a.room_id=h.room_id
                     AND a.game_id=h.game_id AND a.play_version=h.play_version
                WHERE h.room_id=? AND h.state='DISSOLVED'
                      AND a.lifecycle_state='REMOVED' AND a.fencing_token=?
                """)) {
            query.setLong(1, command.roomId());
            query.setLong(2, fence);
            try (var rows = query.executeQuery()) { return rows.next(); }
        }
    }

    private static void requireCommittedRounds(Connection tx, LobbyRoomCreateSaga.Command command,
                                                     int completed) throws Exception {
        try (var query = tx.prepareStatement("""
                SELECT business_id,round_no,settlement_version FROM aoo_settlement
                WHERE room_id=? ORDER BY round_no
                """)) {
            query.setLong(1, command.roomId());
            try (var rows = query.executeQuery()) {
                int expected = 1;
                while (rows.next()) {
                    String id = "round:" + command.roomId() + ':' + expected + ':' + command.playVersion();
                    if (expected > completed || rows.getInt("round_no") != expected
                            || !id.equals(rows.getString("business_id"))
                            || !command.playVersion().equals(rows.getString("settlement_version"))) throw unavailable();
                    expected++;
                }
                if (expected - 1 != completed) throw unavailable();
            }
        }
    }

    private static boolean sameSource(ResultSet row, LobbyRoomCreateSaga.Command command) throws Exception {
        var revision = command.ruleRevision();
        var scope = command.scope();
        return row.getLong("owner_account_id") == command.accountId()
                && row.getInt("game_id") == command.gameId()
                && command.playVersion().equals(row.getString("play_version"))
                && revision.classificationRegionCode().equals(row.getString("classification_region_code"))
                && revision.releaseId() == row.getLong("release_id")
                && revision.indexGeneration() == row.getLong("index_generation")
                && scope.type().equals(row.getString("scope_type"))
                && (scope.club()
                    ? scope.clubId() == row.getLong("club_id") && scope.templateCode().equals(row.getString("club_template_code"))
                    : row.getObject("club_id") == null && row.getString("club_template_code") == null);
    }

    private static HallError unavailable() {
        return HallError.conflict("HALL_REMATCH_SOURCE_UNAVAILABLE", "原房间终局、规则或来源未获确认");
    }
}
