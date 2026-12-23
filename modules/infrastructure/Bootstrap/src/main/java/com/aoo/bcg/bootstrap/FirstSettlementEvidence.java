package com.aoo.bcg.bootstrap;

import com.fasterxml.jackson.databind.JsonNode;
import java.sql.*;
import java.util.Set;

/** Read only while holding the route, identity and durable snapshot locks used by the committer. */
final class FirstSettlementEvidence {
    private FirstSettlementEvidence() {}

    static boolean beforeFirst(Connection c,long room,String version,JsonNode state) throws SQLException {
        // The projector persists the ledger before deleting its outbox row. Read in this
        // order with current reads, so a concurrent handover cannot hide a committed round.
        try(var q=c.prepareStatement("SELECT 1 FROM aoo_settlement_outbox WHERE business_id=? FOR UPDATE")){
            q.setString(1,"round:"+room+":1:"+version);
            try(var r=q.executeQuery()){if(r.next())return false;}
        }
        for(String sql:new String[]{
                "SELECT 1 FROM aoo_settlement WHERE room_id=? LIMIT 1 FOR UPDATE",
                "SELECT 1 FROM replay_set_manifest WHERE room_id=? LIMIT 1 FOR UPDATE"}){
            try(var q=c.prepareStatement(sql)){
                q.setLong(1,room);
                try(var r=q.executeQuery()){if(r.next())return false;}
            }
        }
        return unscored(state);
    }

    // Alliance scoring can commit directly without creating a settlement outbox row.
    // The terminal fee proof is read only. A zero-round dissolution never claims points.
    static boolean noClubRound(Connection c,long room,long club)throws SQLException{
        try(var q=c.prepareStatement("SELECT 1 FROM aoo_club_round_score_receipt WHERE room_id=? LIMIT 1 FOR UPDATE")){
            q.setLong(1,room);
            try(var r=q.executeQuery()){if(r.next())return false;}
        }
        try(var q=c.prepareStatement("""
                SELECT club_id,terminal_fee_due_at,
                    terminal_fee_proof IS NULL OR COALESCE(
                      JSON_UNQUOTE(JSON_EXTRACT(terminal_fee_proof,'$.kind'))='DISSOLVED'
                      AND JSON_EXTRACT(terminal_fee_proof,'$.rounds')=0,FALSE)
                FROM aoo_hall_room_entry_policy WHERE room_id=? FOR UPDATE
                """)){
            q.setLong(1,room);
            try(var r=q.executeQuery()){
                return !r.next() || (r.getLong(1)==club && r.getTimestamp(2)==null && r.getBoolean(3));
            }
        }
    }

    private static boolean zero(JsonNode n){return n.isIntegralNumber() && n.canConvertToLong() && n.longValue()==0;}
    private static boolean initial(JsonNode n){return zero(n) || (n.isIntegralNumber() && n.canConvertToLong() && n.longValue()==1);}
    private static boolean no(JsonNode n){return n.isBoolean() && !n.booleanValue();}
    private static boolean emptyMap(JsonNode n){return n.isObject() && n.isEmpty();}

    // Inspect the saved result, including zero-score hands. The current round number alone
    // never proves absence of a settlement. Later hands can reset their roundScored flag.
    static boolean unscored(JsonNode s){
        if(s.has("roundScored") && !no(s.path("roundScored")))return false;
        if(s.has("completedRounds") && !zero(s.path("completedRounds")))return false;
        if(s.has("roomFinished") && !no(s.path("roomFinished")))return false;
        var state=s.path("state");
        if(s.has("mahjongAuthority")){
            var core=s.path("mahjongAuthority");
            return no(s.path("roundScored")) && zero(s.path("completedRounds"))
                    && no(s.path("roomFinished")) && initial(s.path("roundNo"))
                    && core.path("roundNo").asLong(-1)==s.path("roundNo").longValue()
                    && ("WAITING".equals(core.path("state").asText()) && zero(s.path("roundNo"))
                        || no(core.path("state").path("finished")));
        }
        if(s.has("roundScored")){
            // Rematch resets roundNo and roundScored, but the authority's deal sequence
            // spans the entire room. Never refund a fresh hand in a reused series.
            return initial(s.path("roundNo")) && s.path("totalScores").isObject()
                    && initial(s.path("shuffleSequence"))
                    && s.path("shuffleSequence").longValue()==s.path("roundNo").longValue()
                    && ("WAITING".equals(state.asText()) || no(state.path("finished")));
        }
        if(s.has("lastResultRound"))
            return initial(s.path("round")) && zero(s.path("lastResultRound"))
                    && emptyMap(s.path("lastResultDelta")) && zero(s.path("lastSettledAtEpochMillis"));
        if(s.has("lastDelta")){
            var attempts=s.path("carryBilling").path("attempts");
            if(!attempts.isArray())return false;
            for(var attempt:attempts){
                if(!attempt.path("kind").isTextual() || !attempt.path("applied").isBoolean())return false;
                if("RESTART".equals(attempt.path("kind").textValue()) && attempt.path("applied").booleanValue())
                    return false;
            }
            return initial(s.path("round")) && emptyMap(s.path("lastDelta"));
        }
        if(s.has("cumulativeScoreDeltas"))
            return initial(s.path("roundNo")) && emptyMap(s.path("cumulativeScoreDeltas"))
                    && Set.of("WAITING","PLAYING").contains(state.asText());
        if(s.has("lastSequence") && s.has("ready") && s.has("rules"))
            return "WAITING".equals(state.asText()) || state.path("hands").isObject()
                    && Set.of("PLAYING","REVEALED","RESPONDING").contains(state.path("phase").asText());
        return s.has("winner") && s.path("winner").asInt(0)==-1 && s.path("points").isObject()
                && Set.of("WAITING","PLAYING").contains(s.path("phase").asText());
    }
}
