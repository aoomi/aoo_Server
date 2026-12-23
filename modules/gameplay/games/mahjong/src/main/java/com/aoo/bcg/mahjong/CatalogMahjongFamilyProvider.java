package com.aoo.bcg.mahjong;

import com.aoo.bcg.gamespi.*;
import java.util.*;

/** Single provider implementation used by all five Mahjong gameplay-family registries. */
public final class CatalogMahjongFamilyProvider extends MahjongSessionProvider {
    CatalogMahjongFamilyProvider(GameDescriptor descriptor, MahjongRegionRuntimeProfile profile) {
        super(descriptor, profile);
    }

    @Override public GameRoomFactory roomFactory() {
        return context -> new GameRoomHandle(context.roomId(), descriptor.gameId(), descriptor.version(),
                createAuthority(context), null, context.snapshotMetadataSource());
    }

    public Optional<EventReplayProvider> eventReplayProvider(){return Optional.of(CatalogMahjongFamilySession::replay);}
    public Map<String,Object> defaultConfiguration(){
        Map<String,Object> out=new LinkedHashMap<>();out.put("enabled",true);out.put("provider","native-mahjong-family");out.put("playVersion",descriptor.version());
        out.put("gameplayFamily",profile.family());out.put("runtimeArchetype",profile.archetype());out.put("regionConfig",profile.region());
        out.put("ruleComponents",profile.orderedRuleComponents());out.put("lifecycleComponents",profile.orderedLifecycleComponents());
        out.put("allowedCreateFields",profile.allowedCreateFields().stream().sorted().toList());out.put("configSchemaHash",profile.configSchemaHash());
        out.put("playerNum",MahjongIdentity.find(descriptor).map(MahjongIdentity::fixedPlayers).filter(n->n>0).orElse(4));out.put("shuffleSeed",0L);return Map.copyOf(out);
    }
    static String dispatch(MahjongRegionRuntimeProfile profile,String version) {
        return MahjongIdentity.find(profile.gameId(),profile.code(),version).isPresent()
                ? MahjongIdentity.DISPATCH : "mahjong."+profile.code()+".dispatch";
    }
    public List<RuleComponent<GameCommandRequest>> ruleComponents(){
        List<RuleComponent<GameCommandRequest>> out=new ArrayList<>();
        out.add(component("catalog-route",RuleStage.PLAY,10,request -> dispatch(profile,descriptor.version()).equals(request.msgId())
            || profile.usesTableSettlement() && request.msgId().startsWith("common.room.")));
        for(String id:profile.orderedRuleComponents())out.add(component("rule."+id,RuleStage.PLAY,20,request->true));
        for(String id:profile.orderedLifecycleComponents())out.add(component("lifecycle."+id,RuleStage.SETTLEMENT,30,request->true));
        return List.copyOf(out);
    }
    private RuleComponent<GameCommandRequest> component(String id,RuleStage stage,int priority,java.util.function.Predicate<GameCommandRequest> predicate){return new RuleComponent<>(){public String ruleId(){return"mahjong.family."+profile.family()+"."+id;}public String componentVersion(){return descriptor.version();}public RuleStage stage(){return stage;}public int priority(){return priority;}public RuleResult execute(GameCommandRequest request){return predicate.test(request)?RuleResult.accept():RuleResult.reject("MAHJONG_CATALOG_ROUTE_MISMATCH","wrong region route");}};}
    public GameCapabilityManifest capabilityManifest(){return new GameCapabilityManifest(Map.of(GameCapability.ROOM_SHUFFLE,"server-seeded family runtime; profile="+profile.archetype()));}
    MahjongRegionRuntimeProfile profile(){return profile;}
}
