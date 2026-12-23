package com.aoo.bcg.poker;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Reads validated, immutable XML projections already attached to a room's publication. */
final class PdkXmlOpeningParameters {
    private PdkXmlOpeningParameters() {}

    private static Map<String,Object> composition(Map<?,?> byType, Map<?,?> definitions) {
        var composition = parameters(byType, 10, 10, 5);
        int seats = composition.get(0);
        int cards = composition.get(1);
        if (seats < 2 || seats > 4 || cards < 1 || cards > 17)
            throw new IllegalArgumentException("Invalid PDK composition");
        var deck = parameters(definitions, composition.get(2), 118, -1);
        if (deck.size() < seats * cards || Set.copyOf(deck).size() != deck.size()
                || deck.stream().anyMatch(card -> card < 103 || card > 415 || card % 100 < 3 || card % 100 > 15))
            throw new IllegalArgumentException("Invalid PDK deck");
        // The selected composition owns the paired score table, not the game identifier.
        var score = parameters(definitions, composition.get(4), 121, -1);
        if (score.size() < cards * 2 || score.size() % 2 != 0)
            throw new IllegalArgumentException("Incomplete PDK hand score table");
        for (int offset = 0; offset < score.size(); offset += 2)
            if (score.get(offset) != offset / 2 + 1 || score.get(offset + 1) < 0)
                throw new IllegalArgumentException("Invalid PDK hand score table");
        int timeout = parameters(byType, 52, 52, 1).getFirst();
        int rounds = parameters(byType, 8, 8, 1).getFirst();
        if (timeout < 1 || timeout > 86400 || rounds < 1 || rounds > 100)
            throw new IllegalArgumentException("Invalid PDK timeout or rounds");
        var options = new LinkedHashMap<String,Object>();
        options.put("playerCount", seats);
        options.put("cardsPerPlayer", cards);
        options.put("deckCards", deck);
        options.put("handScoreTable", score);
        options.put("roundCount", rounds);
        options.put("operationTimeoutSeconds", timeout);
        return Map.copyOf(options);
    }

    /**
     * Projects only semantics already carried by the selected, validated native
     * table types.  No game/region lookup; selection authority stays in Hall.
     * The supplied region must resolve its four-with-two option to an exact
     * table row; an imported broader rule is not inferred from the label.
     */
    static Map<String,Object> read(Map<?,?> byType,Map<?,?> definitions) {
        Map<String,Object> out=new LinkedHashMap<>(composition(byType,definitions));
        List<Integer> composition=parameters(byType,10,10,5);
        List<Integer> banker=byType.containsKey("119")?parameters(byType,119,119,2):parameters(definitions,composition.get(3),119,2);
        if((banker.get(0)!=0&&!((List<?>)out.get("deckCards")).contains(banker.get(0)))
                || banker.get(1)<0 || banker.get(1)>1)throw new IllegalArgumentException("Invalid PDK banker rule");
        // Type 119 zero means no required banker card. The engine default is preserved.
        if(banker.get(0)!=0)out.put("bankerSelectionCard",banker.get(0));
        int dealerOption=has(byType,102)?first(byType,102):3;
        if(dealerOption<0||dealerOption>3)throw new IllegalArgumentException("Invalid dealer choice");
        boolean dealer=dealerOption!=3;
        boolean after=dealerOption==1;
        boolean first=dealerOption==2;
        out.put("competeDealerEnabled",dealer);
        out.put("competeDealerStartAfterBanker",after);
        out.put("skipCompeteDealerFirstRound",first);
        out.put("bankerCannotCompeteAfterAllPass",false);
        out.put("competeDealerMustSpringToWin",dealer&&banker.get(1)==1);
        int jinHua=byType.containsKey("116")?parameters(byType,116,116,1).getFirst():0;
        int hosting=byType.containsKey("71")?parameters(byType,71,71,1).getFirst():-1;
        if(jinHua<0||jinHua>5||hosting==0||hosting< -1)
            throw new IllegalArgumentException("Invalid PDK score or hosting rule");
        out.put("jinHuaScoreUnit",jinHua);
        out.put("hostingMissThreshold",hosting);
        if(byType.containsKey("153") && byType.containsKey("154") && first(byType,153)!=1)
            throw new IllegalArgumentException("conflicting PDK triple groups");
        if(byType.containsKey("154")) {
            int wings=parameters(byType,154,154,1).getFirst();
            out.put("tripleAttachmentMode",switch(wings){
                case 1->"EITHER";
                case 2->"EITHER_MATCH_SHAPE";
                default->throw new IllegalArgumentException("Invalid PDK triple shape");
            });
            out.put("tripleWithoutAttachmentTiming","ANYTIME");
        } else if(byType.containsKey("153")) {
            int wings=parameters(byType,153,153,1).getFirst();
            out.put("tripleAttachmentMode",PdkPublishedRuleOptions.tripleAttachmentFrom5200(wings).name());
            out.put("tripleWithoutAttachmentTiming","DEALER_RESPONSE_OR_FINAL");
        }else {
            out.put("tripleAttachmentMode","DISABLED");
            out.put("tripleWithoutAttachmentTiming","ANYTIME");
        }
        if(has(byType,152))out.put("tripleWithoutAttachmentTiming",timing(byType,152));
        out.put("selectBankerEveryRound",has(byType,119));
        out.put("compareTripleAttachments",flag(byType,117));
        Integer four = byType.containsKey("159") ? parameters(byType,159,159,1).getFirst() : null;
        out.put("fourAttachmentMode",PdkPublishedRuleOptions.fourAttachmentFrom5200(four).name());
        completeRules(out,byType);
        return Map.copyOf(out);
    }
    private static void completeRules(Map<String,Object> out,Map<?,?> types){
        out.put("minimumStraightLength",first(types,155));out.put("minimumPairRunLength",first(types,156));
        out.put("allowSingle",has(types,150));out.put("allowPair",has(types,151));
        out.put("airplaneAttachmentMode",has(types,182)?attachment(types,182):has(types,158)?"EITHER":"DISABLED");
        out.put("allowAirplaneWithTwo",has(types,182));
        out.put("airplaneWithoutAttachmentTiming",timing(types,157));
        out.put("allowTerminalAttachmentShortage",false);
        if(flag(types,187))out.put("allowTerminalAirplaneFewerWings",true);
        out.put("allowFourWithThree",flag(types,185));out.put("allowFourBombWithOne",false);
        out.put("allowSpecialTripleBombWithOne",false);out.put("allowConsecutiveBomb",has(types,120));
        out.put("specialTripleBombRanks",has(types,171)?array(types,171).subList(0,array(types,171).size()-1):List.of());
        out.put("forceHighestSingleAgainstReportedSingle",has(types,122));
        out.put("forceHighestPairAgainstReportedPair",has(types,123));
        out.put("playedCardVisibility",first(types,183)==2?"ALL_IN_ORDER":"LAST_ONLY");
        List<Integer> first=has(types,181)?array(types,181):List.of();
        if(flag(types,186))out.put("firstLead",PokerRuleProfile.FirstLead.RANDOM_FIRST_ROUND.name());
        else if(first.isEmpty())out.put("firstLead",PokerRuleProfile.FirstLead.MINIMUM_CARD_HOLDER.name());
        if(!first.isEmpty())out.put("requiredFirstCard",first.get(0));
        out.put("requiredFirstCardRounds",first.isEmpty()?0:first.get(1));
        score(out,types,100,"spring");score(out,types,101,"reverseSpring");
        List<Integer> bomb=array(types,160);

        if(bomb.get(0)==2&&bomb.get(1)>0){
            out.put("bombScoreMode","EFFECTIVE_BOMBS");
            out.put("bombFixedPoints",bomb.get(1));
        }else if(bomb.equals(List.of(1,0))){
            out.put("bombScoreMode","DISABLED");
            out.put("bombFixedPoints",0);
        }else throw new IllegalArgumentException("unsupported PDK bomb options");
        out.put("bombScoreCap",0);
        var initial=new ArrayList<String>();
        if(has(types,106))initial.add("FOUR_ACES");
        if(has(types,107)){
            initial.add("FOUR_CONFIGURED_RANK");
            int rank = fourRank(array(types,107), (int)out.get("cardsPerPlayer"), (List<?>)out.get("deckCards"));
            out.put("fourOfKindPatternRanks",List.of(rank));
        }
        var names=List.of("ALL_SINGLES","FULL_STRAIGHT","FULL_CONSECUTIVE_PAIRS","ALL_PAIRS","ALL_BLACK","ALL_RED","ALL_BIG","ALL_SMALL");
        for(int i=0;i<names.size();i++)if(flag(types,108+i))initial.add(names.get(i));
        out.put("initialHandPatterns",initial);
        if(has(types,105))out.put("initialHandPatternLimit",first(types,105));
        List<List<Integer>> patterns=new ArrayList<>();
        if(has(types,161))patterns.add(array(types,161));if(has(types,162))patterns.add(array(types,162));
        out.put("directWinPatterns",patterns);
        out.put("offlineDissolveSeconds",first(types,51));out.put("declaredRoundTimeoutSeconds",first(types,60));
        out.put("autoReady",first(types,54)==1);out.put("payerMode","OWNER");
        out.put("gpsAdmissionRequired",has(types,61));out.put("uniqueIpRequired",has(types,62));
        out.put("gpsMinimumDistanceMeters",300);
        out.put("textChatEnabled",!has(types,63));out.put("interactionEnabled",!has(types,75));
        out.put("distanceWarningEnabled",has(types,74));
        out.put("settlementPresentation",first(types,64)==0?"FLOATING":"POPUP");
        out.put("entryMode",first(types,65)==0?"PARTICIPANT":"OBSERVER");
    }
    static int fourRank(List<Integer> mapping, int cards, List<?> deck) {
        // A frozen single-value rule denotes the original deck-relative pattern.
        if (mapping.size() == 1) return ((Number)deck.getFirst()).intValue() % 100;
        if (mapping.size() != 4) throw new IllegalArgumentException("Invalid four-rank mapping");
        Map<Integer,Integer> ranks = Map.of(mapping.get(0), mapping.get(1), mapping.get(2), mapping.get(3));
        if (!ranks.keySet().equals(Set.of(8,10)) || !ranks.containsKey(cards)
                || ranks.values().stream().anyMatch(rank -> rank < 3 || rank > 15))
            throw new IllegalArgumentException("Invalid four-rank hand size or rank");
        int rank = ranks.get(cards);
        if (deck.stream().filter(card -> ((Number)card).intValue()%100 == rank).count() != 4)
            throw new IllegalArgumentException("Four-rank pattern outside configured deck");
        return rank;
    }

    private static void score(Map<String,Object> out,Map<?,?> types,int type,String prefix){
        if(!has(types,type)){out.put(prefix+"Mode","DISABLED");out.put(prefix+"Value",0);return;}
        List<Integer> a=array(types,type);out.put(prefix+"Mode",a.get(0)==1?"FIXED":"HAND_TABLE");out.put(prefix+"Value",a.get(1));
        out.put(prefix+"MaxPlayedCards",a.size()>2?a.get(2):Integer.MAX_VALUE);
        out.put(prefix+"AppliesToAllLosers",type==100||a.size()>3&&a.get(3)==1);
    }
    private static String attachment(Map<?,?> types,int type){return !has(types,type)?"DISABLED":first(types,type)==2?"EITHER_MATCH_SHAPE":"EITHER";}
    private static String timing(Map<?,?> types,int type){return !has(types,type)||first(types,type)==3?"DISABLED":first(types,type)==2?"ANYTIME":first(types,type)==1?"FINAL_ONLY":"DEALER_RESPONSE_OR_FINAL";}
    private static boolean has(Map<?,?> types,int key){return types.containsKey(Integer.toString(key));}
    private static int first(Map<?,?> types,int key){return array(types,key).getFirst();}
    private static List<Integer> array(Map<?,?> types,int key){
        return parameters(types,key,key,-1);
    }

    private static boolean flag(Map<?,?> map,int type) {
        if(!map.containsKey(Integer.toString(type)))return false;
        if(parameters(map,type,type,1).getFirst()!=0)throw new IllegalArgumentException("Invalid mode "+type);
        return true;
    }

    private static List<Integer> parameters(Map<?,?> rules, int key, int type, int size) {
        if (!(rules.get(Integer.toString(key)) instanceof Map<?,?> rule)
                || !(rule.get("type") instanceof Number number) || number.intValue() != type
                || !(rule.get("array") instanceof List<?> values)
                || values.isEmpty() || (size >= 0 && values.size() != size)
                || values.stream().anyMatch(item -> !(item instanceof Integer)))
            throw new IllegalArgumentException("Missing or invalid PDK rule " + key);
        return values.stream().map(Integer.class::cast).toList();
    }
}
