package com.aoo.bcg.poker.cx;

import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class CxRoomOwnerScopeTest {
    @Test void restoreCannotInferPlayerOwnershipFromCreatorOrSeatZero() {
        var game = new CxSession(9102,101,44,CxRules.from(Map.of("startPlayers",2,"roundCount",10)));
        assertFalse(game.hasPlayerOwner());
        game.bindPlayerOwner(101,true);
        assertTrue(game.hasPlayerOwner());
        var restored = CxSession.restore(game.authoritativeState());
        assertFalse(restored.hasPlayerOwner());
        assertThrows(SecurityException.class,()->restored.bindPlayerOwner(102,true));
        restored.bindPlayerOwner(101,false);
        assertFalse(restored.hasPlayerOwner());
        assertThrows(SecurityException.class,()->restored.bindPlayerOwner(101,true));
    }
}
