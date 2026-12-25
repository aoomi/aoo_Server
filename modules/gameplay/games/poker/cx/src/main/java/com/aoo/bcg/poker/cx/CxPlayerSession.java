package com.aoo.bcg.poker.cx;

import java.util.LinkedHashMap;
import java.util.Map;

/** One player's participation, independent of the physical chair and the table hand number. */
final class CxPlayerSession {
    final long id;
    final long player;
    final long initial;
    long start, deadline, supplements, net;
    int firstHand, lastHand, hands, wins, losses;
    boolean stand, settled;

    CxPlayerSession(long id, long player, long initial) {
        this.id=id;
        this.player=player;
        this.initial=initial;
    }

    void dealt(int hand, long now, CxRules rules) {
        if (settled || hand<=lastHand) throw new IllegalStateException("CX duplicate deal");
        if (hands==0) {
            firstHand=hand;
            start=now;
            if (rules.endMode()==CxRules.EndMode.PLAYER_TIME)
                deadline=Math.addExact(now,rules.endValue()*60_000L);
        }
        hands++;
        lastHand=hand;
    }

    boolean due(long now, CxRules rules) {
        return (deadline>0 && now>=deadline)
            || (rules.endMode()==CxRules.EndMode.PLAYER_ROUNDS && hands>=rules.endValue());
    }

    void score(long delta) {
        net=Math.addExact(net,delta);
        if (delta>0) wins++;
        if (delta<0) losses++;
    }

    Map<String,Object> snapshot() {
        var out=new LinkedHashMap<String,Object>();
        out.put("sessionId",id);
        out.put("playerId",player);
        out.put("initialCarry",initial);
        out.put("supplements",supplements);
        out.put("startedAt",start);
        out.put("deadline",deadline);
        out.put("firstHand",firstHand);
        out.put("lastHand",lastHand);
        out.put("hands",hands);
        out.put("net",net);
        out.put("wins",wins);
        out.put("losses",losses);
        out.put("pendingStand",stand);
        out.put("settled",settled);
        return Map.copyOf(out);
    }

    static CxPlayerSession restore(Map<?,?> row) {
        var value=new CxPlayerSession(num(row,"sessionId"),num(row,"playerId"),num(row,"initialCarry"));
        value.supplements=num(row,"supplements");
        value.start=num(row,"startedAt");
        value.deadline=num(row,"deadline");
        value.firstHand=Math.toIntExact(num(row,"firstHand"));
        value.lastHand=Math.toIntExact(num(row,"lastHand"));
        value.hands=Math.toIntExact(num(row,"hands"));
        value.net=num(row,"net");
        value.wins=Math.toIntExact(num(row,"wins"));
        value.losses=Math.toIntExact(num(row,"losses"));
        value.stand=Boolean.TRUE.equals(row.get("pendingStand"));
        value.settled=Boolean.TRUE.equals(row.get("settled"));
        return value;
    }

    private static long num(Map<?,?> row,String key) { return Long.parseLong(row.get(key).toString()); }
}
