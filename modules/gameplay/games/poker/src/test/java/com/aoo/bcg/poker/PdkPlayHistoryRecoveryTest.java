package com.aoo.bcg.poker;

import com.aoo.bcg.gamespi.*;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class PdkPlayHistoryRecoveryTest {
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final TypeReference<Map<String,Object>> SNAPSHOT = new TypeReference<>() {};
  private static final long ROOM = 924829L, OWNER = 11L;

  @TempDir Path temporary;

  @Test void chengduRetainsDistinctTimesThroughResumeAndSettlement() throws Exception {
    verify(2001, "chengdu", Map.of("playerCount", 2, "roundCount", 8, "deckMode", "CUT_40"));
  }

  @Test void liangshanRetainsDistinctTimesThroughResumeAndSettlement() throws Exception {
    verify(2003, "liangshan", Map.of("playerCount", 2, "roundCount", 8, "dealCardCount", 8,
        "operationTime", 15));
  }

  private void verify(int game, String city, Map<String,Object> rules) throws Exception {
    String version = city + game + "-v1.0.0";
    var provider = PokerCatalogRuntimeRegistry.providerFor(new GameDescriptor(game, city + game,
        city, GameCategory.POKER, PaoDeKuaiFamily.CODE, RegionScope.CITY, "sichuan", city, version))
        .orElseThrow();
    var initial = provider.roomFactory()
        .create(XmlFixture.load(game==2003?"liangshan2003-plain":"chengdu2001",ROOM,OWNER)).requireAuthoritativeSession();
    var deterministicFixture = new LinkedHashMap<>(initial.authoritativeState());
    deterministicFixture.put("seed", 19L);
    var session = (PokerAuthoritativeSession) provider.restoreAuthoritativeSession(deterministicFixture)
        .orElseThrow();
    long sequence = 0;
    send(provider, session, game, version, 1, ++sequence, "join_req", Map.of());
    for (int seat = 0; seat < 2; seat++)
      send(provider, session, game, version, seat, ++sequence, "ready_req", Map.of());
    // The intent goes through the real provider handler; await another server clock tick
    // before each next intent so preservation of two different times is actually observable.
    while (history(session.authoritativeState()).size() < 2) {
      assertTrue(sequence < 100);
      var current = history(session.authoritativeState());
      if (!current.isEmpty()) {
        long last = ((Number) current.getLast().get("playedAtEpochMillis")).longValue();
        while (System.currentTimeMillis() <= last) Thread.sleep(1);
      }
      advance(provider, session, game, version, ++sequence);
    }
    var saved = session.authoritativeState();
    var expected = history(saved);
    assertTrue(((Number) expected.get(0).get("playedAtEpochMillis")).longValue()
        < ((Number) expected.get(1).get("playedAtEpochMillis")).longValue());

    var target = temporary.resolve(city + ".json").toFile();
    MAPPER.writeValue(target, saved);
    var fromDisk = MAPPER.readValue(target, SNAPSHOT);
    var resumed = (PokerAuthoritativeSession) provider.restoreAuthoritativeSession(fromDisk).orElseThrow();
    assertEquals(expected, history(resumed.authoritativeState()));

    // An individual timestamp missing in an old snapshot must stay missing.
    // Do not backfill it from another ledger or from the reconnect time.
    var old = new ArrayList<>(history(fromDisk));
    var untimed = new LinkedHashMap<>(old.getFirst());
    untimed.remove("playedAtEpochMillis");
    old.set(0, untimed);
    var oldSnapshot = new LinkedHashMap<>(fromDisk);
    oldSnapshot.put("playHistory", old);
    var oldRestored = provider.restoreAuthoritativeSession(oldSnapshot).orElseThrow();
    var oldHistory = history(oldRestored.authoritativeState());
    assertEquals(untimed, oldHistory.getFirst());
    assertEquals(expected.get(1), oldHistory.get(1));

    var noLedger = new LinkedHashMap<>(saved);
    noLedger.remove("playHistory");
    assertThrows(IllegalStateException.class, () -> provider.restoreAuthoritativeSession(noLedger));

    // Both branches receive the same legal actions and finish the same hand.
    // Ordinary play receives fresh wall-clock times; earlier restored times must not change.
    for (int round = 1; round <= 8; round++) {
      int operations = 0;
      while (!Boolean.TRUE.equals(session.viewFor(OWNER).get("finished"))) {
        assertTrue(operations++ < 300);
        int seat = ((Number) session.viewFor(OWNER).get("currentSeat")).intValue();
        var action = session.developmentAction(OWNER + seat);
        var next = resumed.developmentAction(OWNER + seat);
        assertEquals(action.get("messageId"), next.get("messageId"));
        var body = body(action);
        assertEquals(body.get("cards"), body(next).get("cards"));
        send(provider, session, game, version, seat, ++sequence, (String) action.get("messageId"), body);
        send(provider, resumed, game, version, seat, sequence, (String) action.get("messageId"), body);
      }
      var after = history(resumed.authoritativeState());
      if (round == 1) assertEquals(expected, after.subList(0, expected.size()));
      for (int i = 0; i < after.size(); i++) assertEquals(i + 1, after.get(i).get("playIndex"));
      assertEquals(session.settlement(round, version).scoreDelta(),
          resumed.settlement(round, version).scoreDelta());
      if (round < 8) {
        for (int seat = 0; seat < 2; seat++) {
          send(provider, session, game, version, seat, ++sequence, "continue_req", Map.of());
          send(provider, resumed, game, version, seat, sequence, "continue_req", Map.of());
        }
      }
    }
    assertTrue(Boolean.TRUE.equals(resumed.viewFor(OWNER).get("matchFinished")));
    assertEquals(session.authoritativeState().get("totalScores"), resumed.authoritativeState().get("totalScores"));
    assertTrue(resumed.invariantViolations().isEmpty());
    System.out.printf("%s JSON restore/resume kept both distinct times and settled 8 rounds%n", city);
  }

  private static void advance(GameProvider provider, PokerAuthoritativeSession session,
      int game, String version, long sequence) {
    int seat = ((Number) session.viewFor(OWNER).get("currentSeat")).intValue();
    var action = session.developmentAction(OWNER + seat);
    send(provider, session, game, version, seat, sequence, (String) action.get("messageId"), body(action));
  }

  private static void send(GameProvider provider, PokerAuthoritativeSession session,
      int game, String version, int seat, long sequence, String command, Map<String,Object> body) {
    var room = new GameRoomHandle(ROOM, game, version, session);
    provider.commandHandler().orElseThrow().handle(room, new GameCommandRequest(command,
        "action-" + sequence, sequence, ROOM, 0, version, Long.toString(OWNER + seat), seat, body));
  }

  @SuppressWarnings("unchecked")
  private static Map<String,Object> body(Map<String,Object> action) {
    return (Map<String,Object>) action.get("body");
  }

  private static List<Map<String,Object>> history(Map<String,Object> snapshot) {
    return historyField(snapshot, "playHistory");
  }

  @SuppressWarnings("unchecked")
  private static List<Map<String,Object>> historyField(Map<String,Object> snapshot, String field) {
    return (List<Map<String,Object>>) snapshot.get(field);
  }
}
