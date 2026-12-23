package com.aoo.bcg.mahjong;

import com.aoo.bcg.gamespi.AuthoritativeGameSession;
import com.aoo.bcg.gamespi.GameCategory;
import com.aoo.bcg.gamespi.GameCommandRequest;
import com.aoo.bcg.gamespi.GameDescriptor;
import com.aoo.bcg.gamespi.GameProvider;
import com.aoo.bcg.gamespi.RegionScope;
import com.aoo.bcg.gamespi.RoomCreationContext;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class MahjongDiscardClaimOptionsTest {
    private static final long ROOM = 100148L;
    private static final String VERSION = "mahjong1000-v1.0.0";
    private static final int TILE = 11;

    @Test void publishedDiscardOffersBothPengAndPointGangToTheSameSeat() {
        var session = openedClaim(3, List.of(39, 38), null);
        var view = session.viewFor(20);
        assertTrue(actions(view).containsAll(List.of("PENG", "GANG", "PASS")));
        assertEquals(List.of(Map.of("type", 2, "mahjongId", TILE)), view.get("gangCandidates"));
        assertFalse(actions(session.viewFor(10)).contains("GANG"));
        assertEquals(List.of(), session.viewFor(99).get("gangCandidates"));

        var afterGang = command(session, 1, "gang", Map.of("type", 2, "mahjongId", TILE,
                "stateVersion", session.stateVersion()));
        assertEquals(List.of(Map.of("operation", "GANG", "sourceSeat", 0,
                "tiles", List.of(TILE,TILE,TILE,TILE))), ((Map<?,?>) afterGang.get("melds")).get(1));
        assertEquals(38, afterGang.get("lastDrawnTile"));
        assertFalse(actions(afterGang).contains("PENG"));

        var separately = openedClaim(3, List.of(39, 38), null);
        var afterPeng = command(separately, 1, "peng", Map.of("consumedTiles", List.of(TILE,TILE)));
        assertEquals(List.of(Map.of("operation", "PENG", "sourceSeat", 0,
                "tiles", List.of(TILE,TILE,TILE))), ((Map<?,?>) afterPeng.get("melds")).get(1));
        assertEquals(0, afterPeng.get("lastDrawnTile"));
        assertFalse(((List<?>) afterPeng.get("gangCandidates")).contains(
                Map.of("type", 2, "mahjongId", TILE)));
    }

    @Test void twoCopiesOfferOnlyPengAndNoGangCandidate() {
        var session = openedClaim(2, List.of(39, 38), null);
        assertThrows(IllegalStateException.class, () -> command(session, 1, "gang", Map.of(
                "type", 2, "mahjongId", TILE, "stateVersion", session.stateVersion())));
        assertPengOnly(session);
    }

    @Test void thirdCopyCannotOfferPointGangWhenNoReplacementRemains() {
        var session = openedClaim(3, List.of(), null);
        assertThrows(IllegalStateException.class, () -> command(session, 1, "gang", Map.of(
                "type", 2, "mahjongId", TILE, "stateVersion", session.stateVersion())));
        assertPengOnly(session);
    }

    @Test void declaredMissingSuitRemainsIneligibleForEitherClaim() {
        var no = openedClaim(3, List.of(39, 38), MahjongSuit.WAN);
        assertFalse(actions(no.viewFor(20)).contains("PENG"));
        assertFalse(actions(no.viewFor(20)).contains("GANG"));
        assertEquals(List.of(), no.viewFor(20).get("gangCandidates"));

        var yes = openedClaim(3, List.of(39, 38), MahjongSuit.TONG);
        assertTrue(actions(yes.viewFor(20)).containsAll(List.of("PENG", "GANG")));
    }

    private void assertPengOnly(AuthoritativeGameSession session) {
        assertTrue(actions(session.viewFor(20)).contains("PENG"));
        assertFalse(actions(session.viewFor(20)).contains("GANG"));
        assertEquals(List.of(), session.viewFor(20).get("gangCandidates"));
    }

    private static List<?> actions(Map<String,Object> view) {
        return (List<?>) view.get("legalActions");
    }

    @SuppressWarnings("unchecked")
    private static AuthoritativeGameSession openedClaim(int copies, List<Integer> wall, MahjongSuit missing) {
        var descriptor = new GameDescriptor(1000,"mahjong1000","成都麻将",GameCategory.MAHJONG,
                "mahjong:xue-zhan",RegionScope.CITY,"SC","CD",VERSION);
        GameProvider provider = MahjongCatalogRuntimeRegistry.providerFor(descriptor).orElseThrow();
        var rows = Map.of(
                "10", Map.of("array", List.of(2,13,520028,3)),
                "8", Map.of("array", List.of(8,3)),
                "7", Map.of("array", List.of(3)),
                "2", Map.of("array", List.of(2)),
                "1", Map.of("array", List.of(missing == null ? 1 : 2)),
                "52", Map.of("array", List.of(10)));
        var references = Map.of("source", MahjongRuleConfig.SOURCE, "gameId", 1000,
                "valuesByType", rows, "definitions", Map.of("520028",
                        Map.of("array", java.util.stream.IntStream.range(0,27).boxed().toList())));
        var room = provider.createAuthoritativeSession(new RoomCreationContext(ROOM, 10,
                Map.of("playerNum", 2, "setCount", 8, "mahjongReferenceRules", references))).orElseThrow();

        var root = new LinkedHashMap<>(room.authoritativeState());
        var core = new LinkedHashMap<>((Map<String,Object>) root.get("mahjongAuthority"));
        var hand = new ArrayList<>(java.util.Collections.nCopies(copies,TILE));
        hand.addAll(List.of(12,14,16,18,19,21,23,25,27,29,34).subList(0,13-copies));
        var opponent = List.of(TILE,13,15,17,19,22,24,26,28,31,32,33,35,37);
        var starting = new MahjongState(wall, Map.of(0,opponent,1,List.copyOf(hand)), 0,true,
                0,-1,MahjongOperationWindow.empty(),false,-1);
        // Discarding seat must be allowed to discard TILE in the Dingque fixtures.
        if (missing != null) starting = starting.replaceAll(starting.wall(),starting.hands(),0,true,
                0,-1,starting.window(),false,-1,starting.melds(),starting.winners(),TILE,
                new MahjongRegionalRules.OpeningSelections(Map.of(),Map.of(0,MahjongSuit.WAN,1,missing)));
        core.put("state", starting);
        core.put("roundNo",1);
        core.put("players",Map.of(0,10L,1,20L));
        root.put("phase","PLAYING");
        root.put("roundNo",1);
        root.put("mahjongAuthority",core);
        var session = provider.restoreAuthoritativeSession(root).orElseThrow();
        command(session,0,"discard",Map.of("tile",TILE));
        return session;
    }

    private static Map<String,Object> command(AuthoritativeGameSession session, int seat, String action,
                                              Map<String,Object> payload) {
        long stateVersion = session.stateVersion();
        return session.execute(new GameCommandRequest("mahjong.mahjong1000.dispatch",action+"-"+stateVersion,
                stateVersion+1,ROOM,1,VERSION,Long.toString(10L+seat*10),seat,
                Map.of("action",action,"payload",payload))).body().asMap();
    }
}
