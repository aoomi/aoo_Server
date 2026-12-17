package com.aoo.bcg.lobby;

import com.aoo.bcg.hall.http.HallError;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Runs inside the existing Hall next-seat transaction, after the real target room is locked. */
final class ChengduRematchAdmission {
    private static final ChengduRematchLeaseStore LEASES = new ChengduRematchLeaseStore();

    static String joinKey(long source,long actor){return "chengdu-rematch-join:"+source+':'+actor;}

    static Map<String,Object> matchingJoinReceipt(Map<String,Object> prior,long actor,long target){
        if(!Long.toString(actor).equals(String.valueOf(prior.get("accountId")))
                || !Long.toString(target).equals(String.valueOf(prior.get("roomId"))))
            throw HallError.conflict("HALL_IDEMPOTENCY_CONFLICT","入房回执与所选桌不匹配");
        return prior;
    }

    /** A lost response can leave a committed Hall seat while the reservation is still JOINING. */
    static Map<String,Object> committedJoin(Connection tx,com.fasterxml.jackson.databind.ObjectMapper json,
            long source,long target,ChengduRematchPolicy.Viewer actor,String key)throws Exception {
        long account=actor.accountId();
        if(!joinKey(source,account).equals(key))throw mismatch();
        var next=LEASES.successor(tx,source);
        var seat=LEASES.findSeat(tx,source,account);
        if(next==null || next.target()!=target || next.expiresAt()==null || next.owner()==account
                || seat==null || !actor.equals(seat.viewer()) || !Set.of("JOINING","JOINED").contains(seat.status()))
            throw mismatch();
        var receipt=JdbcLobbyRepository.readIdempotent(tx,json,account,key,"JOIN");
        if(receipt==null){
            if("JOINED".equals(seat.status()))throw mismatch();
            return null;
        }
        matchingJoinReceipt(receipt,account,target);
        if(!(receipt.get("seatNo") instanceof Integer number) || number<0 || number>3)throw mismatch();
        try(var q=tx.prepareStatement("""
                SELECT 1 FROM aoo_hall_room_member m JOIN aoo_hall_room h ON h.room_id=m.room_id
                JOIN aoo_hall_idempotency d ON d.account_id=m.account_id AND d.idempotency_key=?
                WHERE m.room_id=? AND m.account_id=? AND m.seat_no=? AND m.status='JOINED'
                  AND m.left_at IS NULL AND m.joined_at<=d.created_at
                  AND h.state IN ('OPEN','PLAYING') AND h.game_id=? AND h.play_version=?
                """)){
            q.setString(1,key);q.setLong(2,target);q.setLong(3,account);q.setInt(4,number);
            q.setObject(5,receipt.get("gameId"));q.setObject(6,receipt.get("playVersion"));
            try(var row=q.executeQuery()){if(!row.next())throw mismatch();}
        }
        return receipt;
    }

    private static HallError mismatch(){
        return HallError.conflict("HALL_REMATCH_JOIN_MISMATCH","续开入席回执与原会话或当前座位不符");
    }

    static void guard(Connection tx,long target,long actor,String operationKey,boolean internalContinuation,
                      boolean clubTarget,int capacity,Instant now) throws SQLException {
        var successor=LEASES.sourceForTarget(tx,target);
        if(successor==null)return;
        if(successor.expiresAt()==null)
            throw HallError.conflict("HALL_REMATCH_PENDING","新房间等待权威开房确认");
        if(capacity<2 || capacity>4)throw HallError.conflict("HALL_REMATCH_ROOM_UNAVAILABLE","新房间席位配置未确认");
        Set<Long> occupied=new HashSet<>();
        try(var q=tx.prepareStatement("""
                SELECT account_id,status FROM aoo_hall_room_member WHERE room_id=? AND status IN('JOINING','JOINED')
                """)) {
            q.setLong(1,target);
            try(var rows=q.executeQuery()){
                while(rows.next()){
                    long member=rows.getLong(1);
                    if(member==actor && "JOINED".equals(rows.getString(2)))return; // preserve a real reconnect
                    occupied.add(member);
                }
            }
        }
        boolean alreadyJoining=occupied.contains(actor);
        Set<Long> actualHolds=clubTarget?ChengduClubTerminalSeat.holders(tx,target):Set.of();
        Set<Long> otherHeld=new HashSet<>(actualHolds);
        otherHeld.removeAll(occupied);otherHeld.remove(actor);

        boolean ownsClaim=false;
        ChengduRematchPolicy.Viewer ordinaryChoice=null;
        for(var seat:LEASES.seats(tx,successor.source())){
            long holder=seat.viewer().accountId();
            if(holder!=actor && occupied.contains(holder))continue;
            boolean holding="JOINING".equals(seat.status())
                    || ("RESERVED".equals(seat.status()) && (actualHolds.contains(holder) || now.isBefore(successor.expiresAt())));
            if(!holding)continue;
            if(holder==actor){
                ownsClaim=internalContinuation && "JOINING".equals(seat.status())
                        && joinKey(successor.source(),actor).equals(operationKey);
                if(!ownsClaim){
                    if(clubTarget && !internalContinuation && "RESERVED".equals(seat.status())){
                        ordinaryChoice=seat.viewer();
                    }else if(clubTarget && !internalContinuation){
                        throw HallError.conflict("HALL_REMATCH_JOIN_IN_PROGRESS","该桌正在确认入房，请稍后重试");
                    }else{
                        throw HallError.conflict("HALL_REMATCH_ACCEPT_REQUIRED","请从原总结算点继续游戏");
                    }
                }
            }else otherHeld.add(holder);
        }
        int otherOccupied=occupied.size()-(alreadyJoining?1:0);
        if(otherOccupied>=capacity)
            throw HallError.conflict("HALL_ROOM_FULL","房间人数已满");
        if(otherOccupied+otherHeld.size()>=capacity){
            if(!actualHolds.isEmpty())throw HallError.conflict("HALL_ROOM_FULL","房间已满");
            throw HallError.conflict("HALL_REMATCH_SEATS_HELD","该桌座位暂留给已结算玩家");
        }
        if(internalContinuation&&!ownsClaim)throw HallError.conflict("HALL_REMATCH_SEAT_UNAVAILABLE","未确认续开预留座位");
        // An authenticated ordinary Club join opted into this exact desk. Only give up its own
        // soft claim, under the same locked room and transaction as the Hall seat reservation.
        if(ordinaryChoice!=null && !actualHolds.contains(actor) && !LEASES.step(tx,successor.source(),ordinaryChoice,"RESERVED","EXITED"))
            throw HallError.conflict("HALL_REMATCH_JOIN_IN_PROGRESS","该桌正在确认入房，请稍后重试");
    }
}
