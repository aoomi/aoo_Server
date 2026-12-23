package com.aoo.bcg.poker;

import com.aoo.bcg.gamespi.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PdkNineStageAcceptanceTest {
    @Test void createJoinReadyDealTurnLegalPlayReconnectAndReplay() {
        verifyOpeningPlay(17L, 1, 412, 2, false);
    }

    @Test void twoAutomaticPassesReturnTheLeadInTheSameCommit() {
        verifyOpeningPlay(0L, 0, 315, 0, true);
    }

    @SuppressWarnings("unchecked")
    private void verifyOpeningPlay(long seed, int first, int card, int next, boolean reset) {
        PdkGameProvider provider = XmlFixture.generic();
        GameRoomHandle initial = provider.roomFactory().create(new RoomCreationContext(
                8001, 10, Map.of("playerCount", 3, "deckMode", "STANDARD_48")));
        // The room factory always generates its own seed. Restore a fixed pre-deal fixture.
        var fixture = new LinkedHashMap<>(initial.requireAuthoritativeSession().authoritativeState());
        fixture.put("seed", seed);
        var room = new GameRoomHandle(8001, 9001, "1.0.0",
                provider.restoreAuthoritativeSession(fixture).orElseThrow());
        GameCommandHandler handler = provider.commandHandler().orElseThrow();
        handler.handle(room, command("join_req", 1, 0, 10, Map.of()));
        handler.handle(room, command("join_req", 2, 1, 20, Map.of()));
        handler.handle(room, command("join_req", 3, 2, 30, Map.of()));
        handler.handle(room, command("ready_req", 4, 0, 10, Map.of()));
        handler.handle(room, command("ready_req", 5, 1, 20, Map.of()));
        handler.handle(room, command("ready_req", 6, 2, 30, Map.of()));

        PokerAuthoritativeSession session = (PokerAuthoritativeSession) room.requireAuthoritativeSession();
        StatePayload replayBase = StatePayload.copyOf(session.authoritativeState());
        int replayOffset = session.recordedEvents().size();
        assertEquals(16, ownCards(session, 10, 0).size());
        int turn = (Integer) session.viewFor(10).get("currentSeat");
        long player = List.of(10L, 20L, 30L).get(turn);
        assertEquals(first, turn);
        assertTrue(ownCards(session, player, turn).contains(card));
        assertEquals(5L, session.stateVersion());
        var response = handler.handle(room, command("play_req", 7, turn, player, Map.of("cards", List.of(card))));
        assertEquals("play_resp", response.msgId());
        assertEquals("pdk-7", response.requestId());
        assertEquals(next, response.body().asMap().get("currentSeat"));
        assertEquals(reset, response.body().asMap().get("trickReset"));
        assertEquals(next, session.viewFor(10).get("currentSeat"));
        assertEquals(6L, session.stateVersion());
        assertEquals(replayOffset + 1, session.recordedEvents().size());
        assertEquals(15, ownCards(session, player, turn).size());
        assertFalse(ownCards(session, player, turn).contains(card));

        Map<String,Object> saved = session.authoritativeState();
        assertEquals(reset ? 2 : 1, ((Number) saved.get("trickId")).intValue());
        var operations = (List<Map<String,Object>>) saved.get("tableOperations");
        assertEquals(reset ? 3 : 1, operations.size());
        for (int i = 0; i < operations.size(); i++) {
            var operation = operations.get(i);
            int seat = (first + i) % 3;
            assertEquals(seat, operation.get("seat"));
            assertEquals(i == 0 ? "play" : "pass", operation.get("action"));
            assertEquals(i == 0 ? List.of(card) : List.of(), operation.get("cards"));
            assertEquals(i == 0 ? "pdk-7" : "pdk-7:auto-pass:" + seat, operation.get("operationId"));
            assertEquals(6L, ((Number) operation.get("stateVersion")).longValue());
            assertEquals(1, ((Number) operation.get("trickId")).intValue());
        }
        var history = (List<Map<String,Object>>) saved.get("playHistory");
        assertEquals(1, history.size());
        assertEquals(first, history.getFirst().get("seat"));
        assertEquals(List.of(card), history.getFirst().get("cards"));
        assertEquals("SINGLE", history.getFirst().get("type"));
        AuthoritativeGameSession restored = provider.restoreAuthoritativeSession(saved).orElseThrow();
        assertEquals(saved, restored.authoritativeState());
        assertEquals(stableView(session.viewFor(20)), stableView(provider.reconnectViewProvider().orElseThrow().buildFor(20,
                new GameRoomHandle(8001, 9001, "1.0.0", restored))));
        assertTrue(restored.invariantViolations().isEmpty());
        StatePayload replayed=provider.eventReplayProvider().orElseThrow().replay(replayBase,
                session.recordedEvents().subList(replayOffset,session.recordedEvents().size()));
        assertEquals(session.authoritativeState(),replayed.asMap());
        assertThrows(IllegalArgumentException.class,()->provider.eventReplayProvider().orElseThrow()
                .replay(StatePayload.copyOf(Map.of("stateVersion",0)),List.of(Map.of("version",2,"after",saved))));
    }

    @Test void serverRulesAndScoringAreRealAndServiceRegistrationIsUnique() {
        PdkGameProvider provider = XmlFixture.generic();
        assertEquals(48, ((PaoDeKuaiFamily) provider.pokerFamily()).profile().deckSize());
        PaoDeKuaiRuleSet rules = ((PaoDeKuaiFamily) provider.pokerFamily()).rules();
        assertEquals(16, rules.config().cardsPerPlayer());
        assertEquals(16, rules.cardsPerPlayer(2));
        assertEquals(16, rules.cardsPerPlayer(2));
        assertEquals("FOUR_WITH_TWO", rules.recognize(List.of(103, 203, 303, 403, 104, 205),
                new PaoDeKuaiContext(false, 8, List.of(103, 203, 303, 403, 104, 205))).type());
        assertEquals(0, ServiceLoader.load(GameProvider.class).stream()
                .filter(item -> item.type() == PdkGameProvider.class).count());

        Map<String,Object> finished = finishedSnapshot(provider);
        AuthoritativeGameSession restored = provider.restoreAuthoritativeSession(finished).orElseThrow();
        SettlementPayload settlement = restored.settlement(1, "1.0.0");
        assertEquals(0L, settlement.scoreDelta().values().stream().mapToLong(Long::longValue).sum());
        assertTrue(settlement.scoreDelta().get(10L) > 0);
        assertTrue(settlement.scoreDelta().get(20L) < 0);
    }

    private static Map<String,Object> finishedSnapshot(PdkGameProvider provider) {
        PaoDeKuaiFamily family = (PaoDeKuaiFamily) provider.pokerFamily();
        Map<String,Object> state = new LinkedHashMap<>();
        state.put("roomId", 8002L); state.put("ownerId", 10L); state.put("seatLimit", 2); state.put("seed", 9L);
        state.put("players", Map.of(0,10L,1,20L)); state.put("readySeats", List.of(0,1));
        state.put("plays", Map.of(0,3,1,1)); state.put("bombs", Map.of(0,1,1,0));
        state.put("ruleVersion", "1.0.0"); state.put("ruleSnapshotKey", family.ruleSnapshotKey());
        state.put("pdkRuleOptions", PdkPublishedRuleOptions.snapshot(
                family.rules().config(), family.profile()));
        state.put("previousWinnerSeat", -1); state.put("initialLeadSeat", 0); state.put("operationDeadline", Map.of());
        state.put("playedCards", List.of(Map.of("type","SINGLE","primaryRank",15,
                "cards",List.of(115))));
        state.put("stateVersion", 8L);
        state.put("state", Map.of("hands", Map.of(0,List.of(),1,List.of(105,106)),
                "currentSeat",0,"previousSeat",0,"passed",List.of(),"finished",true,"winnerSeat",0,
                "previous",Map.of("type","SINGLE","primaryRank",15,"cards",List.of(115))));
        return state;
    }
    @SuppressWarnings("unchecked") private static List<Integer> ownCards(AuthoritativeGameSession session,long player,int seat) {
        Map<Integer,Object> seats=(Map<Integer,Object>)session.viewFor(player).get("seats");
        return (List<Integer>)((Map<String,Object>)seats.get(seat)).get("cards");
    }
    @SuppressWarnings("unchecked")
    private static Map<String,Object> stableView(Object view) {
        Map<String,Object> copy = new LinkedHashMap<>((Map<String,Object>) view);
        copy.remove("serverEpochMillis");
        return copy;
    }
    private static GameCommandRequest command(String id,long sequence,int seat,long player,Map<String,Object> body) {
        return new GameCommandRequest(id,"pdk-"+sequence,sequence,8001,0,"1.0.0",
                String.valueOf(player),seat,body);
    }
}
