package com.aoo.bcg.mahjong;

import java.util.*;

/** Per-round history for the reference rules. Amounts are integral hundredths of a displayed point. */
final class ChengduReferenceRoundLedger {
    private final List<MahjongRegionalRules.SettlementLine> lines=new ArrayList<>();
    private final List<Map<String,Object>> rains=new ArrayList<>();
    private final Map<Integer,Integer> discards=new TreeMap<>();
    private final Set<Integer> passedWin=new TreeSet<>();
    private final Map<Integer,Set<Integer>> passedTiles=new TreeMap<>();
    private final Map<Integer,Integer> passedFan=new TreeMap<>();
    private final List<Integer> winOrder=new ArrayList<>();
    private int lastGangSeat=-1,lastGangType=0,lastGangSource=-1,gangDiscard=-1,discardCount;
    private int groupPayer=-1;private final List<Integer> groupWinners=new ArrayList<>();
    private int bankerNext=-1;
    private final Map<Integer,List<Integer>> winHands=new TreeMap<>();

    boolean passed(int seat){return passedWin.contains(seat);}
    List<Integer> winningHand(int seat){return winHands.getOrDefault(seat,List.of());}
    List<Integer> winningOrder(){return List.copyOf(winOrder);}
    boolean blocked(int seat,int tile,MahjongState state,ChengduReferenceMahjongRules rules){
        if(!passed(seat))return false;
        if(passedTiles.getOrDefault(seat,Set.of()).contains(tile))return true;
        if(rules.valueOr(56,0)==2)return !rules.has(5)||!ChengduReferenceMahjongScoring.isYaoJiu(state,seat,tile);
        return rules.cappedFan(winFan(state,seat,false,rules))<=passedFan.getOrDefault(seat,Integer.MAX_VALUE);
    }
    int nextDealer(int fallback){return bankerNext>=0?bankerNext:fallback;}
    void onPass(int seat,MahjongState before,ChengduReferenceMahjongRules rules){
        if(before.window().allows(seat,MahjongOperation.HU)){
            passedWin.add(seat);passedTiles.computeIfAbsent(seat,k->new TreeSet<>()).add(before.lastDiscard());
            passedFan.merge(seat,rules.cappedFan(winFan(before,seat,false,rules)),Math::max);
        }
    }
    void onDraw(int seat){passedWin.remove(seat);passedTiles.remove(seat);passedFan.remove(seat);lastGangSeat=-1;lastGangType=0;gangDiscard=-1;}
    void onDiscard(int seat){
        discards.merge(seat,1,Integer::sum);discardCount++;
        groupWinners.clear();groupPayer=-1;
        if(lastGangSeat==seat)gangDiscard=seat;else {lastGangSeat=-1;lastGangType=0;gangDiscard=-1;}
    }
    void onMeld(){lastGangSeat=-1;lastGangType=0;gangDiscard=-1;}
    void onGang(MahjongState before,int seat,int tile,int kind,ChengduReferenceMahjongRules rules,long base){
        lastGangSeat=seat;lastGangType=kind;lastGangSource=kind==2?before.lastDiscardSeat():-1;gangDiscard=-1;
        Map<String,Object> rain=new LinkedHashMap<>();rain.put("seat",seat);rain.put("kind",kind);
        List<Map<String,Object>> payments=new ArrayList<>();
        for(int payer:before.hands().keySet())if(payer!=seat&&!before.winners().contains(payer)){
            int units=kind==4?2:kind==3?1:payer==before.lastDiscardSeat()?2:rules.has(16)?1:0;
            if(units>0){long amount=Math.multiplyExact(base,units);add(payer,seat,amount,"KONG");payments.add(Map.of("payer",payer,"amount",amount));}
        }
        rain.put("payments",List.copyOf(payments));rain.put("transferred",false);rains.add(rain);
    }
    void onWin(MahjongState before,int seat,boolean robbed,ChengduReferenceMahjongRules rules,long base){
        boolean self=before.currentSeat()==seat&&before.currentSeatHasDrawn();
        int tile=self?before.lastDrawnTile():before.lastDiscard();
        List<Integer> full=new ArrayList<>(before.hands().get(seat));if(full.size()%3==1)full.add(tile);
        winHands.put(seat,List.copyOf(full));if(winOrder.isEmpty())bankerNext=seat;winOrder.add(seat);
        int fan=winFan(before,seat,robbed,rules);
        long amount=Math.multiplyExact(base,rules.fanMultiplier(fan)+(self?rules.selfDrawBaseBonus():0));
        boolean gangFlower=self&&lastGangSeat==seat&&lastGangType==2&&rules.valueOr(18,0)==1;
        if(self&&!gangFlower){
            for(int payer:before.hands().keySet())if(payer!=seat&&!before.winners().contains(payer))add(payer,seat,amount,"SELF_DRAW");
        }else add(gangFlower?lastGangSource:before.lastDiscardSeat(),seat,amount,robbed?"ROB_KONG":gangFlower?"KONG_FLOWER_DISCARD":"DISCARD_WIN");
        if(!self){groupPayer=before.lastDiscardSeat();groupWinners.add(seat);if(groupWinners.size()>1)bankerNext=groupPayer;}
    }
    int winFan(MahjongState before,int seat,boolean robbed,ChengduReferenceMahjongRules rules){
        boolean self=before.currentSeat()==seat&&before.currentSeatHasDrawn();int tile=self?before.lastDrawnTile():before.lastDiscard();
        int fan=ChengduReferenceMahjongScoring.handFan(rules,before,seat,tile);
        if(self)fan+=rules.selfDrawFanBonus();
        if(discardCount==0&&rules.has(25))fan+=rules.at(25,0);
        if(discards.getOrDefault(seat,0)==0&&before.melds().getOrDefault(seat,List.of()).isEmpty()&&rules.has(26))fan+=rules.at(26,1);
        if(before.wall().isEmpty()&&rules.has(21))fan+=rules.at(21,self?0:1);
        if(robbed||lastGangSeat==seat||gangDiscard==before.lastDiscardSeat()&&gangDiscard>=0)fan++;
        return fan;
    }
    void finishWinGroup(boolean robbed,ChengduReferenceMahjongRules rules){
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
    List<MahjongRegionalRules.SettlementLine> settlement(MahjongState state,ChengduReferenceMahjongRules rules,long base){
        List<MahjongRegionalRules.SettlementLine> out=new ArrayList<>(lines);
        // type30=2/3 still audits readiness when all but one players have won (NewServer MahjongRoom.over).
        if(!state.wall().isEmpty()&&rules.valueOr(30,0)<2)return List.copyOf(out);
        Map<Integer,Integer> readyFan=new TreeMap<>();Set<Integer> notReady=new TreeSet<>();
        ChengduReferenceMahjongRuleSet legality=new ChengduReferenceMahjongRuleSet(rules);
        for(int seat:state.hands().keySet())if(!state.winners().contains(seat)){
            Integer selected=null;
            for(int tile:rules.inventory("audit").copiesByTile().keySet()){
                if(Collections.frequency(state.hands().get(seat),tile)>=4)continue;
                if(legality.canWin(seat,state.hands().get(seat),tile,state)){
                    int fan=ChengduReferenceMahjongScoring.handFan(rules,state,seat,tile);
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
        Map<Integer,List<Integer>> passSnapshot=new TreeMap<>();passedTiles.forEach((seat,tiles)->passSnapshot.put(seat,List.copyOf(tiles)));out.put("passedTiles",passSnapshot);
        out.put("passedFan",Map.copyOf(passedFan));
        out.put("lastGangSeat",lastGangSeat);out.put("lastGangType",lastGangType);out.put("lastGangSource",lastGangSource);
        out.put("gangDiscard",gangDiscard);out.put("discardCount",discardCount);out.put("groupPayer",groupPayer);out.put("groupWinners",List.copyOf(groupWinners));out.put("bankerNext",bankerNext);return Map.copyOf(out);
    }
    static ChengduReferenceRoundLedger restore(Object raw){
        if(!(raw instanceof Map<?,?> saved))throw new IllegalArgumentException("reference round ledger required");
        ChengduReferenceRoundLedger out=new ChengduReferenceRoundLedger();
        for(Object item:(List<?>)saved.get("lines")){Map<?,?> l=(Map<?,?>)item;out.lines.add(new MahjongRegionalRules.SettlementLine(number(l.get("payer")),number(l.get("receiver")),longValue(l.get("points")),String.valueOf(l.get("category")),String.valueOf(l.get("source"))));}
        for(Object item:(List<?>)saved.get("rains")){Map<String,Object> rain=new LinkedHashMap<>();((Map<?,?>)item).forEach((k,v)->rain.put(String.valueOf(k),v));out.rains.add(rain);}
        ((Map<?,?>)saved.get("discards")).forEach((k,v)->out.discards.put(number(k),number(v)));
        for(Object seat:(List<?>)saved.get("passedWin"))out.passedWin.add(number(seat));
        if(saved.get("passedTiles") instanceof Map<?,?> pass)pass.forEach((seat,tiles)->out.passedTiles.put(number(seat),new TreeSet<>(((List<?>)tiles).stream().map(ChengduReferenceRoundLedger::number).toList())));
        if(saved.get("passedFan") instanceof Map<?,?> pass)pass.forEach((seat,fan)->out.passedFan.put(number(seat),number(fan)));
        for(Object seat:(List<?>)saved.get("winOrder"))out.winOrder.add(number(seat));
        for(Object seat:(List<?>)saved.get("groupWinners"))out.groupWinners.add(number(seat));
        ((Map<?,?>)saved.get("winHands")).forEach((k,v)->out.winHands.put(number(k),((List<?>)v).stream().map(ChengduReferenceRoundLedger::number).toList()));
        out.lastGangSeat=number(saved.get("lastGangSeat"));out.lastGangType=number(saved.get("lastGangType"));out.lastGangSource=number(saved.get("lastGangSource"));out.gangDiscard=number(saved.get("gangDiscard"));out.discardCount=number(saved.get("discardCount"));out.groupPayer=number(saved.get("groupPayer"));out.bankerNext=number(saved.get("bankerNext"));return out;
    }
    private void add(int payer,int receiver,long amount,String category){if(amount>0)lines.add(line(payer,receiver,amount,category));}
    private static MahjongRegionalRules.SettlementLine line(int payer,int receiver,long amount,String category){return new MahjongRegionalRules.SettlementLine(payer,receiver,amount,category,"NEWSERVER_CHENGDU_V1");}
    private static int number(Object value){return value instanceof Number n?n.intValue():Integer.parseInt(String.valueOf(value));}
    private static long longValue(Object value){return value instanceof Number n?n.longValue():Long.parseLong(String.valueOf(value));}
}
