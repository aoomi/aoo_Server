package business.global.pk.zjh;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ZjhRoomOwnerScopeTest {
    @Test void onlyVerifiedCreatorOrReadyClubSeatsMayStart() {
        for(boolean personal:new boolean[]{true,false}) {
            var game=new ZjhTable(88,1001,8,77);
            var authority=new ZjhAuthoritativeSession(game);
            int first=game.sit(1001),second=game.sit(1002);
            assertEquals(0L,game.viewFor(1001).get("ownerPlayerId"));
            assertFalse(game.scopeBinding.permits(1001,1001));
            authority.bindPlayerOwner(1001,personal);
            assertEquals(personal?1001L:0L,game.viewFor(1002).get("ownerPlayerId"));
            assertEquals(!personal,game.viewFor(1002).get("roundControlAllowed"));
            assertEquals(false,game.viewFor(9999).get("roundControlAllowed"));
            game.ready(first,true);
            assertThrows(IllegalStateException.class,game::start);
            game.ready(second,true);
            game.start();
            assertEquals(1,game.roundNo());
        }
    }
}
