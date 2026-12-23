package com.aoo.bcg.lobby;

import com.aoo.bcg.hall.http.HallError;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** All mutations run in the caller's local transaction. No network or money operations here. */
final class MahjongRematchLeaseStore {
    private static final Duration VIEWER_LEASE = Duration.ofSeconds(15);

    void captureOrigin(Connection tx, long room, MahjongRematchPolicy.Origin origin) throws SQLException {
        requireTransaction(tx);
        MahjongRematchPolicy.Origin existing = origin(tx, room);
        if (existing != null) {
            if (!existing.equals(origin)) throw HallError.conflict("HALL_REMATCH_SOURCE_CHANGED", "原房间归属不能改写");
            return;
        }
        var scope = origin.scope();
        try (var q = tx.prepareStatement("""
                INSERT INTO aoo_hall_chengdu_rematch_origin(source_room_id,scope_type,club_id,union_id,template_code)
                VALUES(?,?,?,?,?)
                """)) {
            q.setLong(1, room); q.setString(2, scope.type());
            q.setObject(3, scope.club() ? scope.clubId() : null);
            q.setObject(4, scope.club() ? origin.unionId() : null);
            q.setString(5, scope.club() ? scope.templateCode() : null);
            q.executeUpdate();
        }
    }

    MahjongRematchPolicy.Origin origin(Connection tx, long room) throws SQLException {
        try (var q = tx.prepareStatement("""
                SELECT scope_type,club_id,union_id,template_code FROM aoo_hall_chengdu_rematch_origin
                WHERE source_room_id=?
                """)) {
            q.setLong(1, room);
            try (var rows = q.executeQuery()) {
                if (!rows.next()) return null;
                if ("PERSONAL".equals(rows.getString(1))) {
                    return new MahjongRematchPolicy.Origin(new LobbyRoomCreateSaga.Scope("PERSONAL",0,""),0);
                }
                if (!"CLUB".equals(rows.getString(1)) || rows.getLong(2) <= 0 || rows.getObject(3) == null
                        || rows.getString(4) == null) throw new IllegalStateException("invalid stored rematch origin");
                return new MahjongRematchPolicy.Origin(new LobbyRoomCreateSaga.Scope("CLUB",rows.getLong(2),rows.getString(4)),rows.getLong(3));
            }
        }
    }

    /** Presence is renewable but never renews the reserved-seat deadline. Caller has locked the source. */
    void view(Connection tx, long source, long epoch, MahjongRematchPolicy.Viewer viewer, Instant now) throws SQLException {
        requireTransaction(tx);
        try (var q = tx.prepareStatement("""
                DELETE FROM aoo_hall_chengdu_rematch_viewer WHERE source_room_id=? AND account_id=?
                """)) {
            q.setLong(1,source); q.setLong(2,viewer.accountId()); q.executeUpdate();
        }
        try (var q = tx.prepareStatement("""
                INSERT INTO aoo_hall_chengdu_rematch_viewer(source_room_id,account_id,session_id,lifecycle_epoch,expires_at)
                VALUES(?,?,?,?,?)
                """)) {
            q.setLong(1,source); q.setLong(2,viewer.accountId()); q.setString(3,viewer.accountSessionId());
            q.setLong(4,epoch); q.setTimestamp(5,Timestamp.from(now.plus(VIEWER_LEASE))); q.executeUpdate();
        }
    }

    Map<Long, MahjongRematchPolicy.Viewer> viewers(Connection tx, long source, long epoch, Instant now) throws SQLException {
        try (var q = tx.prepareStatement("""
                SELECT account_id,session_id FROM aoo_hall_chengdu_rematch_viewer
                WHERE source_room_id=? AND lifecycle_epoch=? AND expires_at>?
                """)) {
            q.setLong(1,source); q.setLong(2,epoch); q.setTimestamp(3,Timestamp.from(now));
            try (var rows=q.executeQuery()) {
                Map<Long, MahjongRematchPolicy.Viewer> result = new LinkedHashMap<>();
                while (rows.next()) result.put(rows.getLong(1),new MahjongRematchPolicy.Viewer(rows.getLong(1),rows.getString(2)));
                return Map.copyOf(result);
            }
        }
    }

    void forgetViewer(Connection tx, long source, MahjongRematchPolicy.Viewer who) throws SQLException {
        try (var q = tx.prepareStatement("""
                DELETE FROM aoo_hall_chengdu_rematch_viewer WHERE source_room_id=? AND account_id=? AND session_id=?
                """)) {
            q.setLong(1,source); q.setLong(2,who.accountId()); q.setString(3,who.accountSessionId()); q.executeUpdate();
        }
    }

    void forgetAccountViewer(Connection tx,long source,long account)throws SQLException {
        requireTransaction(tx);
        try(var q=tx.prepareStatement("DELETE FROM aoo_hall_chengdu_rematch_viewer WHERE source_room_id=? AND account_id=?")){
            q.setLong(1,source);q.setLong(2,account);q.executeUpdate();
        }
    }

    /** Freeze sessions from the winning intent; nobody becomes a Hall member by this write. */
    void seed(Connection tx, MahjongRematchPolicy.Plan plan) throws SQLException {
        requireTransaction(tx);
        for (var viewer : plan.reservedFor()) insertSeat(tx,plan.sourceRoomId(),viewer);
    }

    /** Caller proved an existing physical Club hold and the active old summary socket. */
    void bindHeldViewer(Connection tx,long source,MahjongRematchPolicy.Viewer viewer)throws SQLException {
        requireTransaction(tx);
        if(findSeat(tx,source,viewer.accountId())!=null)
            throw new IllegalStateException("rematch viewer already bound");
        insertSeat(tx,source,viewer);
    }

    private static void insertSeat(Connection tx,long source,MahjongRematchPolicy.Viewer viewer)throws SQLException {
        try (var q = tx.prepareStatement("""
                INSERT INTO aoo_hall_chengdu_rematch_reservation(source_room_id,account_id,session_id,status)
                VALUES(?,?,?,'RESERVED')
                """)) {
            q.setLong(1,source); q.setLong(2,viewer.accountId()); q.setString(3,viewer.accountSessionId());
            q.executeUpdate();
        }
    }

    record Successor(long source, long target, long owner, String operationKey, Instant expiresAt) {}

    /** Run in the authoritative Hall room-open transaction, before any join can see the new OPEN room. */
    Successor lockTargetBeforeOpen(Connection tx, String key, long actor, long newRoom) throws SQLException {
        requireTransaction(tx);
        try (var q = tx.prepareStatement("""
                SELECT source_room_id,creator_account_id,target_room_id,expires_at FROM aoo_hall_chengdu_rematch_intent
                WHERE operation_key=? FOR UPDATE
                """)) {
            q.setString(1,key);
            try (var row = q.executeQuery()) {
                if (!row.next()) return null; // ordinary room create
                long old = row.getLong(1), owner = row.getLong(2), bound = row.getLong(3);
                if (owner != actor || old == newRoom || (bound > 0 && bound != newRoom))
                    throw HallError.conflict("HALL_REMATCH_TARGET_MISMATCH", "后继房间确认不匹配");
                if (bound > 0) return new Successor(old,bound,owner,key,time(row.getTimestamp(4)));
                try (var update = tx.prepareStatement("""
                        UPDATE aoo_hall_chengdu_rematch_intent SET target_room_id=?
                        WHERE source_room_id=? AND target_room_id IS NULL
                        """)) {
                    update.setLong(1,newRoom); update.setLong(2,old);
                    if (update.executeUpdate()!=1) throw new SQLException("rematch target publication lost");
                }
                return new Successor(old,newRoom,owner,key,null);
            }
        }
    }

    /** Called only from the Saga's last durable receipt transaction, after authority and billing have confirmed. */
    void publishConfirmedTarget(Connection tx,String key,long room,Instant confirmedAt) throws SQLException {
        requireTransaction(tx);
        try(var q=tx.prepareStatement("""
                UPDATE aoo_hall_chengdu_rematch_intent SET expires_at=?
                WHERE operation_key=? AND target_room_id=? AND expires_at IS NULL
                """)) {
            q.setTimestamp(1,Timestamp.from(confirmedAt.plus(MahjongRematchPolicy.RESERVATION_WINDOW)));
            q.setString(2,key);q.setLong(3,room);q.executeUpdate();
        }
    }

    private static Instant time(Timestamp time){ return time==null?null:time.toInstant(); }

    Successor successor(Connection tx,long source) throws SQLException { return lookup(tx,source,false); }
    Successor sourceForTarget(Connection tx,long target) throws SQLException { return lookup(tx,target,true); }

    private Successor lookup(Connection tx,long room,boolean byTarget) throws SQLException {
        String field = byTarget ? "target_room_id" : "source_room_id";
        try (var q=tx.prepareStatement("""
                SELECT source_room_id,target_room_id,creator_account_id,operation_key,expires_at
                FROM aoo_hall_chengdu_rematch_intent WHERE target_room_id IS NOT NULL
                AND (
                """+field+"=?)")) {
            q.setLong(1,room);
            try(var rows=q.executeQuery()) {
                return rows.next()?new Successor(rows.getLong(1),rows.getLong(2),rows.getLong(3),rows.getString(4),time(rows.getTimestamp(5))):null;
            }
        }
    }

    record Seat(MahjongRematchPolicy.Viewer viewer,String status) {}
    Seat findSeat(Connection tx,long source,long account)throws SQLException {
        try(var q=tx.prepareStatement("""
                SELECT session_id,status FROM aoo_hall_chengdu_rematch_reservation WHERE source_room_id=? AND account_id=?
                """)){
            q.setLong(1,source);q.setLong(2,account);
            try(var row=q.executeQuery()){
                return row.next()?new Seat(new MahjongRematchPolicy.Viewer(account,row.getString(1)),row.getString(2)):null;
            }
        }
    }

    List<Seat> seats(Connection tx,long source) throws SQLException {
        try(var q=tx.prepareStatement("""
                SELECT account_id,session_id,status FROM aoo_hall_chengdu_rematch_reservation WHERE source_room_id=?
                """)) {
            q.setLong(1,source);
            try(var rows=q.executeQuery()) {
                var out = new ArrayList<Seat>();
                while(rows.next())out.add(new Seat(new MahjongRematchPolicy.Viewer(rows.getLong(1),rows.getString(2)),rows.getString(3)));
                return List.copyOf(out);
            }
        }
    }

    /** Compete under the same target room lock as ordinary Hall Join. */
    boolean step(Connection tx,long source,MahjongRematchPolicy.Viewer viewer,String from,String to) throws SQLException {
        requireTransaction(tx);
        try(var q=tx.prepareStatement("""
                UPDATE aoo_hall_chengdu_rematch_reservation SET status=?
                WHERE source_room_id=? AND account_id=? AND session_id=? AND status=?
                """)) {
            q.setString(1,to);q.setLong(2,source);q.setLong(3,viewer.accountId());q.setString(4,viewer.accountSessionId());q.setString(5,from);
            return q.executeUpdate()==1;
        }
    }

    /** A confirmed ordinary admission supersedes untouched Club reservations, not genuine/joining seats. */
    void waiveUnusedClubReservations(Connection tx,long account)throws SQLException{
        requireTransaction(tx);
        try(var q=tx.prepareStatement("""
                UPDATE aoo_hall_chengdu_rematch_reservation
                SET status='EXITED' WHERE status='RESERVED' AND account_id=?
                AND source_room_id IN(SELECT source_room_id FROM aoo_hall_chengdu_rematch_origin WHERE scope_type='CLUB')
                """)){
            q.setLong(1,account);
            q.executeUpdate();
        }
    }

    /** Never hold a JDBC lock over a Gateway/Saga RPC. */
    void lockRoom(Connection tx,long room) throws SQLException {
        if(!tryLockRoom(tx,room))throw HallError.conflict("HALL_REMATCH_ROOM_UNAVAILABLE","房间不存在");
    }

    boolean tryLockRoom(Connection tx,long room) throws SQLException {
        requireTransaction(tx);
        try (var q = tx.prepareStatement("SELECT room_id FROM aoo_hall_room WHERE room_id=? FOR UPDATE")) {
            q.setLong(1,room);
            try(var row=q.executeQuery()){return row.next();}
        }
    }

    private static void requireTransaction(Connection tx) throws SQLException {
        Objects.requireNonNull(tx);
        if(tx.getAutoCommit())throw new IllegalArgumentException("rematch mutation requires a transaction");
    }
}
