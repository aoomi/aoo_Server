package com.aoo.bcg.mahjong;

/** Regional tables select settlement independently of wire identity. */
final class ProfiledMahjongRuleFamily implements MahjongRuleFamily {
    private final MahjongRegionRuntimeProfile profile;
    private final MahjongRuleSet<MahjongState> rules;
    private final MahjongRuleConfig reference;
    ProfiledMahjongRuleFamily(MahjongRegionRuntimeProfile profile) {
        this(profile,java.util.Map.of());
    }
    ProfiledMahjongRuleFamily(MahjongRegionRuntimeProfile profile,java.util.Map<String,Object> roomRules) {
        this.profile=profile;
        this.reference=profile.usesTableSettlement() ? MahjongRuleConfig.from(roomRules, profile.gameId()) : null;
        this.rules=reference!=null?new ConfiguredMahjongRuleSet(reference):switch(profile.family()) {
            case "mahjong:lai-zi" -> new LaiZiMahjongRuleSet(new LaiZiMahjongConfig(45,StandardMahjongConfig.defaults()));
            case "mahjong:tui-dao-hu" -> new StandardMahjongRuleSet(new StandardMahjongConfig(false,true,true));
            case "mahjong:xue-zhan", "mahjong:xue-liu" -> new StandardMahjongRuleSet(new StandardMahjongConfig(false,true,true,true,true));
            case "mahjong:standard" -> new StandardMahjongRuleSet(StandardMahjongConfig.defaults());
            default -> throw new IllegalArgumentException("unsupported Mahjong family " + profile.family());
        };
    }
    MahjongRuleConfig reference() { return reference; }
    public String familyCode(){return profile.family().replace(':','-');}
    public MahjongRuleSet<MahjongState> ruleSet(){return rules;}
    public MahjongTileSet tileSet(String version){
        if(reference!=null)return reference.inventory(version);
        if(profile.reducedSuits())return MahjongTileSet.sichuan(version);
        if(profile.flowerExtended())return MahjongTileSet.standardWithFlowers(version);
        return MahjongTileSet.standard(version);
    }
}
