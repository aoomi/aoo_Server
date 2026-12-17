package com.aoo.bcg.bootstrap;

import com.aoo.bcg.gamespi.*;
import com.aoo.bcg.gamespi.time.OperationDeadline;
import com.aoo.bcg.gamespi.time.OperationDeadlineArbiter;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

final class JdbcRoomRoundStartRecorderTest {
    private static final int GAME = 2999;
    private static final String PLAY = GameIdentityPolicy.currentById(GAME).orElseThrow().playVersion();
    private static final Instant OCCURRED_AT = Instant.parse("2026-12-12T15:59:59.998Z");
    private static final RoomRuntimeIdentity BEFORE = new RoomRuntimeIdentity("native-instance", 3, 5, 8);
    private static final RoomRuntimeIdentity AFTER = new RoomRuntimeIdentity("native-instance", 3, 5, 9);

    @Test void onlyExplicitNativeEvidenceEntersTheTransactionBridge() {
        var first = new RoundStartAuthority.Opening(2, 1, 9, OCCURRED_AT, Optional.of(Set.of(54L, 77L)));
        var result = JdbcRoomRoundStartRecorder.capture(room(new Native(9, Optional.of(first)), PLAY, AFTER), BEFORE).orElseThrow();
        assertEquals(OCCURRED_AT, result.startedAt());
        assertEquals("native-instance", result.roomInstanceId());
        assertEquals(GAME, result.gameId());
        assertEquals(999, result.roomId());
        assertEquals(2, result.seriesOrdinal());
        assertEquals(1, result.roundNo());
        assertEquals(Set.of(54L, 77L), result.playerAccounts().orElseThrow());
    }

    @Test void advancingRoundNumberWithoutADealNeverQueuesAFact() {
        var shapeOnly = new Native(9, Optional.empty());
        assertEquals(7, shapeOnly.authoritativeState().get("roundNo"));
        assertEquals("PLAYING", shapeOnly.authoritativeState().get("phase"));
        assertTrue(JdbcRoomRoundStartRecorder.capture(room(shapeOnly, PLAY, AFTER), BEFORE).isEmpty());
    }

    @Test void rejectsRestoredStaleEvidenceStaleGenerationOrUnpublishedProvider() {
        var first = new RoundStartAuthority.Opening(0, 1, 9, OCCURRED_AT, Optional.empty());
        var nativeDeal = new Native(9, Optional.of(first));
        assertTrue(JdbcRoomRoundStartRecorder.capture(room(nativeDeal, PLAY, AFTER), AFTER).isEmpty());
        assertTrue(JdbcRoomRoundStartRecorder.capture(room(nativeDeal, PLAY, AFTER),
                new RoomRuntimeIdentity("native-instance", 3, 4, 8)).isEmpty());
        assertTrue(JdbcRoomRoundStartRecorder.capture(room(nativeDeal, "not-the-published-release", AFTER), BEFORE).isEmpty());
        assertTrue(JdbcRoomRoundStartRecorder.capture(room(new Native(10, Optional.of(first)), PLAY, AFTER), BEFORE).isEmpty());
    }

    private static GameRoomHandle room(Native nativeSession, String version, RoomRuntimeIdentity identity) {
        return new GameRoomHandle(999, GAME, version, nativeSession, identity);
    }

    private record Native(long stateVersion, Optional<Opening> marker) implements AuthoritativeGameSession, RoundStartAuthority {
        @Override public Optional<Opening> openingAtRevision(long revision) { return marker; }
        @Override public GameCommandResult execute(GameCommandRequest request) { throw new UnsupportedOperationException(); }
        @Override public Map<String, Object> viewFor(long viewerPlayerId) { return Map.of(); }
        @Override public Map<String, Object> authoritativeState() { return Map.of("roundNo", 7, "phase", "PLAYING"); }
        @Override public OperationDeadline operationDeadline() { return OperationDeadline.none(); }
        @Override public OperationDeadlineArbiter deadlineArbiter() { return new OperationDeadlineArbiter(); }
        @Override public List<String> invariantViolations() { return List.of(); }
        @Override public SettlementPayload settlement(int roundNo, String playVersion) { throw new UnsupportedOperationException(); }
    }
}
