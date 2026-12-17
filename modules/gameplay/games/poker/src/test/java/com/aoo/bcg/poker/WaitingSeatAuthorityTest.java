package com.aoo.bcg.poker;

import com.aoo.bcg.gamespi.GameCommandRequest;
import com.aoo.bcg.gamespi.WaitingSeatAuthority;
import java.util.List;
import java.util.Map;

/** Isolated native-session checks; never connects to the local database. */
final class WaitingSeatAuthorityTest {
  private static final long ROOM = 948321L;
  private static final String VERSION = "pdk-waiting-seat-smoke";

  private static void check(boolean trueCondition, String message) {
    if (!trueCondition) throw new AssertionError(message);
  }

  private static void rejected(Runnable action, String message) {
    try { action.run(); }
    catch (IllegalStateException expected) { return; }
    throw new AssertionError(message);
  }

  private static void command(PokerAuthoritativeSession session, String operation,
                              String requestId, long player, int seat) {
    session.execute(new GameCommandRequest("common.room." + operation + "_req", requestId,
        session.stateVersion() + 1, ROOM, 0, VERSION, Long.toString(player), seat, Map.of()));
  }

  private static PokerAuthoritativeSession room(PaoDeKuaiFamily family) {
    return new PokerAuthoritativeSession(ROOM, 7, 2, 12345, family, 8);
  }

  @org.junit.jupiter.api.Test
  void releaseOnlyWhileWaitingWithoutTransferringOwnership() {
    var config = PaoDeKuaiConfig.defaults();
    List<Integer> deck = List.of(103, 203, 303, 403, 104, 204, 304, 404);
    var profile = new PokerRuleProfile(VERSION, deck.size(), 2, 2,
        PokerRuleProfile.FirstLead.RANDOM, null, 5, 2, false, false,
        true, true, 1, 16, 2, 8, deck);
    var family = new PaoDeKuaiFamily(config, profile);
    var session = room(family);
    WaitingSeatAuthority seats = session;
    check(seats.waitingSeats().get(0) == 7L, "creator should own initial waiting seat");
    rejected(() -> seats.releaseWaitingSeats(Map.of(0, 8L)), "other player must not release creator");
    rejected(() -> seats.releaseWaitingSeats(Map.of(1, 7L)), "wrong seat must be rejected");
    check(session.stateVersion() == 0, "rejected release mutated version");
    command(session, "ready", "ready-owner", 7, 0);
    long before = session.stateVersion();
    seats.releaseWaitingSeats(Map.of(0, 7L));
    check(session.stateVersion() == before + 1, "release must advance version exactly once");
    check(seats.waitingSeats().isEmpty(), "released creator still seated");
    check(((Map<?, ?>) session.authoritativeState().get("players")).isEmpty(),
        "released creator remains in player map");
    check(((Number) session.authoritativeState().get("ownerId")).longValue() == 7,
        "immutable creator changed");
    check(!session.isTerminal(), "waiting room was dissolved");
    rejected(() -> seats.releaseWaitingSeats(Map.of(0, 7L)), "duplicate release must be rejected");
    var restored = PokerAuthoritativeSession.restore(session.authoritativeState(), family);
    check(((WaitingSeatAuthority) restored).waitingSeats().isEmpty(),
        "restored waiting snapshot reseated creator");
    command(restored, "join", "join-successor", 8, 0);
    check(((Map<?, ?>) restored.authoritativeState().get("players")).get(0).equals(8L),
        "successor did not occupy released seat");
    check(((Number) restored.authoritativeState().get("ownerId")).longValue() == 7,
        "successor changed paid creator identity");
    check(restored.invariantViolations().isEmpty(), "native session invariant failure");

    var successor = PokerAuthoritativeSession.restore(restored.authoritativeState(), family);
    successor.releaseWaitingSeats(Map.of(0, 8L));
    check(successor.waitingSeats().isEmpty(), "non-owner was not released");
    command(successor, "join", "return", 7, 0);
    check(successor.waitingSeats().get(0) == 7L, "returning creator could not take vacant seat");
    command(successor, "join", "second-seat", 8, 1);
    rejected(() -> successor.releaseWaitingSeats(Map.of(0, 7L, 1, 9L)), "stale member batch");
    check(successor.waitingSeats().size() == 2, "invalid batch partially applied");
    successor.releaseWaitingSeats(Map.of(0, 7L, 1, 8L));
    check(successor.waitingSeats().isEmpty(), "same-version departures not atomic");
    command(restored, "join", "other", 9, 1);
    command(restored, "ready", "ready-c", 8, 0);
    command(restored, "ready", "ready-d", 9, 1);
    check(((Number) restored.authoritativeState().get("roundNo")).intValue() == 1,
        "unable to deal without original creator");
    var active = room(family);
    command(active, "join", "join-second", 8, 1);
    command(active, "ready", "ready-a", 7, 0);
    command(active, "ready", "ready-b", 8, 1);
    check(((WaitingSeatAuthority) active).waitingSeats().isEmpty(),
        "started round still exposes creator seat release");
    rejected(() -> ((WaitingSeatAuthority) active).releaseWaitingSeats(Map.of(0, 7L)),
        "started round allowed creator release");

  }
}
