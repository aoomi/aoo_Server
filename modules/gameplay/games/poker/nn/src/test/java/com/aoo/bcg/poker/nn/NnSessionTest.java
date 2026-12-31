package com.aoo.bcg.poker.nn;

import static org.junit.jupiter.api.Assertions.*;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class NnSessionTest {
  @Test void automaticNextRoundRestoresDeadlineOnceAndRespectsDisabledTimeout() {
    var game = startedThreePlayerGame();
    while (game.pendingActionSeat() >= 0)
      game.trustedExpiry(game.pendingActionSeat(), "auto-" + game.stateVersion());
    var now = java.time.Instant.ofEpochMilli(1700000000000L);
    for (boolean enabled : List.of(false, true)) {
      var authority = new NnAuthority(NnSession.restore(game.authoritativeState()), NnRules.PLAY_VERSION)
          .withTimeout(enabled ? Map.of("_timeoutTrusteeV1", 1, "operationTimeoutSeconds", 15) : Map.of());
      var rounds = authority.automaticNextRound().orElseThrow();
      var offer = rounds.settledRoundForAutomaticReadiness(now).orElseThrow();
      assertFalse(authority.operationDeadline().open());
      assertEquals(2, rounds.advanceAfterAutomaticReadiness(offer, now).orElseThrow().nextRound());
      var saved = authority.authoritativeState();
      assertTrue(rounds.advanceAfterAutomaticReadiness(offer, now.plusSeconds(5)).isEmpty());
      assertEquals(saved, authority.authoritativeState());
      var rejoined = new NnAuthority(NnSession.restore(saved), NnRules.PLAY_VERSION).withTimeout(saved);
      assertEquals(authority.operationDeadline(), rejoined.operationDeadline());
      assertEquals(enabled, rejoined.operationDeadline().open());
      if (enabled) assertEquals(now.plusSeconds(15), rejoined.operationDeadline().deadline());
      assertFalse(rejoined.tickLifecycle(now.plusSeconds(14)));
      assertEquals(enabled, rejoined.tickLifecycle(now.plusSeconds(15)));
      assertEquals(authority.stateVersion() + (enabled ? 1 : 0), rejoined.stateVersion());
    }
  }

  @Test void allRoomSizesAndLengthsRetainSeatsAndCumulativeScoresAfterRecovery() {
    for (int capacity : List.of(8, 10)) for (int minimum : List.of(2, 4, 6))
      for (int length : List.of(10, 20, 30)) {
        var rules = new NnRules(length, capacity, minimum, NnRules.Mode.CLASSIC, 4, 10,
            NnRules.StandPolicy.EVERYONE_MAY_STAND, true, true);
        var game = new NnSession(298012, 1001, 77, rules);
        game.scopeBinding.bind(game.creatorAccount(), 1001, true);
        for (int i = 0; i < capacity; i++) sit(game, 1001 + i, "sit-" + i);
        readyAll(game);
        game.start(1001, "start");
        var seats = game.players();
        var totals = new java.util.HashMap<Integer, Long>();
        for (int round = 1; round <= length; round++) {
          assertEquals(round, game.round());
          for (int action = 0; action < 3 * capacity - 1; action++)
            game.trustedExpiry(game.pendingActionSeat(), "step-" + game.stateVersion());
          assertEquals(round, game.nativeSettledRound());
          game.lastResult().scoreDelta().forEach((seat, delta) -> totals.merge(seat, delta, Long::sum));
          assertEquals(0L, totals.values().stream().mapToLong(Long::longValue).sum());
          game = NnSession.restore(game.authoritativeState());
          assertEquals(seats, game.players());
          assertEquals(totals, game.snapshotFor(1001).get("totalScores"));
          if (round < length) assertTrue(game.automaticReady(game.nextRoundOffer().orElseThrow()).isPresent());
        }
        assertEquals(NnSession.Phase.FINISHED, game.phase());
        assertTrue(game.nextRoundOffer().isEmpty());
      }
  }

  private static NnSession startedThreePlayerGame() {
    var game = new NnSession(298011, 1001, 77, NnRules.defaults());
    game.scopeBinding.bind(game.creatorAccount(), 1001, true);
    for (long id = 1001; id <= 1003; id++) sit(game, id, "sit-" + id);
    readyAll(game);
    game.start(1001, "start");
    return game;
  }

  @Test void robDecisionCannotBeReplacedWithFreshRequestAfterRestore() {
    var game = startedThreePlayerGame();
    int owner = (int) game.snapshotFor(1001).get("viewerSeat");
    game.rob(owner, 0, "pass");
    var restored = NnSession.restore(game.authoritativeState());
    var before = restored.authoritativeState();
    assertEquals(List.of(), restored.snapshotFor(1001).get("robOptions"));
    assertThrows(IllegalStateException.class, () -> restored.rob(owner, 4, "late-rob"));
    assertEquals(before, restored.authoritativeState());
  }

  @Test @SuppressWarnings("unchecked") void betIsFinalAndOnlyLastPendingSeatTriggersFifthCards() {
    var game = startedThreePlayerGame();
    int owner = (int) game.snapshotFor(1001).get("viewerSeat");
    int first = (int) game.snapshotFor(1002).get("viewerSeat");
    int last = (int) game.snapshotFor(1003).get("viewerSeat");
    game.rob(owner, 4, "owner");
    game.rob(first, 0, "first");
    game.rob(last, 0, "last");
    game.bet(first, 1, "first-bet");
    var restored = NnSession.restore(game.authoritativeState());
    var before = restored.authoritativeState();
    assertEquals(List.of(), restored.snapshotFor(1002).get("betOptions"));
    assertThrows(IllegalStateException.class, () -> restored.bet(first, 2, "late-bet"));
    assertEquals(before, restored.authoritativeState());
    assertEquals(last, restored.pendingActionSeat());
    var four = (Map<Integer,List<Integer>>) restored.snapshotFor(1002).get("hands");
    assertEquals(4, four.get(first).size());
    restored.bet(last, 1, "last-bet");
    var after = NnSession.restore(restored.authoritativeState());
    assertEquals(NnSession.Phase.SPLITTING, after.phase());
    var five = (Map<Integer,List<Integer>>) after.snapshotFor(1002).get("hands");
    assertEquals(5, five.get(first).size());
    assertEquals(four.get(first), five.get(first).subList(0, 4));
    assertTrue(five.get(first).get(4) > 0);
    assertEquals(List.of(0, 0, 0, 0, 0), five.get(last));
  }

  @Test void commonRoomSocialUsesNnOccupiedSeatsAndConfirmedObservers() {
    var session=new NnSession(298222,1001,77,NnRules.defaults());
    session.scopeBinding.bind(session.creatorAccount(),1001,true);
    var authority=new NnAuthority(session,NnRules.PLAY_VERSION);
    int seat=sit(session,1001,"social-seat-owner");
    int peer=sit(session,1002,"social-seat-peer");
    session.observe(1003,"非数字昵称");
    var view=authority.commonRoomPublicView(1001);
    var observerView=authority.commonRoomPublicView(1003);
    assertEquals(seat,view.localSeatId());
    assertEquals(-1,observerView.localSeatId());
    assertEquals(view.asMap(),authority.viewFor(1001).get("commonRoom"));
    var roster=authority.roomSocialRoster(authority.authoritativeState());
    assertEquals(Map.of(seat,1001L,peer,1002L),roster.occupied());
    assertEquals(Set.of(1003L),Set.copyOf(roster.observers()));
    assertTrue(roster.textChatEnabled());
    assertTrue(roster.magicEnabled());
  }

  @Test @SuppressWarnings("unchecked") void twoRealPlayersFinishOneRoundAndCanContinue() {
    var session = new NnSession(298001, 1001, 77, NnRules.defaults());
    session.scopeBinding.bind(session.creatorAccount(),1001,true);
    assertEquals("SPECTATOR", session.snapshotFor(1001).get("viewerStatus"));
    int ownerSeat = sit(session, 1001, "sit-1");
    int guestSeat = sit(session, 1002, "sit-2");
    readyAll(session);
    session.start(1001, "start");
    assertEquals("ROBBING", session.snapshotFor(1001).get("phase"));
    assertEquals(4, ((Map<Integer, List<Integer>>) session.snapshotFor(1001).get("hands")).get(ownerSeat).size());
    session.rob(ownerSeat, 4, "rob-1"); session.rob(guestSeat, 2, "rob-2");
    int banker = (int) session.snapshotFor(1001).get("bankerSeat");
    session.bet(banker == ownerSeat ? guestSeat : ownerSeat, 1, "bet-1");
    Map<Integer, List<Integer>> p1Hands =
        (Map<Integer, List<Integer>>) session.snapshotFor(1001).get("hands");
    Map<Integer, List<Integer>> p2Hands =
        (Map<Integer, List<Integer>>) session.snapshotFor(1002).get("hands");
    assertEquals(5, p1Hands.get(ownerSeat).size());
    session.split(ownerSeat, p1Hands.get(ownerSeat).subList(0, 3), "split-1");
    session.split(guestSeat, p2Hands.get(guestSeat).subList(0, 3), "split-2");
    var settled = session.snapshotFor(1001);
    assertEquals("SETTLEMENT", settled.get("phase"));
    assertFalse(((Map<?, ?>) settled.get("roundSettlement")).isEmpty());
    assertEquals(2, ((Map<?, ?>) settled.get("playerStats")).size());
    assertEquals(List.of(Math.min(ownerSeat, guestSeat), Math.max(ownerSeat, guestSeat)), settled.get("pendingSeats"));
    session.continueNextRound(ownerSeat, "continue-1");
    assertEquals(List.of(guestSeat), session.snapshotFor(1001).get("pendingSeats"));
    session.continueNextRound(guestSeat, "continue-2");
    assertEquals(2, session.snapshotFor(1001).get("round"));
  }

  @Test @SuppressWarnings("unchecked") void publishesOnlyXqpRobAndBetOptions() {
    var session = new NnSession(298005, 5001, 101, NnRules.defaults());
    session.scopeBinding.bind(session.creatorAccount(),5001,true);
    int ownerSeat = sit(session, 5001, "sit0");
    int guestSeat = sit(session, 5002, "sit1");
    readyAll(session);
    session.start(5001, "start");
    assertEquals(List.of(0, 2, 3, 4), session.snapshotFor(5001).get("robOptions"));
    assertThrows(IllegalArgumentException.class, () -> session.rob(ownerSeat, 1, "bad-rob"));
    session.rob(ownerSeat, 4, "rob0"); session.rob(guestSeat, 2, "rob1");
    assertEquals(List.of(1, 2), session.snapshotFor(5002).get("betOptions"));
  }

  @Test void hidesOpponentsCardsAndRejectsDuplicateOperations() {
    var session = new NnSession(298002, 2001, 88, NnRules.defaults());
    session.scopeBinding.bind(session.creatorAccount(),2001,true);
    int ownerSeat = sit(session, 2001, "sit0");
    int guestSeat = sit(session, 2002, "sit1");
    readyAll(session);
    session.start(2001, "start");
    @SuppressWarnings("unchecked") Map<Integer, List<Integer>> visible =
        (Map<Integer, List<Integer>>) session.snapshotFor(2001).get("hands");
    assertTrue(visible.get(guestSeat).stream().allMatch(card -> card == 0));
    session.rob(ownerSeat, 0, "op");
    assertThrows(IllegalStateException.class, () -> session.rob(ownerSeat, 0, "op"));
  }

  @Test @SuppressWarnings("unchecked") void providerExpiryCannotRobBetOrSplitForHumanAndManualChoiceStillWorks() {
    var descriptor = new com.aoo.bcg.gamespi.GameDescriptor(5,NnRules.GAME_CODE,"牛牛",
        com.aoo.bcg.gamespi.GameCategory.POKER,NnRules.FAMILY,com.aoo.bcg.gamespi.RegionScope.NATIONAL,
        "","",NnRules.PLAY_VERSION);
    var provider = new NnPokerFamilyProviderFactory().create(descriptor).orElseThrow();
    var room = provider.roomFactory().create(new com.aoo.bcg.gamespi.RoomCreationContext(298003,3001,Map.of()));
    providerCommand(provider,room,3001,-1,1,"sit",Map.of());
    providerCommand(provider,room,3002,-1,2,"sit",Map.of());
    var authority = room.requireAuthoritativeSession();
    ((com.aoo.bcg.common.room.RoomOwnerBinding)authority).bindPlayerOwner(3001,true);
    int ownerSeat = (int) authority.viewFor(3001).get("viewerSeat");
    int guestSeat = (int) authority.viewFor(3002).get("viewerSeat");
    providerCommand(provider,room,3001,ownerSeat,11,"ready",Map.of("ready",true));
    providerCommand(provider,room,3002,guestSeat,12,"ready",Map.of("ready",true));
    providerCommand(provider,room,3001,ownerSeat,3,"start",Map.of());

    assertEquals("ROBBING",authority.authoritativeState().get("phase"));
    assertExpiryDoesNotChange(provider,room,3001,ownerSeat,4);
    providerCommand(provider,room,3001,ownerSeat,4,"rob",Map.of("multiplier",4));
    providerCommand(provider,room,3002,guestSeat,5,"rob",Map.of("multiplier",0));
    assertEquals("BETTING",authority.authoritativeState().get("phase"));
    assertExpiryDoesNotChange(provider,room,3002,guestSeat,6);
    providerCommand(provider,room,3002,guestSeat,6,"bet",Map.of("multiplier",1));
    assertEquals("SPLITTING",authority.authoritativeState().get("phase"));
    assertExpiryDoesNotChange(provider,room,3001,ownerSeat,7);
    assertExpiryDoesNotChange(provider,room,3002,guestSeat,8);
    var ownerHands = (Map<Integer,List<Integer>>) authority.viewFor(3001).get("hands");
    var guestHands = (Map<Integer,List<Integer>>) authority.viewFor(3002).get("hands");
    providerCommand(provider,room,3001,ownerSeat,7,"split",Map.of("cards",ownerHands.get(ownerSeat).subList(0,3)));
    providerCommand(provider,room,3002,guestSeat,8,"split",Map.of("cards",guestHands.get(guestSeat).subList(0,3)));
    assertEquals("SETTLEMENT",authority.authoritativeState().get("phase"));
  }

  private static void assertExpiryDoesNotChange(com.aoo.bcg.gamespi.GameProvider provider,
      com.aoo.bcg.gamespi.GameRoomHandle room,long account,int seat,int request) {
    var authority=room.requireAuthoritativeSession();
    var before=authority.authoritativeState();
    assertEquals("NN timeout requires manual operation",assertThrows(IllegalStateException.class, () ->
        providerCommand(provider,room,account,seat,request,"timeout",Map.of())).getMessage());
    assertEquals(before,authority.authoritativeState(),"timeout must not change even hidden cards, decisions or operation IDs");
  }

  private static void providerCommand(com.aoo.bcg.gamespi.GameProvider provider,com.aoo.bcg.gamespi.GameRoomHandle room,
      long account,int seat,int request,String action,Map<String,Object> args) {
    provider.commandHandler().orElseThrow().handle(room,new com.aoo.bcg.gamespi.GameCommandRequest(
        "poker.quanguo2998."+action+"_req","manual-"+request,request,room.roomId(),(int) room.requireAuthoritativeSession().authoritativeState().get("round"),
        NnRules.PLAY_VERSION,Long.toString(account),seat,args));
  }

  @Test @SuppressWarnings("unchecked") void splitRejectsInvalidOrRepeatedSelectionWithoutAdvancingState() {
    var session = new NnSession(298008, 8001, 104, NnRules.defaults());
    session.scopeBinding.bind(session.creatorAccount(),8001,true);
    int ownerSeat = sit(session, 8001, "sit0");
    int guestSeat = sit(session, 8002, "sit1");
    readyAll(session);
    session.start(8001, "start");
    session.rob(ownerSeat, 4, "rob0"); session.rob(guestSeat, 0, "rob1");
    session.bet(guestSeat, 1, "bet1");
    Map<Integer, List<Integer>> hands = (Map<Integer, List<Integer>>) session.snapshotFor(8001).get("hands");
    List<Integer> hand = hands.get(ownerSeat);
    long version = session.stateVersion();
    assertThrows(IllegalArgumentException.class, () -> session.split(ownerSeat, hand.subList(0, 2), "short"));
    assertThrows(IllegalArgumentException.class,
        () -> session.split(ownerSeat, List.of(hand.get(0), hand.get(0), hand.get(1)), "duplicate-card"));
    assertThrows(IllegalArgumentException.class,
        () -> session.split(ownerSeat, List.of(hand.get(0), hand.get(1), 999), "foreign-card"));
    assertEquals(version, session.stateVersion());
    session.split(ownerSeat, hand.subList(0, 3), "valid");
    long acceptedVersion = session.stateVersion();
    assertThrows(IllegalArgumentException.class, () -> session.split(ownerSeat, hand.subList(0, 3), "repeat-seat"));
    assertEquals(acceptedVersion, session.stateVersion());
  }

  @Test void sitIsAtomicFailClosedAndReconnectPreservesViewerStatus() {
    var session = new NnSession(298004, 4001, 100, NnRules.defaults());
    session.scopeBinding.bind(session.creatorAccount(),4001,true);
    assertEquals("SPECTATOR", session.snapshotFor(4001).get("viewerStatus"));
    int ownerSeat = sit(session, 4001, "sit-owner");
    assertEquals("SEATED", session.snapshotFor(4001).get("viewerStatus"));
    assertTrue(ownerSeat >= 0 && ownerSeat < (int) session.snapshotFor(4001).get("maxPlayers"));
    assertEquals(ownerSeat, session.snapshotFor(4001).get("viewerSeat"));
    assertEquals(List.of(), session.snapshotFor(4001).get("readySeats"));
    session.setReady(ownerSeat, 4001, true, "owner-ready");
    assertEquals(List.of(ownerSeat), session.snapshotFor(4001).get("readySeats"));
    assertEquals("NN_ALREADY_SEATED", assertThrows(IllegalStateException.class,
        () -> session.sit(4001, "repeat-player")).getMessage());
    assertEquals("SPECTATOR", session.snapshotFor(4002).get("viewerStatus"));
    assertEquals("SEATED", session.snapshotFor(4001).get("viewerStatus"));
    int capacity = (int) session.snapshotFor(4001).get("maxPlayers");
    for (int index = 2; index <= capacity; index++) sit(session, 4000L + index, "sit-" + index);
    long sequence = (long) session.authoritativeState().get("seatRandomSequence");
    assertEquals("NN_SEATS_FULL", assertThrows(IllegalStateException.class,
        () -> session.sit(4999, "full")).getMessage());
    assertEquals(sequence, session.authoritativeState().get("seatRandomSequence"));
  }

  @Test void publishedProviderFullTableStillWaitsAndManualFirstStartCommitsOneVersion() {
    for(int capacity:List.of(8,10)){
      var descriptor=new com.aoo.bcg.gamespi.GameDescriptor(5,NnRules.GAME_CODE,"牛牛",
          com.aoo.bcg.gamespi.GameCategory.POKER,NnRules.FAMILY,com.aoo.bcg.gamespi.RegionScope.NATIONAL,
          "","",NnRules.PLAY_VERSION);
      var provider=new NnPokerFamilyProviderFactory().create(descriptor).orElseThrow();
      var room=provider.roomFactory().create(new com.aoo.bcg.gamespi.RoomCreationContext(298011,4100,
          Map.of("maxPlayers",capacity)));
      var session=room.requireAuthoritativeSession();
      ((com.aoo.bcg.common.room.RoomOwnerBinding)session).bindPlayerOwner(4100,true);
      for(int index=0;index<capacity;index++){
        providerCommand(provider,room,4100L+index,-1,index+1,"sit",Map.of());
        assertEquals("WAITING",session.authoritativeState().get("phase"));
        assertEquals(0,session.authoritativeState().get("round"));
        assertEquals(Map.of(),session.authoritativeState().get("hands"));
      }
      var waiting=session.authoritativeState();
      var restored=provider.restoreAuthoritativeSession(waiting).orElseThrow();
      ((com.aoo.bcg.common.room.RoomOwnerBinding)restored).bindPlayerOwner(4100,true);
      var restoredRoom=new com.aoo.bcg.gamespi.GameRoomHandle(room.roomId(),5,NnRules.PLAY_VERSION,restored);
      int guestSeat=(int)restored.viewFor(4101).get("viewerSeat");
      assertThrows(IllegalStateException.class,()->providerCommand(provider,restoredRoom,4101,guestSeat,20,"start",Map.of()));
      assertEquals(waiting,restored.authoritativeState());
      int ownerSeat=(int)restored.viewFor(4100).get("viewerSeat");
      assertEquals("NN_FIRST_ROUND_NOT_READY",assertThrows(IllegalStateException.class,
          () -> providerCommand(provider,restoredRoom,4100,ownerSeat,21,"start",Map.of())).getMessage());
      assertEquals(waiting,restored.authoritativeState());
      for(int index=0;index<capacity;index++){
        long account=4100L+index;
        int seat=(int)restored.viewFor(account).get("viewerSeat");
        providerCommand(provider,restoredRoom,account,seat,22+index,"ready",Map.of("ready",true));
      }
      long oldVersion=restored.stateVersion();
      providerCommand(provider,restoredRoom,4100,ownerSeat,32,"start",Map.of());
      assertEquals(oldVersion+1,restored.stateVersion());
      assertEquals(1,restored.authoritativeState().get("round"));
      assertEquals("ROBBING",restored.authoritativeState().get("phase"));
      var started=restored.authoritativeState();
      assertThrows(IllegalStateException.class,()->providerCommand(provider,restoredRoom,4100,ownerSeat,32,"start",Map.of()));
      assertEquals(started,restored.authoritativeState());
    }
  }

  @Test void onlyOwnerStartsAndDuplicateStartIsRejectedWithoutStateCorruption() {
    var session = new NnSession(298006, 6001, 102, NnRules.defaults());
    session.scopeBinding.bind(session.creatorAccount(),6001,true);
    sit(session, 6001, "sit0"); sit(session, 6002, "sit1");
    readyAll(session);
    assertEquals("NN_ONLY_OWNER_CAN_START", assertThrows(IllegalStateException.class,
        () -> session.start(6002, "guest-start")).getMessage());
    session.start(6001, "owner-start");
    assertEquals("ROBBING", session.phase().name());
    assertEquals("duplicate NN operationId", assertThrows(IllegalStateException.class,
        () -> session.start(6001, "owner-start")).getMessage());
  }

  @Test void concurrentStartAndSitHaveOneSerializableOutcome() throws Exception {
    var session = new NnSession(298007, 7001, 103, NnRules.defaults());
    session.scopeBinding.bind(session.creatorAccount(),7001,true);
    sit(session, 7001, "sit0"); sit(session, 7002, "sit1");
    readyAll(session);
    var gate = new CountDownLatch(1);
    var startFailure = new AtomicReference<Throwable>();
    var sitFailure = new AtomicReference<Throwable>();
    Thread start = Thread.ofVirtual().start(() -> runAfter(gate,
        () -> session.start(7001, "start"), startFailure));
    Thread sit = Thread.ofVirtual().start(() -> runAfter(gate,
        () -> session.sit(7003, "sit2"), sitFailure));
    gate.countDown(); start.join(); sit.join();
    if (session.players().size() == 2) {
      assertEquals("ROBBING", session.phase().name());
      assertNull(startFailure.get());
      assertEquals("NN_SIT_NOT_ALLOWED", assertInstanceOf(IllegalStateException.class, sitFailure.get()).getMessage());
    } else {
      assertEquals(3, session.players().size());
      assertNull(sitFailure.get());
      assertEquals("NN_FIRST_ROUND_NOT_READY", assertInstanceOf(IllegalStateException.class, startFailure.get()).getMessage());
      assertEquals("WAITING", session.phase().name());
      assertEquals(0, session.round());
      int third = (int) session.snapshotFor(7003).get("viewerSeat");
      session.setReady(third, 7003, true, "third-ready");
      session.start(7001, "retry");
      assertEquals("ROBBING", session.phase().name());
    }
  }

  @Test void durableSnapshotRestoresWaitingAndInProgressAuthorityExactly() {
    var waiting = new NnSession(298009, 9001, 105, NnRules.defaults());
    waiting.scopeBinding.bind(waiting.creatorAccount(),9001,true);
    assertEquals(waiting.authoritativeState(), NnSession.restore(waiting.authoritativeState()).authoritativeState());
    int ownerSeat = sit(waiting, 9001, "sit0");
    sit(waiting, 9002, "sit1");
    readyAll(waiting);
    waiting.start(9001, "start");
    var restored = NnSession.restore(waiting.authoritativeState());
    restored.scopeBinding.bind(restored.creatorAccount(),9001,true);
    assertEquals(waiting.authoritativeState(), restored.authoritativeState());
    waiting.rob(ownerSeat, 4, "rob0"); restored.rob(ownerSeat, 4, "rob0");
    assertEquals(waiting.authoritativeState(), restored.authoritativeState());
    assertEquals(waiting.snapshotFor(9001), restored.snapshotFor(9001));
  }

  @Test void durableSnapshotRejectsUnknownOrIncompleteSchemas() {
    var session = new NnSession(298010, 10001, 106, NnRules.defaults());
    session.scopeBinding.bind(session.creatorAccount(),10001,true);
    var wrong = new java.util.LinkedHashMap<>(session.authoritativeState()); wrong.put("schemaVersion", 4);
    assertEquals("NN_UNSUPPORTED_AUTHORITY_SNAPSHOT",
        assertThrows(IllegalArgumentException.class, () -> NnSession.restore(wrong)).getMessage());
    var incomplete = new java.util.LinkedHashMap<>(session.authoritativeState()); incomplete.remove("rules");
    assertThrows(IllegalArgumentException.class, () -> NnSession.restore(incomplete));
  }

  static void readyAll(NnSession game) {
    game.players().forEach((seat, account) -> game.setReady(seat, account, true, "ready-" + account));
  }

  private static int sit(NnSession session, long playerId, String operationId) {
    session.sit(playerId, operationId);
    return (int) session.snapshotFor(playerId).get("viewerSeat");
  }

  private static void runAfter(CountDownLatch gate, Runnable action, AtomicReference<Throwable> failure) {
    try { gate.await(); action.run(); } catch (Throwable error) { failure.set(error); }
  }
}
