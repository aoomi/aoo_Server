package com.aoo.bcg.bootstrap;

import com.aoo.bcg.gamespi.AuthoritativeGameSession;
import com.aoo.bcg.gamespi.CommonRoomPublicSeat;
import com.aoo.bcg.gamespi.CommonRoomPublicView;
import com.aoo.bcg.gamespi.CommonRoomPublicViewProvider;
import com.aoo.bcg.gamespi.GameCommandRequest;
import com.aoo.bcg.gamespi.GameCommandResult;
import com.aoo.bcg.gamespi.RoomOrchestrator;
import com.aoo.bcg.gamespi.SettlementPayload;
import com.aoo.bcg.gamespi.time.OperationDeadline;
import com.aoo.bcg.gamespi.time.OperationDeadlineArbiter;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ReconnectViewerSnapshotTest {
    private static final long OWNER = 101, GUEST = 202;
    private static final RoomOrchestrator.RoomIdentity IDENTITY = new RoomOrchestrator.RoomIdentity(
            54321, "fixture-room-instance", 1001, "chengdu1001", "fixture-v1", 7, 9, 17);

    @Test void onlyTheAuthenticatedSeatViewAndTheSameViewersTypedPublicSeatsAreSerialized() {
        var first = new PublicRoom();
        var firstJson = new ObjectMapper().valueToTree(
                ReconnectViewerSnapshot.project(first, OWNER, IDENTITY, true).asMap());
        assertEquals(OWNER, first.viewer);
        assertEquals(OWNER, first.publicViewer);
        assertEquals("fixture-specific-own-hand-A", firstJson.at("/seats/0/cards/0").textValue());
        assertEquals(0, firstJson.at("/seats/1/cards/0").intValue());
        assertFalse(firstJson.toString().contains("fixture-specific-own-hand-B"));
        assertEquals(0, firstJson.at("/commonRoom/localSeatId").intValue());
        assertEquals(202, firstJson.at("/commonRoom/seats/1/playerId").longValue());
        assertFalse(firstJson.at("/commonRoom/seats/1").has("cards"));
        assertEquals(17L, firstJson.get("stateVersion").longValue());

        var secondJson = new ObjectMapper().valueToTree(
                ReconnectViewerSnapshot.project(first, GUEST, IDENTITY, true).asMap());
        assertEquals(GUEST, first.viewer);
        assertEquals(GUEST, first.publicViewer);
        assertEquals(0, secondJson.at("/seats/0/cards/0").intValue());
        assertEquals("fixture-specific-own-hand-B", secondJson.at("/seats/1/cards/0").textValue());
        assertFalse(secondJson.toString().contains("fixture-specific-own-hand-A"));
        assertEquals(1, secondJson.at("/commonRoom/localSeatId").intValue());
    }

    @Test void optionalPublicProjectionCanBeAbsentButRawAuthorityNeverSuppliesABody() {
        var simple = new RoomFixture();
        simple.override = Map.of("roomId", 54321, "phase", "WAITING");
        var body = ReconnectViewerSnapshot.project(simple, OWNER, IDENTITY, false).asMap();
        assertEquals(Map.of("roomId", 54321, "phase", "WAITING", "stateVersion", 17L), body);
        assertThrows(IllegalStateException.class,
                () -> ReconnectViewerSnapshot.project(simple, OWNER, IDENTITY, true));
        simple.override = Map.of();
        assertThrows(IllegalStateException.class,
                () -> ReconnectViewerSnapshot.project(simple, OWNER, IDENTITY, false));
        assertThrows(SecurityException.class,
                () -> ReconnectViewerSnapshot.project(simple, 0, IDENTITY, false));
    }

    @Test void staleOrMalformedPlayerProjectionCannotReplaceTheDurableVersion() {
        var fixture = new RoomFixture();
        for (Object bad : List.of(16L, 18L, 17.5, "017")) {
            fixture.override = Map.of("stateVersion", bad, "phase", "PLAYING");
            assertThrows(IllegalStateException.class,
                    () -> ReconnectViewerSnapshot.project(fixture, OWNER, IDENTITY, false));
        }
        fixture.override = Map.of("stateVersion", "17", "phase", "PLAYING");
        assertEquals(17L, ReconnectViewerSnapshot.project(fixture, OWNER, IDENTITY, false)
                .asMap().get("stateVersion"));
        fixture.version = 18L;
        assertThrows(IllegalStateException.class,
                () -> ReconnectViewerSnapshot.project(fixture, OWNER, IDENTITY, false));
    }

    @Test void versionChangingDuringProjectionIsRejected() {
        var fixture = new PublicRoom();
        fixture.advanceDuringPublicView = true;
        assertThrows(IllegalStateException.class,
                () -> ReconnectViewerSnapshot.project(fixture, OWNER, IDENTITY, true));
    }

    private static class RoomFixture implements AuthoritativeGameSession {
        long version = 17;
        long viewer;
        Map<String, Object> override;

        @Override public Map<String, Object> viewFor(long accountId) {
            viewer = accountId;
            if (override != null) return override;
            return Map.of("stateVersion", version, "roomId", 54321L, "seats", Map.of(
                0, Map.of("playerId", OWNER, "cards",
                        List.of(accountId == OWNER ? "fixture-specific-own-hand-A" : 0)),
                1, Map.of("playerId", GUEST, "cards",
                        List.of(accountId == GUEST ? "fixture-specific-own-hand-B" : 0))));
        }
        @Override public Map<String, Object> authoritativeState() {
            throw new AssertionError("a viewer projection must not read a persistence-only snapshot");
        }
        @Override public GameCommandResult execute(GameCommandRequest request) {
            throw new AssertionError("reconnect does not execute gameplay");
        }
        @Override public long stateVersion() { return version; }
        @Override public OperationDeadline operationDeadline() { return OperationDeadline.none(); }
        @Override public OperationDeadlineArbiter deadlineArbiter() { return new OperationDeadlineArbiter(); }
        @Override public List<String> invariantViolations() { return List.of(); }
        @Override public SettlementPayload settlement(int round, String playVersion) {
            throw new AssertionError("reconnect does not settle");
        }
    }

    private static final class PublicRoom extends RoomFixture implements CommonRoomPublicViewProvider {
        long publicViewer;
        boolean advanceDuringPublicView;
        @Override public CommonRoomPublicView commonRoomPublicView(long accountId) {
            publicViewer = accountId;
            if (advanceDuringPublicView) version++;
            return new CommonRoomPublicView(2, accountId == OWNER ? 0 : 1, List.of(
                    new CommonRoomPublicSeat(0, true, OWNER, "玩家甲", null, null),
                    new CommonRoomPublicSeat(1, true, GUEST, "玩家乙", null, null)));
        }
    }
}
