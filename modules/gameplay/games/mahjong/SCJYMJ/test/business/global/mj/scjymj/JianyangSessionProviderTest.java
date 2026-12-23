package business.global.mj.scjymj;

import com.aoo.bcg.gamespi.*;
import com.aoo.bcg.mahjong.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class JianyangSessionProviderTest {
    private final SCJYMJGameProvider provider = new SCJYMJGameProvider();
    private final String version = provider.descriptor().version();

    @ParameterizedTest @ValueSource(ints = {2, 3, 4})
    void fixedDealCanReconnectAndFinishWithOriginalPaymentLines(int seats) throws Exception {
        var initial = provider.createAuthoritativeSession(
                new RoomCreationContext(88, 880, Map.of("seatLimit", seats))).orElseThrow();
        assertEquals(seats, initial.authoritativeState().get("seatLimit"));
        List<Integer> hand = List.of(11,12,13,21,22,23,31,32,33,41,41,41,45,45);
        List<Integer> deck = new ArrayList<>(provider.mahjongFamily().tileSet(version).createWall());
        for (Integer tile : hand) assertTrue(deck.remove(tile));
        Map<Integer,List<Integer>> hands = new TreeMap<>();
        Map<Integer,Long> players = new TreeMap<>();
        hands.put(0, hand);
        players.put(0,880L);
        for (int seat = 1; seat < seats; seat++) {
            players.put(seat,880L + seat);
            hands.put(seat, List.copyOf(deck.subList(0,13)));
            deck.subList(0,13).clear();
        }
        var round = new MahjongState(deck,hands,0,true,-1,-1,MahjongOperationWindow.empty(),
                false,-1,Map.of(),Set.of(),45,MahjongRegionalRules.OpeningSelections.empty());
        Map<String,Object> saved = new LinkedHashMap<>(initial.authoritativeState());
        saved.put("players", players);
        saved.put("state", round);
        saved.put("roundNo", 1);
        saved.put("seed", 246L);
        var session = provider.restoreAuthoritativeSession(saved).orElseThrow();
        var room = new GameRoomHandle(88,628,version,session);
        assertEquals(session.viewFor(880), provider.reconnectViewProvider().orElseThrow().buildFor(880,room));
        provider.commandHandler().orElseThrow().handle(room, new GameCommandRequest(
                "mahjong.standard.hu_req","win",1,88,1,version,"880",0,Map.of("tile",45)));
        var settle = provider.settlementProvider().orElseThrow();
        var result = settle.settle(room,1);
        assertEquals((long)seats-1,result.scoreDelta().get(880L));
        for (int seat = 1; seat < seats; seat++) assertEquals(-1L,result.scoreDelta().get(880L+seat));
        ObjectMapper mapper = new ObjectMapper();
        @SuppressWarnings("unchecked")
        Map<String,Object> archive = mapper.readValue(mapper.writeValueAsBytes(session.authoritativeState()), Map.class);
        var resumed = provider.restoreAuthoritativeSession(archive).orElseThrow();
        assertEquals(session.authoritativeState(),resumed.authoritativeState());
        assertEquals(result, settle.settle(new GameRoomHandle(88,628,version,resumed),1));
        assertThrows(IllegalArgumentException.class, () -> settle.settle(new GameRoomHandle(88,628,"wrong",resumed),1));
        System.out.println("ROUND "+seats+" "+new TreeMap<>(result.scoreDelta()));
    }
}
