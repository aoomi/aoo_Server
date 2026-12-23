package com.aoo.bcg.lobby;

import com.aoo.bcg.hall.http.HallError;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class MahjongRematchPolicyTest {
    private static final long ROOM = 105026L;
    private static final String VERSION = "mahjong1000-v1.0.0";
    private static final LobbyRoomCreateSaga.Scope CLUB = new LobbyRoomCreateSaga.Scope("CLUB", 33, "shared-template");
    private static final MahjongRematchPolicy.Origin UNION = new MahjongRematchPolicy.Origin(CLUB, 81);
    private static final LobbyRoomCreateSaga.RuleRevision REVISION = new LobbyRoomCreateSaga.RuleRevision("cn-sc-cd", 2, 3, "a".repeat(64));
    private static final MahjongRematchPolicy.Viewer A = new MahjongRematchPolicy.Viewer(100L, "session-a");
    private static final MahjongRematchPolicy.Viewer B = new MahjongRematchPolicy.Viewer(101L, "session-b");
    private static final MahjongRematchPolicy.Viewer SPECTATOR = new MahjongRematchPolicy.Viewer(901L, "spectator");
    private static final Map<String, Object> RULES = Map.of("setCount", 8, "playerNum", 3, "baseScore", 125, "baseScoreScale", 100);
    private static final Instant OPENED = Instant.parse("2026-12-11T08:30:00Z");

    private final Map<String, Object> savedFinal = new HashMap<>(Map.of(
            "roomId", ROOM, "gameId", 1000, "gameCode", "mahjong1000", "roomState", "FINISHED",
            "roomFinished", true, "roundScored", true, "roundNo", 8, "totalRounds", 8,
            "completedRounds", 8, "createRules", RULES));

    MahjongRematchPolicy.Source source(int committedRound) {
        savedFinal.putIfAbsent("players", Map.of("0", A.accountId(), "1", B.accountId(), "2", 102L));
        var original = new LobbyRoomCreateSaga.Command(100, "original-room-op", ROOM, 1000, VERSION,
                REVISION, "3.8.8", 1, RULES, CLUB, Map.of(), "test",
                LobbyRoomCreateSaga.CreationOrigin.CLUB_TEMPLATE_ENTRY, "receipt", true);
        return new MahjongRematchPolicy.Source(original, UNION, Map.copyOf(savedFinal), committedRound,
                Map.of(A.accountId(), A, B.accountId(), B, SPECTATOR.accountId(), SPECTATOR), 13L);
    }

    @Test void allianceTemplateEligibilityAloneCannotAuthorizeNumberedTransfer() {
        assertEquals("HALL_REMATCH_NUMBERED_TRANSFER_NOT_VERIFIED", assertThrows(HallError.class,
                () -> MahjongRematchAuthorityAdapter.requireVerifiedTransfer(source(8))).code());
    }

    @Test void retainsPublishedRulesAndActualClubTemplateAndUnionForOneSourceAttempt() {
        var source = source(8);
        var first = MahjongRematchPolicy.plan(source, A, UNION, REVISION, true);
        var simultaneous = MahjongRematchPolicy.plan(source, B, UNION, REVISION, true);
        assertEquals(first.operationKey(), simultaneous.operationKey());
        assertEquals("mahjong-rematch:105026:13", first.operationKey());
        assertEquals(RULES, first.lockedRules());
        assertEquals(REVISION, first.revision());
        assertEquals(UNION, first.origin());
        assertEquals(LobbyRoomCreateSaga.CreationOrigin.CLUB_TEMPLATE_ENTRY, first.creationOrigin());
        assertEquals(Set.of(B), first.reservedFor()); // no disconnected third account or spectator
        assertEquals(Set.of(A), simultaneous.reservedFor());
    }

    @Test void incompleteOrWrongRoundAndCorruptRosterCannotStartASecondTable() {
        assertEquals("HALL_REMATCH_NOT_SETTLED", assertThrows(HallError.class,
                () -> MahjongRematchPolicy.plan(source(7), A, UNION, REVISION, true)).code());
        savedFinal.put("roomFinished", false);
        assertCode("HALL_REMATCH_NOT_SETTLED", () -> MahjongRematchPolicy.plan(source(8), A, UNION, REVISION, true));
        savedFinal.put("roomFinished", true);
        savedFinal.put("players", Map.of("0", A.accountId(), "1", A.accountId()));
        assertCode("HALL_REMATCH_PARTICIPANT_REQUIRED", () -> MahjongRematchPolicy.plan(source(8), A, UNION, REVISION, true));
    }

    @Test void rejectsChangedDestinationRevisionPermissionAndAnotherSession() {
        var source = source(8);
        var otherTemplate = new MahjongRematchPolicy.Origin(new LobbyRoomCreateSaga.Scope("CLUB", 33, "other"), 81);
        for (var wrong : Set.of(otherTemplate, new MahjongRematchPolicy.Origin(CLUB, 90),
                new MahjongRematchPolicy.Origin(new LobbyRoomCreateSaga.Scope("PERSONAL", 0, ""), 0))) {
            assertCode("HALL_REMATCH_SOURCE_CHANGED", () -> MahjongRematchPolicy.plan(source, A, wrong, REVISION, true));
        }
        var changed = new LobbyRoomCreateSaga.RuleRevision("cn-sc-cd", 2, 4, "b".repeat(64));
        assertCode("HALL_REMATCH_SOURCE_CHANGED", () -> MahjongRematchPolicy.plan(source, A, UNION, changed, true));
        assertEquals("HALL_REMATCH_CREATE_DENIED", assertThrows(HallError.class,
                () -> MahjongRematchPolicy.plan(source, A, UNION, REVISION, false)).code());
        assertCode("HALL_REMATCH_PARTICIPANT_REQUIRED", () -> MahjongRematchPolicy.plan(source, SPECTATOR, UNION, REVISION, true));
        var replaced = new MahjongRematchPolicy.Viewer(A.accountId(), "other-device");
        assertCode("HALL_REMATCH_PARTICIPANT_REQUIRED", () -> MahjongRematchPolicy.plan(source, replaced, UNION, REVISION, true));
    }

    @Test void idleExpiryUsesTheServerWindowAndCannotReleaseAcceptedOrUnresolvedJoins() {
        var slot = MahjongRematchPolicy.reserve(B, ROOM, 205026L, OPENED);
        assertEquals(OPENED.plusSeconds(30), slot.expiresAt());
        assertSame(slot, slot.expire(OPENED.plusSeconds(29)));
        var stamped = slot.expire(OPENED.plusSeconds(30));
        assertEquals(MahjongRematchPolicy.Status.EXPIRED, stamped.status());
        var failure = assertThrows(HallError.class, () -> stamped.beginJoin(B, OPENED.plusSeconds(30)));
        assertEquals("你已退出房间", failure.getMessage());
        assertCode("HALL_REMATCH_RESERVATION_DENIED", () -> slot.beginJoin(A, OPENED));
        var pressed = slot.beginJoin(B, OPENED.plusSeconds(29));
        assertSame(pressed, pressed.beginJoin(B, OPENED.plusSeconds(29)));
        assertSame(pressed, pressed.expire(OPENED.plusSeconds(31)));
        assertCode("HALL_REMATCH_JOIN_MISMATCH", () -> pressed.resolveJoin(B, 305026L, true, OPENED.plusSeconds(31)));
        var accepted = pressed.resolveJoin(B, 205026L, true, OPENED.plusSeconds(31));
        assertEquals(MahjongRematchPolicy.Status.JOINED, accepted.status());
        assertSame(accepted, accepted.expire(OPENED.plusSeconds(60)));
        assertEquals(MahjongRematchPolicy.Status.RESERVED, pressed.resolveJoin(B, 205026L, false, OPENED.plusSeconds(29)).status());
        assertEquals(MahjongRematchPolicy.Status.EXPIRED, pressed.resolveJoin(B, 205026L, false, OPENED.plusSeconds(30)).status());
    }

    private static void assertCode(String expected, org.junit.jupiter.api.function.Executable operation) {
        assertEquals(expected, assertThrows(HallError.class, operation).code());
    }
}
