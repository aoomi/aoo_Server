package com.aoo.bcg.poker;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ChengduReferenceBombScoringTest {
    private Map<Long,Long> settle(String mode,Map<Integer,Integer> bombs){
        var config=PdkPublishedRuleOptions.apply(Map.of("bombScoreMode",mode,"bombFixedPoints",5),ChengduPdkRules.defaults());
        var context=new PdkSettlementContext(100001,1,"chengdu2001-v1.0.0",0,0,Map.of(0,7L,1,8L,2,9L),
                Map.of(0,List.of(),1,List.of(),2,List.of()),Map.of(0,1,1,2,2,2),bombs,Map.of(),Map.of(),-1,-1,
                ChengduPdkRules.profile("chengdu2001-v1.0.0",false),config);
        return PdkScoringPolicy.standard().settle(context).scoreDelta();
    }
    @Test void winnerEffectiveBombMatchesReferenceFormula(){
        assertEquals(Map.of(7L,20L,8L,-10L,9L,-10L),settle("CHENGDU_REFERENCE_EFFECTIVE_BOMBS",Map.of(0,1)));
    }
    @Test void losingSeatBombKeepsItsReferenceTransfer(){
        assertEquals(Map.of(7L,0L,8L,10L,9L,-10L),settle("CHENGDU_REFERENCE_EFFECTIVE_BOMBS",Map.of(1,1)));
    }
    @Test void existingFixedPointModeIsUnchanged(){
        assertEquals(Map.of(7L,10L,8L,-5L,9L,-5L),settle("FIXED_POINTS",Map.of(0,1)));
    }
}
