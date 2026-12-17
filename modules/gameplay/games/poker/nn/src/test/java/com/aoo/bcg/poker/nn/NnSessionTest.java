package com.aoo.bcg.poker.nn;

import static org.junit.jupiter.api.Assertions.*;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class NnSessionTest {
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
        "poker.quanguo2998."+action+"_req","manual-"+request,request,room.roomId(),1,
        NnRules.PLAY_VERSION,Long.toString(account),seat,args));
  }

  @Test @SuppressWarnings("unchecked") void splitRejectsInvalidOrRepeatedSelectionWithoutAdvancingState() {
    var session = new NnSession(298008, 8001, 104, NnRules.defaults());
    session.scopeBinding.bind(session.creatorAccount(),8001,true);
    int ownerSeat = sit(session, 8001, "sit0");
    int guestSeat = sit(session, 8002, "sit1");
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
    assertEquals(Set.of(ownerSeat), session.snapshotFor(4001).get("readySeats"));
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
      long oldVersion=restored.stateVersion();
      providerCommand(provider,restoredRoom,4100,ownerSeat,21,"start",Map.of());
      assertEquals(oldVersion+1,restored.stateVersion());
      assertEquals(1,restored.authoritativeState().get("round"));
      assertEquals("ROBBING",restored.authoritativeState().get("phase"));
      var started=restored.authoritativeState();
      assertThrows(IllegalStateException.class,()->providerCommand(provider,restoredRoom,4100,ownerSeat,21,"start",Map.of()));
      assertEquals(started,restored.authoritativeState());
    }
  }

  @Test void onlyOwnerStartsAndDuplicateStartIsRejectedWithoutStateCorruption() {
    var session = new NnSession(298006, 6001, 102, NnRules.defaults());
    session.scopeBinding.bind(session.creatorAccount(),6001,true);
    sit(session, 6001, "sit0"); sit(session, 6002, "sit1");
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
    var gate = new CountDownLatch(1);
    var startFailure = new AtomicReference<Throwable>();
    var sitFailure = new AtomicReference<Throwable>();
    Thread start = Thread.ofVirtual().start(() -> runAfter(gate,
        () -> session.start(7001, "start"), startFailure));
    Thread sit = Thread.ofVirtual().start(() -> runAfter(gate,
        () -> session.sit(7003, "sit2"), sitFailure));
    gate.countDown(); start.join(); sit.join();
    assertEquals("ROBBING", session.phase().name());
    assertTrue(session.players().size() == 2 || session.players().size() == 3);
    assertNull(startFailure.get());
    if (session.players().size() == 2) assertNotNull(sitFailure.get()); else assertNull(sitFailure.get());
  }

  @Test void durableSnapshotRestoresWaitingAndInProgressAuthorityExactly() {
    var waiting = new NnSession(298009, 9001, 105, NnRules.defaults());
    waiting.scopeBinding.bind(waiting.creatorAccount(),9001,true);
    assertEquals(waiting.authoritativeState(), NnSession.restore(waiting.authoritativeState()).authoritativeState());
    int ownerSeat = sit(waiting, 9001, "sit0");
    sit(waiting, 9002, "sit1");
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

  private static int sit(NnSession session, long playerId, String operationId) {
    session.sit(playerId, operationId);
    return (int) session.snapshotFor(playerId).get("viewerSeat");
  }

  private static void runAfter(CountDownLatch gate, Runnable action, AtomicReference<Throwable> failure) {
    try { gate.await(); action.run(); } catch (Throwable error) { failure.set(error); }
  }
}
