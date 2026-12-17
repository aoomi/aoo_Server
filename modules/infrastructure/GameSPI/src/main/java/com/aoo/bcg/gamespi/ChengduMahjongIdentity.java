package com.aoo.bcg.gamespi;

import java.util.Optional;

/**
 * Exact engine and wire identities for Chengdu Mahjong. Recognition here is not
 * admission: new rooms still require the current signed publication and an active release.
 */
public record ChengduMahjongIdentity(int gameId, String gameCode, String playVersion) {
    public static final ChengduMahjongIdentity HISTORICAL =
            new ChengduMahjongIdentity(1001, "chengdu1001", "chengdu1001-v1.0.0");
    public static final ChengduMahjongIdentity NUMBERED =
            new ChengduMahjongIdentity(1000, "mahjong1000", "mahjong1000-v1.0.0");
    public static final String FAMILY = "mahjong:xue-zhan";
    public static final String REGION = "CN-51-01";

    // Retaining the wire route does not alias the room's game id, code or play version.
    public static final String DISPATCH = "mahjong.chengdu1001.dispatch";

    public static Optional<ChengduMahjongIdentity> find(long gameId, Object gameCode, Object playVersion) {
        if (HISTORICAL.matches(gameId, gameCode, playVersion)) return Optional.of(HISTORICAL);
        if (NUMBERED.matches(gameId, gameCode, playVersion)) return Optional.of(NUMBERED);
        return Optional.empty();
    }

    public static Optional<ChengduMahjongIdentity> find(GameDescriptor descriptor) {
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
