package com.aoo.bcg.poker.cx;

import com.aoo.bcg.gamespi.time.AuthoritativeTimeSource;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class CxXqpActionTest {
    private final CxCycleTest t=new CxCycleTest();
    private int op;

    private void start(int players, Map<String,Object> chosen, long... balances){
        Map<String,Object> opts=new LinkedHashMap<>(chosen);
        opts.put("roundCount",10);
        t.game=new CxSession(1001,91,17,CxRules.forCreation(opts),
                new AuthoritativeTimeSource(t.time),57).withTimeoutTrustee(-1);
        for(int i=0;i<players;i++)t.take(i+1,balances.length>i?balances[i]:100L);
        t.deal();
    }
    private int turn(){return (int)t.view(91).get("currentSeat");}
    private long actor(){return (long)((Map<?,?>)t.view(91).get("players")).get(turn());}
    private void move(CxSession.BetAction action,int amount){t.game.bet(turn(),action,amount,"act"+(++op));}
    private void follow(){move(CxSession.BetAction.FOLLOW,0);}
    private void restore(){t.game=CxSession.restore(t.game.authoritativeState());}
    private List<?> cards(long viewer,int seat){return (List<?>)((Map<?,?>)t.view(viewer).get("hands")).get(seat);}
    private void twoHands(List<Integer> first,List<Integer> second,boolean knock){
        var snapshot=new LinkedHashMap<>(t.game.authoritativeState());
        int a=turn(),b=(int)snapshot.get("bankerSeat");
        var hands=Map.of(a,first.subList(0,2),b,second.subList(0,2));
        var deck=new ArrayList<Integer>();
        for(Object key:(List<?>)snapshot.get("roundSeats"))deck.addAll(hands.get(key));
        if(knock){deck.addAll(first.subList(2,4));deck.addAll(second.subList(2,4));}
        else for(int i=2;i<4;i++){deck.add(first.get(i));deck.add(second.get(i));}
        assertEquals(8,new HashSet<>(deck).size());
        for(Object item:(List<?>)snapshot.get("deck"))if(!deck.contains(item))deck.add((Integer)item);
        assertEquals(32,deck.size());
        snapshot.put("hands",hands);
        snapshot.put("deck",deck);
        t.game=CxSession.restore(snapshot);
    }

    @Test void doubleFlowerChecksCloseHandWithoutWaitingForASeatOrHosting(){
        start(2,Map.of());
        twoHands(List.of(110,210,111,105),List.of(310,410,311,106),false);
        follow();follow();
        assertEquals("ROUND_SETTLEMENT",t.view(91).get("phase"));
        assertEquals(2,((List<?>)t.view(91).get("threeFlowerSeats")).size());
        assertEquals(Map.of(1L,-3L,2L,-3L),t.view(91).get("lastDelta"));
        assertEquals(6L,t.view(91).get("mangoPool"));
        assertEquals(1,t.game.scoredRoundForPersistence());
        assertEquals(List.of(),t.view(91).get("hostingSeats"));
        restore();
        assertEquals("ROUND_SETTLEMENT",t.view(91).get("phase"));
    }

    @ParameterizedTest @ValueSource(booleans={true,false})
    void checkThenDropRefundsBaseAndKeepsTheMangoPool(boolean raise){
        start(2,Map.of("restMango",raise));
        int first=turn();
        long player=actor();
        move(CxSession.BetAction.REST,0);
        int dropped=turn();
        long other=actor();
        move(CxSession.BetAction.DROP,0);
        for(int pass=0;pass<2;pass++){
            assertEquals(6L,t.view(91).get("mangoPool"));
            assertEquals(raise?1:0,t.view(91).get("upMangoLevel"));
            assertEquals(Map.of(1L,-3L,2L,-3L),t.view(91).get("lastDelta"));
            assertFalse(cards(player,first).contains(0));
            assertFalse(cards(other,dropped).contains(0));
            assertEquals(List.of(0,0),cards(player,dropped));
            assertEquals(List.of(0,0),cards(other,first));
            assertEquals(List.of(0,0),cards(91,dropped));
            assertFalse(t.view(91).containsKey("deck"));
            restore();
        }
    }

    @Test void publicThirdCardSurvivesAFoldWhileOriginalTwoStayHidden(){
        start(2,Map.of());
        twoHands(List.of(202,402,105,107),List.of(212,412,109,106),false);
        follow();follow();
        int dropped=turn();
        long player=actor();
        List<?> original=cards(player,dropped);
        move(CxSession.BetAction.DROP,0);
        restore();
        assertEquals(original,cards(player,dropped));
        assertEquals(List.of(0,0,original.get(2)),cards(3-player,dropped));
        assertEquals(cards(3-player,dropped),cards(91,dropped));
    }

    @Test void exactFollowExhaustsBothPlayersAndDealsToFour(){
        start(2,Map.of("mangoScore",2,"firstRoundCanRest",false),6,6);
        assertEquals(3,t.view(actor()).get("followAmount"));
        follow();restore();follow();
        assertEquals("SPLITTING",t.view(91).get("phase"));
        assertEquals(2,((List<?>)t.view(91).get("allInSeats")).size());
        for(long id:List.of(1L,2L)){
            assertEquals(4,cards(id,t.seat(id)).size());
            assertEquals(0L,t.view(id).get("viewerAvailableScore"));
        }
    }

    @Test void followUsesPoolThenPreviousStreetAndReopensOnlyAtDoubleExposure(){
        start(2,Map.of("firstRoundCanRest",false));
        twoHands(List.of(202,402,105,107),List.of(212,412,109,106),false);
        assertEquals(5,t.view(actor()).get("followAmount"));
        follow();
        assertEquals(11,t.view(actor()).get("minimumRaiseTarget"));
        assertThrows(IllegalArgumentException.class,()->move(CxSession.BetAction.RAISE,10));
        follow();restore();
        assertEquals(11,t.view(actor()).get("followAmount"));
        follow();restore();
        assertEquals(11,t.view(actor()).get("followAmount"));
        assertEquals(33,t.view(actor()).get("minimumRaiseTarget"));
        follow();
        assertEquals(33,t.view(actor()).get("followAmount"));
    }

    @Test void timeoutPairsAcrossDealtOrderWhilePublicSplitOnlyShowsAfterReveal(){
        start(2,Map.of());
        twoHands(List.of(203,104,506,109),List.of(212,202,412,402),true);
        int first=turn();
        move(CxSession.BetAction.ALL_IN,0);move(CxSession.BetAction.ALL_IN,0);
        var snapshot=t.game.authoritativeState();
        var deadline=Collections.max(((Map<?,?>)snapshot.get("splitDeadlineEpochMillis")).values()
                .stream().map(v->(long)v).toList());
        var due=java.time.Instant.ofEpochMilli(deadline);
        assertFalse(t.game.tickLifecycle(due));
        t.game=CxSession.restore(snapshot).withTimeoutTrustee(1);
        assertTrue(t.game.tickLifecycle(due));
        assertEquals(List.of(0,0,506,109),cards(91,first));
        assertTrue(t.game.tickLifecycle(due));
        assertEquals("ROUND_SETTLEMENT",t.view(91).get("phase"));
        assertEquals(List.of(203,506),cards(91,first).subList(0,2));
        restore();
        assertEquals(List.of(203,506),cards(91,first).subList(0,2));
    }

    @Test void incompleteKnockDoesNotReopenAnEarlierWagerInThreeHandedPlay(){
        start(3,Map.of("firstRoundCanRest",false));
        // With a short stack in the middle, the previous bettor may call or drop only.
        var order=new ArrayList<>(((Map<?,?>)t.view(91).get("players")).keySet()
                .stream().map(x->(int)x).sorted().toList());
        int first=turn(), middle=order.get((order.indexOf(first)+1)%3);
        var state=new LinkedHashMap<>(t.game.authoritativeState());
        var scores=new LinkedHashMap<Object,Object>((Map<?,?>)state.get("scores"));
        scores.put(middle,15L);
        state.put("scores",scores);
        t.game=CxSession.restore(state);
        follow();
        move(CxSession.BetAction.ALL_IN,0);
        follow();
        assertEquals(first,turn());
        assertEquals(3,t.view(actor()).get("followAmount"));
        assertEquals(List.of("DROP","FOLLOW"),t.view(actor()).get("allowedBetActions"));
        var before=t.game.authoritativeState();
        assertThrows(IllegalArgumentException.class,()->move(CxSession.BetAction.ALL_IN,0));
        assertEquals(before,t.game.authoritativeState());
    }

    @Test void openingFollowsExistingPoolAndRaisesAreCumulativeWithoutTheAnte(){
        start(2,Map.of("restMango",false));
        move(CxSession.BetAction.REST,0);move(CxSession.BetAction.REST,0);
        t.deal();
        assertEquals(6L,t.view(91).get("mangoPool"));
        assertEquals(11,t.view(actor()).get("followAmount"));
        move(CxSession.BetAction.RAISE,96-3);
        assertEquals(1,((List<?>)t.view(91).get("allInSeats")).size());
    }

    @Test void checkOpeningAcrossTableSizesEveryHandAndWithKnocks(){
        for(int players=2;players<=8;players++){
            for(int scenario=0;scenario<20;scenario++){
                var rules=Map.<String,Object>of("roundCount",10,"firstRoundCanRest",false,
                        "eachPlayerMustFollow",scenario%2==0,"everyHandMango",scenario%3!=0);
                var clock=new CxCycleTest();
                clock.game=new CxSession(1001,91,scenario,CxRules.forCreation(rules),
                        new AuthoritativeTimeSource(clock.time),57).withTimeoutTrustee(-1);
                for(int i=1;i<=players;i++)clock.take(i,5+(i*37+scenario*11)%95);
                clock.deal();
                int step=0;
                while("BETTING".equals(clock.view(91).get("phase"))){
                    assertTrue(step++<80);
                    int seat=(int)clock.view(91).get("currentSeat");
                    assertTrue(seat>=0);
                    long id=(long)((Map<?,?>)clock.view(91).get("players")).get(seat);
                    List<?> actions=(List<?>)clock.view(id).get("allowedBetActions");
                    String action=actions.contains("FOLLOW")?"FOLLOW":"ALL_IN";
                    assertTrue(actions.contains(action),actions.toString());
                    clock.game.bet(seat,CxSession.BetAction.valueOf(action),0,"follow-"+step);
                    clock.game=CxSession.restore(clock.game.authoritativeState());
                }
                if("SPLITTING".equals(clock.view(91).get("phase"))){
                    var hands=(Map<?,?>)clock.game.authoritativeState().get("hands");
                    for(Object key:((Map<?,?>)clock.view(91).get("splitDeadlineEpochMillis")).keySet()){
                        List<Integer> cards=((List<?>)hands.get(key)).stream().map(Integer.class::cast).toList();
                        clock.game.split((int)key,cards,"split-"+key);
                    }
                }
                assertEquals("ROUND_SETTLEMENT",clock.view(91).get("phase"));
                assertTrue(clock.game.invariantViolations().isEmpty());
            }
        }
    }
}
