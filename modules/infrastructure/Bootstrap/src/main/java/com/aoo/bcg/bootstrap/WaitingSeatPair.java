package com.aoo.bcg.bootstrap;

import com.aoo.bcg.gamespi.*;
import com.aoo.bcg.common.authority.WaitingTableSwitchCoordinator.*;
import java.sql.*;
import java.util.*;

/**
 * Isolated Gateway stage, not an exposed command. Caller must authenticate
 * through Hall's actual join gate and hold both ordered Gateway room locks
 * (and the shared account admission lock) for staging through publication.
 * All mutations, including the caller's durable receipt, share c.
 */
final class WaitingSeatPair {
    private final JdbcGatewayGameCommandCommitter states;
    private final String node;
    private final com.fasterxml.jackson.databind.ObjectMapper json=new com.fasterxml.jackson.databind.ObjectMapper();
    WaitingSeatPair(JdbcGatewayGameCommandCommitter states,String node){this.states=states;this.node=node;}
    record Side(GameRoomHandle live,GameProvider provider){}
    record Move(GameRoomHandle source,GameRoomHandle target,int seat){}
    /** Fenced Hall gate; no charge/mutation may be executed by this port. */
    @FunctionalInterface interface HallJoinReadGate {
        void require(Connection c,long accountId,long clubId,long targetRoomId) throws SQLException,Rejected;
    }
    Move stage(Connection c, Request req, Side source,Side target, int targetSeat,
               RoomAdmissionAuthority.Admission admission,HallJoinReadGate hall)throws Exception {
        if(c.getAutoCommit())throw new IllegalStateException("switch requires shared transaction");
        if(targetSeat<0)throw new Rejected("target seat unavailable");
        long actor=req.accountId();
        for(var hand:req.source().id()<req.target().id()?List.of(source,target):List.of(target,source)){
            boolean from=hand==source;
            validate(c,from?req.source():req.target(),hand,req.clubId(),actor,from,req.source().id(),targetSeat,true);
        }
        var sourceRoom=source.live();
        var targetRoom=target.live();
        var a=sourceRoom.requireAuthoritativeSession();
        var b=targetRoom.requireAuthoritativeSession();
        var old=DepartedFirstReady.players(a);
        var wanted=DepartedFirstReady.players(b);
        if(!DepartedFirstReady.waiting(a,actor)||!DepartedFirstReady.waiting(b,actor)
                ||old.size()<2||wanted.isEmpty()||wanted.containsKey(targetSeat)||wanted.containsValue(actor))
            throw new Rejected("switch requires two waiting rooms and an available target seat");
        var actualSeat=old.entrySet().stream().filter(e->e.getValue()==actor).map(Map.Entry::getKey).findFirst()
                .orElseThrow(()->new Rejected("switch requires original seated member"));
        if(old.values().stream().filter(x->x==actor).count()!=1)throw new Rejected("ambiguous source seat");
        boolean returning=verifiedReturn(c,req,sourceRoom,targetRoom,actualSeat,targetSeat);
        // Grant checks before a native mutation or member write. The concrete Hall adapter
        // must reuse its ordinary target join checks, not a client claim or cached score.
        hall.require(c,actor,req.clubId(),targetRoom.roomId());
        var sourceDraft=DepartedFirstReady.release(source.provider(),a,sourceRoom.roomId(),sourceRoom.playVersion(),
                        actor,actualSeat,new DepartedFirstReady.Evidence(req.key(),a.stateVersion()));
        var targetDraft=target.provider().restoreAuthoritativeSession(b.authoritativeState()).orElseThrow();
        com.aoo.bcg.common.room.RoomOwnerBinding.copyVerified(b,targetDraft);
        var newSeats=new LinkedHashMap<>(wanted);
        newSeats.put(targetSeat,actor);
        try {
            if(targetDraft instanceof RoomAdmissionAuthority authority)authority.admitParticipant(actor,targetSeat,admission);
            targetDraft.execute(new GameCommandRequest("common.room.join_req",req.key(),b.stateVersion()+1,
                targetRoom.roomId(),0,targetRoom.playVersion(),Long.toString(actor),targetSeat,Map.of()));
        } catch (IllegalArgumentException|IllegalStateException|SecurityException denied) {
            throw new Rejected("target provider refused original account");
        }
        if(!DepartedFirstReady.waiting(targetDraft,actor) || !newSeats.equals(DepartedFirstReady.players(targetDraft))
                || targetDraft.stateVersion()!=b.stateVersion()+1)
            throw new Rejected("target provider did not grant exact waiting seat");
        // Waiting leave/ready must not change any unrelated ready bits or copy the actor's
        // prior ready state to the target. Fail closed on a provider with no durable evidence.
        var sourceReady = new HashSet<>(ready(a));
        sourceReady.remove(actualSeat);
        if(!sourceReady.equals(ready(sourceDraft))||!ready(b).equals(ready(targetDraft))
                ||!newSeats.equals(DepartedFirstReady.players(targetDraft)))
            throw new Rejected("native readiness or roster conflict");
        verifyNumberedTimers(source.provider(),a,sourceDraft,actor,true);
        verifyNumberedTimers(target.provider(),b,targetDraft,actor,false);
        var afterA=advance(sourceRoom,sourceDraft);
        var afterB=advance(targetRoom,targetDraft);
        for(var hand:afterA.roomId()<afterB.roomId()?List.of(afterA,afterB):List.of(afterB,afterA))
            states.stageWaitingTransferSnapshot(c,hand,hand==afterA?sourceRoom.runtimeIdentity():targetRoom.runtimeIdentity());
        try(var out=c.prepareStatement("""
            UPDATE aoo_hall_room_member SET status='LEFT',left_at=CURRENT_TIMESTAMP(3)
             WHERE room_id=? AND account_id=? AND seat_no=? AND status='JOINED' AND left_at IS NULL
            """)) {
            out.setLong(1,sourceRoom.roomId());out.setLong(2,actor);out.setInt(3,actualSeat);
            if(out.executeUpdate()!=1)throw new Rejected("source grant changed");
        }
        // Apply the same side effects as Hall's real leave, only for the actor.
        try(var ticket=c.prepareStatement("DELETE FROM aoo_hall_game_ticket WHERE room_id=? AND account_id=?")){
            ticket.setLong(1,sourceRoom.roomId());ticket.setLong(2,actor);ticket.executeUpdate();
        }
        com.aoo.bcg.lobby.RoomOnboardingStore.endSeat(c,actor,sourceRoom.roomId(),java.time.Instant.now());
        // Reuse only our own fenced operational seat. Never delete another
        // member, change an old receipt, or use an upsert that could hit either key.
        try(var put=c.prepareStatement(returning?"""
            UPDATE aoo_hall_room_member SET status='JOINED',joined_at=CURRENT_TIMESTAMP(3),left_at=NULL
             WHERE room_id=? AND account_id=? AND seat_no=? AND status='LEFT'
               AND left_at IS NOT NULL AND joined_at<=left_at
            """:"""
            INSERT INTO aoo_hall_room_member(room_id,account_id,seat_no,status,joined_at,left_at)
            VALUES(?,?,?,'JOINED',CURRENT_TIMESTAMP(3),NULL)
            """)){
            put.setLong(1,targetRoom.roomId());put.setLong(2,actor);put.setInt(3,targetSeat);
            if(put.executeUpdate()!=1)throw new Rejected("target grant changed");
        }
        for(var hand:afterA.roomId()<afterB.roomId()?List.of(afterA,afterB):List.of(afterB,afterA))
            try(var touch=c.prepareStatement("""
                UPDATE aoo_room_authority_route SET last_business_activity_at=CURRENT_TIMESTAMP(3)
                 WHERE room_id=? AND node_id=? AND fencing_token=? AND first_round_started_at IS NULL
                  AND lifecycle_state='ACTIVE' AND lease_expires_at>CURRENT_TIMESTAMP(3)
                """)){
                touch.setLong(1,hand.roomId());touch.setString(2,node);touch.setLong(3,hand.runtimeIdentity().fencingToken());
                if(touch.executeUpdate()!=1)throw new Rejected("waiting lease changed");
            }
        return new Move(afterA,afterB,targetSeat);
    }
    // Both room identities and member sets have already been locked and checked
    // against the native snapshots. Only the exact reverse of a proved commit
    // can reuse a member row. New rounds, other actors and old generations fail closed.
    private static boolean verifiedReturn(Connection c,Request move,GameRoomHandle from,
                                          GameRoomHandle to,int actualSeat,int priorSeat)throws SQLException{
        try(var q=c.prepareStatement("""
            SELECT seat_no,status,left_at FROM aoo_hall_room_member
             WHERE room_id=? AND account_id=? FOR UPDATE
            """)){
            q.setLong(1,to.roomId());q.setLong(2,move.accountId());
            try(var row=q.executeQuery()){
                if(!row.next())return false;
                if(row.getInt(1)!=priorSeat||!"LEFT".equals(row.getString(2))||row.getTimestamp(3)==null)
                    throw new Rejected("original chair is unavailable");
            }
        }
        try(var q=c.prepareStatement("""
            SELECT 1 FROM aoo_waiting_table_switch x
              JOIN aoo_waiting_table_switch_witness w ON w.operation_key=x.operation_key
             WHERE x.account_id=? AND x.club_id=? AND x.phase='COMMITTED'
               AND x.source_room_id=? AND x.source_fence=? AND x.source_version=?
               AND w.source_instance=? AND w.source_epoch=? AND w.source_play=?
               AND x.target_room_id=? AND x.target_fence=? AND x.target_version=?
               AND w.target_instance=? AND w.target_epoch=? AND w.target_play=? AND x.target_seat=?
             FOR UPDATE
            """)){
            q.setLong(1,move.accountId());q.setLong(2,move.clubId());
            bindBeforeTransfer(q,3,to);bindBeforeTransfer(q,9,from);q.setInt(15,actualSeat);
            try(var row=q.executeQuery()){
                if(!row.next()||row.next())throw new Rejected("no unique prior waiting transfer");
            }
        }
        return true;
    }
    private static void bindBeforeTransfer(PreparedStatement q,int first,GameRoomHandle room)throws SQLException{
        var id=room.runtimeIdentity();
        q.setLong(first,room.roomId());q.setLong(first+1,id.fencingToken());
        q.setLong(first+2,id.stateVersion()-1);
        q.setString(first+3,id.roomInstanceId());q.setLong(first+4,id.lifecycleEpoch());
        q.setString(first+5,room.playVersion());
    }
    private long validate(Connection c,Room req,Side side,long club,long actor,boolean source,long sourceRoomId,int targetSeat,boolean locking) throws Exception {
        var room=side.live();
        var identity=room.runtimeIdentity();var provider=side.provider().descriptor();
        if(identity==null||room.roomId()!=req.id()||identity.fencingToken()!=req.fence()||identity.stateVersion()!=req.stateVersion()
                ||provider.gameId()!=room.gameId()||!provider.version().equals(room.playVersion()))
            throw new Rejected("stale waiting room identity");
        if(Set.of("chengdu2999","quanguo2998","quanguo2997").contains(provider.code())
                ||room.requireAuthoritativeSession() instanceof CarryBillingEffectSource)
            throw new Rejected("spectator or carry provider not supported in waiting switch");
        long owner;
        try(var q=c.prepareStatement("""
          SELECT h.owner_account_id,x.state_version,x.state_payload FROM aoo_hall_room h JOIN aoo_room_authority_route r ON r.room_id=h.room_id
            AND r.play_version=h.play_version AND r.game_id=h.game_id
            JOIN aoo_room_runtime_identity_authority a ON a.room_id=r.room_id AND a.fencing_token=r.fencing_token
            JOIN aoo_room_snapshot x ON x.room_id=r.room_id AND x.fencing_token=r.fencing_token
               AND x.game_id=h.game_id AND x.play_version=h.play_version AND x.release_id=h.release_id
               AND x.state_version=a.state_version AND x.last_event_sequence=x.state_version
          WHERE h.room_id=? AND h.club_id=? AND h.scope_type='CLUB' AND h.state='OPEN'
            AND r.node_id=? AND r.fencing_token=? AND r.lifecycle_state='ACTIVE' AND r.first_round_started_at IS NULL
            AND r.lease_expires_at>CURRENT_TIMESTAMP(3) AND a.lifecycle_state='ACTIVE'
            AND a.room_instance_id=? AND a.lifecycle_epoch=? AND a.state_version=?
          """+(locking?" FOR UPDATE":""))){
            q.setLong(1,room.roomId());q.setLong(2,club);q.setString(3,node);q.setLong(4,req.fence());
            q.setString(5,identity.roomInstanceId());q.setLong(6,identity.lifecycleEpoch());q.setLong(7,req.stateVersion());
            try(var r=q.executeQuery()){
                if(!r.next())throw new Rejected("waiting authority or club changed");
                owner=r.getLong(1);
                // CLUB was verified above. Its creator has no special seat privileges.
                var stored=json.readTree(r.getString(3));
                var current=json.readTree(json.writeValueAsBytes(NextRoundReadinessStore.stripProviderMarkers(
                        room.requireAuthoritativeSession().authoritativeState())));
                if(r.getLong(2)!=identity.stateVersion()||(!stored.equals(current)
                        &&!(source&&DepartedFirstReady.numbered(side.provider())
                        &&DepartedFirstReady.waiting(room.requireAuthoritativeSession(),actor)
                        &&onlyOwnPresence(stored,current,actor))))
                    throw new Rejected("native snapshot not the durable room revision");
            }
        }
        var members=new HashMap<Integer,Long>();
        try(var q=c.prepareStatement("""
             SELECT account_id,seat_no,status,left_at FROM aoo_hall_room_member WHERE room_id=? ORDER BY seat_no
             """+(locking?" FOR UPDATE":""))){
            q.setLong(1,room.roomId());
            try(var r=q.executeQuery()){
                while(r.next()){
                    String status=r.getString(3);
                    boolean ownLeft=!source&&"LEFT".equals(status)&&r.getInt(2)==targetSeat
                            &&r.getLong(1)==actor&&r.getTimestamp(4)!=null;
                    if("JOINING".equals(status)||!source&&!ownLeft&&!"JOINED".equals(status)
                            &&(r.getInt(2)==targetSeat||r.getLong(1)==actor))
                        throw new Rejected("another admission or prior seat is present");
                    if("JOINED".equals(status)){
                        if(r.getTimestamp(4)!=null||members.put(r.getInt(2),r.getLong(1))!=null)
                            throw new Rejected("invalid Hall seat");
                    }
                }
            }
        }
        if(!members.equals(DepartedFirstReady.players(room.requireAuthoritativeSession())))
            throw new Rejected("durable and native seats differ");
        // An unrelated active seat elsewhere is not something a switch may repair.
        try(var q=c.prepareStatement("""
            SELECT m.room_id FROM aoo_hall_room_member m JOIN aoo_hall_room h ON h.room_id=m.room_id
             WHERE m.account_id=? AND h.state IN('OPEN','PLAYING') AND m.status IN('JOINED','JOINING')
             ORDER BY m.room_id
            """+(locking?" FOR UPDATE":""))){
            q.setLong(1,actor);
            try(var r=q.executeQuery()){
                int count=0;
                while(r.next()){
                    if(r.getLong(1)!=sourceRoomId)throw new Rejected("unexpected other active seat");
                    count++;
                }
                if(count!=1)throw new Rejected("original active seat not found");
                // Caller supplies a shared account admission lock across every active route.
            }
        }
        return owner;
    }
    // Rejoining may persist the old offline stamp just before the actor's
    // new socket clears it. Only a departing member's own presence can
    // differ without advancing the gameplay revision. Never edit either view.
    private static boolean onlyOwnPresence(com.fasterxml.jackson.databind.JsonNode stored,
                                           com.fasterxml.jackson.databind.JsonNode live,long actor){
        var previous=stored.deepCopy();
        var current=live.deepCopy();
        String account=Long.toString(actor);
        return stripOwnPresence(previous,account) && stripOwnPresence(current,account)
                && previous.equals(current);
    }
    private static boolean stripOwnPresence(com.fasterxml.jackson.databind.JsonNode state,String account){
        var raw=state.path("mahjongAuthority").path("referenceOfflineSince");
        if(!(raw instanceof com.fasterxml.jackson.databind.node.ObjectNode timers))return false;
        var stamp=timers.remove(account);
        return stamp==null || stamp.isIntegralNumber() && stamp.canConvertToLong() && stamp.longValue()>0;
    }
    private void verifyNumberedTimers(GameProvider provider,AuthoritativeGameSession before,
                                        AuthoritativeGameSession after,long actor,boolean departure){
        if(!DepartedFirstReady.numbered(provider))return;
        var old=json.valueToTree(before.authoritativeState()).path("mahjongAuthority").path("referenceOfflineSince");
        var next=json.valueToTree(after.authoritativeState()).path("mahjongAuthority").path("referenceOfflineSince");
        if(!(old instanceof com.fasterxml.jackson.databind.node.ObjectNode timers)||!next.isObject())
            throw new Rejected("missing waiting presence evidence");
        if(departure)timers.remove(Long.toString(actor));
        if(!timers.equals(next))throw new Rejected("waiting presence changed");
    }
    record EligibleSource(long roomId,int seatNo,long clubId){}
    EligibleSource readSource(Connection c,Side side,long actor,long club)throws Exception{
        var h=side.live();
        var id=h.runtimeIdentity();
        if(id==null)throw new Rejected("no room identity");
        long owner=validate(c,new Room(h.roomId(),id.fencingToken(),id.stateVersion(),true),
                            side,club,actor,true,h.roomId(),-1,false);
        var session=h.requireAuthoritativeSession();
        var roster=DepartedFirstReady.players(session);
        var rawOwner=session.authoritativeState().get("ownerId");
        if(owner<=0||!(rawOwner instanceof Number n)||n.longValue()!=owner
                ||roster.size()<2||!DepartedFirstReady.waiting(session,actor)
                ||roster.values().stream().filter(x->x==actor).count()!=1)
            throw new Rejected("unconfirmed source seat or native owner");
        ready(session);
        int seat=roster.entrySet().stream().filter(e->e.getValue()==actor).findFirst().orElseThrow().getKey();
        if(seat<0||seat>=4)throw new Rejected("invalid source seat");
        // A revoked/absent club member is not shown as eligible.
        try(var q=c.prepareStatement("SELECT 1 FROM aoo_club_member WHERE club_id=? AND player_id=? AND member_status='ACTIVE'")){
            q.setLong(1,club);q.setLong(2,actor);
            try(var r=q.executeQuery()){if(!r.next())throw new Rejected("source member not active");}
        }
        return new EligibleSource(h.roomId(),seat,club);
    }
    private static Set<Integer> ready(AuthoritativeGameSession s) {
        var state=s.authoritativeState();
        Object flags=state.get("readySeats");
        if(flags==null&&state.get("mahjongAuthority") instanceof Map<?,?> m)flags=m.get("readySeats");
        if(!(flags instanceof Collection<?> list))throw new Rejected("no frozen native ready proof");
        var seats=new HashSet<Integer>();for(var o:list){
            if(!(o instanceof Integer || o instanceof Long)||((Number)o).longValue()<0||((Number)o).longValue()>Integer.MAX_VALUE||!seats.add(((Number)o).intValue()))throw new Rejected("invalid ready proof");
        }
        return seats;
    }
    private static GameRoomHandle advance(GameRoomHandle old,AuthoritativeGameSession draft){
        var id=old.runtimeIdentity();
        return new GameRoomHandle(old.roomId(),old.gameId(),old.playVersion(),draft,old.compatibilityOrigin(),
                old.snapshotMetadataSource(),new RoomRuntimeIdentity(id.roomInstanceId(),id.lifecycleEpoch(),id.fencingToken(),draft.stateVersion()));
    }
}
