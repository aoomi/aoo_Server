package com.aoo.bcg.lobby;

import com.aoo.bcg.hall.http.HallError;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;

/** Only authenticated Gateway connection metadata reaches this feature; neither HTTP bodies nor snapshot clients mint it. */
public final class ChengduRematchSocketAuthority {
    private static final Duration SUMMARY_LEASE = Duration.ofSeconds(15);
    public static final String READY_PREFIX = "chengdu-rematch-ready:";
    private static final String VERSION = "mahjong1000-v1.0.0";

    private final DataSource database;
    private final Clock clock;
    private final ObjectMapper json;
    private final ChengduRematchSourceReader sources;
    private final ChengduRematchLeaseStore leases = new ChengduRematchLeaseStore();

    public ChengduRematchSocketAuthority(DataSource database, Clock clock, ObjectMapper json) {
        this.database = Objects.requireNonNull(database);
        this.clock = Objects.requireNonNull(clock);
        this.json = json;
        this.sources = new ChengduRematchSourceReader(json);
    }

    public record Binding(long room, long account, String sessionId, int seat, String playVersion,
                          String connectionId, long generation) {
        public Binding {
            if(room<=0 || account<=0 || seat<0 || seat>3 || generation<=0 || !VERSION.equals(playVersion)
                    || sessionId==null || sessionId.isBlank() || sessionId.length()>128
                    || connectionId==null || connectionId.isBlank() || connectionId.length()>128)
                throw new IllegalArgumentException("invalid Chengdu room connection binding");
        }
    }

    /** An already-open old-room socket explicitly reports that its final settlement is being displayed. */
    public boolean renewSummary(Binding binding) {
        return transact(c -> {
            var source = sources.load(c,binding.room(),leases.origin(c,binding.room()),Map.of());
            if (!ChengduRematchPolicy.verifiedTerminalAccounts(source).contains(binding.account())
                    || !currentSocket(c,binding)
                    || !(terminalSeat(c,source,binding.account(),binding.seat()) || replayingPersonalJoin(c,source,binding)))
                return false;
            try (var remove=c.prepareStatement("DELETE FROM aoo_hall_chengdu_summary_socket WHERE source_room_id=? AND account_id=?")) {
                remove.setLong(1,binding.room());remove.setLong(2,binding.account());remove.executeUpdate();
            }
            try (var q=c.prepareStatement("""
                    INSERT INTO aoo_hall_chengdu_summary_socket
                    (source_room_id,account_id,session_id,seat_no,lifecycle_epoch,connection_id,generation,expires_at)
                    VALUES(?,?,?,?,?,?,?,?)
                    """)) {
                q.setLong(1,binding.room());q.setLong(2,binding.account());q.setString(3,binding.sessionId());
                q.setInt(4,binding.seat());q.setLong(5,source.lifecycleEpoch());q.setString(6,binding.connectionId());
                q.setLong(7,binding.generation());q.setTimestamp(8,Timestamp.from(clock.instant().plus(SUMMARY_LEASE)));
                return q.executeUpdate()==1;
            }
        });
    }

    public void closeSummary(Binding binding) {
        transact(c -> {
            try(var q=c.prepareStatement("""
                    DELETE FROM aoo_hall_chengdu_summary_socket
                    WHERE source_room_id=? AND account_id=? AND session_id=? AND connection_id=? AND generation=?
                    """)) {
                q.setLong(1,binding.room());q.setLong(2,binding.account());q.setString(3,binding.sessionId());
                q.setString(4,binding.connectionId());q.setLong(5,binding.generation());q.executeUpdate();
            }
            return null;
        });
    }

    boolean currentSummary(Connection tx,long room,long epoch,ChengduRematchPolicy.Viewer viewer)throws SQLException{
        try (var q=tx.prepareStatement("""
                SELECT 1 FROM aoo_hall_chengdu_summary_socket v
                JOIN aoo_connection_generation g ON g.room_id=v.source_room_id AND g.user_id=?
                     AND g.seat_id=v.seat_no AND g.generation=v.generation
                JOIN aoo_account_session s ON s.session_id=v.session_id AND s.account_id=v.account_id AND s.revoked_at IS NULL
                JOIN aoo_account a ON a.account_id=s.account_id AND a.auth_generation=s.auth_generation
                JOIN aoo_account_device d ON d.account_id=a.account_id AND d.device_id=s.device_id AND d.revoked_at IS NULL
                WHERE v.source_room_id=? AND v.account_id=? AND v.session_id=? AND v.lifecycle_epoch=?
                      AND s.access_expires_at>CURRENT_TIMESTAMP(3)
                      AND (a.banned_until IS NULL OR a.banned_until<=CURRENT_TIMESTAMP(3))
                      AND v.expires_at>?
                """)) {
            q.setString(1,Long.toString(viewer.accountId()));q.setLong(2,room);q.setLong(3,viewer.accountId());
            q.setString(4,viewer.accountSessionId());q.setLong(5,epoch);q.setTimestamp(6,Timestamp.from(clock.instant()));
            try(var row=q.executeQuery()){return row.next();}
        }
    }

    /**
     * For a scored personal final, the existing unique-membership guard retires the nonrecoverable seat at registration.
     * Never send an additional leave to a removed route or touch a newer/playing room.
     */
    boolean oldSeatReleased(long room,ChengduRematchPolicy.Viewer viewer) {
        return transact(c->{
            var source=sources.load(c,room,leases.origin(c,room),Map.of());
            return ChengduRematchPolicy.verifiedTerminalAccounts(source).contains(viewer.accountId())
                    && terminalSeat(c,source,viewer.accountId(),-1)
                    && (!personalFinal(source) || currentSummary(c,room,source.lifecycleEpoch(),viewer));
        });
    }

    // The client re-announces the old summary before retrying a lost response.
    private boolean replayingPersonalJoin(Connection c,ChengduRematchPolicy.Source source,Binding binding)throws Exception{
        if(!personalFinal(source) || !(source.fencedSnapshot().get("players") instanceof Map<?,?> seats)
                || !(seats.get(Integer.toString(binding.seat())) instanceof Number actor)
                || actor.longValue()!=binding.account())return false;
        var next=leases.successor(c,binding.room());
        if(next==null || next.owner()==binding.account())return false;
        var viewer=new ChengduRematchPolicy.Viewer(binding.account(),binding.sessionId());
        return ChengduRematchAdmission.committedJoin(c,json,binding.room(),next.target(),viewer,
                ChengduRematchAdmission.joinKey(binding.room(),binding.account()))!=null;
    }

    private static boolean personalFinal(ChengduRematchPolicy.Source source) {
        return !source.confirmedCreate().scope().club()
                && source.terminalKind()==ChengduRematchPolicy.TerminalKind.SETTLED_MATCH;
    }

    private static boolean terminalSeat(Connection c,ChengduRematchPolicy.Source source,long account,int exactSeat)throws SQLException {
        long room=source.confirmedCreate().roomId();
        if(personalFinal(source)){
            try(var q=c.prepareStatement("""
                    SELECT m.seat_no FROM aoo_hall_room h JOIN aoo_hall_room_member m ON m.room_id=h.room_id
                    WHERE h.room_id=? AND m.account_id=? AND h.scope_type='PERSONAL' AND h.club_id IS NULL
                      AND ((h.state IN ('OPEN','PLAYING') AND m.status='JOINED' AND m.left_at IS NULL)
                        OR (h.state='FINISHED' AND m.status='LEFT' AND m.left_at IS NOT NULL))
                    """)){
                q.setLong(1,room); q.setLong(2,account);
                try(var row=q.executeQuery()){
                    if(!row.next())return false;
                    int seat=row.getInt(1);
                    return !row.wasNull() && seat>=0 && seat<=3 && (exactSeat<0 || seat==exactSeat)
                            && source.fencedSnapshot().get("players") instanceof Map<?,?> players
                            && players.get(Integer.toString(seat)) instanceof Number player && player.longValue()==account;
                }
            }
        }
        try(var q=c.prepareStatement("""
                SELECT m.seat_no FROM aoo_hall_room h
                JOIN aoo_hall_room_member m ON m.room_id=h.room_id
                WHERE h.room_id=? AND h.state='DISSOLVED' AND h.game_id=1000 AND h.play_version=?
                  AND m.account_id=? AND m.status='LEFT' AND m.left_at IS NOT NULL
                """)) {
            q.setLong(1,room);q.setString(2,VERSION);q.setLong(3,account);
            try(var row=q.executeQuery()){return row.next() && (exactSeat<0 || row.getInt(1)==exactSeat);}
        }
    }

    private static boolean currentSocket(Connection c,Binding binding)throws SQLException {
        try(var q=c.prepareStatement("""
                SELECT 1 FROM aoo_connection_generation g
                JOIN aoo_account_session s ON s.session_id=? AND s.account_id=? AND s.revoked_at IS NULL
                JOIN aoo_account a ON a.account_id=s.account_id AND a.auth_generation=s.auth_generation
                JOIN aoo_account_device d ON d.account_id=a.account_id AND d.device_id=s.device_id AND d.revoked_at IS NULL
                WHERE g.room_id=? AND g.user_id=? AND g.seat_id=? AND g.generation=?
                  AND s.access_expires_at>CURRENT_TIMESTAMP(3)
                  AND (a.banned_until IS NULL OR a.banned_until<=CURRENT_TIMESTAMP(3))
                """)) {
            q.setString(1,binding.sessionId());q.setLong(2,binding.account());q.setLong(3,binding.room());
            q.setString(4,Long.toString(binding.account()));q.setInt(5,binding.seat());q.setLong(6,binding.generation());
            try(var row=q.executeQuery()){return row.next();}
        }
    }

    static String readyId(long source,long target,long account){
        return READY_PREFIX+source+':'+target+':'+account;
    }

    /** Called only by the post-payment, admitted Hall workflow. It never sends a synthetic READY. */
    String armReady(ChengduRematchWorkflow.Authority.Admission seat, ChengduRematchPolicy.Viewer actor) {
        String id=transact(c->{
            leases.lockRoom(c,seat.room());
            var target=leases.sourceForTarget(c,seat.room());
            if(target==null || target.expiresAt()==null || seat.account()!=actor.accountId()) return null;
            boolean accepted;
            if(target.owner()==actor.accountId()){
                var owner=ChengduRematchIntentStore.find(c,target.source());
                accepted=owner!=null && owner.creatorSessionId().equals(actor.accountSessionId());
            }else{
                accepted=leases.seats(c,target.source()).stream()
                        .anyMatch(row->row.viewer().equals(actor) && "JOINED".equals(row.status()));
            }
            if(!accepted)return null;
            String key=readyId(target.source(),seat.room(),seat.account());
            try(var existing=c.prepareStatement("SELECT operation_key FROM aoo_hall_chengdu_rematch_ready WHERE target_room_id=? AND account_id=? AND session_id=? AND seat_no=?")){
                existing.setLong(1,seat.room());existing.setLong(2,seat.account());existing.setString(3,actor.accountSessionId());existing.setInt(4,seat.seat());
                try(var row=existing.executeQuery()){if(row.next())return key.equals(row.getString(1))?key:null;}
            }
            try(var insert=c.prepareStatement("""
                    INSERT INTO aoo_hall_chengdu_rematch_ready
                    (target_room_id,account_id,session_id,seat_no,joined_at,operation_key)
                    SELECT h.room_id,m.account_id,?,m.seat_no,m.joined_at,?
                    FROM aoo_hall_room h JOIN aoo_hall_room_member m ON m.room_id=h.room_id
                    WHERE h.room_id=? AND h.state='OPEN' AND h.game_id=1000 AND h.play_version=?
                      AND m.account_id=? AND m.seat_no=? AND m.status='JOINED'
                    """)){
                insert.setString(1,actor.accountSessionId());insert.setString(2,key);
                insert.setLong(3,seat.room());insert.setString(4,VERSION);insert.setLong(5,seat.account());insert.setInt(6,seat.seat());
                return insert.executeUpdate()==1?key:null;
            }
        });
        if(id==null)throw HallError.conflict("HALL_REMATCH_READY_UNAVAILABLE","新房间准备状态正在确认");
        return id;
    }

    /** In addition to the existing Gateway ready permission and first-round guard, fence this specific claim. */
    public boolean permitsReady(Binding connection,String requestId) {
        if(requestId==null || !requestId.startsWith(READY_PREFIX))return false;
        return transact(c->{
            if(!currentSocket(c,connection))return false;
            try(var q=c.prepareStatement("""
                    SELECT 1 FROM aoo_hall_chengdu_rematch_ready r
                    JOIN aoo_hall_room_member m ON m.room_id=r.target_room_id AND m.account_id=r.account_id
                      AND m.seat_no=r.seat_no AND m.joined_at=r.joined_at AND m.status='JOINED'
                    JOIN aoo_hall_room h ON h.room_id=r.target_room_id AND h.game_id=1000 AND h.play_version=? AND h.state='OPEN'
                    WHERE r.target_room_id=? AND r.account_id=? AND r.session_id=? AND r.seat_no=? AND r.operation_key=?
                    """)){
                q.setString(1,VERSION);q.setLong(2,connection.room());q.setLong(3,connection.account());
                q.setString(4,connection.sessionId());q.setInt(5,connection.seat());q.setString(6,requestId);
                try(var row=q.executeQuery()){return row.next();}
            }
        });
    }

    @FunctionalInterface private interface Work<T>{T run(Connection tx)throws Exception;}
    private <T>T transact(Work<T> work){
        try(var c=database.getConnection()){
            c.setAutoCommit(false);
            try{T out=work.run(c);c.commit();return out;}
            catch(Exception failure){try{c.rollback();}catch(SQLException rollback){failure.addSuppressed(rollback);}throw failure;}
        }catch(RuntimeException failure){throw failure;}
        catch(Exception failure){throw new IllegalStateException("Chengdu rematch socket evidence could not be verified",failure);}
    }
}
