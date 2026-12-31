package com.aoo.bcg.poker.cx;

import com.aoo.bcg.gamespi.*;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class CxSettlementLockTest {
    private final CxGameProvider provider = new CxGameProvider(new GameDescriptor(
        2999, CxRules.GAME_CODE, "成都扯旋", GameCategory.POKER, CxRules.FAMILY,
        RegionScope.CITY, "SC", "CD", CxRules.VERSION));

    @ParameterizedTest
    @NullSource
    @ValueSource(strings={"FLOATING","POPUP"})
    void originalLockSurvivesCreationRestoreAndReplay(String mode) {
        Map<String,Object> input = mode == null ? Map.of() : Map.of("settlementPresentation", mode);
        var game = (CxSession) provider.createAuthoritativeSession(new RoomCreationContext(1001, 1, input)).orElseThrow();
        var base = StatePayload.copyOf(game.authoritativeState());
        game.execute(new GameCommandRequest("poker.chengdu2999.sit_req", "reserve", 1, 1001, 0,
            CxRules.VERSION, "1", -1, Map.of("carryScore",0)));
        var saved = game.authoritativeState();
        var restored = provider.restoreAuthoritativeSession(saved).orElseThrow();
        var replay = provider.eventReplayProvider().orElseThrow().replay(base,game.recordedEvents());
        assertEquals(saved, replay.asMap());
        assertEquals(saved, restored.authoritativeState());
        var expected = new java.util.LinkedHashMap<>(CxRules.forCreation(Map.of()).toMap());
        assertFalse(expected.containsKey("settlementPresentation"));
        expected.putAll(input);
        assertEquals(expected, base.asMap().get("rules"));
        assertEquals(expected, saved.get("rules"));
        assertEquals(expected, restored.viewFor(1).get("rules"));
        assertEquals(expected, restored.viewFor(2).get("rules"));
    }

    @Test void invalidLockCannotBecomeADefault() {
        for (Object value : java.util.List.of("popup", "UNKNOWN", 1)) {
            var lock = Map.of("settlementPresentation",value);
            assertThrows(IllegalArgumentException.class, () -> CxRules.forCreation(lock));
            assertThrows(IllegalArgumentException.class, () -> CxRules.restoreFrom(
                Map.of("roomRoundCount",10,"settlementMode","ROOM_ROUNDS","settlementPresentation",value)));
        }
    }
}
