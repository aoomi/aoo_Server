package com.aoo.bcg.poker.cx;

import com.aoo.bcg.gamespi.*;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

final class CxReplayIdentityTest {
    private final CxGameProvider provider = new CxGameProvider(new GameDescriptor(
        2999, CxRules.GAME_CODE, "成都扯旋", GameCategory.POKER, CxRules.FAMILY,
        RegionScope.CITY, "SC", "CD", CxRules.VERSION));
    private final EventReplayProvider replay = provider.eventReplayProvider().orElseThrow();

    private CxSession room(long id) {
        return (CxSession) provider.createAuthoritativeSession(new RoomCreationContext(id, 1, Map.of())).orElseThrow();
    }

    @Test void anotherRoomsRealEventsCannotReplaceTheSnapshot() {
        var base = StatePayload.copyOf(room(1001).authoritativeState());
        var other = room(1002);
        other.execute(new GameCommandRequest("poker.chengdu2999.sit_req", "reserve", 1,
            1002, 0, CxRules.VERSION, "1", -1, Map.of("carryScore", 0)));
        assertFalse(other.recordedEvents().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> replay.replay(base, other.recordedEvents()));
    }

    @ParameterizedTest
    @ValueSource(strings={"gameCode", "playVersion", "roomId"})
    void rejectsIntermediateMismatchEvenWhenTheFinalFrameMatches(String field) {
        var state = room(1001).authoritativeState();
        var base = StatePayload.copyOf(state);
        var after = new LinkedHashMap<>(state);
        after.put(field, field.equals("roomId") ? 1002 : "wrong");
        after.put("stateVersion", 2L);
        var last = new LinkedHashMap<>(state);
        last.put("stateVersion", 3L);
        assertThrows(IllegalArgumentException.class, () -> replay.replay(base, List.of(
            Map.of("version", 2, "after", after), Map.of("version", 3, "after", last))));
    }

    @Test void sparseHistoryAndNumericRoomRepresentationsRemainReadable() {
        var state = room(1001).authoritativeState();
        var base = StatePayload.copyOf(state);
        var last = new LinkedHashMap<>(state);
        last.put("stateVersion", 7L);
        last.put("roomId", "1001");
        var result = replay.replay(base, List.of(
            Map.of("version", 3, "after", Map.of("stateVersion", 3, "roomId", 1001)),
            Map.of("version", 7, "after", last)));
        assertEquals(last, result.asMap());
        assertTrue(provider.restoreAuthoritativeSession(result.asMap()).isPresent());
    }

    @ParameterizedTest
    @ValueSource(strings={"ROOM_ROUNDS", "PLAYER_ROUNDS", "PLAYER_TIME"})
    void midHandReconnectKeepsTheRealSeatAndRejectsForeignActions(String mode) {
        var t = new CxCycleTest();
        t.create(mode, 2);
        t.take(1, 100);
        t.take(2, 100);
        t.deal();
        var base = StatePayload.copyOf(t.game.authoritativeState());
        int seat = (int)t.view(91).get("currentSeat");
        long player = t.seat(1) == seat ? 1 : 2;
        int offset = t.game.recordedEvents().size();
        t.command(player, "bet", Map.of("action", "RAISE", "amount", 5));
        var events = t.game.recordedEvents();
        var result = replay.replay(base, events.subList(offset, events.size()));
        assertEquals(t.game.authoritativeState(), result.asMap());
        var restored = (CxSession)provider.restoreAuthoritativeSession(result.asMap()).orElseThrow();
        var before = restored.authoritativeState();
        for (long id : List.of(1L, 2L, 91L)) {
            for (String key : List.of("viewerSeat", "viewerAvailableScore", "hands", "committed", "phase",
                    "mangoPool", "currentSeat", "players", "scores", "playerSession"))
                assertEquals(t.view(id).get(key), restored.viewFor(id).get(key), key);
        }
        int next = (int)restored.viewFor(91).get("currentSeat");
        assertNotEquals(seat, next);
        assertThrows(IllegalArgumentException.class, () -> restored.execute(new GameCommandRequest(
            "poker.chengdu2999.bet_req", "wrong-seat", 100, 1001, 1, CxRules.VERSION,
            Long.toString(player), next, Map.of("action", "DROP"))));
        assertEquals(before, restored.authoritativeState());
    }
}
