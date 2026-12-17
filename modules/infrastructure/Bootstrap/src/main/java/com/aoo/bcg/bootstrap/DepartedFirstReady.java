package com.aoo.bcg.bootstrap;
import com.aoo.bcg.gamespi.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.*;
import java.util.*;

/** Fenced private proof; not a WS operation, client flag, or auto-ready policy. */
final class DepartedFirstReady {
    static final String OP="authority.first_seat_ready_reset";
    static final String RELEASE="authority.waiting_departed_seat_release";
    record Evidence(String leaveRequest,long leftAtVersion,boolean explicitWaitingExit) {
        Evidence(String leaveRequest,long leftAtVersion){this(leaveRequest,leftAtVersion,false);}
    }
    private DepartedFirstReady() {}

    static boolean numbered(GameProvider provider){
        return ChengduMahjongIdentity.find(provider.descriptor())
                .filter(ChengduMahjongIdentity.NUMBERED::equals).isPresent();
    }
    static boolean supports(GameProvider provider){
        return supports(provider.descriptor().code())||numbered(provider);
    }
    static boolean permits(GameProvider provider,Evidence proof){
        return proof!=null&&(!numbered(provider)||proof.explicitWaitingExit());
    }
    static boolean supports(String code){return "chengdu1001".equals(code);}

    static Evidence find(Connection db,ObjectMapper json,RoomRuntimeIdentity id,long room,long account,int oldSeat,int newSeat)throws Exception {
        return find(db,json,id,room,account,oldSeat,account,newSeat,false);
    }

    static Evidence find(Connection db,ObjectMapper json,RoomRuntimeIdentity id,long room,long departed,int oldSeat,
                         long claimant,int newSeat,boolean releasing)throws Exception {
        return find(db,json,id,room,departed,oldSeat,claimant,newSeat,releasing,false);
    }

    static Evidence find(Connection db,ObjectMapper json,RoomRuntimeIdentity id,long room,long departed,int oldSeat,
                         long claimant,int newSeat,boolean releasing,boolean currentlyJoined)throws Exception {
        // Require the appropriate Hall seat (reservation or ordinary ready sender), and an actual committed exit.
        // The existing internal receipt alone binds instance, epoch, fence and old seat. Prior unbound receipts do not qualify.
        try(var q=db.prepareStatement("""
            SELECT a.idempotency_key,a.operation,a.response_json FROM aoo_hall_idempotency a
              JOIN aoo_hall_room_member m ON m.room_id=? AND m.account_id=? AND m.status=? AND m.seat_no=?
              JOIN aoo_hall_room h ON h.room_id=m.room_id AND h.state='OPEN'
              LEFT JOIN aoo_hall_room_member prior ON prior.room_id=h.room_id AND prior.account_id=a.account_id
                                       AND prior.account_id<>m.account_id
            WHERE a.account_id=? AND a.created_at>=h.created_at AND (?=1 OR a.created_at<=m.joined_at)
              AND (?=0 OR ((h.scope_type='CLUB' OR h.owner_account_id<>a.account_id) AND (prior.account_id IS NULL OR prior.status='LEFT')))
              AND a.operation IN('JOIN','LEAVE')
              AND JSON_UNQUOTE(JSON_EXTRACT(a.response_json,'$.roomId'))=?
              AND JSON_UNQUOTE(JSON_EXTRACT(a.response_json,'$.accountId'))=?
            ORDER BY a.created_at DESC, CASE WHEN a.operation='JOIN' THEN 0 ELSE 1 END
            LIMIT 1 FOR UPDATE
            """)){
            q.setLong(1,room);q.setLong(2,claimant);q.setString(3,currentlyJoined?"JOINED":"JOINING");q.setInt(4,newSeat);
            q.setLong(5,departed);q.setBoolean(6,currentlyJoined);q.setBoolean(7,releasing);
            q.setString(8,Long.toString(room));q.setString(9,Long.toString(departed));
            try(var row=q.executeQuery()){
                if(!row.next()||!"LEAVE".equals(row.getString(2)))return null;
                var key=row.getString(1);var r=json.readTree(row.getString(3));
                var x=r.path("_authorityDeparture");
                if(!"LEFT".equals(r.path("status").asText())||!id.roomInstanceId().equals(x.path("instance").asText())
                       ||!Long.toString(id.lifecycleEpoch()).equals(x.path("epoch").asText())
                       ||!Integer.toString(oldSeat).equals(x.path("seat").asText())
                       ||!key.equals(x.path("request").asText()))return null;
                String version=x.path("version").asText();
                if(!version.matches("0|[1-9][0-9]{0,18}"))return null;
                final long retired;
                try{retired=Long.parseLong(version);}catch(NumberFormatException malformed){
                    // Invalid identity/version evidence cannot authorize retirement of a seat.
                    return null;
                }
                boolean explicit=r.path("_explicitWaitingExit").isBoolean()&&r.path("_explicitWaitingExit").booleanValue();
                String originalFence=x.path("fence").asText();
                if(!Long.toString(id.fencingToken()).equals(originalFence)){
                    // This is proof of a completed departure, never a command under the
                    // retired fence. Only the same returning seat may shed its readiness.
                    if(!explicit||releasing||currentlyJoined||claimant!=departed||oldSeat!=newSeat
                            ||retired!=id.stateVersion()||!priorFence(originalFence,id.fencingToken())
                            ||!recoveredNumberedSeat(db,room,id))return null;
                }
                return retired<=id.stateVersion()?new Evidence(key,retired,explicit):null;
            }
        }
    }

    private static boolean priorFence(String original,long current){
        if(!original.matches("[1-9][0-9]{0,18}"))return false;
        try{return Long.parseLong(original)<current;}
        catch(NumberFormatException invalid){return false;}
    }

    // The ordinary persistDepartedWaitingSeat transaction repeats this check, CASes
    // the current identity, and verifies the actual billing recovery proof before commit.
    private static boolean recoveredNumberedSeat(Connection db,long room,RoomRuntimeIdentity id)throws SQLException{
        try(var q=db.prepareStatement("""
                SELECT 1 FROM aoo_room_runtime_identity_authority i
                  JOIN aoo_room_authority_route a ON a.room_id=i.room_id AND a.fencing_token=i.fencing_token
                  JOIN aoo_room_snapshot s ON s.room_id=i.room_id AND s.fencing_token=i.fencing_token
                       AND s.game_id=a.game_id AND s.play_version=a.play_version
                       AND s.state_version=i.state_version AND s.last_event_sequence=i.state_version
                 WHERE i.room_id=? AND i.room_instance_id=? AND i.lifecycle_epoch=?
                   AND i.fencing_token=? AND i.state_version=? AND i.lifecycle_state='ACTIVE'
                   AND i.recovery_commit_proof IS NOT NULL AND a.lifecycle_state='ACTIVE'
                   AND a.first_round_started_at IS NULL AND a.lease_expires_at>CURRENT_TIMESTAMP(3)
                   AND a.game_id=? AND a.play_version=?
                """)){
            q.setLong(1,room);q.setString(2,id.roomInstanceId());q.setLong(3,id.lifecycleEpoch());
            q.setLong(4,id.fencingToken());q.setLong(5,id.stateVersion());
            q.setInt(6,ChengduMahjongIdentity.NUMBERED.gameId());
            q.setString(7,ChengduMahjongIdentity.NUMBERED.playVersion());
            try(var row=q.executeQuery()){return row.next();}
        }
    }

    static boolean waiting(AuthoritativeGameSession session,long actor) {
        var view=session.viewFor(actor);
        return session instanceof RoomLifecycleAuthority lifecycle && !lifecycle.isTerminal() && view.get("roundNo") instanceof Number round && round.longValue()==0
                && Set.of("WAITING","LOBBY").contains(view.get("phase"))
                && !Boolean.TRUE.equals(view.get("started")) && !Boolean.TRUE.equals(view.get("cardsDealt"));
    }

    static Map<Integer,Long> players(AuthoritativeGameSession session) {
        if(!(session.authoritativeState().get("players") instanceof Map<?,?> nativeSeats))return Map.of();
        Map<Integer,Long> out=new LinkedHashMap<>();
        for(var e:nativeSeats.entrySet()){
            try{out.put(Integer.parseInt(String.valueOf(e.getKey())),Long.parseLong(String.valueOf(e.getValue())));}
            catch(NumberFormatException unrecognized){
                // Invalid identity in the native snapshot invalidates the entire seat proof.
                return Map.of();
            }
        }
        return Map.copyOf(out);
    }

    /** The providers' own non-owner pre-deal leave clears every seat-bound flag, not only readiness. */
    static AuthoritativeGameSession release(GameProvider provider,AuthoritativeGameSession old,long room,String v,
                                             long departed,int oldSeat,Evidence proof) {
        if(!waiting(old,departed))throw new IllegalStateException("waiting seat proof no longer applies");
        var opponents=new LinkedHashMap<>(players(old));
        if(!Objects.equals(opponents.remove(oldSeat),departed)||opponents.isEmpty())
            throw new IllegalStateException("waiting seat no longer belongs to departed member");
        var detached=provider.restoreAuthoritativeSession(old.authoritativeState()).orElseThrow();
        com.aoo.bcg.common.room.RoomOwnerBinding.copyVerified(old,detached);
        detached.execute(new GameCommandRequest("common.room.leave_req",proof.leaveRequest(),old.stateVersion()+1,
                room,0,v,Long.toString(departed),oldSeat,Map.of()));
        if(!waiting(detached,departed)||!opponents.equals(players(detached))||detached.stateVersion()!=old.stateVersion()+1)
            throw new IllegalStateException("release would alter unrelated native room state");
        return detached;
    }

    static AuthoritativeGameSession omitDepartedReadiness(GameProvider provider,AuthoritativeGameSession old,
                                                          long actor,Set<Integer> withdrawn) {
        if(!(old instanceof WaitingSeatAuthority seatsWithOpening) || !seatsWithOpening.usesFrozenWaitingRoster()||!waiting(old,actor)||withdrawn.isEmpty())
            throw new IllegalStateException("ROOM_WAITING_FOR_PLAYERS");
        var draft=new LinkedHashMap<>(old.authoritativeState());
        if(!(draft.get("readySeats") instanceof Collection<?> seats))throw new IllegalStateException("ROOM_WAITING_FOR_PLAYERS");
        var updated=new ArrayList<Object>(seats);
        if(!updated.removeIf(v->v instanceof Number seat&&withdrawn.contains(seat.intValue())))
            throw new IllegalStateException("ROOM_WAITING_FOR_PLAYERS");
        draft.put("readySeats",List.copyOf(updated));
        // Native Ready owns the only visible version change. This private staged copy is not published.
        var session=provider.restoreAuthoritativeSession(draft).orElseThrow();
        com.aoo.bcg.common.room.RoomOwnerBinding.copyVerified(old,session);
        if(!waiting(session,actor)||session.stateVersion()!=old.stateVersion()||!players(old).equals(players(session)))
            throw new IllegalStateException("ROOM_WAITING_FOR_PLAYERS");
        return session;
    }

    static Optional<AuthoritativeGameSession> draft(GameProvider provider,AuthoritativeGameSession old,int seat,long actor) {
        String code=provider.descriptor().code();
        if((!(old instanceof WaitingSeatAuthority roster && roster.usesFrozenWaitingRoster()) && !supports(provider)) || !waiting(old,actor))return Optional.empty();
        var full=new LinkedHashMap<>(old.authoritativeState());
        var nativeRoom=full;
        if("chengdu1001".equals(code)||numbered(provider)){
            if(!(full.get("mahjongAuthority") instanceof Map<?,?> nativeMap))return Optional.empty();
            nativeRoom=new LinkedHashMap<>();
            for(var e:nativeMap.entrySet()){
                if(!(e.getKey() instanceof String label))return Optional.empty();
                nativeRoom.put(label,e.getValue());
            }
            full.put("mahjongAuthority",nativeRoom);
        }
        if(!(nativeRoom.get("readySeats") instanceof Collection<?> seats))return Optional.empty();
        var after=new ArrayList<Object>(seats);
        if(!after.removeIf(x->Integer.toString(seat).equals(String.valueOf(x))))return Optional.empty();
        nativeRoom.put("readySeats",List.copyOf(after));
        if(!(nativeRoom.get("stateVersion") instanceof Number version))return Optional.empty();
        nativeRoom.put("stateVersion",Math.addExact(version.longValue(),1L));
        full.put("stateVersion",Math.addExact(old.stateVersion(),1L));
        var reset=provider.restoreAuthoritativeSession(full).orElseThrow();
        com.aoo.bcg.common.room.RoomOwnerBinding.copyVerified(old,reset);
        if(reset.stateVersion()!=old.stateVersion()+1||!Objects.equals(reset.authoritativeState().get("players"),old.authoritativeState().get("players")))
            throw new IllegalStateException("fresh seat draft identity conflict");
        return Optional.of(reset);
    }
}
