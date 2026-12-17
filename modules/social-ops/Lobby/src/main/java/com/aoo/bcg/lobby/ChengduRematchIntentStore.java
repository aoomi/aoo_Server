package com.aoo.bcg.lobby;

import com.aoo.bcg.hall.http.HallError;
import java.sql.Connection;
import java.sql.SQLException;

/**
 * Staged successor claim. Before attaching a public endpoint, install its
 * schema and the durable seat-reservation/admission/expiry workflow together.
 * In particular, "won" is NOT a room or billing receipt.
 */
final class ChengduRematchIntentStore {
    record Intent(long sourceRoomId, long creatorAccountId, String creatorSessionId, String operationKey) {}
    record Claim(Intent intent, boolean won) {}

    /**
     * Persist the single successor identity before invoking the original
     * idempotent create/billing saga. The source room id, not an individual
     * participant or the authority's recoverable epoch, uniquely owns that
     * operation for this logical room. Caller must already validate the actor
     * using the fenced terminal source reader in this transaction.
     */
    Claim claim(Connection tx, ChengduRematchPolicy.Plan requested) throws SQLException {
        if (tx.getAutoCommit()) throw new IllegalArgumentException("rematch claim requires a transaction");
        long sourceRoomId = requested.sourceRoomId();
        try (var query = tx.prepareStatement("SELECT room_id FROM aoo_hall_room WHERE room_id=? FOR UPDATE")) {
            query.setLong(1, sourceRoomId);
            try (var row = query.executeQuery()) {
                if (!row.next()) throw HallError.conflict("HALL_REMATCH_SOURCE_UNAVAILABLE", "找不到原房间");
            }
        }
        Intent existing = find(tx, sourceRoomId);
        if (existing != null) return new Claim(existing, false);
        try (var statement = tx.prepareStatement("""
                INSERT INTO aoo_hall_chengdu_rematch_intent(source_room_id,creator_account_id,creator_session_id,operation_key)
                VALUES (?,?,?,?)
                """)) {
            statement.setLong(1, sourceRoomId);
            statement.setLong(2, requested.actorAccountId());
            statement.setString(3, requested.actorSessionId());
            statement.setString(4, requested.operationKey());
            if (statement.executeUpdate() != 1) throw new SQLException("rematch successor claim not persisted");
        }
        return new Claim(new Intent(sourceRoomId, requested.actorAccountId(), requested.actorSessionId(), requested.operationKey()), true);
    }

    static Intent find(Connection tx, long sourceRoomId) throws SQLException {
        try (var query = tx.prepareStatement("""
                SELECT creator_account_id,creator_session_id,operation_key FROM aoo_hall_chengdu_rematch_intent
                WHERE source_room_id=? FOR UPDATE
                """)) {
            query.setLong(1, sourceRoomId);
            try (var row = query.executeQuery()) {
                return row.next() ? new Intent(sourceRoomId, row.getLong(1), row.getString(2), row.getString(3)) : null;
            }
        }
    }
}
