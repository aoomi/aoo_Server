package com.aoo.bcg.lobby;

import com.aoo.bcg.hall.http.HallError;
import com.aoo.bcg.gamespi.GameIdentityPolicy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;

public class LobbyRoomCreateSaga {
    private static final Duration PROCESSING_LEASE=Duration.ofSeconds(30);
    private final Store store; private final BillingPort billing; private final RoomPort rooms; private final RuleNormalizer normalizer; private final AuthorityPort authority;
    public LobbyRoomCreateSaga(Store store,BillingPort billing,RoomPort rooms,RuleNormalizer normalizer,AuthorityPort authority){this.store=Objects.requireNonNull(store);this.billing=Objects.requireNonNull(billing);this.rooms=Objects.requireNonNull(rooms);this.normalizer=Objects.requireNonNull(normalizer);this.authority=Objects.requireNonNull(authority);}

    public Map<String,Object> create(long account,String requestId,Map<String,Object> request){rejectContinuationKey(requestId);return create(Command.parse(account,requestId,request,CreationOrigin.PUBLIC));}
    /** Trusted Bootstrap entry after ClubDispatchService resolved an existing template for this member. */
    public Map<String,Object> createClubTemplate(long account,String requestId,Map<String,Object> request){rejectContinuationKey(requestId);return create(Command.parse(account,requestId,request,CreationOrigin.CLUB_TEMPLATE_ENTRY));}
    static void rejectContinuationKey(String key){if(key!=null&&key.startsWith("mahjong-rematch:"))throw HallError.bad("HALL_REQUEST_ID_CONFLICT","reserved continuation key");}
    /** Internal continuation of a verified terminal source, never the public normalize-and-create route. */
    Map<String,Object> createVerifiedMahjongContinuation(MahjongRematchPolicy.Plan plan,long targetRoom,
            Map<String,Object> admission,String traceId) {
        var published=GameIdentityPolicy.currentByCode("mahjong1000").orElseThrow();
        if(targetRoom<=0||targetRoom==plan.sourceRoomId()||plan.lockedRules().isEmpty())
            throw HallError.bad("HALL_REMATCH_INVALID_TARGET","新房间权威标识无效");
        Map<String,Object> request=new LinkedHashMap<>(admission);
        request.put("roomId",targetRoom);
        request.put("gameId",published.gameId());
        request.put("playVersion",published.playVersion());
        request.put("clientVersion","3.8.8");
        request.put("stateVersion",1);
        request.put("ruleRevision",plan.revision().asMap());
        request.put("scope",plan.origin().scope().asMap());
        request.put("rules",plan.lockedRules());
        request.put("_traceId",traceId);
        Command command=Command.parse(plan.actorAccountId(),plan.operationKey(),request,plan.creationOrigin())
                .withValidatedRules(plan.lockedRules());
        return execute(command,OpeningAdmission.requireOwner(command),false);
    }

    private Map<String,Object> create(Command command){
        return execute(command,Objects.requireNonNull(normalizer.normalize(Objects.requireNonNull(command)),"normalized command"),false);
    }
    private volatile HallSeatCommandGate seatCommands;
    public void installSeatCommandGate(HallSeatCommandGate gate){
        if(seatCommands!=null)throw new IllegalStateException("seat command guard already installed");
        seatCommands=Objects.requireNonNull(gate);
    }
    private Map<String,Object> execute(Command command,Command normalized,boolean finalRecovery){
        var gate=seatCommands;
        return gate==null?runSaga(command,normalized,finalRecovery):
               gate.run(normalized.accountId(),normalized.requestId(),HallSeatCommandGate.Kind.CREATE,
                       ()->runSaga(command,normalized,finalRecovery));
    }
    private Map<String,Object> runSaga(Command command,Command normalized,boolean finalRecovery){
        State initial=finalRecovery?store.find(normalized.requestId()):store.begin(normalized);
        if(!initial.requestHash().equals(normalized.requestHash()))throw HallError.conflict("HALL_REQUEST_ID_CONFLICT","requestId was reused with different input");
        String token=UUID.randomUUID().toString();if(!store.acquire(normalized.requestId(),token,PROCESSING_LEASE))throw HallError.conflict("HALL_CREATE_IN_PROGRESS","room creation is already in progress");
        try{
            State state=store.find(normalized.requestId());
            if(state.step()==Step.CONFIRMED)return state.response();
            if(finalRecovery&&state.step()!=Step.AUTHORITY_CREATED)
                throw new FinalConfirmationRecoveryException("original final confirmation state changed",null);
            if(state.step()==Step.COMPENSATED)throw HallError.conflict("HALL_CREATE_COMPENSATED","previous room creation was compensated; use a new requestId");
            if(state.step()==Step.COMPENSATION_PENDING){
                boolean pending=compensate(command,state,new IllegalStateException("retry compensation"));
                throw new HallError(pending?503:409,pending?"HALL_COMPENSATION_PENDING":"HALL_CREATE_COMPENSATED",pending?"room creation compensation is pending":"previous room creation was compensated; use a new requestId");
            }
            try{
                if(before(state.step(),Step.RESERVED)){billing.reserve(normalized);state=store.advance(normalized.requestId(),state.version(),Step.RESERVED,null);}
                if(before(state.step(),Step.REGISTERED)){rooms.register(normalized);state=store.advance(normalized.requestId(),state.version(),Step.REGISTERED,null);}
                if(before(state.step(),Step.AUTHORITY_CREATED)){
                    Map<String,Object> lease=requireLease(normalized,authority.create(normalized));
                    try{state=store.advance(normalized.requestId(),state.version(),Step.AUTHORITY_CREATED,lease);}catch(RuntimeException persistenceFailure){throw new AuthorityPersistenceException(persistenceFailure);}
                }else{
                    Map<String,Object> recovered=requireLease(normalized,authority.recover(normalized));
                    Map<String,Object> durable=requireLease(normalized,state.response());
                    if(fencing(recovered)!=fencing(durable))throw new IllegalStateException("room authority fencing token changed during recovery");
                }
                RoomConfirmation confirmation=Objects.requireNonNull(rooms.confirmCompletion(normalized,state.version()+1),"room confirmation");
                Map<String,Object> response=new LinkedHashMap<>(confirmation.response());response.putAll(state.response());
                try{billing.confirm(normalized);}catch(RuntimeException failure){
                    if(confirmation.previouslyConfirmed())throw new FinalConfirmationRecoveryException("confirmed room billing replay requires recovery",failure);
                    throw failure;
                }
                try{return store.advance(normalized.requestId(),state.version(),Step.CONFIRMED,response).response();}
                catch(FinalConfirmationRecoveryException failure){throw failure;}
                catch(RuntimeException failure){throw new FinalConfirmationRecoveryException("final room confirmation persistence requires recovery",failure);}
            }catch(AuthorityPersistenceException failure){throw failure;}
            catch(FinalConfirmationRecoveryException failure){throw failure;}
            catch(RuntimeException failure){
                if(finalRecovery)throw new FinalConfirmationRecoveryException("original final confirmation requires recovery",failure);
                compensate(normalized,state,failure);throw failure;
            }
        }finally{store.release(normalized.requestId(),token);}
    }

    public RecoveryReport recoverPending(int limit){int completed=0,pending=0;List<String> failures=new ArrayList<>();for(Pending item:store.pending(Math.max(1,Math.min(limit,256))))try{
        var finalCommand=item.requestId().startsWith("mahjong-rematch:")
                ? store.recoverVerifiedMahjongContinuation(item)
                : store.recoverValidatedOpenRoom(item);
        if(finalCommand.isPresent()){
            // This command already passed normalization on the original request.
            // Resubmit the same identity and lease through the idempotent final step.
            var verified=finalCommand.orElseThrow();
            execute(verified,verified,true);
        }else{
            CreationOrigin origin=CreationOrigin.persisted(item.request().get("_creationOrigin"));
            create(Command.parse(item.accountId(),item.requestId(),item.request(),origin));
        }
        completed++;
    }catch(HallError error){if(!"HALL_CREATE_IN_PROGRESS".equals(error.code())){pending++;failures.add(item.requestId()+':'+error.code());}}catch(RuntimeException error){pending++;failures.add(item.requestId()+':'+error.getClass().getSimpleName());}return new RecoveryReport(completed,pending,List.copyOf(failures));}
    private boolean compensate(Command command,State state,RuntimeException failure){if(state.step()==Step.CONFIRMED||state.step()==Step.COMPENSATED)return false;Step origin=state.step()==Step.COMPENSATION_PENDING?state.compensationOrigin():state.step();if(origin==null)throw new IllegalStateException("room saga compensation origin missing",failure);boolean pending=false;if(origin.ordinal()>=Step.AUTHORITY_CREATED.ordinal())try{authority.destroy(command,state.response());}catch(RuntimeException ignored){pending=true;}if(origin.ordinal()>=Step.REGISTERED.ordinal())try{rooms.remove(command);}catch(RuntimeException ignored){pending=true;}try{billing.release(command);}catch(RuntimeException ignored){pending=true;}store.fail(command.requestId(),state.version(),pending?Step.COMPENSATION_PENDING:Step.COMPENSATED,origin,failure.getClass().getSimpleName());return pending;}
    private static boolean before(Step current,Step target){return current.ordinal()<target.ordinal();}
    private static long fencing(Map<String,Object> lease){Object value=lease.get("fencingToken");if(!(value instanceof Number number)||number.longValue()<=0)throw new IllegalStateException("authority fencing token missing");return number.longValue();}
    private static Map<String,Object> requireLease(Command command,Map<String,Object> lease){if(lease==null||number(lease,"roomId")!=command.roomId()||number(lease,"gameId")!=command.gameId()||!command.playVersion().equals(String.valueOf(lease.get("playVersion"))))throw new IllegalStateException("room authority returned a mismatched lease");fencing(lease);return Map.copyOf(lease);}
    private static long number(Map<String,Object> value,String key){Object raw=value.get(key);return raw instanceof Number number?number.longValue():0;}

    public enum Step{STARTED,RESERVED,REGISTERED,AUTHORITY_CREATED,CONFIRMED,COMPENSATION_PENDING,COMPENSATED}
    public enum CreationOrigin{PUBLIC,CLUB_TEMPLATE_ENTRY;static CreationOrigin persisted(Object value){return CLUB_TEMPLATE_ENTRY.name().equals(String.valueOf(value))?CLUB_TEMPLATE_ENTRY:PUBLIC;}}
    public record Command(long accountId,String requestId,long roomId,int gameId,String playVersion,RuleRevision ruleRevision,String clientVersion,long stateVersion,Map<String,Object>rules,Scope scope,Map<String,Object>admission,String traceId,CreationOrigin creationOrigin,String requestHash,boolean normalizedRules){
        public Command(long accountId,String requestId,long roomId,int gameId,String playVersion,String clientVersion,long stateVersion,Map<String,Object>rules,Scope scope,Map<String,Object>admission,String traceId,String requestHash){this(accountId,requestId,roomId,gameId,playVersion,null,clientVersion,stateVersion,rules,scope,admission,traceId,CreationOrigin.PUBLIC,requestHash,false);}
        public Command(long accountId,String requestId,long roomId,int gameId,String playVersion,String clientVersion,long stateVersion,Map<String,Object>rules,Scope scope,Map<String,Object>admission,String traceId,CreationOrigin origin,String requestHash){this(accountId,requestId,roomId,gameId,playVersion,null,clientVersion,stateVersion,rules,scope,admission,traceId,origin,requestHash,false);}
        public Command(long accountId,String requestId,long roomId,int gameId,String playVersion,RuleRevision revision,String clientVersion,long stateVersion,Map<String,Object>rules,Scope scope,Map<String,Object>admission,String traceId,CreationOrigin origin,String requestHash){this(accountId,requestId,roomId,gameId,playVersion,revision,clientVersion,stateVersion,rules,scope,admission,traceId,origin,requestHash,false);}
        public Command withRules(Map<String,Object> rules){return withRulesInternal(rules,false);}
        /** Only the Hall rule normalizer may mark a command as canonical. */
        public Command withValidatedRules(Map<String,Object> normalizedRules){return withRulesInternal(normalizedRules,true);}
        private Command withRulesInternal(Map<String,Object> normalizedRules,boolean validated){
            Map<String,Object> rules=Map.copyOf(Objects.requireNonNull(normalizedRules));
            String canonical=accountId+"|"+roomId+"|"+gameId+"|"+playVersion+"|"+canonical(ruleRevision==null?Map.of():ruleRevision.asMap())+"|"+clientVersion+"|"+stateVersion+"|"+canonical(rules)+"|"+canonical(scope.asMap())+"|"+canonical(admission)+"|"+creationOrigin;
            return new Command(accountId,requestId,roomId,gameId,playVersion,ruleRevision,clientVersion,stateVersion,rules,scope,admission,traceId,creationOrigin,sha256(canonical),validated);
        }
        public static Command parse(long account,String requestId,Map<String,Object> body){return parse(account,requestId,body,CreationOrigin.PUBLIC);}
        public static Command parse(long account,String requestId,Map<String,Object> body,CreationOrigin origin){
            if(requestId==null||!requestId.matches("[A-Za-z0-9_.:-]{16,128}"))throw HallError.bad("HALL_INVALID_REQUEST","requestId must be 16-128 safe characters");
            long room=positive(body,"roomId"),state=positive(body,"stateVersion"),game=positive(body,"gameId");String play=text(body,"playVersion"),client=text(body,"clientVersion");
            if (game > Integer.MAX_VALUE) {
                throw HallError.bad("HALL_IDENTITY_NOT_CURRENT_PUBLISHED", "gameId is outside the published identity range");
            }
            try {
                GameIdentityPolicy.requireCurrentPublished((int) game, play);
            } catch (IllegalArgumentException rejected) {
                throw HallError.conflict("HALL_IDENTITY_NOT_CURRENT_PUBLISHED", rejected.getMessage());
            }
            if(!play.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}"))throw HallError.bad("HALL_INVALID_REQUEST","invalid playVersion");
            if(body.containsKey("regionCode")||body.containsKey("result")||body.containsKey("state")||body.containsKey("settlement")||body.containsKey("winner"))throw HallError.bad("HALL_AUTHORITATIVE_FIELD_FORBIDDEN","client cannot submit region routing or authoritative results");
            RuleRevision revision=RuleRevision.parse(body.get("ruleRevision"));
            @SuppressWarnings("unchecked")Map<String,Object> raw=body.get("rules")instanceof Map<?,?> map?(Map<String,Object>)map:Map.of();
            if(raw.containsKey("regionCode"))throw HallError.bad("HALL_AUTHORITATIVE_FIELD_FORBIDDEN","regionCode is a catalog filter and cannot route a room");
            Map<String,Object> rules=Map.copyOf(raw);Scope scope=Scope.parse(body.get("scope"));Map<String,Object>admission=admission(body);String trace=String.valueOf(body.getOrDefault("_traceId",requestId));
            String canonical=account+"|"+room+"|"+game+"|"+play+"|"+canonical(revision.asMap())+"|"+client+"|"+state+"|"+canonical(rules)+"|"+canonical(scope.asMap())+"|"+canonical(admission)+"|"+origin;
            return new Command(account,requestId,room,Math.toIntExact(game),play,revision,client,state,rules,scope,admission,trace,origin,sha256(canonical));
        }
        public boolean jointDebugging(){return Boolean.TRUE.equals(admission.get("_jointDebugging"));}
        public Map<String,Object> requestBody(){Map<String,Object> body=new LinkedHashMap<>();body.put("roomId",roomId);body.put("gameId",gameId);body.put("playVersion",playVersion);if(ruleRevision!=null)body.put("ruleRevision",ruleRevision.asMap());body.put("clientVersion",clientVersion);body.put("stateVersion",stateVersion);body.put("rules",rules);body.put("scope",scope.asMap());body.put("admission",admission);body.put("_traceId",traceId);body.put("_creationOrigin",creationOrigin.name());if(jointDebugging())body.put("jointDebugging",true);return body;}
        private static Map<String,Object> admission(Map<String,Object> body){Map<String,Object>value=new LinkedHashMap<>();Object debug=body.get("jointDebugging");if(body.containsKey("jointDebugging")&&!(debug instanceof Boolean))throw HallError.bad("HALL_INVALID_REQUEST","jointDebugging must be a boolean");if(Boolean.TRUE.equals(debug)){if("false".equalsIgnoreCase(System.getenv().getOrDefault("AOO_JOINT_DEBUGGING_ROBOTS_ENABLED","true")))throw HallError.conflict("HALL_JOINT_DEBUGGING_DISABLED","joint debugging robots are disabled");value.put("_jointDebugging",true);}Object ip=body.get("_admissionIp");if(ip instanceof String text&&!text.isBlank())value.put("ipAddress",text.strip());Object latitude=body.get("_admissionLatitude"),longitude=body.get("_admissionLongitude");if(latitude instanceof Number number)value.put("latitude",number.doubleValue());if(longitude instanceof Number number)value.put("longitude",number.doubleValue());return Map.copyOf(value);}
        private static long positive(Map<String,Object>body,String key){Object value=body.get(key);if(!(value instanceof Number number)||number.longValue()<=0)throw HallError.bad("HALL_INVALID_REQUEST",key+" must be positive");return number.longValue();}
        private static String text(Map<String,Object>body,String key){Object value=body.get(key);if(!(value instanceof String string)||string.isBlank())throw HallError.bad("HALL_INVALID_REQUEST",key+" is required");return string;}
        private static String canonical(Object value){if(value instanceof Map<?,?>map){TreeMap<String,Object>sorted=new TreeMap<>();map.forEach((key,item)->sorted.put(String.valueOf(key),item));StringBuilder out=new StringBuilder("{");sorted.forEach((key,item)->out.append(key).append('=').append(canonical(item)).append(';'));return out.append('}').toString();}if(value instanceof Iterable<?>items){StringBuilder out=new StringBuilder("[");items.forEach(item->out.append(canonical(item)).append(','));return out.append(']').toString();}return String.valueOf(value);}
        private static String sha256(String value){try{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));}catch(Exception error){throw new IllegalStateException("SHA-256 unavailable",error);}}
    }
    public record RuleRevision(String classificationRegionCode,long releaseId,long indexGeneration,String sourceHash){
        public static RuleRevision parse(Object raw){
            if(!(raw instanceof Map<?,?> map))throw HallError.bad("HALL_RULE_REVISION_REQUIRED","ruleRevision is required");
            Object region=map.get("classificationRegionCode"),release=map.get("releaseId"),generation=map.get("indexGeneration"),hash=map.get("sourceHash");
            if(!(region instanceof String code)||!code.matches("[A-Za-z0-9._-]{1,64}")
                    ||!(release instanceof Number releaseNumber)||releaseNumber.longValue()<=0
                    ||!(generation instanceof Number generationNumber)||generationNumber.longValue()<=0
                    ||!(hash instanceof String source)||source.isBlank())
                throw HallError.bad("HALL_INVALID_RULE_REVISION","ruleRevision fields are invalid");
            return new RuleRevision(code,releaseNumber.longValue(),generationNumber.longValue(),source.strip());
        }
        public Map<String,Object> asMap(){return Map.of("classificationRegionCode",classificationRegionCode,"releaseId",releaseId,"indexGeneration",indexGeneration,"sourceHash",sourceHash);}
    }
    public record Scope(String type,long clubId,String templateCode){
        public static Scope parse(Object raw){
            if(raw==null)return new Scope("PERSONAL",0,"");
            if(!(raw instanceof Map<?,?> map))throw HallError.bad("HALL_INVALID_REQUEST","scope must be an object");
            Object rawType=map.get("type");String type=String.valueOf(rawType==null?"PERSONAL":rawType).strip().toUpperCase(Locale.ROOT);
            if("PERSONAL".equals(type)){
                if(map.containsKey("clubId")||map.containsKey("templateCode"))throw HallError.bad("HALL_INVALID_REQUEST","personal scope cannot contain club fields");
                return new Scope(type,0,"");
            }
            if(!"CLUB".equals(type))throw HallError.bad("HALL_INVALID_REQUEST","unsupported room scope");
            Object rawClub=map.get("clubId");long club=rawClub instanceof Number number?number.longValue():0;
            Object rawTemplate=map.get("templateCode");String template=String.valueOf(rawTemplate==null?"default":rawTemplate).strip();
            if(club<=0)throw HallError.bad("HALL_INVALID_REQUEST","clubId must be positive for club scope");
            if(!template.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}"))throw HallError.bad("HALL_INVALID_REQUEST","invalid club templateCode");
            return new Scope(type,club,template);
        }
        public Map<String,Object> asMap(){return "CLUB".equals(type)?Map.of("type",type,"clubId",clubId,"templateCode",templateCode):Map.of("type","PERSONAL");}
        public boolean club(){return "CLUB".equals(type);}
    }
    public record State(String requestId,String requestHash,Step step,long version,Map<String,Object>response,Step compensationOrigin){public State{response=response==null?Map.of():Map.copyOf(response);}public State(String requestId,String requestHash,Step step,long version,Map<String,Object>response){this(requestId,requestHash,step,version,response,null);}}
    public record Pending(long accountId,String requestId,Map<String,Object>request){}
    public record RecoveryReport(int completed,int pending,List<String>failures){}
    @FunctionalInterface public interface RuleNormalizer{Command normalize(Command command);}
    public interface Store{State begin(Command command);State find(String requestId);State advance(String requestId,long expectedVersion,Step step,Map<String,Object>response);void fail(String requestId,long expectedVersion,Step step,Step compensationOrigin,String reason);default boolean acquire(String requestId,String token,Duration lease){return true;}default void release(String requestId,String token){}default List<Pending>pending(int limit){return List.of();}
        default Optional<Command> recoverValidatedOpenRoom(Pending pending){return Optional.empty();}
        default Optional<Command> recoverVerifiedMahjongContinuation(Pending pending){
            throw HallError.conflict("HALL_REMATCH_RECOVERY_PENDING","续开需要原请求和权限确认");
        }
    }
    public interface BillingPort{void reserve(Command command);void confirm(Command command);void release(Command command);}
    public record RoomConfirmation(Map<String,Object> response,boolean previouslyConfirmed){public RoomConfirmation{response=Map.copyOf(Objects.requireNonNull(response));}}
    /** A final confirmation or its durable recovery is uncertain; never compensate a confirmed room. */
    public static final class FinalConfirmationRecoveryException extends RuntimeException{
        public FinalConfirmationRecoveryException(String message,Throwable cause){super(message,cause);}
    }
    public interface RoomPort{
        void register(Command command);Map<String,Object>confirm(Command command,long stateVersion);void remove(Command command);
        default RoomConfirmation confirmCompletion(Command command,long stateVersion){return new RoomConfirmation(confirm(command,stateVersion),false);}
    }
    public interface AuthorityPort{Map<String,Object>create(Command command);Map<String,Object>recover(Command command);Map<String,Object>destroy(Command command,Map<String,Object>expectedLease);default void remove(Command command,long fencingToken){throw new IllegalStateException("ROOM_AUTHORITY_TYPED_DESTROY_REQUIRED");}}
    private static final class AuthorityPersistenceException extends RuntimeException{AuthorityPersistenceException(RuntimeException cause){super("room authority was created but saga persistence failed; recovery will reuse requestId",cause);}}
}
