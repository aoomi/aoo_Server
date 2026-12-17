package com.aoo.bcg.bootstrap;

import com.aoo.bcg.common.authority.JdbcWaitingTableSwitchJournal;
import com.aoo.bcg.common.authority.JdbcWaitingTableSwitchJournal.Intent;
import com.aoo.bcg.common.authority.WaitingTableSwitchCoordinator.*;
import static com.aoo.bcg.common.authority.WaitingTableSwitchCoordinator.storageKey;
import com.aoo.bcg.gateway.*;
import com.aoo.bcg.gamespi.*;
import com.aoo.bcg.lobby.WaitingSwitchHallGate;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.type.TypeReference;
import java.sql.*;
import java.util.*;
import java.util.function.*;
import javax.sql.DataSource;

/** Authority-side composition. No live routes: only Hall's trusted internal adapter may invoke it. */
final class WaitingSwitchGateway {
    private final DataSource db;
    private final JdbcWaitingTableSwitchJournal receipts;
    private final RuntimeGameRoomRegistry rooms;
    private final WaitingSeatPair seats;
    private final Function<GameRoomHandle,GameProvider> provider;
    private final LongFunction<Object> authorityRoomLock;
    private final ObjectMapper json;
    private final String node;
    private final Publication publish;
    // One-process retry if the notifier threw after both runtime handles were
    // installed. A dead process disconnects clients; cold restore serves state.
    private final Set<String> noticeRetry = Collections.synchronizedSet(new LinkedHashSet<>());
    @FunctionalInterface interface Publication {
        void pair(String operation,GameRoomHandle source,GameRoomHandle target);
        default void retireSource(long room,long actor){}
    }
    enum Handoff {NOT_FOUND,PENDING,REJECTED,CANCELLED,READY,RECONCILING,SUPERSEDED}
    record Status(Handoff state, Long targetRoomId,Integer targetSeat){}
    private record Mark(String instance,long epoch,String version) {}
    private record Frozen(long room, Mark mark, long fence,long revision,long release,
                          boolean owned,Map<String,Object> state) {}
    private record World(Frozen source,Frozen target,boolean stillTarget,boolean exactRevisions) {}
    private record Witness(Mark source,Mark target) {}
    WaitingSwitchGateway(DataSource db,RuntimeGameRoomRegistry rooms,JdbcGatewayGameCommandCommitter stateWriter,
                         Function<GameRoomHandle,GameProvider> provider,LongFunction<Object> authorityRoomLock,
                         String localNode,ObjectMapper json,Publication publish){
        this.db=db;this.rooms=rooms;this.receipts=new JdbcWaitingTableSwitchJournal(db);
        this.seats=new WaitingSeatPair(stateWriter,localNode);
        this.provider=provider;this.authorityRoomLock=authorityRoomLock;
        this.node=localNode;this.json=json;this.publish=publish;
    }
    /** Hall validates a real Principal upstream, then no public body may supply authenticatedActor. */
    Status execute(Intent intent,RoomAdmissionAuthority.Admission trustedAdmission){
        return execute(intent,trustedAdmission,true);
    }
    Status execute(Intent intent,RoomAdmissionAuthority.Admission trustedAdmission,boolean allowNew){
        return ordered(intent,()->{
            var lookup=receipts.status(intent);
            if(lookup!=null&&lookup.sealed())return new Status(Handoff.CANCELLED,null,null);
            var already=lookup==null?null:lookup.receipt();
            if(already==null&&!allowNew)throw new RoomAuthorityBusinessError(409,"SWITCH_DISABLED","waiting switch accepts existing operations only");
            if(already!=null&&already.phase()==Phase.ABORTED)return statusInside(intent);
            if(already==null||already.phase()!=Phase.COMMITTED){
                try {
                    Request cmd=already!=null?already.request():freeze(intent);
                    receipts.executeAtomic(cmd,(c,r)->{
                        var a=rooms.requireRuntime(r.source().id());
                        var b=rooms.requireRuntime(r.target().id());
                        var selected=vacant(c,b,r.accountId());
                        var move=seats.stage(c,r,new WaitingSeatPair.Side(a,provider.apply(a)),
                                        new WaitingSeatPair.Side(b,provider.apply(b)),selected,trustedAdmission,
                            (tx,actor,club,target)->WaitingSwitchHallGate.require(tx,actor,club,target,provider.apply(b).descriptor().code(),json));
                        writeWitness(c,storageKey(r.accountId(),r.deviceBinding(),r.key()),new Witness(mark(move.source()),mark(move.target())));
                        return move.seat();
                    });
                }catch(Rejected denial){
                    var known=receipts.status(intent);
                    if(known==null)return new Status(Handoff.REJECTED,null,null);
                    if(known.sealed())return new Status(Handoff.CANCELLED,null,null);
                    if(known.receipt().phase()!=Phase.ABORTED)throw denial;
                    return new Status(Handoff.REJECTED,null,null);
                }
            }
            // At this point the business decision is final. A crash here (or in the
            // callback) leaves a durable receipt; never repeat or compensate the move.
            return reconcileInside(intent);
        });
    }

    WaitingSeatPair.EligibleSource currentSource(long actor,long roomId){
        return RoomOrderedExecutor.global().execute(roomId,()->{
            synchronized(authorityRoomLock.apply(roomId)){
                try(var c=db.getConnection()){
                    c.setReadOnly(true);c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);c.setAutoCommit(false);
                    try{
                        final GameRoomHandle h;
                        try{h=rooms.requireRuntime(roomId);}
                        catch(IllegalArgumentException absent){
                            // No runtime means no grant. Intentionally leave source eligibility unproven
                            // until recovery installs a room with a current authority identity.
                            return null;
                        }
                        try(var q=c.prepareStatement("SELECT club_id FROM aoo_hall_room WHERE room_id=? AND scope_type='CLUB' AND state='OPEN'")){
                            q.setLong(1,roomId);
                            try(var r=q.executeQuery()){
                                if(!r.next()||r.getLong(1)<=0)return null;
                                return seats.readSource(c,new WaitingSeatPair.Side(h,provider.apply(h)),actor,r.getLong(1));
                            }
                        }
                    }catch(Rejected no){return null;}
                    finally{c.rollback();}
                }
            }
        });
    }

    /** Read-only status: no lock insertion, stages, cache writes, or broadcast. */
    Status status(Intent intent){
        var r=receipts.status(intent);
        if(r==null)return new Status(Handoff.NOT_FOUND,null,null);
        if(r.sealed())return new Status(Handoff.CANCELLED,null,null);
        if(r.receipt().phase()==Phase.ABORTED)return new Status(Handoff.REJECTED,null,null);
        if(r.receipt().phase()==Phase.PENDING)return new Status(Handoff.PENDING,null,null);
        return ordered(intent,()->statusInside(intent));
    }
    Status cancel(Intent intent,boolean allowUnseen){
        var r=receipts.seal(intent,allowUnseen);
        if(r==null)throw new RoomAuthorityBusinessError(409,"SWITCH_DISABLED","no recorded operation to close in drain");
        if(r.sealed())return new Status(Handoff.CANCELLED,null,null);
        if(r.receipt().phase()==Phase.ABORTED)return new Status(Handoff.REJECTED,null,null);
        return reconcile(intent); // already COMMITTED; never changes seats or finance
    }

    /** Called by current-node recovery/coordinator after a transient publication failure. */
    Status reconcile(Intent intent){return ordered(intent,()->reconcileInside(intent));}

    private Status reconcileInside(Intent intent)throws Exception{
        var r=receipts.status(intent);
        if(r==null||r.sealed()||r.receipt().phase()!=Phase.COMMITTED)return statusInside(intent);
        var receipt=r.receipt();
        World world=readWorld(receipt);
        if(world==null||!world.stillTarget())return new Status(Handoff.SUPERSEDED,null,null);
        GameRoomHandle a,b;
        try {a=rooms.requireRuntime(intent.from());b=rooms.requireRuntime(intent.to());}
        catch(IllegalArgumentException absent){return new Status(Handoff.RECONCILING,null,null);}
        var aa=forward(a,world.source());
        var bb=forward(b,world.target());
        if(aa==null||bb==null)return new Status(Handoff.RECONCILING,null,null);
        boolean published=rooms.publishCommittedPair(a,aa,b,bb);
        if(world.exactRevisions()&&(published||noticeRetry.contains(intent.key()))){
            try{
                publish.retireSource(intent.from(),intent.actor());
                publish.pair(intent.key(),aa,bb);
                noticeRetry.remove(intent.key());
            }catch(RuntimeException delivery){
                synchronized(noticeRetry){
                    noticeRetry.add(intent.key());
                    if(noticeRetry.size()>256)noticeRetry.remove(noticeRetry.iterator().next());
                }
                // Commit is final; status is still truthfully READY since both views can
                // be fetched with the existing Hall-authenticated one-time target ticket.
                // A same-key reconciliation can re-emit the combined versioned notice.
            }
        }
        return statusInside(intent);
    }
    private Status statusInside(Intent i)throws Exception{
        var lookup=receipts.status(i);
        if(lookup==null)return new Status(Handoff.NOT_FOUND,null,null);
        if(lookup.sealed())return new Status(Handoff.CANCELLED,null,null);
        var r=lookup.receipt();
        if(r.phase()==Phase.PENDING)return new Status(Handoff.PENDING,null,null);
        if(r.phase()==Phase.ABORTED)return new Status(Handoff.REJECTED,null,null);
        var world=readWorld(r);
        if(world==null||!world.stillTarget())return new Status(Handoff.SUPERSEDED,null,null);
        // A late receipt from an earlier paired revision is not a fresh grant,
        // even if this account later returned to the same room and seat number.
        // Existing activeRoom can show the current legitimate placement.
        if(!world.exactRevisions())return new Status(Handoff.SUPERSEDED,null,null);
        try {
            var a=rooms.requireRuntime(i.from());var b=rooms.requireRuntime(i.to());
            if(visible(a,world.source())&&visible(b,world.target()))
                return new Status(Handoff.READY,i.to(),Math.toIntExact(r.targetSeat()));
        } catch (IllegalArgumentException absent) {
            // Durable commit survives a cold restart. Never retry the move or attest a missing room.
            return new Status(Handoff.RECONCILING,null,null);
        }
        return new Status(Handoff.RECONCILING,null,null);
    }

    private <T> T ordered(Intent intent,java.util.concurrent.Callable<T> body){
        long a=Math.min(intent.from(),intent.to()),b=Math.max(intent.from(),intent.to());
        return RoomOrderedExecutor.global().execute(a,()->RoomOrderedExecutor.global().execute(b,()->{
            synchronized(authorityRoomLock.apply(a)){synchronized(authorityRoomLock.apply(b)){return body.call();}}
        }));
    }
    private Request freeze(Intent intent)throws SQLException{
        long club;
        try(var c=db.getConnection()){
            c.setReadOnly(true);
            try(var q=c.prepareStatement("""
                SELECT a.club_id FROM aoo_hall_room a JOIN aoo_hall_room b ON b.club_id=a.club_id AND b.scope_type=a.scope_type
                WHERE a.room_id=? AND b.room_id=? AND a.scope_type='CLUB' AND a.state='OPEN' AND b.state='OPEN'
                """)){
                q.setLong(1,intent.from());q.setLong(2,intent.to());
                try(var r=q.executeQuery()){if(!r.next()||(club=r.getLong(1))<=0)throw new Rejected("club or waiting target unavailable");}
            }
        }
        var a=rooms.requireRuntime(intent.from());var b=rooms.requireRuntime(intent.to());
        return new Request(intent.key(),intent.actor(),club,version(a),version(b),intent.deviceBinding());
    }
    private static Room version(GameRoomHandle h) {
        return new Room(h.roomId(),h.runtimeIdentity().fencingToken(),h.runtimeIdentity().stateVersion(),true);
    }
    private static Mark mark(GameRoomHandle h){
        return new Mark(h.runtimeIdentity().roomInstanceId(),h.runtimeIdentity().lifecycleEpoch(),h.playVersion());
    }
    private int vacant(Connection c,GameRoomHandle b,long actor)throws Exception{
        int upper=0;
        try(var q=c.prepareStatement("""
            SELECT rules_json FROM aoo_hall_room WHERE room_id=? AND game_id=? AND play_version=? AND scope_type='CLUB' AND state='OPEN' FOR UPDATE
            """)){
            q.setLong(1,b.roomId());q.setInt(2,b.gameId());q.setString(3,b.playVersion());
            try(var r=q.executeQuery()){
                if(r.next()){
                    var jsonRules=json.readTree(r.getString(1));
                    for(String k:List.of("playerCount","playerNum","maxPlayers","seatLimit")){
                        var x=jsonRules.path(k);
                        if(x.isIntegralNumber()&&x.intValue()>=2&&x.intValue()<=4){
                            if(upper!=0&&upper!=x.intValue())throw new Rejected("ambiguous frozen seat capacity");
                            upper=x.intValue();
                        }
                    }
                }
            }
        }
        // Chair selection assumes bounded native capacity, not a client seat number.
        // If a provider has no known projection, leave the old seat untouched.
        if(upper==0)throw new Rejected("provider has no waiting seat capacity");
        var taken=new HashSet<Integer>();
        try(var q=c.prepareStatement("SELECT seat_no,account_id,status,left_at FROM aoo_hall_room_member WHERE room_id=? ORDER BY seat_no FOR UPDATE")){
            q.setLong(1,b.roomId());
            try(var r=q.executeQuery()){
                while(r.next()){
                    int seat=r.getInt(1);
                    // A return candidate is not a grant. Stage verifies both original
                    // room generations, the exact receipt, and the current source seat.
                    if(r.getLong(2)==actor&&"LEFT".equals(r.getString(3))&&r.getTimestamp(4)!=null
                            &&seat>=0&&seat<upper)return seat;
                    taken.add(seat);
                }
            }
        }
        for(int i=0;i<upper;i++)if(!taken.contains(i))return i;
        throw new Rejected("target room has no unused chair");
    }
    private static void writeWitness(Connection c,String key,Witness id)throws SQLException{
        try(var q=c.prepareStatement("""
            INSERT INTO aoo_waiting_table_switch_witness
            (operation_key,source_instance,source_epoch,source_play,target_instance,target_epoch,target_play)
            VALUES(?,?,?,?,?,?,?)
            """)){
            q.setString(1,key);q.setString(2,id.source().instance());q.setLong(3,id.source().epoch());q.setString(4,id.source().version());
            q.setString(5,id.target().instance());q.setLong(6,id.target().epoch());q.setString(7,id.target().version());q.executeUpdate();
        }
    }
    private static Witness readWitness(Connection c,String key)throws SQLException{
        try(var q=c.prepareStatement("""
           SELECT source_instance,source_epoch,source_play,target_instance,target_epoch,target_play
             FROM aoo_waiting_table_switch_witness WHERE operation_key=?
           """)){
            q.setString(1,key);
            try(var r=q.executeQuery()){
                if(!r.next())throw new IllegalStateException("committed waiting move lacks durable witness");
                return new Witness(new Mark(r.getString(1),r.getLong(2),r.getString(3)),new Mark(r.getString(4),r.getLong(5),r.getString(6)));
            }
        }
    }
    private World readWorld(Receipt r)throws Exception{
        var req=r.request();
        try(var c=db.getConnection()){
            c.setReadOnly(true);c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);c.setAutoCommit(false);
            try{
                var stamp=readWitness(c,storageKey(req.accountId(),req.deviceBinding(),req.key()));
                var a=load(c,req.source(),stamp.source());
                var b=load(c,req.target(),stamp.target());
                if(a==null||b==null)return null;
                boolean correct=grant(c,req,r.targetSeat());
                return new World(a,b,correct,
                    a.revision()==Math.addExact(req.source().stateVersion(),1)
                       &&b.revision()==Math.addExact(req.target().stateVersion(),1));
            }finally{c.rollback();}
        }
    }
    private Frozen load(Connection c,Room prior,Mark m)throws Exception{
        try(var q=c.prepareStatement("""
            SELECT i.room_instance_id,i.lifecycle_epoch,s.play_version,s.fencing_token,s.state_version,s.release_id,s.state_payload,
              r.node_id,r.lifecycle_state,r.lease_expires_at>CURRENT_TIMESTAMP(3)
            FROM aoo_room_snapshot s JOIN aoo_room_runtime_identity_authority i ON i.room_id=s.room_id
                 AND i.fencing_token=s.fencing_token AND i.state_version=s.state_version AND i.lifecycle_state='ACTIVE'
            JOIN aoo_room_authority_route r ON r.room_id=s.room_id AND r.fencing_token=s.fencing_token
                 AND r.game_id=s.game_id AND r.play_version=s.play_version
            JOIN aoo_hall_room h ON h.room_id=s.room_id AND h.game_id=s.game_id
                 AND h.play_version=s.play_version AND h.release_id=s.release_id
            WHERE s.room_id=? AND s.last_event_sequence=s.state_version
            """)){
            q.setLong(1,prior.id());
            try(var r=q.executeQuery()){
                if(!r.next())return null;
                var actual=new Mark(r.getString(1),r.getLong(2),r.getString(3));
                if(!actual.equals(m)||r.getLong(4)<prior.fence()||r.getLong(5)<=prior.stateVersion())return null;
                return new Frozen(prior.id(),actual,r.getLong(4),r.getLong(5),r.getLong(6),
                      node.equals(r.getString(8))&&"ACTIVE".equals(r.getString(9))&&r.getBoolean(10),
                      json.readValue(r.getString(7),new TypeReference<Map<String,Object>>(){}));
            }
        }
    }
    private static boolean grant(Connection c,Request r,long seat)throws SQLException{
        try(var q=c.prepareStatement("""
          SELECT h.room_id,m.seat_no FROM aoo_hall_room_member m JOIN aoo_hall_room h ON h.room_id=m.room_id
           WHERE m.account_id=? AND m.status='JOINED' AND m.left_at IS NULL AND h.state IN ('OPEN','PLAYING')
          """)){
            q.setLong(1,r.accountId());
            try(var a=q.executeQuery()){return a.next()&&a.getLong(1)==r.target().id()&&a.getLong(2)==seat&&!a.next();}
        }
    }
    private static boolean visible(GameRoomHandle h,Frozen f){
        return f.owned()&&mark(h).equals(f.mark())&&h.runtimeIdentity().fencingToken()==f.fence()
                &&h.runtimeIdentity().stateVersion()==f.revision()&&h.requireAuthoritativeSession().stateVersion()==f.revision();
    }
    private GameRoomHandle forward(GameRoomHandle live,Frozen f){
        if(!f.owned()||!mark(live).equals(f.mark())||live.runtimeIdentity().fencingToken()!=f.fence()
                ||live.runtimeIdentity().stateVersion()>f.revision()||live.requireRoomSnapshotMetadataSource().releaseId()!=f.release())return null;
        if(visible(live,f))return live;
        var restored=provider.apply(live).restoreAuthoritativeSession(f.state()).orElseThrow();
        com.aoo.bcg.common.room.RoomOwnerBinding.copyVerified(live.requireAuthoritativeSession(),restored);
        if(restored.stateVersion()!=f.revision())return null;
        return new GameRoomHandle(f.room(),live.gameId(),live.playVersion(),restored,live.compatibilityOrigin(),
                live.snapshotMetadataSource(),new RoomRuntimeIdentity(f.mark().instance(),f.mark().epoch(),f.fence(),f.revision()));
    }
}
