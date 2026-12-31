package com.aoo.bcg.poker.cx;

import com.aoo.bcg.gamespi.*;
import com.aoo.bcg.gamespi.time.OperationDeadline;
import com.aoo.bcg.gamespi.time.OperationDeadlineArbiter;
import com.aoo.bcg.gamespi.time.AuthoritativeTimeSource;
import com.aoo.bcg.common.random.SeededGameRandomSource;
import com.aoo.bcg.common.room.AuthoritativeRandomSeatAllocator;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Server-owned真人状态机；不包含机器人、聊天、定位或支付逻辑。 */
public final class CxSession implements ScoredRoundAuthority, com.aoo.bcg.gamespi.RoomLifecycleAuthority, AuthoritativeGameSession, CommonRoomPublicViewProvider, CarryBillingEffectSource, com.aoo.bcg.common.room.RoomOwnerBinding.Bound {
    private final com.aoo.bcg.common.room.RoomOwnerBinding.Scope scopeBinding = new com.aoo.bcg.common.room.RoomOwnerBinding.Scope();
    @Override public com.aoo.bcg.common.room.RoomOwnerBinding.Scope roomScope() { return scopeBinding; }
    @Override public long roomCreator() { return ownerId; }

    private static final Logger LOG=LoggerFactory.getLogger(CxSession.class);
    private static final List<Integer> CX_DECK=List.of(202,402,203,104,204,304,404,105,305,106,206,306,406,107,207,307,407,108,208,308,408,109,309,110,210,310,410,111,311,212,412,506);
    private static final AuthoritativeRandomSeatAllocator SEAT_ALLOCATOR=new AuthoritativeRandomSeatAllocator();
    private static final long SEAT_RANDOM_DOMAIN=-964087935L;
    public enum Phase { WAITING, BASE_AND_MANGO, DEALING, BETTING, ADD_CARD, SPLITTING, REVEAL, ROUND_SETTLEMENT, FINISHED }
    public enum BetAction { DROP, FOLLOW, REST, RAISE, ALL_IN }
    private final long roomId, ownerId, seed; private final CxRules rules;
    private long seatRandomSeed,seatRandomSequence;
    private final AuthoritativeTimeSource time;
    private final CxHandEvaluator evaluator=new CxHandEvaluator();
    private final Map<Integer,Long> players=new LinkedHashMap<>(); private final Set<Integer> ready=new LinkedHashSet<>();
    private final Map<Integer,List<Integer>> hands=new LinkedHashMap<>(); private final Map<Integer,Long> scores=new LinkedHashMap<>(),carryScores=new LinkedHashMap<>();
    private final Map<Integer,Integer> committed=new LinkedHashMap<>(); private final Set<Integer> dropped=new LinkedHashSet<>(), split=new LinkedHashSet<>(),threeFlowerSeats=new LinkedHashSet<>();
    private final Map<Integer,Integer> bases=new LinkedHashMap<>(),mangos=new LinkedHashMap<>(),bets=new LinkedHashMap<>(),presetBetTypes=new LinkedHashMap<>();
    private final Map<Integer,Integer> mangoCursors=new LinkedHashMap<>();
    private final Set<Integer> fireproofSeats=new LinkedHashSet<>();
    // Keep the original private/public card positions when split() canonicalizes the hand.
    private final Map<Integer,List<Integer>> splitDealOrder=new LinkedHashMap<>();
    private int mangoExemptSeat=-1;
    private long lastBaseRefund,lastUnallocatedDroppedStake;
    private final Map<Integer,Integer> winCounts=new LinkedHashMap<>(),loseCounts=new LinkedHashMap<>();
    private final Map<Integer,Long> restartCarryScores=new LinkedHashMap<>();
    private static final class CarryAttempt {
        final Proposal proposal; final String id; boolean applied,used,terminated;
        // A used or terminated receipt can no longer transition. Share only these immutable rows.
        private Map<String,Object> finalRow;
        Map<String,Object> snapshot() {
            if(finalRow!=null)return finalRow;
            Map<String,Object> row=Map.of(
                "attemptId",id,"originalRequestId",proposal.originalRequestId(),
                "roomId",proposal.roomId(),"actorId",proposal.authenticatedActorId(),
                "seatId",proposal.seatId(),"carryScore",proposal.carryScore(),
                "kind",proposal.kind().name(),"applied",applied,
                "used",used,"terminated",terminated);
            if(used||terminated)finalRow=row;
            return row;
        }
        CarryAttempt(Proposal proposal){this.proposal=proposal;this.id=CarryBillingEffectSource.attemptId(proposal.roomId(),proposal.authenticatedActorId(),proposal.originalRequestId(),proposal.kind());}
    }
    private final Map<String,CarryAttempt> carryAttempts=new LinkedHashMap<>();
    private final Map<Integer,String> pendingCarryBySeat=new LinkedHashMap<>(),appliedCarryBySeat=new LinkedHashMap<>();
    private final List<Effect> carryEffects=new ArrayList<>();
    private long carryOrdinal,carryAckOrdinal; private String carryAckHash="";
    private static final int SCENE_ATTEMPT_LIMIT=4096;
    private enum SceneStatus { PENDING, APPLIED, FIRST_OPENING_COMMITTED, ABORTED }
    private static final class SceneAttempt {
        final String request; final long actor,target,acceptedVersion; final int seat;
        SceneStatus status=SceneStatus.PENDING; long appliedVersion=-1,openingVersion=-1; String abortReason="";
        SceneAttempt(String request,long actor,int seat,long target,long acceptedVersion){this.request=request;this.actor=actor;this.seat=seat;this.target=target;this.acceptedVersion=acceptedVersion;}
    }
    private long sceneOrdinal;
    private final Map<String,SceneAttempt> sceneAttempts=new LinkedHashMap<>();
    private final Map<Integer,String> pendingSceneBySeat=new LinkedHashMap<>();
    private final Set<String> activeSceneAttempts=new LinkedHashSet<>();


    private final Set<Integer> playedSeats=new LinkedHashSet<>(),roundSeats=new LinkedHashSet<>();
    // Before each extra card all continuing non-all-in players have matched this total.
    // The wire contract excludes the ante; XQP compares totals including it.
    private int streetStart;
    private final Map<Integer,BetAction> lastBetActions=new LinkedHashMap<>(); private final Set<Integer> allInSeats=new LinkedHashSet<>();
    private final Set<String> operations=new LinkedHashSet<>(); private final Set<Integer> phaseActedSeats=new LinkedHashSet<>(); private final List<Object> events=new ArrayList<>(),replayEvents=new ArrayList<>();
    private final OperationDeadlineArbiter arbiter=new OperationDeadlineArbiter(); private Phase phase=Phase.WAITING;
    // Counters can also exist in historical snapshots. Only the locked trustee setting authorizes them.
    private final Map<Integer,Integer> timeoutCounts=new LinkedHashMap<>(),splitDelayCounts=new LinkedHashMap<>(); private final Set<Integer> hostingSeats=new LinkedHashSet<>();
    private final Map<Integer,Long> splitDeadlineEpochMillis=new LinkedHashMap<>();
    private final Map<Integer,Long> seatRetentionDeadlineEpochMillis=new LinkedHashMap<>();
    private OperationDeadline operationDeadline=OperationDeadline.none();
    private final List<Integer> deck=new ArrayList<>(); private int deckCursor;
    private int round,currentSeat=-1,bankerSeat=-1,betTarget,upMangoLevel,roundSettlementTriggerSeat=-1; private String lastMangoEvent="NONE"; private long stateVersion,roomStartedAtEpochMillis,roomEndsAtEpochMillis,terminalDeadlineEpochMillis,roundSettlementDeadlineEpochMillis,mangoPool; private Map<Long,Long> lastDelta=Map.of();
    @Override public synchronized int scoredRoundForPersistence(){
        return rules.modern()&&table.scoredVersion==stateVersion ? round : 0;
    }

    public synchronized Map<String,Long> tableAdjustments(int hand) {
        if(!rules.modern())return Map.of();
        if(hand!=scoredRoundForPersistence())throw new IllegalStateException("CX stale settlement");
        return Map.of("poolChange",mangoPool-table.poolBefore,"baseRefund",-lastBaseRefund,
                "unallocated",lastUnallocatedDroppedStake);
    }

    public synchronized Map<Integer,Long> handParticipants() {return Map.copyOf(table.dealt);}

    private final CxTableState table = new CxTableState();

    private boolean betweenHands() {
        return phase==Phase.WAITING || phase==Phase.ROUND_SETTLEMENT || phase==Phase.BASE_AND_MANGO;
    }

    private boolean acceptingSeats() {
        return phase!=Phase.FINISHED && (rules.loop() || round==0);
    }

    private boolean participating(int seat) {
        return !betweenHands() && phase!=Phase.FINISHED && roundSeats.contains(seat);
    }

    private boolean canStandNow(int seat) {
        if (!players.containsKey(seat)) return false;
        var cycle=table.cycles.get(seat);
        if (cycle==null || cycle.settled || cycle.hands==0 || phase==Phase.FINISHED) return true;
        if (!rules.loop() || cycle.stand) return false;
        return mayStand(seat) || (!participating(seat)
            && (seatRetentionDeadlineEpochMillis.containsKey(seat) || fundedSeats().size()<2));
    }

    private void release(int seat) {
        table.departed.put(players.get(seat),stateVersion);
        table.reservations.remove(seat);
        table.cycles.remove(seat);
        removeSeatOccupancyState(seat);
        removeSeatDisplayState(seat);
    }

    private void requestStand(int seat,long player,String op) {
        if(!Objects.equals(players.get(seat),player)||!canStandNow(seat)) throw new IllegalStateException("CX stand unavailable");
        if(phase==Phase.FINISHED) terminalMutation(seat,player,0,op);
        else mutating(op);
        changed(op,"stand",seat);
        if(participating(seat)) {
            table.cycles.get(seat).stand=true;
            return;
        }
        table.close(seat,scores.get(seat),time.epochMillis(),"STAND",stateVersion);
        release(seat);
        armStart(time.epochMillis());
    }

    private void reserveOrConfirm(int seat,long player,long amount,boolean confirmation,String op) {
        long now=time.epochMillis();
        if(amount==0) {
            table.reservations.put(seat,now+rules.seatConfirmationSeconds()*1000L);
            return;
        }
        applyCarry(requestCarry(confirmation?Kind.CONFIRM:Kind.INITIAL,seat,player,amount,op));
        table.join(seat,player,amount);
        ready.add(seat);
        armStart(now);
    }

    private boolean enoughPlayers() {
        int funded=fundedSeats().size();
        if(round==0)return funded>=rules.startPlayers();
        return rules.loop()?funded>=2:funded>=2 && funded==players.size();
    }

    private void armStart(long now) {
        if(!betweenHands())return;
        if(!enoughPlayers()){
            table.nextAction=0;
            if(phase==Phase.BASE_AND_MANGO)phase=round==0?Phase.WAITING:Phase.ROUND_SETTLEMENT;
        } else if(table.nextAction==0) {
            table.nextAction=now+(round==0?1000:2500);
        }
    }

    private void retain(int seat,long now) {
        seatRetentionDeadlineEpochMillis.put(seat,now+rules.seatRetentionSeconds()*1000L);
        ready.remove(seat);
    }

    private void clearTrustee(int seat) {
        hostingSeats.remove(seat);
        timeoutCounts.remove(seat);
    }

    // A retained chair can outlive its personal cycle. A top-up within a
    // running cycle still uses retain() and keeps that cycle's trustee state.
    private void retainClosedCycle(int seat,long now) {
        clearTrustee(seat);
        retain(seat,now);
    }

    private void finishFixed(long now,String reason) {
        for(var entry:(mangoPool>0?CxSettlementLedger.refund(table):Map.<Long,Long>of()).entrySet()) {
            int seat=table.dealt.entrySet().stream().filter(e->e.getValue().equals(entry.getKey()))
                .findFirst().orElseThrow().getKey();
            scores.merge(seat,entry.getValue(),Math::addExact);
            table.cycles.get(seat).net+=entry.getValue();
        }
        mangoPool=0;
        table.endReason=reason;
        table.nextAction=0;
        players.forEach((seat,id)->table.close(seat,scores.get(seat),now,reason,stateVersion));
        seatRetentionDeadlineEpochMillis.clear();
        openTerminalRetention();
    }

    private void settleHand(Map<Long,Long> values) {
        long now=time.epochMillis();
        Map<Long,Long> delta=new TreeMap<>(values);
        if(!rules.loop()){
            CxSettlementLedger.track(table,mangos,mangoPool);
            if(round==rules.endValue()){
                CxSettlementLedger.refund(table).forEach((id,value)->delta.merge(id,value,Math::addExact));
                mangoPool=0;
            }
        }
        CxSettlementLedger.verify(delta,table.poolBefore,mangoPool,lastBaseRefund,lastUnallocatedDroppedStake);
        lastDelta=Map.copyOf(delta);
        table.scoredVersion=stateVersion;
        phase=Phase.ROUND_SETTLEMENT;
        currentSeat=-1;
        operationDeadline=OperationDeadline.none();
        splitDeadlineEpochMillis.clear();
        splitDelayCounts.clear();
        presetBetTypes.clear();
        table.nextAction=0;
        for(var participant:table.dealt.entrySet()){
            int seat=participant.getKey();
            var cycle=table.cycles.get(seat);
            long change=delta.get(participant.getValue());
            scores.merge(seat,change,Math::addExact);
            cycle.score(change);
            winCounts.put(seat,cycle.wins);
            loseCounts.put(seat,cycle.losses);
            if(cycle.stand && !mayStand(seat))cycle.stand=false;
            if(cycle.stand||cycle.due(now,rules)){
                boolean stand=cycle.stand;
                table.close(seat,scores.get(seat),now,stand?"STAND":"LIMIT",stateVersion);
                if(stand)release(seat);else retainClosedCycle(seat,now);
            } else if(!canFundNextRound(seat))retain(seat,now);
        }
        // A player who bought in while the hand was in progress may now owe a higher mango.
        for(int seat:table.cycles.keySet()){
            if(!table.dealt.containsKey(seat)&&!canFundNextRound(seat)
                    &&!seatRetentionDeadlineEpochMillis.containsKey(seat))retain(seat,now);
        }
        if(!rules.loop()&&round>=rules.endValue())finishFixed(now,"LIMIT");
        else armStart(now);
    }

    private void supplement(int seat,long player,long amount,String op) {
        var cycle=table.cycles.get(seat);
        boolean renew=cycle.settled;
        if(renew){
            clearTrustee(seat);
            removeSeatDisplayState(seat);
            table.join(seat,player,amount);
            scores.put(seat,amount);
            carryScores.put(seat,amount);
            winCounts.put(seat,0);
            loseCounts.put(seat,0);
        } else {
            cycle.supplements=Math.addExact(cycle.supplements,amount);
            scores.merge(seat,amount,Math::addExact);
            carryScores.merge(seat,amount,Math::addExact);
        }
        seatRetentionDeadlineEpochMillis.remove(seat);
        ready.add(seat);
        changed(op,renew?"new-cycle":"supplement",seat);
        applyCarry(requestCarry(Kind.REBUY,seat,player,amount,op));
        armStart(time.epochMillis());
    }

    private boolean tickTable(long now,String op) {
        if(phase==Phase.FINISHED)return false;
        for(int seat:List.copyOf(players.keySet())){
            if(participating(seat))continue;
            var cycle=table.cycles.get(seat);
            long expires=table.reservations.getOrDefault(seat,seatRetentionDeadlineEpochMillis.getOrDefault(seat,0L));
            if(cycle!=null&&!cycle.settled&&cycle.due(now,rules)){
                changed(op,"personal-limit",seat);
                table.close(seat,scores.get(seat),now,"LIMIT",stateVersion);
                retainClosedCycle(seat,now);
                armStart(now);
                return true;
            }
            if(expires>0&&now>=expires){
                changed(op,"seat-expired",seat);
                if(!rules.loop()&&round>0&&cycle!=null)finishFixed(now,"REBUY_TIMEOUT");
                else{
                    table.close(seat,scores.get(seat),now,"TIMEOUT",stateVersion);
                    release(seat);
                    armStart(now);
                }
                return true;
            }
        }
        if(table.nextAction==0||now<table.nextAction)return false;
        table.nextAction=0;
        if(phase==Phase.DEALING){
            changed(op,"betting",bankerSeat);
            beginBettingPhase(nextAfter(bankerSeat,actionSeats()));
            unlockFireproof();
            openOperationWindow();
            return true;
        }
        if(!betweenHands()||!enoughPlayers()){
            changed(op,"waiting",-1);
            phase=round==0?Phase.WAITING:Phase.ROUND_SETTLEMENT;
        } else if(phase!=Phase.BASE_AND_MANGO){
            changed(op,"base-mango",-1);
            phase=Phase.BASE_AND_MANGO;
            table.nextAction=now+2000;
        } else {
            table.departed.clear();
            if(!rules.loop())for(int seat:List.copyOf(table.reservations.keySet())) {
                long actor=players.get(seat);
                release(seat);
                table.departed.put(actor,stateVersion+1);
            }
            startRound();
        }
        return true;
    }
    private void projectTable(Map<String,Object> out,long viewer,int seat) {
        out.put("presetBetTypes",presetBetTypes.containsKey(seat)?Map.of(seat,presetBetTypes.get(seat)):Map.of());
        out.put("canSit",seat<0&&acceptingSeats()&&players.size()<rules.maxPlayers());
        out.put("canStand",canStandNow(seat));
        out.put("seatConfirmationDeadlines",Map.copyOf(table.reservations));
        out.put("nextActionAt",table.nextAction);
        out.put("serverTime",time.epochMillis());
        out.put("settlementMode",rules.endMode().name());
        out.put("endReason",table.endReason);
        out.put("poolRefunds",table.refunds);
        var cycle=table.cycles.get(seat);
        boolean retained=seatRetentionDeadlineEpochMillis.containsKey(seat);
        out.put("viewerStatus",seat<0?"SPECTATOR":cycle==null?"RESERVED":
            cycle.settled?"SETTLED":retained?"REBUY":participating(seat)?"PLAYING":"WAITING");
        out.put("canRebuy",retained&&cycle!=null&&!cycle.settled);
        out.put("canRenew",retained&&cycle!=null&&cycle.settled&&rules.loop());
        if(cycle!=null)out.put("playerSession",cycle.snapshot());
        if(rules.loop()&&table.summaries.containsKey(viewer))out.put("playerSettlement",table.summaries.get(viewer));
        if(!rules.loop()&&phase==Phase.FINISHED)out.put("roomSettlement",Map.copyOf(table.summaries));
        if(betweenHands() || phase==Phase.FINISHED){
            // Scores have already been settled. Keep the wager history for the
            // settlement view, but it is no longer money reserved for betting.
            out.put("viewerAvailableScore",scores.getOrDefault(seat,0L));
            out.put("followAmount",0);
            out.put("minimumRaiseTarget",0);
            out.put("betTarget",0);
            out.put("splitDelayCounts",Map.of());
            out.put("presetBetTypes",Map.of());
            if(!roundSeats.contains(bankerSeat))out.put("bankerSeat",-1);
        }
        if(phase==Phase.BASE_AND_MANGO){
            // The real banker cursor and last hand remain in authority for
            // rotation, history and possible return to the settlement screen.
            out.put("bankerSeat",-1);
            out.put("lastDelta",Map.of());
            out.put("handPlayers",Map.of());
            out.put("roundSeats",List.of());
            out.put("lastBaseRefund",0L);
            out.put("lastUnallocatedDroppedStake",0L);
            var eligible=fundedSeats();
            Map<Integer,Integer> preview=new LinkedHashMap<>(),base=new LinkedHashMap<>();
            eligible.keySet().forEach(s->{preview.put(s,requiredMango(s));base.put(s,1);});
            out.put("mangos",preview);
            out.put("bases",base);
            out.put("hands",Map.of());
            out.put("bets",Map.of());
            out.put("committed",Map.of());
            out.put("lastBetActions",Map.of());
            for(String key:List.of("splitSeats","allInSeats","droppedSeats","threeFlowerSeats"))out.put(key,List.of());
        }
    }

    private boolean roomSocialTextMuted;
    CxSession(long roomId,long ownerId,long seed,CxRules rules,boolean explicitTextMute) {
        this(roomId,ownerId,seed,rules);
        roomSocialTextMuted=explicitTextMute;
    }
    public CxSession(long roomId,long ownerId,long seed,CxRules rules){this(roomId,ownerId,seed,rules,AuthoritativeTimeSource.systemUtc());}
    CxSession(long roomId,long ownerId,long seed,CxRules rules,AuthoritativeTimeSource time){this(roomId,ownerId,seed,rules,time,SeededGameRandomSource.create().seed());}
    CxSession(long roomId,long ownerId,long seed,CxRules rules,AuthoritativeTimeSource time,long seatRandomSeed){this.roomId=roomId;this.ownerId=ownerId;this.seed=seed;this.rules=Objects.requireNonNull(rules);this.time=Objects.requireNonNull(time);this.seatRandomSeed=seatRandomSeed;}
    static long seatDrawSeed(long seatRandomSeed,long sequence){long value=seatRandomSeed^SEAT_RANDOM_DOMAIN^Long.rotateLeft(sequence,21);value=(value^(value>>>30))*0xbf58476d1ce4e5b9L;value=(value^(value>>>27))*0x94d049bb133111ebL;return value^(value>>>31);}
    /** Reserves the authenticated seat and carry; this never marks first-round readiness. */
    public synchronized void sit(int ignoredSeat,long playerId,String op){sit(playerId,100L,op);}
    public synchronized void sit(int ignoredSeat,long playerId,long carryScore,String op){sit(playerId,carryScore,op);}
    public synchronized void sit(long playerId,long carryScore,String op){
        Integer occupiedSeat=validateSitCarry(playerId,carryScore,op);
        if(occupiedSeat!=null){
            carryScores.put(occupiedSeat,carryScore);scores.put(occupiedSeat,carryScore);seatRetentionDeadlineEpochMillis.remove(occupiedSeat);changed(op,"sit-confirm",occupiedSeat);if(rules.modern()){reserveOrConfirm(occupiedSeat,playerId,carryScore,true,op);return;}applyCarry(requestCarry(Kind.CONFIRM,occupiedSeat,playerId,carryScore,op));
            LOG.info("[CX] reserved seat confirmed roomId={} playerId={} seatId={} carryScore={} operationId={} stateVersion={}",roomId,playerId,occupiedSeat,carryScore,op,stateVersion);
            return;
        }
        int seat=SEAT_ALLOCATOR.allocate(rules.maxPlayers(),Set.copyOf(players.keySet()),
                new SeededGameRandomSource(seatDrawSeed(seatRandomSeed,seatRandomSequence)));
        players.put(seat,playerId);seatRandomSequence++;carryScores.put(seat,carryScore);scores.put(seat,carryScore);winCounts.put(seat,0);loseCounts.put(seat,0);changed(op,"sit",seat);if(rules.modern()){reserveOrConfirm(seat,playerId,carryScore,false,op);return;}applyCarry(requestCarry(Kind.INITIAL,seat,playerId,carryScore,op));
        if(carryScore==0)seatRetentionDeadlineEpochMillis.put(seat,Math.addExact(time.epochMillis(),Duration.ofSeconds(rules.seatRetentionSeconds()).toMillis()));
        LOG.info("[CX] sit accepted roomId={} playerId={} seatId={} carryScore={} operationId={} stateVersion={}",roomId,playerId,seat,carryScore,op,stateVersion);
    }
    private RuntimeException sitRejected(String code,int seat,long playerId,String op,boolean invalid){LOG.warn("[CX] sit rejected code={} roomId={} playerId={} seatId={} operationId={} stateVersion={}",code,roomId,playerId,seat,op,stateVersion);String message="[CX] "+code+" roomId="+roomId+" playerId="+playerId+" seatId="+seat;return invalid?new IllegalArgumentException(message):new IllegalStateException(message);}
    private Map<Integer,Long> fundedSeats() {
        Map<Integer,Long> funded = new LinkedHashMap<>();
        players.forEach((seat, player) -> { if (canFundNextRound(seat)) funded.put(seat, player); });
        return funded;
    }

    private boolean firstRoundReady() {
        return phase == Phase.WAITING && round == 0
                && FirstRoundReadiness.allReady(ready, fundedSeats().keySet(), rules.startPlayers());
    }

    private void firstReady(int seat, long playerId, boolean value, String op) {
        mutating(op);
        if (rules.modern() || phase != Phase.WAITING || round != 0) throw new IllegalStateException("CX_READY_NOT_ALLOWED");
        FirstRoundReadiness.record(ready, fundedSeats(), seat, playerId, value);
        if (firstRoundReady()) {
            operations.add(op);
            startRound();
        } else {
            changed(op, "first-ready", seat);
        }
    }
    /** XQP PREBET: a non-current player may toggle automatic REST(1) or DROP(2). */
    public synchronized void presetBet(int seat,int type,String op){mutating(op);requireSeat(seat);if(!roundSeats.contains(seat)||phase!=Phase.BETTING||currentSeat==seat||dropped.contains(seat)||allInSeats.contains(seat)||type<0||type>2)throw new IllegalStateException("CX preset bet unavailable");presetBetTypes.put(seat,type);changed(op,"presetBet:"+type,seat);}
    public synchronized void bet(int seat,BetAction action,int amount,String op){
        mutating(op);
        requireTurn(seat,Phase.BETTING);
        Objects.requireNonNull(action,"action");
        int previous=bets.getOrDefault(seat,0);
        long available=availableScore(seat);
        if(!allowedBetActions(seat).contains(action.name()))
            throw new IllegalArgumentException("CX unavailable bet: "+action);
        if(action==BetAction.DROP)dropped.add(seat);
        if(isWager(action)){
            long target=switch(action){
                case FOLLOW -> followTarget();
                case RAISE -> amount;
                case ALL_IN -> previous+available;
                default -> throw new IllegalArgumentException("invalid CX wager");
            };
            long increment=target-previous;
            if(increment<=0||increment>available||target>Integer.MAX_VALUE
                    ||(action==BetAction.RAISE&&target<minimumRaiseTarget()))
                throw new IllegalArgumentException("invalid CX wager");
            // Following or raising with the last chip closes this seat just like an explicit knock.
            if(increment==available)action=BetAction.ALL_IN;
            int total=(int)target;
            if(!wagered()||total>betTarget)betTarget=total;
            bets.put(seat,total);
            committed.merge(seat,(int)increment,Math::addExact);
            if(action==BetAction.ALL_IN)allInSeats.add(seat);
        }
        lastBetActions.put(seat,action);
        changed(op,"bet:"+action,seat);
        advanceBetting(seat);
        unlockFireproof();
        openOperationWindow();
    }

    private static boolean isWager(BetAction action){
        return action==BetAction.FOLLOW||action==BetAction.RAISE||action==BetAction.ALL_IN;
    }

    private boolean wagered(){
        return lastBetActions.values().stream().anyMatch(CxSession::isWager);
    }

    private boolean forcedOpening(){
        return rules.eachPlayerMustFollow()&&phaseActedSeats.isEmpty()
                &&currentSeat>=0&&hands.get(currentSeat).size()==2;
    }

    private long totalMango(){
        return mangoPool+roundSeats.stream().mapToLong(s->mangos.getOrDefault(s,0)).sum();
    }

    private long openingWithBase(){
        // XQP carries the one-point base even when both players followed for zero.
        if(streetStart>0||hands.values().stream().anyMatch(hand->hand.size()>2))
            return 2L*(streetStart+1L);
        return rules.eachPlayerMustFollow()||!rules.everyHandMango()?rules.openingBet():totalMango();
    }

    private boolean comparisonOpen(){
        return wagered()&&betTarget-streetStart+1L>=openingWithBase();
    }

    private static int cappedTarget(long value){
        return (int)Math.clamp(value,0L,Integer.MAX_VALUE);
    }
    public synchronized void addCard(int seat,String op){mutating(op);requireTurn(seat,Phase.ADD_CARD);List<Integer> hand=new ArrayList<>(hands.get(seat));hand.add(drawCard());hands.put(seat,List.copyOf(hand));if(hand.size()==3&&evaluator.isThreeFlower(hand))threeFlowerSeats.add(seat);changed(op,"addCard",seat);if(activeSeats().size()<=1){phase=Phase.REVEAL;settle();return;}advanceOr(seat,hand.size()>=4?Phase.SPLITTING:Phase.BETTING);if(phase==Phase.BETTING)beginBettingPhase();else if(phase==Phase.SPLITTING)currentSeat=activeSeats().stream().filter(s->!split.contains(s)).findFirst().orElse(-1);openOperationWindow();}
    public synchronized void split(int seat,List<Integer> ordered,String op){mutating(op);requireSeat(seat);if(phase!=Phase.SPLITTING||dropped.contains(seat)||threeFlowerSeats.contains(seat)||split.contains(seat)||!splitDeadlineEpochMillis.containsKey(seat)||!sameCards(hands.get(seat),ordered))throw new IllegalArgumentException("invalid CX split");List<Integer>canonical=evaluator.bigLeftOrder(ordered,rules.earthNineKing());splitDealOrder.put(seat,List.copyOf(hands.get(seat)));hands.put(seat,canonical);split.add(seat);splitDeadlineEpochMillis.remove(seat);changed(op,"split",seat);LOG.info("[CX] split canonicalized big-left roomId={} playerId={} seatId={} operationId={} stateVersion={} bigCards={} smallCards={}",roomId,players.get(seat),seat,op,stateVersion,canonical.subList(0,2),canonical.subList(2,4));if(split.containsAll(activeSeats())){phase=Phase.REVEAL;settle();return;}currentSeat=activeSeats().stream().filter(s->!split.contains(s)).findFirst().orElse(-1);}
    /** XQP delay-split equivalent: extend only the caller's live split window and enforce the configured limit. */
    /** Only a successful mutation in this exact turn may bill a split extension. */
    public synchronized int confirmedSplitDelayCost(GameCommandRequest request) {
        if (!CxGameProvider.isSplitDelay(request) || request.roomId()!=roomId
                || !CxRules.VERSION.equals(request.playVersion()) || events.isEmpty()
                || !(events.getLast() instanceof Map<?,?> event)
                || !"delaySplit".equals(event.get("type"))
                || !request.requestId().equals(event.get("operationId"))
                || !Integer.valueOf(request.seatId()).equals(event.get("seat"))
                || !Long.valueOf(stateVersion).equals(event.get("stateVersion"))) {
            throw new IllegalStateException("CX split extension not accepted");
        }
        requireAuthenticatedSeat(request,Long.parseLong(request.authenticatedUserId()));
        return rules.splitExtensionRoomCards();
    }
    public synchronized void delaySplit(int seat,String op){mutating(op);requireSeat(seat);long deadline=splitDeadlineEpochMillis.getOrDefault(seat,0L);if(phase!=Phase.SPLITTING||split.contains(seat)||threeFlowerSeats.contains(seat)||deadline<=time.epochMillis())throw new IllegalStateException("CX split delay unavailable");int used=splitDelayCounts.getOrDefault(seat,0);if(used>=rules.splitExtensionLimit())throw new IllegalStateException("CX split delay limit reached");splitDelayCounts.put(seat,used+1);splitDeadlineEpochMillis.put(seat,Math.addExact(deadline,Duration.ofSeconds(rules.splitExtensionSeconds()).toMillis()));changed(op,"delaySplit",seat);}
    private boolean timeoutTrustee;
    CxSession withTimeoutTrustee(Object value){
        timeoutTrustee=value instanceof Number n && n.intValue()>0;
        return this;
    }

    // Keep normal end-of-match settlement on the existing completion path.
    @Override public boolean isTerminal(){return rules.modern()&&phase==Phase.FINISHED&&time.epochMillis()>=terminalDeadlineEpochMillis;}
    @Override public String terminalReason(){return isTerminal()?"MATCH_COMPLETED":"";}

    @Override public synchronized boolean tickLifecycle(java.time.Instant now){
        if(!rules.modern()&&!timeoutTrustee)return false;
        String op="cx-auto-"+roomId+"-"+stateVersion;
        if(rules.modern()&&tickTable(now.toEpochMilli(),op))return true;
        if(phase==Phase.SPLITTING){
            if(!timeoutTrustee)return false;
            for(var entry:splitDeadlineEpochMillis.entrySet()){
                int seat=entry.getKey();
                if(entry.getValue()<=now.toEpochMilli() && !split.contains(seat)
                        && !dropped.contains(seat) && !threeFlowerSeats.contains(seat)){
                    split(seat,evaluator.automaticSplit(hands.get(seat),rules.earthNineKing()),op);
                    return true;
                }
            }
            return false;
        }
        if(rules.modern()&&phase==Phase.BETTING&&currentSeat>=0){
            int preset=presetBetTypes.getOrDefault(currentSeat,0);
            boolean firstFollow=forcedOpening();
            boolean hosted=timeoutTrustee&&hostingSeats.contains(currentSeat);
            if(firstFollow || hosted || preset!=0) {
                var allowed=allowedBetActions(currentSeat);
                BetAction action=null;
                if(preset==1 && allowed.contains("REST"))action=BetAction.REST;
                else if(preset==2 && allowed.contains("DROP"))action=BetAction.DROP;
                else if(firstFollow && allowed.size()==1)action=BetAction.valueOf(allowed.getFirst());
                else if(hosted)action=timeoutAction(allowed);
                if(action!=null){
                    presetBetTypes.remove(currentSeat);
                    bet(currentSeat,action,0,op);
                    return true;
                }
            }
        }
        if(!operationDeadline.open() || now.isBefore(operationDeadline.deadline())
                || currentSeat!=operationDeadline.seatId())return false;
        if(phase==Phase.ADD_CARD){addCard(currentSeat,op);return true;}
        if(phase!=Phase.BETTING || !timeoutTrustee)return false;
        var action=timeoutAction(allowedBetActions(currentSeat));
        if(action==null)return false;
        if(rules.modern()&&timeoutCounts.merge(currentSeat,1,Integer::sum)>=rules.autoOperateAfterTimeouts())
            hostingSeats.add(currentSeat);
        bet(currentSeat,action,0,op);
        return true;
    }

    private static BetAction timeoutAction(List<String> allowed) {
        for(var action:List.of(BetAction.REST,BetAction.DROP,BetAction.FOLLOW,BetAction.ALL_IN))
            if(allowed.contains(action.name()))return action;
        return null;
    }

    public synchronized void timeout(int seat,String op){
        long now=time.epochMillis();
        if(rules.modern())throw new IllegalStateException("CX server timer");
        long seatDeadline=seatRetentionDeadlineEpochMillis.getOrDefault(seat,0L);
        if(seatDeadline>0&&now>=seatDeadline){mutating(op);changed(op,"seat-retention-expired",seat);removeSeatOccupancyState(seat);LOG.info("[CX] depleted seat expired roomId={} seatId={} operationId={} stateVersion={}",roomId,seat,op,stateVersion);return;}
        // A countdown is advisory for a human turn. The legacy timeout command
        // remains available only for authority-assigned room lifecycle deadlines.
        throw new IllegalStateException("no expired matching CX lifecycle deadline");
    }
    private void startRound(){
        long now=time.epochMillis();
        if(roomStartedAtEpochMillis==0){roomStartedAtEpochMillis=now;roomEndsAtEpochMillis=rules.endMode()==CxRules.EndMode.DURATION_MINUTES?now+Duration.ofMinutes(rules.endValue()).toMillis():0;}
        if(rules.endMode()==CxRules.EndMode.ROUND_COUNT&&round>=rules.endValue()){finishRoom();return;}
        roundSettlementDeadlineEpochMillis=0;
        roundSettlementTriggerSeat=-1;
        roundSeats.clear();
        for(int seat:players.keySet())if(canFundNextRound(seat))roundSeats.add(seat);
        if(roundSeats.size()<2){finishRoom();return;}
        bankerSeat=nextBankerSeat(roundSeats);
        Set<Integer>nextRoundSeats=new LinkedHashSet<>(roundSeats);
        resetRoundDisplayState();
        roundSeats.addAll(nextRoundSeats);
        round++;streetStart=0;lastBaseRefund=0;lastUnallocatedDroppedStake=0;betTarget=0;deck.clear();deck.addAll(CX_DECK);new SeededGameRandomSource(seed+round).shuffle(deck);deckCursor=0;
        for(int seat:roundSeats){int mango=requiredMango(seat);int openingCommit=Math.addExact(1,mango);if(scores.getOrDefault(seat,0L)<=openingCommit)continue;bases.put(seat,1);mangos.put(seat,mango);committed.put(seat,openingCommit);playedSeats.add(seat);hands.put(seat,List.of(drawCard(),drawCard()));if(rules.fireproofCard())fireproofSeats.add(seat);useCarry(seat);}
        roundSeats.retainAll(hands.keySet());if(roundSeats.size()<2){finishRoom();return;}if(rules.modern()){
            var dealt=new LinkedHashMap<Integer,Long>();
            roundSeats.forEach(seat->dealt.put(seat,players.get(seat)));
            table.deal(dealt,round,now,mangoPool,rules);
            lastDelta=Map.of();
            phase=Phase.DEALING;
            currentSeat=-1;
            table.nextAction=now+500;
            operationDeadline=OperationDeadline.none();
            stateVersion++;
            return;
        }
        events.add(Map.of("type","deal","stateVersion",stateVersion+1,"bankerSeat",bankerSeat));beginBettingPhase(nextAfter(bankerSeat,actionSeats()));unlockFireproof();stateVersion++;commitSceneOpening();openOperationWindow();LOG.info("[CX] round banker selected roomId={} roundNo={} bankerSeat={} bankerPlayerId={} stateVersion={}",roomId,round,bankerSeat,players.get(bankerSeat),stateVersion);
    }
    /** First round is random; NewServer subsequently advances toward larger physical seat IDs. */
    private int nextBankerSeat(Set<Integer> eligible){List<Integer>seats=eligible.stream().sorted().toList();if(seats.isEmpty())return -1;if(round==0||bankerSeat<0)return seats.get(new SeededGameRandomSource(seed^roomStartedAtEpochMillis).nextInt(seats.size()));for(int seat:seats)if(seat>bankerSeat)return seat;return seats.getFirst();}
    private void finishRoom(){openTerminalRetention();stateVersion++;LOG.info("[CX] terminal retention opened roomId={} roundNo={} stateVersion={} deadlineEpochMillis={} playerCount={}",roomId,round,stateVersion,terminalDeadlineEpochMillis,players.size());}
    /** Initializes the single authoritative terminal window without owning the caller's version transition. */
    private void openTerminalRetention(){
        if(rules.modern()){
            hostingSeats.clear();
            timeoutCounts.clear();
        }
        abortUnopenedScene("TERMINAL");terminateAllUnusedCarry();phase=Phase.FINISHED;currentSeat=-1;operationDeadline=OperationDeadline.none();restartCarryScores.clear();terminalDeadlineEpochMillis=Math.addExact(time.epochMillis(),Duration.ofSeconds(rules.seatRetentionSeconds()).toMillis());}
    private void restart(int seat,long playerId,long carryScore,String op){
        if(rules.modern())throw new IllegalStateException("CX completed fixed match");
        terminalMutation(seat,playerId,carryScore,op);validateSceneRequest(op);new Proposal(op,roomId,playerId,seat,carryScore,Kind.RESTART);restartCarryScores.put(seat,carryScore);changed(op,"restart-ready",seat);requestCarry(Kind.RESTART,seat,playerId,carryScore,op);acceptSceneRequest(op,playerId,seat);
        LOG.info("[CX] terminal continue accepted roomId={} playerId={} seatId={} carryScore={} operationId={} stateVersion={} readyCount={}",roomId,playerId,seat,carryScore,op,stateVersion,restartCarryScores.size());
        if(restartCarryScores.size()<rules.startPlayers())return;
        Set<Integer>retained=new LinkedHashSet<>(restartCarryScores.keySet());
        players.keySet().removeIf(s->!retained.contains(s));ready.retainAll(retained);carryScores.keySet().retainAll(retained);scores.keySet().retainAll(retained);winCounts.keySet().retainAll(retained);loseCounts.keySet().retainAll(retained);
        restartCarryScores.forEach((s,value)->{carryScores.put(s,value);scores.put(s,value);winCounts.put(s,0);loseCounts.put(s,0);String attempt=pendingCarryBySeat.get(s);if(attempt!=null)applyCarry(carryAttempts.get(attempt));});
        applyPendingScene();resetRoomSeries();
        // Every retained player explicitly used the existing terminal Restart action.
        ready.clear();
        ready.addAll(fundedSeats().keySet());
        if (firstRoundReady()) startRound();
        else openTerminalRetention();
    }
    private void rebuy(int seat,long playerId,long carryScore,String op){validateRebuyCarry(seat,playerId,carryScore,op);if(rules.modern()){supplement(seat,playerId,carryScore,op);return;}long minimumExclusive=Math.addExact(1L,requiredMango(seat));carryScores.put(seat,carryScore);scores.put(seat,carryScore);seatRetentionDeadlineEpochMillis.remove(seat);changed(op,"rebuy",seat);applyCarry(requestCarry(Kind.REBUY,seat,playerId,carryScore,op));LOG.info("[CX] depleted seat rebuy accepted roomId={} playerId={} seatId={} carryScore={} minimumExclusive={} operationId={} stateVersion={}",roomId,playerId,seat,carryScore,minimumExclusive,op,stateVersion);}
    private void stand(int seat,long playerId,String op){if(rules.modern()){requestStand(seat,playerId,op);return;}if(players.get(seat)==null||players.get(seat)!=playerId)throw new IllegalArgumentException("[CX] authenticated seat mismatch");if(phase!=Phase.WAITING&&phase!=Phase.ROUND_SETTLEMENT&&phase!=Phase.FINISHED)throw new IllegalStateException("[CX] stand unavailable during active hand");if(phase==Phase.ROUND_SETTLEMENT&&!mayStand(seat))throw new IllegalStateException("[CX] stand disallowed by room rules");if(phase==Phase.FINISHED)terminalMutation(seat,playerId,0L,op);else mutating(op);changed(op,"stand",seat);removeSeatOccupancyState(seat);removeSeatDisplayState(seat);LOG.info("[CX] stand accepted roomId={} playerId={} seatId={} operationId={} phase={} stateVersion={} playerCount={}",roomId,playerId,seat,op,phase,stateVersion,players.size());}
    private boolean mayStand(int seat){return rules.standPolicy()==CxRules.StandPolicy.EVERYONE||(rules.standPolicy()==CxRules.StandPolicy.LOSER_ONLY&&scores.getOrDefault(seat,0L)<=carryScores.getOrDefault(seat,0L));}
    private void removeSeatOccupancyState(int seat){abortSceneRequest(pendingSceneBySeat.remove(seat),"SEAT_REMOVED");terminateUnusedCarry(pendingCarryBySeat.remove(seat));terminateUnusedCarry(appliedCarryBySeat.remove(seat));players.remove(seat);ready.remove(seat);scores.remove(seat);carryScores.remove(seat);restartCarryScores.remove(seat);winCounts.remove(seat);loseCounts.remove(seat);seatRetentionDeadlineEpochMillis.remove(seat);hostingSeats.remove(seat);}
    private void removeSeatDisplayState(int seat){splitDealOrder.remove(seat);fireproofSeats.remove(seat);if(mangoExemptSeat==seat)mangoExemptSeat=-1;hands.remove(seat);committed.remove(seat);bases.remove(seat);mangos.remove(seat);bets.remove(seat);presetBetTypes.remove(seat);mangoCursors.remove(seat);lastBetActions.remove(seat);timeoutCounts.remove(seat);splitDelayCounts.remove(seat);splitDeadlineEpochMillis.remove(seat);dropped.remove(seat);split.remove(seat);threeFlowerSeats.remove(seat);playedSeats.remove(seat);roundSeats.remove(seat);allInSeats.remove(seat);phaseActedSeats.remove(seat);}
    private void resetRoundDisplayState(){splitDealOrder.clear();fireproofSeats.clear();hands.clear();committed.clear();bases.clear();mangos.clear();bets.clear();presetBetTypes.clear();lastBetActions.clear();if(!rules.modern())timeoutCounts.clear();splitDelayCounts.clear();splitDeadlineEpochMillis.clear();dropped.clear();split.clear();threeFlowerSeats.clear();roundSeats.clear();allInSeats.clear();phaseActedSeats.clear();}
    private void terminalMutation(int seat,long playerId,long carryScore,String op){if(op==null||op.isBlank()||operations.contains(op)||phase!=Phase.FINISHED)throw new IllegalStateException("[CX] terminal action unavailable");if(players.get(seat)==null||players.get(seat)!=playerId)throw new IllegalArgumentException("[CX] authenticated seat mismatch");if(time.epochMillis()>=terminalDeadlineEpochMillis)throw new IllegalStateException("[CX] terminal retention expired");if(carryScore<0||carryScore>1_000_000_000L)throw new IllegalArgumentException("[CX] invalid carry score");}
    private void resetRoomSeries(){splitDealOrder.clear();fireproofSeats.clear();mangoExemptSeat=-1;lastBaseRefund=0;lastUnallocatedDroppedStake=0;for(String id:List.copyOf(pendingCarryBySeat.values()))terminateUnusedCarry(id);pendingCarryBySeat.clear();round=0;roomStartedAtEpochMillis=0;roomEndsAtEpochMillis=0;terminalDeadlineEpochMillis=0;roundSettlementDeadlineEpochMillis=0;roundSettlementTriggerSeat=-1;mangoPool=0;upMangoLevel=0;lastMangoEvent="NONE";lastDelta=Map.of();playedSeats.clear();roundSeats.clear();hands.clear();committed.clear();bases.clear();mangos.clear();bets.clear();presetBetTypes.clear();mangoCursors.clear();lastBetActions.clear();allInSeats.clear();dropped.clear();split.clear();threeFlowerSeats.clear();phaseActedSeats.clear();timeoutCounts.clear();splitDelayCounts.clear();hostingSeats.clear();splitDeadlineEpochMillis.clear();seatRetentionDeadlineEpochMillis.clear();deck.clear();deckCursor=0;betTarget=0;currentSeat=-1;bankerSeat=-1;restartCarryScores.clear();phase=Phase.WAITING;operationDeadline=OperationDeadline.none();}
    private void beginBettingPhase(){beginBettingPhase(nextAfter(bankerSeat,actionSeats()));}
    private void beginBettingPhase(int firstSeat){
        phase=Phase.BETTING;
        phaseActedSeats.clear();
        lastBetActions.clear();
        streetStart=activeSeats().stream().mapToInt(s->bets.getOrDefault(s,0)).max().orElse(0);
        betTarget=cappedTarget(streetStart+Math.max(1,openingWithBase()-1));
        currentSeat=actionSeats().contains(firstSeat)?firstSeat:nextAfter(firstSeat,actionSeats());
        if(currentSeat<0&&shouldAutoDealAfterAllIn(activeSeats()))autoDealToSplit(activeSeats());
        else handleNextAction();
    }

    // Three flowers make a rule-driven move in turn order, independent of timeout hosting.
    private void handleNextAction(){
        if(currentSeat>=0&&threeFlowerSeats.contains(currentSeat)){
            int seat=currentSeat;
            boolean rest=mayRest(seat)&&!phaseActedSeats.contains(seat);
            if(!rest)dropped.add(seat);
            lastBetActions.put(seat,rest?BetAction.REST:BetAction.DROP);
            advanceBetting(seat);
        } else applyPresetIfPossible();
    }
    private void applyPresetIfPossible(){if(rules.modern())return;while(phase==Phase.BETTING&&currentSeat>=0){int type=presetBetTypes.getOrDefault(currentSeat,0);if(type==0)break;if(type==1&&mayRest(currentSeat)){presetBetTypes.put(currentSeat,0);bet(currentSeat,BetAction.REST,0,"auto-prebet-"+round+"-"+stateVersion+"-"+currentSeat);}else if(type==2){presetBetTypes.put(currentSeat,0);bet(currentSeat,BetAction.DROP,0,"auto-prebet-"+round+"-"+stateVersion+"-"+currentSeat);}else break;}}
    private boolean mayRest(int seat){if(hands.get(seat).size()==2&&!rules.firstRoundCanRest())return false;List<Integer>acted=new ArrayList<>(phaseActedSeats);for(int i=acted.size()-1;i>=0;i--){int prior=acted.get(i);if(dropped.contains(prior))continue;return lastBetActions.get(prior)==BetAction.REST;}return true;}
    private long availableScore(int seat){return Math.max(0L,scores.getOrDefault(seat,0L)-committed.getOrDefault(seat,0));}
    private void advanceBetting(int actedSeat){
        phaseActedSeats.remove(actedSeat);
        phaseActedSeats.add(actedSeat);
        List<Integer> active=activeSeats();
        boolean beat=active.size()==1&&rules.beatMango()&&hands.get(active.getFirst()).size()==2
                &&lastBetActions.get(active.getFirst())!=BetAction.REST;
        // Check rest/drop before a sole survivor wins: a player who checked did not beat the table.
        if(!beat&&!active.isEmpty()&&active.stream().allMatch(s->lastBetActions.get(s)==BetAction.REST)){
            phase=Phase.REVEAL;
            settleRest();
            return;
        }
        if(active.size()<=1){
            phase=Phase.REVEAL;
            if(beat){raiseMango("BEAT");mangoExemptSeat=active.getFirst();}
            settle(beat);
            return;
        }
        if(shouldAutoDealAfterAllIn(active)){autoDealToSplit(active);return;}
        List<Integer> remaining=actionSeats().stream()
                .filter(s->!phaseActedSeats.contains(s)||bets.getOrDefault(s,0)<betTarget).toList();
        if(remaining.isEmpty()){
            if(active.stream().allMatch(seat->hands.get(seat).size()>=4))beginSplitting(active);
            else dealNextCardRound(active);
            return;
        }
        currentSeat=nextAfter(actedSeat,remaining);
        handleNextAction();
    }
    /** XQP addPoker(1): a closed betting round makes the server deal one card to every survivor. */
    private void dealNextCardRound(List<Integer> active){
        phase=Phase.ADD_CARD;phaseActedSeats.clear();int first=-1,bestOrder=Integer.MAX_VALUE;
        for(int seat:seatsAfter(bankerSeat,active)){
            List<Integer> hand=new ArrayList<>(hands.get(seat));
            if(hand.size()<4){int card=drawCard();hand.add(card);
                if(!allInSeats.contains(seat)&&evaluator.singleOrder(card)<bestOrder){bestOrder=evaluator.singleOrder(card);first=seat;}}
            hands.put(seat,List.copyOf(hand));
            if(evaluator.isThreeFlower(hand))threeFlowerSeats.add(seat);else threeFlowerSeats.remove(seat);
        }
        lastBetActions.clear();beginBettingPhase(first);
    }
    private List<Integer> actionSeats(){return activeSeats().stream().filter(s->!allInSeats.contains(s)).toList();}
    private static int nextAfter(int seat,List<Integer> seats){return seats.stream().filter(s->s>seat).findFirst().orElse(seats.isEmpty()?-1:seats.getFirst());}
    private static List<Integer> seatsAfter(int seat,Collection<Integer> seats){List<Integer> ordered=new ArrayList<>(seats);ordered.sort(Comparator.comparingInt((Integer s)->s>seat?0:1).thenComparingInt(Integer::intValue));return ordered;}
    /** Reference unmasks the current player and the next valid player in the first betting round. */
    private boolean visibleDuringDeal(int seat){
        if(phase!=Phase.DEALING)return false;
        List<Integer> seats=actionSeats();
        int first=nextAfter(bankerSeat,seats);
        return seat==first||seat==nextAfter(first,seats);
    }
    private void unlockFireproof(){
        if(!rules.fireproofCard()||phase!=Phase.BETTING||currentSeat<0||hands.get(currentSeat).size()!=2)return;
        fireproofSeats.remove(currentSeat);
        int next=nextAfter(currentSeat,roundSeats.stream().sorted().toList());if(next>=0)fireproofSeats.remove(next);
    }
    /** XQP checkOver/addPoker(Integer.MAX_VALUE): all-in closes action and deals every survivor to four cards. */
    private boolean shouldAutoDealAfterAllIn(List<Integer> active){
        if(allInSeats.isEmpty())return false;
        List<Integer>nonAllIn=active.stream().filter(s->!allInSeats.contains(s)).toList();
        if(nonAllIn.isEmpty())return true;
        int maxAllIn=allInSeats.stream().filter(active::contains).mapToInt(s->bets.getOrDefault(s,0)).max().orElse(0);
        return nonAllIn.size()==1&&bets.getOrDefault(nonAllIn.getFirst(),0)>=maxAllIn;
    }
    private void autoDealToSplit(List<Integer> active){
        for(int seat:seatsAfter(bankerSeat,active)){
            List<Integer>hand=new ArrayList<>(hands.get(seat));
            while(hand.size()<4)hand.add(drawCard());if(evaluator.isThreeFlower(hand))threeFlowerSeats.add(seat);else threeFlowerSeats.remove(seat);
            hands.put(seat,List.copyOf(hand));
        }
        phaseActedSeats.clear();
        List<Integer>splitCandidates=activeSeats();
        if(splitCandidates.isEmpty()){phase=Phase.REVEAL;settle();return;}
        beginSplitting(splitCandidates);
    }
    private void beginSplitting(List<Integer> candidates){phase=Phase.SPLITTING;operationDeadline=OperationDeadline.none();long deadline=Math.addExact(time.epochMillis(),Duration.ofSeconds(rules.splitSeconds()).toMillis());for(int seat:candidates){if(threeFlowerSeats.contains(seat)){split.add(seat);continue;}splitDeadlineEpochMillis.put(seat,deadline);}if(split.containsAll(activeSeats())){phase=Phase.REVEAL;settle();return;}currentSeat=candidates.stream().filter(s->!split.contains(s)).findFirst().orElse(-1);}
    private void settle(){settle(false);}
    private void settle(boolean keepRaisedMango){List<CxSettlementEngine.Player>input=new ArrayList<>();for(int seat:roundSeats){long playerId=players.get(seat);boolean drop=dropped.contains(seat),flower=threeFlowerSeats.contains(seat)||evaluator.isThreeFlower(hands.get(seat));CxHandEvaluator.SplitRank rank=drop||flower||hands.get(seat).size()!=4?null:evaluator.split(hands.get(seat),rules.earthNineKing());input.add(new CxSettlementEngine.Player(seat,playerId,bases.getOrDefault(seat,1),mangos.getOrDefault(seat,rules.mangoScore()),bets.getOrDefault(seat,0),drop,flower,rank));}CxSettlementEngine.Result result=new CxSettlementEngine().settle(input,rules.headBigKeepsBase(),mangoPool,!keepRaisedMango||activeSeats().stream().anyMatch(lastBetActions::containsKey));mangoPool=result.mangoPool();lastBaseRefund=result.baseRefund();lastUnallocatedDroppedStake=result.unallocatedDroppedStake();if(!keepRaisedMango)clearRaisedMango();completeSettlement(result.scoreDelta());}
    private void settleRest() {
        boolean raise=rules.restMango();
        if(raise)raiseMango("REST");
        else {
            clearRaisedMango();
            lastMangoEvent="REST_NO_RAISE";
        }
        Map<Long,Long> delta=new LinkedHashMap<>();
        long contributed=0;
        for(int seat:roundSeats){
            long mango=mangos.getOrDefault(seat,raise?rules.mangoScore():0);
            delta.put(players.get(seat),-mango);
            contributed=Math.addExact(contributed,mango);
        }
        mangoPool=Math.addExact(mangoPool,contributed);
        completeSettlement(delta);
    }
    private void raiseMango(String event){lastMangoEvent=event;mangoExemptSeat=-1;if(rules.mangoRaise()>0)upMangoLevel=Math.incrementExact(upMangoLevel);roundSeats.forEach(seat->mangoCursors.put(seat,Math.max(0,upMangoLevel-1)));}
    private void clearRaisedMango(){mangoExemptSeat=-1;upMangoLevel=0;lastMangoEvent="NONE";mangoCursors.clear();}
    private int requiredMango(int seat){int base=rules.mangoScore();if(seat==mangoExemptSeat||upMangoLevel<=0)return rules.everyHandMango()?base:0;long total=0;int cursor=mangoCursors.getOrDefault(seat,0),end=rules.everyHandMango()?upMangoLevel:upMangoLevel-1;for(int level=cursor;level<end;level++){int n=Math.min(level+1,rules.mangoRaise());total=Math.addExact(total,rules.flipMode()==CxRules.FlipMode.LADDER?Math.multiplyExact((long)base,n+1):Math.multiplyExact((long)base,1L<<n));}if(rules.everyHandMango()&&!playedSeats.contains(seat))total=Math.addExact(total,base);if(total>Integer.MAX_VALUE)throw new IllegalStateException("CX mango exceeds integer range");return(int)total;}
    private void completeSettlement(Map<Long,Long>delta){if(rules.modern()){settleHand(delta);return;}delta.forEach((playerId,value)->{int seat=players.entrySet().stream().filter(e->e.getValue().equals(playerId)).findFirst().orElseThrow().getKey();scores.put(seat,scores.get(seat)+value);if(value>0)winCounts.merge(seat,1,Integer::sum);else if(value<0)loseCounts.merge(seat,1,Integer::sum);});lastDelta=Map.copyOf(delta);long now=time.epochMillis();players.keySet().forEach(seat->{if(!canFundNextRound(seat))seatRetentionDeadlineEpochMillis.putIfAbsent(seat,Math.addExact(now,Duration.ofSeconds(rules.seatRetentionSeconds()).toMillis()));else seatRetentionDeadlineEpochMillis.remove(seat);});boolean terminal=rules.endMode()==CxRules.EndMode.ROUND_COUNT?round>=rules.endValue():now>=roomEndsAtEpochMillis;if(terminal)openTerminalRetention();else{phase=Phase.ROUND_SETTLEMENT;currentSeat=-1;operationDeadline=OperationDeadline.none();roundSettlementTriggerSeat=-1;roundSettlementDeadlineEpochMillis=0;}splitDeadlineEpochMillis.clear();LOG.info("[CX] settlement completed roomId={} roundNo={} endMode={} endValue={} stateVersion={} phase={} nextRoundDeadlineEpochMillis={} nextRoundTriggerSeat={} depletedSeats={} terminalDeadlineEpochMillis={} mangoPool={} playerCount={} playerDelta={} seatScores={} seatCarryScores={}",roomId,round,rules.endMode(),rules.endValue(),stateVersion,phase,roundSettlementDeadlineEpochMillis,roundSettlementTriggerSeat,seatRetentionDeadlineEpochMillis.keySet(),terminalDeadlineEpochMillis,mangoPool,players.size(),lastDelta,scores,carryScores);}
    /** A seat is funded only when it can pay both the base and its next authoritative mango. */
    private boolean canFundNextRound(int seat){if(rules.modern()&&(seatRetentionDeadlineEpochMillis.containsKey(seat)||!table.cycles.containsKey(seat)||table.cycles.get(seat).settled))return false;return scores.getOrDefault(seat,0L)>Math.addExact(1L,requiredMango(seat));}
    private boolean canContinueAt(Instant now) {
        return phase == Phase.ROUND_SETTLEMENT && round > 0
                && (rules.endMode() == CxRules.EndMode.ROUND_COUNT ? round < rules.endValue()
                    : now.toEpochMilli() < roomEndsAtEpochMillis)
                && fundedSeats().size() >= rules.startPlayers();
    }

    @Override public Optional<AutomaticNextRoundAuthority> automaticNextRound() {
        if(rules.modern())return Optional.empty();
        return Optional.of(AutomaticNextRoundAuthority.nativeSettlement(this::nextRoundOffer, this::automaticReady, this::nativeSettledRound));
    }

    private synchronized int nativeSettledRound() {
        return (phase == Phase.ROUND_SETTLEMENT || phase == Phase.FINISHED) && !lastDelta.isEmpty() ? round : 0;
    }

    private synchronized Optional<AutomaticNextRoundAuthority.SettledRound> nextRoundOffer(Instant now) {
        if (!canContinueAt(now) || !players.keySet().equals(roundSeats) || !fundedSeats().equals(players)
                || !lastDelta.keySet().equals(new HashSet<>(players.values())))
            return Optional.empty();
        return Optional.of(new AutomaticNextRoundAuthority.SettledRound(round, players, true));
    }

    private synchronized Optional<AutomaticNextRoundAuthority.Advance> automaticReady(
            AutomaticNextRoundAuthority.SettledRound expected, Instant now) {
        if (nextRoundOffer(now).filter(expected::equals).isEmpty()) return Optional.empty();
        startRound();
        return Optional.of(new AutomaticNextRoundAuthority.Advance(round, players, false,
                new AutomaticNextRoundAuthority.ReplayFrame(round - 1, "replay.cx.lifecycle_resp",
                        AutomaticNextRoundAuthority.ReplayView.SEAT_PRIVATE)));
    }
    private void openOperationWindow(){if(phase==Phase.SPLITTING){operationDeadline=OperationDeadline.none();return;}int seat=currentSeat;if(seat<0){operationDeadline=OperationDeadline.none();return;}operationDeadline=OperationDeadline.open("cx:"+roomId+":"+(stateVersion+1)+":"+phase.name()+":"+seat,seat,Duration.ofSeconds(rules.operationSeconds()),time);}
    private int drawCard(){if(deckCursor>=deck.size())throw new IllegalStateException("CX deck exhausted");return deck.get(deckCursor++);}
    /**
     * Advances within one operation phase without inferring wraparound from the
     * current active-seat list. DROP and three-flower can remove the acting seat,
     * so comparing the next seat with the first active seat would end the phase early.
     */
    private void advanceOr(int actedSeat,Phase next){
        phaseActedSeats.add(actedSeat);
        List<Integer> active=activeSeats();
        List<Integer> remaining=active.stream().filter(s->!phaseActedSeats.contains(s)).toList();
        if(remaining.isEmpty()){
            phase=next;
            phaseActedSeats.clear();
            currentSeat=active.isEmpty()?-1:active.get(0);
            return;
        }
        currentSeat=remaining.stream().filter(s->s>actedSeat).findFirst().orElse(remaining.get(0));
    }
    private List<Integer>activeSeats(){return roundSeats.stream().filter(s->!dropped.contains(s)).sorted().toList();}
    private void requireTurn(int seat,Phase expected){requireSeat(seat);if(phase!=expected||currentSeat!=seat)throw new IllegalStateException("not CX turn");}
    private void requireSeat(int seat){if(!players.containsKey(seat))throw new IllegalArgumentException("unknown CX seat");}
    private void mutating(String op){if(op==null||op.isBlank()||operations.contains(op)||phase==Phase.FINISHED)throw new IllegalStateException("invalid/duplicate CX operation");}
    private void changed(String op,String type,int seat){if(rules.modern()) {
            // The gateway keeps durable request receipts; bound the in-memory replay tail.
            if(operations.size()>=1024)operations.remove(operations.iterator().next());
            if(events.size()>=128)events.removeFirst();
            table.departed.clear();
        }
        operations.add(op);events.add(Map.of("operationId",op,"type",type,"seat",seat,"stateVersion",stateVersion+1));stateVersion++;LOG.info("[CX] state changed roomId={} playerId={} seatId={} operationId={} action={} phase={} stateVersion={}",roomId,players.get(seat),seat,op,type,phase,stateVersion);}
    private static boolean sameCards(List<Integer>a,List<Integer>b){return a!=null&&b!=null&&a.size()==b.size()&&new HashSet<>(a).equals(new HashSet<>(b));}
    public synchronized GameCommandResult execute(GameCommandRequest r){
        if(r.roomId()!=roomId||!r.playVersion().equals(CxRules.VERSION))throw new IllegalArgumentException("CX identity mismatch");
        Map<String,Object>b=r.body().asMap();long playerId=Long.parseLong(r.authenticatedUserId());
        switch(r.msgId()){
            case"poker.chengdu2999.state_req"->{return new GameCommandResult("poker.chengdu2999.state_rsp",r.requestId(),viewFor(playerId)).withAuthorityMetadata(stateVersion,Math.max(1,stateVersion));}
case"poker.chengdu2999.sit_req"->sit(playerId,requiredLong(b,"carryScore"),r.requestId());
            case"poker.chengdu2999.ready_req"->{
                requireAuthenticatedSeat(r,playerId);
                if (r.roundNo()!=0 || !(b.get("ready") instanceof Boolean next))
                    throw new IllegalArgumentException("CX_INVALID_FIRST_READY");
                firstReady(r.seatId(),playerId,next,r.requestId());
            }
            case"poker.chengdu2999.continue_req"->{
                mutating(r.requestId());
                requireAuthenticatedSeat(r,playerId);
                if(rules.modern()||!canContinueAt(time.now()))throw new IllegalStateException("[CX] continue rejected");
                LOG.info("[CX] next round accepted roomId={} playerId={} seatId={} operationId={} roundNo={} stateVersion={}",roomId,playerId,r.seatId(),r.requestId(),round,stateVersion);
                operations.add(r.requestId());
                startRound();
            }
            case"poker.chengdu2999.restart_req"->restart(r.seatId(),playerId,requiredLong(b,"carryScore"),r.requestId());
            case"poker.chengdu2999.rebuy_req"->rebuy(r.seatId(),playerId,requiredLong(b,"carryScore"),r.requestId());
            case"poker.chengdu2999.stand_req"->stand(r.seatId(),playerId,r.requestId());
            case"poker.chengdu2999.preset_req"->{requireAuthenticatedSeat(r,playerId);presetBet(r.seatId(),number(b,"betType",0),r.requestId());}
            case"poker.chengdu2999.bet_req"->{requirePlayerOperation(r,playerId);bet(r.seatId(),BetAction.valueOf(String.valueOf(b.get("action"))),number(b,"amount",0),r.requestId());if(rules.modern())clearTrustee(r.seatId());}
            case"poker.chengdu2999.add_card_req"->{requirePlayerOperation(r,playerId);addCard(r.seatId(),r.requestId());}
            case"poker.chengdu2999.split_req"->{requireAuthenticatedSeat(r,playerId);split(r.seatId(),intList(b.get("cards")),r.requestId());}
            case"poker.chengdu2999.delay_split_req"->{requireAuthenticatedSeat(r,playerId);delaySplit(r.seatId(),r.requestId());}
            case"poker.chengdu2999.timeout_req"->{requireAuthenticatedSeat(r,playerId);timeout(r.seatId(),r.requestId());}
            default->throw new IllegalArgumentException("unsupported CX command");
        }
        if(rules.modern() && replayEvents.size()>=64)replayEvents.removeFirst();
        replayEvents.add(Map.of("version",stateVersion,"after",authoritativeState()));
        return new GameCommandResult(r.msgId().replace("_req","_rsp"),r.requestId(),viewFor(playerId)).withAuthorityMetadata(stateVersion,stateVersion);
    }
    private void requirePlayerOperation(GameCommandRequest request,long playerId){
        requireAuthenticatedSeat(request,playerId);
        // The open cursor identifies the current turn; elapsed time does not replace the requested action.
        if(!operationDeadline.open()||operationDeadline.seatId()!=request.seatId())
            throw new IllegalStateException("[CX] operation unavailable");
    }
    private void requireAuthenticatedSeat(GameCommandRequest request,long playerId){Long seatedPlayer=players.get(request.seatId());if(seatedPlayer==null||seatedPlayer!=playerId)throw new IllegalArgumentException("[CX] authenticated seat mismatch");}
    public synchronized Map<String,Object> viewFor(long viewer) {
        Map<Integer,List<Integer>> visible=new LinkedHashMap<>();
        boolean revealed=phase==Phase.REVEAL||phase==Phase.ROUND_SETTLEMENT||phase==Phase.FINISHED;
        hands.forEach((seat,hand)->{
            boolean own=Objects.equals(rules.modern()?table.dealt.get(seat):players.get(seat),viewer);
            List<Integer> display=revealed||own?hand:splitDealOrder.getOrDefault(seat,hand);
            boolean publicExtras=!split.contains(seat)||splitDealOrder.containsKey(seat);
            // Only a completed public split reveals an opponent's original two cards.
            boolean publicSplit=revealed&&split.contains(seat)&&!dropped.contains(seat);
            boolean visibleHand=publicSplit||(own&&(revealed||!fireproofSeats.contains(seat)||visibleDuringDeal(seat)));
            List<Integer> cards=new ArrayList<>(display.size());
            for(int i=0;i<display.size();i++)
                cards.add(visibleHand||(i>=2&&publicExtras)?display.get(i):0);
            visible.put(seat,List.copyOf(cards));
        });
        Map<String,Object> m=stateFields(false);
        int viewerSeat=players.entrySet().stream().filter(e->e.getValue()==viewer)
                .map(Map.Entry::getKey).findFirst().orElse(-1);
        m.put("viewerRole",viewerSeat>=0?"SEATED":"SPECTATOR");
        m.put("viewerSeat",viewerSeat);
        m.put("manualFirstReady",!rules.modern());
        m.put("firstRoundReady",firstRoundReady());
        m.put("hands",visible);
        m.put("allowedBetActions",allowedBetActions(viewerSeat));
        m.put("followAmount",viewerSeat<0?0:Math.max(0,followTarget()-bets.getOrDefault(viewerSeat,0)));
        m.put("minimumRaiseTarget",viewerSeat<0?0:minimumRaiseTarget());
        m.put("quickRaiseTargets",quickRaiseTargets(viewerSeat));
        m.put("viewerAvailableScore",viewerSeat<0?0:availableScore(viewerSeat));
        if(rules.modern())projectTable(m,viewer,viewerSeat);
        else m.put("canStand",viewerSeat>=0&&(phase==Phase.WAITING||phase==Phase.FINISHED
                ||(phase==Phase.ROUND_SETTLEMENT&&mayStand(viewerSeat))));
        m.put("commonRoom",commonRoomPublicView(viewer).asMap());
        return Map.copyOf(m);
    }

    @Override public synchronized CommonRoomPublicView commonRoomPublicView(long viewerPlayerId) {
        return CommonRoomPublicView.fromOccupiedSeats(rules.maxPlayers(),viewerPlayerId,players,seat -> null,
                seat -> Objects.requireNonNull(scores.get(seat), "occupied CX seat score missing"));
    }
    // A restored opening may predate the one-point minimum. Keep the stored snapshot intact.
    private int followTarget(){
        return phase==Phase.BETTING?Math.max(1,betTarget):betTarget;
    }
    private List<String> allowedBetActions(int seat){
        if(seat<0||phase!=Phase.BETTING||currentSeat!=seat)return List.of();
        int previous=bets.getOrDefault(seat,0);
        long available=availableScore(seat);
        long follow=followTarget()-(long)previous;
        if(forcedOpening()){
            return List.of(available<=rules.openingBet()||available<=follow?"ALL_IN":"FOLLOW");
        }
        List<String> actions=new ArrayList<>();
        actions.add("DROP");
        if(follow>0&&follow<=available)actions.add("FOLLOW");
        if(mayRest(seat))actions.add("REST");
        boolean restricted=activeSeats().size()>2&&comparisonOpen()
                &&betTarget-streetStart+1L<2L*(previous-streetStart+1L);
        if(!restricted&&minimumRaiseTarget()>previous&&minimumRaiseTarget()-previous<=available)actions.add("RAISE");
        if(available>0&&(!restricted||follow>available))actions.add("ALL_IN");
        return List.copyOf(actions);
    }
    private int minimumRaiseTarget(){
        long withBase=comparisonOpen()?2L*(betTarget+1L):openingWithBase();
        return cappedTarget(Math.max(streetStart+1L,withBase-1));
    }
    private List<Integer> quickRaiseTargets(int seat){
        if(seat<0||phase!=Phase.BETTING||currentSeat!=seat||!allowedBetActions(seat).contains("RAISE"))
            return List.of();
        long base=Math.max(wagered()?betTarget+1L:openingWithBase(),totalMango());
        long first=mayRest(seat)?base:2L*base;
        List<Integer> targets=new ArrayList<>(3);
        for(int i=0;i<3;i++)targets.add(cappedTarget(Math.max(minimumRaiseTarget(),(first<<i)-1)));
        return List.copyOf(targets);
    }
    @Override public synchronized RoomSocialDispatch.Roster roomSocialRoster(Map<String,Object> authorityState) {
        return new RoomSocialDispatch.Roster(players, Set.of(), !roomSocialTextMuted, !rules.interactionDisabled());
    }
    public synchronized Map<String,Object>authoritativeState(){
        return Map.copyOf(stateFields(true));
    }

    // A viewer never needs the private snapshots of carry receipts, table history or deck.
    private Map<String,Object> stateFields(boolean authority){
        // Win/loss totals are durable authoritative room data used by final settlement and reconnect.
        Map<String,Object>m=new LinkedHashMap<>();m.put("schemaVersion",rules.modern()?12:11);
        if(rules.modern()) {
            if(authority)m.put("cxTable",table.snapshot());
            m.put("roundNo",round);
            m.put("roundScored",table.scoredVersion==stateVersion);
            m.put("handPlayers",Map.copyOf(table.dealt));
        }
        if(authority||!rules.modern())m.put("fireproofSeats",List.copyOf(fireproofSeats));
        if(authority)m.put("splitDealOrder",Map.copyOf(splitDealOrder));
        m.put("mangoExemptSeat",mangoExemptSeat);
        m.put("lastBaseRefund",lastBaseRefund);
        m.put("lastUnallocatedDroppedStake",lastUnallocatedDroppedStake);
        if(timeoutTrustee)m.put("_timeoutTrusteeV1",1);
        if(authority)m.put("carryBilling",carryBillingState());
        if(authority)m.put("sceneProgress",sceneProgressState());
        m.put("gameCode",CxRules.GAME_CODE);
        m.put("playVersion",CxRules.VERSION);
        m.put("roomId",roomId);
        m.put("ownerId",ownerId);
        if(authority)m.put("seed",seed);
        if(authority)m.put("seatRandomSeed",seatRandomSeed);
        if(authority)m.put("seatRandomSequence",seatRandomSequence);
        m.put("rules",rules.toMap());
        m.put("roomSocialTextMuted",roomSocialTextMuted);
        m.put("phase",phase.name());
        m.put("started",round>0);
        m.put("round",round);
        m.put("bankerSeat",bankerSeat);
        m.put("stateVersion",stateVersion);
        m.put("roomStartedAtEpochMillis",roomStartedAtEpochMillis);
        m.put("roomEndsAtEpochMillis",roomEndsAtEpochMillis);
        m.put("terminalDeadlineEpochMillis",terminalDeadlineEpochMillis);
        m.put("roundSettlementDeadlineEpochMillis",roundSettlementDeadlineEpochMillis);
        m.put("roundSettlementTriggerSeat",roundSettlementTriggerSeat);
        m.put("seatRetentionDeadlineEpochMillis",Map.copyOf(seatRetentionDeadlineEpochMillis));
        m.put("restartCarryScores",Map.copyOf(restartCarryScores));
        m.put("mangoPool",mangoPool);
        m.put("upMangoLevel",upMangoLevel);
        m.put("lastMangoEvent",lastMangoEvent);
        m.put("mangoCursors",Map.copyOf(mangoCursors));
        m.put("winCounts",Map.copyOf(winCounts));
        m.put("loseCounts",Map.copyOf(loseCounts));
        m.put("playedSeats",List.copyOf(playedSeats));
        m.put("roundSeats",List.copyOf(roundSeats));
        m.put("requiredMangos",players.keySet().stream().collect(java.util.stream.Collectors.toMap(s->s,this::requiredMango,(a,b)->a,LinkedHashMap::new)));
        m.put("betTarget",authority?betTarget:followTarget());
        if(authority && streetStart!=0)m.put("streetStart",streetStart);
        m.put("lastBetActions",lastBetActions.entrySet().stream().collect(java.util.stream.Collectors.toMap(Map.Entry::getKey,e->e.getValue().name(),(a,b)->a,LinkedHashMap::new)));
        m.put("allInSeats",List.copyOf(allInSeats));
        m.put("operationDeadline",operationDeadline.toMap());
        m.put("splitDeadlineEpochMillis",Map.copyOf(splitDeadlineEpochMillis));
        if(authority||!rules.modern())m.put("timeoutCounts",Map.copyOf(timeoutCounts));
        m.put("splitDelayCounts",Map.copyOf(splitDelayCounts));
        m.put("hostingSeats",authority||timeoutTrustee?List.copyOf(hostingSeats):List.of());
        m.put("players",Map.copyOf(players));
        if(authority)m.put("seatJoinOrder",List.copyOf(players.keySet()));
        m.put("readySeats",List.copyOf(ready));
        if(authority)m.put("explicitReadySeats",List.copyOf(ready));
        if(authority)m.put("hands",Map.copyOf(hands));
        m.put("committed",Map.copyOf(committed));
        m.put("droppedSeats",List.copyOf(dropped));
        m.put("threeFlowerSeats",List.copyOf(threeFlowerSeats));
        m.put("splitSeats",List.copyOf(split));
        m.put("carryScores",Map.copyOf(carryScores));
        m.put("scores",Map.copyOf(scores));
        m.put("bases",Map.copyOf(bases));
        m.put("mangos",Map.copyOf(mangos));
        m.put("bets",Map.copyOf(bets));
        if(authority||!rules.modern())m.put("presetBetTypes",Map.copyOf(presetBetTypes));
        if(authority||!rules.modern())m.put("operations",List.copyOf(operations));
        if(authority||!rules.modern())m.put("phaseActedSeats",List.copyOf(phaseActedSeats));
        if(authority)m.put("deck",List.copyOf(deck));
        if(authority)m.put("deckCursor",deckCursor);
        m.put("currentSeat",currentSeat);
        m.put("lastDelta",Map.copyOf(lastDelta));
        return m;
    }
    public long stateVersion(){return stateVersion;}public OperationDeadline operationDeadline(){return operationDeadline;}public OperationDeadlineArbiter deadlineArbiter(){return arbiter;}public List<String>invariantViolations(){List<String>v=new ArrayList<>();if(players.size()>rules.maxPlayers())v.add("too many players");if(scores.size()!=players.size())v.add("score/player mismatch");if(!carryScores.keySet().equals(players.keySet()))v.add("carry-score/player mismatch");if(!players.keySet().containsAll(ready))v.add("seated/ready mismatch");if(deckCursor<0||deckCursor>deck.size())v.add("invalid deck cursor");if(phase==Phase.FINISHED&&operationDeadline.open())v.add("finished room has open deadline");if(operationDeadline.open()&&!players.containsKey(operationDeadline.seatId()))v.add("deadline seat missing");if(phase!=Phase.SPLITTING&&!splitDeadlineEpochMillis.isEmpty())v.add("split deadline outside split phase");if(!players.keySet().containsAll(splitDeadlineEpochMillis.keySet()))v.add("split deadline seat missing");return List.copyOf(v);}public SettlementPayload settlement(int roundNo,String version){if(roundNo!=round||!version.equals(CxRules.VERSION)||lastDelta.isEmpty())throw new IllegalStateException("CX settlement unavailable");return new SettlementPayload(roomId,roundNo,version,lastDelta);}public List<Object>recordedEvents(){return List.copyOf(replayEvents);}
    public static CxSession restore(Map<String,Object>s){if(!CxRules.GAME_CODE.equals(String.valueOf(s.get("gameCode")))||!CxRules.VERSION.equals(String.valueOf(s.get("playVersion"))))throw new IllegalArgumentException("[CX] restore identity mismatch");CxSession x=new CxSession(lng(s.get("roomId")),lng(s.get("ownerId")),lng(s.get("seed")),CxRules.restoreFrom(map(s.get("rules")))).withTimeoutTrustee(s.get("_timeoutTrusteeV1"));x.roomSocialTextMuted=s.containsKey("roomSocialTextMuted")?Boolean.TRUE.equals(s.get("roomSocialTextMuted")):x.rules.mute();copyHands(s.get("splitDealOrder"),x.splitDealOrder);x.fireproofSeats.addAll(intList(s.get("fireproofSeats")));x.mangoExemptSeat=number(s,"mangoExemptSeat",-1);x.lastBaseRefund=lngOr(s.get("lastBaseRefund"),0);x.lastUnallocatedDroppedStake=lngOr(s.get("lastUnallocatedDroppedStake"),0);x.players.clear();copyLongMap(s.get("players"),x.players);restoreSeatJoinOrder(s,x);x.seatRandomSeed=lngOr(s.get("seatRandomSeed"),seatDrawSeed(x.seed,0L));x.seatRandomSequence=lngOr(s.get("seatRandomSequence"),x.players.size());x.scores.clear();copyLongMap(s.get("scores"),x.scores);x.carryScores.clear();copyLongMap(s.get("carryScores"),x.carryScores);x.players.keySet().forEach(seat->x.carryScores.putIfAbsent(seat,0L));copyIntMap(s.get("winCounts"),x.winCounts);copyIntMap(s.get("loseCounts"),x.loseCounts);x.players.keySet().forEach(seat->{x.winCounts.putIfAbsent(seat,0);x.loseCounts.putIfAbsent(seat,0);});copyIntMap(s.get("committed"),x.committed);copyIntMap(s.get("bases"),x.bases);copyIntMap(s.get("mangos"),x.mangos);copyIntMap(s.get("bets"),x.bets);copyIntMap(s.get("presetBetTypes"),x.presetBetTypes);copyIntMap(s.get("mangoCursors"),x.mangoCursors);copyIntMap(s.get("timeoutCounts"),x.timeoutCounts);copyIntMap(s.get("splitDelayCounts"),x.splitDelayCounts);copyLongMap(s.get("splitDeadlineEpochMillis"),x.splitDeadlineEpochMillis);copyLongMap(s.get("seatRetentionDeadlineEpochMillis"),x.seatRetentionDeadlineEpochMillis);map(s.get("lastBetActions")).forEach((k,v)->x.lastBetActions.put(Integer.parseInt(k),BetAction.valueOf(String.valueOf(v))));copyHands(s.get("hands"),x.hands);x.ready.addAll(intList(s.get("explicitReadySeats")));if(!x.players.keySet().containsAll(x.ready))throw new IllegalArgumentException("CX_INVALID_READY_SEATS");x.dropped.addAll(intList(s.get("droppedSeats")));x.threeFlowerSeats.addAll(intList(s.get("threeFlowerSeats")));x.split.addAll(intList(s.get("splitSeats")));x.allInSeats.addAll(intList(s.get("allInSeats")));x.hostingSeats.addAll(intList(s.get("hostingSeats")));x.phaseActedSeats.addAll(intList(s.get("phaseActedSeats")));x.playedSeats.addAll(intList(s.get("playedSeats")));x.roundSeats.addAll(intList(s.get("roundSeats")));for(Object o:list(s.get("operations")))x.operations.add(String.valueOf(o));x.deck.addAll(intList(s.get("deck")));x.deckCursor=number(s,"deckCursor",0);x.currentSeat=number(s,"currentSeat",-1);x.bankerSeat=number(s,"bankerSeat",-1);x.betTarget=number(s,"betTarget",0);x.streetStart=number(s,"streetStart",0);x.upMangoLevel=number(s,"upMangoLevel",0);x.roundSettlementTriggerSeat=number(s,"roundSettlementTriggerSeat",-1);x.lastMangoEvent=String.valueOf(s.getOrDefault("lastMangoEvent","NONE"));x.round=number(s,"round",0);x.stateVersion=lng(s.get("stateVersion"));x.roomStartedAtEpochMillis=lngOr(s.get("roomStartedAtEpochMillis"),0);x.roomEndsAtEpochMillis=lngOr(s.get("roomEndsAtEpochMillis"),0);x.terminalDeadlineEpochMillis=lngOr(s.get("terminalDeadlineEpochMillis"),0);x.roundSettlementDeadlineEpochMillis=lngOr(s.get("roundSettlementDeadlineEpochMillis"),0);copyLongMap(s.get("restartCarryScores"),x.restartCarryScores);x.mangoPool=lngOr(s.get("mangoPool"),0);x.operationDeadline=OperationDeadline.from(s.get("operationDeadline"));x.phase=Phase.valueOf(String.valueOf(s.get("phase")));copyPlayerDelta(s.get("lastDelta"),x.lastDelta=new LinkedHashMap<>());x.roundSettlementDeadlineEpochMillis=0;x.roundSettlementTriggerSeat=-1;x.restoreCarryBilling(s.get("carryBilling"));if(s.containsKey("sceneProgress")&&s.get("sceneProgress")==null)throw new IllegalArgumentException("sceneProgress null");if(s.containsKey("sceneProgress"))x.restoreSceneProgress(s.get("sceneProgress"));
        if(x.rules.modern()){
            x.table.restore(map(s.get("cxTable")),x.players);
            for(var entry:x.table.cycles.entrySet()){
                var cycle=entry.getValue();
                if(cycle.settled || cycle.hands==0)x.clearTrustee(entry.getKey());
            }
            if(x.phase==Phase.FINISHED){
                x.hostingSeats.clear();
                x.timeoutCounts.clear();
            }
        }
        return x;}
    public static StatePayload replay(StatePayload base, List<Object> ordered) {
        Map<String,Object> state = base.asMap();
        long version = lng(state.get("stateVersion"));
        // Earlier snapshots may omit identity fields. Keep each known value across sparse frames.
        Map<String,Object> identity = new HashMap<>();
        checkReplayIdentity(identity, state);
        for (Object raw : ordered) {
            var event = map(raw);
            long next = lng(event.get("version"));
            if (next <= version) throw new IllegalArgumentException("[CX] replay version must increase");
            state = map(event.get("after"));
            if (lng(state.get("stateVersion")) != next)
                throw new IllegalArgumentException("[CX] replay event/state mismatch");
            checkReplayIdentity(identity, state);
            version = next;
        }
        return StatePayload.copyOf(state);
    }

    private static void checkReplayIdentity(Map<String,Object> identity, Map<String,Object> state) {
        for (String field : List.of("roomId", "gameCode", "playVersion")) {
            Object value = state.get(field);
            if (value == null) continue;
            if (field.equals("roomId")) value = lng(value);
            Object known = identity.putIfAbsent(field, value);
            if (known != null && !known.equals(value))
                throw new IllegalArgumentException("[CX] replay identity mismatch: " + field);
        }
    }

    /** The linked player map is the sole live ordering source; the list is its durable snapshot projection. */
    private static void restoreSeatJoinOrder(Map<String,Object> snapshot,CxSession session){
        Object raw=snapshot.get("seatJoinOrder");
        if(raw==null){
            if(session.players.size()>1)throw new IllegalArgumentException("[CX] legacy multi-player snapshot missing seatJoinOrder roomId="+session.roomId);
            return;
        }
        if(!(raw instanceof List<?>))throw new IllegalArgumentException("[CX] invalid seatJoinOrder roomId="+session.roomId);
        List<Integer> order=intList(raw);
        if(order.size()!=session.players.size()||new HashSet<>(order).size()!=order.size()||!session.players.keySet().containsAll(order))throw new IllegalArgumentException("[CX] seatJoinOrder does not match players roomId="+session.roomId);
        Map<Integer,Long> bySeat=new LinkedHashMap<>(session.players);
        session.players.clear();
        for(int seat:order)session.players.put(seat,bySeat.get(seat));
    }
    private static int number(Map<String,Object>m,String k,int d){Object v=m.get(k);return v instanceof Number n?n.intValue():d;}private static long requiredLong(Map<String,Object>m,String k){Object v=m.get(k);if(!(v instanceof Byte||v instanceof Short||v instanceof Integer||v instanceof Long))throw new IllegalArgumentException("[CX] missing or invalid "+k);return ((Number)v).longValue();}private static long lng(Object v){return v instanceof Number n?n.longValue():Long.parseLong(String.valueOf(v));}private static long lngOr(Object v,long d){return v==null?d:lng(v);}private static List<?>list(Object v){return v instanceof Collection<?>c?List.copyOf(c):List.of();}private static List<Integer>intList(Object v){return list(v).stream().map(x->((Number)x).intValue()).toList();}@SuppressWarnings("unchecked")private static Map<String,Object>map(Object v){Map<String,Object>m=new LinkedHashMap<>();if(v instanceof Map<?,?>raw)raw.forEach((k,n)->m.put(String.valueOf(k),n));return m;}private static void copyLongMap(Object raw,Map<Integer,Long>out){map(raw).forEach((k,v)->out.put(Integer.parseInt(k),lng(v)));}private static void copyIntMap(Object raw,Map<Integer,Integer>out){map(raw).forEach((k,v)->out.put(Integer.parseInt(k),((Number)v).intValue()));}private static void copyHands(Object raw,Map<Integer,List<Integer>>out){map(raw).forEach((k,v)->out.put(Integer.parseInt(k),List.copyOf(intList(v))));}private static void copyPlayerDelta(Object raw,Map<Long,Long>out){map(raw).forEach((k,v)->out.put(Long.parseLong(k),lng(v)));}

    private Integer validateSitCarry(long playerId,long amount,String op){
        mutating(op);
        if(amount<0||amount>1_000_000_000L)throw sitRejected("CX_INVALID_CARRY_SCORE",-1,playerId,op,true);
        Integer occupied=players.entrySet().stream().filter(e->e.getValue()==playerId).map(Map.Entry::getKey).findFirst().orElse(null);
        if(rules.modern()){
            if(!acceptingSeats() || occupied==null&&players.size()>=rules.maxPlayers())
                throw new IllegalStateException("CX_SIT_UNAVAILABLE");
            if(occupied!=null && (table.reservations.getOrDefault(occupied,0L)<=time.epochMillis() || amount==0))
                throw new IllegalStateException("CX_ALREADY_SEATED");
            if(occupied==null&&amount>0)throw new IllegalStateException("CX_RESERVATION_REQUIRED");
            if(amount>0 && amount<=1L+requiredMango(occupied))
                throw new IllegalArgumentException("CX_INSUFFICIENT_CARRY");
        }
        else if(occupied!=null){long deadline=seatRetentionDeadlineEpochMillis.getOrDefault(occupied,0L);if(deadline<=0||time.epochMillis()>=deadline||amount<=0)throw sitRejected("CX_ALREADY_SEATED",occupied,playerId,op,false);}
        else if((phase!=Phase.WAITING&&phase!=Phase.ROUND_SETTLEMENT)||players.size()>=rules.maxPlayers())throw sitRejected("CX_SIT_UNAVAILABLE",-1,playerId,op,false);
        new Proposal(op,roomId,playerId,occupied==null?-1:occupied,amount,occupied==null?Kind.INITIAL:Kind.CONFIRM);
        return occupied;
    }
    private void validateRebuyCarry(int seat,long playerId,long amount,String op){
        mutating(op);if(players.get(seat)==null||players.get(seat)!=playerId)throw new IllegalArgumentException("[CX] authenticated seat mismatch");
        long deadline=seatRetentionDeadlineEpochMillis.getOrDefault(seat,0L),minimum=Math.addExact(1L,requiredMango(seat));
        if(rules.modern()) {
            var cycle=table.cycles.get(seat);
            if(cycle==null||participating(seat)||phase==Phase.FINISHED||deadline<=time.epochMillis()
                    ||amount<=0||amount>1_000_000_000L
                    ||(cycle.settled?amount<=1L+requiredMango(-2):scores.get(seat)+amount<=minimum))
                throw new IllegalStateException("CX supplement unavailable");
        } else if(phase!=Phase.ROUND_SETTLEMENT||deadline<=0||time.epochMillis()>=deadline||amount<=minimum||amount>1_000_000_000L)throw new IllegalStateException("[CX] rebuy unavailable");
        new Proposal(op,roomId,playerId,seat,amount,Kind.REBUY);
    }
    @Override public synchronized Optional<Proposal> proposeCarry(GameCommandRequest request){
        Kind kind;String msg=request.msgId();
        if(!Set.of("poker.chengdu2999.sit_req","poker.chengdu2999.rebuy_req","poker.chengdu2999.restart_req").contains(msg))return Optional.empty();
        if(request.roomId()!=roomId||!CxRules.VERSION.equals(request.playVersion()))throw new IllegalArgumentException("CX identity mismatch");
        long actor=Long.parseLong(request.authenticatedUserId()),amount=requiredLong(request.body().asMap(),"carryScore");int seat=request.seatId();
        if(msg.endsWith(".sit_req")){Integer occupied=validateSitCarry(actor,amount,request.requestId());seat=occupied==null?-1:occupied;kind=occupied==null?Kind.INITIAL:Kind.CONFIRM;}
        else if(msg.endsWith(".rebuy_req")){validateRebuyCarry(seat,actor,amount,request.requestId());kind=Kind.REBUY;}
        else {terminalMutation(seat,actor,amount,request.requestId());validateSceneRequest(request.requestId());kind=Kind.RESTART;}
        return Optional.of(new Proposal(request.requestId(),roomId,actor,seat,amount,kind));
    }
    private CarryAttempt requestCarry(Kind kind,int seat,long actor,long amount,String op){
        if(seat<0)throw new IllegalStateException("carry accepted without resolved seat");
        CarryAttempt attempt=new CarryAttempt(new Proposal(op,roomId,actor,seat,amount,kind));
        if(carryAttempts.containsKey(attempt.id))throw new IllegalStateException("duplicate carry attempt");
        terminateUnusedCarry(pendingCarryBySeat.remove(seat));
        carryAttempts.put(attempt.id,attempt);pendingCarryBySeat.put(seat,attempt.id);emitCarry(attempt,Stage.REQUESTED);return attempt;
    }
    private void applyCarry(CarryAttempt attempt){
        if(attempt==null||attempt.applied||attempt.terminated)throw new IllegalStateException("invalid carry application");
        int seat=attempt.proposal.seatId();String previous=appliedCarryBySeat.get(seat);if(!attempt.id.equals(previous))terminateUnusedCarry(previous);
        attempt.applied=true;pendingCarryBySeat.remove(seat,attempt.id);appliedCarryBySeat.put(seat,attempt.id);emitCarry(attempt,Stage.APPLIED);
    }
    private void useCarry(int seat){String id=appliedCarryBySeat.get(seat);if(id==null)return;CarryAttempt attempt=carryAttempts.get(id);if(attempt.applied&&!attempt.used&&!attempt.terminated){attempt.used=true;emitCarry(attempt,Stage.USED);}}
    private void terminateUnusedCarry(String id){if(id==null)return;CarryAttempt attempt=carryAttempts.get(id);if(attempt==null)throw new IllegalStateException("unknown carry attempt reference");if(!attempt.used&&!attempt.terminated){attempt.terminated=true;emitCarry(attempt,Stage.TERMINATED_UNUSED);}}
    private void terminateAllUnusedCarry(){for(String id:List.copyOf(pendingCarryBySeat.values()))terminateUnusedCarry(id);for(String id:List.copyOf(appliedCarryBySeat.values()))terminateUnusedCarry(id);pendingCarryBySeat.clear();appliedCarryBySeat.clear();}
    private void emitCarry(CarryAttempt attempt,Stage stage){Proposal p=attempt.proposal;carryEffects.add(Effect.create(p.originalRequestId(),roomId,p.authenticatedActorId(),p.seatId(),p.carryScore(),p.kind(),stage,++carryOrdinal,stateVersion));}
    @Override public synchronized Batch pendingCarryEffects(){return new Batch(roomId,carryOrdinal,List.copyOf(carryEffects));}
    @Override public synchronized void acknowledgeCarryEffects(long throughOrdinal,String batchHash){
        if(throughOrdinal==carryAckOrdinal&&Objects.equals(batchHash,carryAckHash))return;
        if(carryEffects.isEmpty()&&throughOrdinal==carryAckOrdinal&&throughOrdinal==carryOrdinal&&pendingCarryEffects().hash().equals(batchHash))return;
        List<Effect> prefix=carryEffects.stream().filter(e->e.ordinal()<=throughOrdinal).toList();
        if(throughOrdinal<=carryAckOrdinal||throughOrdinal>carryOrdinal||prefix.isEmpty()||!new Batch(roomId,throughOrdinal,prefix).hash().equals(batchHash))throw new IllegalArgumentException("carry ack prefix mismatch");
        carryEffects.removeIf(e->e.ordinal()<=throughOrdinal);carryAckOrdinal=throughOrdinal;carryAckHash=batchHash;
    }
    private Map<String,Object> carryBillingState(){
        List<Map<String,Object>> attempts=new ArrayList<>();
        for(CarryAttempt attempt:carryAttempts.values())attempts.add(attempt.snapshot());
        List<Map<String,Object>> effects=new ArrayList<>();for(Effect e:carryEffects){Map<String,Object> row=new LinkedHashMap<>();row.put("effectId",e.effectId());row.put("attemptId",e.attemptId());row.put("originalRequestId",e.originalRequestId());row.put("roomId",e.roomId());row.put("actorId",e.actorId());row.put("seatId",e.seatId());row.put("carryScore",e.carryScore());row.put("kind",e.kind().name());row.put("stage",e.stage().name());row.put("ordinal",e.ordinal());row.put("stateVersion",e.stateVersion());effects.add(Map.copyOf(row));}
        return Map.of("schemaVersion",1,"throughOrdinal",carryOrdinal,"ackThroughOrdinal",carryAckOrdinal,"ackBatchHash",carryAckHash,"attempts",List.copyOf(attempts),"pendingBySeat",Map.copyOf(pendingCarryBySeat),"appliedBySeat",Map.copyOf(appliedCarryBySeat),"effects",List.copyOf(effects));
    }
    private void restoreCarryBilling(Object raw){
        if(raw==null)return;Map<String,Object> state=map(raw);if(number(state,"schemaVersion",0)!=1)throw new IllegalArgumentException("unknown carry proof schema");
        carryOrdinal=lng(state.get("throughOrdinal"));carryAckOrdinal=lng(state.get("ackThroughOrdinal"));carryAckHash=String.valueOf(state.get("ackBatchHash"));if(carryAckOrdinal<0||carryOrdinal<carryAckOrdinal)throw new IllegalArgumentException("invalid carry proof cursor");
        for(Object value:list(state.get("attempts"))){Map<String,Object> row=map(value);Proposal proposal=new Proposal(String.valueOf(row.get("originalRequestId")),lng(row.get("roomId")),lng(row.get("actorId")),number(row,"seatId",-1),lng(row.get("carryScore")),Kind.valueOf(String.valueOf(row.get("kind"))));CarryAttempt a=new CarryAttempt(proposal);
            if(proposal.roomId()!=roomId||proposal.seatId()<0||!a.id.equals(row.get("attemptId"))||carryAttempts.putIfAbsent(a.id,a)!=null)throw new IllegalArgumentException("invalid carry attempt proof");a.applied=Boolean.TRUE.equals(row.get("applied"));a.used=Boolean.TRUE.equals(row.get("used"));a.terminated=Boolean.TRUE.equals(row.get("terminated"));if(a.used&&(!a.applied||a.terminated))throw new IllegalArgumentException("invalid carry attempt stages");}
        restoreCarryIndex(state.get("pendingBySeat"),pendingCarryBySeat,false);restoreCarryIndex(state.get("appliedBySeat"),appliedCarryBySeat,true);
        for(Object value:list(state.get("effects"))){Map<String,Object> row=map(value);Effect e=new Effect(String.valueOf(row.get("effectId")),String.valueOf(row.get("attemptId")),String.valueOf(row.get("originalRequestId")),lng(row.get("roomId")),lng(row.get("actorId")),number(row,"seatId",-1),lng(row.get("carryScore")),Kind.valueOf(String.valueOf(row.get("kind"))),Stage.valueOf(String.valueOf(row.get("stage"))),lng(row.get("ordinal")),lng(row.get("stateVersion")));
            CarryAttempt a=carryAttempts.get(e.attemptId());if(a==null||e.roomId()!=roomId||e.seatId()<0||e.ordinal()<=carryAckOrdinal||e.seatId()!=a.proposal.seatId()||e.carryScore()!=a.proposal.carryScore())throw new IllegalArgumentException("invalid pending carry effect");carryEffects.add(e);}
        new Batch(roomId,carryOrdinal,carryEffects);if(carryEffects.isEmpty()&&carryOrdinal!=carryAckOrdinal)throw new IllegalArgumentException("missing pending carry proof");
    }
    private void restoreCarryIndex(Object raw,Map<Integer,String> target,boolean applied){for(var entry:map(raw).entrySet()){int seat=Integer.parseInt(String.valueOf(entry.getKey()));String id=String.valueOf(entry.getValue());CarryAttempt a=carryAttempts.get(id);if(a==null||a.proposal.seatId()!=seat||a.applied!=applied||a.terminated)throw new IllegalArgumentException("invalid carry seat reference");target.put(seat,id);}}

    private void validateSceneRequest(String request){
        if(sceneAttempts.containsKey(request))throw new IllegalStateException("duplicate scene request");
        if(sceneAttempts.size()>=SCENE_ATTEMPT_LIMIT)throw new IllegalStateException("scene progress capacity reached");
        Math.addExact(sceneOrdinal,1L);
    }
    private void acceptSceneRequest(String request,long actor,int seat){
        abortSceneRequest(pendingSceneBySeat.remove(seat),"SUPERSEDED");
        SceneAttempt attempt=new SceneAttempt(request,actor,seat,Math.addExact(sceneOrdinal,1L),stateVersion);
        sceneAttempts.put(request,attempt);pendingSceneBySeat.put(seat,request);
    }
    private void abortSceneRequest(String request,String reason){
        if(request==null)return;SceneAttempt a=sceneAttempts.get(request);if(a==null)throw new IllegalStateException("unknown scene request");
        if(a.status==SceneStatus.PENDING||a.status==SceneStatus.APPLIED){a.status=SceneStatus.ABORTED;a.abortReason=reason;}
    }
    private void abortUnopenedScene(String reason){
        for(String request:pendingSceneBySeat.values())abortSceneRequest(request,reason);
        for(String request:activeSceneAttempts)abortSceneRequest(request,reason);
        pendingSceneBySeat.clear();activeSceneAttempts.clear();
    }
    private void applyPendingScene(){
        long next=Math.addExact(sceneOrdinal,1L);
        for(var e:pendingSceneBySeat.entrySet()){SceneAttempt a=sceneAttempts.get(e.getValue());if(a==null||a.status!=SceneStatus.PENDING||a.target!=next||a.seat!=e.getKey())throw new IllegalStateException("invalid scene application");}
        sceneOrdinal=next;activeSceneAttempts.clear();
        for(String request:pendingSceneBySeat.values()){SceneAttempt a=sceneAttempts.get(request);a.status=SceneStatus.APPLIED;a.appliedVersion=stateVersion;activeSceneAttempts.add(request);}
        pendingSceneBySeat.clear();
    }
    private void commitSceneOpening(){
        if(round!=1||hands.size()<2||phase==Phase.FINISHED||activeSceneAttempts.isEmpty())return;
        for(int seat:hands.keySet())if(committed.getOrDefault(seat,0)<=0)return;
        for(String request:activeSceneAttempts){SceneAttempt a=sceneAttempts.get(request);if(a.status==SceneStatus.APPLIED&&a.target==sceneOrdinal){a.status=SceneStatus.FIRST_OPENING_COMMITTED;a.openingVersion=stateVersion;}}
    }
    private Map<String,Object> sceneProgressState(){
        List<Map<String,Object>> rows=new ArrayList<>();
        for(SceneAttempt a:sceneAttempts.values()){Map<String,Object> row=new LinkedHashMap<>();row.put("originalRestartRequestId",a.request);row.put("actorId",a.actor);row.put("seatId",a.seat);row.put("targetSceneOrdinal",a.target);row.put("status",a.status.name());row.put("acceptedStateVersion",a.acceptedVersion);if(a.appliedVersion>=0)row.put("appliedStateVersion",a.appliedVersion);if(a.openingVersion>=0)row.put("firstOpeningStateVersion",a.openingVersion);if(!a.abortReason.isEmpty())row.put("abortReason",a.abortReason);rows.add(Map.copyOf(row));}
        return Map.of("schemaVersion",1,"sceneOrdinal",sceneOrdinal,"attempts",List.copyOf(rows),"pendingBySeat",Map.copyOf(pendingSceneBySeat),"activeSceneAttempts",List.copyOf(activeSceneAttempts));
    }
    private void restoreSceneProgress(Object raw){
        if (raw == null) throw new IllegalArgumentException("null scene progress");
        Map<String,Object> state = map(raw);
        if (number(state,"schemaVersion",0)!=1) throw new IllegalArgumentException("unknown scene progress schema");
        for (String key : List.of("sceneOrdinal","attempts","pendingBySeat","activeSceneAttempts")) {
            if (state.get(key) == null) throw new IllegalArgumentException("missing scene field: " + key);
        }
        sceneOrdinal=lng(state.get("sceneOrdinal"));if(sceneOrdinal<0)throw new IllegalArgumentException("negative scene ordinal");
        List<?> rows=list(state.get("attempts"));if(rows.size()>SCENE_ATTEMPT_LIMIT)throw new IllegalArgumentException("scene capacity exceeded");
        for(Object value:rows){Map<String,Object> row=map(value);if(!row.containsKey("originalRestartRequestId")||row.get("originalRestartRequestId")==null)throw new IllegalArgumentException("scene request required");String request=String.valueOf(row.get("originalRestartRequestId"));long actor=lng(row.get("actorId")),target=lng(row.get("targetSceneOrdinal")),accepted=lng(row.get("acceptedStateVersion"));int seat=number(row,"seatId",-1);
            if(request.isBlank()||request.length()>128||request.chars().anyMatch(Character::isISOControl)||actor<=0||seat<0||seat>=rules.maxPlayers()||target<=0||accepted<0||accepted>stateVersion)throw new IllegalArgumentException("invalid scene identity");
            SceneAttempt a=new SceneAttempt(request,actor,seat,target,accepted);a.status=SceneStatus.valueOf(String.valueOf(row.get("status")));a.appliedVersion=lngOr(row.get("appliedStateVersion"),-1);a.openingVersion=lngOr(row.get("firstOpeningStateVersion"),-1);a.abortReason=String.valueOf(row.getOrDefault("abortReason",""));
            if(sceneAttempts.putIfAbsent(request,a)!=null)throw new IllegalArgumentException("duplicate scene identity");
            boolean applied=a.appliedVersion>=0,opened=a.openingVersion>=0;
            if((a.status==SceneStatus.PENDING&&(applied||opened||sceneOrdinal==Long.MAX_VALUE||target!=sceneOrdinal+1))||(a.status==SceneStatus.APPLIED&&(!applied||opened||target>sceneOrdinal))||(a.status==SceneStatus.FIRST_OPENING_COMMITTED&&(!applied||!opened||target>sceneOrdinal))||(a.status==SceneStatus.ABORTED&&(opened||a.abortReason.isBlank()))||a.appliedVersion>stateVersion||a.openingVersion>stateVersion||(applied&&a.appliedVersion<accepted)||(opened&&a.openingVersion<a.appliedVersion))throw new IllegalArgumentException("invalid scene stage proof");
        }
        for(var entry:map(state.get("pendingBySeat")).entrySet()){int seat=Integer.parseInt(String.valueOf(entry.getKey()));String request=String.valueOf(entry.getValue());SceneAttempt a=sceneAttempts.get(request);if(a==null||a.status!=SceneStatus.PENDING||a.seat!=seat||!Objects.equals(players.get(seat),a.actor)||!restartCarryScores.containsKey(seat))throw new IllegalArgumentException("invalid scene pending reference");pendingSceneBySeat.put(seat,request);}
        for(Object value:list(state.get("activeSceneAttempts"))){String request=String.valueOf(value);SceneAttempt a=sceneAttempts.get(request);if(a==null||a.target!=sceneOrdinal||(a.status!=SceneStatus.APPLIED&&a.status!=SceneStatus.FIRST_OPENING_COMMITTED)||!activeSceneAttempts.add(request))throw new IllegalArgumentException("invalid active scene reference");}
        for(SceneAttempt a:sceneAttempts.values()){if(a.status==SceneStatus.PENDING&&!Objects.equals(pendingSceneBySeat.get(a.seat),a.request))throw new IllegalArgumentException("unreferenced pending scene");if(a.status==SceneStatus.APPLIED&&!activeSceneAttempts.contains(a.request))throw new IllegalArgumentException("unreferenced applied scene");}
    }
}
