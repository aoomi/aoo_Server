package com.aoo.bcg.poker.cx;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class CxRoundBoundaryTest {
    private CxCycleTest table(String mode) {
        var t=new CxCycleTest();
        t.create(mode,2);
        t.take(1,200);
        t.take(2,200);
        t.deal();
        return t;
    }

    @ParameterizedTest
    @ValueSource(strings={"ROOM_ROUNDS","PLAYER_TIME","PLAYER_ROUNDS"})
    void nextHandDoesNotProjectOldSplitOrDeductLastWager(String mode) {
        var t=table(mode);
        for(int i=0;i<8 && "BETTING".equals(t.view(1).get("phase"));i++)
            t.game.bet((int)t.view(1).get("currentSeat"),CxSession.BetAction.FOLLOW,0,"call"+i);
        t.game.delaySplit(t.seat(1),"delay");
        for(long id:List.of(1L,2L)){
            int seat=t.seat(id);
            var cards=(List<?>)((Map<?,?>)t.game.authoritativeState().get("hands")).get(seat);
            t.game.split(seat,cards.stream().map(Integer.class::cast).toList(),"split"+id);
        }
        var end=t.view(1);
        assertEquals("ROUND_SETTLEMENT",end.get("phase"));
        int oldBanker=(int)end.get("bankerSeat");
        var balance=((Map<?,?>)end.get("scores")).get(t.seat(1));
        assertEquals(balance,end.get("viewerAvailableScore"));
        assertEquals(2,((Map<?,?>)end.get("lastDelta")).size());
        assertEquals(2,((Map<?,?>)end.get("handPlayers")).size());
        t.tick(2500);
        var authority=t.game.authoritativeState();
        assertEquals(end.get("lastDelta"),authority.get("lastDelta"));
        assertEquals(oldBanker,authority.get("bankerSeat"));
        for(var view:List.of(t.view(1),CxSession.restore(authority).viewFor(1))){
            assertEquals("BASE_AND_MANGO",view.get("phase"));
            assertEquals(-1,view.get("bankerSeat"));
            assertEquals(balance,view.get("viewerAvailableScore"));
            for(var field:List.of("betTarget","followAmount","minimumRaiseTarget"))assertEquals(0,view.get(field),field);
            for(var field:List.of("hands","bets","committed","lastDelta","handPlayers","splitDelayCounts","splitDeadlineEpochMillis"))
                assertEquals(Map.of(),view.get(field),field);
            assertEquals(List.of(),view.get("roundSeats"));
            assertEquals(end.get("mangoPool"),view.get("mangoPool"));
        }
        t.tick(2000);
        assertNotEquals(oldBanker,t.view(1).get("bankerSeat"));
        assertEquals(2,((List<?>)t.view(1).get("roundSeats")).size());
        assertEquals((long)balance-4,t.view(1).get("viewerAvailableScore"));
    }

    @Test void unusedPresetEndsAtSettlementAndChairCannotInheritBanker(){
        var t=table("PLAYER_ROUNDS");
        int banker=(int)t.view(1).get("bankerSeat");
        long id=(long)((Map<?,?>)t.view(1).get("players")).get(banker);
        t.game.presetBet(banker,2,"preset");
        t.game.bet((int)t.view(1).get("currentSeat"),CxSession.BetAction.DROP,0,"drop");
        assertEquals(Map.of(),t.view(id).get("presetBetTypes"));
        t.stand(id);
        for(long next=3;next<=9;next++){
            t.take(next,100);
            if(t.seat(next)==banker)break;
        }
        assertTrue(((Map<?,?>)t.view(91).get("players")).containsKey(banker));
        assertEquals(id,((Map<?,?>)t.view(91).get("handPlayers")).get(banker));
        assertEquals(-1,t.view(91).get("bankerSeat"));
        assertEquals(banker,t.game.authoritativeState().get("bankerSeat"));
        t.deal();
        assertNotEquals(banker,t.view(91).get("bankerSeat"));
    }

    @ParameterizedTest
    @ValueSource(strings={"ROOM_ROUNDS","PLAYER_ROUNDS","PLAYER_TIME"})
    void trusteeFollowsThePlayerCycleNotTheRetainedSeat(String mode){
        var t=table(mode);
        t.game.withTimeoutTrustee(1);
        int rounds=mode.equals("PLAYER_TIME")?4:10;
        for(int i=0;i<rounds;i++){
            if(i>0)t.deal();
            if(i==3){
                assertEquals(2,((List<?>)t.view(1).get("hostingSeats")).size());
                assertEquals(t.view(1).get("hostingSeats"),CxSession.restore(t.game.authoritativeState()).viewFor(1).get("hostingSeats"));
            }
            t.tick(i==3 && mode.equals("PLAYER_TIME")?1810000:11000);
            t.tick(11000);
        }
        assertEquals(List.of(),t.view(1).get("hostingSeats"));
        assertEquals(Map.of(),t.game.authoritativeState().get("timeoutCounts"));
        if(mode.equals("ROOM_ROUNDS")){
            assertEquals("FINISHED",t.view(1).get("phase"));
            return;
        }
        long pool=(long)t.view(1).get("mangoPool");
        for(long id=1;id<=2;id++){
            assertEquals(true,t.view(id).get("canRenew"));
            t.command(id,"rebuy",Map.of("carryScore",100));
            assertEquals(0,t.cycle(id).get("hands"));
        }
        assertEquals(pool,t.view(1).get("mangoPool"));
        t.deal();
        assertFalse(t.game.tickLifecycle(t.time.instant().plusMillis(1)));
        assertEquals(Map.of(),t.view(1).get("lastBetActions"));
    }
}
