package com.aoo.bcg.mahjong;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ChengduReferenceWinningDetailsTest {
    private static final Map<Integer,List<Integer>> TYPES=Map.of(
        10,List.of(3,7,520045,2),8,List.of(8,3),7,List.of(4),2,List.of(2),1,List.of(1),52,List.of(10));
    private static final Map<Integer,List<Integer>> DEFINITIONS=Map.of(520045,
        java.util.stream.IntStream.range(0,18).boxed().toList());
    private static final MahjongRuleConfig RULES=new MahjongRuleConfig(TYPES,DEFINITIONS);
    private static final String VERSION="mahjong1000-v1.0.0";
    private static final MahjongRuleFamily FAMILY=new MahjongRuleFamily(){
        public String familyCode(){return "mahjong:xue-zhan";}
        public MahjongRuleSet<MahjongState> ruleSet(){return new ConfiguredMahjongRuleSet(RULES);}
    };
    private static Map<String,Object> ruleRows(Map<Integer,List<Integer>> source){
        Map<String,Object> rows=new TreeMap<>();
        source.forEach((key,values)->rows.put(String.valueOf(key),Map.of("array",values)));
        return rows;
    }
    private static Map<String,Object> roomRules(){
        return Map.of("chengduReferenceRules",Map.of("source",MahjongRuleConfig.SOURCE,"gameId",1000,
            "valuesByType",ruleRows(TYPES),"definitions",ruleRows(DEFINITIONS)));
    }
    private static MahjongState selfDraw(){
        // Winning 12 is neither the last array entry nor the highest tile;
        // identical second 12 must remain in the hand when separating it.
        return new MahjongState(List.of(21,22),Map.of(0,List.of(11,11,12,12,13,13,14,14),1,List.of(24),2,List.of(25)),
            0,true,-1,-1,MahjongOperationWindow.empty(),false,-1,Map.of(),Set.of(),12,
            MahjongRegionalRules.OpeningSelections.empty());
    }
    @Test void recordsActualTileAndContributionsWithoutChangingCappedPayment(){
        var ledger=new MahjongRoundLedger();
        var before=selfDraw();
        assertEquals(5,ledger.winFan(before,0,false,RULES));
        ledger.onWin(before,0,false,RULES,100);
        assertEquals(Map.of("winningTile",12,"handIncludesWinningTile",true,"totalFan",5,"cappedFan",4,
            "fanPatterns",List.of(Map.of("label","清一色","fan",2),Map.of("label","七对","fan",2),
                Map.of("label","自摸加番","fan",1))),ledger.winningDetails().get(0));
        assertEquals(2,Collections.frequency(ledger.winningHand(0),12));
        assertEquals(List.of(1600L,1600L),ledger.settlement(before,RULES,100).stream()
            .map(MahjongRegionalRules.SettlementLine::points).toList());
    }
    @Test void sameDiscardRetainsExactDetailForBothWinnersIncludingAfterJsonRestore() throws Exception {
        var waiting=List.of(11,12,13,14,15,16,16);
        var before=new MahjongState(List.of(21),Map.of(0,List.of(23),1,waiting,2,waiting),
            0,false,16,0,MahjongOperationWindow.empty(),false,-1);
        var ledger=new MahjongRoundLedger();
        ledger.onWin(before,1,false,RULES,100);
        ledger.onWin(before,2,false,RULES,100);
        var mapper=new ObjectMapper();
        Map<String,Object> decoded=mapper.readValue(mapper.writeValueAsBytes(ledger.snapshot()),new TypeReference<Map<String,Object>>(){});
        var restored=MahjongRoundLedger.restore(decoded);
        assertEquals(List.of(1,2),restored.winningOrder());
        assertEquals(16,restored.winningDetails().get(1).get("winningTile"));
        assertEquals(16,restored.winningDetails().get(2).get("winningTile"));
        assertEquals(ledger.winningDetails(),restored.winningDetails());
        assertEquals(3,Collections.frequency(restored.winningHand(2),16));
        decoded.remove("winDetails");
        var old=MahjongRoundLedger.restore(decoded);
        assertEquals(List.of(1,2),old.winningOrder());
        assertTrue(old.winningDetails().isEmpty());
        assertEquals(ledger.winningHand(2),old.winningHand(2));
    }
    @Test void liveWinnerHandsStayPrivateAndTheCountDoesNotChangeAcrossReconnect() throws Exception {
        var json = new ObjectMapper();
        for (int size=2; size<=4; size++) {
            var types=new LinkedHashMap<>(TYPES);
            types.put(10,List.of(size,7,520045,2));
            var rules=new MahjongRuleConfig(types,DEFINITIONS);
            var family=new MahjongRuleFamily(){
                public String familyCode(){return "mahjong:xue-zhan";}
                public MahjongRuleSet<MahjongState> ruleSet(){return new ConfiguredMahjongRuleSet(rules);}
            };
            var payload=Map.<String,Object>of("chengduReferenceRules",Map.of("source",MahjongRuleConfig.SOURCE,"gameId",1000,
                    "valuesByType",ruleRows(types),"definitions",ruleRows(DEFINITIONS)));
            Map<Integer,Long> players=new TreeMap<>();
            Map<Integer,List<Integer>> hands=new TreeMap<>();
            for (int seat=0;seat<size;seat++) players.put(seat,10L+seat);
            hands.put(0, List.of(11,11,12,12,13,13,14,14));
            hands.put(1, List.of(11,12,13,15,15,16,17));
            if(size>=3) hands.put(2,List.of(21,22,23,21,22,23,24));
            if(size==4) hands.put(3,List.of(25,26,27,25,26,27,28));
            var ledger=new MahjongRoundLedger();
            var wall=List.of(29,21,22);
            var prior=new MahjongState(wall,hands,0,true,-1,-1,MahjongOperationWindow.empty(),false,-1,
                    Map.of(),Set.of(),12,MahjongRegionalRules.OpeningSelections.empty());
            ledger.onWin(prior,0,false,rules,100); // actual self draw evidence
            Set<Integer> winners=size==4?Set.of(0,1):Set.of(0);
            if(size==4) {
                var discard=new MahjongState(wall,hands,3,false,15,3,MahjongOperationWindow.empty(),false,-1,
                        Map.of(),Set.of(0),0,MahjongRegionalRules.OpeningSelections.empty());
                ledger.onWin(discard,1,false,rules,100); // physical 7 plus claimed 15, display count 8
            }
            var first=new MahjongAuthoritativeSession(123456,10,size,5,family,VERSION,true,payload);
            var saved=new LinkedHashMap<>(first.authoritativeState());
            saved.put("players",players);
            saved.put("roundNo",1);
            saved.put("stateVersion",10L);
            saved.put("referenceLedger",ledger.snapshot());
            int next=size==4?2:1;
            // Heads-up wins normally end the round immediately. Exercise the two-seat
            // projection as well in the constructed uncommitted boundary before terminal.
            var live=prior.replaceAll(wall,hands,next,false,15,size-1,MahjongOperationWindow.empty(),
                    false,-1,Map.of(),winners,0,prior.openingSelections());
            saved.put("state",live);
            var direct=MahjongAuthoritativeSession.restore(saved,family,true);
            Map<String,Object> decoded=json.readValue(json.writeValueAsBytes(saved), new TypeReference<>(){});
            var reconnect=MahjongAuthoritativeSession.restore(decoded,family,true);
            for (long viewer: List.of(10L,11L,99L)) {
                var view=direct.viewFor(viewer);
                assertEquals(view,reconnect.viewFor(viewer),"reconnect never bypasses the same projection");
                assertEquals(15,view.get("lastDiscard"),"existing public discard remains available");
                assertEquals(winners.stream().sorted().toList(),view.get("winners"));
                assertEquals(ledger.winningOrder(),view.get("winningOrder"));
                assertFalse(view.containsKey("roundWinningDetails"));
                for(int seat=0;seat<size;seat++) {
                    var expected=winners.contains(seat)?ledger.winningHand(seat):hands.get(seat);
                    var projected=seatView(view,seat);
                    assertEquals(expected.size(),projected.get("cardCount"));
                    assertEquals(viewer==players.get(seat)?expected:Collections.nCopies(expected.size(),0),
                            projected.get("cards"),"no live opponent or observer may see winner faces");
                }
            }
            var finished=live.replaceAll(wall,hands,next,false,15,size-1,MahjongOperationWindow.empty(),
                    true,0,Map.of(),winners,0,prior.openingSelections());
            saved.put("state",finished);
            var finalView=MahjongAuthoritativeSession.restore(saved,family,true).viewFor(11);
            assertEquals(ledger.winningDetails(),finalView.get("roundWinningDetails"));
            for(int seat=0;seat<size;seat++) {
                assertEquals(winners.contains(seat)?ledger.winningHand(seat):hands.get(seat),
                        seatView(finalView,seat).get("cards"),"small settlement still receives the exact winning and non-winning hands");
            }
        }
    }
    private static Map<?,?> seatView(Map<String,Object> view,int seat) {
        return (Map<?,?>)((Map<?,?>)view.get("seats")).get(seat);
    }

    @Test void authorityViewRevealsWinningEvidenceOnlyAfterTheRoundFinishes(){
        var prior=selfDraw();
        var ledger=new MahjongRoundLedger();
        ledger.onWin(prior,0,false,RULES,100);
        var session=new MahjongAuthoritativeSession(123456,10,3,5,FAMILY,VERSION,true,roomRules());
        var saved=new LinkedHashMap<>(session.authoritativeState());
        saved.put("players",Map.of(0,10L,1,20L,2,30L));
        saved.put("roundNo",2);
        saved.put("referenceLedger",ledger.snapshot());
        var live=prior.replaceAll(prior.wall(),prior.hands(),1,false,-1,-1,
            MahjongOperationWindow.empty(),false,-1,prior.melds(),Set.of(0),0,prior.openingSelections());
        saved.put("state",live);
        assertFalse(MahjongAuthoritativeSession.restore(saved,FAMILY,true).viewFor(20).containsKey("roundWinningDetails"));
        var finished=live.replaceAll(live.wall(),live.hands(),1,false,-1,-1,
            MahjongOperationWindow.empty(),true,0,live.melds(),Set.of(0),0,live.openingSelections());
        saved.put("state",finished);
        var restored=MahjongAuthoritativeSession.restore(saved,FAMILY,true);
        assertEquals(ledger.winningDetails(),restored.viewFor(10).get("roundWinningDetails"));
        assertEquals(ledger.winningDetails(),restored.viewFor(20).get("roundWinningDetails"));
    }
}
