package com.aoo.bcg.poker;

import com.aoo.bcg.common.room.RoomOwnerBinding;
import com.aoo.bcg.gamespi.GameCommandRequest;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class RoomOwnerScopeTest {
    private PokerAuthoritativeSession room() {
        return new PokerAuthoritativeSession(91,20,4,13,new PaoDeKuaiFamily(PaoDeKuaiConfig.defaults()));
    }

    private GameCommandRequest command(String op, int seq, long actor, int seat) {
        return new GameCommandRequest("common.room."+op+"_req","op"+seq,seq,91,1,
                "pdk-v1",Long.toString(actor),seat,Map.of());
    }

    @Test void unknownAndClubNeverGrantCreatorPrivileges() {
        var game=room();
        assertFalse(game.hasPlayerOwner());
        assertThrows(SecurityException.class,()->game.execute(command("dissolve",1,20,0)));
        assertThrows(SecurityException.class,()->game.bindPlayerOwner(21,true));
        game.bindPlayerOwner(20,false);
        assertThrows(SecurityException.class,()->game.bindPlayerOwner(20,true));
        assertThrows(SecurityException.class,()->game.execute(command("dissolve",2,20,0)));
        assertFalse(game.viewFor(20).containsKey("selectedInitialHands"));
        assertEquals(0L,game.viewFor(20).get("playerOwnerId"));
        assertFalse(game.isTerminal());
    }

    @Test void verifiedPersonalCreatorOnlyAndNoTransferOnLeave() {
        var game=room();
        game.bindPlayerOwner(20,true);
        game.execute(command("join",1,21,1));
        assertEquals(20L,game.viewFor(21).get("playerOwnerId"));
        assertThrows(SecurityException.class,()->game.execute(command("dissolve",2,21,1)));
        game.execute(command("leave",3,20,0));
        assertEquals(0L,game.viewFor(21).get("playerOwnerId"));
        assertEquals(20L,game.authoritativeState().get("ownerId"));
        assertThrows(SecurityException.class,()->game.execute(command("dissolve",4,21,1)));
        var draft=room();
        RoomOwnerBinding.copyVerified(game,draft);
        draft.execute(command("dissolve",1,20,0));
        assertTrue(draft.isTerminal());
    }
}
