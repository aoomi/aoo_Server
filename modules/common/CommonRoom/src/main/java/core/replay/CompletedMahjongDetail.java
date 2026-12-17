package core.replay;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.aoo.bcg.gamespi.ChengduMahjongIdentity;
import java.security.MessageDigest;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Projects only what the original viewer's scored settlement already revealed. */
public final class CompletedMahjongDetail {
    private CompletedMahjongDetail() {}

    // The physical archive segment may contain a continuation or a later
    // dissolution. Only the scored logical round identifies a settlement.
    private static final String TERMINAL_FILTER =
            " AND JSON_UNQUOTE(JSON_EXTRACT(CONVERT(payload USING utf8mb4),'$.phase'))='SETTLED'"
            + " AND JSON_UNQUOTE(JSON_EXTRACT(CONVERT(payload USING utf8mb4),'$.roundScored'))='true'";
    private static final String SQL = """
            WITH authorized AS (
              SELECT set_id,seat_id FROM replay_participant WHERE room_id=? AND player_id=?
              UNION SELECT set_id,seat_id FROM replay_participant_archive WHERE room_id=? AND player_id=?
            ), played AS (
              SELECT room_id,set_id,release_id,event_sequence,payload,content_hash,created_at,play_version
                FROM perspective_replay_event WHERE room_id=? AND owner_player_id=? AND visibility='PLAYER_PRIVATE'%s
              UNION ALL
              SELECT room_id,set_id,release_id,event_sequence,payload,content_hash,created_at,play_version
                FROM perspective_replay_event_archive WHERE room_id=? AND owner_player_id=? AND visibility='PLAYER_PRIVATE'%s
            )
            SELECT e.set_id,e.event_sequence,e.payload,e.content_hash,e.created_at,p.seat_id,s.short_code
              FROM played e JOIN authorized p ON p.set_id=e.set_id
              JOIN aoo_hall_room h ON h.room_id=e.room_id AND h.release_id=e.release_id AND e.play_version=h.play_version
              LEFT JOIN replay_short_code s ON s.room_id=e.room_id AND s.set_id=e.set_id
                       AND s.status='ACTIVE' AND (s.expires_at IS NULL OR s.expires_at>CURRENT_TIMESTAMP(3))
             WHERE h.play_version=? ORDER BY e.event_sequence,e.set_id LIMIT 513
            """.formatted(TERMINAL_FILTER,TERMINAL_FILTER);
    record Terminal(int setId,long sequence,java.time.Instant at,String code,JsonNode frame) {}
    public record Meld(List<Integer> tiles,boolean concealed) {}
    public record Seat(String playerId,List<Integer> handTiles,List<Meld> melds,Integer winningSequence) {}
    public record Cards(long stateVersion,int totalRounds,Integer scoreScale,List<Seat> seats) {}

    static Map<Integer,Terminal> readMatch(Connection c,ObjectMapper json,long viewer,long room,
                                            ChengduMahjongIdentity identity) throws Exception {
        Map<Integer,Terminal> first=new LinkedHashMap<>();
        var conflicted=new HashSet<Integer>();
        try(var q=c.prepareStatement(SQL)){
            q.setQueryTimeout(3);
            for(int i=1;i<=7;i+=2){q.setLong(i,room);q.setLong(i+1,viewer);}
            q.setString(9,identity.playVersion());
            try(var r=q.executeQuery()){
                int n=0;
                while(r.next()){
                    if(++n>512)return Map.of();
                    int set=r.getInt(1);long seq=r.getLong(2);
                    byte[] bytes=r.getBytes(3);var at=r.getTimestamp(5);
                    int seat=r.getInt(6);
                    if(r.wasNull()||seat<0||seat>3||set<0||set>64||seq<0||at==null
                            ||bytes==null||bytes.length>262144)return Map.of();
                    String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
                    if(!hash.equals(r.getString(4)))return Map.of();
                    var frame=json.readTree(bytes);
                    int round=smallInt(frame.path("roundNo"),1,64);
                    if(round<1||!scoredTerminal(frame,room,round,identity))continue;
                    if(!Long.toString(viewer).equals(frame.path("seats").path(Integer.toString(seat)).path("playerId").asText()))
                        return Map.of();
                    var prev=first.putIfAbsent(round,new Terminal(set,seq,at.toInstant(),r.getString(7),frame));
                    if(prev!=null && (seq==prev.sequence()
                            || !frame.path("roundScoreDelta").equals(prev.frame().path("roundScoreDelta"))
                            || !frame.path("totalScore").equals(prev.frame().path("totalScore"))))conflicted.add(round);
                }
            }
        }
        conflicted.forEach(first::remove);
        return first;
    }

    static boolean scoreMatches(JsonNode settlement,JsonNode frame){
        var scores=frame.path("roundScoreDelta");var entries=settlement.path("entries");
        if(!scores.isObject()||!entries.isArray()||scores.size()!=entries.size())return false;
        for(var row:entries){
            JsonNode delta=scores.path(row.path("playerId").asText());
            if(!delta.isIntegralNumber()||!row.path("scoreDelta").isNumber()
                    ||delta.decimalValue().compareTo(row.path("scoreDelta").decimalValue())!=0)return false;
        }
        return true;
    }

    // A historical room can have scored, revealed rounds with no separate
    // settlement rows. Return those as a read-only projection only when every
    // step, participant, cumulative total and the entire actual ROUND ledger agree.
    static List<RecordReplayQueryService.RoundResult> completeMatch(Connection c,ObjectMapper json,long viewer,
             long room,ChengduMahjongIdentity identity,Map<Integer,Terminal> frames,
             List<RecordReplayQueryService.RoundResult> formal,JsonNode rules)throws Exception{
        if(formal.isEmpty()||rules==null)return formal;
        int count=formal.getLast().roundNo();
        if(count<1||count>64||formal.size()>=count||frames.size()!=count)return formal;
        Map<Integer,RecordReplayQueryService.RoundResult> byRound=new LinkedHashMap<>();
        for(var result:formal)if(result.mahjong()==null||byRound.put(result.roundNo(),result)!=null)return formal;
        Map<String,java.math.BigInteger> totals=new LinkedHashMap<>();
        var pages=new ArrayList<RecordReplayQueryService.RoundResult>();
        long lastSeq=-1;var sets=new HashSet<Integer>();
        for(int i=1;i<=count;i++){
            var t=frames.get(i);
            if(t==null||lastSeq>=t.sequence()||!sets.add(t.setId()))return formal;
            lastSeq=t.sequence();
            var frame=t.frame();var scores=frame.path("roundScoreDelta");var sum=frame.path("totalScore");
            if(smallInt(frame.path("completedRounds"),1,64)!=i||!scores.isObject()||!sum.isObject()
                    ||scores.size()!=sum.size()||scores.size()<2||scores.size()>4
                    ||(i>1&&scores.size()!=totals.size())||!frame.path("scoreScale").asText().equals(rules.path("scoreScale").asText())
                    ||!List.of("1","100").contains(frame.path("scoreScale").asText()))return formal;
            var payload=json.createObjectNode().put("roomId",room).put("roundNo",i).put("playVersion",identity.playVersion())
                    .put("replaySetId",t.setId()).put("scoreScale",frame.path("scoreScale").asInt())
                    .put("scoreSource","SCORED_TERMINAL");
            var entries=payload.putArray("entries");
            java.math.BigInteger net=java.math.BigInteger.ZERO;
            for(var it=scores.fields();it.hasNext();){
                var pair=it.next();var id=pair.getKey();var delta=pair.getValue();
                if(!id.matches("[1-9][0-9]{0,18}")||(i>1&&!totals.containsKey(id))||!delta.isIntegralNumber()
                        ||!delta.canConvertToLong()||!sum.path(id).isIntegralNumber())return formal;
                if(!totals.merge(id,delta.bigIntegerValue(),java.math.BigInteger::add).equals(sum.path(id).bigIntegerValue()))return formal;
                net=net.add(delta.bigIntegerValue());
                entries.addObject().put("playerId",id).put("scoreDelta",delta.longValue());
            }
            if(net.signum()!=0)return formal;
            if(byRound.containsKey(i)){pages.add(byRound.get(i));continue;}
            var cards=project(frame,viewer,room,i,identity,payload);
            if(cards==null)return formal;
            pages.add(new RecordReplayQueryService.RoundResult(i,identity.playVersion(),payload,t.at(),t.code(),cards,"completed-mahjong-v1"));
        }
        try(var q=c.prepareStatement("""
            SELECT s.round_no,x.player_id,x.score_delta FROM aoo_settlement s JOIN aoo_settlement_score x
                ON x.settlement_id=s.settlement_id WHERE s.room_id=? AND s.round_no>0 AND x.score_reason='ROUND'
            """)){
            q.setLong(1,room);var checked=new HashSet<String>();
            try(var r=q.executeQuery()){
                while(r.next()){
                    int round=r.getInt(1);var pid=r.getString(2);var value=r.getBigDecimal(3);
                    if(!byRound.containsKey(round)||!totals.containsKey(pid)||value==null||!checked.add(round+":"+pid)
                            ||frames.get(round).frame().path("roundScoreDelta").path(pid).decimalValue().compareTo(value)!=0)return formal;
                    totals.put(pid,totals.get(pid).subtract(value.toBigIntegerExact()));
                }
            }
            if(checked.size()!=formal.size()*totals.size()||totals.values().stream().anyMatch(x->x.signum()!=0))return formal;
        }
        return pages;
    }

    static Cards project(JsonNode frame,long viewer,long room,int round,ChengduMahjongIdentity identity,JsonNode settlement){
        if(settlement==null||!scoredTerminal(frame,room,round,identity))return null;
        int total=smallInt(frame.path("totalRounds"),round,64);
        int rawScale=smallInt(frame.path("scoreScale"),1,100);
        Integer scale=rawScale==1||rawScale==100?rawScale:null;
        if(total<0)return null;
        var seats=frame.path("seats");
        var entries=settlement.path("entries");
        var winners=frame.path("winningOrder");
        var melds=frame.path("melds");
        if(seats.size()<2||seats.size()>4||!entries.isArray()||entries.size()!=seats.size()
                ||(!melds.isMissingNode()&&!melds.isObject()) || (!winners.isMissingNode()&&!winners.isArray()))return null;
        Map<String,JsonNode> known=new LinkedHashMap<>();
        for(var row:entries){
            String id=row.path("playerId").asText();
            if(!id.matches("[1-9][0-9]{0,18}") || known.putIfAbsent(id,row)!=null)return null;
        }
        if(!known.containsKey(Long.toString(viewer)))return null;
        var positions=new LinkedHashMap<Integer,Integer>();
        if(winners.size()>seats.size())return null;
        for(var entry:winners){
            int seat=smallInt(entry,0,3);
            if(seat<0 || !seats.has(Integer.toString(seat)) || positions.putIfAbsent(seat,positions.size()+1)!=null)return null;
        }
        var seen=new HashSet<String>();
        var projected=new ArrayList<Seat>();
        for(var it=seats.fields();it.hasNext();){
            var row=it.next();
            if(!row.getKey().matches("[0-3]"))return null;
            int index=Integer.parseInt(row.getKey());
            var data=row.getValue();
            String player=data.path("playerId").asText();
            if(!known.containsKey(player)||!seen.add(player))return null;
            int count=smallInt(data.path("cardCount"),0,14);
            if(count<0)return null;
            // A masked seat remains masked. Never read that opponent's perspective.
            var hand=tiles(data.path("cards"),count,count);
            var shown=melds.path(row.getKey());
            if(!shown.isMissingNode()&&(!shown.isArray()||shown.size()>4))return null;
            var sets=new ArrayList<Meld>();
            for(var set:shown){
                String operation=set.path("operation").asText();
                boolean gang="GANG".equals(operation);
                if(!gang&&!"PENG".equals(operation)&&!"CHI".equals(operation))return null;
                int source=smallInt(set.path("sourceSeat"),0,3);
                var values=tiles(set.path("tiles"),gang?4:3,gang?4:3);
                // Hidden concealed kongs remain hidden as well.
                if(values!=null)sets.add(new Meld(values,gang&&source==index));
            }
            projected.add(new Seat(player,hand,List.copyOf(sets),positions.get(index)));
        }
        return new Cards(frame.path("stateVersion").longValue(),total,scale,List.copyOf(projected));
    }

    private static boolean scoredTerminal(JsonNode frame,long room,int round,ChengduMahjongIdentity identity){
        return frame!=null && RecordReplayQueryService.isChengduReplayFrame(frame,room,round,identity)
                && flag(frame,"started") && flag(frame,"finished") && flag(frame,"roundScored")
                && "SETTLED".equals(frame.path("phase").asText()) && !frame.path("dissolved").asBoolean(false);
    }

    private static boolean flag(JsonNode v,String name){return v.path(name).isBoolean()&&v.path(name).booleanValue();}
    private static int smallInt(JsonNode v,int min,int max){
        return v.isIntegralNumber()&&v.canConvertToInt()&&v.intValue()>=min&&v.intValue()<=max?v.intValue():-1;
    }
    private static List<Integer> tiles(JsonNode value,int min,int max){
        if(!value.isArray()||value.size()<min||value.size()>max)return null;
        var result=new ArrayList<Integer>();
        for(var tile:value){
            int n=smallInt(tile,11,39);
            if(n<0||n%10==0)return null;
            result.add(n);
        }
        return List.copyOf(result);
    }
}
