package com.aoo.bcg.mahjong;

import java.util.*;
import static com.aoo.bcg.mahjong.ConfiguredMahjongScoring.contribution;
import com.aoo.bcg.mahjong.ConfiguredMahjongScoring.FanPattern;

/** Per-round history for the reference rules. Amounts are integral hundredths of a displayed point. */
final class MahjongRoundLedger {
    private final List<MahjongRegionalRules.SettlementLine> lines=new ArrayList<>();
    private final List<Map<String,Object>> rains=new ArrayList<>();
    private final Map<Integer,Integer> discards=new TreeMap<>();
    private final Set<Integer> passedWin=new TreeSet<>();
    private final Map<Integer,Set<Integer>> passedTiles=new TreeMap<>();
    private final Map<Integer,Integer> passedFan=new TreeMap<>();
    private final Map<Integer,Set<Integer>> passedPongTiles=new TreeMap<>();
    private final List<Integer> winOrder=new ArrayList<>();
    private int lastGangSeat=-1,lastGangType=0,lastGangSource=-1,gangDiscard=-1,discardCount;
    private int groupPayer=-1;private final List<Integer> groupWinners=new ArrayList<>();
    private int bankerNext=-1;
    private final Map<Integer,List<Integer>> winHands=new TreeMap<>();
    private final Map<Integer,WinningDetail> winDetails=new TreeMap<>();

    private record WinningDetail(int winningTile,List<FanPattern> fanPatterns,int totalFan,int cappedFan){
        Map<String,Object> view(){
            return Map.of("winningTile",winningTile,"handIncludesWinningTile",true,"totalFan",totalFan,"cappedFan",cappedFan,
                "fanPatterns",fanPatterns.stream().map(pattern->Map.of("label",pattern.label(),"fan",pattern.fan())).toList());
        }
        static WinningDetail read(Object raw,List<Integer> hand){
            if(!(raw instanceof Map<?,?> row)||!Boolean.TRUE.equals(row.get("handIncludesWinningTile"))
                    ||!(row.get("winningTile") instanceof Integer tile)||!hand.contains(tile)
                    ||!(row.get("totalFan") instanceof Integer total)||total<0
                    ||!(row.get("cappedFan") instanceof Integer capped)||capped<0||capped>total
                    ||!(row.get("fanPatterns") instanceof List<?> patterns))return null;
            List<FanPattern> decoded=new ArrayList<>();
            for(Object rawPattern:patterns){
                if(!(rawPattern instanceof Map<?,?> pattern)||!(pattern.get("label") instanceof String label)||label.isBlank()
                        ||!(pattern.get("fan") instanceof Integer fan))return null;
                decoded.add(new FanPattern(label,fan));
            }
            return new WinningDetail(tile,List.copyOf(decoded),total,capped);
        }
    }
    Map<Integer,Map<String,Object>> winningDetails(){
        Map<Integer,Map<String,Object>> views=new TreeMap<>();
        winDetails.forEach((seat,detail)->views.put(seat,detail.view()));
        return Map.copyOf(views);
    }

    boolean passed(int seat){return passedWin.contains(seat);}
    List<Integer> winningHand(int seat){return winHands.getOrDefault(seat,List.of());}
    List<Integer> winningOrder(){return List.copyOf(winOrder);}
    boolean blocked(int seat,int tile,MahjongState state,MahjongRuleConfig rules){
        if(!passed(seat))return false;
        if(passedTiles.getOrDefault(seat,Set.of()).contains(tile))return true;
        if(rules.valueOr(56,0)==2)return !rules.has(5)||!ConfiguredMahjongScoring.isYaoJiu(state,seat,tile);
        return rules.cappedFan(winFan(state,seat,false,rules))<=passedFan.getOrDefault(seat,Integer.MAX_VALUE);
    }
    int nextDealer(int fallback){return bankerNext>=0?bankerNext:fallback;}
    boolean pongBlocked(int seat,int tile){
        return passedPongTiles.getOrDefault(seat,Set.of()).contains(tile);
    }
    void clearPassedPong(int seat){passedPongTiles.remove(seat);}
    void onPass(int seat,MahjongState before,MahjongRuleConfig rules){
        if(rules.passedPongEnabled() && before.window().allows(seat,MahjongOperation.PENG))
            passedPongTiles.computeIfAbsent(seat,k->new TreeSet<>()).add(before.lastDiscard());
        if(before.window().allows(seat,MahjongOperation.HU)){
            passedWin.add(seat);passedTiles.computeIfAbsent(seat,k->new TreeSet<>()).add(before.lastDiscard());
            passedFan.merge(seat,rules.cappedFan(winFan(before,seat,false,rules)),Math::max);
        }
    }
    void onDraw(int seat){clearPassedPong(seat);passedWin.remove(seat);passedTiles.remove(seat);passedFan.remove(seat);lastGangSeat=-1;lastGangType=0;gangDiscard=-1;}
    void onDiscard(int seat){
        discards.merge(seat,1,Integer::sum);discardCount++;
        groupWinners.clear();groupPayer=-1;
        if(lastGangSeat==seat)gangDiscard=seat;else {lastGangSeat=-1;lastGangType=0;gangDiscard=-1;}
    }
    void onMeld(){lastGangSeat=-1;lastGangType=0;gangDiscard=-1;}
    void onGang(MahjongState before,int seat,int tile,int kind,MahjongRuleConfig rules,long base){
        lastGangSeat=seat;lastGangType=kind;lastGangSource=kind==2?before.lastDiscardSeat():-1;gangDiscard=-1;
        Map<String,Object> rain=new LinkedHashMap<>();rain.put("seat",seat);rain.put("kind",kind);
        List<Map<String,Object>> payments=new ArrayList<>();
        for(int payer:before.hands().keySet())if(payer!=seat&&!before.winners().contains(payer)){
            int units=kind==4?2:kind==3?1:payer==before.lastDiscardSeat()?2:rules.has(16)?1:0;
            if(units>0){long amount=Math.multiplyExact(base,units);add(payer,seat,amount,"KONG");payments.add(Map.of("payer",payer,"amount",amount));}
        }
        rain.put("payments",List.copyOf(payments));rain.put("transferred",false);rains.add(rain);
    }
    void onWin(MahjongState before,int seat,boolean robbed,MahjongRuleConfig rules,long base){
        boolean self=before.currentSeat()==seat&&before.currentSeatHasDrawn();
        int tile=self?before.lastDrawnTile():before.lastDiscard();
        List<Integer> full=new ArrayList<>(before.hands().get(seat));if(full.size()%3==1)full.add(tile);
        winHands.put(seat,List.copyOf(full));if(winOrder.isEmpty())bankerNext=seat;winOrder.add(seat);
        List<FanPattern> details=new ArrayList<>();
        int fan=winFan(before,seat,robbed,rules,details);
        if(full.contains(tile))winDetails.put(seat,new WinningDetail(tile,List.copyOf(details),fan,rules.cappedFan(fan)));
        long amount=Math.multiplyExact(base,rules.fanMultiplier(fan)+(self?rules.selfDrawBaseBonus():0));
        boolean gangFlower=self&&lastGangSeat==seat&&lastGangType==2&&rules.valueOr(18,0)==1;
        if(self&&!gangFlower){
            for(int payer:before.hands().keySet())if(payer!=seat&&!before.winners().contains(payer))add(payer,seat,amount,"SELF_DRAW");
        }else add(gangFlower?lastGangSource:before.lastDiscardSeat(),seat,amount,robbed?"ROB_KONG":gangFlower?"KONG_FLOWER_DISCARD":"DISCARD_WIN");
        if(!self){groupPayer=before.lastDiscardSeat();groupWinners.add(seat);if(groupWinners.size()>1)bankerNext=groupPayer;}
    }
    int winFan(MahjongState before,int seat,boolean robbed,MahjongRuleConfig rules){
        return winFan(before,seat,robbed,rules,null);
    }
    private int winFan(MahjongState before,int seat,boolean robbed,MahjongRuleConfig rules,List<FanPattern> details){
        boolean self=before.currentSeat()==seat&&before.currentSeatHasDrawn();int tile=self?before.lastDrawnTile():before.lastDiscard();
        int fan=ConfiguredMahjongScoring.handFan(rules,before,seat,tile,details);
        if(self)fan+=contribution(details,"自摸加番",rules.selfDrawFanBonus());
        if(discardCount==0&&rules.has(25))fan+=contribution(details,"天胡",rules.at(25,0));
        if(discards.getOrDefault(seat,0)==0&&before.melds().getOrDefault(seat,List.of()).isEmpty()&&rules.has(26))
            fan+=contribution(details,"地胡",rules.at(26,1));
        if(before.wall().isEmpty()&&rules.has(21))fan+=contribution(details,self?"海底捞":"海底炮",rules.at(21,self?0:1));
        if(robbed||lastGangSeat==seat||gangDiscard==before.lastDiscardSeat()&&gangDiscard>=0)
            fan+=contribution(details,robbed?"抢杠胡":self?"杠上花":"杠上炮",1);
        return fan;
    }
    void finishWinGroup(boolean robbed,MahjongRuleConfig rules){
        if(groupWinners.isEmpty()||(!rules.has(17)&&!rules.has(40)))return;
        if(!robbed&&gangDiscard<0)return;
        if(robbed&&lastGangSeat!=groupPayer)return;
        int rainIndex=rains.size()-1;
        // The robbed added kong never earned rain; NewServer transfers the preceding completed kong.
        if(rainIndex<0)return;
        Map<String,Object> rain=rains.get(rainIndex);
        if(Boolean.TRUE.equals(rain.get("transferred"))||number(rain.get("seat"))!=groupPayer)return;
        List<?> payments=(List<?>)rain.get("payments");
        if(groupWinners.size()>1||rules.has(40)){
            for(Object raw:payments){Map<?,?> p=(Map<?,?>)raw;add(groupPayer,number(p.get("payer")),longValue(p.get("amount")),"KONG_REFUND");}
        }else {
            long total=payments.stream().mapToLong(p->longValue(((Map<?,?>)p).get("amount"))).sum();
            if(total>0)add(groupPayer,groupWinners.get(0),total,"CALL_TRANSFER");
        }
        rain.put("transferred",true);
    }
    List<MahjongRegionalRules.SettlementLine> settlement(MahjongState state,MahjongRuleConfig rules,long base){
        List<MahjongRegionalRules.SettlementLine> out=new ArrayList<>(lines);
        // type30=2/3 still audits readiness when all but one players have won (NewServer MahjongRoom.over).
        if(!state.wall().isEmpty()&&rules.valueOr(30,0)<2)return List.copyOf(out);
        Map<Integer,Integer> readyFan=new TreeMap<>();Set<Integer> notReady=new TreeSet<>();
        ConfiguredMahjongRuleSet legality=new ConfiguredMahjongRuleSet(rules);
        for(int seat:state.hands().keySet())if(!state.winners().contains(seat)){
            Integer selected=null;
            for(int tile:rules.inventory("audit").copiesByTile().keySet()){
                if(Collections.frequency(state.hands().get(seat),tile)>=4)continue;
                if(legality.canWin(seat,state.hands().get(seat),tile,state)){
                    int fan=ConfiguredMahjongScoring.handFan(rules,state,seat,tile);
                    selected=selected==null?fan:rules.valueOr(24,0)==0?Math.min(selected,fan):Math.max(selected,fan);
                }
            }
            if(selected==null)notReady.add(seat);else readyFan.put(seat,selected);
        }
        for(int payer:notReady)for(var receiver:readyFan.entrySet())out.add(line(payer,receiver.getKey(),Math.multiplyExact(base,rules.fanMultiplier(receiver.getValue())),"DRAW_AUDIT"));
        int refund=rules.valueOr(30,0);
        if(refund!=0)for(Map<String,Object> rain:rains){
            int receiver=number(rain.get("seat"));
            if(!notReady.contains(receiver)||Boolean.TRUE.equals(rain.get("transferred")))continue;
            for(Object raw:(List<?>)rain.get("payments")){
                Map<?,?> payment=(Map<?,?>)raw;
                out.add(line(receiver,number(payment.get("payer")),Math.multiplyExact(longValue(payment.get("amount")),refund==3?2:1),"NO_READY_KONG_REFUND"));
            }
        }
        return List.copyOf(out);
    }
    Map<String,Object> snapshot(){
        Map<String,Object> out=new LinkedHashMap<>();
        out.put("lines",lines.stream().map(l->Map.of("payer",l.payer(),"receiver",l.receiver(),"points",l.points(),"category",l.category(),"source",l.source())).toList());
        out.put("rains",rains.stream().map(Map::copyOf).toList());out.put("discards",Map.copyOf(discards));
        out.put("passedWin",List.copyOf(passedWin));out.put("winOrder",List.copyOf(winOrder));out.put("winHands",Map.copyOf(winHands));
        if(!winDetails.isEmpty())out.put("winDetails",winningDetails());
        Map<Integer,List<Integer>> passSnapshot=new TreeMap<>();passedTiles.forEach((seat,tiles)->passSnapshot.put(seat,List.copyOf(tiles)));out.put("passedTiles",passSnapshot);
        out.put("passedFan",Map.copyOf(passedFan));
        if(!passedPongTiles.isEmpty()){
            Map<Integer,List<Integer>> pongs=new TreeMap<>();
            passedPongTiles.forEach((seat,tiles)->pongs.put(seat,List.copyOf(tiles)));
            out.put("passedPongTiles",Map.copyOf(pongs));
        }
        out.put("lastGangSeat",lastGangSeat);out.put("lastGangType",lastGangType);out.put("lastGangSource",lastGangSource);
        out.put("gangDiscard",gangDiscard);out.put("discardCount",discardCount);out.put("groupPayer",groupPayer);out.put("groupWinners",List.copyOf(groupWinners));out.put("bankerNext",bankerNext);return Map.copyOf(out);
    }
    static MahjongRoundLedger restore(Object raw){
        if(!(raw instanceof Map<?,?> saved))throw new IllegalArgumentException("reference round ledger required");
        MahjongRoundLedger out=new MahjongRoundLedger();
        for(Object item:(List<?>)saved.get("lines")){Map<?,?> l=(Map<?,?>)item;out.lines.add(new MahjongRegionalRules.SettlementLine(number(l.get("payer")),number(l.get("receiver")),longValue(l.get("points")),String.valueOf(l.get("category")),String.valueOf(l.get("source"))));}
        for(Object item:(List<?>)saved.get("rains")){Map<String,Object> rain=new LinkedHashMap<>();((Map<?,?>)item).forEach((k,v)->rain.put(String.valueOf(k),v));out.rains.add(rain);}
        ((Map<?,?>)saved.get("discards")).forEach((k,v)->out.discards.put(number(k),number(v)));
        for(Object seat:(List<?>)saved.get("passedWin"))out.passedWin.add(number(seat));
        if(saved.get("passedTiles") instanceof Map<?,?> pass)pass.forEach((seat,tiles)->out.passedTiles.put(number(seat),new TreeSet<>(((List<?>)tiles).stream().map(MahjongRoundLedger::number).toList())));
        if(saved.get("passedPongTiles") instanceof Map<?,?> pass)pass.forEach((seat,tiles)->
            out.passedPongTiles.put(number(seat),new TreeSet<>(((List<?>)tiles).stream().map(MahjongRoundLedger::number).toList())));
        if(saved.get("passedFan") instanceof Map<?,?> pass)pass.forEach((seat,fan)->out.passedFan.put(number(seat),number(fan)));
        for(Object seat:(List<?>)saved.get("winOrder"))out.winOrder.add(number(seat));
        for(Object seat:(List<?>)saved.get("groupWinners"))out.groupWinners.add(number(seat));
        ((Map<?,?>)saved.get("winHands")).forEach((k,v)->out.winHands.put(number(k),((List<?>)v).stream().map(MahjongRoundLedger::number).toList()));
        if(saved.get("winDetails") instanceof Map<?,?> details)
            details.forEach((rawSeat,value)->{
                int seat=number(rawSeat);
                WinningDetail detail=WinningDetail.read(value,out.winningHand(seat));
                if(detail!=null&&out.winOrder.contains(seat))out.winDetails.put(seat,detail);
            });
        out.lastGangSeat=number(saved.get("lastGangSeat"));out.lastGangType=number(saved.get("lastGangType"));out.lastGangSource=number(saved.get("lastGangSource"));out.gangDiscard=number(saved.get("gangDiscard"));out.discardCount=number(saved.get("discardCount"));out.groupPayer=number(saved.get("groupPayer"));out.bankerNext=number(saved.get("bankerNext"));return out;
    }
    private void add(int payer,int receiver,long amount,String category){if(amount>0)lines.add(line(payer,receiver,amount,category));}
    private static MahjongRegionalRules.SettlementLine line(int payer,int receiver,long amount,String category){return new MahjongRegionalRules.SettlementLine(payer,receiver,amount,category,"NEWSERVER_CHENGDU_V1");}
    private static int number(Object value){return value instanceof Number n?n.intValue():Integer.parseInt(String.valueOf(value));}
    private static long longValue(Object value){return value instanceof Number n?n.longValue():Long.parseLong(String.valueOf(value));}
}
