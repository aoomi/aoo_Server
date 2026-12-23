package com.aoo.bcg.mahjong;

/** Shared standard Mahjong engine used by core contracts and catalog profiles. */
public final class StandardMahjongFamily implements MahjongRuleFamily {
    private final StandardMahjongRuleSet rules;

    public StandardMahjongFamily(StandardMahjongConfig config) {
        this.rules = new StandardMahjongRuleSet(config);
    }

    @Override public String familyCode() { return "mahjong-standard"; }
    @Override public MahjongRuleSet<MahjongState> ruleSet() { return rules; }
}
