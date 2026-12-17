package com.aoo.bcg.mahjong;

import com.aoo.bcg.common.random.SeededGameRandomSource;
import com.aoo.bcg.gamespi.AuthoritativeGameSession;
import com.aoo.bcg.gamespi.GameCategory;
import com.aoo.bcg.gamespi.GameCommandRequest;
import com.aoo.bcg.gamespi.GameDescriptor;
import com.aoo.bcg.gamespi.RegionScope;
import com.aoo.bcg.gamespi.RoomCreationContext;
import com.aoo.bcg.gamespi.RulePayload;
import com.aoo.bcg.gamespi.StatePayload;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MahjongOpeningDiceTest {
    private static final long ROOM = 4001001L;
    private static final String PLAY_VERSION = "mahjong1000-v1.0.0";
    private static final String FIELD = "openingDice";
    private static final String DISPLAY = "openingDiceDisplay";
    private static final List<Integer> SEATS = List.of(0, 1, 2, 3);

    @Test void onePublicRollIsStableAcrossViewsCheckpointAndReplayRecovery() throws Exception {
        var provider = provider();
        var session = createRoom(provider, 4, 13, 3);
        assertFalse(session.viewFor(10).containsKey(FIELD));
        assertFalse(authority(session).containsKey(FIELD));
        int sequence = ready(session, 4);
        var beforeStart = StatePayload.copyOf(session.authoritativeState());
        int eventsBeforeStart = session.recordedEvents().size();

        var previous = session.execute(request(sequence, 0, 0, "start", Map.of(FIELD,
                Map.of("first", 19, "second", 19, "dealerSeat", 2))));
        var dice = map(previous.body().get(FIELD));
        assertEquals(Set.of("first", "second", "dealerSeat"), dice.keySet());
        assertTrue(die(dice.get("first")) && die(dice.get("second")));
        assertEquals(0, dice.get("dealerSeat"));

        long version = session.stateVersion();
        for (long viewer : List.of(0L, 10L, 11L, 12L, 13L, 999L)) {
            assertEquals(dice, session.viewFor(viewer).get(FIELD));
            assertFalse(session.viewFor(viewer).containsKey("seed"));
        }
        assertEquals(version, session.stateVersion(), "polling does not roll again or advance the room");
        assertEquals(dice, authority(session).get(FIELD));
        assertEquals(dice, authority(session).get(DISPLAY));
        assertEquals(dice, session.viewFor(11).get(DISPLAY));

        var mapper = new ObjectMapper();
        var serialized = mapper.readValue(mapper.writeValueAsBytes(session.authoritativeState()),
                new TypeReference<Map<String,Object>>() {});
        var restored = provider.restoreAuthoritativeSession(serialized).orElseThrow();
        assertEquals(dice, restored.viewFor(11).get(FIELD));
        assertEquals(dice, authority(restored).get(FIELD));

        var event = session.recordedEvents().get(eventsBeforeStart);
        var replayed = provider.eventReplayProvider().orElseThrow().replay(beforeStart, List.of(event));
        assertEquals(dice, map(replayed.asMap().get("mahjongAuthority")).get(FIELD));
    }

    @Test void visualRollDoesNotChangeDealtCardsReserveOrFirstOperation() {
        var session = createRoom(provider(), 4, 13, 3);
        session.execute(request(ready(session, 4), 0, 0, "start", Map.of()));
        var authority = authority(session);
        var state = (MahjongState) authority.get("state");
        var inventory = MahjongTileSet.sichuan(PLAY_VERSION);
        var wall = new ArrayList<>(inventory.createWall());
        new SeededGameRandomSource(((Number) authority.get("seed")).longValue()).shuffle(wall);
        var previousDeal = MahjongRegionalRules.deal(inventory, wall, SEATS, 0, 13, false);
        assertEquals(previousDeal.hands(), state.hands());
        assertEquals(previousDeal.wall(), state.wall());
        assertEquals(previousDeal.hands().get(0).getLast(), state.lastDrawnTile());
        assertEquals(0, state.currentSeat());
        assertTrue(state.currentSeatHasDrawn());
    }

    @Test void twoThreeAndSmallFourPlayerWallsKeepTheOldContract() {
        for (var spec : List.of(List.of(2, 13, 3), List.of(3, 13, 3), List.of(4, 7, 1), List.of(4, 13, 2))) {
            int seats = spec.getFirst();
            var session = createRoom(provider(), seats, spec.get(1), spec.get(2));
            session.execute(request(ready(session, seats), 0, 0, "start", Map.of()));
            assertFalse(authority(session).containsKey(FIELD), spec.toString());
            assertFalse(session.viewFor(10).containsKey(FIELD), spec.toString());
        }
    }

    @Test void sharedDisplayIsImmutableForAllNonWallMahjongRounds() throws Exception {
        var provider = provider();
        var mapper = new ObjectMapper();
        for (int seats : List.of(2, 3, 4)) {
            int suits = seats == 4 ? 2 : 3;
            var session = createRoom(provider, seats, 13, suits);
            assertFalse(session.viewFor(10).containsKey(DISPLAY));
            int start = ready(session, seats);
            int eventsBefore = session.recordedEvents().size();
            var before = StatePayload.copyOf(session.authoritativeState());
            var inbound = Map.<String,Object>of("first", 19, "second", 19, "dealerSeat", 3);
            var latest = session.execute(request(start, 0, 0, "start", Map.of(DISPLAY, inbound)));
            var dice = map(latest.body().get(DISPLAY));
            assertTrue(die(dice.get("first")) && die(dice.get("second")));
            assertEquals(0, dice.get("dealerSeat"));
            assertFalse(latest.body().containsKey(FIELD));
            for (int seat = 0; seat < seats; seat++) assertEquals(dice, session.viewFor(10 + seat).get(DISPLAY));
            assertEquals(dice, authority(session).get(DISPLAY));
            assertFalse(authority(session).containsKey(FIELD));
            org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class,
                () -> session.execute(request(start + 1, 0, 0, "start", Map.of(DISPLAY, inbound))));
            assertEquals(dice, session.viewFor(10).get(DISPLAY));
            var encoded = mapper.writeValueAsBytes(session.authoritativeState());
            var saved = mapper.readValue(encoded, new TypeReference<Map<String,Object>>() {});
            var restored = provider.restoreAuthoritativeSession(saved).orElseThrow();
            assertEquals(dice, restored.viewFor(10).get(DISPLAY));
            assertEquals(session.operationDeadline().toMap(), restored.operationDeadline().toMap());
            var event = session.recordedEvents().get(eventsBefore);
            var replayed = provider.eventReplayProvider().orElseThrow().replay(before, List.of(event));
            assertEquals(dice, map(replayed.asMap().get("mahjongAuthority")).get(DISPLAY));
            var old = new LinkedHashMap<>(authority(session));
            old.remove(DISPLAY);
            saved.put("mahjongAuthority", old);
            var oldRound = provider.restoreAuthoritativeSession(saved).orElseThrow();
            assertFalse(oldRound.viewFor(10).containsKey(DISPLAY));
            assertEquals(old.get("state"), authority(oldRound).get("state"));
            old.put(DISPLAY, Map.of("first", 2, "second", 6, "dealerSeat", 3));
            if (seats < 4) {
                var bad = provider.restoreAuthoritativeSession(saved).orElseThrow();
                assertFalse(bad.viewFor(10).containsKey(DISPLAY));
            }

            var rules = map(authority(session).get("roomRules"));
            var inventory = new ProfiledMahjongRuleFamily(provider.profile(), rules).tileSet(PLAY_VERSION);
            var wall = new ArrayList<>(inventory.createWall());
            new SeededGameRandomSource(((Number) authority(session).get("seed")).longValue()).shuffle(wall);
            var referenceDeal = MahjongRegionalRules.deal(inventory, wall,
                    IntStream.range(0, seats).boxed().toList(), 0, 13, false);
            var state = (MahjongState) authority(session).get("state");
            assertEquals(referenceDeal.hands(), state.hands());
            assertEquals(referenceDeal.wall(), state.wall());
            assertEquals(0, state.currentSeat());
            var proof = System.getProperty("aoo.dice.proofDir");
            if (proof != null) mapper.writeValue(java.nio.file.Path.of(proof, "java-pips-" + seats + ".json").toFile(), dice);
        }
    }

    @Test void independentStandardFamilyUsesSameDisplayWithoutChengduFlagOrRosterSpecialCase() {
        var family = new StandardMahjongFamily(StandardMahjongConfig.defaults());
        var session = new MahjongAuthoritativeSession(ROOM, 10, 4, 555, family, PLAY_VERSION); session.bindPlayerOwner(10,true);
        for (int seat = 0; seat < 4; seat++) session.execute(new GameCommandRequest("mahjong.standard.join_req",
            "join-standard-" + seat, seat + 1, ROOM, 0, PLAY_VERSION, String.valueOf(10 + seat), seat, Map.of()));
        var start = session.execute(new GameCommandRequest("mahjong.standard.start_req",
            "start-standard", 5, ROOM, 0, PLAY_VERSION, "10", 0, Map.of()));
        var display = map(start.body().get(DISPLAY));
        assertTrue(die(display.get("first")) && die(display.get("second")));
        assertFalse(start.body().containsKey(FIELD));
        assertEquals(display, session.viewFor(13).get(DISPLAY));
        var restored = MahjongAuthoritativeSession.restore(session.authoritativeState(), family);
        assertEquals(display, restored.viewFor(13).get(DISPLAY));
    }

    @Test void flowerFamilySharesAuthorityWithoutChangingReplacementRules() {
        var standard = new StandardMahjongFamily(StandardMahjongConfig.defaults());
        MahjongRuleFamily flowers = new MahjongRuleFamily() {
            public String familyCode() { return "flowers"; }
            public MahjongRuleSet<MahjongState> ruleSet() { return standard.ruleSet(); }
            public MahjongTileSet tileSet(String version) { return MahjongTileSet.standardWithFlowers(version); }
        };
        var session = new MahjongAuthoritativeSession(ROOM, 10, 4, 3, flowers, PLAY_VERSION); session.bindPlayerOwner(10,true);
        for (int seat = 0; seat < 2; seat++) session.execute(new GameCommandRequest("mahjong.standard.join_req",
            "flowers-join-" + seat, seat + 1, ROOM, 0, PLAY_VERSION, String.valueOf(10 + seat), seat, Map.of()));
        var start = session.execute(new GameCommandRequest("mahjong.standard.start_req",
            "start-flowers", 3, ROOM, 0, PLAY_VERSION, "10", 0, Map.of()));
        var dice = map(start.body().get(DISPLAY));
        assertTrue(die(dice.get("first")) && die(dice.get("second")));
        assertEquals(dice, session.viewFor(11).get(DISPLAY));
        assertFalse(start.body().containsKey(FIELD));
        var authority = session.authoritativeState();
        var state = (MahjongState) authority.get("state");
        var inventory = flowers.tileSet(PLAY_VERSION);
        var wall = new ArrayList<>(inventory.createWall());
        new SeededGameRandomSource(3).shuffle(wall);
        var dealt = MahjongRegionalRules.deal(inventory, wall, List.of(0, 1), 0, 13, true);
        assertFalse(dealt.replacements().isEmpty());
        assertEquals(dealt.replacements(), authority.get("openingReplacements"));
        assertEquals(dealt.hands(), state.hands());
        assertEquals(dealt.wall(), state.wall());
    }

    @Test void legacyOrMalformedCheckpointDoesNotInventDiceOrBlockRestore() {
        var provider = provider();
        var session = createRoom(provider, 4, 13, 3);
        session.execute(request(ready(session, 4), 0, 0, "start", Map.of()));
        var checkpoint = new LinkedHashMap<>(session.authoritativeState());
        var storedRound = new LinkedHashMap<>(authority(session));
        storedRound.remove(FIELD);
        checkpoint.put("mahjongAuthority", storedRound);
        var legacy = provider.restoreAuthoritativeSession(checkpoint).orElseThrow();
        assertFalse(legacy.viewFor(10).containsKey(FIELD));
        assertEquals(storedRound.get("state"), authority(legacy).get("state"));

        storedRound.put(FIELD, Map.of("first", 1.5, "second", 6, "dealerSeat", 0));
        var malformed = provider.restoreAuthoritativeSession(checkpoint).orElseThrow();
        assertFalse(malformed.viewFor(10).containsKey(FIELD));
        assertEquals(storedRound.get("state"), authority(malformed).get("state"));
    }

    @Test void advancingAnExistingLegacyRoundCreatesTheNewRoundsRoll() {
        var provider = provider();
        var session = createRoom(provider, 4, 13, 3);
        session.execute(request(ready(session, 4), 0, 0, "start", Map.of()));
        var storedRound = new LinkedHashMap<>(authority(session));
        var state = (MahjongState) storedRound.get("state");
        storedRound.put("state", state.replace(state.wall(), state.hands(), state.currentSeat(),
                state.currentSeatHasDrawn(), -1, -1, state.window(), true, -1));
        storedRound.remove(FIELD); // a previously persisted round from before the new field
        var rules = map(storedRound.get("roomRules"));
        var restored = MahjongAuthoritativeSession.restore(storedRound,
                new ProfiledMahjongRuleFamily(provider.profile(), rules), true, rules);
        assertFalse(restored.viewFor(10).containsKey(FIELD));

        for (int seat = 0; seat < 3; seat++) {
            assertFalse(restored.continueRound(10 + seat, seat).roundStarted());
            assertFalse(restored.viewFor(10).containsKey(FIELD));
        }
        assertTrue(restored.continueRound(13, 3).roundStarted());
        assertEquals(2, restored.roundNo());
        var dice = map(restored.viewFor(13).get(FIELD));
        assertTrue(die(dice.get("first")) && die(dice.get("second")));
        assertEquals(restored.viewFor(10).get("currentSeat"), dice.get("dealerSeat"));
        assertEquals(dice, restored.authoritativeState().get(FIELD));
    }

    private static boolean die(Object value) {
        return value instanceof Integer n && n >= 1 && n <= 6;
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
