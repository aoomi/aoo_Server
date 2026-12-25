package com.aoo.bcg.poker.cx;

import com.aoo.bcg.gamespi.GameCommandRequest;
import java.util.Map;

final class CxTestTable {
    private CxTestTable() {}

    static void readyAll(CxSession session) {
        var state = session.authoritativeState();
        long room = ((Number) state.get("roomId")).longValue();
        var players = (Map<?, ?>) state.get("players");
        players.forEach((seat, actor) -> session.execute(new GameCommandRequest(
                "poker.chengdu2999.ready_req", "ready-" + actor, session.stateVersion() + 1,
                room, 0, CxRules.VERSION, actor.toString(), ((Number) seat).intValue(), Map.of("ready", true))));
    }
}
