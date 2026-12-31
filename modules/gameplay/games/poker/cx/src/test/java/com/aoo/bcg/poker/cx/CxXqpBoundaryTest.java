package com.aoo.bcg.poker.cx;

import com.aoo.bcg.gamespi.time.AuthoritativeTimeSource;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CxXqpBoundaryTest {
    private CxCycleTest table(int count, Map<String,Object> opts){
        var t=new CxCycleTest();
        var rules=new HashMap<>(opts);
        rules.put("roundCount",10);
        t.game=new CxSession(1001,91,17,CxRules.forCreation(rules),new AuthoritativeTimeSource(t.time),57);
        for(int id=1;id<=count;id++)t.take(id,100);
        return t;
    }

    @Test void onePointFloorAppliesToActualFollowAndCarriesBaseToNextStreet(){
        for(boolean forced:List.of(false,true)){
            var t=table(2,Map.of("everyHandMango",false,"eachPlayerMustFollow",forced,"mangoScore",1,"openingBet",1));
            t.deal();
            for(int move=0;move<2;move++){
                int seat=(int)t.view(91).get("currentSeat");
                long player=(long)((Map<?,?>)t.view(91).get("players")).get(seat);
                assertEquals(1,t.view(player).get("followAmount"));
                if(forced&&move==0)t.tick(1);
                else t.command(player,"bet",Map.of("action","FOLLOW","amount",0));
                assertEquals(1,((Map<?,?>)t.view(91).get("bets")).get(seat));
            }
            t.game=CxSession.restore(t.game.authoritativeState());
            int seat=(int)t.view(91).get("currentSeat");
            long player=(long)((Map<?,?>)t.view(91).get("players")).get(seat);
            assertEquals(3,t.view(player).get("followAmount"));
            t.game.bet(seat,CxSession.BetAction.FOLLOW,0,"third");
            assertEquals(4,((Map<?,?>)t.view(91).get("bets")).get(seat));
        }
    }

    @Test void fireproofDealExposesOnlyFirstTwoOwnHandsIncludingOnReconnect(){
        for(boolean protectedDeal:List.of(false,true)){
            var t=table(4,Map.of("fireproofCard",protectedDeal));
            t.tick(2500);t.tick(2000);
            var state=t.game.authoritativeState();
            assertEquals("DEALING",state.get("phase"));
            var seats=new ArrayList<Integer>();
            for(int id=1;id<=4;id++)seats.add(t.seat(id));
            Collections.sort(seats);
            int banker=seats.indexOf(state.get("bankerSeat"));
            var open=Set.of(seats.get((banker+1)%4),seats.get((banker+2)%4));
            for(var game:List.of(t.game,CxSession.restore(state))){
                for(long id:List.of(1L,2L,3L,4L,91L)){
                    var visible=(Map<?,?>)game.viewFor(id).get("hands");
                    for(int seat:seats){
                        boolean own=t.seat(id)==seat;
                        boolean show=own&&(!protectedDeal||open.contains(seat));
                        assertEquals(show?((Map<?,?>)state.get("hands")).get(seat):List.of(0,0),visible.get(seat));
                    }
                }
            }
            t.tick(500);
            assertEquals(seats.get((banker+1)%4),t.view(91).get("currentSeat"));
        }
    }

    @Test void rejectZeroOnlyOnNewLocksAndRestoreOldBettingWithoutRewritingHistory(){
        for(int[] values:new int[][]{{0,0},{0,1},{1,0},{2,1},{-1,1}}){
            var raw=Map.of("mangoScore",values[0],"openingBet",values[1]);
            assertThrows(IllegalArgumentException.class,()->CxRules.forCreation(raw));
        }
        var t=new CxCycleTest();
        var old=CxRules.restoreFrom(Map.of("settlementMode","ROOM_ROUNDS","roomRoundCount",10,
            "mangoScore",0,"openingBet",0,"eachPlayerMustFollow",true));
        t.game=new CxSession(1001,91,17,old,new AuthoritativeTimeSource(t.time),57);
        t.take(1,100);t.take(2,100);t.deal();
        var state=new LinkedHashMap<>(t.game.authoritativeState());
        state.put("betTarget",0);
        t.game=CxSession.restore(state);
        assertEquals(state,t.game.authoritativeState());
        int seat=(int)t.view(91).get("currentSeat");
        t.tick(1);
        assertEquals(1,((Map<?,?>)t.view(91).get("bets")).get(seat));
    }

    @Test void zeroRaiseCannotMutateAndKnockUsesAvailableBalance(){
        var t=table(2,Map.of("mangoScore",1,"openingBet",1));
        t.deal();
        int seat=(int)t.view(91).get("currentSeat");
        var state=t.game.authoritativeState();
        assertThrows(IllegalArgumentException.class,()->t.game.bet(seat,CxSession.BetAction.RAISE,0,"bad"));
        assertEquals(state,t.game.authoritativeState());
        t.game.bet(seat,CxSession.BetAction.ALL_IN,0,"knock");
        assertEquals(98,((Map<?,?>)t.view(91).get("bets")).get(seat));
    }
}
