package com.aoo.bcg.bootstrap;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.util.Map;
import java.util.TreeMap;

/** Uses the existing fenced snapshot transaction. Never charges or applies the same scores again. */
final class CxCycleHistory {
    private CxCycleHistory() {}

    static void append(Connection db,ObjectMapper json,Map<String,Object> state) throws Exception {
        if (!"chengdu2999".equals(state.get("gameCode")) || !(state.get("cxTable") instanceof Map<?,?> table)
                || !(table.get("summaries") instanceof Map<?,?> results))return;
        long version=value(state,"stateVersion");
        if(table.get("departed") instanceof Map<?,?> departed) {
            for(var release:departed.entrySet())if(((Number)release.getValue()).longValue()==version)
                com.aoo.bcg.lobby.RoomOnboardingStore.endSeat(db,Long.parseLong(release.getKey().toString()),
                        value(state,"roomId"),java.time.Instant.now());
        }
        for (var entry:results.entrySet()) {
            var row=(Map<?,?>)entry.getValue();
            if(value(row,"version")!=version)continue;
            long player=value(row,"playerId");
            if(player!=Long.parseLong(entry.getKey().toString()))throw new IllegalStateException("CX history identity mismatch");
            long room=value(state,"roomId"), cycle=value(row,"sessionId");
            var canonical=new TreeMap<String,Object>();
            row.forEach((key,v)->canonical.put(key.toString(),v));
            String payload=json.writeValueAsString(canonical);
            try(var query=db.prepareStatement("SELECT result_payload FROM aoo_cx_player_settlement WHERE room_id=? AND player_id=? AND cycle_no=?")){
                query.setLong(1,room);query.setLong(2,player);query.setLong(3,cycle);
                try(var existing=query.executeQuery()){
                    if(existing.next()){
                        if(!payload.equals(existing.getString(1)))throw new IllegalStateException("CX conflicting settlement");
                        continue;
                    }
                }
            }
            try(var insert=db.prepareStatement("""
                INSERT INTO aoo_cx_player_settlement(room_id,player_id,cycle_no,play_version,settlement_mode,
                  first_hand,last_hand,played_hands,net_score,started_at_ms,ended_at_ms,result_payload)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?)
                """)){
                insert.setLong(1,room);
                insert.setLong(2,player);
                insert.setLong(3,cycle);
                insert.setString(4,state.get("playVersion").toString());
                insert.setString(5,((Map<?,?>)state.get("rules")).get("settlementMode").toString());
                insert.setLong(6,value(row,"firstHand"));
                insert.setLong(7,value(row,"lastHand"));
                insert.setLong(8,value(row,"hands"));
                insert.setLong(9,value(row,"net"));
                insert.setLong(10,value(row,"startedAt"));
                insert.setLong(11,value(row,"endedAt"));
                insert.setString(12,payload);
                insert.executeUpdate();
            }
        }
    }

    private static long value(Map<?,?> row,String key){return ((Number)row.get(key)).longValue();}
}
