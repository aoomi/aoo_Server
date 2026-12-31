package com.aoo.bcg.poker.cx;

import static org.junit.jupiter.api.Assertions.*;
import com.aoo.bcg.gamespi.GameCommandRequest;
import com.aoo.bcg.gamespi.time.AuthoritativeTimeSource;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;

/** Regression cases are based on NewServer CXRoom/CXRole and RoomHandler, not UI defaults. */
class CxReferenceGameplayTest {
    private final CxHandEvaluator evaluator=new CxHandEvaluator();
    private final CxSettlementEngine engine=new CxSettlementEngine();
    private CxHandEvaluator.PairRank pair(int point){return new CxHandEvaluator.PairRank(100,point,1,List.of(104,105),0);}
    private CxHandEvaluator.SplitRank rank(int head,int tail){return new CxHandEvaluator.SplitRank(pair(head),pair(tail));}
    private CxSettlementEngine.Player player(int seat,int head,int tail,long bet){return new CxSettlementEngine.Player(seat,100+seat,100,0,bet,false,false,rank(head,tail));}

    @Test void crossedHeadAndTailDoNotTransferCompetitiveStakes(){
        var result=engine.settle(List.of(player(0,9,2,500),player(1,7,5,500)),false);
        assertEquals(Map.of(100L,0L,101L,0L),result.scoreDelta());
    }
    @Test void sameTailIsBrokenByHeadAndBothBiggerPairsWin(){
        assertEquals(Map.of(100L,600L,101L,-600L),engine.settle(List.of(player(0,9,5,500),player(1,8,5,500)),false).scoreDelta());
        assertEquals(Map.of(100L,600L,101L,-600L),engine.settle(List.of(player(0,9,5,500),player(1,7,2,500)),false).scoreDelta());
    }
    @Test void mangoPayoutIncludesBaseAndContinuesToNextTailWhenTopStakeIsCapped(){
        var result=engine.settle(List.of(player(0,9,3,100),player(1,8,2,900)),false,2000);
        assertEquals(1000,result.mangoPool());
        // Top receives 200 mango and wins 200; second receives the remaining 800 mango.
        assertEquals(Map.of(100L,400L,101L,600L),result.scoreDelta());
    }
    @Test void headBigReferenceRefundIsExplicitAndNotSilentlyChargedToOtherPlayers(){
        var result=engine.settle(List.of(player(0,9,2,500),player(1,7,5,500)),true);
        assertEquals(Map.of(100L,100L,101L,0L),result.scoreDelta());
        assertEquals(100,result.baseRefund());
    }
    @Test void generatedSettlementsMatchFrozenReferenceIncludingTiesDropsFlowersAndUnequalStakes(){
        Random random=new Random(2999);
        for(int sample=0;sample<1500;sample++){
            List<CxSettlementEngine.Player> players=new ArrayList<>();int count=2+random.nextInt(7);
            for(int seat=0;seat<count;seat++){
                int t=random.nextInt(6),h=t+random.nextInt(10-t);
                boolean drop=seat>1&&random.nextInt(5)==0,flower=!drop&&seat>1&&random.nextInt(8)==0;
                players.add(new CxSettlementEngine.Player(seat,100+seat,100,random.nextInt(4)*100,
                        (1+random.nextInt(15))*100,drop,flower,drop||flower?null:rank(h,t)));
            }
            boolean headBig=random.nextBoolean();long pool=random.nextInt(20)*100;
            var expected=NewServerSettlementOracle.settle(players,headBig,pool);
            var actual=engine.settle(players,headBig,pool);
            assertEquals(expected.delta(),actual.scoreDelta(),"reference delta sample="+sample+" players="+players);
            assertEquals(expected.pool(),actual.mangoPool(),"reference pool sample="+sample);
        }
    }
    @Test void firstActionIsAfterBankerAndSubsequentRoundBankerAdvancesToLargerSeat(){
        CxSession session=start(Map.of(),4);int banker=number(session,"bankerSeat");
        List<Integer> seats=seats(session);assertEquals(next(banker,seats),number(session,"currentSeat"));
        restAll(session);
        command(session,seats.getFirst(),"continue",Map.of());
        assertEquals(next(banker,seats),number(session,"bankerSeat"));
        assertEquals(next(number(session,"bankerSeat"),seats),number(session,"currentSeat"));
        assertEquals(session.authoritativeState(),CxSession.restore(session.authoritativeState()).authoritativeState());
    }
    @Test void singleSurvivorAndThreeFlowerRefundBranchesMatchReference(){
        for(int sample=0;sample<60;sample++){
            var a=player(0,9,2,100*(1+sample%8));
            var drop=new CxSettlementEngine.Player(1,101,100,100,700,true,false,null);
            var flower=new CxSettlementEngine.Player(2,102,100,100,900,false,true,null);
            for(var players:List.of(List.of(a,drop),List.of(a,drop,flower),List.of(drop,flower,
                    new CxSettlementEngine.Player(3,103,100,100,600,false,true,null)))){
                var expected=NewServerSettlementOracle.settle(players,true,1200);
                var actual=engine.settle(players,true,1200);
                assertEquals(expected.delta(),actual.scoreDelta());assertEquals(expected.pool(),actual.mangoPool());
            }
        }
    }
    @Test void strongestNewlyDealtSingleActsFirstWithReferenceTieOrder(){
        CxSession session=start(Map.of("fireproofCard",false),4);
        Map<String,Object> state=new LinkedHashMap<>(session.authoritativeState());
        List<Integer> dealOrder=after(number(session,"bankerSeat"),seats(session));
        state.put("deck",List.of(105,212,412,107,108,109,110,111));state.put("deckCursor",0);
        Map<Integer,List<Integer>> hands=new LinkedHashMap<>();
        for(int i=0;i<dealOrder.size();i++)hands.put(dealOrder.get(i),List.of(104+i*100,106+i*100));
        state.put("hands",hands);session=CxSession.restore(state);
        followPhase(session);
        assertEquals(dealOrder.get(1),number(session,"currentSeat"),"212 and 412 tie; first in banker-relative deal order wins");
        for(int i=0;i<4;i++)assertEquals(List.of(105,212,412,107).get(i),hand(session,dealOrder.get(i)).get(2));
    }
    @Test void dropsAndRaisesAdvanceThroughSparsePhysicalSeats(){
        CxSession session=start(Map.of(),4);List<Integer> seats=seats(session);
        int first=number(session,"currentSeat");session.bet(first,CxSession.BetAction.FOLLOW,0,"follow-first");
        int second=next(first,seats);assertEquals(second,number(session,"currentSeat"));
        session.bet(second,CxSession.BetAction.RAISE,23,"raise-second");
        assertEquals(next(second,seats),number(session,"currentSeat"));
        int third=number(session,"currentSeat");session.bet(third,CxSession.BetAction.DROP,0,"drop-third");
        assertEquals(next(third,seats),number(session,"currentSeat"));
    }
    @Test void everyHandMangoOffDoesNotChargeInitialOrUnraisedHands(){
        CxSession session=start(Map.of("everyHandMango",false),2);
        assertTrue(values(session,"mangos").values().stream().allMatch(n->n.intValue()==0));
        restAll(session);command(session,seats(session).getFirst(),"continue",Map.of());
        assertTrue(values(session,"mangos").values().stream().allMatch(n->n.intValue()==0));
        restAll(session);command(session,seats(session).getFirst(),"continue",Map.of());
        assertTrue(values(session,"mangos").values().stream().allMatch(n->n.intValue()==0));
    }
    @Test void restMangoOffStillContributesCurrentMangoButDoesNotRaiseNextRound(){
        CxSession session=start(Map.of("restMango",false),2);restAll(session);
        assertEquals(6L,session.authoritativeState().get("mangoPool"));
        assertEquals(0,number(session,"upMangoLevel"));
        assertTrue(values(session,"lastDelta").values().stream().allMatch(n->n.longValue()==-3));
    }
    @Test void beatMangoOffDoesNotRaiseAndNoRaiseModeStillKeepsMangoContributions(){
        CxSession session=start(Map.of("beatMango",false),4);
        int first=number(session,"currentSeat");session.bet(first,CxSession.BetAction.RAISE,11,"raise-no-beat");
        while("BETTING".equals(session.authoritativeState().get("phase")))session.bet(number(session,"currentSeat"),CxSession.BetAction.DROP,0,"drop-no-beat-"+session.stateVersion());
        assertEquals(0,number(session,"upMangoLevel"));assertEquals(-1,number(session,"mangoExemptSeat"));
        CxSession noRaise=start(Map.of("mangoRaise",0),2);restAll(noRaise);
        assertEquals(0,number(noRaise,"upMangoLevel"));assertEquals(6L,noRaise.authoritativeState().get("mangoPool"));
    }
    @Test void unactedBeatenMangoWinnerDoesNotCollectPoolUntilARealBetWasMade(){
        CxSession session=start(Map.of(),4);List<Integer> order=after(number(session,"bankerSeat"),seats(session));
        for(int i=0;i<3;i++)session.bet(order.get(i),CxSession.BetAction.DROP,0,"unacted-drop-"+i);
        assertEquals(12L,session.authoritativeState().get("mangoPool"));
        int winner=order.getLast();assertEquals(winner,number(session,"mangoExemptSeat"));
        assertEquals(0L,((Map<?,?>)session.authoritativeState().get("lastDelta")).get(id(session,winner)));
    }
    @Test void rollingMangoDoublesAndALateJoinerCatchesUpWithoutRechargingExistingParticipation(){
        CxSession session=start(Map.of("mangoFlipMode","ROLLING"),2);restAll(session);
        session.sit(199L,100L,"late-join");int late=values(session,"players").entrySet().stream().filter(e->e.getValue().longValue()==199).findFirst().orElseThrow().getKey();
        command(session,seats(session).getFirst(),"continue",Map.of());
        assertEquals(9,values(session,"mangos").get(late).intValue());
        for(int seat:seats(session))if(seat!=late)assertEquals(6,values(session,"mangos").get(seat).intValue());
        restAll(session);command(session,seats(session).getFirst(),"continue",Map.of());
        assertTrue(values(session,"mangos").values().stream().allMatch(n->n.intValue()==12));
    }
    @Test void beatenMangoWinnerIsExemptFromRaisedMangoAndRestoreKeepsExemption(){
        CxSession session=start(Map.of(),4);int winner=number(session,"currentSeat");
        session.bet(winner,CxSession.BetAction.RAISE,11,"raise-winner");
        while("BETTING".equals(session.authoritativeState().get("phase")))session.bet(number(session,"currentSeat"),CxSession.BetAction.DROP,0,"drop-"+session.stateVersion());
        assertEquals(winner,number(session,"mangoExemptSeat"));session=CxSession.restore(session.authoritativeState());
        command(session,winner,"continue",Map.of());
        assertEquals(3,values(session,"mangos").get(winner).intValue());
        for(int seat:seats(session))if(seat!=winner)assertEquals(6,values(session,"mangos").get(seat).intValue());
    }
    @Test void raisedMangoTracksAllUnpaidLevelsAfterCapAndRetainsParticipationHistory(){
        CxSession session=start(Map.of("mangoRaise",1),2);
        for(int round=0;round<3;round++){
            restAll(session);command(session,seats(session).getFirst(),"continue",Map.of());
            assertTrue(values(session,"mangos").values().stream().allMatch(n->n.intValue()==6));
        }
        assertEquals(3,number(session,"upMangoLevel"));
        assertEquals(2,((List<?>)session.authoritativeState().get("playedSeats")).size());
    }
    @Test void fireproofOnlyUnlocksSelfCurrentAndNextAndRestoresExactly(){
        CxSession session=start(Map.of("fireproofCard",true),4);List<Integer> seats=seats(session);
        int first=number(session,"currentSeat"),second=next(first,seats),third=next(second,seats);
        for(int seat:seats){List<Integer> visible=visible(session,seat,seat);assertEquals(seat==first||seat==second,visible.stream().anyMatch(c->c!=0));}
        assertEquals(List.of(0,0),visible(session,first,second));
        session=CxSession.restore(session.authoritativeState());assertEquals(List.of(0,0),visible(session,third,third));
        session.bet(first,CxSession.BetAction.FOLLOW,0,"unlock-next");
        assertEquals(hand(session,third),visible(session,third,third));
        followPhase(session);
        for(int seat:seats){List<Integer> opponent=visible(session,seats.getFirst(),seat);if(seat!=seats.getFirst())assertEquals(List.of(0,0,hand(session,seat).get(2)),opponent);}
    }
    @Test void fireproofOffShowsOwnInitialCardsAndPublicAddedCardsButNotOthersInitialCards(){
        CxSession session=start(Map.of("fireproofCard",false),4);
        for(int seat:seats(session))assertEquals(hand(session,seat),visible(session,seat,seat));
        followPhase(session);
        int seat=seats(session).getFirst();assertEquals(hand(session,seat).get(2),((List<?>)((Map<?,?>)session.viewFor(99999).get("hands")).get(seat)).get(2));
    }
    @Test void splitCanonicalizationKeepsOriginallyHiddenCardsHiddenUntilReveal(){
        CxSession session=start(Map.of("fireproofCard",false,"mangoScore",1),4);
        followPhase(session);followPhase(session);followPhase(session);
        assertEquals("SPLITTING",session.authoritativeState().get("phase"));
        int target=seats(session).getFirst(),viewer=seats(session).getLast();
        Map<String,Object> saved=new LinkedHashMap<>(session.authoritativeState());
        Map<Integer,List<Integer>> hands=new LinkedHashMap<>();for(int seat:seats(session))hands.put(seat,hand(session,seat));
        hands.put(target,List.of(105,107,203,506));saved.put("hands",hands);session=CxSession.restore(saved);
        List<Integer> publicCards=visible(session,viewer,target);
        assertEquals(List.of(0,0,203,506),publicCards);
        session.split(target,List.of(105,107,203,506),"split-public-order");
        assertEquals(List.of(203,506,105,107),hand(session,target));
        assertEquals(publicCards,visible(session,viewer,target));
        assertFalse(session.viewFor(id(session,viewer)).containsKey("splitDealOrder"));
        assertEquals(publicCards,visible(CxSession.restore(session.authoritativeState()),viewer,target));
        // Old snapshots never recorded original positions after canonical splitting.
        Map<String,Object> legacy=new LinkedHashMap<>(session.authoritativeState());legacy.put("schemaVersion",10);legacy.remove("splitDealOrder");
        assertEquals(List.of(0,0,0,0),visible(CxSession.restore(legacy),viewer,target));
    }
    @Test void standPolicyUsesCumulativeProfitAndAllowsBreakEvenNotLastRoundResult(){
        CxSession settled=start(Map.of("standPolicy","LOSER_ONLY"),2);restAll(settled);
        int seat=seats(settled).getFirst();
        for(long balance:List.of(99L,100L,101L)){
            Map<String,Object> saved=new LinkedHashMap<>(settled.authoritativeState());Map<Integer,Number> scores=new LinkedHashMap<>(values(settled,"scores"));scores.put(seat,balance);saved.put("scores",scores);
            CxSession restored=CxSession.restore(saved);Map<String,Object> before=restored.authoritativeState();
            assertEquals(balance<=100,restored.viewFor(id(restored,seat)).get("canStand"));
            if(balance>100){assertThrows(IllegalStateException.class,()->command(restored,seat,"stand",Map.of()));assertEquals(before,restored.authoritativeState());}
            else{command(restored,seat,"stand",Map.of());assertFalse(values(restored,"players").containsKey(seat));}
        }
    }
    @Test void nobodyStandCannotLeaveBetweenRoundsButWaitingAndFinishedMayLeave(){
        CxSession session=start(Map.of("standPolicy","NOBODY"),2);restAll(session);int seat=seats(session).getFirst();
        CxSession settled=session;assertThrows(IllegalStateException.class,()->command(settled,seat,"stand",Map.of()));
        Map<String,Object> saved=new LinkedHashMap<>(session.authoritativeState());saved.put("phase","WAITING");saved.put("round",0);
        CxSession waiting=CxSession.restore(saved);command(waiting,seat,"stand",Map.of());assertFalse(values(waiting,"players").containsKey(seat));
        saved.put("phase","FINISHED");saved.put("terminalDeadlineEpochMillis",Long.MAX_VALUE);
        CxSession finished=CxSession.restore(saved);command(finished,seat,"stand",Map.of());assertFalse(values(finished,"players").containsKey(seat));
    }
    @Test void everyoneStandAllowsProfitablePlayersAndNoPolicyAllowsMidHandRemoval(){
        CxSession session=start(Map.of("standPolicy","EVERYONE"),2);int seat=seats(session).getFirst();
        assertThrows(IllegalStateException.class,()->command(session,seat,"stand",Map.of()));restAll(session);
        Map<String,Object> saved=new LinkedHashMap<>(session.authoritativeState());Map<Integer,Number> scores=new LinkedHashMap<>(values(session,"scores"));scores.put(seat,200L);saved.put("scores",scores);
        CxSession restored=CxSession.restore(saved);command(restored,seat,"stand",Map.of());assertFalse(values(restored,"players").containsKey(seat));
    }
    private static CxSession start(Map<String,Object> selected,int count){
        Map<String,Object> rules=new LinkedHashMap<>(selected);rules.put("roundCount",10);rules.put("startPlayers",count);
        CxSession session=new CxSession(92999,100,148,CxRules.from(rules),new AuthoritativeTimeSource(Clock.fixed(Instant.parse("2026-12-25T00:00:00Z"),ZoneOffset.UTC)),1234);
        for(int i=0;i<count;i++)session.sit(100L+i,100L,"sit-"+i);
        for(int seat:seats(session))command(session,seat,"ready",Map.of("ready",true));
        assertEquals("BETTING",session.authoritativeState().get("phase"));return session;
    }
    private static void followPhase(CxSession session){
        int size=hand(session,seats(session).getFirst()).size();int guard=0;
        while("BETTING".equals(session.authoritativeState().get("phase"))&&hand(session,seats(session).getFirst()).size()==size){
            assertTrue(++guard<30);session.bet(number(session,"currentSeat"),CxSession.BetAction.FOLLOW,0,"follow-"+session.stateVersion());
        }
    }
    private static void restAll(CxSession session){int guard=0;while("BETTING".equals(session.authoritativeState().get("phase"))){assertTrue(++guard<12);session.bet(number(session,"currentSeat"),CxSession.BetAction.REST,0,"rest-"+session.stateVersion());}}
    private static void command(CxSession s,int seat,String action,Map<String,Object> body){s.execute(new GameCommandRequest("poker.chengdu2999."+action+"_req",action+"-"+s.stateVersion(),s.stateVersion()+1,92999,0,CxRules.VERSION,Long.toString(id(s,seat)),seat,body));}
    private static int number(CxSession s,String key){return ((Number)s.authoritativeState().get(key)).intValue();}
    @SuppressWarnings("unchecked") private static Map<Integer,Number> values(CxSession s,String key){return (Map<Integer,Number>)s.authoritativeState().get(key);}
    private static long id(CxSession s,int seat){return values(s,"players").get(seat).longValue();}
    private static List<Integer> seats(CxSession s){return values(s,"players").keySet().stream().sorted().toList();}
    private static int next(int seat,List<Integer> seats){return seats.stream().filter(n->n>seat).findFirst().orElse(seats.getFirst());}
    private static List<Integer> after(int seat,List<Integer> seats){return seats.stream().sorted(Comparator.comparingInt((Integer n)->n>seat?0:1).thenComparingInt(Integer::intValue)).toList();}
    @SuppressWarnings("unchecked") private static List<Integer> hand(CxSession s,int seat){return (List<Integer>)((Map<?,?>)s.authoritativeState().get("hands")).get(seat);}
    @SuppressWarnings("unchecked") private static List<Integer> visible(CxSession s,int viewerSeat,int target){return (List<Integer>)((Map<?,?>)s.viewFor(id(s,viewerSeat)).get("hands")).get(target);}
}
