package com.aoo.bcg.club;

import com.aoo.bcg.gamespi.RoomRuntimeIdentity;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import javax.sql.DataSource;

/** Only receives proofs from a fenced Gateway terminal transition; never scans replay or old rooms. */
final class ClubTerminalFeeWitness {
    static final int GAME = 1000;
    static final String VERSION = "mahjong1000-v1.0.0";
    static final String TABLE = "aoo_hall_room_entry_policy";
    private final DataSource source;
    private final ObjectMapper json;
    private final Instant activation;

    private final Long admittedClub;
    private final TerminalFeeAuthorizedRollout approved;
    private final boolean accepting;


    ClubTerminalFeeWitness(DataSource source,ObjectMapper json,TerminalFeeAuthorizedRollout approved,boolean accepting) {
        if(approved==null&&accepting)throw new SecurityException("no approved terminal fee domain");
        this.source=source;this.json=json;this.approved=approved;this.accepting=accepting;
        this.activation=approved==null?null:approved.cutoff();
        this.admittedClub=approved==null?null:approved.club();
        if(approved!=null)try(var c=source.getConnection()){approved.verify(c);}
        catch(Exception e){throw new IllegalStateException("terminal fee approved database not ready",e);}
    }

    record Row(long room, String instance, long epoch, long fence, long version, long club, long union,
               String play, int rounds, int scale, String kind, String ruleHash,
               long hallCreatedAtMs, long capturedAtMs, String approvedDomain, Map<Long,Long> totals) { }

    private static String hash(String s) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
    }

    static final String PENDING = "{\"terminalFeeStatus\":\"PENDING\"}";

    /** Returns true only when a new immutable proof was durably staged by the caller's transaction. */
    boolean stage(Connection tx,long room,RoomRuntimeIdentity id,java.util.function.Supplier<ClubMatchSettlementService.TerminalFeeInput> projection,
                  Instant now)throws Exception {
        if (!accepting) return false;
        approved.verify(tx);
        if (tx.getAutoCommit() || id==null || id.stateVersion()<1)
            throw new IllegalArgumentException("terminal witness requires a fenced transaction");
        long club, union, hallCreatedAtMs;
        String rule;
        // Caller already acquired runtime identity and Hall/snapshot locks.
        // Confirm the same authority token in this transaction, then lock
        // the Hall policy in the same order as the ROUND settlement writer.
        try(var q=tx.prepareStatement("""
                SELECT h.club_id,h.rules_json,h.created_at
                  FROM aoo_hall_room h JOIN aoo_room_runtime_identity_authority a ON a.room_id=h.room_id
                 WHERE h.room_id=? AND h.game_id=? AND h.play_version=? AND h.scope_type='CLUB'
                   AND h.state IN ('OPEN','PLAYING','FINISHED','DISSOLVED') AND h.created_at>=? AND h.club_id=?
                   AND a.room_instance_id=? AND a.lifecycle_epoch=? AND a.fencing_token=? AND a.state_version=?
                """)) {
            q.setLong(1,room);q.setInt(2,GAME);q.setString(3,VERSION);
            q.setTimestamp(4,Timestamp.from(activation));q.setLong(5,admittedClub);
            q.setString(6,id.roomInstanceId());q.setLong(7,id.lifecycleEpoch());q.setLong(8,id.fencingToken());q.setLong(9,id.stateVersion());
            try(var res=q.executeQuery()){
                if(!res.next())return false;
                club=res.getLong(1);rule=hash(res.getString(2));hallCreatedAtMs=res.getTimestamp(3).getTime();
            }
        }
        try(var q=tx.prepareStatement("""
                SELECT union_id FROM aoo_hall_room_entry_policy WHERE room_id=? AND club_id=?
                  AND round_points=TRUE AND union_id=? FOR UPDATE
                """)) {
            q.setLong(1,room);q.setLong(2,club);q.setLong(3,approved.union());
            try(var res=q.executeQuery()){
                if(!res.next())return false;
                union=res.getLong(1);
            }
        }
        // Only the actual authorized, frozen pilot cohort reaches strict projection.
        ClubMatchSettlementService.TerminalFeeInput result=projection.get();
        if(result==null)return false;
        int rounds=result.rounds(),limit=result.limit(),scale=result.scale();String kind=result.kind();var totals=result.totals();
        if (rounds<0 || rounds>limit || limit<0 || limit>64 || (scale!=1&&scale!=100)
                || !(("FINISHED".equals(kind)&&rounds==limit)||"DISSOLVED".equals(kind))
                || totals.size()>4 || (rounds>0&&totals.size()<2)
                || totals.keySet().stream().anyMatch(k->k<=0)
                || (rounds==0&&totals.values().stream().anyMatch(v->v!=0))
                || totals.values().stream().map(BigDecimal::valueOf).reduce(BigDecimal.ZERO,BigDecimal::add).signum()!=0)
            throw new IllegalStateException("terminal club fee evidence invalid");
        var proposed=new Row(room,id.roomInstanceId(),id.lifecycleEpoch(),id.fencingToken(),id.stateVersion(),
                club,union,VERSION,rounds,scale,kind,rule,hallCreatedAtMs,now.toEpochMilli(),approved.fingerprint(),Map.copyOf(totals));
        var existing=read(tx,room,true);
        if(existing!=null) {
            // A duplicate close may advance a revision but must preserve the original terminal proof.
            if(!existing.instance().equals(proposed.instance())||existing.epoch()!=proposed.epoch()
                    ||existing.fence()>proposed.fence()||existing.version()>proposed.version()
                    ||existing.club()!=club||existing.union()!=union||existing.rounds()!=rounds
                    ||existing.hallCreatedAtMs()!=hallCreatedAtMs||!approved.fingerprint().equals(existing.approvedDomain())
                    ||existing.scale()!=scale||!existing.kind().equals(kind)||!existing.ruleHash().equals(rule)
                    ||!existing.totals().equals(totals))throw new IllegalStateException("terminal club fee evidence changed");
            return false;
        }
        try(var q=tx.prepareStatement("UPDATE "+TABLE
                +" SET terminal_fee_proof=?,terminal_fee_due_at=? WHERE room_id=?"
                +" AND terminal_fee_proof IS NULL AND terminal_fee_due_at IS NULL")) {
            q.setString(1,json.writeValueAsString(proposed));
            if(rounds==0)q.setNull(2,java.sql.Types.TIMESTAMP);else q.setTimestamp(2,Timestamp.from(now));
            q.setLong(3,room);
            if(q.executeUpdate()!=1)throw new IllegalStateException("terminal proof already staged or policy missing");
            // Reserve the same logical key as the old snapshot reader before publishing terminal state.
            if (rounds > 0) try (var claim = tx.prepareStatement(
                    "INSERT INTO aoo_club_write_idempotency(scope_key,response_json,created_at) VALUES (?,?,?)")) {
                claim.setString(1, "club-match:"+club+":"+room);
                claim.setString(2, PENDING);
                claim.setTimestamp(3, Timestamp.from(now));
                if (claim.executeUpdate()!=1) throw new IllegalStateException("missing terminal reservation");
            }
            return true;
        }
    }

    // The acceptance flag controls only new writes. The due index and old proofs are always drainable.
    List<Long> due(int limit,Instant now)throws Exception {
        if(approved==null)throw new SecurityException("no approved terminal-fee consumer domain");
        try(var c=source.getConnection()){
            approved.verify(c);
            try(var q=c.prepareStatement("""
                SELECT p.room_id FROM aoo_hall_room_entry_policy p JOIN aoo_hall_room h ON h.room_id=p.room_id
                WHERE p.terminal_fee_due_at<=? AND p.club_id=? AND p.union_id=? AND p.round_points=TRUE
                AND h.club_id=p.club_id AND h.created_at>=? AND h.scope_type='CLUB' AND h.game_id=? AND h.play_version=?
                AND JSON_UNQUOTE(JSON_EXTRACT(p.terminal_fee_proof,'$.approvedDomain'))=?
                ORDER BY p.terminal_fee_due_at,p.room_id LIMIT ?
                """)){
                q.setTimestamp(1,Timestamp.from(now));q.setLong(2,approved.club());q.setLong(3,approved.union());
                q.setTimestamp(4,Timestamp.from(approved.cutoff()));q.setInt(5,GAME);q.setString(6,VERSION);
                q.setString(7,approved.fingerprint());q.setInt(8,limit);
                try(var rs=q.executeQuery()){
                    var list=new ArrayList<Long>();while(rs.next())list.add(rs.getLong(1));return List.copyOf(list);
                }
            }
        }
    }

    void defer(long room,Instant next)throws Exception {
        try(var c=source.getConnection();var q=c.prepareStatement("UPDATE "+TABLE
                +" SET terminal_fee_due_at=GREATEST(terminal_fee_due_at,?) WHERE room_id=? AND terminal_fee_due_at IS NOT NULL"
                +" AND club_id=? AND union_id=? AND JSON_UNQUOTE(JSON_EXTRACT(terminal_fee_proof,'$.approvedDomain'))=?")){
            approved.verify(c);
            q.setTimestamp(1,Timestamp.from(next));q.setLong(2,room);q.setLong(3,approved.club());q.setLong(4,approved.union());
            q.setString(5,approved.fingerprint());q.executeUpdate();
        }
    }

    Row read(long room)throws Exception {
        try(var c=source.getConnection()){return read(c,room,false);}
    }
    Row read(Connection tx,long room,boolean lock)throws Exception {
        try(var q=tx.prepareStatement("SELECT terminal_fee_proof FROM "+TABLE+" WHERE room_id=?"+(lock?" FOR UPDATE":""))){
            q.setLong(1,room);
            try(var rs=q.executeQuery()){
                if(!rs.next()||rs.getString(1)==null)return null;
                var proof=json.readValue(rs.getString(1),Row.class);
                if(proof.room()!=room||proof.club()<=0||proof.union()<=0||!VERSION.equals(proof.play())
                        ||proof.capturedAtMs()<proof.hallCreatedAtMs()||proof.totals()==null
                        ||proof.rounds()<0||(proof.rounds()>0&&proof.totals().size()<2)
                        ||(proof.rounds()==0&&(!"DISSOLVED".equals(proof.kind())||proof.totals().values().stream().anyMatch(n->n!=0))))
                    throw new IllegalStateException("terminal policy proof malformed");
                return proof;
            }
        }
    }

    void completeVerified(Connection tx,Row proof)throws Exception{
        // Wallet, projection, terminal dequeue and existing business receipt are one transaction.
        try(var q=tx.prepareStatement("UPDATE "+TABLE
                +" SET terminal_fee_due_at=NULL WHERE room_id=? AND terminal_fee_due_at IS NOT NULL AND terminal_fee_proof IS NOT NULL")){
            q.setLong(1,proof.room());
            if(q.executeUpdate()!=1)throw new IllegalStateException("terminal proof scheduling state missing");
        }
    }

    record Verified(String rules,Map<Long,BigDecimal> rawScores){ }

    // Runtime identity → Hall → existing immutable policy row → round receipts → Club wallet.
    Verified verify(Connection tx, Row proof)throws Exception {return verify(tx,proof,true);}

    Verified verify(Connection tx, Row proof,boolean lock)throws Exception {
        if(approved==null)throw new SecurityException("no approved terminal fee audit/consumer domain");
        approved.verify(tx);
        if(proof.club()!=approved.club()||proof.union()!=approved.union()
            ||proof.hallCreatedAtMs()<approved.cutoff().toEpochMilli()||!approved.fingerprint().equals(proof.approvedDomain()))
            throw new IllegalStateException("terminal proof outside approved domain");
        String lockSql=lock?" FOR UPDATE":"";
        try(var q=tx.prepareStatement("""
                SELECT room_instance_id, lifecycle_epoch, fencing_token, state_version
                FROM aoo_room_runtime_identity_authority WHERE room_id=?
                """+lockSql)) {
            q.setLong(1,proof.room());try(var rs=q.executeQuery()){
                if(!rs.next()||!proof.instance().equals(rs.getString(1))||proof.epoch()!=rs.getLong(2)
                        ||proof.fence()>rs.getLong(3)||proof.version()>rs.getLong(4)) throw new IllegalStateException("terminal room authority changed");
            }
        }
        String rules;
        try(var q=tx.prepareStatement("""
                SELECT rules_json FROM aoo_hall_room WHERE room_id=? AND club_id=? AND game_id=?
                AND play_version=? AND scope_type='CLUB' AND created_at=?
                AND state IN ('OPEN','PLAYING','FINISHED','DISSOLVED')
                """+lockSql)) {
            q.setLong(1,proof.room());q.setLong(2,proof.club());q.setInt(3,GAME);q.setString(4,proof.play());
            q.setTimestamp(5,new Timestamp(proof.hallCreatedAtMs()));
            try(var rs=q.executeQuery()){
                if(!rs.next()||!proof.ruleHash().equals(hash(rules=rs.getString(1))))throw new IllegalStateException("terminal room rules changed");
            }
        }
        try(var q=tx.prepareStatement("""
                SELECT room_id FROM aoo_hall_room_entry_policy WHERE room_id=? AND club_id=?
                AND union_id=? AND round_points=TRUE
                """+lockSql)){
            q.setLong(1,proof.room());q.setLong(2,proof.club());q.setLong(3,proof.union());
            try(var rs=q.executeQuery()){if(!rs.next())throw new IllegalStateException("terminal room alliance changed");}
        }
        if(!proof.equals(read(tx,proof.room(),lock)))throw new IllegalStateException("terminal witness changed");
        try(var q=tx.prepareStatement("""
                SELECT round_no,room_instance_id,club_id,union_id,score_scale,play_version
                FROM aoo_club_round_score_receipt WHERE room_id=? ORDER BY round_no
                """+lockSql)){
            q.setLong(1,proof.room());int rounds=0;
            try(var rs=q.executeQuery()){while(rs.next()){
                if(rs.getInt(1)!=++rounds||!proof.instance().equals(rs.getString(2))||proof.club()!=rs.getLong(3)
                        ||proof.union()!=rs.getLong(4)||proof.scale()!=rs.getInt(5)||!proof.play().equals(rs.getString(6)))
                    throw new IllegalStateException("terminal room round receipts changed");
            }}
            if(rounds!=proof.rounds())throw new IllegalStateException("terminal room waiting for complete round receipts");
        }
        if(proof.rounds()==0){
            // A genuine zero terminal is independently checked against the
            // durable round archive as well as receipt count, never a snapshot.
            try(var z=tx.prepareStatement("SELECT 1 FROM aoo_settlement WHERE room_id=? AND business_id LIKE 'round:%' LIMIT 1")){
                z.setLong(1,proof.room());try(var found=z.executeQuery()){
                    if(found.next())throw new IllegalStateException("zero terminal has an archived scored round");
                }
            }
            return new Verified(rules,Map.of());
        }
        var scores = new TreeMap<Long,BigDecimal>();
        try(var q=tx.prepareStatement("""
                SELECT ss.player_id,SUM(ss.score_delta),COUNT(DISTINCT s.round_no)
                FROM aoo_settlement s JOIN aoo_settlement_score ss ON ss.settlement_id=s.settlement_id
                JOIN aoo_club_round_score_receipt r ON r.room_id=s.room_id AND r.round_no=s.round_no AND r.play_version=s.settlement_version
                WHERE s.room_id=? AND s.business_id=CONCAT('round:',s.room_id,':',r.round_no,':',r.play_version)
                GROUP BY ss.player_id
                """)){
            q.setLong(1,proof.room());try(var rs=q.executeQuery()){while(rs.next()){
                long player=rs.getLong(1);var raw=rs.getBigDecimal(2);Long expected=proof.totals().get(player);
                if(rs.getInt(3)!=proof.rounds()||expected==null||raw.compareTo(BigDecimal.valueOf(expected))!=0)
                    throw new IllegalStateException("terminal round scores do not match the authority total");
                // The big settlement total is the only pricing input; ROUND is corroboration.
                scores.put(player,BigDecimal.valueOf(expected));
            }}
        }
        if(!scores.keySet().equals(proof.totals().keySet()))throw new IllegalStateException("terminal room waiting for complete score projection");
        return new Verified(rules,Map.copyOf(scores));
    }
}
