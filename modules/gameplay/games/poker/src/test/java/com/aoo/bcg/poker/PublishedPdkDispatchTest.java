package com.aoo.bcg.poker;

import com.aoo.bcg.gamespi.GameCommandRequest;
import com.aoo.bcg.gamespi.GameRoomHandle;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class PublishedPdkDispatchTest {
    @Test void unreadyMustNotBecomeReady() {
        var handler = new PokerDispatchCommandHandler();
        for (var game : Map.of(2001, "chengdu2001", 2003, "liangshan2003").entrySet()) {
            var provider = XmlFixture.provider(game.getValue());
            var file = game.getKey() == 2001 ? "chengdu2001-enabled" : "liangshan2003-plain";
            var session = (PokerAuthoritativeSession) provider.create(XmlFixture.load(file, 9, 20));
            assertTrue(session.usesFrozenWaitingRoster());
            var snapshot = new java.util.LinkedHashMap<>(session.authoritativeState());
            snapshot.remove("undealtCards");
            assertThrows(IllegalStateException.class, () -> provider.restore(snapshot));
            var room = new GameRoomHandle(9, game.getKey(), "pdk-v1", session);
            String channel = "poker." + game.getValue() + ".dispatch";
            for (String old : new String[]{"njpdk.CNJPDKUnReadyRoom", "njpdk.CNJPDKReadyRoom", "old.OpCard"}) {
                assertThrows(IllegalArgumentException.class, () -> handler.handle(room,
                    new GameCommandRequest(channel, "old", 1, 9, 0, "pdk-v1", "20", 0,
                        Map.of("action", old, "payload", Map.of()))));
                assertEquals(0, session.stateVersion());
            }
            for (String action : new String[]{"ready", "unready", "njpdk.CNJPDKUnReadyRoom"}) {
                assertThrows(IllegalArgumentException.class, () -> handler.handle(room,
                    new GameCommandRequest("common.room.dispatch", "alias", 1, 9, 0, "pdk-v1", "20", 0,
                        Map.of("action", action, "payload", Map.of()))));
                assertEquals(0, session.stateVersion());
            }
            handler.handle(room, new GameCommandRequest("common.room.dispatch", "chat", 1, 9, 0, "pdk-v1", "20", 0,
                Map.of("action", "quick_text", "quickId", 1)));
            assertEquals(0, session.stateVersion());
            handler.handle(room, new GameCommandRequest("common.room.ready_req", "r", 2, 9, 0, "pdk-v1", "20", 0, Map.of()));
            assertEquals(1, session.stateVersion());
            handler.handle(room, new GameCommandRequest("common.room.unready_req", "u", 3, 9, 0, "pdk-v1", "20", 0, Map.of()));
            assertTrue(((java.util.Collection<?>)session.authoritativeState().get("readySeats")).isEmpty());
        }
    }
}
