package com.aoo.bcg.gamespi;

import java.util.List;
import java.util.Optional;

/** Exact newly published Chengdu seat variants; the original flexible version is not an alias. */
public record ChengduPdkIdentity(int gameId, String code, String version, int players, int table) {
    public static final String REGION = "CN-51-01";
    public static final String FAMILY = "poker:pao-de-kuai";
    public static final String LEGACY_CODE = "chengdu2001";
    public static final String LEGACY_VERSION = "chengdu2001-v1.0.0";
    public static final ChengduPdkIdentity THREE = new ChengduPdkIdentity(2001, LEGACY_CODE, "chengdu2001-v2.0.0",3,2001);
    public static final ChengduPdkIdentity TWO = new ChengduPdkIdentity(2031, "chengdu2031", "chengdu2031-v1.0.0",2,2002);
    public static final List<ChengduPdkIdentity> VARIANTS = List.of(THREE, TWO);

    public static Optional<ChengduPdkIdentity> find(long id, Object code, Object version) {
        return VARIANTS.stream().filter(i -> i.gameId == id && i.code.equals(code) && i.version.equals(version)).findFirst();
    }
    public static boolean legacy(long id, Object code, Object version) {
        return id == THREE.gameId && LEGACY_CODE.equals(code) && LEGACY_VERSION.equals(version);
    }
}
