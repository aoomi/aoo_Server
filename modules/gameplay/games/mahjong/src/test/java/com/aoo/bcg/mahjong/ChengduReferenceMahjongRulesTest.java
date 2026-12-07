package com.aoo.bcg.mahjong;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ChengduReferenceMahjongRulesTest {
    private ChengduReferenceMahjongRules rules(int cards,int suits,int missing,int cap){
        int definition=suits==1?520141:suits==2?520045:520028;
        int first=suits==1?18:0,last=suits==1?27:suits*9;
        return new ChengduReferenceMahjongRules(Map.of(10,List.of(2,cards,definition,suits),8,List.of(8,3),7,List.of(cap),
                2,List.of(2),1,List.of(missing),52,List.of(10),3,List.of(3,0)),
                Map.of(definition,java.util.stream.IntStream.range(first,last).boxed().toList()));
    }
    private MahjongState state(List<Integer> hand,MahjongSuit missing){
        var base=new MahjongState(List.of(),Map.of(0,hand,1,List.of(11)),0,true,0,-1,MahjongOperationWindow.empty(),false,-1);
        if(missing==null)return base;
        return base.replaceAll(base.wall(),base.hands(),0,true,0,-1,base.window(),false,-1,base.melds(),base.winners(),0,
                new MahjongRegionalRules.OpeningSelections(Map.of(),Map.of(0,missing)));
    }
    @Test void referenceCapIsAFanCapAndDoesNotUseTheOldPointCapMapping(){
        assertEquals(16,rules(13,2,1,4).fanMultiplier(9));
        assertEquals(8,rules(13,2,1,3).fanMultiplier(9));
        assertEquals(512,rules(13,2,1,-1).fanMultiplier(9));
    }
    @Test void referenceInventoriesKeepTheOriginalSuitSelection(){
        assertEquals(72,rules(13,2,1,4).inventory("v1").size());
        var one=rules(7,1,1,4).inventory("v1");assertEquals(36,one.size());
        assertTrue(one.copiesByTile().keySet().stream().allMatch(t->t/10==3));
        assertEquals(108,rules(13,3,2,4).inventory("v1").size());
    }
    @Test void referenceSupportsThePairHandForBothSevenAndThirteenCardVariants(){
        var hand=List.of(11,11,12,12,14,14,16,16,18,18,21,21,29,29);
        assertFalse(new StandardMahjongWinDetector().isWinning(hand,29));
        assertTrue(new ChengduReferenceMahjongRuleSet(rules(13,2,1,4)).canWin(0,hand,29,state(hand,null)));
        var shortHand=List.of(11,11,14,14,21,21,25,25);
        assertTrue(new ChengduReferenceMahjongRuleSet(rules(7,2,1,4)).canWin(0,shortHand,25,state(shortHand,null)));
    }
    @Test void declaredMissingSuitCannotWinOrBeBypassedOnDiscard(){
        var ruleSet=new ChengduReferenceMahjongRuleSet(rules(13,3,2,4));
        var hand=List.of(11,11,12,12,14,14,16,16,18,18,21,21,29,29);
        var selected=state(hand,MahjongSuit.WAN);
        assertFalse(ruleSet.canWin(0,hand,29,selected));
        assertThrows(IllegalStateException.class,()->ruleSet.validateDiscard(0,29,selected));
        assertDoesNotThrow(()->ruleSet.validateDiscard(0,11,selected));
    }
}
