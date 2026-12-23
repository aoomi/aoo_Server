package com.aoo.bcg.gamespi;

import java.util.Optional;

/**
 * Exact engine and wire identities for Chengdu Mahjong. Recognition here is not
 * admission: new rooms still require the current signed publication and an active release.
 */
public record MahjongIdentity(int gameId, String gameCode, String playVersion) {
    public static final MahjongIdentity NUMBERED =
            new MahjongIdentity(1000, "mahjong1000", "mahjong1000-v1.0.0");
    public static final MahjongIdentity FOUR = new MahjongIdentity(1000, "mahjong1000", "mahjong1000-v2.0.0");
    public static final MahjongIdentity THREE = new MahjongIdentity(1001, "mahjong1001", "mahjong1001-v1.0.0");
    public static final MahjongIdentity TWO = new MahjongIdentity(1002, "mahjong1002", "mahjong1002-v1.0.0");
    public static java.util.List<MahjongIdentity> numberedIdentities() {
        return java.util.List.of(NUMBERED, FOUR, THREE, TWO);
    }
    public int fixedPlayers() {
        if (equals(FOUR)) return 4;
        if (equals(THREE)) return 3;
        return equals(TWO) ? 2 : 0;
    }
    public static boolean numberedCode(String code) {
        return numberedIdentities().stream().anyMatch(identity -> identity.gameCode().equals(code));
    }
    public static final String FAMILY = "mahjong:xue-zhan";
    public static final String REGION = "CN-51-01";

    public static final String DISPATCH = com.aoo.bcg.gamespi.protocol.GeneratedProtocolIds.MAHJONG_MAHJONG1000_DISPATCH;

    // Published rule keys and persisted session fields must survive internal refactoring.
    public static final String MATCH_SETTLEMENT = "mahjongMatchSettlement";
    public static final String CONTINUE_REQUESTS = "mahjongContinueRequests";
    public static final String REFERENCE_RULES = "mahjongReferenceRules";
    public static final String FAN_SCORING = "mahjong_fan_scoring";

    /** Only for reading the immutable rules of a room locked before the key migration. */
    public static Object referenceRules(java.util.Map<String, ?> locked) {
        return locked.containsKey(REFERENCE_RULES) ? locked.get(REFERENCE_RULES) : locked.get("chengduReferenceRules");
    }

    public static Optional<MahjongIdentity> find(long gameId, Object gameCode, Object playVersion) {
        return numberedIdentities().stream().filter(x -> x.matches(gameId,gameCode,playVersion)).findFirst();
    }

    public static Optional<MahjongIdentity> find(GameDescriptor descriptor) {
        if (descriptor == null || descriptor.category() != GameCategory.MAHJONG
                || !FAMILY.equals(descriptor.family()) || descriptor.regionScope() != RegionScope.CITY
                || !"SC".equals(descriptor.provinceCode()) || !"CD".equals(descriptor.cityCode())) {
            return Optional.empty();
        }
        return find(descriptor.gameId(), descriptor.code(), descriptor.version());
    }

    public boolean matches(long id, Object code, Object version) {
        return id == gameId && gameCode.equals(code) && playVersion.equals(version);
    }
}
