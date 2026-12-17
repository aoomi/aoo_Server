package com.aoo.bcg.poker;
import com.aoo.bcg.common.random.SeededGameRandomSource;
import com.aoo.bcg.gamespi.*;import java.util.*;

/** Catalog bindings for the source-backed Poker engines; no code-specific SPI entries. */
public final class PokerCatalogRuntimeRegistry{
 private PokerCatalogRuntimeRegistry(){}
 public static Optional<GameProvider>providerFor(GameDescriptor d){
  if(d.category()!=GameCategory.POKER)return Optional.empty();
  return PokerFamilyProviderFactories.providerFor(d)
    .map(provider->new PokerFamilyCatalogProvider(d,provider));
 }
}

final class PokerFamilyCatalogProvider implements GameProvider{
 private final GameDescriptor descriptor;private final GameProvider delegate;
 PokerFamilyCatalogProvider(GameDescriptor d,GameProvider p){descriptor=Objects.requireNonNull(d);delegate=Objects.requireNonNull(p);}
 public GameDescriptor descriptor(){return descriptor;}public GameRoomFactory roomFactory(){return delegate.roomFactory();}public Optional<GameCommandHandler>commandHandler(){return delegate.commandHandler();}public GameCommandCommitter commandCommitter(){return delegate.commandCommitter();}public Optional<ReconnectViewProvider<?>>reconnectViewProvider(){return delegate.reconnectViewProvider();}public Optional<SettlementProvider>settlementProvider(){return delegate.settlementProvider();}public Optional<EventReplayProvider>eventReplayProvider(){return delegate.eventReplayProvider();}public Optional<AuthoritativeGameSession>createAuthoritativeSession(RoomCreationContext c){return delegate.createAuthoritativeSession(c);}public Optional<AuthoritativeGameSession>restoreAuthoritativeSession(Map<String,Object>s){return delegate.restoreAuthoritativeSession(s);}public List<RuleComponent<GameCommandRequest>>ruleComponents(){return delegate.ruleComponents();}public GameCapabilityManifest capabilityManifest(){return delegate.capabilityManifest();}
 public Map<String,Object>defaultConfiguration(){var out=new LinkedHashMap<String,Object>(delegate.defaultConfiguration());out.put("regionalProvider",out.getOrDefault("provider","poker-family-runtime"));out.put("provider","poker-family-runtime");out.put("gameCode",descriptor.code());out.put("playVersion",descriptor.version());return Map.copyOf(out);}
}

abstract class RegionalPokerProvider implements GameProvider{
 final String code;final int id;final String version;private final String family,province;
 RegionalPokerProvider(String c,int i,String v,String f,String p){code=c;id=i;version=v;family=f;province=p;}
 public GameDescriptor descriptor(){return new GameDescriptor(id,code,code.toUpperCase(),GameCategory.POKER,family,RegionScope.PROVINCE,province,"",version);}
 public GameRoomFactory roomFactory(){return c->new GameRoomHandle(c.roomId(),id,version,create(c),null,c.snapshotMetadataSource());}abstract AuthoritativeGameSession create(RoomCreationContext c);abstract AuthoritativeGameSession restore(Map<String,Object>s);abstract StatePayload replay(StatePayload b,List<Object>e);
 public Optional<GameCommandHandler>commandHandler(){return Optional.of(this instanceof PokerGameProvider?new PokerDispatchCommandHandler():new AuthoritativeSessionCommandHandler());}public Optional<ReconnectViewProvider<?>>reconnectViewProvider(){return Optional.of((p,r)->r.requireAuthoritativeSession().viewFor(p));}public Optional<SettlementProvider>settlementProvider(){return Optional.of((r,n)->r.requireAuthoritativeSession().settlement(n,version));}public Optional<AuthoritativeGameSession>restoreAuthoritativeSession(Map<String,Object>s){return Optional.of(restore(s));}public Optional<EventReplayProvider>eventReplayProvider(){return Optional.of(this::replay);}
 public List<RuleComponent<GameCommandRequest>>ruleComponents(){return List.of(new RuleComponent<>(){public String ruleId(){return family+".provider-boundary";}public String componentVersion(){return version;}public RuleStage stage(){return RuleStage.PLAY;}public int priority(){return 100;}public RuleResult execute(GameCommandRequest request){return request.playVersion().equals(version)&&(request.msgId().startsWith("poker.")||request.msgId().startsWith("common.room."))?RuleResult.accept():RuleResult.reject("POKER_MESSAGE_REQUIRED","message does not belong to Poker runtime");}});}
}

final class PdkGameProvider extends RegionalPokerProvider implements PokerGameProvider {
 private static final System.Logger LOGGER=System.getLogger(PdkGameProvider.class.getName());
 private static final PaoDeKuaiConfig GENERIC_BASE=
   new PaoDeKuaiConfig(5,true,true,false,null,true).withCardsPerPlayer(16);
 private final String playVersion; private final boolean published;
 private final PdkRegionRules regionalRules;
 private final PaoDeKuaiConfig baseConfig; private final PaoDeKuaiFamily family;

 PdkGameProvider(GameDescriptor descriptor){
  super(descriptor.code(),descriptor.gameId(),descriptor.version(),PaoDeKuaiFamily.CODE,"");
  playVersion=descriptor.version();
  published=PdkBusinessCodes.XML_OPENINGS.contains(code);
  regionalRules=switch(descriptor.code()){
   case PdkBusinessCodes.NEIJIANG->new NeijiangPdkRules();

   case PdkBusinessCodes.MIANNING->new MianningPdkRegionRules();
   case PdkBusinessCodes.ANYUE->new AnyuePdkRegionRules();
   case PdkBusinessCodes.PANZHIHUA->new PanzhihuaPdkRegionRules();
   case PdkBusinessCodes.WANNIAN,PdkBusinessCodes.LEPING,PdkBusinessCodes.BOZHOU,
     PdkBusinessCodes.YUGAN,PdkBusinessCodes.JIAN,PdkBusinessCodes.GUSHI,
     PdkBusinessCodes.XIAOGAN,PdkBusinessCodes.NINGDU,PdkBusinessCodes.HUAIHUA,
     PdkBusinessCodes.XINXIAN,PdkBusinessCodes.JINGDEZHEN,PdkBusinessCodes.JIANGSU,
     PdkBusinessCodes.HENAN,PdkBusinessCodes.TAIZHOU,PdkBusinessCodes.HUAIBIN,
     PdkBusinessCodes.HUANGCHUAN,PdkBusinessCodes.POYANG,PdkBusinessCodes.JINTAN,
     PdkBusinessCodes.GAOAN,PdkBusinessCodes.YIXING,PdkBusinessCodes.XUANCHENG,
     PdkBusinessCodes.FUZHOU->new LegacyPdkRegionRules(descriptor.code());
   default->null;
  };
  baseConfig=regionalRules==null?GENERIC_BASE:regionalRules.defaults();
  if(regionalRules!=null){
   Map<String,Object>defaults=regionalRules.authoritativeRules(Map.of(),regionalRules.defaultPlayers());
   PaoDeKuaiConfig config=PdkPublishedRuleOptions.apply(defaults,baseConfig);
   family=familyForRestore(config,defaults,false);
  }else family=familyForRestore(baseConfig,Map.of(),false);
 }
 public PokerRuleFamily pokerFamily(){return family;}
 AuthoritativeGameSession create(RoomCreationContext c){

  if(published){
   var rules=new LinkedHashMap<>(PdkFrozenOpening.compile(c,code));
   var inputs=c.immutableRules().asMap();
   int seats=(int)rules.get("playerCount"), rounds=(int)rules.get("roundCount");
   if(!Objects.equals(inputs.get("playerCount"),seats)||!Objects.equals(inputs.get("roundCount"),rounds))
    throw new IllegalArgumentException("frozen PDK dimensions differ from Hall");
   var score=PdkPublishedRuleOptions.publishedMinorBaseScore(inputs);
   rules.put("baseScore",score.orElseThrow(()->new IllegalArgumentException("missing PDK locked base score")));
   var config=PdkPublishedRuleOptions.apply(rules,baseConfig);
   var selected=familyForRestore(config,rules,explicitlyAllowsPass(rules));
   selected=selected.withXmlOpening();
   selected.profile().validatePlayerCount(seats,config.cardsPerPlayer());
   return new PokerAuthoritativeSession(c.roomId(),c.ownerId(),seats,
     SeededGameRandomSource.create().seed(),selected,rounds).enablePublishedRoundLimit();
  }
  if(c.immutableRules().containsKey(PdkFrozenOpening.KEY))
   throw new IllegalArgumentException("unsupported frozen PDK opening provider");
  OptionalInt minorBase=
    PdkPublishedRuleOptions.publishedMinorBaseScore(c.immutableRules().asMap());
  Map<String,Object>publishedRules=
    PdkPublishedRuleOptions.normalizePublishedRoomFields(c.immutableRules(),id,playVersion);
  int seats=number(publishedRules,"playerCount",regionalRules==null?3:regionalRules.defaultPlayers());
  int rounds=number(publishedRules,"roundCount",8);
  // Randomness is server-owned. Room ids and immutable room rules are public and
  // predictable, so neither may seed a production shuffle. The generated master
  // seed is persisted by PokerAuthoritativeSession for recovery and audit.
  long seed=SeededGameRandomSource.create().seed();
  Map<String,Object> regionalInputs=publishedRules;
  if(minorBase.isPresent()&&regionalRules!=null){
   // A verified display tuple is already in hundredths, not a published
   // legacy whole-number choice. Region adapters validate their original
   // vocabulary without any encoded score, then we apply the locked value.
   regionalInputs=new LinkedHashMap<>(publishedRules);
   regionalInputs.remove("baseScore");
   regionalInputs.remove("baseScoreDisplay");
   regionalInputs.remove("scoreScale");
  }
  Integer lockedOfflineSeconds=lockedOfflineDissolveSeconds(c);
  Map<String,Object>effectiveRules=
    regionalRules==null?publishedRules:regionalRules instanceof LegacyPdkRegionRules legacy
      ?legacy.authoritativeRules(regionalInputs,seats,lockedOfflineSeconds)
      :regionalRules.authoritativeRules(regionalInputs,seats);
  if(minorBase.isPresent()){
   // Preserve every other regional rule and the legacy path when no tuple was supplied.
   effectiveRules=new LinkedHashMap<>(effectiveRules);
   effectiveRules.put("baseScore",minorBase.getAsInt());
  }
  PaoDeKuaiConfig config=PdkPublishedRuleOptions.apply(effectiveRules,baseConfig);
  if(regionalRules==null)config=config.withCardsPerPlayer(16);
  boolean allowPassByRoomRule=explicitlyAllowsPass(publishedRules);
  PaoDeKuaiFamily selected=
    familyForRestore(config,effectiveRules,allowPassByRoomRule);
  if(minorBase.isPresent())selected=selected.withPublishedHundredthsBase();
  selected.profile().validatePlayerCount(seats,config.cardsPerPlayer());
  var session=new PokerAuthoritativeSession(c.roomId(),c.ownerId(),seats,seed,selected,rounds);
  return session;
 }
 private Integer lockedOfflineDissolveSeconds(RoomCreationContext context){
  // Database releases publish one protected
  // field; Gateway passes the verified immutable Hall room lock, not request rules.
  if(regionalRules==null)return null;
  var locked=context.immutableRules().asMap();
  if(!locked.containsKey("offlineDissolveSeconds"))return null;
  if(context.snapshotMetadataSource()==null||locked.containsKey("dissolveTimeoutSeconds")
      ||!(locked.get("offlineDissolveSeconds") instanceof Integer seconds)||seconds<=0)
   throw new IllegalArgumentException("invalid locked PDK offline dissolve rule");
  return seconds;
 }

 AuthoritativeGameSession restore(Map<String,Object>s){
  Object raw=s.get("pdkRuleOptions");
  if(!(raw instanceof Map<?,?>map))
   throw new IllegalStateException("missing immutable PDK rule options");
  Map<String,Object>options=new LinkedHashMap<>();
  map.forEach((k,v)->options.put(String.valueOf(k),v));
  boolean publishedHundredths=PdkPublishedRuleOptions.publishedMinorBaseScore(options).isPresent();
  if(published && !publishedHundredths)throw new IllegalStateException("missing current PDK score unit");
  if(publishedHundredths!=PaoDeKuaiFamily.hasPublishedHundredthsKey(s.get("ruleSnapshotKey")))
   throw new IllegalStateException("PDK score unit differs from the locked rule snapshot");
  boolean repairLegacyRequiredFirstCardRounds=
    !publishedHundredths&&PdkBusinessCodes.NEIJIANG.equals(code)
      &&!"EFFECTIVE_BOMBS".equals(options.get("bombScoreMode"))
      &&number(options,"requiredFirstCard",0)==103
      &&number(options,"requiredFirstCardRounds",0)>1;
  if(repairLegacyRequiredFirstCardRounds)
   options.put("requiredFirstCardRounds",1);
  PaoDeKuaiConfig restoredConfig=PdkPublishedRuleOptions.apply(options,baseConfig);
  if(!published&&regionalRules==null)restoredConfig=restoredConfig.withCardsPerPlayer(16);
  PaoDeKuaiFamily restoredFamily=familyForRestore(restoredConfig,options,
    Boolean.TRUE.equals(options.get("allowPassByRoomRule")));
  if(published)restoredFamily=restoredFamily.withXmlOpening();
  else if(publishedHundredths)restoredFamily=restoredFamily.withPublishedHundredthsBase();
  Map<String,Object> restoredState;
  if(repairLegacyRequiredFirstCardRounds){
   Map<String,Object>corrected=new LinkedHashMap<>(s);
   corrected.put("pdkRuleOptions",Map.copyOf(options));
   corrected.put("ruleSnapshotKey",restoredFamily.ruleSnapshotKey());
   if(repairLegacyRequiredFirstCardRounds){
    int roundNo=number(corrected,"roundNo",0);
    if(roundNo>1)corrected.remove("activeRequiredFirstCard");
    int previousWinner=number(corrected,"previousWinnerSeat",-1);
    boolean repairedOpeningTurn=roundNo>1&&previousWinner>=0&&isCleanOpeningState(corrected);
    if(repairedOpeningTurn){
     corrected.put("bankerSeat",previousWinner);
     corrected.put("initialLeadSeat",previousWinner);
     corrected.put("state",withCurrentSeat(corrected.get("state"),previousWinner));
     corrected.put("operationDeadline",withDeadlineSeat(
       corrected.get("operationDeadline"),previousWinner));
    }
    LOGGER.log(System.Logger.Level.INFO,
      "[PdkRequiredFirstCardMigration] repaired gameCode={0} roomId={1} roundNo={2} stateVersion={3} previousWinnerSeat={4} openingTurnRepaired={5}",
      code,corrected.get("roomId"),roundNo,corrected.get("stateVersion"),previousWinner,
      repairedOpeningTurn);
   }
   restoredState=Map.copyOf(corrected);
  }else if(published)restoredState=s;
  else restoredState=PdkPublishedRuleOptions.migrateVerifiedLegacySnapshotIdentity(s,restoredFamily);
  var session=PokerAuthoritativeSession.restore(restoredState,restoredFamily);
  return published?session.enablePublishedRoundLimit():session;
 }
 private static int number(Map<String,Object>rules,String key,int fallback){
  Object value=rules.get(key); return value instanceof Number n?n.intValue():fallback;
 }
 private static boolean isCleanOpeningState(Map<String,Object>snapshot){
  Object rawPlays=snapshot.get("plays");
  if(rawPlays instanceof Map<?,?>plays
    &&plays.values().stream().anyMatch(value->value instanceof Number n&&n.intValue()!=0))
   return false;
  Object rawState=snapshot.get("state");
  if(rawState instanceof PokerTurnState state)
   return !state.finished()&&state.previous()==null&&state.passed().isEmpty();
  if(rawState instanceof Map<?,?>state){
   Object previous=state.get("previous"),passed=state.get("passed"),finished=state.get("finished");
   return previous==null
     &&(!(passed instanceof Collection<?>values)||values.isEmpty())
     &&!Boolean.TRUE.equals(finished);
  }
  return false;
 }
 private static Object withCurrentSeat(Object rawState,int seat){
  if(rawState instanceof PokerTurnState state)
   return new PokerTurnState(state.hands(),seat,state.previous(),state.previousSeat(),
     state.passed(),state.finished(),state.winnerSeat());
  if(rawState instanceof Map<?,?>state){
   Map<String,Object>corrected=new LinkedHashMap<>();
   state.forEach((key,value)->corrected.put(String.valueOf(key),value));
   corrected.put("currentSeat",seat);
   return corrected;
  }
  return rawState;
 }
 private static Object withDeadlineSeat(Object rawDeadline,int seat){
  if(!(rawDeadline instanceof Map<?,?>deadline))return rawDeadline;
  Object operationId=deadline.get("operationId");
  if(operationId==null||String.valueOf(operationId).isBlank())return rawDeadline;
  Map<String,Object>corrected=new LinkedHashMap<>();
  deadline.forEach((key,value)->corrected.put(String.valueOf(key),value));
  corrected.put("seatId",seat);
  return Map.copyOf(corrected);
 }
 private static boolean explicitlyAllowsPass(Map<String,Object>rules){
  return rules.containsKey("roomBeatWhenPossible")
    ?Boolean.FALSE.equals(rules.get("roomBeatWhenPossible"))
    :rules.containsKey("mustBeatWhenPossible")
      &&Boolean.FALSE.equals(rules.get("mustBeatWhenPossible"));
 }
 private PaoDeKuaiFamily familyForRestore(PaoDeKuaiConfig config,Map<String,Object>rules,
   boolean allowPassByRoomRule){
  PokerRuleProfile base=regionalRules!=null?regionalRules.profile(playVersion,rules,config)
    :PdkRuleProfiles.flexibleTwoToFourPlayers(playVersion,published?null:config.requiredFirstCard());
  return new PaoDeKuaiFamily(config,
    PdkPublishedRuleOptions.profile(playVersion,rules,config,base),allowPassByRoomRule);
 }
 StatePayload replay(StatePayload b,List<Object>e){return PokerAuthoritativeSession.replay(b,e);}
 public Map<String,Object>defaultConfiguration(){return Map.of("enabled",true,
   "playVersion",playVersion,"provider",regionalRules==null?"native-pdk":regionalRules.providerKey(),
   "gameCode",code,"deckSize",family.profile().deckSize(),
   "deckMode",published?"PUBLISHED":regionalRules==null?"GENERIC_48":regionalRules.defaultDeckMode(),
   "minimumStraightLength",family.rules().config().minimumStraightLength(),"allowFourWithTwo",family.rules().config().allowFourWithTwo(),
   "cardsPerPlayer",regionalRules==null?16:regionalRules.defaultCardsPerPlayer());}
}

final class CpGameProvider extends RegionalPokerProvider{static final int GAME_ID=392;static final String VERSION="1.0.0";CpGameProvider(){super("cp",GAME_ID,VERSION,"poker:compare-hand","chongqing");}AuthoritativeGameSession create(RoomCreationContext c){return new CpSession(c.roomId(),c.ownerId(),c.immutableRules());}AuthoritativeGameSession restore(Map<String,Object>s){return CpSession.restore(s);}StatePayload replay(StatePayload b,List<Object>e){return CpSession.replay(b,e);}public Map<String,Object>defaultConfiguration(){return Map.of("enabled",true,"playVersion",VERSION,"provider","native-cp","players",3,"deckSize",84,"moshi",0,"fanshushangxian",0,"difen",0);}}
final class HndzpGameProvider extends RegionalPokerProvider{static final int GAME_ID=267;static final String VERSION="1.0.0";HndzpGameProvider(){super("hndzp",GAME_ID,VERSION,"poker:landlord","hainan");}AuthoritativeGameSession create(RoomCreationContext c){return new HndzpSession(c.roomId(),c.ownerId(),c.immutableRules());}AuthoritativeGameSession restore(Map<String,Object>s){return HndzpSession.restore(s);}StatePayload replay(StatePayload b,List<Object>e){return HndzpSession.replay(b,e);}public Map<String,Object>defaultConfiguration(){return Map.of("enabled",true,"playVersion",VERSION,"provider","native-hndzp");}}
final class LhzpGameProvider extends RegionalPokerProvider{static final int GAME_ID=129;static final String VERSION="1.0.0";LhzpGameProvider(){super("lhzp",GAME_ID,VERSION,"poker:510k","jiangxi");}AuthoritativeGameSession create(RoomCreationContext c){return new LhzpSession(c.roomId(),c.ownerId(),c.immutableRules());}AuthoritativeGameSession restore(Map<String,Object>s){return LhzpSession.restore(s);}StatePayload replay(StatePayload b,List<Object>e){return LhzpSession.replay(b,e);}public Map<String,Object>defaultConfiguration(){return Map.of("enabled",true,"playVersion",VERSION,"provider","native-lhzp");}}
