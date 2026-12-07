package com.aoo.bcg.mahjong;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Regression vectors for running on the deployment server; no external service is needed. */
final class ChengduReferenceRoundLedgerTest {
    private ChengduReferenceMahjongRules rules(int self){
        return new ChengduReferenceMahjongRules(Map.of(10,List.of(3,13,520045,2),8,List.of(8,3),
            7,List.of(4),2,List.of(self),1,List.of(1),52,List.of(10),30,List.of(3),24,List.of(1)),
            Map.of(520045,java.util.stream.IntStream.range(0,18).boxed().toList()));
    }
    private MahjongState winningState(){
        List<Integer> winning=List.of(11,12,13,14,15,16,21,22,23,27,28,29,25,25);
        return new MahjongState(List.of(11,12),Map.of(0,winning,1,List.of(21),2,List.of(22)),0,true,-1,-1,
            MahjongOperationWindow.empty(),false,-1,Map.of(),Set.of(),25,MahjongRegionalRules.OpeningSelections.empty());
    }
    private long amount(int self){
        var ledger=new ChengduReferenceRoundLedger();var rules=rules(self);var state=winningState();
        ledger.onWin(state,0,false,rules,100);
        return ((Number)((Map<?,?>)((List<?>)ledger.snapshot().get("lines")).getFirst()).get("points")).longValue();
    }
    @Test void noBonusAddsNeitherFanNorBaseButKeepsTheOrdinaryWinAmount(){
        assertEquals(100,amount(0));assertEquals(200,amount(1));assertEquals(200,amount(2));
    }
    @Test void addBaseAndAddFanRemainDifferentForAnAlreadyScoringHand(){
        long[] expected={400,500,800};
        for(int mode=0;mode<3;mode++){
            var ledger=new ChengduReferenceRoundLedger();var rules=rules(mode);var base=winningState();
            var hand=List.of(11,11,12,12,14,14,16,16,18,18,21,21,29,29);
            var state=base.replaceAll(base.wall(),Map.of(0,hand,1,List.of(21),2,List.of(22)),0,true,-1,-1,base.window(),false,-1,base.melds(),base.winners(),29,base.openingSelections());
            ledger.onWin(state,0,false,rules,100);
            assertEquals(expected[mode],((Number)((Map<?,?>)((List<?>)ledger.snapshot().get("lines")).getFirst()).get("points")).longValue());
        }
    }
    @Test void earlierSelfDrawRetainsItsPayersAfterAnotherPlayerWins(){
        var ledger=new ChengduReferenceRoundLedger();var rules=rules(0);var first=winningState();
        ledger.onWin(first,0,false,rules,100);
        var restored=ChengduReferenceRoundLedger.restore(ledger.snapshot());
        assertEquals(ledger.snapshot(),restored.snapshot());
        var lines=(List<?>)restored.snapshot().get("lines");assertEquals(2,lines.size());
        assertEquals(Set.of(1,2),lines.stream().map(l->((Map<?,?>)l).get("payer")).collect(java.util.stream.Collectors.toSet()));
    }
    @Test void oneDiscardCanStillBeWonByTheSecondEligiblePlayer(){
        List<Integer> waiting=List.of(11,12,13,14,15,16,21,22,23,27,28,29,25);
        var state=new MahjongState(List.of(11),Map.of(0,List.of(11),1,waiting,2,waiting),0,false,25,0,
            new MahjongOperationWindow(Map.of(1,Set.of(MahjongOperation.HU,MahjongOperation.PASS),2,Set.of(MahjongOperation.HU,MahjongOperation.PASS))),false,-1);
        var engine=new MahjongCoreEngine();var legality=new ChengduReferenceMahjongRuleSet(rules(0));
        var first=engine.execute(state,new MahjongCommand(1,MahjongOperation.HU,25,List.of()),legality);
        assertFalse(first.finished());assertTrue(first.window().allows(2,MahjongOperation.HU));
        var second=engine.execute(first,new MahjongCommand(2,MahjongOperation.HU,25,List.of()),legality);
        assertTrue(second.finished());assertEquals(Set.of(1,2),second.winners());
    }
}
