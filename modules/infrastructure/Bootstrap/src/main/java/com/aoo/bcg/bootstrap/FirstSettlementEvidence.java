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
    // A creation-only seat is not itself a departure. The caller must separately
    // prove the owner's explicit Hall leave and lock the current membership.
    static boolean undealtCreator(JsonNode s) {
        return initialFixedSeats(s,false);
    }

    static boolean joinedBeforeDeal(JsonNode s) {
        var players=s.path("players");
        var limit=s.path("seatLimit");
        var version=s.path("stateVersion");
        if(!players.isObject() || players.isEmpty() || !limit.isIntegralNumber() || !limit.canConvertToInt()
                || limit.intValue()<players.size() || !limit.equals(s.path("rules").path("playerCount"))
                || !version.isIntegralNumber() || !version.canConvertToLong() || version.longValue()<=0
                || !s.path("ready").isArray() || version.longValue()<(long)players.size()-1+s.path("ready").size()
                || s.has("shuffleSequence") || s.has("totalScores") || s.has("pdkRuleOptions") || s.has("seatRandomSequence")
                || !initialFixedSeats(s,true)) return false;
        var accounts=new java.util.HashSet<Long>();
        var fields=players.fieldNames();
        while(fields.hasNext()) {
            String k=fields.next();
            int seat;
            try { seat=Integer.parseInt(k); } catch(NumberFormatException bad){ return false; }
            var pid=players.path(k);
            if(seat<0 || seat>=limit.intValue() || !Integer.toString(seat).equals(k)
                    || !pid.isIntegralNumber() || !pid.canConvertToLong() || pid.longValue()<=0
                    || !accounts.add(pid.longValue()))return false;
        }
        var ready=new java.util.HashSet<Integer>();
        for(var seat:s.path("ready"))
            if(!seat.isIntegralNumber() || !seat.canConvertToInt() || !players.has(seat.asText())
                    || !ready.add(seat.intValue()))return false;
        return true;
    }

    private static boolean initialFixedSeats(JsonNode s,boolean joined) {
        var owner=s.path("ownerId");
        var players=s.path("players");
        if (!owner.isIntegralNumber() || !owner.canConvertToLong() || owner.longValue()<=0
                || !players.isObject() || (!joined && players.size()!=1) || !owner.equals(players.path("0"))
                || !"WAITING".equals(s.path("phase").asText()) || !no(s.path("state").path("finished"))
                || s.path("state").size()!=1 || s.has("carryBilling") || s.has("mahjongAuthority")
                || s.has("vote") || s.has("dissolveVote") || !s.path("rules").isObject()
                || !s.path("gameCode").isTextual() || s.path("gameCode").asText().isBlank()) return false;
        if(!joined && !zero(s.path("stateVersion")))return false;
        for(String key:new String[]{"roundNo","completedRounds","roundDeadlineEpochMillis"})
            if(!zero(s.path(key)))return false;
        for(String key:new String[]{"roomFinished","roundScored","dissolved","roomTerminal"})
            if(!no(s.path(key)))return false;
        if(!joined && (!s.path("ready").isArray() || !s.path("ready").isEmpty()))return false;
        for(String key:new String[]{"deck","moves","scores"})
            if(!s.path(key).isArray() || !s.path(key).isEmpty())return false;
        var op=s.path("operationDeadline");
        return zero(op.path("deadlineEpochMillis")) && "".equals(op.path("operationId").asText(null))
            && op.path("seatId").isIntegralNumber() && op.path("seatId").longValue()==-1
            && s.path("banker").isIntegralNumber() && s.path("banker").longValue()==-1;
    }

    // An undealt random-seat roster can retain seats after the Hall has
    // committed departures. Never infer a departure from the snapshot alone.
    // Connecting before a seat is chosen can attach the owner as a
    // transient viewer. Durable roster and all Hall departure proofs still apply.
    static boolean waitingView(JsonNode s) {
        if (undealtRoster(s)) return true;
        var viewers=s.path("observers");
        if (!viewers.isObject() || viewers.size()!=1 || !s.path("players").isEmpty()
                || !zero(s.path("stateVersion")) || !zero(s.path("seatRandomSequence"))
                || !viewers.path(s.path("ownerId").asText()).isTextual()
                || !s.path("lastResultRound").isIntegralNumber()
                || !s.path("readySeats").isEmpty() || !s.path("joinOrderSeats").isEmpty()
                || !(s instanceof com.fasterxml.jackson.databind.node.ObjectNode obj)) return false;
        var structural=obj.deepCopy();
        structural.putObject("observers");
        return undealtRoster(structural);
    }
    // Eligibility only. The claim must lock and verify every observer's committed exit.
    static boolean pendingViewerExits(JsonNode s) {
        var viewers=s.path("observers");
        if (!viewers.isObject() || viewers.size()<2 || !viewers.has(s.path("ownerId").asText()) || !s.path("players").isEmpty()
                || !zero(s.path("stateVersion")) || !zero(s.path("seatRandomSequence"))
                || !viewerIds(viewers)
                || !(s instanceof com.fasterxml.jackson.databind.node.ObjectNode obj)) return false;
        var structural=obj.deepCopy();
        structural.putObject("observers");
        return structural.has("lastResultRound") && undealtRoster(structural);
    }
    // Transient viewers must also have committed, instance-bound Hall exits.
    private static boolean viewerIds(JsonNode viewers) {
        for (var e : viewers.properties()) {
            if (!e.getKey().matches("[1-9][0-9]{0,18}") || !e.getValue().isTextual()) return false;
            try { Long.parseLong(e.getKey()); } catch (NumberFormatException invalid) { return false; }
        }
        return true;
    }

    static boolean initialRoster(JsonNode s) {
        if (!"WAITING".equals(s.path("phase").asText()) || !s.path("players").isObject()
                || !s.path("ownerId").canConvertToLong() || !s.path("ownerId").isIntegralNumber()
                || s.path("ownerId").asLong()<=0 || !s.path("rules").isObject()
                || s.has("carryBilling") || s.has("vote") || s.has("dissolveVote")
                || s.has("mahjongAuthority") || !zero(s.path("roundNo"))) return false;
        if (s.has("cumulativeScoreDeltas")) {
            if (s.has("lastResultRound") || s.has("roundScored") || s.has("roomFinished")
                    || s.has("observers") || s.has("dissolved") || s.has("completedRounds")) return false;
            if (!"WAITING".equals(s.path("state").asText()) || !no(s.path("started"))
                    || !emptyMap(s.path("players")) || !emptyMap(s.path("seats"))
                    || !emptyMap(s.path("cumulativeScoreDeltas")) || s.path("operatorSeat").asInt(0)!=-1
                    || !s.path("playVersion").isTextual() || s.path("playVersion").asText().isBlank()) return false;
            for (String k : new String[]{"pot","bettingRound","actionsInRound","currentBlindBet",
                    "operationDeadlineEpochMillis","stateVersion","seatRandomSequence"})
                if (!zero(s.path(k))) return false;
            for (String k : new String[]{"seatJoinOrder","explicitReadySeats"})
                if (!s.path(k).isArray() || !s.path(k).isEmpty()) return false;
            return true;
        }
        return joinedBeforeDeal(s);
    }

    static boolean undealtRoster(JsonNode s) {
        if (initialRoster(s)) return true;
        if (!"WAITING".equals(s.path("phase").asText()) || !no(s.path("started"))
                || !zero(s.path("round")) || !zero(s.path("lastResultRound"))
                || !zero(s.path("lastSettledAtEpochMillis")) || s.has("carryBilling")
                || s.has("dissolveVote") || s.has("mahjongAuthority")
                || s.path("bankerSeat").asInt(0)!=-1 || s.path("lastResultBanker").asInt(0)!=-1
                || !s.path("players").isObject() || !s.path("readySeats").isArray()
                || !s.path("joinOrderSeats").isArray() || !s.path("rules").isObject()
                || !s.path("stateVersion").isIntegralNumber() || s.path("stateVersion").asLong(-1)<0
                || !s.path("seatRandomSequence").isIntegralNumber() || s.path("seatRandomSequence").asLong(-1)<0
                || !s.path("ownerId").isIntegralNumber() || s.path("ownerId").asLong()<=0) return false;
        for(String key:new String[]{"hands","fifthCards","robs","bets","lastResultDelta","lastResultHands","observers"})
            if(!emptyMap(s.path(key)))return false;
        for(String key:new String[]{"splitSeats","historyRecords","continuationSeats"})
            if(!s.path(key).isArray() || !s.path(key).isEmpty())return false;
        for(String key:new String[]{"totalScores","winRounds","lossRounds","bankerRounds","maxRoundWins","bullBullRounds"}){
            if(!s.path(key).isObject())return false;
            for(var value:s.path(key))if(!zero(value))return false;
        }
        var ids=new java.util.HashSet<Long>();
        for(var account:s.path("players"))
            if(!account.isIntegralNumber() || !account.canConvertToLong() || account.longValue()<=0
                    || !ids.add(account.longValue()))return false;
        return unscored(s);
    }

    static boolean unscored(JsonNode s){
        if(undealtCreator(s) || joinedBeforeDeal(s))return true;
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
        if(s.has("lastDelta") && s.has("carryBilling") && s.has("roundScored")
                && !s.has("shuffleSequence") && !s.has("totalScores")){
            // A reservation may advance the version before any deal.
            var attempts=s.path("carryBilling").path("attempts");
            return (zero(s.path("stateVersion")) ? attempts.isEmpty() : released(s)) && emptyMap(s.path("players")) && emptyMap(s.path("handPlayers"))
                    && s.path("roundSeats").isArray() && s.path("roundSeats").isEmpty()
                    && no(s.path("started")) && "WAITING".equals(s.path("phase").asText())
                    && zero(s.path("round")) && zero(s.path("roundNo"))
                    && zero(s.path("roomStartedAtEpochMillis")) && emptyMap(s.path("lastDelta"))
                    && attempts.isArray();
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

    private static boolean released(JsonNode s){
        var b=s.path("carryBilling");
        if(!s.path("stateVersion").isIntegralNumber() || s.path("stateVersion").asLong()<=0
                || !b.path("effects").isArray() || !b.path("effects").isEmpty()
                || !emptyMap(b.path("pendingBySeat")) || !emptyMap(b.path("appliedBySeat"))
                || !b.path("throughOrdinal").isIntegralNumber()
                || !b.path("throughOrdinal").equals(b.path("ackThroughOrdinal"))) return false;
        for(var a:b.path("attempts"))
            if(!no(a.path("used")) || !a.path("terminated").isBoolean() || !a.path("terminated").asBoolean())return false;
        return true;
    }
}
