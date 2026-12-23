package com.aoo.bcg.mahjong;

import com.aoo.bcg.gamespi.GameCategory;
import com.aoo.bcg.gamespi.GameDescriptor;
import com.aoo.bcg.gamespi.RegionScope;
import com.aoo.bcg.gamespi.RoomCreationContext;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class MahjongTingProjectionTest {
    private static final int ROW = 520028;
    private static final String VERSION = "mahjong1000-v1.0.0";
    private static final List<Integer> WAIT_25 = List.of(11,12,13,14,15,16,17,18,19,21,22,23,25);
    private static final List<Integer> OTHER = List.of(11,11,11,12,13,14,15,16,17,25,27,29,37);
    private static final Map<Integer,List<Integer>> TYPES = Map.of(10,List.of(2,13,ROW,3),8,List.of(8,3),
            7,List.of(3),2,List.of(2),1,List.of(2),52,List.of(10));
    private static final List<Integer> POOL = IntStream.range(0,27).boxed().toList();
    private static final MahjongRuleConfig RULES =
            new MahjongRuleConfig(TYPES, Map.of(ROW, POOL));
    private static final ConfiguredMahjongRuleSet LEGAL = new ConfiguredMahjongRuleSet(RULES);
    private static final MahjongTileSet STOCK = RULES.inventory(VERSION);

    @Test void samePublicPerspectiveHasSameCountsWithOtherDarkHandsAndDifferentWall() {
        var a = state(WAIT_25, OTHER, List.of(25,28,25,32), false, 25,
                Map.of(), Set.of(), MahjongSuit.TONG, false);
        var b = state(WAIT_25, List.of(22,23,25,25,26,33,34,35,36,37,38,39,21),
                List.of(31,15,38,22), false, 25, Map.of(), Set.of(), MahjongSuit.TONG, false);
        var river = Map.of(1,List.of(24));
        assertEquals(view(a, river), view(b, river));
        assertEquals(3, count(view(a, river), 25));
        var hidden = new MahjongState.Meld(MahjongOperation.GANG,List.of(27,27,27,27),1);
        var hiddenChanged = new MahjongState.Meld(MahjongOperation.GANG,List.of(38,38,38,38),1);
        List<Integer> concealedAfterKong = OTHER.stream().filter(t -> t != 27).limit(10).toList();
        assertEquals(view(state(WAIT_25, concealedAfterKong,List.of(39),false,25,Map.of(1,List.of(hidden)),
                        Set.of(),MahjongSuit.TONG,false),river),
                view(state(WAIT_25, concealedAfterKong,List.of(25),false,25,Map.of(1,List.of(hiddenChanged)),
                        Set.of(),MahjongSuit.TONG,false),river));
    }

    @Test void oneMorePublicTileSubtractsExactlyOneIncludingRepeatsAndLatestPointer() {
        var waiting = state(WAIT_25, OTHER, List.of(31,32), false, 25, Map.of(), Set.of(), MahjongSuit.TONG, false);
        assertEquals(3, count(view(waiting, Map.of()),25));
        assertEquals(2, count(view(waiting, Map.of(1,List.of(25))),25));
        assertEquals(1, count(view(waiting, Map.of(1,List.of(25,25))),25));
        assertEquals(0, count(view(waiting, Map.of(0,List.of(25,25),1,List.of(25))),25));
    }

    @Test void publicClaimsCountButAWinningHandNeverLeaksIntoLiveHints() {
        var peng = new MahjongState.Meld(MahjongOperation.PENG,List.of(25,25,25),0);
        var opponentAfterClaim = OTHER.stream().filter(t -> t != 25).limit(10).toList();
        var open = state(WAIT_25, opponentAfterClaim,List.of(39),false,25,Map.of(1,List.of(peng)),Set.of(),MahjongSuit.TONG,false);
        assertEquals(0, count(view(open,Map.of()),25));
        assertTrue(view(open,Map.of(1,List.of(25))).isEmpty(), "impossible restored visible counts do not emit advice");
        var winner = state(WAIT_25, List.of(25,31,32,33,35,36,37,38,39,21,22,23,24),
                List.of(39),false,25,Map.of(),Set.of(1),MahjongSuit.TONG,false);
        var winnerWithDifferentHiddenTiles = state(WAIT_25,
                List.of(26,31,32,33,35,36,37,38,39,21,22,23,24),
                List.of(37),false,25,Map.of(),Set.of(1),MahjongSuit.TONG,false);
        var rivers=Map.of(0,List.of(25));
        assertEquals(2,count(view(winner,rivers),25));
        assertEquals(view(winner,rivers),view(winnerWithDifferentHiddenTiles,rivers),
                "the same public information cannot disclose hidden winner tiles through waits");
    }

    @Test void prospectiveWaitOnlyForOwnedSelectedDiscardAndNoMissingSuitViolation() {
        var hand = new ArrayList<>(WAIT_25);
        hand.add(27);
        var drawn = state(hand,OTHER,List.of(25,31),true,25,Map.of(),Set.of(),MahjongSuit.TONG,false);
        var projection = view(drawn,Map.of(1,List.of(25)));
        assertNull(projection.get("waiting"));
        var choices = (Map<?, ?>) projection.get("afterDiscard");
        assertEquals(1, java.util.Collections.frequency(new ArrayList<>(choices.keySet()),25));
        assertEquals(2, count(Map.of("waiting",choices.get(27)),25));
        var missing = state(hand,OTHER,List.of(25),true,25,Map.of(),Set.of(),MahjongSuit.TIAO,false);
        assertTrue(view(missing,Map.of()).isEmpty());
        var notReady = state(List.of(11,11,12,15,15,18,18,19,21,26,28,29,29),
                OTHER,List.of(31),false,0,Map.of(),Set.of(),MahjongSuit.TONG,false);
        assertTrue(view(notReady,Map.of()).isEmpty());
        var settled = state(WAIT_25,OTHER,List.of(),false,25,Map.of(),Set.of(),MahjongSuit.TONG,true);
        assertTrue(view(settled,Map.of()).isEmpty());
    }

    @Test void authorityRoutesOnlyTheViewersOwnWaitsAndNoOpeningHints() {
        var provider = MahjongCatalogRuntimeRegistry.providerFor(new GameDescriptor(1000,"mahjong1000","成都麻将",
                GameCategory.MAHJONG,"mahjong:xue-zhan",RegionScope.CITY,"SC","CD",VERSION)).orElseThrow();
        var rows = new LinkedHashMap<String,Object>();
        TYPES.forEach((key,val) -> rows.put(key.toString(),Map.of("array",val)));
        var reference = Map.of("source",MahjongRuleConfig.SOURCE,"gameId",1000,
                "valuesByType",rows,"definitions",Map.of(Integer.toString(ROW),Map.of("array",POOL)));
        var existing = provider.createAuthoritativeSession(new RoomCreationContext(901013L,10,
                Map.of("playerNum",2,"setCount",8,"mahjongReferenceRules",reference))).orElseThrow();
        assertFalse(existing.viewFor(10).containsKey("ting"));
        var saved = new LinkedHashMap<>(existing.authoritativeState());
        @SuppressWarnings("unchecked")
        var core = new LinkedHashMap<>((Map<String,Object>) saved.get("mahjongAuthority"));
        core.put("roundNo",1);
        core.put("stateVersion",8);
        core.put("players",Map.of(0,10L,1,20L));
        core.put("state",state(WAIT_25,OTHER,List.of(35,36,37,38),false,24,
                Map.of(),Set.of(),MahjongSuit.TONG,false));
        core.put("referenceDiscards",Map.of(1,List.of(24,25)));
        saved.put("roundNo",1);
        saved.put("mahjongAuthority",core);
        saved.put("phase","PLAYING");
        var game = provider.restoreAuthoritativeSession(saved).orElseThrow();
        var own = game.viewFor(10);
        @SuppressWarnings("unchecked")
        var ting = (Map<String,Object>)own.get("ting");
        assertEquals(own.get("stateVersion"),ting.get("stateVersion"));
        assertEquals(0,ting.get("seatId"));
        assertEquals(2,count(ting,25));
        assertFalse(game.viewFor(20).containsKey("ting"));
        assertFalse(game.viewFor(99).containsKey("ting"));
        var oldActions = own.get("legalActions");
        var definitions = Map.of(Integer.toString(ROW),Map.of("array",POOL),
                "51008101",Map.of("array",List.of(1)), "51008201",Map.of("array",List.of(1)));
        for (boolean huHints : List.of(false, true)) {
            var selected = new LinkedHashMap<>(rows);
            selected.put("82", Map.of("ruleId",51008201,"array",List.of(1)));
            if (huHints) selected.put("81", Map.of("ruleId",51008101,"array",List.of(1)));
            var locked = Map.of("source",MahjongRuleConfig.SOURCE,"gameId",1000,
                    "valuesByType",selected,"definitions",definitions);
            saved.put("createRules",Map.of("playerNum",2,"setCount",8,"mahjongReferenceRules",locked));
            var view = provider.restoreAuthoritativeSession(saved).orElseThrow().viewFor(10);
            assertEquals(huHints, view.containsKey("ting"));
            assertEquals(oldActions, view.get("legalActions"));
        }
        var before = state(WAIT_25,OTHER,List.of(35,36,37,38),false,24,
                Map.of(),Set.of(),MahjongSuit.TONG,false);
        core.put("state",before.replaceAll(before.wall(),before.hands(),0,false,24,1,before.window(),
                false,-1,before.melds(),Set.of(),0,MahjongRegionalRules.OpeningSelections.empty()));
        assertFalse(provider.restoreAuthoritativeSession(saved).orElseThrow().viewFor(10).containsKey("ting"));
    }

    private static MahjongState state(List<Integer> own, List<Integer> other, List<Integer> wall,
                                     boolean drawn, int discard, Map<Integer,List<MahjongState.Meld>> melds,
                                     Set<Integer> winners, MahjongSuit missing, boolean finished) {
        return new MahjongState(wall,Map.of(0,own,1,other),0,drawn,discard,1,
                MahjongOperationWindow.empty(),finished,-1,melds,winners,drawn ? own.getLast() : 0,
                new MahjongRegionalRules.OpeningSelections(Map.of(),Map.of(0,missing,1,MahjongSuit.TONG)));
    }

    private static Map<String,Object> view(MahjongState state, Map<Integer,List<Integer>> rivers) {
        return MahjongTingProjection.forSeat(0,state,LEGAL,STOCK,rivers);
    }

    private static int count(Map<String,Object> projection, int tile) {
        return ((List<?>) projection.get("waiting")).stream().map(Map.class::cast)
                .filter(row -> row.get("tile").equals(tile)).mapToInt(row -> (Integer)row.get("unseen"))
                .findFirst().orElseThrow();
    }
}
