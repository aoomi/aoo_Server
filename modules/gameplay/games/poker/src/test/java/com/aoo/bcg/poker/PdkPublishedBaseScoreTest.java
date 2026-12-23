package com.aoo.bcg.poker;

import static org.junit.jupiter.api.Assertions.*;

import com.aoo.bcg.gamespi.GameCategory;
import com.aoo.bcg.gamespi.GameCommandRequest;
import com.aoo.bcg.gamespi.GameDescriptor;
import com.aoo.bcg.gamespi.RegionScope;
import com.aoo.bcg.gamespi.RoomCreationContext;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

final class PdkPublishedBaseScoreTest {
    private static final long ROOM = 5242, OWNER = 20, GUEST = 21;
    private static final PdkGameProvider CHENGDU = provider(2001, PdkBusinessCodes.CHENGDU);
    private static final PdkGameProvider LIANGSHAN = provider(2003, PdkBusinessCodes.LIANGSHAN);

    private static PdkGameProvider provider(int id, String code) {
        return new PdkGameProvider(new GameDescriptor(id, code, code, GameCategory.POKER,
                PaoDeKuaiFamily.CODE, RegionScope.CITY, "四川", "本机测试", code + "-v1.0.0"));
    }

    private static Map<String,Object> locked(String display) {
        BigDecimal amount = new BigDecimal(display);
        return Map.of("baseScoreDisplay", amount, "baseScore", amount.movePointRight(2).intValueExact(),
                "scoreScale", 100);
    }

    private static PokerAuthoritativeSession room(PdkGameProvider provider, Map<String,Object> options) {
        if(provider==CHENGDU||provider==LIANGSHAN){
            var source=XmlFixture.load(provider==CHENGDU?"chengdu2001":"liangshan2003-plain",ROOM,OWNER);
            var selected=new LinkedHashMap<>(source.immutableRules().asMap());
            selected.keySet().removeAll(List.of("baseScore","baseScoreDisplay","scoreScale"));
            selected.putAll(options);
            return (PokerAuthoritativeSession)provider.roomFactory().create(new RoomCreationContext(ROOM,OWNER,selected,null,source.snapshotMetadataSource())).requireAuthoritativeSession();
        }
        var rules = new LinkedHashMap<String,Object>(Map.of("playerCount", 2, "roundCount", 8,
                "playRule", List.of(), "directWinPatterns", List.of()));
        if (provider == LIANGSHAN) rules.put("jinHuaScore", "no_compare");
        rules.putAll(options);
        return (PokerAuthoritativeSession) provider.roomFactory().create(new RoomCreationContext(ROOM, OWNER, rules))
                .requireAuthoritativeSession();
    }

    private static PokerAuthoritativeSession restore(PdkGameProvider provider, Map<String,Object> snapshot) {
        return (PokerAuthoritativeSession) provider.restoreAuthoritativeSession(snapshot).orElseThrow();
    }

    private static void command(PokerAuthoritativeSession room, String action, long player, int seat, Map<String,Object> body) {
        long seq = room.stateVersion() + 1;
        room.execute(new GameCommandRequest("poker." + action + "_req", action + "-" + seq, seq,
                ROOM, 0, room.family().profile().version(), Long.toString(player), seat, body));
    }

    @SuppressWarnings("unchecked")
    private static Map<String,Object> rules(Map<String,Object> snapshot) {
        return new LinkedHashMap<>((Map<String,Object>) snapshot.get("pdkRuleOptions"));
    }

    private static long score(PokerAuthoritativeSession room, int seat, String key) {
        var slots = (Map<?,?>) room.viewFor(OWNER).get("seats");
        return ((Number) ((Map<?,?>) slots.get(seat)).get(key)).longValue();
    }

    private static PokerAuthoritativeSession playWinningSingle(PdkGameProvider provider, Map<String,Object> options) {
        var live = room(provider, options);
        command(live, "join", GUEST, 1, Map.of());
        command(live, "ready", OWNER, 0, Map.of());
        command(live, "ready", GUEST, 1, Map.of());
        var projected = new LinkedHashMap<>(live.authoritativeState());
        var state = (PokerTurnState) projected.get("state");
        var hands = new LinkedHashMap<>(state.hands());
        int winner = state.currentSeat(), loser = 1 - winner;
        int winCard = projected.get("activeRequiredFirstCard") instanceof Number n
                ? n.intValue() : hands.get(winner).getFirst();
        var remains = hands.get(loser).subList(0, 2);
        // Preserve the complete deck inventory in this synthetic near-end position.
        var stock = new ArrayList<Integer>();
        ((List<?>) projected.get("undealtCards")).forEach(card -> stock.add(((Number) card).intValue()));
        hands.get(winner).stream().filter(card -> card != winCard).forEach(stock::add);
        stock.addAll(hands.get(loser).subList(2, hands.get(loser).size()));
        hands.put(winner, List.of(winCard));
        hands.put(loser, List.copyOf(remains));
        projected.put("undealtCards", stock);
        projected.put("state", new PokerTurnState(hands, winner, null, -1, Set.of(), false, -1));
        projected.put("plays", Map.of(0, 2, 1, 2)); // not a spring or reverse spring
        projected.remove("activeRequiredFirstCard"); // the synthetic round is already past the opener
        var resumed = restore(provider, projected);
        command(resumed, "play", OWNER + winner, winner, Map.of("cards", List.of(winCard),
                "expectedStateVersion", resumed.stateVersion(), "trickId", resumed.authoritativeState().get("trickId"),
                "operationId", resumed.operationDeadline().operationId()));
        assertEquals("FINISHED", resumed.viewFor(OWNER).get("phase"));
        return resumed;
    }

    @Test void ordinaryChengduAndLiangshanUseExactAmountsAndKeepRulesThroughRestore() {
        for (int row = 0; row < 3; row++) {
            String value = List.of("0.01", "1.00", "2.50").get(row);
            long minor = List.of(1L, 100L, 250L).get(row);
            for (PdkGameProvider provider : List.of(CHENGDU, LIANGSHAN)) {
                var game = playWinningSingle(provider, locked(value));
                int winner = ((Number) game.viewFor(OWNER).get("winnerSeat")).intValue();
                long countFactor = provider == CHENGDU ? 2 : 1;
                long expected = minor * countFactor;
                assertEquals(100, game.viewFor(OWNER).get("scoreScale"));
                assertEquals(expected, score(game, winner, "roundScore"));
                assertEquals(-expected, score(game, 1 - winner, "roundScore"));
                assertEquals(expected, score(game, winner, "totalScore"));
                assertEquals(expected, game.settlement(1, game.family().profile().version()).scoreDelta().get(OWNER + winner));
                var snapshot = game.authoritativeState();
                var snapshotRules = rules(snapshot);
                assertEquals(Long.valueOf(minor), ((Number) snapshotRules.get("baseScore")).longValue());
                assertEquals(new BigDecimal(value), snapshotRules.get("baseScoreDisplay"));
                assertEquals(100, snapshotRules.get("scoreScale"));
                assertNotEquals(room(provider, locked("3.00")).authoritativeState().get("ruleSnapshotKey"),
                        snapshot.get("ruleSnapshotKey"));
                var restored = restore(provider, snapshot);
                assertEquals(snapshot.get("ruleSnapshotKey"), restored.authoritativeState().get("ruleSnapshotKey"));
                assertEquals(100, restored.viewFor(OWNER).get("scoreScale"));
                assertEquals(expected, score(restored, winner, "roundScore"));
                assertEquals(expected, score(restored, winner, "totalScore"));
            }
        }
    }

    @Test void requiresOneLockedScoreUnit() {
        for(var provider:List.of(CHENGDU,LIANGSHAN))assertThrows(IllegalArgumentException.class,()->room(provider,Map.of("baseScore",1)));
    }

    @Test void signedDisplayTupleDoesNotGoThroughRegionalLegacyWholeUnitVocabulary() {
        var fuzhou = provider(2028, PdkBusinessCodes.FUZHOU);
        var legacy = room(fuzhou, Map.of("baseScore", 1));
        assertEquals(1, rules(legacy.authoritativeState()).get("baseScore"));
        assertThrows(IllegalArgumentException.class, () -> room(fuzhou, Map.of("baseScore", 300)));
        for (String displayed : List.of("1.00", "3.00", "2.50")) {
            var room = room(fuzhou, locked(displayed));
            var options = rules(room.authoritativeState());
            assertEquals(locked(displayed).get("baseScore"), options.get("baseScore"));
            assertEquals(new BigDecimal(displayed), options.get("baseScoreDisplay"));
            assertEquals(options, rules(restore(fuzhou, room.authoritativeState()).authoritativeState()));
        }
    }

    @Test void partialOrForgedTupleIsRejectedAndCannotRekeyRestoredRooms() {
        for (var bad : List.of(
                Map.of("baseScoreDisplay", new BigDecimal("2.50")),
                Map.of("scoreScale", 100, "baseScore", 250),
                Map.of("baseScoreDisplay", new BigDecimal("2.50"), "baseScore", 2, "scoreScale", 100),
                Map.of("baseScoreDisplay", new BigDecimal("2.50"), "baseScore", 250, "scoreScale", 1),
                Map.of("baseScoreDisplay", new BigDecimal("1.001"), "baseScore", 100, "scoreScale", 100))) {
            assertThrows(IllegalArgumentException.class, () -> room(CHENGDU, Map.copyOf(bad)));
            assertThrows(IllegalArgumentException.class, () -> room(LIANGSHAN, Map.copyOf(bad)));
        }
        var existing = new LinkedHashMap<>(room(LIANGSHAN, locked("0.01")).authoritativeState());
        var stripped = rules(existing);
        stripped.remove("baseScoreDisplay");
        stripped.remove("scoreScale");
        stripped.put("tripleAttachmentMode", "EITHER"); // must not fall through the old Liangshan migration
        existing.put("pdkRuleOptions", stripped);
        assertThrows(IllegalStateException.class, () -> restore(LIANGSHAN, existing));

        var legacy = new LinkedHashMap<>(room(LIANGSHAN, locked("1.00")).authoritativeState());
        var injected = rules(legacy);
        injected.putAll(locked("0.01"));
        legacy.put("pdkRuleOptions", injected);
        assertThrows(IllegalStateException.class, () -> restore(LIANGSHAN, legacy));
    }

    private static long bombScore(String mode, int minor, int scale) {
        var config = PdkPublishedRuleOptions.apply(Map.of("baseScore", minor, "bombScoreMode", mode,
                "bombScoreCap", 1, "bombFixedPoints", 5, "springMode", "DISABLED",
                "reverseSpringMode", "DISABLED"), PdkStandardRules.defaults());
        var context = new PdkSettlementContext(ROOM, 1, "fixture", 0, 0, Map.of(0, OWNER, 1, GUEST),
                Map.of(0, List.of(), 1, List.of(103, 203)), Map.of(0, 2, 1, 2),
                Map.of(0, 2), Map.of(), Map.of(), -1, -1,
                PdkStandardRules.profile("fixture", false), config, scale);
        var result = PdkScoringPolicy.standard().settle(context).scoreDelta();
        assertEquals(0, result.values().stream().mapToLong(Long::longValue).sum());
        return result.get(OWNER);
    }

    @Test void absoluteBombsStayWholePointsAndOtherModesKeepTheirDefinedMultiplier() {
        for (int minor : List.of(1, 100, 250)) {
            assertEquals(2L * minor + 1_000, bombScore("PAIRWISE", minor, 100));
            assertEquals(12L * minor, bombScore("FIXED_POINTS", minor, 100));
            assertEquals(12L * minor, bombScore("WINNER_ONLY", minor, 100));
            assertEquals(4L * minor, bombScore("MULTIPLIER", minor, 100)); // two bombs but cap is one
        }
        assertEquals(12, bombScore("PAIRWISE", 1, 1)); // old absolute five points per bomb
        assertEquals(1_200, bombScore("EFFECTIVE_BOMBS", 100, 100));
    }
}
