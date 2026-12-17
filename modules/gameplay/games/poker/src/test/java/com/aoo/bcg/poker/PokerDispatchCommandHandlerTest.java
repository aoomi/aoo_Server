package com.aoo.bcg.poker;

import com.aoo.bcg.gamespi.GameCommandRequest;
import com.aoo.bcg.gamespi.GameRoomHandle;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class PokerDispatchCommandHandlerTest {
    @Test void canonicalRequestAuthenticatesSeatAndDrivesReadyState() {
        var family = new PaoDeKuaiFamily(PaoDeKuaiConfig.defaults());
        var session = new PokerAuthoritativeSession(9, 20, 4, 7, family);
        var room = new GameRoomHandle(9, 2001, "pdk-v1", session);
        var handler = new PokerDispatchCommandHandler();
        assertThrows(SecurityException.class, () -> handler.handle(room,
                new GameCommandRequest("poker.neijiang2002.dispatch", "wrong-code", 1, 9, 1, "pdk-v1", "20", 0,
                        Map.of("action", "common.room.join_req", "payload", Map.of()))));
        handler.handle(room, request("j", 1, "20", 0, "common.room.join_req", Map.of()));
        handler.handle(room, request("u", 2, "20", 0, "common.room.unready_req", Map.of()));
        assertThrows(IllegalStateException.class,
                () -> handler.handle(room, request("s", 3, "20", 0, "common.room.start_req", Map.of())));
        assertThrows(SecurityException.class,
                () -> handler.handle(room, request("r-bad", 4, "21", 0, "common.room.ready_req", Map.of())));
        var result = handler.handle(room, request("r", 5, "20", 0, "common.room.ready_req", Map.of()));
        assertEquals(session.stateVersion(), result.body().get("stateVersion"));
        assertNotEquals(5L, session.stateVersion(), "stateVersion must not copy the client sequence");
    }

    @Test void ownerDissolvesWaitingRoomAndMemberCannotEscalatePrivileges() {
        var family = new PaoDeKuaiFamily(PaoDeKuaiConfig.defaults());
        var session = new PokerAuthoritativeSession(9, 20, 4, 7, family);
        session.bindPlayerOwner(20,true);
        var room = new GameRoomHandle(9, 2001, "pdk-v1", session);
        var handler = new PokerDispatchCommandHandler();
        handler.handle(room, request("join", 1, "21", 1, "common.room.join_req", Map.of()));
        assertThrows(SecurityException.class, () -> handler.handle(room,
                request("bad", 2, "21", 1, "common.room.dissolve_req", Map.of())));
        var result = handler.handle(room,
                request("owner", 3, "20", 0, "common.room.dissolve_req", Map.of()));
        assertEquals(true, result.body().get("roomTerminal"));
        assertEquals("OWNER_DISSOLVED", result.body().get("roomTerminalReason"));
    }

    @Test void canonicalDissolveRunsThroughPublicRoomCommand() {
        var family = new PaoDeKuaiFamily(PaoDeKuaiConfig.defaults());
        var session = new PokerAuthoritativeSession(9, 20, 4, 7, family);
        session.bindPlayerOwner(20,true);
        var room = new GameRoomHandle(9, 2001, "pdk-v1", session);
        var result = new PokerDispatchCommandHandler().handle(room,
                request("canonical-dissolve", 1, "20", 0, "common.room.dissolve_req", Map.of()));
        assertEquals(true, result.body().get("roomTerminal"));
        assertEquals("OWNER_DISSOLVED", result.body().get("roomTerminalReason"));
    }

    @Test void directCommonRoomApprovalCarriesTerminalMarkerForGatewayCompletion() {
        var family = new PaoDeKuaiFamily(PaoDeKuaiConfig.defaults());
        var session = new PokerAuthoritativeSession(9, 20, 4, 7, family);
        var room = new GameRoomHandle(9, 2001, "pdk-v1", session);
        var handler = new PokerDispatchCommandHandler();
        handler.handle(room, new GameCommandRequest("common.room.join_req", "join", 1, 9, 0,
                "pdk-v1", "21", 1, Map.of()));
        handler.handle(room, new GameCommandRequest("common.room.join_req", "join-22", 2, 9, 0,
                "pdk-v1", "22", 2, Map.of()));
        handler.handle(room, new GameCommandRequest("common.room.join_req", "join-23", 3, 9, 0,
                "pdk-v1", "23", 3, Map.of()));
        handler.handle(room, new GameCommandRequest("common.room.ready_req", "ready-owner", 4, 9, 0,
                "pdk-v1", "20", 0, Map.of()));
        handler.handle(room, new GameCommandRequest("common.room.ready_req", "ready-guest", 5, 9, 0,
                "pdk-v1", "21", 1, Map.of()));
        handler.handle(room, new GameCommandRequest("common.room.ready_req", "ready-22", 6, 9, 0,
                "pdk-v1", "22", 2, Map.of()));
        handler.handle(room, new GameCommandRequest("common.room.ready_req", "ready-23", 7, 9, 0,
                "pdk-v1", "23", 3, Map.of()));
        handler.handle(room, new GameCommandRequest("common.room.dissolve_req", "dissolve", 8, 9, 1,
                "pdk-v1", "20", 0, Map.of()));
        handler.handle(room, new GameCommandRequest("common.room.dissolve_agree_req",
                "agree-21", 9, 9, 1, "pdk-v1", "21", 1, Map.of()));
        handler.handle(room, new GameCommandRequest("common.room.dissolve_agree_req",
                "agree-22", 10, 9, 1, "pdk-v1", "22", 2, Map.of()));
        var approved = handler.handle(room, new GameCommandRequest("common.room.dissolve_agree_req",
                "agree-23", 11, 9, 1, "pdk-v1", "23", 3, Map.of()));

        assertTrue(session.isTerminal());
        assertEquals("DISSOLVED", approved.body().get("phase"));
        assertEquals(true, approved.body().get("roomTerminal"));
        assertEquals("VOTE_APPROVED", approved.body().get("roomTerminalReason"));
    }

    @Test void playerControlsOnlyOwnTrusteeshipAfterRoundStarts() {
        var family = new PaoDeKuaiFamily(PaoDeKuaiConfig.defaults());
        var session = new PokerAuthoritativeSession(9, 20, 4, 7, family);
        var room = new GameRoomHandle(9, 2001, "pdk-v1", session);
        var handler = new PokerDispatchCommandHandler();
        handler.handle(room, request("join", 1, "21", 1, "common.room.join_req", Map.of()));
        handler.handle(room, request("join-2", 2, "22", 2, "common.room.join_req", Map.of()));
        handler.handle(room, request("join-3", 3, "23", 3, "common.room.join_req", Map.of()));
        handler.handle(room, request("ready-0", 4, "20", 0, "common.room.ready_req", Map.of()));
        handler.handle(room, request("ready-1", 5, "21", 1, "common.room.ready_req", Map.of()));
        handler.handle(room, request("ready-2", 6, "22", 2, "common.room.ready_req", Map.of()));
        handler.handle(room, request("ready-3", 7, "23", 3, "common.room.ready_req", Map.of()));
        handler.handle(room, request("trust", 8, "21", 1, "common.room.trusteeship_req", Map.of("trusteeship", true)));
        @SuppressWarnings("unchecked") var seats = (Map<Integer,Object>) session.viewFor(21).get("seats");
        @SuppressWarnings("unchecked") var ownSeat = (Map<String,Object>) seats.get(1);
        assertEquals(true, ownSeat.get("hosting"));
        assertThrows(SecurityException.class, () -> handler.handle(room,
                request("spoof", 9, "20", 1, "common.room.trusteeship_req", Map.of("trusteeship", false))));
        handler.handle(room, request("cancel", 10, "21", 1, "common.room.trusteeship_req", Map.of("trusteeship", false)));
        @SuppressWarnings("unchecked") var updatedSeats = (Map<Integer,Object>) session.viewFor(21).get("seats");
        @SuppressWarnings("unchecked") var updatedOwnSeat = (Map<String,Object>) updatedSeats.get(1);
        assertEquals(false, updatedOwnSeat.get("hosting"));
    }

    @Test void memberLeavesWaitingRoomWithoutClosingIt() {
        var family = new PaoDeKuaiFamily(PaoDeKuaiConfig.defaults());
        var session = new PokerAuthoritativeSession(9, 20, 4, 7, family);
        var room = new GameRoomHandle(9, 2001, "pdk-v1", session);
        var handler = new PokerDispatchCommandHandler();
        handler.handle(room, request("join", 1, "21", 1, "common.room.join_req", Map.of()));
        handler.handle(room, request("leave", 2, "21", 1, "common.room.leave_req", Map.of()));
        @SuppressWarnings("unchecked") var players = (Map<Integer,Long>) session.authoritativeState().get("players");
        assertEquals(Map.of(0, 20L), players);
        assertFalse(session.isTerminal());
    }

    @Test void memberCannotLeaveAfterCardsAreDealt() {
        var family = new PaoDeKuaiFamily(PaoDeKuaiConfig.defaults());
        var session = new PokerAuthoritativeSession(9, 20, 4, 7, family);
        var room = new GameRoomHandle(9, 2001, "pdk-v1", session);
        var handler = new PokerDispatchCommandHandler();
        handler.handle(room, request("join", 1, "21", 1, "common.room.join_req", Map.of()));
        handler.handle(room, request("join-2", 2, "22", 2, "common.room.join_req", Map.of()));
        handler.handle(room, request("join-3", 3, "23", 3, "common.room.join_req", Map.of()));
        handler.handle(room, request("ready-0", 4, "20", 0, "common.room.ready_req", Map.of()));
        handler.handle(room, request("ready-1", 5, "21", 1, "common.room.ready_req", Map.of()));
        handler.handle(room, request("ready-2", 6, "22", 2, "common.room.ready_req", Map.of()));
        handler.handle(room, request("ready-3", 7, "23", 3, "common.room.ready_req", Map.of()));
        assertThrows(IllegalStateException.class, () -> handler.handle(room,
                request("leave", 8, "21", 1, "common.room.leave_req", Map.of())));
    }

    private static GameCommandRequest request(String id, long sequence, String user, int seat,
                                               String action, Map<String,Object> payload) {
        return new GameCommandRequest(action, id, sequence, 9, 1, "pdk-v1", user, seat, payload);
    }
}
