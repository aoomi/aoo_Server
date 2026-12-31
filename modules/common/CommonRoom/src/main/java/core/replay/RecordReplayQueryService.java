package core.replay;

import com.aoo.bcg.gamespi.MahjongIdentity;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import javax.sql.DataSource;

/** Production JDBC read boundary for participant-scoped history and replay chunks. */
public final class RecordReplayQueryService {
    private static final int HISTORY_ROSTER_LIMIT = 16;
    static final String TERMINAL_REPLAY_PREDICATE = "("
            + "JSON_EXTRACT(CAST(payload AS CHAR CHARACTER SET utf8mb4),'$.finished')=true "
            + "OR JSON_UNQUOTE(JSON_EXTRACT(CAST(payload AS CHAR CHARACTER SET utf8mb4),'$.phase')) IN ('FINISHED','ROUND_SETTLEMENT','SETTLED','DIRECT_WIN') "
            + "OR JSON_UNQUOTE(JSON_EXTRACT(CAST(payload AS CHAR CHARACTER SET utf8mb4),'$.tableSnapshot.phase')) IN ('FINISHED','ROUND_SETTLEMENT','SETTLED','DIRECT_WIN'))";
    public static final String API_VERSION = "1";
    // Only completed rooms with the authenticated player's ROUND score.
    // The normalized ledger is authoritative; JSON payloads are not summed.
    static final String MATCH_SCOPE_SQL = """
        WITH permitted AS (
            SELECT room_id,set_id FROM replay_participant WHERE player_id=?
            UNION ALL
            SELECT room_id,set_id FROM replay_participant_archive WHERE player_id=?
        ), room_grants AS (
            SELECT room_id,MAX(set_id) AS last_set_id FROM permitted GROUP BY room_id
        ), terminal_rooms AS (
            SELECT h.room_id,g.last_set_id,h.play_version,h.rules_json,h.state
            FROM room_grants g JOIN aoo_hall_room h ON h.room_id=g.room_id
            WHERE ((?=0 AND COALESCE(h.club_id,0)=?) OR h.room_id=?)
              AND h.state IN ('FINISHED','DISSOLVED')
        ), completed AS (
            SELECT t.room_id,MAX(s.created_at) AS played_at,MAX(s.round_no)-1 AS completed_set_id
            FROM terminal_rooms t JOIN aoo_settlement s ON s.room_id=t.room_id AND s.round_no>0
            JOIN aoo_settlement_score x ON x.settlement_id=s.settlement_id AND x.score_reason='ROUND'
            GROUP BY t.room_id
            HAVING MAX(CASE WHEN x.player_id=? THEN 1 ELSE 0 END)=1
              AND (?=0 OR MAX(s.created_at)>=?) AND (?=0 OR MAX(s.created_at)<?)
        ), scores AS (
            SELECT c.room_id,x.player_id,SUM(x.score_delta) AS raw_score
            FROM completed c JOIN aoo_settlement s ON s.room_id=c.room_id AND s.round_no>0
            JOIN aoo_settlement_score x ON x.settlement_id=s.settlement_id AND x.score_reason='ROUND'
            GROUP BY c.room_id,x.player_id
        )
        SELECT t.room_id,CASE WHEN t.last_set_id<c.completed_set_id THEN t.last_set_id ELSE c.completed_set_id END,t.play_version,t.rules_json,c.played_at,x.player_id,x.raw_score,c.completed_set_id,t.state
        FROM completed c JOIN terminal_rooms t ON t.room_id=c.room_id
        JOIN scores x ON x.room_id=c.room_id
        ORDER BY CASE WHEN ?=1 THEN c.played_at END DESC,t.room_id DESC,x.player_id
        """;
    private final DataSource source;
    private final ObjectMapper json;

    public RecordReplayQueryService(DataSource source, ObjectMapper json) {
        this.source = Objects.requireNonNull(source, "source");
        this.json = Objects.requireNonNull(json, "json");
    }

    public HistoryPage history(long playerId, long beforeRoomId, int limit) {
        return history(playerId, beforeRoomId, limit, 0, 0);
    }

    public HistoryPage history(long playerId, long beforeRoomId, int limit, long startAt, long endAt) {
        return history(playerId,beforeRoomId,limit,startAt,endAt,0);
    }

    public HistoryPage history(long playerId, long beforeRoomId, int limit, long startAt, long endAt, long clubId) {
        requirePlayer(playerId); requireLimit(limit, 100);
        if(clubId<0)throw new IllegalArgumentException("invalid history clubId");
        if (startAt < 0 || endAt < 0 || ((startAt == 0) != (endAt == 0)) || (startAt > 0 && endAt <= startAt))
            throw new IllegalArgumentException("invalid history date range");
        return matchHistory(playerId,beforeRoomId,limit,startAt,endAt,clubId,null);
    }

    public HistoryPage recentHistory(long playerId,long startAt,long endAt,long clubId,int recent) {
        requirePlayer(playerId);
        if(clubId<0 || !Set.of(3,5,8,10,15,20).contains(recent))
            throw new IllegalArgumentException("invalid recent history filter");
        var zone=java.time.ZoneId.of("Asia/Shanghai");
        var today=java.time.LocalDate.now(zone);
        if(startAt!=today.atStartOfDay(zone).toInstant().toEpochMilli()
                || endAt!=today.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli())
            throw new IllegalArgumentException("recent history applies only to today");
        return matchHistory(playerId,0,recent,startAt,endAt,clubId,recent);
    }

    private record Match(long roomId,int lastSetId,Instant playedAt,String version,boolean hundredths,
                         Map<Long,java.math.BigDecimal> rawScores) {}

    private HistoryPage matchHistory(long playerId,long cursor,int limit,long startAt,long endAt,long clubId,Integer recent) {
        List<HistoryItem> heads=new ArrayList<>();
        long matches=0,winners=0, eligiblePageRows=0;
        boolean pastCursor=cursor==0;
        var net=java.math.BigDecimal.ZERO;
        try(var c=source.getConnection();var q=c.prepareStatement(MATCH_SCOPE_SQL)) {
            bindMatch(q,playerId,clubId,0,startAt,endAt,true);
            try(var r=q.executeQuery()){
                boolean has=r.next();
                while(has && (recent==null || matches<recent)){
                    long roomId=r.getLong(1);
                    JsonNode rules=readJson(r.getString(4));
                    Match match=new Match(roomId,r.getInt(2),r.getTimestamp(5).toInstant(),r.getString(3),
                            rules!=null&&"100".equals(rules.path("scoreScale").asText()),new LinkedHashMap<>());
                    do {
                        match.rawScores.put(r.getLong(6),r.getBigDecimal(7));
                        has=r.next();
                    } while(has && r.getLong(1)==roomId);
                    var own=match.rawScores.get(playerId);
                    if(own==null)throw new IllegalStateException("missing authenticated match score");
                    matches++;
                    if(TerminalMatchScore.isWinner(own,match.rawScores.values()))winners++;
                    net=net.add(match.hundredths?own.movePointLeft(2):own);
                    // Room IDs are unique anchors, not ordered by match completion.
                    // Advance only after seeing this page's anchor in the same scoped stream.
                    if(pastCursor){
                        eligiblePageRows++;
                        if(heads.size()<limit)heads.add(matchSummaryHead(match));
                    }else if(roomId==cursor){
                        pastCursor=true;
                    }
                }
            }
            var items=withHistoryPlayers(c,heads);
            return new HistoryPage(List.copyOf(items),items.isEmpty()?cursor:items.getLast().roomId(),
                    recent==null && eligiblePageRows>limit,matches,winners,
                    new HistoryMatchSummary(matches,net.stripTrailingZeros().toPlainString()),recent);
        } catch(Exception e){throw failure("list scoped complete matches",e);}
    }

    private static void bindMatch(java.sql.PreparedStatement q,long viewer,long club,long room,
                                  long start,long end,boolean orderByPlayedAt)throws SQLException{
        q.setLong(1,viewer);q.setLong(2,viewer);q.setLong(3,room);q.setLong(4,club);
        q.setLong(5,room);q.setLong(6,viewer);
        q.setLong(7,start);q.setTimestamp(8,new Timestamp(start));
        q.setLong(9,end);q.setTimestamp(10,new Timestamp(end));q.setInt(11,orderByPlayedAt?1:0);
    }

    private MatchFinal matchFinal(Connection c,long viewer,long room,RuleContext rules,List<RoundResult> rounds)
            throws Exception {
        // A replay-code grant does not grant the room-wide final result. Count exact participant sets only.
        if (rounds.isEmpty()) return null;
        try(var q=c.prepareStatement(MATCH_SCOPE_SQL)){
            bindMatch(q,viewer,0,room,0,0,false);
            try(var r=q.executeQuery()){
                if(!r.next())return null;
                int lastSet=r.getInt(8);
                boolean dissolved="DISSOLVED".equals(r.getString(9));
                if(rounds.size()!=lastSet+1 || rounds.getLast().roundNo()!=rounds.size())return null;
                for(int i=0;i<rounds.size();i++){
                    if(rounds.get(i).roundNo()!=i+1 || !participantSet(c,viewer,room,i))return null;
                }
                boolean hundredths=rules.snapshot()!=null&&"100".equals(rules.snapshot().path("scoreScale").asText());
                var points=new LinkedHashMap<Long,java.math.BigDecimal>();
                do{
                    var value=r.getBigDecimal(7);
                    points.put(r.getLong(6),hundredths?value.movePointLeft(2):value);
                }while(r.next());
                if(!points.containsKey(viewer)||points.size()<2)return null;
                var ledger=new TerminalMatchScore(rounds.size(),Map.copyOf(points));
                var match=ledger;
                var proof=dissolved && participantSet(c,viewer,room,rounds.size())
                        ?DissolvedMahjongReplayHands.prove(c,json,viewer,room,rounds.size()):null;
                var terminal=DissolvedMahjongReplayHands.terminalScore(c,json,proof,viewer,hundredths?100:1);
                // A contradictory terminal must not be reported as reconciled.
                if(terminal!=null){
                    if(!terminal.points().keySet().equals(ledger.points().keySet()) ||
                            terminal.points().entrySet().stream().anyMatch(e->e.getValue().compareTo(ledger.points().get(e.getKey()))!=0))
                        return null;
                    match=terminal;
                }
                return new MatchFinal(match.completedRounds(),match.points().get(viewer).stripTrailingZeros().toPlainString(),
                        match.winners().contains(viewer),terminal==null?"COMPLETED_ROUND_LEDGER":"DISSOLVE_TERMINAL");
            }
        }
    }

    private boolean participantSet(Connection c,long viewer,long room,int set)throws SQLException{
        try(var q=c.prepareStatement("""
                SELECT 1 FROM (
                    SELECT room_id,set_id,player_id FROM replay_participant
                    UNION ALL SELECT room_id,set_id,player_id FROM replay_participant_archive
                ) p WHERE room_id=? AND set_id=? AND player_id=? LIMIT 1
                """)){
            q.setLong(1,room);q.setInt(2,set);q.setLong(3,viewer);
            try(var r=q.executeQuery()){return r.next();}
        }
    }

    private HistoryItem matchSummaryHead(Match match) {
        var settlement=json.createObjectNode();
        settlement.put("playVersion",match.version);
        var entries=settlement.putArray("entries");
        match.rawScores.forEach((id,score)->{
            var entry=entries.addObject();
            entry.put("playerId",Long.toString(id));
            entry.put("scoreDelta",match.hundredths?score.movePointLeft(2):score);
        });
        return new HistoryItem(match.roomId,match.lastSetId,match.playedAt,match.version,settlement);
    }

    /** Only co-participants already selected by the caller-scoped history query. */
    private List<HistoryItem> withHistoryPlayers(Connection c,List<HistoryItem> rows)throws SQLException{
        return withHistoryPlayers(c,rows,true);
    }
    private List<HistoryItem> withHistoryPlayers(Connection c,List<HistoryItem> rows,boolean portraits)throws SQLException{
        List<List<Long>> participantLists=new ArrayList<>(rows.size());
        var playerIds=new LinkedHashSet<Long>();
        for (HistoryItem item:rows){
            var participants=new LinkedHashSet<Long>();
            JsonNode entries=item.settlement()==null?null:item.settlement().path("entries");
            if(entries!=null&&entries.isArray())for(JsonNode entry:entries){
                Long pid=historyPublicId(entry.path("playerId").asText());
                if(pid!=null)participants.add(pid);
                if(participants.size()>=HISTORY_ROSTER_LIMIT)break;
            }
            participantLists.add(List.copyOf(participants));
            playerIds.addAll(participants);
        }
        if(playerIds.isEmpty())return rows;
        Map<Long,HistoryPlayer> publicProfiles=new HashMap<>();
        String in=String.join(",",java.util.Collections.nCopies(playerIds.size(),"?"));
        try(var q=c.prepareStatement("SELECT player_id,nickname,"+(portraits?"avatar_asset_id":"NULL")+" FROM player_profile WHERE player_id IN ("+in+")")){
            int index=1;
            for(Long pid:playerIds)q.setLong(index++,pid);
            try(var r=q.executeQuery()){
                while(r.next()){
                    long pid=r.getLong(1);
                    String nickname=r.getString(2);
                    Long avatarAssetId=historyPublicId(r.getString(3));
                    if((nickname!=null&&!nickname.isBlank())||avatarAssetId!=null)
                        publicProfiles.put(pid,new HistoryPlayer(Long.toString(pid),nickname,avatarAssetId));
                }
            }
        }catch(SQLException failure){
            // Optional identity metadata is absent on older test deployments.
            // Keep their already-authorized history rather than losing the list.
            String state=failure.getSQLState();
            if("42S02".equals(state)||"42S22".equals(state)||"42102".equals(state)||"42122".equals(state))return rows;
            throw failure;
        }
        List<HistoryItem> decorated=new ArrayList<>(rows.size());
        for(int index=0;index<rows.size();index++){
            HistoryItem item=rows.get(index);
            List<HistoryPlayer> profiles=participantLists.get(index).stream().map(publicProfiles::get)
                    .filter(Objects::nonNull).toList();
            decorated.add(new HistoryItem(item.roomId(),item.lastSetId(),item.playedAt(),item.playVersion(),item.settlement(),profiles));
        }
        return decorated;
    }

    private static Long historyPublicId(String value){
        if(value==null||!value.matches("[1-9][0-9]{0,18}"))return null;
        try{return Long.parseLong(value);}catch(NumberFormatException invalid){return null;}
    }



    /**
     * Exact authorization boundary for a personal-history portrait. The viewer
     * must be a durable participant; a shared replay token is not a roster grant.
     * Only the bounded participant set actually rendered in that room's history
     * may resolve a current avatar. This grants no persistent Media ACL.
     */
    public HistoryPlayer historyPortrait(long viewer,long room,long participant) {
        requirePlayer(viewer);requirePlayer(participant);
        if(room<=0)throw new IllegalArgumentException("invalid history roomId");
        String sql="""
                SELECT s.settlement_version,s.result_payload
                  FROM aoo_hall_room h JOIN aoo_settlement s ON s.room_id=h.room_id
                 WHERE h.room_id=?
                   AND (EXISTS (SELECT 1 FROM replay_participant p WHERE p.room_id=h.room_id AND p.player_id=?)
                        OR EXISTS (SELECT 1 FROM replay_participant_archive p WHERE p.room_id=h.room_id AND p.player_id=?))
                   AND s.round_no=(SELECT MAX(last.round_no) FROM aoo_settlement last WHERE last.room_id=h.room_id)
                """;
        try(var c=source.getConnection();var q=c.prepareStatement(sql)){
            q.setLong(1,room);q.setLong(2,viewer);q.setLong(3,viewer);
            var rows=new ArrayList<HistoryItem>();
            try(var r=q.executeQuery()){
                while(r.next())rows.add(new HistoryItem(room,0,Instant.EPOCH,r.getString(1),readJson(r.getString(2))));
            }
            for(var item:withHistoryPlayers(c,rows))
                for(var profile:item.players())
                    if(profile.playerId().equals(Long.toString(participant))&&profile.avatarAssetId()!=null)
                        return profile;
            throw new SecurityException("record portrait unavailable");
        }catch(SecurityException denied){throw denied;}
        catch(Exception e){throw failure("authorize personal-record portrait",e);}
    }

    // Reuse the scoped history roster; do not turn a replay-code grant into
    // a profile grant or send portrait metadata with settlement details.
    private void decorateParticipants(Connection c,long viewer,long room,List<RoundResult> rounds,
                                      Set<Integer> originalRounds)throws SQLException{
        var scoped=new ArrayList<HistoryItem>();
        for(var page:rounds){
            JsonNode data=page.settlement();
            if(!originalRounds.contains(page.roundNo()) || data==null)continue;
            var entries=data.path("entries");
            if(!entries.isArray()||entries.size()>HISTORY_ROSTER_LIMIT)continue;
            var ids=new LinkedHashSet<Long>();
            for(var entry:entries){
                Long id=historyPublicId(entry.path("playerId").asText());
                if(id==null||!ids.add(id)){ids.clear();break;}
            }
            if(!ids.contains(viewer))continue;
            scoped.add(new HistoryItem(room,page.roundNo()-1,page.settledAt(),page.playVersion(),data));
        }
        for(var row:withHistoryPlayers(c,scoped,false)){
            for(var entry:row.settlement().path("entries")){
                if(!(entry instanceof ObjectNode node))continue;
                String id=entry.path("playerId").asText();
                for(var player:row.players()){
                    if(!player.playerId().equals(id)||player.nickname()==null)continue;
                    String name=player.nickname().strip();
                    if(validName(name,id)&&!validName(entry.path("nickname").asText("").strip(),id))
                        node.put("nickname",name);
                }
            }
        }
    }

    private static boolean validName(String name,String id){
        return !name.isBlank() && !"玩家".equals(name) && !name.matches("(?i)(?:游客|Player)\\s*"+id)
                && !name.matches("(?i)(?:玩家\\s*|ID[:： ]*)?\\d+");
    }

    public HistoryDetail detail(long playerId,long roomId) {
        requirePlayer(playerId);if(roomId<=0)throw new IllegalArgumentException("invalid roomId");
        try(var c=source.getConnection()){
            authorize(c,playerId,roomId,null);
            var originals=new LinkedHashSet<Integer>();
            Map<Integer,CompletedMahjongDetail.Terminal> frames=null;
            MahjongIdentity matchIdentity=null;
            boolean closedMahjong=false;
            String sql="SELECT s.round_no,s.settlement_version,s.result_payload,s.created_at,c.short_code,h.state FROM aoo_settlement s JOIN aoo_hall_room h ON h.room_id=s.room_id LEFT JOIN replay_short_code c ON c.room_id=s.room_id AND c.set_id=s.round_no-1 AND c.status='ACTIVE' AND (c.expires_at IS NULL OR c.expires_at>CURRENT_TIMESTAMP(3)) WHERE s.room_id=? AND s.round_no>0 ORDER BY s.round_no";
            try(var q=c.prepareStatement(sql)){q.setLong(1,roomId);List<RoundResult> rounds=new ArrayList<>();try(var r=q.executeQuery()){
                while(r.next()){
                    int roundNo=r.getInt(1);
                    try { authorize(c,playerId,roomId,roundNo-1); }
                    catch(SecurityException denied) { continue; }
                    var identity=replayIdentity(r.getString(2));
                    boolean original=participantSet(c,playerId,roomId,roundNo-1);
                    if(identity!=null && !original)continue; // Share codes still authorize explicit playback, not formal history.
                    JsonNode raw=readJson(r.getString(3));
                    // Chengdu's score payload need not contain cards. A consented short
                    // code grants playback, not a room-wide private settlement projection.
                    JsonNode settlement=identity!=null || !original ? raw : enrichSettlement(c,roomId,roundNo,playerId,raw);
                    if(settlement==null)continue;
                    boolean completedRoom = Set.of("FINISHED","DISSOLVED").contains(r.getString(6));
                    String code=r.getString(5);
                    CompletedMahjongDetail.Cards cards=null;
                    if(identity!=null){
                        if(frames==null){
                            matchIdentity=identity;
                            frames=CompletedMahjongDetail.readMatch(c,json,playerId,roomId,identity);
                            closedMahjong=completedRoom;
                        }
                        var terminal=identity.equals(matchIdentity)?frames.get(roundNo):null;
                        if(!completedRoom && terminal==null && hasPrivateReplay(c,roomId,roundNo,playerId))continue;
                        code=null;
                        if(settlement instanceof ObjectNode data){
                            data.remove("replaySetId");
                            if(completedRoom && terminal!=null && CompletedMahjongDetail.scoreMatches(data,terminal.frame())){
                                cards=CompletedMahjongDetail.project(terminal.frame(),playerId,roomId,roundNo,identity,data);
                                if(cards!=null){
                                    data.put("replaySetId",terminal.setId());
                                    code=terminal.code();
                                }
                            }
                        }
                    }
                    if(original)originals.add(roundNo);
                    rounds.add(new RoundResult(roundNo,r.getString(2),settlement,r.getTimestamp(4).toInstant(),code,cards,
                            completedRoom && identity!=null ? "completed-mahjong-v1" : null));
                }
                RuleContext ruleContext=ruleContext(c,roomId);
                if(closedMahjong){
                    var verified=CompletedMahjongDetail.completeMatch(c,json,playerId,roomId,matchIdentity,frames,rounds,ruleContext.snapshot());
                    if(verified!=rounds){
                        rounds=verified;
                        for(var page:rounds)originals.add(page.roundNo()); // Every terminal has this viewer's original seat.
                    }
                }
                decorateParticipants(c,playerId,roomId,rounds,originals);
                System.out.println("[RecordSettlementDetail] roomId="+roomId+" playerId="+playerId
                        +" gameCode="+ruleContext.gameCode()+" playFamily="+ruleContext.playFamily()
                        +" smallSettleTemplate="+ruleContext.smallSettleTemplate()+" roundCount="+rounds.size());
                return new HistoryDetail(roomId,ruleContext.gameId(),ruleContext.gameCode(),ruleContext.playFamily(),
                        ruleContext.smallSettleTemplate(),List.copyOf(rounds),ruleContext.snapshot(),ruleContext.fields(),matchFinal(c,playerId,roomId,ruleContext,rounds));}}
        }catch(Exception e){if(e instanceof SecurityException security)throw security;throw failure("read history detail",e);}
    }

    public ReplayChunk replay(long playerId,long roomId,int setId,long afterSequence,int limit){
        requirePlayer(playerId);if(roomId<=0||setId<0||afterSequence<0)throw new IllegalArgumentException("invalid replay cursor");requireLimit(limit,500);
        try(var c=source.getConnection()){
            authorize(c,playerId,roomId,setId);
            long perspectivePlayerId=replayPerspective(c,playerId,roomId,setId);
            // The cursor names an authority sequence, not an individual row.
            // Keep its public event and authorized perspective on the same page.
            // A shared code authorizes public rows only. Never select a different
            // seat to fill a missing frame. Apply visibility before ranking pages.
            String publicRows = "SELECT event_sequence,message_id,schema_version,play_version,payload,content_hash,created_at,0 AS private_view FROM %s WHERE room_id=? AND set_id=? AND visibility='PUBLIC' AND owner_player_id=0";
            String ownRows = "SELECT event_sequence,message_id,schema_version,play_version,payload,content_hash,created_at,1 AS private_view FROM %s WHERE room_id=? AND set_id=? AND visibility='PLAYER_PRIVATE' AND owner_player_id=?";
            boolean own = perspectivePlayerId == playerId;
            String eventsSql = publicRows.formatted("perspective_replay_event")
                    + " UNION ALL " + publicRows.formatted("perspective_replay_event_archive");
            if (own) eventsSql += " UNION ALL " + ownRows.formatted("perspective_replay_event")
                    + " UNION ALL " + ownRows.formatted("perspective_replay_event_archive");
            String sql="SELECT event_sequence,message_id,schema_version,play_version,payload,content_hash,page_group,created_at,private_view FROM ("
                    +"SELECT selected.*,DENSE_RANK() OVER(ORDER BY event_sequence) page_group FROM ("
                    + eventsSql + ") selected WHERE event_sequence>?) page WHERE page_group<=? ORDER BY event_sequence,private_view";
            try(var q=c.prepareStatement(sql)){
                int i=1;
                for(int table=0;table<2;table++){q.setLong(i++,roomId);q.setInt(i++,setId);}
                if(own) for(int table=0;table<2;table++){
                    q.setLong(i++,roomId);q.setInt(i++,setId);q.setLong(i++,playerId);
                }
                q.setLong(i++,afterSequence);q.setInt(i,limit+1);
                List<ReplayEvent> events=new ArrayList<>();boolean more=false;long lastPrivate=-1;
                try(var r=q.executeQuery()){while(r.next()){
                    if(r.getLong(7)>limit){more=true;break;}
                    if(r.getInt("private_view")==1 && lastPrivate==r.getLong(1)) throw new SecurityException("ambiguous replay owner frame");
                    if(r.getInt("private_view")==1) lastPrivate=r.getLong(1);
                    var recordedAt=r.getTimestamp(8);
                    events.add(new ReplayEvent(r.getLong(1),r.getString(2),r.getInt(3),r.getString(4),r.getBytes(5),r.getString(6),
                            recordedAt==null?0:recordedAt.getTime()));
                }}
                long next=events.isEmpty()?afterSequence:events.getLast().sequence();
                System.out.println("[ReplayRead] roomId="+roomId+" playerId="+playerId+" perspectivePlayerId="+perspectivePlayerId+" setId="+setId+" eventCount="+events.size()+" afterSequence="+afterSequence);
                Map<Long,Map<Integer,List<Integer>>> completedHands = perspectivePlayerId == playerId && !events.isEmpty()
                        ? completedMahjongHands(c,roomId,setId,afterSequence,next,events) : Map.of();
                if (completedHands.isEmpty() && perspectivePlayerId == playerId && !events.isEmpty()
                        && events.stream().allMatch(e -> replayIdentity(e.playVersion()) != null)) {
                    var dissolved = DissolvedMahjongReplayHands.prove(c,json,playerId,roomId,setId);
                    completedHands = DissolvedMahjongReplayHands.page(c,json,dissolved,playerId,afterSequence,next,events);
                }
                return new ReplayChunk(roomId,setId,List.copyOf(events),next,more,chunkHash(events),perspectivePlayerId,completedHands);}
        }catch(Exception e){if(e instanceof SecurityException security)throw security;throw failure("read replay chunk",e);}
    }

    /**
     * A participant may review completed Chengdu rounds with all recorded faces.
     * A shared replay-code viewer sees public events only.
     * Extra fields are derived from archived seat-owner views, not from live
     * game state; the original replay payload and its content hash stay intact.
     */
    private Map<Long,Map<Integer,List<Integer>>> completedMahjongHands(Connection c,long roomId,int setId,
            long after,long through,List<ReplayEvent> events)throws Exception {
        if (setId == Integer.MAX_VALUE) return Map.of();
        var identities = events.stream().map(e -> replayIdentity(e.playVersion()))
                .filter(Objects::nonNull).distinct().toList();
        if (identities.size() != 1) return Map.of();
        var identity = identities.getFirst();
        String playVersion = identity.playVersion();
        int roundNo=setId+1;
        try(var q=c.prepareStatement("SELECT 1 FROM aoo_settlement WHERE room_id=? AND round_no=? AND settlement_version=? LIMIT 1")){
            q.setLong(1,roomId);q.setInt(2,roundNo);q.setString(3,playVersion);
            try(var r=q.executeQuery()){if(!r.next())return Map.of();}
        }
        final String base = " FROM %s WHERE room_id=? AND set_id=? AND play_version=? AND visibility='PLAYER_PRIVATE'";
        String endCheck="SELECT payload FROM ("+"SELECT payload"+base.formatted("perspective_replay_event")
                +" UNION ALL SELECT payload"+base.formatted("perspective_replay_event_archive")+") e"
                +" WHERE JSON_UNQUOTE(JSON_EXTRACT(CONVERT(payload USING utf8mb4),'$.gameCode'))=?"
                +" AND JSON_UNQUOTE(JSON_EXTRACT(CONVERT(payload USING utf8mb4),'$.gameId'))=?"
                +" AND JSON_UNQUOTE(JSON_EXTRACT(CONVERT(payload USING utf8mb4),'$.roundScored'))='true'"
                +" AND JSON_UNQUOTE(JSON_EXTRACT(CONVERT(payload USING utf8mb4),'$.phase'))='SETTLED' LIMIT 64";
        try(var q=c.prepareStatement(endCheck)){
            for(int i=1;i<=4;i+=3){q.setLong(i,roomId);q.setInt(i+1,setId);q.setString(i+2,playVersion);}
            q.setString(7,identity.gameCode());q.setString(8,Integer.toString(identity.gameId()));
            boolean completed = false;
            try(var r=q.executeQuery()){
                while(r.next()){
                    var frame = json.readTree(r.getBytes(1));
                    if(isMahjongReplayFrame(frame,roomId,roundNo,identity)
                            && frame.path("started").isBoolean() && frame.path("started").booleanValue()
                            && frame.path("finished").isBoolean() && frame.path("finished").booleanValue()
                            && frame.path("roundScored").isBoolean() && frame.path("roundScored").booleanValue()
                            && !frame.path("dissolved").asBoolean(false)){
                        completed = true;break;
                    }
                }
            }
            if(!completed) return Map.of();
        }
        Map<Long,Integer> roster=new HashMap<>();
        String rosterSql="SELECT player_id,seat_id FROM replay_participant WHERE room_id=? AND set_id=?"
                +" UNION SELECT player_id,seat_id FROM replay_participant_archive WHERE room_id=? AND set_id=?";
        try(var q=c.prepareStatement(rosterSql)){
            q.setLong(1,roomId);q.setInt(2,setId);q.setLong(3,roomId);q.setInt(4,setId);
            try(var r=q.executeQuery()){
                while(r.next()){
                    long owner=r.getLong(1);int seat=r.getInt(2);
                    if(owner<=0||seat<0||seat>3||roster.putIfAbsent(owner,seat)!=null)return Map.of();
                }
            }
        }
        if(roster.size()<2||roster.size()>4||new java.util.HashSet<>(roster.values()).size()!=roster.size())return Map.of();
        Map<Long,Long> versions=new HashMap<>();
        for(var event:events) if(playVersion.equals(event.playVersion())&&event.payload().length>0){
            var frame=json.readTree(event.payload());
            if(isMahjongReplayFrame(frame,roomId,roundNo,identity))versions.put(event.sequence(),frame.path("stateVersion").asLong());
        }
        if(versions.isEmpty())return Map.of();
        String projection="SELECT event_sequence,owner_player_id,payload";
        String bounded=base+" AND event_sequence>? AND event_sequence<=?";
        Map<Long,Map<Integer,List<Integer>>> hands=new HashMap<>();
        try(var q=c.prepareStatement(projection+bounded.formatted("perspective_replay_event")
                +" UNION ALL "+projection+bounded.formatted("perspective_replay_event_archive"))){
            for(int i=1;i<=6;i+=5){
                q.setLong(i,roomId);q.setInt(i+1,setId);q.setString(i+2,playVersion);
                q.setLong(i+3,after);q.setLong(i+4,through);
            }
            try(var r=q.executeQuery()){
                while(r.next()){
                    long seq=r.getLong(1),owner=r.getLong(2);
                    Integer seat=roster.get(owner);Long version=versions.get(seq);
                    if(seat==null||version==null)continue;
                    var frame=json.readTree(r.getBytes(3));
                    if(!isMahjongReplayFrame(frame,roomId,roundNo,identity)||frame.path("stateVersion").asLong()!=version)continue;
                    var data=frame.path("seats").path(Integer.toString(seat));
                    if(data.path("playerId").asLong(-1)!=owner)continue;
                    var cards=data.path("cards");
                    if(!cards.isArray()||cards.size()>14||data.path("cardCount").asInt(-1)!=cards.size())continue;
                    List<Integer> exact=new ArrayList<>();
                    for(var tile:cards){
                        int value=tile.asInt(-1);
                        if(!tile.isIntegralNumber()||value<11||value>39||value%10==0)break;
                        exact.add(value);
                    }
                    if(exact.size()==cards.size())hands.computeIfAbsent(seq,k->new HashMap<>()).putIfAbsent(seat,List.copyOf(exact));
                }
            }
        }
        hands.replaceAll((key,value)->Map.copyOf(value));
        return Map.copyOf(hands);
    }

    // Historical replay only. This identity must not participate in room or command admission.
    private static final MahjongIdentity ARCHIVED_CHENGDU =
            new MahjongIdentity(1001, "chengdu1001", "chengdu1001-v1.0.0");

    private static MahjongIdentity replayIdentity(String playVersion) {
        if (ARCHIVED_CHENGDU.playVersion().equals(playVersion)) return ARCHIVED_CHENGDU;
        return MahjongIdentity.numberedIdentities().stream().filter(id->id.playVersion().equals(playVersion)).findFirst().orElse(null);
    }

    static boolean isMahjongReplayFrame(JsonNode frame,long roomId,int roundNo,MahjongIdentity identity){
        if(frame==null) return false;
        var game=frame.path("gameId");var room=frame.path("roomId");var round=frame.path("roundNo");
        var state=frame.path("stateVersion");var payloadVersion=frame.path("playVersion");
        return game.isIntegralNumber()&&game.canConvertToInt()
                &&identity.matches(game.intValue(),frame.path("gameCode").asText(),identity.playVersion())
                &&(payloadVersion.isMissingNode()||identity.playVersion().equals(payloadVersion.asText()))
                &&room.isIntegralNumber()&&room.canConvertToLong()&&room.longValue()==roomId
                &&round.isIntegralNumber()&&round.canConvertToInt()&&round.intValue()==roundNo
                &&state.isIntegralNumber()&&state.canConvertToLong()&&state.longValue()>=0&&frame.path("seats").isObject();
    }

    private void authorize(Connection c,long playerId,long roomId,Integer setId)throws Exception{
        String sql="SELECT 1 FROM (SELECT room_id,set_id,player_id FROM replay_participant UNION ALL SELECT room_id,set_id,player_id FROM replay_participant_archive UNION ALL SELECT c.room_id,c.set_id,a.player_id FROM replay_short_code_access a JOIN replay_short_code c ON c.short_code=a.short_code WHERE c.status='ACTIVE' AND (c.expires_at IS NULL OR c.expires_at>CURRENT_TIMESTAMP(3))) p WHERE player_id=? AND room_id=?"+(setId==null?"":" AND set_id=?")+" LIMIT 1";
        try(var q=c.prepareStatement(sql)){q.setLong(1,playerId);q.setLong(2,roomId);if(setId!=null)q.setInt(3,setId);try(var r=q.executeQuery()){if(!r.next())throw new SecurityException("record access denied");}}
    }

    private long replayPerspective(Connection c,long playerId,long roomId,int setId)throws Exception{
        String participantSql="SELECT 1 FROM ("
                +"SELECT room_id,set_id,player_id FROM replay_participant UNION ALL "
                +"SELECT room_id,set_id,player_id FROM replay_participant_archive) p "
                +"WHERE room_id=? AND set_id=? AND player_id=? LIMIT 1";
        try(var q=c.prepareStatement(participantSql)){
            q.setLong(1,roomId);q.setInt(2,setId);q.setLong(3,playerId);
            try(var r=q.executeQuery()){if(r.next())return playerId;}
        }
        String sharedSql="SELECT 1 FROM replay_short_code c JOIN replay_short_code_access a ON a.short_code=c.short_code "
                +"WHERE a.player_id=? AND c.room_id=? AND c.set_id=? AND c.status='ACTIVE' "
                +"AND (c.expires_at IS NULL OR c.expires_at>CURRENT_TIMESTAMP(3)) "
                +"AND (EXISTS (SELECT 1 FROM replay_participant p WHERE p.room_id=c.room_id AND p.set_id=c.set_id) "
                +"OR EXISTS (SELECT 1 FROM replay_participant_archive p WHERE p.room_id=c.room_id AND p.set_id=c.set_id)) LIMIT 1";
        try(var q=c.prepareStatement(sharedSql)){
            q.setLong(1,playerId);q.setLong(2,roomId);q.setInt(3,setId);
            try(var r=q.executeQuery()){if(r.next())return 0L;}
        }
        throw new SecurityException("record access denied");
    }
    private RuleContext ruleContext(Connection c,long roomId)throws Exception{
        String sql="SELECT h.rules_json,i.ui_schema,g.game_code,g.family_code,h.game_id FROM aoo_hall_room h "
                +"JOIN aoo_game_catalog g ON g.game_id=h.game_id "
                +"LEFT JOIN aoo_compiled_room_create_index i ON i.game_id=h.game_id AND i.region_code=h.classification_region_code "
                +"AND i.play_version=h.play_version AND i.release_id=h.release_id AND i.index_generation=h.index_generation "
                +"WHERE h.room_id=? LIMIT 1";
        try(var q=c.prepareStatement(sql)){q.setLong(1,roomId);try(var r=q.executeQuery()){
            if(!r.next())throw new IllegalStateException("history room catalog context missing: "+roomId);
            JsonNode snapshot=readJson(r.getString(1));JsonNode ui=readJson(r.getString(2));
            return new RuleContext(r.getLong(5),snapshot,ui==null?null:ui.path("fields"),r.getString(3),r.getString(4),
                    ui==null?"":ui.path("smallSettleTemplate").asText(""));}}
    }
    private JsonNode enrichSettlement(Connection c,long roomId,int roundNo,long viewer,JsonNode raw)throws Exception{
        if(!(raw instanceof ObjectNode settlement))return raw;
        // Different authoritative families expose terminal state either as a root flag,
        // a root phase, or the table snapshot phase.  History must recognize all three;
        // otherwise a valid round is returned without its cards even though replay data exists.
        String sql="SELECT payload FROM (SELECT event_sequence,payload FROM perspective_replay_event WHERE room_id=? AND set_id=? AND owner_player_id=? AND visibility='PLAYER_PRIVATE' UNION ALL SELECT event_sequence,payload FROM perspective_replay_event_archive WHERE room_id=? AND set_id=? AND owner_player_id=? AND visibility='PLAYER_PRIVATE') e WHERE "
                +TERMINAL_REPLAY_PREDICATE+" ORDER BY event_sequence DESC LIMIT 1";
        JsonNode snapshot=null;
        try(var q=c.prepareStatement(sql)){int setId=Math.max(0,roundNo-1);q.setLong(1,roomId);q.setInt(2,setId);q.setLong(3,viewer);q.setLong(4,roomId);q.setInt(5,setId);q.setLong(6,viewer);try(var r=q.executeQuery()){if(r.next())snapshot=json.readTree(r.getBytes(1));}}
        if(snapshot==null||!snapshot.isObject())return hasPrivateReplay(c,roomId,roundNo,viewer)?null:settlement;
        JsonNode seats=snapshot.path("seats");
        JsonNode sourceEntries=settlement.path("entries");
        if(!sourceEntries.isArray()||!seats.isObject())return settlement;
        ArrayNode enriched=json.createArrayNode();
        for(JsonNode source:sourceEntries){
            ObjectNode entry=source.deepCopy();String playerId=source.path("playerId").asText();
            JsonNode seat=null;String seatId="";var fields=seats.fields();while(fields.hasNext()){var field=fields.next();JsonNode candidate=field.getValue();if(playerId.equals(candidate.path("playerId").asText())){seat=candidate;seatId=field.getKey();break;}}
            if(seat!=null){for(String key:List.of("name","headImageUrl","remainingCards","playedCards","cardCount","roundScore","initialPatterns")){JsonNode value=seat.get(key);if(value!=null)entry.set(key,value);}}
            ArrayNode hands=json.createArrayNode();JsonNode history=snapshot.path("playHistory");if(history.isArray())for(JsonNode hand:history)if(seatId.equals(hand.path("seat").asText()))hands.add(hand);
            entry.set("playedHands",hands);
            enriched.add(entry);
        }
        ObjectNode result=settlement.deepCopy();result.set("entries",enriched);JsonNode history=snapshot.get("playHistory");if(history!=null)result.set("playHistory",history);return result;
    }
    private boolean hasPrivateReplay(Connection c,long roomId,int roundNo,long viewer)throws Exception{
        String sql="SELECT 1 FROM (SELECT room_id,set_id FROM perspective_replay_event WHERE room_id=? AND set_id=? AND owner_player_id=? AND visibility='PLAYER_PRIVATE' UNION ALL SELECT room_id,set_id FROM perspective_replay_event_archive WHERE room_id=? AND set_id=? AND owner_player_id=? AND visibility='PLAYER_PRIVATE') e LIMIT 1";
        int setId=Math.max(0,roundNo-1);
        try(var q=c.prepareStatement(sql)){q.setLong(1,roomId);q.setInt(2,setId);q.setLong(3,viewer);q.setLong(4,roomId);q.setInt(5,setId);q.setLong(6,viewer);try(var r=q.executeQuery()){return r.next();}}
    }
    private JsonNode readJson(String value)throws Exception{return value==null?null:json.readTree(value);}
    private static String chunkHash(List<ReplayEvent> events)throws Exception{MessageDigest d=MessageDigest.getInstance("SHA-256");for(var e:events){d.update(Long.toString(e.sequence()).getBytes(StandardCharsets.UTF_8));d.update(e.contentHash().getBytes(StandardCharsets.US_ASCII));}return HexFormat.of().formatHex(d.digest());}
    private static void requirePlayer(long id){if(id<=0)throw new SecurityException("authenticated player required");}
    private static void requireLimit(int limit,int max){if(limit<1||limit>max)throw new IllegalArgumentException("invalid limit");}
    private static IllegalStateException failure(String action,Exception e){return new IllegalStateException("cannot "+action,e);}
    public record HistoryPlayer(String playerId,String nickname,Long avatarAssetId){}
    public record HistoryItem(long roomId,int lastSetId,Instant playedAt,String playVersion,JsonNode settlement,
                              List<HistoryPlayer> players){
        public HistoryItem(long roomId,int lastSetId,Instant playedAt,String playVersion,JsonNode settlement){
            this(roomId,lastSetId,playedAt,playVersion,settlement,List.of());
        }
    }
    public record HistoryMatchSummary(long participatedMatches,String netRecord){}
    public record HistoryPage(List<HistoryItem> items,long nextBeforeRoomId,boolean hasMore,long totalCount,
                              long bigWinnerCount,HistoryMatchSummary matchSummary,Integer recentMatches){
        public HistoryPage(List<HistoryItem> items,long nextBeforeRoomId,boolean hasMore,long totalCount,long bigWinnerCount,HistoryMatchSummary matchSummary){
            this(items,nextBeforeRoomId,hasMore,totalCount,bigWinnerCount,matchSummary,null);
        }
        public HistoryPage(List<HistoryItem> items,long nextBeforeRoomId,boolean hasMore,long totalCount,long bigWinnerCount){
            this(items,nextBeforeRoomId,hasMore,totalCount,bigWinnerCount,null);
        }
        public HistoryPage(List<HistoryItem> items,long nextBeforeRoomId,boolean hasMore){
            this(items,nextBeforeRoomId,hasMore,items==null?0:items.size(),0);
        }
        public HistoryPage(List<HistoryItem> items,long nextBeforeRoomId,boolean hasMore,long totalCount){
            this(items,nextBeforeRoomId,hasMore,totalCount,0);
        }
    }
    public record RoundResult(int roundNo,String playVersion,JsonNode settlement,Instant settledAt,String replayCode,
                              CompletedMahjongDetail.Cards mahjong,String mahjongDetailVersion) {
        public RoundResult(int roundNo,String playVersion,JsonNode settlement,Instant settledAt,String replayCode){
            this(roundNo,playVersion,settlement,settledAt,replayCode,null,null);
        }
    }
    public record MatchFinal(int completedRounds,String viewerScore,boolean viewerBigWinner,String scoreSource){}
    public record HistoryDetail(long roomId,long gameId,String gameCode,String playFamily,String smallSettleTemplate,
                                List<RoundResult> rounds,JsonNode ruleSnapshot,JsonNode ruleFields,MatchFinal matchFinal){
        public HistoryDetail(long roomId,String gameCode,String playFamily,String smallSettleTemplate,
                             List<RoundResult> rounds,JsonNode ruleSnapshot,JsonNode ruleFields){
            this(roomId,0L,gameCode,playFamily,smallSettleTemplate,rounds,ruleSnapshot,ruleFields,null);
        }
    }
    private record RuleContext(long gameId,JsonNode snapshot,JsonNode fields,String gameCode,String playFamily,String smallSettleTemplate){}
    public record ReplayEvent(long sequence,String messageId,int schemaVersion,String playVersion,byte[] payload,String contentHash,long recordedAtEpochMillis){public ReplayEvent{payload=payload.clone();}public byte[] payload(){return payload.clone();}}
    public record ReplayChunk(long roomId,int setId,List<ReplayEvent> events,long nextSequence,boolean hasMore,
                              String contentHash,long perspectivePlayerId,Map<Long,Map<Integer,List<Integer>>> completedRoundHands){}
}
