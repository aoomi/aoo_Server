package com.aoo.bcg.mahjong;

import com.aoo.bcg.gamespi.*;
import com.aoo.bcg.gamespi.time.*;
import java.util.*;
import java.util.stream.Collectors;

/** One catalog-routed state machine shared by the five Mahjong gameplay families. */
final class CatalogMahjongFamilySession implements WaitingSeatAuthority, AuthoritativeGameSession, CommonRoomPublicViewProvider, RoomAdmissionAuthority, RoomLifecycleAuthority, ParticipantPresenceAuthority, AutomaticNextRoundAuthority, com.aoo.bcg.common.room.RoomOwnerBinding.Bound {
    @Override public boolean usesFrozenWaitingRoster() { return false; }
    @Override public synchronized Map<Integer,Long> waitingSeats() {
        return usesConfiguredRules() && family.reference()!=null && "LOBBY".equals(phase)
                && configuredMatch.roundNo()==0 && !configuredMatch.roomFinished()
                ? core.waitingSeats() : Map.of();
    }
    @Override public synchronized void releaseWaitingSeats(Map<Integer,Long> departures) {
        var exact=Map.copyOf(departures);
        if(exact.isEmpty() || !waitingSeats().entrySet().containsAll(exact.entrySet()))
            throw new IllegalStateException("WAITING_MEMBER_CONFLICT");
        core.releaseWaitingSeats(exact);
    }
    @Override public com.aoo.bcg.common.room.RoomOwnerBinding.Scope roomScope() { return core.roomScope(); }
    @Override public long roomCreator() { return core.roomCreator(); }
    @Override public synchronized void admitParticipant(long player,int seat,RoomAdmissionAuthority.Admission admission){core.admitParticipant(player,seat,admission);}
    @Override public synchronized void participantPresence(long player,boolean online,java.time.Instant now){core.participantPresence(player,online,now);}
    @Override public synchronized boolean isTerminal(){return core.isTerminal();}
    @Override public synchronized String terminalReason(){return core.terminalReason();}
    @Override public synchronized RoomSocialDispatch.Roster roomSocialRoster(Map<String,Object> authorityState) {
        return core.roomSocialRoster(authorityState);
    }
    private GameCommandResult executeCommonReference(GameCommandRequest request){
        core.validateCommandContext(request);GameCommandRequest forwarded=request;
        String action="";
        if(request.msgId().equals("common.room.dispatch")){
            Object raw=request.body().get("action");if(!(raw instanceof String text)||text.isBlank())throw new IllegalArgumentException("room action required");
            action=text.trim().toLowerCase(java.util.Locale.ROOT);
            if(!Set.of("quick_text","magic_expression","voice","trusteeship").contains(action))throw new IllegalArgumentException("unsupported common room action");
            forwarded=new GameCommandRequest("common.room."+action+"_req",request.requestId(),request.sequence(),request.roomId(),request.roundNo(),request.playVersion(),request.authenticatedUserId(),request.seatId(),request.body().asMap());
        }
        GameCommandResult result=core.execute(forwarded);
        boolean social=Set.of("quick_text","magic_expression","voice").contains(action);
        if(!social)record("common-room");
        Map<String,Object> body=new LinkedHashMap<>();
        Map<String,Object> clockView=social?Map.of():viewFor(Long.parseLong(request.authenticatedUserId()));
        body.putAll(clockView);body.putAll(result.body().asMap());
        // A core command can have captured its reply before rearming the turn window.
        if(!social)for(String key:List.of("operationDeadline","serverEpochMillis")){
            if(clockView.containsKey(key))body.put(key,clockView.get(key));else body.remove(key);
        }
        GameCommandResult projected=new GameCommandResult(request.msgId().replace("_req","_resp"),request.requestId(),body);
        return result.roomSocialDelivery()==null?projected:projected.withRoomSocialDelivery(result.roomSocialDelivery());
    }
    @Override public synchronized boolean tickLifecycle(java.time.Instant now){
        if(!core.tickLifecycle(now))return false;
        if(usesConfiguredRules()&&Boolean.TRUE.equals(core.viewFor(0).get("finished"))&&configuredMatch.roundNo()<core.roundNo()){
            SettlementPayload round=scaledSettlement(core.roundNo(),version);
            configuredMatch.record(((Number)core.authoritativeState().get("roomId")).longValue(),core.roundNo(),"timeout-"+core.stateVersion(),round.scoreDelta());phase="SETTLED";
        }
        record("reference-timeout");return true;
    }
    @Override public Optional<AutomaticNextRoundAuthority> automaticNextRound() {
        return usesConfiguredRules() && family.reference() != null
                ? Optional.of(this) : Optional.empty();
    }

    private RoundSettlementPresentation settlementPresentation() {
        var locked = family.reference();
        return locked == null ? RoundSettlementPresentation.POPUP : locked.settlementPresentation();
    }

    @Override public java.time.Duration settlementDisplayDuration() {
        var presentation = settlementPresentation();
        // Keep the existing 200ms + 1s animation; only postpone the Mahjong auto-deal.
        return presentation == RoundSettlementPresentation.FLOATING
                ? java.time.Duration.ofMillis(2400) : presentation.displayDuration();
    }

    @Override public synchronized Optional<SettledRound> settledRoundForAutomaticReadiness(java.time.Instant now) {
        if (!usesConfiguredRules() || !phase.equals("SETTLED") || configuredMatch.roomFinished())
            return Optional.empty();
        int round = configuredMatch.roundNo();
        return core.automaticReadinessContext(round);
    }

    @Override public synchronized Optional<Advance> advanceAfterAutomaticReadiness(SettledRound verified,
                                                                                  java.time.Instant now) {
        if (!verified.retainedSeatsPresent() || settledRoundForAutomaticReadiness(now).filter(verified::equals).isEmpty()
                || !core.applyAutomaticReadiness(verified.number(), verified.originalSeats(), now))
            return Optional.empty();
        phase = "PLAYING";
        record("automatic-ready");
        return Optional.of(new Advance(core.roundNo(), verified.originalSeats(), false,
                new ReplayFrame(verified.number(), "replay.mahjong.lifecycle_resp", ReplayView.SEAT_PRIVATE)));
    }

    private final MahjongRegionRuntimeProfile profile;private final String version;private final Map<String,Object> createRules;
    private final ProfiledMahjongRuleFamily family;private final MahjongAuthoritativeSession core;private final List<Object> events=new ArrayList<>();private final int[]rise;private final boolean[]ting;private final MahjongMatchSettlementState configuredMatch;private final Map<String,String>configuredContinueRequests=new LinkedHashMap<>();private String phase="LOBBY";private long wrapperVersion;
    CatalogMahjongFamilySession(long room,long owner,RulePayload rules,MahjongRegionRuntimeProfile profile,String version){this.profile=profile;this.version=version;this.createRules=validated(rules.asMap(),profile);this.family=new ProfiledMahjongRuleFamily(profile,createRules);int seats=number(createRules,"playerNum",4);long seed=usesConfiguredRules()&&family.reference()!=null?com.aoo.bcg.common.random.SeededGameRandomSource.create().seed():longNumber(createRules,"shuffleSeed",room);this.core=new MahjongAuthoritativeSession(room,owner,seats,seed==0?room:seed,family,version,usesConfiguredRules(),createRules);this.rise=new int[seats];this.ting=new boolean[seats];this.configuredMatch=usesConfiguredRules()?new MahjongMatchSettlementState(number(createRules,"setCount",1)):null;}
    private CatalogMahjongFamilySession(MahjongAuthoritativeSession core,Map<String,Object> rules,MahjongRegionRuntimeProfile profile,String version,MahjongMatchSettlementState configuredMatch){this.core=core;this.createRules=rules;this.profile=profile;this.version=version;this.family=new ProfiledMahjongRuleFamily(profile,rules);int seats=number(rules,"playerNum",4);this.rise=new int[seats];this.ting=new boolean[seats];this.configuredMatch=configuredMatch;}
    public synchronized GameCommandResult execute(GameCommandRequest request){if(usesConfiguredRules()&&family.reference()!=null&&request.msgId().startsWith("common.room.")&&!request.msgId().equals("common.room.join_req")){return executeCommonReference(request);}if("common.room.join_req".equals(request.msgId())){core.validateCommandContext(request);long beforeJoin=core.stateVersion();core.execute(request);if(usesConfiguredRules()&&family.reference()!=null&&core.stateVersion()==beforeJoin)return response(request);if(usesConfiguredRules()&&Boolean.TRUE.equals(core.viewFor(Long.parseLong(request.authenticatedUserId())).get("started")))phase="PLAYING";record("join");return response(request);}String dispatch=CatalogMahjongFamilyProvider.dispatch(profile,version);if(!dispatch.equals(request.msgId()))throw new IllegalArgumentException("Mahjong catalog dispatch required");core.validateCommandContext(request);Map<String,Object>body=request.body().asMap(),payload=mapOrEmpty(body.get("payload"));String action=String.valueOf(body.getOrDefault("action","state"));if(usesConfiguredRules()&&action.equals("continue"))return continueConfigured(request);if(isBozhou()&&(action.equals("zhangZhuang")||action.equals("CBZMJZhangZhuang"))){chooseDealer(request.seatId(),number(payload,"value",0));record(action);return response(request);}if(profile.code().equals("bzqzmj")&&action.equals("baoTing")){if(!phase.equals("PLAYING"))throw new IllegalStateException("bao-ting disabled");ting[request.seatId()]=true;record(action);return response(request);}String op=normalize(action);if(phase.equals("WAITING_EX")&&!op.equals("state"))throw new IllegalStateException("WaitingEx dealer choice required");Map<String,Object>authorityBody=checkedAuthorityBody(op,payload);core.execute(new GameCommandRequest("mahjong."+profile.code()+"."+op+"_req",request.requestId(),request.sequence(),request.roomId(),request.roundNo(),request.playVersion(),request.authenticatedUserId(),request.seatId(),authorityBody));if(op.equals("start"))phase=isBozhou()&&dealerChoiceEnabled()?"WAITING_EX":"PLAYING";boolean settledRound=false;if(usesConfiguredRules()&&!op.equals("state")&&Boolean.TRUE.equals(core.viewFor(Long.parseLong(request.authenticatedUserId())).get("finished"))&&configuredMatch.roundNo()<core.roundNo()){SettlementPayload round=scaledSettlement(core.roundNo(),request.playVersion());settledRound=configuredMatch.record(request.roomId(),request.roundNo(),request.requestId(),round.scoreDelta());phase="SETTLED";}if(!op.equals("state"))record(op);if(settledRound)System.out.printf("[chengdu1001Settlement] roomId=%d playerId=%s operationId=%s stateVersion=%d roundNo=%d roomFinished=%s%n",request.roomId(),request.authenticatedUserId(),request.requestId(),stateVersion(),request.roundNo(),configuredMatch.roomFinished());return response(request);}
    private Map<String,Object>checkedAuthorityBody(String op,Map<String,Object>payload){Map<String,Object>out=new LinkedHashMap<>(payload);if(usesConfiguredRules()&&op.equals("gang")){Object raw=payload.get("stateVersion");if(!(raw instanceof Number n)||n.longValue()!=stateVersion())throw new IllegalStateException("stale gang candidate");out.put("stateVersion",core.stateVersion());}
        if(usesConfiguredRules()&&op.equals("pass")&&payload.containsKey("selfOption")){
            Object raw=payload.get("stateVersion");
            if(!(raw instanceof Number n)||n.longValue()!=stateVersion()||n.doubleValue()!=stateVersion())
                throw new IllegalStateException("stale self pass");
            out.put("stateVersion",core.stateVersion());
        }
        return out;
    }
    private GameCommandResult continueConfigured(GameCommandRequest request){String identity=request.authenticatedUserId()+":"+request.seatId()+":"+request.roundNo();String prior=configuredContinueRequests.get(request.requestId());if(prior!=null){if(!prior.equals(identity))throw new IllegalArgumentException("chengdu1001 continue requestId conflict");return response(request);}if(!phase.equals("SETTLED")||configuredMatch.roomFinished()||request.roundNo()!=configuredMatch.roundNo())throw new IllegalStateException("chengdu1001 continue unavailable");long player=Long.parseLong(request.authenticatedUserId());MahjongAuthoritativeSession.ContinueRoundResult result=core.continueRound(player,request.seatId());if(result.changed()){configuredContinueRequests.put(request.requestId(),identity);if(result.roundStarted())phase="PLAYING";record("continue");System.out.printf("[chengdu1001Continue] roomId=%d playerId=%d operationId=%s stateVersion=%d settledRound=%d confirmedSeats=%s roundStarted=%s%n",request.roomId(),player,request.requestId(),stateVersion(),request.roundNo(),core.continueSeats(),result.roundStarted());}return response(request);}
    private String normalize(String action){if(usesConfiguredRules()&&action.equals("chi"))throw new IllegalArgumentException("chengdu1001 does not allow chi");if(profile.code().equals("bzmj"))return switch(action){case"state","reconnect","CBZMJGetRoomInfo"->"state";case"join","CBZMJEnterRoom"->"join";case"ready","CBZMJReadyRoom"->"ready";case"start","CBZMJStartGame"->"start";case"discard","CBZMJOutCard"->"discard";case"draw","chi","peng","gang","hu","pass"->action;default->throw new IllegalArgumentException("unsupported bzmj action: "+action);};String op=action.equals("reconnect")?"state":action;if(!Set.of("state","join","ready","start","exchange","dingque","draw","discard","chi","peng","gang","hu","pass").contains(op))throw new IllegalArgumentException("unsupported "+profile.code()+" action: "+action);return op;}
    private boolean isBozhou(){return profile.code().equals("bzmj")||profile.code().equals("bzqzmj");}private boolean dealerChoiceEnabled(){Object z=createRules.get("zhangzhuang");if(z instanceof Number n&&n.intValue()>=0)return true;Object options=createRules.get("kexuanwanfa");return options instanceof Collection<?>c&&c.stream().anyMatch(v->Set.of("0","ZhangZhuang").contains(String.valueOf(v)));}private void chooseDealer(int seat,int value){if(!phase.equals("WAITING_EX")||seat!=0)throw new IllegalStateException("dealer-only zhang-zhuang choice");int fixed=number(createRules,"zhangzhuang",0),limit=fixed==0?rise[0]+1:fixed;if((value!=0&&value!=rise[0]+1)||value>limit)throw new IllegalArgumentException("invalid zhang-zhuang value");if(value>0)rise[0]=value;phase="PLAYING";}private void record(String op){if(!(usesConfiguredRules()&&family.reference()!=null))wrapperVersion++;events.add(Map.of("version",stateVersion(),"op",op,"after",authoritativeState()));}private GameCommandResult response(GameCommandRequest request){return new GameCommandResult("mahjong."+profile.code()+".response",request.requestId(),viewFor(Long.parseLong(request.authenticatedUserId())));}
    public synchronized Map<String,Object>viewFor(long viewer){Map<String,Object>out=new LinkedHashMap<>(core.viewFor(viewer));out.put("gameCode",profile.code());out.put("gameId",profile.gameId());out.put("gameplayFamily",profile.family());out.put("runtimeArchetype",profile.archetype());out.put("regionConfig",profile.region());out.put("ruleComponents",profile.orderedRuleComponents());out.put("lifecycleComponents",profile.orderedLifecycleComponents());out.put("createRules",createRules);out.put("phase",phase);out.put("stateVersion",stateVersion());if(usesConfiguredRules()){addConfiguredMatchView(out);out.put("settlementPresentation",settlementPresentation().name());}if(isBozhou()){out.put("zhangZhuang",Arrays.stream(rise).boxed().toList());out.put("wallReserve",14);out.put("wildcard",47);}if(profile.code().equals("bzqzmj")){List<Boolean>x=new ArrayList<>();for(boolean b:ting)x.add(b);out.put("baoTing",List.copyOf(x));}return Map.copyOf(out);}
    /** The CommonRoom shell receives one game-neutral seat projection for every Mahjong profile. */
    @Override public synchronized CommonRoomPublicView commonRoomPublicView(long viewerPlayerId) {
        Map<String,Object> view = core.viewFor(viewerPlayerId);
        Object rawSeats = view.get("seats");
        int seatCount = number(createRules, "playerNum", rawSeats instanceof Map<?,?> seats ? seats.size() : 4);
        if (seatCount < 2 || seatCount > 4) throw new IllegalStateException("Mahjong seat count must be 2..4");
        int localSeat = -1;
        List<CommonRoomPublicSeat> seats = new ArrayList<>(seatCount);
        Map<?,?> source = rawSeats instanceof Map<?,?> map ? map : Map.of();
        for (int seat = 0; seat < seatCount; seat++) {
            Object raw = source.get(seat);
            if (!(raw instanceof Map<?,?> item)) {
                seats.add(new CommonRoomPublicSeat(seat, false, null, null, null, null));
                continue;
            }
            Object rawPlayer = item.get("playerId");
            if (!(rawPlayer instanceof Number player) || player.longValue() <= 0) {
                seats.add(new CommonRoomPublicSeat(seat, false, null, null, null, null));
                continue;
            }
            long playerId = player.longValue();
            if (playerId == viewerPlayerId) localSeat = seat;
            seats.add(new CommonRoomPublicSeat(seat, true, playerId, null, null, null));
        }
        return new CommonRoomPublicView(seatCount, localSeat, seats);
    }
    public synchronized Map<String,Object>authoritativeState(){Map<String,Object>out=new LinkedHashMap<>();out.put("schemaVersion",1);out.put("gameCode",profile.code());out.put("gameId",profile.gameId());out.put("gameplayFamily",profile.family());out.put("runtimeArchetype",profile.archetype());out.put("regionConfig",profile.region());out.put("ruleComponents",profile.orderedRuleComponents());out.put("lifecycleComponents",profile.orderedLifecycleComponents());out.put("createRules",createRules);out.put("phase",phase);if(usesConfiguredRules()){addConfiguredMatchView(out);out.put("chengdu1001MatchSettlement",configuredMatch.snapshot());out.put("chengdu1001ContinueRequests",Map.copyOf(configuredContinueRequests));}if(isBozhou()){out.put("zhangZhuang",Arrays.stream(rise).boxed().toList());List<Boolean>x=new ArrayList<>();for(boolean b:ting)x.add(b);out.put("baoTing",List.copyOf(x));}out.put("wrapperVersion",wrapperVersion);out.put("stateVersion",stateVersion());Map<String,Object> authority=core.authoritativeState();out.put("mahjongAuthority",authority);if(usesConfiguredRules()&&family.reference()!=null){out.put("roomId",authority.get("roomId"));out.put("ownerId",authority.get("ownerId"));out.put("players",authority.get("players"));out.put("roomState",phase.equals("LOBBY")?"WAITING":phase.equals("SETTLED")?(configuredMatch.roomFinished()?"FINISHED":"SETTLING"):phase);}return Map.copyOf(out);}
    @Override public synchronized int settlementScoreScale(){return core.settlementScoreScale();}
    public long stateVersion(){return core.stateVersion()+wrapperVersion;}List<Object>recordedEvents(){return List.copyOf(events);}public OperationDeadline operationDeadline(){return core.operationDeadline();}public OperationDeadlineArbiter deadlineArbiter(){return core.deadlineArbiter();}public List<String>invariantViolations(){return core.invariantViolations();}public SettlementPayload settlement(int round,String requestedVersion){if(usesConfiguredRules()){if(!version.equals(requestedVersion))throw new IllegalArgumentException("settlement playVersion mismatch");return new SettlementPayload(((Number)core.authoritativeState().get("roomId")).longValue(),round,requestedVersion,configuredMatch.roundScoreDelta(round));}return scaledSettlement(round,requestedVersion);}
    private SettlementPayload scaledSettlement(int round,String requestedVersion){SettlementPayload base=core.settlement(round,requestedVersion);if(usesConfiguredRules())return base;/* AOO-0040 t104: Configured settleConfigured already returns amount values; do not multiply twice. */long unit=Math.min(MahjongRegionRulePolicies.baseUnit(createRules),MahjongRegionRulePolicies.scoreCap(createRules));Map<Long,Long>scaled=new LinkedHashMap<>();base.scoreDelta().forEach((player,delta)->scaled.put(player,Math.multiplyExact(delta,unit)));return new SettlementPayload(base.roomId(),base.roundNo(),base.playVersion(),scaled);}
    private boolean usesConfiguredRules(){return profile.usesTableSettlement();}
    private void addConfiguredMatchView(Map<String,Object>out){int currentRound=core.roundNo();boolean currentRoundScored=phase.equals("SETTLED")&&currentRound>0&&currentRound==configuredMatch.roundNo()&&configuredMatch.roundScored();out.put("roundNo",currentRound);out.put("roundScored",currentRoundScored);if(currentRoundScored)out.put("roundScoreDelta",configuredMatch.roundScoreDelta(currentRound));out.put("completedRounds",configuredMatch.roundNo());out.put("totalRounds",configuredMatch.totalRounds());out.put("roomFinished",configuredMatch.roomFinished());out.put("totalScore",configuredMatch.totalScore());out.put("continueSeats",core.continueSeats().stream().sorted().toList());}
    static StatePayload replay(StatePayload base,List<Object>ordered){Map<String,Object>current=new LinkedHashMap<>(base.asMap());long prior=((Number)current.get("stateVersion")).longValue();for(Object raw:ordered){Map<String,Object>after=map(map(raw).get("after"));long next=((Number)after.get("stateVersion")).longValue();if(next<=prior)throw new IllegalArgumentException("Mahjong family replay order/gap");current=new LinkedHashMap<>(after);prior=next;}return StatePayload.copyOf(current);}
    static CatalogMahjongFamilySession restore(Map<String,Object>state,MahjongRegionRuntimeProfile profile,String version){if(!profile.code().equals(String.valueOf(state.get("gameCode"))))throw new IllegalArgumentException("profile/state mismatch");Object savedGameId=state.get("gameId");if(savedGameId instanceof Number number&&number.intValue()!=profile.gameId())throw new IllegalArgumentException("profile/gameId mismatch");boolean configured=profile.usesTableSettlement();if(configured&&(!(savedGameId instanceof Number number)||number.doubleValue()!=profile.gameId()))throw new IllegalArgumentException("Mahjong gameId required");if(configured&&!version.equals(map(state.get("mahjongAuthority")).get("playVersion")))throw new IllegalArgumentException("Mahjong authoritative playVersion mismatch");Map<String,Object>rules=Map.copyOf(map(state.get("createRules")));ProfiledMahjongRuleFamily family=new ProfiledMahjongRuleFamily(profile,rules);MahjongMatchSettlementState match=restoreConfiguredMatch(state,rules,configured);CatalogMahjongFamilySession out=new CatalogMahjongFamilySession(MahjongAuthoritativeSession.restore(restorable(map(state.get("mahjongAuthority"))),family,configured,rules),rules,profile,version,match);out.phase=String.valueOf(state.getOrDefault("phase","LOBBY"));if(state.get("zhangZhuang")instanceof List<?>r)for(int i=0;i<r.size();i++)out.rise[i]=((Number)r.get(i)).intValue();if(state.get("baoTing")instanceof List<?>t)for(int i=0;i<t.size();i++)out.ting[i]=Boolean.TRUE.equals(t.get(i));Object requests=state.get("chengdu1001ContinueRequests");if(requests instanceof Map<?,?>values)values.forEach((id,identity)->out.configuredContinueRequests.put(String.valueOf(id),String.valueOf(identity)));out.wrapperVersion=((Number)state.getOrDefault("wrapperVersion",0)).longValue();return out;}
    private static MahjongMatchSettlementState restoreConfiguredMatch(Map<String,Object>state,Map<String,Object>rules,boolean configured){if(!configured)return null;Object saved=state.get("chengdu1001MatchSettlement");if(saved!=null)return MahjongMatchSettlementState.restore(saved);Object authorityState=map(state.get("mahjongAuthority")).get("state");boolean finished=authorityState instanceof MahjongState mahjongState&&mahjongState.finished()||authorityState instanceof Map<?,?>values&&Boolean.TRUE.equals(values.get("finished"));if(finished)throw new IllegalArgumentException("finished chengdu1001 snapshot lacks match settlement state");return new MahjongMatchSettlementState(number(rules,"setCount",1));}
    private static Map<String,Object>validated(Map<String,Object>raw,MahjongRegionRuntimeProfile profile){Map<String,Object>out=new LinkedHashMap<>(raw);int seats=number(out,"playerNum",4);if(seats<2||seats>4)throw new IllegalArgumentException("playerNum must be 2..4");out.putIfAbsent("playerNum",seats);out.putIfAbsent("shuffleSeed",0L);out.put("configSchemaHash",profile.configSchemaHash());return Map.copyOf(out);}
    private static int number(Map<String,Object>map,String key,int fallback){return map.get(key)instanceof Number n?n.intValue():fallback;}private static long longNumber(Map<String,Object>map,String key,long fallback){return map.get(key)instanceof Number n?n.longValue():fallback;}private static Map<String,Object>mapOrEmpty(Object value){return value instanceof Map<?,?>?map(value):Map.of();}private static Map<String,Object>map(Object value){if(!(value instanceof Map<?,?>source))throw new IllegalArgumentException("map required");Map<String,Object>out=new LinkedHashMap<>();source.forEach((k,v)->out.put(String.valueOf(k),v));return out;}
    private static Map<String,Object>restorable(Map<String,Object>saved){Map<String,Object>out=new LinkedHashMap<>(saved);if(saved.get("openingReplacements")instanceof List<?>items)out.put("openingReplacements",items.stream().map(item->item instanceof MahjongRegionalRules.ReplacementEvent event?Map.of("seat",event.seat(),"flowerTile",event.flowerTile(),"replacementTile",event.replacementTile()):item).toList());if(saved.get("state")instanceof MahjongState state){Map<String,Object>s=new LinkedHashMap<>();s.put("wall",state.wall());s.put("hands",state.hands());s.put("currentSeat",state.currentSeat());s.put("currentSeatHasDrawn",state.currentSeatHasDrawn());s.put("lastDiscard",state.lastDiscard());s.put("lastDiscardSeat",state.lastDiscardSeat());s.put("window",Map.of("candidates",state.window().candidates().entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey,e->e.getValue().stream().map(Enum::name).toList()))));s.put("finished",state.finished());s.put("winnerSeat",state.winnerSeat());s.put("melds",state.melds());s.put("winners",state.winners().stream().sorted().toList());s.put("lastDrawnTile",state.lastDrawnTile());s.put("openingSelections",state.openingSelections().snapshot());out.put("state",s);}return out;}
}
