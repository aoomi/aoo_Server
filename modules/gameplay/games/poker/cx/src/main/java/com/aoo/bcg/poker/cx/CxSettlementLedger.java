package com.aoo.bcg.poker.cx;

import java.math.BigInteger;
import java.util.*;

/** Remaining mango belongs proportionally to the unpaid contributions in fixed matches. */
final class CxSettlementLedger {
    private CxSettlementLedger() {}

    static void track(CxTableState table, Map<Integer,Integer> contributions, long pool) {
        var shares=table.poolShares;
        table.dealt.forEach((seat,id)->shares.merge(id,contributions.getOrDefault(seat,0).longValue(),Math::addExact));
        long total=shares.values().stream().reduce(0L,Math::addExact);
        if(pool<0||pool>total) throw new IllegalStateException("CX invalid pool");
        if(pool==0){shares.clear();return;}
        if(pool==total)return;
        var weights=new TreeMap<Long,BigInteger>();
        long remaining=pool;
        for(var entry:shares.entrySet()){
            var parts=BigInteger.valueOf(entry.getValue()).multiply(BigInteger.valueOf(pool))
                    .divideAndRemainder(BigInteger.valueOf(total));
            entry.setValue(parts[0].longValueExact());
            remaining-=entry.getValue();
            weights.put(entry.getKey(),parts[1]);
        }
        // Stable player-id tie break, even after JSON restore.
        weights.keySet().stream().sorted(Comparator.comparing(weights::get,Comparator.reverseOrder()))
                .limit(remaining).forEach(id->shares.merge(id,1L,Long::sum));
    }

    static Map<Long,Long> refund(CxTableState table) {
        table.refunds=Map.copyOf(table.poolShares);
        table.poolShares.clear();
        return table.refunds;
    }

    static void verify(Map<Long,Long> delta,long before,long after,long refund,long unallocated){
        long sum=delta.values().stream().reduce(0L,Math::addExact);
        if(Math.addExact(sum,Math.subtractExact(after,before))!=Math.subtractExact(refund,unallocated))
            throw new IllegalStateException("CX unbalanced hand");
    }
}
