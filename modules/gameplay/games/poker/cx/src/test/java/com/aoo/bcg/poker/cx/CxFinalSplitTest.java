package com.aoo.bcg.poker.cx;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class CxFinalSplitTest {
    private void split(CxCycleTest t, long id) {
        var hand = ((Map<?,?>) t.game.authoritativeState().get("hands")).get(t.seat(id));
        t.command(id,"split",Map.of("cards",hand));
    }

    @ParameterizedTest
    @ValueSource(booleans={false,true})
    void lastSplitCanRetryFromLastCommittedStateWithoutDoubleSettlement(boolean trustee) {
        var t = new CxCycleTest();
        t.create("ROOM_ROUNDS",2);
        t.game.withTimeoutTrustee(trustee ? 1 : -1);
        t.take(1,1000);
        t.take(2,1000);
        for(int round=1;round<10;round++) {
            t.deal();
            t.game.bet((int)t.view(1).get("currentSeat"),CxSession.BetAction.DROP,0,"drop"+round);
        }
        t.deal();
        for(int i=0;i<8 && "BETTING".equals(t.view(1).get("phase"));i++)
            t.game.bet((int)t.view(1).get("currentSeat"),CxSession.BetAction.FOLLOW,0,"follow"+i);
        assertEquals("SPLITTING",t.view(1).get("phase"));
        assertEquals(10,t.view(1).get("round"));
        split(t,1);
        var before = t.game.authoritativeState();
        var pending = (Map<?,?>) before.get("splitDeadlineEpochMillis");
        assertEquals(1,pending.size());
        var deadline = Instant.ofEpochMilli((long)pending.get(t.seat(2)));
        long version = t.game.stateVersion();
        Object previousDelta = null;
        // First outcome is discarded, as if the enclosing commit failed.
        for(int attempt=0;attempt<2;attempt++) {
            t.game = CxSession.restore(before);
            assertFalse(t.game.tickLifecycle(deadline.minusMillis(1)));
            assertEquals(before,t.game.authoritativeState());
            assertEquals(trustee,t.game.tickLifecycle(deadline));
            if(!trustee) {
                assertEquals(before,t.game.authoritativeState());
                split(t,2);
            }
            assertEquals(version+1,t.game.stateVersion());
            assertEquals("FINISHED",t.view(1).get("phase"));
            assertEquals(10,t.game.scoredRoundForPersistence());
            var after = t.game.authoritativeState();
            var rows = (Map<?,?>)((Map<?,?>)after.get("cxTable")).get("summaries");
            assertEquals(2,rows.size());
            long net=0;
            for(long id:List.of(1L,2L)) {
                var row = (Map<?,?>)rows.get(id);
                assertEquals(10,row.get("hands"));
                assertEquals(version+1,row.get("version"));
                assertEquals(id,row.get("playerId"));
                assertEquals(1000L+(long)row.get("net"),row.get("balance"));
                net+=(long)row.get("net");
            }
            assertEquals(0,net);
            if(attempt==0)previousDelta=after.get("lastDelta");
            else assertEquals(previousDelta,after.get("lastDelta"));
            var restored = CxSession.restore(after);
            assertFalse(restored.tickLifecycle(deadline.plusSeconds(60)));
            assertEquals(after,restored.authoritativeState());
        }
    }
}
