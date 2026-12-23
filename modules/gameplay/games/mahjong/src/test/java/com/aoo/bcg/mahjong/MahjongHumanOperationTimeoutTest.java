package com.aoo.bcg.mahjong;

import com.aoo.bcg.gamespi.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class MahjongHumanOperationTimeoutTest {
    private static final long ROOM=100110L;
    private static final String PLAY="mahjong1000-v1.0.0";

    @Test void expiredRealHumanDiscardTurnRemainsManualAndCannotReapplySameExpiry() {
        var game=start();
        var original=state(game);
        var due=game.operationDeadline().deadline();
        assertTrue(game.tickLifecycle(due));
        assertEquals(original,state(game),"expiry cannot select or discard a tile");
        assertFalse(game.tickLifecycle(due),"same timer window does not advance the count or cards");
        assertFalse(game.tickLifecycle(due.plusMillis(1)));
        int seat=game.operationDeadline().seatId();
        @SuppressWarnings("unchecked") var cards=(List<Integer>)((Map<?,?>)((Map<?,?>)game.viewFor(10+10L*seat).get("seats")).get(seat)).get("cards");
        assertFalse(cards.isEmpty());
        request(game,seat,1,"discard",Map.of("tile",cards.getFirst()));
        assertNotEquals(original,state(game),"human discard still works");
    }

    @Test void genuinelyHostedPlayerCanAutomaticallyCompleteTheirOwnTurn() {
        var game=start();
        int seat=game.operationDeadline().seatId();
        request(game,seat,1,"trusteeship",Map.of("trusteeship",true));
        Object original=state(game);
        assertTrue(game.tickLifecycle(game.operationDeadline().deadline()));
        assertNotEquals(original,state(game));
    }

    private static CatalogMahjongFamilySession start(){
        var input=GameIdentityPolicy.currentById(1000).orElseThrow();
        var descriptor=new GameDescriptor(input.gameId(),input.gameCode(),input.gameCode(),
                GameCategory.MAHJONG,input.family(),RegionScope.CITY,"SC","CD",input.playVersion());
        var provider=MahjongCatalogRuntimeRegistry.providerFor(descriptor).orElseThrow();
        var rows=Map.of("10",Map.of("array",List.of(2,7,520045,2)),
                "8",Map.of("array",List.of(8,3)),"7",Map.of("array",List.of(4)),
                "2",Map.of("array",List.of(2)),"1",Map.of("array",List.of(1)),
                "52",Map.of("array",List.of(10)), "71",Map.of("array",List.of(3)));
        var reference=Map.of("source",MahjongRuleConfig.SOURCE,"gameId",1000,"valuesByType",rows,
                "definitions",Map.of("520045",Map.of("array",java.util.stream.IntStream.range(0,18).boxed().toList())));
        var game=(CatalogMahjongFamilySession)provider.createAuthoritativeSession(new RoomCreationContext(ROOM,10,
                        Map.of("playerNum",2,"setCount",8,"mahjongReferenceRules",reference))).orElseThrow();
        request(game,0,0,"join",Map.of());request(game,1,0,"join",Map.of());
        request(game,0,0,"ready",Map.of());request(game,1,0,"ready",Map.of());request(game,0,0,"start",Map.of());
        return game;
    }

    private static Object state(CatalogMahjongFamilySession game){
        return ((Map<?,?>)game.authoritativeState().get("mahjongAuthority")).get("state");
    }

    private static void request(CatalogMahjongFamilySession game,int seat,int round,String action,Map<String,Object> data){
        long seq=game.stateVersion()+1;
        game.execute(new GameCommandRequest("common.room."+action+"_req","OP"+seq,seq,ROOM,round,
                PLAY,Long.toString(10+10L*seat),seat,data));
    }
}
