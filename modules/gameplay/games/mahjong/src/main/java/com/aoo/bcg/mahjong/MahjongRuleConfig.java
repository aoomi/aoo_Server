package com.aoo.bcg.mahjong;

import com.aoo.bcg.gamespi.RoundSettlementPresentation;

import java.util.*;

/** NewServer's Mahjong rule values, separate from the older current-project fan-cap contract. */
final class MahjongRuleConfig {
    static final String SOURCE="NEWSERVER_CHENGDU_V1";
    private final Map<Integer,List<Integer>> types;
    private final Map<Integer,List<Integer>> definitions;

    static MahjongRuleConfig from(Map<String,Object> rules, int gameId){
        if(!(com.aoo.bcg.gamespi.MahjongIdentity.referenceRules(rules) instanceof Map<?,?> reference)
                ||!SOURCE.equals(reference.get("source")))return null;
        if(!(reference.get("gameId") instanceof Number id) || id.longValue()!=gameId
                || id.doubleValue()!=gameId)
            throw new IllegalArgumentException("Mahjong reference identity required");
        return new MahjongRuleConfig(read(reference.get("valuesByType")),read(reference.get("definitions")));
    }
    private static Map<Integer,List<Integer>> read(Object raw){
        if(!(raw instanceof Map<?,?> rows))throw new IllegalArgumentException("Mahjong rule map required");
        Map<Integer,List<Integer>> out=new TreeMap<>();
        rows.forEach((key,value)->{
            if(!(value instanceof Map<?,?> row)||!(row.get("array") instanceof List<?> array))
                throw new IllegalArgumentException("invalid Mahjong rule row");
            out.put(Integer.parseInt(String.valueOf(key)),array.stream().map(v->((Number)v).intValue()).toList());
        });return out;
    }

    MahjongRuleConfig(Map<Integer,List<Integer>> types,Map<Integer,List<Integer>> definitions){
        this.types=copy(types);this.definitions=copy(definitions);
        if(players()<2||players()>4||!Set.of(7,13).contains(cardsPerPlayer()))throw new IllegalArgumentException("invalid Mahjong composition");
        if(suitCount()<1||suitCount()>3||suitCount()==1&&players()>2&&cardsPerPlayer()!=7)
            throw new IllegalArgumentException("invalid one-suit composition");
        if(fanCap() < -1||fanCap()>30||selfDrawMode()<0||selfDrawMode()>2||missingSuitMode()<0||missingSuitMode()>3)
            throw new IllegalArgumentException("invalid Mahjong rule values");
        if(operationSeconds()<1||operationSeconds()>86400)throw new IllegalArgumentException("invalid operation timeout");
        inventory("reference-validation");
    }
    private static Map<Integer,List<Integer>> copy(Map<Integer,List<Integer>> input){
        Map<Integer,List<Integer>> result=new TreeMap<>();input.forEach((k,v)->result.put(k,List.copyOf(v)));return Collections.unmodifiableMap(result);
    }
    int players(){return at(10,0);}
    int cardsPerPlayer(){return at(10,1);}
    int suitCount(){return at(10,3);}
    int rounds(){return at(8,0);}
    int fanCap(){return at(7,0);}
    int selfDrawMode(){return at(2,0);}
    int selfDrawFanBonus(){return selfDrawMode()==2?1:0;}
    int selfDrawBaseBonus(){return selfDrawMode()==1?1:0;}
    int missingSuitMode(){return at(1,0);}
    int operationSeconds(){return at(52,0);}
    int exchangeCount(){return has(3)?at(3,0):0;}
    boolean exchangeRequired(){return exchangeCount()>0;}
    boolean allowMixedExchange(){return exchangeRequired() && types.get(3).size()>1 && at(3,1)==1;}
    boolean huHintsEnabled() {
        // Pinned releases without this definition keep their original presentation.
        return !definitions.containsKey(51008101) || valueOr(81, 0) == 1;
    }
    boolean passedPongEnabled(){return valueOr(83,0)==1;}
    boolean unanimousDissolve(){return valueOr(84,0)==1;}
    boolean missingSuitSelectionRequired(){return missingSuitMode()==2;}
    boolean has(int type){return types.containsKey(type);}
    int at(int type,int index){List<Integer> values=types.get(type);if(values==null||index<0||index>=values.size())throw new IllegalArgumentException("missing Mahjong rule parameter type="+type+" index="+index);return values.get(index);}
    int valueOr(int type,int fallback){return has(type)?at(type,0):fallback;}
    RoundSettlementPresentation settlementPresentation() {
        // Missing or unrecognized historical type 64 keeps the established popup.
        return valueOr(64,1) == 0 ? RoundSettlementPresentation.FLOATING : RoundSettlementPresentation.POPUP;
    }
    int cappedFan(int fan){if(fan<0)throw new IllegalArgumentException("negative fan");return Math.min(30,fanCap()==-1?fan:Math.min(fan,fanCap()));}
    long fanMultiplier(int fan){return 1L<<cappedFan(fan);}
    MahjongTileSet inventory(String version){
        List<Integer> oldIds=definitions.get(at(10,2));if(oldIds==null||oldIds.isEmpty())throw new IllegalArgumentException("missing NewServer tile inventory");
        Map<Integer,Integer> copies=new TreeMap<>();
        for(int old:oldIds){if(old<0||old>=27)throw new IllegalArgumentException("invalid NewServer suited tile id");int tile=(old/9+1)*10+old%9+1;if(copies.put(tile,4)!=null)throw new IllegalArgumentException("duplicate NewServer tile id");}
        if(copies.keySet().stream().map(tile->tile/10).distinct().count()!=suitCount())throw new IllegalArgumentException("composition and inventory disagree");
        return new MahjongTileSet(version,copies,Set.of());
    }
}
