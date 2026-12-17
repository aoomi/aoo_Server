package com.aoo.bcg.lobby;

import com.aoo.bcg.hall.http.HallError;
import javax.sql.DataSource;
import java.sql.Connection;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/** Durable orchestration, intentionally not installed by the existing Hall bootstrap. */
final class ChengduRematchWorkflow {
    interface Authority {
        record Authorization(ChengduRematchPolicy.Origin origin, LobbyRoomCreateSaga.RuleRevision revision, boolean permitted) {}
        record Admission(long room, long account, int seat) {}
        /** Only for an authoritative rejection known not to have committed a seat. */
        final class NotAdmitted extends RuntimeException {
            final HallError failure;
            NotAdmitted(HallError failure){super(failure);this.failure=failure;}
        }
        /** Only local transaction reads. Verify current source template/rights and published revision before billing. */
        Authorization authorizeCreate(Connection tx, ChengduRematchPolicy.Source source, ChengduRematchPolicy.Viewer actor) throws Exception;
        /** The same authenticated connection must actually own this old terminal surface, not just an archive. */
        boolean authorizePresence(Connection tx,ChengduRematchPolicy.Source source,ChengduRematchPolicy.Viewer actor)throws Exception;
        /** Use the original Saga with the locked command and stable operation key. Complete the two room-open hooks. */
        void create(ChengduRematchPolicy.Plan plan, ChengduRematchPolicy.Viewer actor, Map<String,Object> networkContext);
        /** Use existing admission, the committed rematch claim, and the same deterministic key on retries. */
        Admission join(long target, long source, ChengduRematchPolicy.Viewer actor, String key, Map<String,Object> networkContext);
        /** Exact committed seat, only before first round; a duplicate is successful and never starts another round. */
        String armFirstReady(Admission seat,ChengduRematchPolicy.Viewer actor,String key);
        /** Leave only this authenticated player's old fenced terminal room, idempotently; never touch the new room. */
        boolean expireOld(long source, ChengduRematchPolicy.Viewer actor, String key);
    }

    record Result(String status,long targetRoom,Instant expiresAt,String message,String readyRequestId) {
        Result(String status,long targetRoom,Instant expiresAt,String message){this(status,targetRoom,expiresAt,message,null);}
    }
    private record Prepare(ChengduRematchPolicy.Plan plan, ChengduRematchIntentStore.Claim claim) {}
    private record Accept(ChengduRematchLeaseStore.Successor target, boolean expired) {}
    private final DataSource db;
    private final Clock clock;
    private final ChengduRematchSourceReader sources;
    private final Authority authority;
    private final ChengduRematchLeaseStore leases = new ChengduRematchLeaseStore();
    private final ChengduRematchIntentStore intents = new ChengduRematchIntentStore();

    ChengduRematchWorkflow(DataSource db,Clock clock,ChengduRematchSourceReader sources,Authority authority){
        this.db=Objects.requireNonNull(db);this.clock=Objects.requireNonNull(clock);
        this.sources=Objects.requireNonNull(sources);this.authority=Objects.requireNonNull(authority);
    }

    void present(long oldRoom,ChengduRematchPolicy.Viewer player){
        tx(c->{
            leases.lockRoom(c,oldRoom);
            var source=sources.load(c,oldRoom,leases.origin(c,oldRoom),Map.of());
            if(!ChengduRematchPolicy.verifiedTerminalAccounts(source).contains(player.accountId())
                    || !authority.authorizePresence(c,source,player)
                    || source.confirmedCreate().scope().club()
                        && ChengduClubTerminalSeat.released(c,oldRoom,player.accountId()))throw denied();
            var intent=ChengduRematchIntentStore.find(c,oldRoom);
            if(intent==null)leases.view(c,oldRoom,source.lifecycleEpoch(),player,clock.instant());
            else if(!(intent.creatorAccountId()==player.accountId() && intent.creatorSessionId().equals(player.accountSessionId()))){
                var target=leases.successor(c,oldRoom);
                if(target!=null)leases.lockRoom(c,target.target());
                var seat=leases.findSeat(c,oldRoom,player.accountId());
                if(seat==null && source.confirmedCreate().scope().club()
                        && ChengduClubTerminalSeat.holding(c,oldRoom,player.accountId())){
                    // An already occupied Club seat survives another player's earlier Continue,
                    // even if this exact authenticated summary opened a little later.
                    leases.bindHeldViewer(c,oldRoom,player);
                }else if(seat==null || !seat.viewer().equals(player))throw denied();
            }
            return null;
        });
    }

    /** Explicit account-owned leave from an old terminal Club desk, never a leave from its live successor. */
    boolean leaveTerminalSeat(long oldRoom,ChengduRematchPolicy.Viewer player){
        return tx(c->{
            if(!leases.tryLockRoom(c,oldRoom))return false;
            var intent=ChengduRematchIntentStore.find(c,oldRoom);
            var target=intent==null?null:leases.successor(c,oldRoom);
            if(target!=null)leases.lockRoom(c,target.target());
            if(!ChengduClubTerminalSeat.holding(c,oldRoom,player.accountId()))return false;
            var seat=leases.findSeat(c,oldRoom,player.accountId());
            if(seat!=null && "JOINED".equals(seat.status()))return false;
            // Keep a creator still inside its billing/room-open transaction protected.
            if((intent!=null && intent.creatorAccountId()==player.accountId()
                    && (target==null || target.expiresAt()==null))
                    || (seat!=null && "JOINING".equals(seat.status())))
                throw HallError.conflict("HALL_REMATCH_JOIN_IN_PROGRESS","该桌正在确认入房，请稍后重试");
            if(!ChengduClubTerminalSeat.release(c,oldRoom,player.accountId()))return false;
            leases.forgetAccountViewer(c,oldRoom,player.accountId());
            if(seat!=null && ("RESERVED".equals(seat.status()) || "EXPIRED".equals(seat.status()))
                    && !leases.step(c,oldRoom,seat.viewer(),seat.status(),"EXITED"))throw denied();
            return true;
        });
    }

    Result continueFrom(long oldRoom,ChengduRematchPolicy.Viewer player,Map<String,Object> networkContext){
        var known=tx(c->leases.successor(c,oldRoom));
        if(known!=null)return continueInto(known,player,networkContext);
        var prepared=tx(c->{
            leases.lockRoom(c,oldRoom);
            var source=sources.load(c,oldRoom,leases.origin(c,oldRoom),Map.of());
            var live=new java.util.LinkedHashMap<>(leases.viewers(c,oldRoom,source.lifecycleEpoch(),clock.instant()));
            for(var viewer : java.util.List.copyOf(live.values()))
                if(!authority.authorizePresence(c,source,viewer))live.remove(viewer.accountId());
            var prior=ChengduRematchIntentStore.find(c,oldRoom);
            if(prior!=null&&prior.creatorAccountId()==player.accountId()
                    && prior.creatorSessionId().equals(player.accountSessionId()))
                live.put(player.accountId(),player); // only this explicit earlier intent may resume
            if(!player.equals(live.get(player.accountId()))
                    || source.confirmedCreate().scope().club()
                        && ChengduClubTerminalSeat.released(c,oldRoom,player.accountId()))throw denied();
            var scoped=source.withViewers(live);
            var auth=authority.authorizeCreate(c,scoped,player);
            var plan=ChengduRematchPolicy.plan(scoped,player,auth.origin(),auth.revision(),auth.permitted());
            var claim=intents.claim(c,plan);
            if(claim.won())leases.seed(c,plan);
            return new Prepare(plan,claim);
        });
        var intent=prepared.claim().intent();
        if(intent.creatorAccountId()!=player.accountId() || !intent.creatorSessionId().equals(player.accountSessionId()))
            return new Result("PENDING",0,null,"已有同桌玩家发起续开");
        var plan=prepared.plan();
        // A recovery epoch (or duplicate press) cannot change the operation originally claimed.
        var durablePlan=new ChengduRematchPolicy.Plan(plan.sourceRoomId(),plan.actorAccountId(),plan.actorSessionId(),
                intent.operationKey(),plan.origin(),plan.revision(),plan.lockedRules(),plan.creationOrigin(),plan.reservedFor());
        authority.create(durablePlan,player,networkContext);
        known=tx(c->leases.successor(c,oldRoom));
        if(known==null || known.expiresAt()==null)return new Result("PENDING",0,null,"等待新房间权威确认");
        return continueInto(known,player,networkContext);
    }

    private Result continueInto(ChengduRematchLeaseStore.Successor target,ChengduRematchPolicy.Viewer player,
                                Map<String,Object> networkContext){
        if(target.expiresAt()==null)return new Result("PENDING",0,null,"等待新房间权威确认");
        if(target.owner()==player.accountId()){
            var owner=tx(c->ChengduRematchIntentStore.find(c,target.source()));
            if(owner==null||!owner.creatorSessionId().equals(player.accountSessionId()))throw denied();
            return readyThenJoin(target,new Authority.Admission(target.target(),player.accountId(),0),
                    player,target.operationKey()+":ready");
        }
        var accepted=tx(c->{
            leases.lockRoom(c,target.target());
            var seat=seat(c,target.source(),player);
            if("EXITED".equals(seat.status())||"EXPIRED".equals(seat.status()))return new Accept(target,true);
            if("RESERVED".equals(seat.status())){
                if(!retainsSeat(c,target,player) && !clock.instant().isBefore(target.expiresAt())){
                    leases.step(c,target.source(),player,"RESERVED","EXPIRED");
                    return new Accept(target,true);
                }
                if(!leases.step(c,target.source(),player,"RESERVED","JOINING"))throw denied();
            }
            return new Accept(target,false);
        });
        if(accepted.expired())return expireOne(target,player);
        String key=ChengduRematchAdmission.joinKey(target.source(),player.accountId());
        Authority.Admission admitted;
        try{
            admitted=authority.join(target.target(),target.source(),player,key,networkContext);
        }catch(Authority.NotAdmitted rejected){
            tx(c->{
                leases.lockRoom(c,target.target());
                leases.step(c,target.source(),player,"JOINING",
                        retainsSeat(c,target,player) || clock.instant().isBefore(target.expiresAt())?"RESERVED":"EXPIRED");
                return null;
            });
            throw rejected.failure;
        }
        if(admitted==null || admitted.room()!=target.target() || admitted.account()!=player.accountId()
                || admitted.seat()<0 || admitted.seat()>3)throw HallError.conflict("HALL_REMATCH_JOIN_MISMATCH","续开房间的入席证明不匹配");
        tx(c->{
            leases.lockRoom(c,target.target());
            var seat=seat(c,target.source(),player);
            if(!"JOINED".equals(seat.status())&&!leases.step(c,target.source(),player,"JOINING","JOINED"))
                throw HallError.conflict("HALL_REMATCH_JOIN_MISMATCH","续开房间的入席证明不匹配");
            return null;
        });
        return readyThenJoin(target,admitted,player,key+":ready");
    }

    private Result readyThenJoin(ChengduRematchLeaseStore.Successor target,Authority.Admission admitted,
                                  ChengduRematchPolicy.Viewer actor,String key){
        return new Result("JOINED",target.target(),target.expiresAt(),"",authority.armFirstReady(admitted,actor,key));
    }

    /** Read-only authenticated polling; only the worker and explicit Continue can mutate a lease. */
    Result status(long oldRoom,ChengduRematchPolicy.Viewer viewer){
        var target=tx(c->leases.successor(c,oldRoom));
        if(target==null||target.expiresAt()==null)
            return tx(c->ChengduClubTerminalSeat.released(c,oldRoom,viewer.accountId())
                    || !ChengduClubTerminalSeat.holding(c,oldRoom,viewer.accountId())
                        && ChengduClubTerminalSeat.closedMember(c,oldRoom,viewer.accountId()))
                    ?exited():new Result("PENDING",0,null,"");
        if(target.owner()==viewer.accountId()){
            var owner=tx(c->ChengduRematchIntentStore.find(c,oldRoom));
            if(owner==null||!owner.creatorSessionId().equals(viewer.accountSessionId()))throw denied();
            return joined(target);
        }
        String status=tx(c->seat(c,oldRoom,viewer).status());
        if("EXPIRED".equals(status))return new Result("EXIT_PENDING",0,target.expiresAt(),"");
        if("EXITED".equals(status))return exited();
        return "JOINED".equals(status)?joined(target):new Result(status,0,target.expiresAt(),"");
    }

    /** Scheduled by the owning Hall (and idempotent across recovery); not a browser timer. */
    void sweepUncontinuedClubDesk(long source){
        tx(c->{
            if(leases.tryLockRoom(c,source)) ChengduClubTerminalSeat.expireUncontinued(c,source,clock.instant());
            return null;
        });
    }

    void sweep(long source){
        var target=tx(c->leases.successor(c,source));
        if(target==null||target.expiresAt()==null||clock.instant().isBefore(target.expiresAt()))return;
        for(var row:tx(c->leases.seats(c,source))){
            var viewer=row.viewer();
            if(!"RESERVED".equals(row.status())&&!"EXPIRED".equals(row.status()))continue;
            var expired=tx(c->{
                leases.lockRoom(c,target.target());
                if(retainsSeat(c,target,viewer))return false;
                return "EXPIRED".equals(seat(c,source,viewer).status())
                        || leases.step(c,source,viewer,"RESERVED","EXPIRED");
            });
            if(expired)expireOne(target,viewer);
        }
    }

    private Result expireOne(ChengduRematchLeaseStore.Successor target,ChengduRematchPolicy.Viewer player){
        var s=tx(c->seat(c,target.source(),player));
        if("EXITED".equals(s.status()))return exited();
        if(!"EXPIRED".equals(s.status()))throw denied();
        if(!authority.expireOld(target.source(),player,"chengdu-rematch-expire:"+target.source()+':'+player.accountId()))
            return new Result("EXIT_PENDING",0,target.expiresAt(),"");
        tx(c->{
            leases.lockRoom(c,target.target());
            leases.step(c,target.source(),player,"EXPIRED","EXITED");
            return null;
        });
        return exited();
    }

    private ChengduRematchLeaseStore.Seat seat(Connection tx,long source,ChengduRematchPolicy.Viewer viewer)throws Exception{
        var seat=leases.findSeat(tx,source,viewer.accountId());
        if(seat==null || !seat.viewer().equals(viewer))throw denied();
        return seat;
    }

    private static boolean retainsSeat(Connection tx,ChengduRematchLeaseStore.Successor target,
                                       ChengduRematchPolicy.Viewer viewer)throws Exception {
        return ChengduClubTerminalSeat.holding(tx,target.source(),viewer.accountId());
    }

    private static Result joined(ChengduRematchLeaseStore.Successor target){return new Result("JOINED",target.target(),target.expiresAt(),"");}
    private static Result exited(){return new Result("EXITED",0,null,"你已退出房间");}
    private static HallError denied(){return new HallError(403,"HALL_REMATCH_PARTICIPANT_REQUIRED","当前会话不在原桌结算中");}
    @FunctionalInterface private interface Work<T>{T run(Connection tx)throws Exception;}
    private <T>T tx(Work<T> action){
        try(var c=db.getConnection()){
            c.setAutoCommit(false);
            try{T value=action.run(c);c.commit();return value;}
            catch(Exception e){try{c.rollback();}catch(Exception rollback){e.addSuppressed(rollback);}throw e;}
        }catch(RuntimeException e){throw e;}
        catch(Exception e){throw new IllegalStateException("rematch persistence failed",e);}
    }
}
