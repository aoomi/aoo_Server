package com.aoo.bcg.poker;

import static org.junit.jupiter.api.Assertions.*;

import com.aoo.bcg.gamespi.GameCategory;
import com.aoo.bcg.gamespi.GameDescriptor;
import com.aoo.bcg.gamespi.GameCommandRequest;
import com.aoo.bcg.gamespi.GameProvider;
import com.aoo.bcg.gamespi.RegionScope;
import com.aoo.bcg.gamespi.RoomCreationContext;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

final class RegionalPdkProviderTest {
    @Test void regionalRuleMatrixPublishesOneAtomicSnapshotAndEnforcesAttachments() {
        GameProvider chengdu = provider(2001, "chengdu2001", "成都跑得快", "chengdu", "chengdu2001-v1.0.0");
        GameProvider neijiang = provider(2002, "neijiang2002", "内江跑得快", "neijiang", "neijiang2002-v1.0.0");
        GameProvider liangshan = provider(2003, "liangshan2003", "凉山跑得快", "liangshan", "liangshan2003-v1.0.0");

        var cdSession = chengdu.roomFactory().create(XmlFixture.load("chengdu2001",81001,10)).requireAuthoritativeSession();
        var lsSession = liangshan.roomFactory().create(XmlFixture.load("liangshan2003",81003,10)).requireAuthoritativeSession();
        var njSession = session(neijiang, 81002, Map.of("playerCount", 2,
                "attachmentComparison", "compare"));

        Map<String,Object> cd = ruleOptions(cdSession);
        Map<String,Object> nj = ruleOptions(njSession);
        Map<String,Object> ls = ruleOptions(lsSession);
        assertAll(
                () -> assertEquals(5, cd.get("minimumStraightLength")),
                () -> assertEquals(5, nj.get("minimumStraightLength")),
                () -> assertEquals(3, ls.get("minimumStraightLength")),
                () -> assertEquals("EITHER", cd.get("tripleAttachmentMode")),
                () -> assertEquals("EITHER", nj.get("tripleAttachmentMode")),
                () -> assertEquals("SINGLE_OR_PAIR", ls.get("tripleAttachmentMode")),
                () -> assertEquals(false, cd.get("compareTripleAttachments")),
                () -> assertEquals(true, nj.get("compareTripleAttachments")),
                () -> assertEquals(true, ls.get("compareTripleAttachments")));

        PaoDeKuaiRuleSet cdRules = rules(cd);
        CardCombination cdPrevious = cdRules.recognize(List.of(113, 213, 313, 109, 106), null);
        CardCombination cdCandidate = cdRules.recognize(List.of(114, 214, 314, 112, 212), null);
        assertTrue(cdRules.canBeat(cdCandidate, cdPrevious, null));

        PaoDeKuaiRuleSet njRules = rules(nj);
        CardCombination njPrevious = njRules.recognize(List.of(103, 203, 303, 106), null);
        CardCombination njLowWing = njRules.recognize(List.of(104, 204, 304, 105), null);
        CardCombination njHighWing = njRules.recognize(List.of(104, 204, 304, 107), null);
        assertFalse(njRules.canBeat(njLowWing, njPrevious, null));
        assertTrue(njRules.canBeat(njHighWing, njPrevious, null));

        PaoDeKuaiRuleSet lsRules = rules(ls);
        CardCombination lsSingle = lsRules.recognize(List.of(104, 204, 304, 105), null);
        CardCombination lsPair = lsRules.recognize(List.of(104, 204, 304, 105, 205), null);
        CardCombination lsFourWithSingles = lsRules.recognize(
                List.of(104, 204, 304, 404, 105, 106), null);
        assertAll(
                () -> assertEquals("TRIPLE_WITH_ONE", lsSingle.type()),
                () -> assertEquals("TRIPLE_WITH_PAIR", lsPair.type()),
                () -> assertThrows(IllegalArgumentException.class, () -> lsRules.recognize(
                        List.of(104, 204, 304, 105, 106), null)),
                () -> assertEquals("FOUR_WITH_TWO", lsFourWithSingles.type()),
                () -> assertThrows(IllegalArgumentException.class, () -> lsRules.recognize(List.of(104,204,304,404,105,205,106,206),null)),
                () -> assertEquals("FOUR_WITH_TWO", lsRules.recognize(
                        List.of(104, 204, 304, 404, 105, 205), null).type()));

    }

    @Test void neijiangKeepsIndependentIdentityAndUsesPublishedTwoPlayerCut() {
        GameProvider provider = provider(2002, "neijiang2002", "内江跑得快", "neijiang",
                "neijiang2002-v1.0.0");
        assertEquals("native-pdk-neijiang2002", provider.defaultConfiguration().get("regionalProvider"));
        assertEquals("neijiang2002", provider.defaultConfiguration().get("gameCode"));
        assertEquals(40, provider.defaultConfiguration().get("deckSize"));

        var session = provider.roomFactory().create(new RoomCreationContext(62901, 10,
                Map.of("playerCount", 2, "roundCount", 8,
                        "operationTime", 15, "firstPlayRule", "spade_three_first",
                        "playRule", List.of("three_no_attachment", "four_with_two",
                                "triple_ace_bomb", "remove_three_four"))))
                .requireAuthoritativeSession();
        Map<String,Object> saved = session.authoritativeState();
        Map<?,?> rules = (Map<?,?>) saved.get("pdkRuleOptions");
        assertEquals(16, rules.get("cardsPerPlayer"));
        assertEquals(40, ((List<?>) rules.get("deckCards")).size());
        assertEquals(15, rules.get("operationTimeoutSeconds"));
        assertEquals(true, rules.get("selectBankerEveryRound"));
        assertEquals(saved, provider.restoreAuthoritativeSession(saved).orElseThrow()
                .authoritativeState());
    }

    @Test void neijiangThreePlayersUseTheFortyEightCardPublicDeck() {
        GameProvider provider = provider(2002, "neijiang2002", "内江跑得快", "neijiang",
                "neijiang2002-v1.0.0");
        var session = provider.roomFactory().create(new RoomCreationContext(62902, 10,
                Map.of("playerCount", 3, "playRule", List.of("remove_three_four"))))
                .requireAuthoritativeSession();
        Map<?,?> rules = (Map<?,?>) session.authoritativeState().get("pdkRuleOptions");
        assertEquals(48, ((List<?>) rules.get("deckCards")).size());
        assertThrows(IllegalArgumentException.class,
                () -> provider.roomFactory().create(new RoomCreationContext(62903, 10,
                        Map.of("playerCount", 4))));
        assertThrows(IllegalArgumentException.class,
                () -> provider.roomFactory().create(new RoomCreationContext(62904, 10,
                        Map.of("playerCount", 2, "operationTime", 0))));
        assertThrows(IllegalArgumentException.class,
                () -> provider.roomFactory().create(new RoomCreationContext(62905, 10,
                        Map.of("playerCount", 2, "playRule", List.of("unknown_rule")))));
    }

    @Test void liangshanTwoAndThreePlayerRoomsDealExactHandsAndKeepOnlyTheXqpStock() {
        assertAll(
                () -> assertLiangshanDeal(2, 8, 8, 16, 7),
                () -> assertLiangshanDeal(3, 8, 8, 8, 7),
                () -> assertLiangshanDeal(2, 10, 10, 20, 5),
                () -> assertLiangshanDeal(3, 10, 10, 10, 5));
    }

    @Test void liangshanRejectsUnpublishedCardCountsAndPlayers() {
        GameProvider provider = provider(2003, "liangshan2003", "凉山跑得快", "liangshan",
                "liangshan2003-v1.0.0");
        assertThrows(IllegalArgumentException.class,
                () -> provider.roomFactory().create(new RoomCreationContext(9000502, 10,
                        Map.of("playerCount", 3, "dealCardCount", 9))));
        assertThrows(IllegalArgumentException.class,
                () -> provider.roomFactory().create(new RoomCreationContext(9000503, 10,
                        Map.of("playerCount", 5, "dealCardCount", 8))));
        assertThrows(IllegalArgumentException.class,
                () -> provider.roomFactory().create(new RoomCreationContext(9000504, 10,
                        Map.of("playerCount", 2, "jinHuaScore", 6))));
        assertThrows(IllegalArgumentException.class,
                () -> provider.roomFactory().create(new RoomCreationContext(9000505, 10,
                        Map.of("playerCount", 2, "robDealerRule", "legacy_fallback"))));
    }

    private static GameProvider provider(int id, String code, String name, String city,
            String version) {
        return PokerCatalogRuntimeRegistry.providerFor(new GameDescriptor(id, code, name,
                GameCategory.POKER, PaoDeKuaiFamily.CODE, RegionScope.CITY,
                "sichuan", city, version)).orElseThrow();
    }

    private static com.aoo.bcg.gamespi.AuthoritativeGameSession session(GameProvider provider,
            long roomId, Map<String,Object> rules) {
        return provider.roomFactory().create(new RoomCreationContext(roomId, 10, rules))
                .requireAuthoritativeSession();
    }

    @SuppressWarnings("unchecked")
    private static Map<String,Object> ruleOptions(
            com.aoo.bcg.gamespi.AuthoritativeGameSession session) {
        Map<String,Object> persisted = (Map<String,Object>) session.authoritativeState()
                .get("pdkRuleOptions");
        assertEquals(persisted, session.viewFor(10).get("ruleOptions"));
        return persisted;
    }

    private static PaoDeKuaiRuleSet rules(Map<String,Object> options) {
        PaoDeKuaiConfig config = PdkPublishedRuleOptions.apply(options,
                PaoDeKuaiConfig.defaults());
        PokerRuleProfile profile = PdkPublishedRuleOptions.profile("matrix", options, config,
                PdkRuleProfiles.flexibleTwoToFourPlayers("matrix", null));
        return new PaoDeKuaiRuleSet(config, profile);
    }

    private static void assertLiangshanDeal(int players, int selectedCards, int handSize,
            int stockSize, int minimumRank) {
        GameProvider provider = provider(2003, "liangshan2003", "凉山跑得快", "liangshan",
                "liangshan2003-v1.0.0");
        long roomId = 9000520L + players * 10L + selectedCards;
        int mode=(players-2)*2+(selectedCards==8?0:1);
        var session=provider.roomFactory().create(XmlFixture.load("liangshan2003-"+mode+"-0",roomId,10)).requireAuthoritativeSession();
        for (int seat = 1; seat < players; seat++)
            session.execute(command(roomId, seat, 10L + seat, "join", seat));
        for (int seat = 0; seat < players; seat++)
            session.execute(command(roomId, seat, 10L + seat, "ready", players + seat));
        assertEquals("COMPETE_DEALER",session.viewFor(10).get("phase"));
        for(int i=0;i<players && "COMPETE_DEALER".equals(session.viewFor(10).get("phase"));i++){
            int seat=((Number)session.viewFor(10).get("currentSeat")).intValue();
            session.execute(command(roomId,seat,10L+seat,"compete_dealer",players*2L+i,Map.of("compete",false)));
        }
        assertEquals("PLAYING", session.viewFor(10).get("phase"));
        assertEquals(stockSize, session.viewFor(10).get("stockCount"));
        for (int seat = 0; seat < players; seat++) {
            @SuppressWarnings("unchecked") Map<Integer,Object> seats =
                    (Map<Integer,Object>) session.viewFor(10L + seat).get("seats");
            @SuppressWarnings("unchecked") List<Integer> cards =
                    (List<Integer>) ((Map<String,Object>) seats.get(seat)).get("cards");
            assertEquals(handSize, cards.size());
            assertTrue(cards.stream().allMatch(card -> PokerCardCodec.rank(card) >= minimumRank
                    && PokerCardCodec.rank(card) <= 14));
            assertTrue(cards.stream().noneMatch(card -> PokerCardCodec.rank(card) == 15));
        }
        @SuppressWarnings("unchecked") List<Integer> deck = (List<Integer>)
                ((Map<String,Object>) session.authoritativeState().get("pdkRuleOptions"))
                        .get("deckCards");
        assertEquals(selectedCards == 8 ? 32 : 40, deck.size());
        assertTrue(deck.stream().noneMatch(card -> PokerCardCodec.rank(card) == 15
                || PokerCardCodec.suit(card) == 5));
        assertEquals(List.of(), session.invariantViolations());
    }

    private static GameCommandRequest command(long roomId, int seat, long player,
            String action, long sequence) {
        return command(roomId, seat, player, action, sequence, Map.of());
    }

    private static GameCommandRequest command(long roomId, int seat, long player,
            String action, long sequence, Map<String,Object> body) {
        return new GameCommandRequest(action + "_req", "liangshan2003-" + action + '-' + sequence,
                sequence, roomId, 1, "liangshan2003-v1.0.0", String.valueOf(player), seat,
                body);
    }
}
