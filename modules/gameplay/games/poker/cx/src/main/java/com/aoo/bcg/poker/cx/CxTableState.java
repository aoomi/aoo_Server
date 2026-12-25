package com.aoo.bcg.poker.cx;

import java.util.*;

/** Persistent state for spectator-first tables. The dealt roster survives seat changes. */
final class CxTableState {
    final Map<Integer,CxPlayerSession> cycles=new LinkedHashMap<>();
    final Map<Integer,Long> reservations=new LinkedHashMap<>(), dealt=new LinkedHashMap<>();
    final Map<Long,Map<String,Object>> summaries=new LinkedHashMap<>();
    final Map<Long,Long> departed=new LinkedHashMap<>();
    final Map<Long,Long> poolShares=new TreeMap<>();
    long nextId, nextAction, poolBefore, scoredVersion=-1;
    Map<Long,Long> refunds=Map.of();
    Map<Long,Long> handCycles=Map.of();
    String endReason="";

    void join(int seat,long player,long initial) {
        reservations.remove(seat);
        cycles.put(seat,new CxPlayerSession(++nextId,player,initial));
        summaries.remove(player);
    }

    void deal(Map<Integer,Long> participants,int hand,long now,long pool,CxRules rules) {
        dealt.clear();
        dealt.putAll(participants);
        poolBefore=pool;
        refunds=Map.of();
        var ids=new TreeMap<Long,Long>();
        participants.forEach((seat,player)->{
            var cycle=cycles.get(seat);
            if(cycle.player!=player)throw new IllegalStateException("CX stale chair");
            cycle.dealt(hand,now,rules);
            ids.put(player,cycle.id);
        });
        handCycles=Map.copyOf(ids);
    }

    void close(int seat,long balance,long now,String reason,long version) {
        var cycle=cycles.get(seat);
        if(cycle==null || cycle.settled || cycle.hands==0)return;
        if(Math.addExact(Math.addExact(cycle.initial,cycle.supplements),cycle.net)!=balance)
            throw new IllegalStateException("CX cycle balance mismatch");
        cycle.settled=true;
        cycle.stand=false;
        var summary=new LinkedHashMap<>(cycle.snapshot());
        summary.put("balance",balance);
        summary.put("endedAt",now);
        summary.put("reason",reason);
        summary.put("version",version);
        summaries.put(cycle.player,Map.copyOf(summary));
    }

    Map<String,Object> snapshot() {
        Map<Integer,Object> active=new LinkedHashMap<>();
        cycles.forEach((seat,cycle)->active.put(seat,cycle.snapshot()));
        Map<String,Object> out=new LinkedHashMap<>();
        out.put("cycles",Map.copyOf(active));
        out.put("departed",Map.copyOf(departed));
        out.put("summaries",Map.copyOf(summaries));
        out.put("reservations",Map.copyOf(reservations));
        out.put("dealt",Map.copyOf(dealt));
        out.put("nextId",nextId);
        out.put("nextAction",nextAction);
        out.put("poolBefore",poolBefore);
        out.put("poolShares",Map.copyOf(poolShares));
        out.put("refunds",refunds);
        out.put("handCycles",handCycles);
        out.put("scoredVersion",scoredVersion);
        out.put("endReason",endReason);
        return Map.copyOf(out);
    }

    void restore(Map<String,Object> in,Map<Integer,Long> players) {
        if(in.containsKey("departed"))departed.putAll(amounts(in,"departed"));
        nextId=num(in.get("nextId"));
        nextAction=num(in.get("nextAction"));
        poolBefore=num(in.get("poolBefore"));
        scoredVersion=num(in.get("scoredVersion"));
        endReason=in.get("endReason").toString();
        rows(in,"cycles").forEach((k,v)->{
            int seat=Integer.parseInt(k.toString());
            var c=CxPlayerSession.restore((Map<?,?>)v);
            if(!Objects.equals(players.get(seat),c.player)||c.id<=0||c.id>nextId)
                throw new IllegalArgumentException("CX invalid cycle identity");
            cycles.put(seat,c);
        });
        rows(in,"summaries").forEach((k,v)->{
            var row=(Map<?,?>)v;
            var summary=new LinkedHashMap<>(CxPlayerSession.restore(row).snapshot());
            for(String field:List.of("endedAt","balance","version"))summary.put(field,num(row.get(field)));
            summary.put("reason",row.get("reason"));
            if(num(k)!=num(summary.get("playerId")))throw new IllegalArgumentException("CX private result mismatch");
            summaries.put(num(k),Map.copyOf(summary));
        });
        rows(in,"reservations").forEach((k,v)->reservations.put(Integer.parseInt(k.toString()),num(v)));
        rows(in,"dealt").forEach((k,v)->dealt.put(Integer.parseInt(k.toString()),num(v)));
        rows(in,"poolShares").forEach((k,v)->poolShares.put(num(k),num(v)));
        refunds=amounts(in,"refunds");
        handCycles=amounts(in,"handCycles");
        var seats=new HashSet<>(cycles.keySet());
        seats.addAll(reservations.keySet());
        if(!seats.equals(players.keySet())||seats.size()!=cycles.size()+reservations.size())
            throw new IllegalArgumentException("CX seat state mismatch");
    }

    private static long num(Object raw){return Long.parseLong(raw.toString());}
    private static Map<?,?> rows(Map<?,?> in,String key){return (Map<?,?>)Objects.requireNonNull(in.get(key));}
    private static Map<Long,Long> amounts(Map<?,?> in,String key){
        Map<Long,Long> out=new TreeMap<>();
        rows(in,key).forEach((k,v)->out.put(num(k),num(v)));
        return Map.copyOf(out);
    }
}
