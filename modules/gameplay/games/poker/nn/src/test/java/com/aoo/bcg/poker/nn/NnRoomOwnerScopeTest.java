package com.aoo.bcg.poker.nn;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class NnRoomOwnerScopeTest {
    @Test void onlyVerifiedCreatorOrReadyClubSeatsMayStart() {
        for(boolean personal:new boolean[]{true,false}) {
            var game=new NnSession(298001,1001,77,NnRules.defaults());
            var authority=new NnAuthority(game,NnRules.PLAY_VERSION);
            int first=game.sit(1001,"a"), second=game.sit(1002,"b");
            assertEquals(0L,game.snapshotFor(1001).get("ownerPlayerId"));
            assertThrows(IllegalStateException.class,()->game.start(1001,"unknown"));
            authority.bindPlayerOwner(1001,personal);
            assertEquals(personal?1001L:0L,game.snapshotFor(1002).get("ownerPlayerId"));
            assertEquals(!personal,game.snapshotFor(1002).get("roundControlAllowed"));
            assertEquals(false,game.snapshotFor(9999).get("roundControlAllowed"));
            game.setReady(first,1001,true,"ready-a");
            assertThrows(IllegalStateException.class,()->game.start(1001,"early"));
            game.setReady(second,1002,true,"ready-b");
            if(personal)assertThrows(IllegalStateException.class,()->game.start(1002,"denied"));
            game.start(personal?1001:1002,"start");
            assertEquals(1,game.snapshotFor(1001).get("round"));
        }
    }
}
