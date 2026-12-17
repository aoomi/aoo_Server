package com.aoo.bcg.lobby;

import com.aoo.bcg.gamespi.RoomBaseScoreEntryValue;
import com.aoo.bcg.gamespi.RoomBaseScoreValue;
import com.aoo.bcg.hall.http.HallError;

import javax.sql.DataSource;
import java.sql.SQLException;

/** Applies one-decimal input policy without changing the existing same-request saga/receipt contract. */
final class RoomBaseScoreCreateInput {
    private RoomBaseScoreCreateInput() {}

    static void requireNewOrOriginalRequest(DataSource source, LobbyRoomCreateSaga.Command command) {
        if (command.creationOrigin() == LobbyRoomCreateSaga.CreationOrigin.CLUB_TEMPLATE_ENTRY
                || !command.rules().containsKey(RoomBaseScore.REQUEST_KEY)) return;
        Object value = command.rules().get(RoomBaseScore.REQUEST_KEY);
        try {
            RoomBaseScoreEntryValue.minorUnits(value);
            return;
        } catch (IllegalArgumentException outsideNewPolicy) {
            try { RoomBaseScoreValue.minorUnits(value); }
            catch (IllegalArgumentException outsideLegacyPolicy) { throw invalid(); }
        }
        // Exemption is only for a real existing request on this same identity; the original
        // normalized hash, not this read, is still what accepts or rejects a replay.
        String byRequest = "SELECT account_id,room_id,game_id,play_version FROM aoo_room_create_saga WHERE request_id=?";
        try (var connection = source.getConnection(); var statement = connection.prepareStatement(byRequest)) {
            statement.setString(1, command.requestId());
            try (var row = statement.executeQuery()) {
                if (!row.next()) throw invalid();
                if (row.getLong(1) != command.accountId() || row.getLong(2) != command.roomId()
                        || row.getLong(3) != command.gameId() || !command.playVersion().equals(row.getString(4))) {
                    throw HallError.conflict("HALL_REQUEST_ID_CONFLICT", "requestId was reused with different input");
                }
            }
        } catch (SQLException error) {
            throw new IllegalStateException("cannot check existing room base score request identity", error);
        }
    }

    private static HallError invalid() {
        return HallError.bad("HALL_RULE_VALUE_INVALID", RoomBaseScoreEntryValue.message());
    }
}
