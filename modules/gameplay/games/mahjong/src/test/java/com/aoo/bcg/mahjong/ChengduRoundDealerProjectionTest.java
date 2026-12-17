package com.aoo.bcg.mahjong;

import com.aoo.bcg.gamespi.AuthoritativeGameSession;
import com.aoo.bcg.gamespi.GameCategory;
import com.aoo.bcg.gamespi.GameCommandRequest;
import com.aoo.bcg.gamespi.GameDescriptor;
import com.aoo.bcg.gamespi.RegionScope;
import com.aoo.bcg.gamespi.RoomCreationContext;
import com.aoo.bcg.gamespi.RulePayload;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class ChengduRoundDealerProjectionTest {
    private static final long ROOM = 4001001L;
    private static final String PLAY_VERSION = "mahjong1000-v1.0.0";
    private static final String FIELD = "roundDealerSeat";

    @Test void persistsActualDealingSeatAfterTurnChangesForTwoThreeFourAndViewerRecovery() throws Exception {
        var mapper = new ObjectMapper();
        for (int size : List.of(2, 3, 4)) {
            var provider = provider();
            var session = createRoom(provider, size, 13, 3);
            assertFalse(session.viewFor(10).containsKey(FIELD));
            int seq = ready(session, size);
            session.execute(request(seq++, 0, 0, "start", Map.of(FIELD, size - 1)));
            int dealer = (Integer) session.viewFor(10).get("currentSeat");
            assertEquals(dealer, authority(session).get(FIELD));
            for (int i = 0; i < size; i++) assertEquals(dealer, session.viewFor(10+i).get(FIELD));
            assertFalse(session.viewFor(1010).containsKey(FIELD));
            var dealerView = session.viewFor(10 + dealer);
            if ("DINGQUE".equals(dealerView.get("openingPhase"))) {
                for (int i = 0; i < size; i++) session.execute(request(seq++, 1, i, "dingque", Map.of("suit", "WAN")));
                dealerView = session.viewFor(10 + dealer);
            }
            var cardView = map(map(dealerView.get("seats")).get(String.valueOf(dealer)));
            var hand = (List<?>) cardView.get("cards");
            var constraint = dealerView.get("discardConstraint") == null ? Map.of() : map(dealerView.get("discardConstraint"));
            var tile = hand.stream().mapToInt(v -> ((Number) v).intValue())
                    .filter(v -> !Boolean.TRUE.equals(constraint.get("hasTiles")) || v/10==1).findFirst().orElseThrow();
            session.execute(request(seq++, 1, dealer, "discard", Map.of("tile", tile)));
            for (int i = 0; i < size; i++) {
                var options = (List<?>) session.viewFor(10 + i).get("legalActions");
                if (options.contains("PASS")) session.execute(request(seq++, 1, i, "pass", Map.of()));
            }
            assertFalse(Integer.valueOf(dealer).equals(session.viewFor(10).get("currentSeat")),
                    "exercise a genuinely different live turn");
            var persisted = mapper.readValue(mapper.writeValueAsBytes(session.authoritativeState()),
                    new TypeReference<Map<String, Object>>() {});
            var restored = provider.restoreAuthoritativeSession(persisted).orElseThrow();
            assertEquals(dealer, restored.viewFor(10).get(FIELD));
            assertEquals(dealer, authority(restored).get(FIELD));
            assertFalse(restored.viewFor(1010).containsKey(FIELD));
            var old = new LinkedHashMap<>(persisted);
            var round = map(old.get("mahjongAuthority"));
            round.remove(FIELD);
            old.put("mahjongAuthority", round);
            var legacy = provider.restoreAuthoritativeSession(old).orElseThrow();
            if (size == 4) assertEquals(dealer, legacy.viewFor(10).get(FIELD), "old four-seat authoritative dice");
            else assertFalse(legacy.viewFor(10).containsKey(FIELD), "no guess from the old current seat");
            round.put(FIELD, 1.5);
            var invalid = provider.restoreAuthoritativeSession(old).orElseThrow();
            assertFalse(invalid.viewFor(10).containsKey(FIELD));
        }
    }

    private static CatalogMahjongFamilyProvider provider() {
        var profile = MahjongRegionRuntimeProfiles.find("mahjong1000").orElseThrow();
        var descriptor = new GameDescriptor(1000, "mahjong1000", "Chengdu Mahjong",
                GameCategory.MAHJONG, "mahjong-xue-zhan", RegionScope.CITY,
                "Sichuan", "", PLAY_VERSION);
        return new CatalogMahjongFamilyProvider(descriptor, profile);
    }

    private static CatalogMahjongFamilySession createRoom(CatalogMahjongFamilyProvider provider,
                                                           int seats, int handSize, int suits) {
        var rows = Map.of(
                "10", Map.of("array", List.of(seats, handSize, 520045, suits)),
                "8", Map.of("array", List.of(8, 3)),
                "7", Map.of("array", List.of(4)),
                "2", Map.of("array", List.of(2)),
                "1", Map.of("array", List.of(1)),
                "52", Map.of("array", List.of(10)));
        var referenceRules = Map.of("source", MahjongRuleConfig.SOURCE, "gameId", 1000,
                "valuesByType", rows, "definitions", Map.of("520045",
                Map.of("array", IntStream.range(0, suits * 9).boxed().toList())));
        return (CatalogMahjongFamilySession) provider.createAuthoritativeSession(new RoomCreationContext(
                ROOM, 10, RulePayload.copyOf(Map.of("playerNum", seats, "setCount", 8,
                "chengduReferenceRules", referenceRules)))).orElseThrow();
    }

    private static int ready(AuthoritativeGameSession session, int seats) {
        int sequence = 1;
        for (int seat = 0; seat < seats; seat++) session.execute(request(sequence++, 0, seat, "join", Map.of()));
        for (int seat = 0; seat < seats; seat++) session.execute(request(sequence++, 0, seat, "ready", Map.of()));
        return sequence;
    }

    private static GameCommandRequest request(int sequence, int round, int seat,
                                              String action, Map<String,Object> payload) {
        return new GameCommandRequest("mahjong.chengdu1001.dispatch", "opening-dice-" + sequence,
                sequence, ROOM, round, PLAY_VERSION, String.valueOf(10 + seat), seat,
                Map.of("action", action, "payload", payload));
    }

    private static Map<String,Object> authority(AuthoritativeGameSession session) {
        return map(session.authoritativeState().get("mahjongAuthority"));
    }

    private static Map<String,Object> map(Object value) {
        var result = new LinkedHashMap<String,Object>();
        ((Map<?,?>)value).forEach((key, item) -> result.put(String.valueOf(key), item));
        return result;
    }
}
