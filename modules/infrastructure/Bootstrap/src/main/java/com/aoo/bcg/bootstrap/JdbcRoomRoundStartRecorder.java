package com.aoo.bcg.bootstrap;

import com.aoo.bcg.gamespi.GameIdentityPolicy;
import com.aoo.bcg.gamespi.GameRoomHandle;
import com.aoo.bcg.gamespi.RoomRuntimeIdentity;
import com.aoo.bcg.gamespi.RoundStartAuthority;
import com.aoo.bcg.telemetry.JdbcRoundStartFacts;
import com.aoo.bcg.telemetry.RoundStartFact;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;

/** Authority-side bridge, installed only after the schema and native capabilities are separately accepted. */
final class JdbcRoomRoundStartRecorder {
    private final JdbcRoundStartFacts facts;
    JdbcRoomRoundStartRecorder(JdbcRoundStartFacts facts) { this.facts = Objects.requireNonNull(facts); }

    Optional<JdbcRoundStartFacts.AppendResult> stage(Connection transaction, GameRoomHandle room,
                                                    RoomRuntimeIdentity previous) throws SQLException {
        var fact = capture(room, previous);
        if (fact.isEmpty()) return Optional.empty();
        return Optional.of(facts.append(transaction, fact.orElseThrow()));
    }

    static Optional<RoundStartFact> capture(GameRoomHandle room, RoomRuntimeIdentity previous) {
        Objects.requireNonNull(room);
        var after = room.runtimeIdentity();
        if (after == null || !GameIdentityPolicy.isCurrentPublished(room.gameId(), room.playVersion()))
            return Optional.empty();
        var session = room.authoritativeSession().orElse(null);
        if (!(session instanceof RoundStartAuthority provider) || session.stateVersion() != after.stateVersion())
            return Optional.empty();
        return provider.forAuthorityTransition(previous, after)
                .map(opening -> new RoundStartFact(after.roomInstanceId(), room.roomId(), room.gameId(),
                        opening.seriesOrdinal(), opening.roundNo(), opening.startedAt(), opening.playerAccounts()));
    }
}
