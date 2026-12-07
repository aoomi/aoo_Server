package com.aoo.bcg.poker;

import java.util.*;

/** Compiles the pinned NewServer rule snapshot; never reads mutable configuration during play. */
final class ChengduReferencePdkRules {
    private ChengduReferencePdkRules() {}
    static boolean selected(Map<String,Object> rules) {
        return rules.get("chengduReferenceRules") instanceof Map<?,?> reference
            && "NEWSERVER_CHENGDU_V1".equals(reference.get("source"));
    }
    static Map<String,Object> compile(Map<String,Object> source) {
        Map<?,?> reference=(Map<?,?>)source.get("chengduReferenceRules");
        if(!(reference.get("gameId") instanceof Number id)||id.intValue()!=2001)
            throw new IllegalArgumentException("Chengdu PDK reference identity required");
        Map<?,?> types=(Map<?,?>)reference.get("valuesByType");
        Map<?,?> definitions=(Map<?,?>)reference.get("definitions");
        List<Integer> member=array(types,10);
        if(member.size()!=5||member.get(1)!=16||member.get(0)<2||member.get(0)>3)
            throw new IllegalArgumentException("unsupported Chengdu PDK composition");
        List<Integer> deck=definition(definitions,member.get(2));
        boolean cut=deck.equals(ChengduPdkRules.cutDeck());
        if(!cut&&!deck.equals(ChengduPdkRules.standardDeck())||cut&&member.get(0)!=2)
            throw new IllegalArgumentException("invalid Chengdu PDK deck");
        Map<String,Object> out=new LinkedHashMap<>();
        out.put("baseScore",source.get("baseScore"));
        out.put("playerCount",member.get(0));out.put("roundCount",first(types,8));
        out.put("cardsPerPlayer",16);out.put("deckMode",cut?"CUT_40":"STANDARD_48");
        // NewServer PDKRoom.play(NONE) rejects only a lead pass; responding may pass voluntarily.
        out.put("mustBeatWhenPossible",false);
        out.put("handScoreTable",definition(definitions,member.get(4)));
        out.put("minimumStraightLength",first(types,155));out.put("minimumPairRunLength",first(types,156));
        out.put("allowSingle",has(types,150));out.put("allowPair",has(types,151));
        out.put("tripleAttachmentMode",attachment(types,154));
        out.put("airplaneAttachmentMode",attachment(types,182));
        out.put("allowAirplaneWithTwo",has(types,182));
        out.put("fourAttachmentMode",!has(types,159)?"DISABLED":first(types,159)==1?"SINGLES":first(types,159)==2?"PAIRS":"EITHER");
        out.put("tripleWithoutAttachmentTiming",timing(types,152));
        out.put("airplaneWithoutAttachmentTiming",timing(types,157));
        out.put("compareTripleAttachments",has(types,117));
        out.put("allowTerminalAttachmentShortage",false);
        out.put("allowFourWithThree",false);out.put("allowFourBombWithOne",false);
        out.put("allowSpecialTripleBombWithOne",false);out.put("allowConsecutiveBomb",has(types,120));
        out.put("specialTripleBombRanks",has(types,171)?array(types,171).subList(0,array(types,171).size()-1):List.of());
        out.put("forceHighestSingleAgainstReportedSingle",has(types,122));
        out.put("forceHighestPairAgainstReportedPair",has(types,123));
        out.put("playedCardVisibility",first(types,183)==2?"ALL_IN_ORDER":"LAST_ONLY");
        List<Integer> first=has(types,181)?array(types,181):List.of();
        if(!first.isEmpty())out.put("requiredFirstCard",first.get(0));
        out.put("requiredFirstCardRounds",first.isEmpty()?0:first.get(1));
        List<Integer> banker=has(types,119)?array(types,119):definition(definitions,member.get(3));
        if(banker.get(0)!=0)out.put("bankerSelectionCard",banker.get(0));
        out.put("selectBankerEveryRound",banker.get(0)!=0);
        score(out,types,100,"spring");score(out,types,101,"reverseSpring");
        List<Integer> bomb=array(types,160);
        if(bomb.get(0)!=2)throw new IllegalArgumentException("unsupported Chengdu PDK bomb mode");
        out.put("bombScoreMode","CHENGDU_REFERENCE_EFFECTIVE_BOMBS");out.put("bombFixedPoints",bomb.get(1));
        out.put("bombScoreCap",0);out.put("competeDealerEnabled",false);
        List<List<Integer>> patterns=new ArrayList<>();
        if(has(types,161))patterns.add(array(types,161));if(has(types,162))patterns.add(array(types,162));
        out.put("directWinPatterns",patterns);
        out.put("operationTimeoutSeconds",first(types,52));out.put("hostingMissThreshold",has(types,71)?first(types,71):-1);
        out.put("offlineDissolveSeconds",first(types,51));out.put("declaredRoundTimeoutSeconds",first(types,60));
        out.put("autoReady",first(types,54)==1);out.put("payerMode","OWNER");
        out.put("gpsAdmissionRequired",has(types,61));out.put("uniqueIpRequired",has(types,62));
        out.put("gpsMinimumDistanceMeters",source.getOrDefault("gpsMinimumDistanceMeters",300));
        out.put("textChatEnabled",!has(types,63));out.put("interactionEnabled",!has(types,75));
        out.put("distanceWarningEnabled",has(types,74));
        out.put("settlementPresentation",first(types,64)==0?"FLOATING":"POPUP");
        out.put("entryMode",first(types,65)==0?"PARTICIPANT":"OBSERVER");
        // Nullable card selectors are intentional and consumed before the immutable snapshot is built.
        return Collections.unmodifiableMap(out);
    }
    private static void score(Map<String,Object> out,Map<?,?> types,int type,String prefix){
        if(!has(types,type)){out.put(prefix+"Mode","DISABLED");out.put(prefix+"Value",0);return;}
        List<Integer> a=array(types,type);out.put(prefix+"Mode",a.get(0)==1?"FIXED":"HAND_TABLE");out.put(prefix+"Value",a.get(1));
        out.put(prefix+"MaxPlayedCards",a.size()>2?a.get(2):Integer.MAX_VALUE);
        out.put(prefix+"AppliesToAllLosers",type==100||a.size()>3&&a.get(3)==1);
    }
    private static String attachment(Map<?,?> types,int type){return !has(types,type)?"DISABLED":first(types,type)==2?"EITHER_MATCH_SHAPE":"EITHER";}
    private static String timing(Map<?,?> types,int type){return !has(types,type)?"DISABLED":first(types,type)==2?"ANYTIME":first(types,type)==1?"FINAL_ONLY":"DEALER_RESPONSE_OR_FINAL";}
    private static boolean has(Map<?,?> types,int type){return types.containsKey(String.valueOf(type));}
    private static int first(Map<?,?> types,int type){return array(types,type).get(0);}
    private static List<Integer> array(Map<?,?> types,int type){return definition(types,type);}
    private static List<Integer> definition(Map<?,?> definitions,int id){
        if(!(definitions.get(String.valueOf(id)) instanceof Map<?,?> row)||!(row.get("array") instanceof List<?> values))
            throw new IllegalArgumentException("missing Chengdu PDK rule "+id);
        return values.stream().map(v->((Number)v).intValue()).toList();
    }
}
