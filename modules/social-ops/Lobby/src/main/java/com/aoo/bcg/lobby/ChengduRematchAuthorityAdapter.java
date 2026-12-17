package com.aoo.bcg.lobby;

import com.aoo.bcg.hall.http.HallError;

import java.sql.Connection;
import java.util.Map;
import java.util.Objects;

/**
 * Real Hall Saga and membership adapter. Gateway sockets must supply the
 * extra continuation authority; a generic room ticket cannot impersonate it.
 */
final class ChengduRematchAuthorityAdapter implements ChengduRematchWorkflow.Authority {
    interface ContinuationAuthority {
        boolean currentTemplateAllowed(Connection tx,ChengduRematchPolicy.Origin origin,
                                       ChengduRematchPolicy.Viewer actor)throws Exception;
        boolean currentSummaryConnection(Connection tx,long source,long sourceEpoch,
                                         ChengduRematchPolicy.Viewer actor)throws Exception;
        /** Release only the supplied account's old terminal seat. Refuse stale/playing sessions. */
        boolean releaseTerminalSeat(long source,ChengduRematchPolicy.Viewer actor,String operationKey);
        /** One-time first-round ready claim for the joined, fenced new room, never a forged WSS frame. */
        String armFirstReady(Admission membership,ChengduRematchPolicy.Viewer actor,String operationKey);
    }

    private final JdbcLobbyRepository hall;
    private final LobbyRoomCreateSaga saga;
    private final ContinuationAuthority gateway;

    ChengduRematchAuthorityAdapter(JdbcLobbyRepository hall,LobbyRoomCreateSaga saga,ContinuationAuthority gateway){
        this.hall=Objects.requireNonNull(hall);this.saga=Objects.requireNonNull(saga);this.gateway=Objects.requireNonNull(gateway);
    }

    @Override public Authorization authorizeCreate(Connection tx,ChengduRematchPolicy.Source source,
                                                    ChengduRematchPolicy.Viewer actor)throws Exception{
        var original=source.confirmedCreate();
        var scope=original.scope();
        var origin=hall.chengduRematchOrigin(tx,scope);
        var actorCommand=new LobbyRoomCreateSaga.Command(actor.accountId(),original.requestId(),original.roomId(),
                original.gameId(),original.playVersion(),original.ruleRevision(),original.clientVersion(),original.stateVersion(),
                original.rules(),scope,Map.of(),original.traceId(),original.creationOrigin(),original.requestHash(),true);
        JdbcLobbyRepository.authorizeCreateScope(tx,actorCommand);
        JdbcLobbyRepository.authorizeAllianceCreateScore(tx,actorCommand);
        boolean permitted=!scope.club() || original.creationOrigin()!=LobbyRoomCreateSaga.CreationOrigin.CLUB_TEMPLATE_ENTRY
                || gateway.currentTemplateAllowed(tx,origin,actor);
        requireVerifiedTransfer(source);
        var revision=LobbyRoomCreateSaga.RuleRevision.parse(hall.currentRuleRevision(original.gameId(),original.playVersion(),original.clientVersion()));
        return new Authorization(origin,revision,permitted);
    }

    static void requireVerifiedTransfer(ChengduRematchPolicy.Source source) {
        var command=source.confirmedCreate();
        if (!command.scope().club() && source.terminalKind()==ChengduRematchPolicy.TerminalKind.SETTLED_MATCH
                && command.creationOrigin()==LobbyRoomCreateSaga.CreationOrigin.PUBLIC) {
            ChengduCreateAdmission.requireCurrent(command.gameId(),command.playVersion());
            ChengduRematchPolicy.verifiedTerminalAccounts(source);
            return;
        }
        requireLegacyTargetOrVerifiedTransfer();
    }

    private static void requireLegacyTargetOrVerifiedTransfer() {
        if (com.aoo.bcg.gamespi.GameIdentityPolicy.currentByCode(
                com.aoo.bcg.gamespi.ChengduMahjongIdentity.NUMBERED.gameCode()).isPresent())
            throw HallError.conflict("HALL_REMATCH_NUMBERED_TRANSFER_NOT_VERIFIED",
                    "同规则再开尚未完成新版验证，当前房间未退出");
    }

    @Override public boolean authorizePresence(Connection tx,ChengduRematchPolicy.Source source,
                                               ChengduRematchPolicy.Viewer actor)throws Exception{
        return gateway.currentSummaryConnection(tx,source.confirmedCreate().roomId(),source.lifecycleEpoch(),actor);
    }

    @Override public void create(ChengduRematchPolicy.Plan plan,ChengduRematchPolicy.Viewer actor,Map<String,Object> network){
        if(plan.actorAccountId()!=actor.accountId()||!plan.actorSessionId().equals(actor.accountSessionId()))throw scopeDenied();
        if(Boolean.TRUE.equals(plan.lockedRules().get("gpsAdmissionRequired"))
                && !(network.get("latitude") instanceof Number && network.get("longitude") instanceof Number))
            throw HallError.bad("HALL_REMATCH_LOCATION_REQUIRED","该桌需要当前位置，暂不能直接续开");
        // Fail closed before allocating a new room or releasing the existing seat.
        if(plan.origin().scope().club() || plan.creationOrigin()!=LobbyRoomCreateSaga.CreationOrigin.PUBLIC)
            requireLegacyTargetOrVerifiedTransfer();
        var identity=com.aoo.bcg.gamespi.ChengduMahjongIdentity.NUMBERED;
        ChengduCreateAdmission.requireCurrent(identity.gameId(),identity.playVersion());
        var current=LobbyRoomCreateSaga.RuleRevision.parse(hall.currentRuleRevision(identity.gameId(),identity.playVersion(),"3.8.8"));
        if(!current.equals(plan.revision()))throw HallError.conflict("HALL_REMATCH_SOURCE_CHANGED","原房间规则已变更");
        var target=hall.allocateRematchRoomId(actor.accountId(),plan.sourceRoomId(),plan.operationKey());
        // The public create saga always verifies unique membership; do not
        // reinterpret old displayed totals as permission to leave an active room.
        if(!gateway.releaseTerminalSeat(plan.sourceRoomId(),actor,plan.operationKey()+":leave"))
            throw HallError.conflict("HALL_REMATCH_SOURCE_NOT_RELEASED","原房间结算状态正在确认");
        saga.createVerifiedChengduContinuation(plan,target,network,plan.operationKey());
    }

    @Override public Admission join(long target,long source,ChengduRematchPolicy.Viewer actor,String key,Map<String,Object> network){
        if(!key.equals(ChengduRematchAdmission.joinKey(source,actor.accountId())))throw scopeDenied();
        Map<String,Object> reply=hall.rematchReceipt(source,target,actor,key);
        try{
            if(reply==null){
                if(gateway.releaseTerminalSeat(source,actor,key+":leave")){
                    reply=hall.joinRematch(actor.accountId(),key,target,key,network);
                }else{
                    // Another request may have committed since our first read.
                    reply=hall.rematchReceipt(source,target,actor,key);
                    if(reply==null)throw HallError.conflict("HALL_REMATCH_SOURCE_NOT_RELEASED","原房间结算状态正在确认");
                }
            }
        }
        catch(HallError failure){
            if(java.util.Set.of("HALL_ROOM_ENDED","HALL_ROOM_FULL","HALL_ROOM_JOIN_REJECTED",
                    "HALL_CLUB_MEMBERSHIP_REQUIRED","HALL_ALREADY_IN_ANOTHER_ROOM",
                    "HALL_REMATCH_SEAT_UNAVAILABLE").contains(failure.code()))
                throw new NotAdmitted(failure);
            throw failure; // transport/receipt uncertainty may still have created a real seat
        }
        if(!(reply.get("roomId") instanceof Number room)||room.longValue()!=target
                || !(reply.get("accountId") instanceof Number account)||account.longValue()!=actor.accountId()
                || !(reply.get("seatNo") instanceof Number seat)||seat.longValue()<0||seat.longValue()>3)
            throw HallError.conflict("HALL_REMATCH_JOIN_MISMATCH","续开房间的入席证明不匹配");
        return new Admission(target,actor.accountId(),seat.intValue());
    }

    @Override public String armFirstReady(Admission seat,ChengduRematchPolicy.Viewer actor,String key){
        if(seat.account()!=actor.accountId())throw scopeDenied();
        return gateway.armFirstReady(seat,actor,key);
    }

    @Override public boolean expireOld(long source,ChengduRematchPolicy.Viewer actor,String key){
        return gateway.releaseTerminalSeat(source,actor,key);
    }

    private static HallError scopeDenied(){return new HallError(403,"HALL_REMATCH_PARTICIPANT_REQUIRED","当前会话不在原桌结算中");}
}
