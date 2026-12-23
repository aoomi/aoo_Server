package core.replay;

import java.io.IOException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Read-only, participant-original supplementary projection for an interrupted Chengdu round. */
final class DissolvedMahjongReplayHands {
    private static final int MAX_ROUND_ROWS = 10_000;
    private static final String LIVE = "perspective_replay_event";
    private static final String ARCHIVE = "perspective_replay_event_archive";
    private static final String SELECT_EVENT =
            "SELECT set_id,event_sequence,visibility,owner_player_id,schema_version,play_version,release_id,"
            + "card_codec_version,event_interpreter_version,protocol_version,payload,content_hash";
    private static final Set<String> APPROVED_REASONS = Set.of("VOTE_APPROVED", "VOTE_TIMEOUT_APPROVED");

    record Proof(long roomId, int setId, int gameId, String gameCode, String version, long terminal,
                 long release, String codec, String interpreter, String protocol, String reason,
                 String store, Map<Integer,Long> seats) { }

    private DissolvedMahjongReplayHands() {}

    /** Caller already established exact room/set participant, never just a replay code grant. */
    static Proof prove(Connection connection, ObjectMapper json, long viewer, long roomId, int setId) {
        if (setId < 0 || setId == Integer.MAX_VALUE) return null;
        try {
            var anchor = anchor(connection, json, viewer, roomId, setId);
            if (anchor == null) return null;
            if (!unchangedRoster(connection, anchor)) return null;
            // A later authority event, including a different set or conflicting storage copy,
            // invalidates this terminal witness; compare all room banks, not just the requested page.
            var counts = new int[2];
            for (int bank = 0; bank < 2; bank++) {
                String table = bank == 0 ? LIVE : ARCHIVE;
                try (var q = connection.prepareStatement("SELECT set_id, MAX(event_sequence), COUNT(*) FROM "
                        + table + " WHERE room_id=? GROUP BY set_id")) {
                    q.setLong(1, roomId);
                    try (var r = q.executeQuery()) {
                        while (r.next()) {
                            if (r.getInt(1) > setId || r.getLong(2) > anchor.terminal()) return null;
                            if (r.getInt(1) == setId) {
                                if (r.getLong(2) != anchor.terminal() || r.getLong(3) > MAX_ROUND_ROWS) return null;
                                counts[bank] = r.getInt(3);
                            } else if (r.getLong(2) == anchor.terminal()) return null;
                        }
                    }
                }
            }
            if ((counts[0] == 0) == (counts[1] == 0)) return null; // None or mixed stores for the same set.
            String table = counts[0] > 0 ? LIVE : ARCHIVE;
            var proof = new Proof(roomId, setId, anchor.gameId(), anchor.gameCode(), anchor.version(),
                    anchor.terminal(), anchor.release(), anchor.codec(), anchor.interpreter(),
                    anchor.protocol(), anchor.reason(), table, anchor.seats());
            return validSequenceHistory(connection, json, proof) ? proof : null;
        } catch (SQLException | IOException problem) {
            System.getLogger(DissolvedMahjongReplayHands.class.getName()).log(
                    System.Logger.Level.WARNING, "Dissolved replay extra projection unavailable");
            return null;
        }
    }

    private static Proof anchor(Connection c, ObjectMapper json, long viewer, long roomId, int setId)
            throws SQLException, IOException {
        // Fence is how the legacy runtime also binds a removed route and the last durable snapshot.
        // A Hall close alone is insufficient (ordinary leave/cleanup is not an approved game dissolve).
        try (var q = c.prepareStatement("""
            SELECT h.game_id,h.play_version,s.release_id,s.card_codec_version,s.event_interpreter_version,
                   s.protocol_version,s.state_version,s.last_event_sequence,s.state_payload
            FROM aoo_hall_room h JOIN aoo_room_snapshot s ON s.room_id=h.room_id AND s.game_id=h.game_id
                   AND s.play_version=h.play_version AND s.release_id=h.release_id
            JOIN aoo_room_rule_lock l ON l.room_id=h.room_id AND l.game_id=h.game_id
                   AND l.play_version=h.play_version AND l.release_id=h.release_id
                   AND l.index_generation=h.index_generation AND l.region_code=h.classification_region_code
                   AND l.rule_hash=s.rule_content_hash AND l.component_hash=s.component_content_hash
                   AND l.card_codec_version=s.card_codec_version
                   AND l.event_interpreter_version=s.event_interpreter_version AND l.protocol_version=s.protocol_version
            JOIN aoo_room_authority_route a ON a.room_id=h.room_id AND a.game_id=h.game_id
                   AND a.play_version=h.play_version AND a.fencing_token=s.fencing_token
            WHERE h.room_id=? AND h.state='DISSOLVED' AND a.lifecycle_state='REMOVED' AND s.fencing_token>0
              AND NOT EXISTS (SELECT 1 FROM aoo_hall_room_member m WHERE m.room_id=h.room_id AND m.status IN ('JOINING','JOINED'))
              AND NOT EXISTS (SELECT 1 FROM aoo_settlement t WHERE t.room_id=h.room_id AND t.round_no>=?)
            """)) {
            int round = setId + 1;
            q.setLong(1, roomId); q.setInt(2, round);
            try (var r = q.executeQuery()) {
                if (!r.next()) return null;
                int id = r.getInt(1);
                String version = r.getString(2);
                String code = switch (id) {
                    case 1001 -> "chengdu1001";
                    case 1000 -> "mahjong1000";
                    default -> "";
                };
                if (code.isEmpty() || !(code + "-v1.0.0").equals(version)) return null;
                long release = r.getLong(3), seq = r.getLong(7);
                String codec = r.getString(4), interpreter = r.getString(5), protocol = r.getString(6);
                if (seq <= 0 || seq != r.getLong(8) || release <= 0 || blank(codec) || blank(interpreter) || blank(protocol)) return null;
                var state = json.readTree(r.getString(9));
                if (state == null) return null;
                var nativeState = state.path("mahjongAuthority");
                var reason = nativeState.path("referenceTerminalReason").asText("");
                if (!number(state,"roomId",roomId) || !number(state,"gameId",id)
                        || !text(state,"gameCode",code) || !number(state,"roundNo",round)
                        || !number(state,"stateVersion",seq)
                        || !text(state,"phase","PLAYING") || !text(state,"roomState","PLAYING")
                        || !flag(state,"roundScored",false) || !flag(state,"roomFinished",false)
                        || !number(nativeState,"roomId",roomId) || !text(nativeState,"playVersion",version)
                        || !number(nativeState,"roundNo",round) || !flag(nativeState,"referenceTerminal",true)
                        || !APPROVED_REASONS.contains(reason)
                        || !state.path("players").equals(nativeState.path("players"))) return null;
                var seats = snapshotSeats(state.path("players"));
                if (seats.size() < 2 || !seats.containsValue(viewer) || r.next()) return null;
                return new Proof(roomId,setId,id,code,version,seq,release,codec,interpreter,protocol,reason,"",seats);
            }
        }
    }

    private static boolean unchangedRoster(Connection c, Proof p) throws SQLException {
        String sql = "SELECT player_id,seat_id FROM replay_participant WHERE room_id=? AND set_id=? "
                + "UNION SELECT player_id,seat_id FROM replay_participant_archive WHERE room_id=? AND set_id=?";
        var found = new HashMap<Integer,Long>();
        try (var q = c.prepareStatement(sql)) {
            q.setLong(1,p.roomId());q.setInt(2,p.setId());q.setLong(3,p.roomId());q.setInt(4,p.setId());
            try (var r = q.executeQuery()) {
                while(r.next()) {
                    long owner=r.getLong(1);
                    int seat=r.getInt(2);
                    if(r.wasNull() || !Objects.equals(p.seats().get(seat),owner)
                            || found.putIfAbsent(seat,owner)!=null) return false;
                }
            }
        }
        return p.seats().equals(found);
    }

    private static boolean validSequenceHistory(Connection c, ObjectMapper json, Proof p)
            throws SQLException, IOException {
        // Avoid opening any other set's content; the whole bounded set must have one
        // typed archive identity and no earlier "terminal then resumed" authority.
        String sql = SELECT_EVENT + " FROM " + p.store() + " WHERE room_id=? AND set_id=? ORDER BY event_sequence";
        var currentOwners = new HashSet<Long>();
        var terminalOwners = new HashSet<Long>();
        long current = 0, previous = 0;
        try (var q = c.prepareStatement(sql)) {
            q.setLong(1,p.roomId()); q.setInt(2,p.setId());
            q.setMaxRows(MAX_ROUND_ROWS + 1);
            try(var r = q.executeQuery()) {
                int count = 0;
                while(r.next()) {
                    if(++count > MAX_ROUND_ROWS || !sidecar(r,p)) return false;
                    long seq = r.getLong(2), owner = r.getLong(4);
                    if (seq <= 0 || seq > p.terminal()) return false;
                    if (seq != current) {
                        if (current > 0 && !currentOwners.equals(new HashSet<>(p.seats().values()))) return false;
                        previous = current; current = seq; currentOwners.clear();
                    }
                    byte[] bytes = r.getBytes(11);
                    if (!verifiedBytes(bytes, r.getString(12))) return false;
                    String visibility = r.getString(3);
                    if ("PUBLIC".equals(visibility)) {
                        if (owner != 0) return false;
                        continue;
                    }
                    if (!"PLAYER_PRIVATE".equals(visibility) || !p.seats().containsValue(owner)
                            || !currentOwners.add(owner)) return false;
                    var frame = json.readTree(bytes);
                    boolean end = seq == p.terminal();
                    if (!validFrame(frame,p,seq,end) || !frameSeatRoster(frame,p)) return false;
                    if (end) terminalOwners.add(owner);
                }
            }
        }
        var owners = new HashSet<>(p.seats().values());
        return current == p.terminal() && previous > 0 && previous < current && terminalOwners.equals(owners);
    }

    /** Reads ONLY the caller's already proven terminal perspective and returns its score projection. */
    static TerminalMatchScore terminalScore(Connection c,ObjectMapper json,Proof proof,long participant,int scale)
            throws SQLException,IOException {
        if(proof==null || !proof.seats().containsValue(participant)) return null;
        String sql=SELECT_EVENT+" FROM "+proof.store()
                +" WHERE room_id=? AND set_id=? AND event_sequence=? AND owner_player_id=?"
                +" AND visibility='PLAYER_PRIVATE' AND message_id='common.room.dissolve_agree_resp'";
        try(var q=c.prepareStatement(sql)){
            q.setLong(1,proof.roomId());q.setInt(2,proof.setId());q.setLong(3,proof.terminal());q.setLong(4,participant);
            try(var r=q.executeQuery()){
                if(!r.next()||!sidecar(r,proof))return null;
                byte[] payload=r.getBytes(11);
                if(!verifiedBytes(payload,r.getString(12)))return null;
                var scores=terminalScore(json.readTree(payload),proof,scale);
                return r.next()?null:scores;
            }
        }
    }

    static TerminalMatchScore terminalScore(JsonNode frame,Proof proof,int scale) {
        if(!validFrame(frame,proof,proof.terminal(),true)||!frameSeatRoster(frame,proof))return null;
        long rounds=integral(frame,"completedRounds",-1);
        if(rounds!=proof.setId())return null; // set is zero-based; final frame belongs to the unscored next round
        var score=frame.path("totalScore");
        // Empty zero-round dissolves are not played matches and must not create fake scores.
        if(rounds==0 || !score.isObject() || score.size()!=proof.seats().size())return null;
        var exact=new HashMap<Long,Long>();
        for(long participant:proof.seats().values()){
            var v=score.path(Long.toString(participant));
            if(!v.isIntegralNumber()||!v.canConvertToLong())return null;
            exact.put(participant,v.longValue());
        }
        return TerminalMatchScore.fromRaw((int)rounds,scale,exact);
    }

    static Map<Long,Map<Integer,List<Integer>>> page(Connection c, ObjectMapper json, Proof p, long viewer,
            long after, long through, List<RecordReplayQueryService.ReplayEvent> events) {
        if (p == null || events.isEmpty() || through <= after || through > p.terminal()) return Map.of();
        try {
            var selected = new HashMap<Long,Map<String,Long>>();
            var viewerHashes = new HashMap<Long,String>();
            var expected = new HashSet<Long>();
            for (var event : events) {
                if (!p.version().equals(event.playVersion()) || event.schemaVersion() != 1
                        || event.sequence() <= after || event.sequence() > through) return Map.of();
                expected.add(event.sequence());
                var frame = json.readTree(event.payload());
                if (frame == null || frame.path("seats").isMissingNode()) continue; // public action summary
                if (!validFrame(frame,p,event.sequence(),event.sequence()==p.terminal())
                        || !frameSeatRoster(frame,p) || !verifiedBytes(event.payload(),event.contentHash())
                        || selected.putIfAbsent(event.sequence(), authoritativeCounts(frame,p)) != null
                        || viewerHashes.putIfAbsent(event.sequence(),event.contentHash()) != null) return Map.of();
            }
            if (!selected.keySet().equals(expected) || selected.values().stream().anyMatch(Objects::isNull)) return Map.of();
            var result = new HashMap<Long,Map<Integer,List<Integer>>>();
            String sql = SELECT_EVENT + " FROM " + p.store()
                    + " WHERE room_id=? AND set_id=? AND visibility='PLAYER_PRIVATE' AND event_sequence>? AND event_sequence<=?";
            try(var q=c.prepareStatement(sql)) {
                q.setLong(1,p.roomId()); q.setInt(2,p.setId()); q.setLong(3,after); q.setLong(4,through);
                try(var r=q.executeQuery()) {
                    while(r.next()) {
                        long seq=r.getLong(2), owner=r.getLong(4);
                        if (!expected.contains(seq) || !sidecar(r,p)
                                || !verifiedBytes(r.getBytes(11),r.getString(12))) return Map.of();
                        Integer seat = p.seats().entrySet().stream().filter(v->v.getValue()==owner)
                                .map(Map.Entry::getKey).findFirst().orElse(null);
                        if (seat == null || (owner == viewer && !Objects.equals(viewerHashes.get(seq),r.getString(12)))) return Map.of();
                        var frame=json.readTree(r.getBytes(11));
                        if (!validFrame(frame,p,seq,seq==p.terminal()) || !frameSeatRoster(frame,p)) return Map.of();
                        var seatView=frame.path("seats").path(seat.toString());
                        var cards=seatView.path("cards");
                        if(!cards.isArray() || cards.size()>14 || !number(seatView,"cardCount",cards.size())
                                || !Objects.equals(selected.get(seq).get(seat.toString()),(long)cards.size())) continue;
                        var exact = new ArrayList<Integer>();
                        var copies = new HashMap<Integer,Integer>();
                        for (var tile : cards) {
                            int value=tile.asInt(-1);
                            if (!tile.isIntegralNumber() || !tile.canConvertToInt() || value<11 || value>39
                                    || value%10==0 || copies.merge(value,1,Integer::sum)>4) break;
                            exact.add(value);
                        }
                        if (exact.size()==cards.size()
                                && result.computeIfAbsent(seq, ignored->new HashMap<>()).putIfAbsent(seat,List.copyOf(exact))!=null)
                            return Map.of();
                    }
                }
            }
            result.replaceAll((key,value)->Map.copyOf(value));
            return Map.copyOf(result);
        } catch (SQLException | IOException problem) {
            System.getLogger(DissolvedMahjongReplayHands.class.getName()).log(
                    System.Logger.Level.WARNING, "Dissolved replay extra page unavailable");
            return Map.of();
        }
    }

    private static boolean sidecar(ResultSet r, Proof p) throws SQLException {
        return r.getInt(1)==p.setId() && r.getInt(5)==1 && p.version().equals(r.getString(6))
                && r.getLong(7)==p.release() && p.codec().equals(r.getString(8))
                && p.interpreter().equals(r.getString(9)) && p.protocol().equals(r.getString(10));
    }
    private static boolean validFrame(JsonNode f, Proof p, long seq, boolean end) {
        return f!=null && number(f,"roomId",p.roomId()) && number(f,"gameId",p.gameId())
                && text(f,"gameCode",p.gameCode()) && (f.path("playVersion").isMissingNode() || text(f,"playVersion",p.version()))
                && number(f,"roundNo",p.setId()+1L) && number(f,"stateVersion",seq)
                && text(f,"phase","PLAYING") && flag(f,"started",true) && flag(f,"finished",false)
                && flag(f,"roundScored",false) && flag(f,"dissolved",end) && flag(f,"roomTerminal",end)
                && (end ? text(f,"dissolveReason",p.reason()) && text(f,"roomTerminalReason",p.reason())
                        : optionalEmpty(f,"dissolveReason") && optionalEmpty(f,"roomTerminalReason"));
    }
    private static boolean frameSeatRoster(JsonNode frame, Proof p) {
        var actual=frame.path("seats");
        if (!actual.isObject()) return false;
        // The prefab may retain unoccupied seat placeholders; only a positive account constitutes a seat.
        for (var entry:actual.properties()) {
            if (!entry.getKey().matches("[0-3]")) return false;
            long account=integral(entry.getValue(),"playerId",-1L);
            if(account>0 && !Objects.equals(p.seats().get(Integer.parseInt(entry.getKey())),account)) return false;
        }
        return p.seats().entrySet().stream()
                .allMatch(e->number(actual.path(e.getKey().toString()),"playerId",e.getValue()));
    }
    private static Map<String,Long> authoritativeCounts(JsonNode frame, Proof p) {
        var counts=new HashMap<String,Long>();
        for (var seat:p.seats().keySet()) {
            var k=seat.toString();
            long count=integral(frame.path("seats").path(k),"cardCount",-1L);
            if(count<0 || count>14) return null;
            counts.put(k,count);
        }
        return counts;
    }
    private static Map<Integer,Long> snapshotSeats(JsonNode raw) {
        if(!raw.isObject() || raw.size()>4) return Map.of();
        var rows=new HashMap<Integer,Long>();
        for (var entry:raw.properties()) {
            if(!entry.getKey().matches("[0-3]")) return Map.of();
            var v=entry.getValue();
            if(!v.isIntegralNumber() || !v.canConvertToLong() || v.longValue()<=0 || rows.containsValue(v.longValue())) return Map.of();
            rows.put(Integer.parseInt(entry.getKey()),v.longValue());
        }
        return Map.copyOf(rows);
    }
    private static boolean verifiedBytes(byte[] bytes,String sha) {
        if(bytes==null || bytes.length==0 || sha==null || !sha.matches("[0-9a-f]{64}")) return false;
        try {
            return sha.equals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        } catch(NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }
    private static long integral(JsonNode n,String key,long fallback) {
        var v=n.path(key);return v.isIntegralNumber() && v.canConvertToLong()?v.longValue():fallback;
    }
    private static boolean number(JsonNode n,String key,long expected) { return integral(n,key,Long.MIN_VALUE)==expected; }
    private static boolean text(JsonNode n,String key,String expected) { var v=n.path(key);return v.isTextual()&&expected.equals(v.textValue()); }
    private static boolean flag(JsonNode n,String key,boolean expected) {var v=n.path(key);return v.isBoolean()&&v.booleanValue()==expected;}
    private static boolean optionalEmpty(JsonNode n,String key) {return n.path(key).isMissingNode() || text(n,key,"");}
    private static boolean blank(String s) {return s==null||s.isBlank();}
}
