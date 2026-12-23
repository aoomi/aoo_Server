package com.aoo.bcg.poker;

import com.aoo.bcg.gamespi.GameCommandRequest;
import com.aoo.bcg.gamespi.RoomCreationContext;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ChengduPdkRandomFirstRoundTest {
    private static final String CODE = "chengdu2001";
    private static final String VERSION = CODE + "-v1.0.0";

    @Test void randomSeatCanLeadWithoutTheThreeAndTheNextRoundRestoresExistingBankerAndCardRule() {
        var provider = XmlFixture.provider(CODE);
        var old = start(provider, 751001, false);
        assertNotNull(old.viewFor(10).get("activeRequiredFirstCard"));
        PokerAuthoritativeSession random = null;
        for (long room = 751002; room < 751042; room++) {
            var candidate = start(provider, room, true);
            var saved = candidate.authoritativeState();
            int leader = ((Number) candidate.viewFor(10).get("currentSeat")).intValue();
            var state = (PokerTurnState) saved.get("state");
            assertEquals(Math.floorMod(Long.hashCode(((Number) saved.get("currentRoundSeed")).longValue()), 2),
                    leader);
            assertFalse(candidate.viewFor(10).containsKey("activeRequiredFirstCard"));
            if (state.hands().get(1 - leader).contains(103)) {
                random = candidate;
                break;
            }
        }
        assertNotNull(random, "a random leader is not restricted to the holder of the required card");
        var saved = random.authoritativeState();
        assertEquals(saved, provider.restoreAuthoritativeSession(saved).orElseThrow().authoritativeState());
        int seat = ((Number) random.viewFor(10).get("currentSeat")).intValue();
        var hand = ((PokerTurnState) saved.get("state")).hands().get(seat);
        int lead = hand.stream().filter(card -> PokerCardCodec.rank(card) != 3).findFirst().orElseThrow();
        @SuppressWarnings("unchecked") var leadBody = new LinkedHashMap<>(
                (Map<String, Object>) random.developmentAction(10 + seat).get("body"));
        leadBody.put("cards", List.of(lead));
        act(random, seat, "play", leadBody);
        for (int i = 0; i < 80 && !Boolean.TRUE.equals(random.authoritativeState().get("roundScored")); i++) {
            seat = ((Number) random.viewFor(10).get("currentSeat")).intValue();
            var plan = random.developmentAction(10 + seat);
            assertTrue(plan.containsKey("messageId"));
            @SuppressWarnings("unchecked") var body = (Map<String, Object>) plan.get("body");
            act(random, seat, String.valueOf(plan.get("messageId")), body);
        }
        assertEquals(true, random.authoritativeState().get("roundScored"));
        act(random, 0, "continue", Map.of());
        act(random, 1, "continue", Map.of());
        var next = random.authoritativeState();
        assertEquals(2, next.get("roundNo"));
        int secondLeader = ((Number) random.viewFor(10).get("currentSeat")).intValue();
        var nextTurn = (PokerTurnState) next.get("state");
        if (nextTurn.hands().values().stream().anyMatch(h -> h.contains(103)))
            assertTrue(nextTurn.hands().get(secondLeader).contains(103),
                    "existing configured banker selection returns in round two");
        assertNotNull(random.viewFor(10).get("activeRequiredFirstCard"),
                "existing required first card returns in round two");
    }

    private static PokerAuthoritativeSession start(PdkGameProvider provider, long room, boolean random) {
        var fixture = XmlFixture.load(CODE, room, 10);
        var rules = new LinkedHashMap<>(fixture.immutableRules().asMap());
        @SuppressWarnings("unchecked") var opening =
                new LinkedHashMap<>((Map<String, Object>) rules.get(PdkFrozenOpening.KEY));
        var types = new LinkedHashMap<Object, Object>((Map<?, ?>) opening.get("valuesByType"));
        types.put("119", Map.of("ruleId", 52001403, "type", 119, "array", List.of(103, 0)));
        types.put("181", Map.of("ruleId", 52001501, "type", 181, "array", List.of(103, 99999)));
        types.put("64", Map.of("ruleId", 52007702, "type", 64, "array", List.of(1)));
        types.remove("161");
        if (random) types.put("186", Map.of("ruleId", 52005501, "type", 186, "array", List.of(0)));
        opening.put("valuesByType", types);
        rules.put(PdkFrozenOpening.KEY, opening);
        var context = new RoomCreationContext(room, 10, rules, null, fixture.snapshotMetadataSource());
        var session = (PokerAuthoritativeSession) provider.roomFactory().create(context).requireAuthoritativeSession();
        act(session, 1, "join", Map.of());
        act(session, 0, "ready", Map.of());
        act(session, 1, "ready", Map.of());
        return session;
    }

    private static void act(PokerAuthoritativeSession session, int seat, String action, Map<String, Object> data) {
        var saved = session.authoritativeState();
        long sequence = session.stateVersion() + 1L;
        session.execute(new GameCommandRequest(action, "random-first-" + sequence, sequence,
                ((Number) saved.get("roomId")).longValue(), Math.max(1, ((Number) saved.get("roundNo")).intValue()),
                VERSION, Integer.toString(10 + seat), seat, data));
    }
}
