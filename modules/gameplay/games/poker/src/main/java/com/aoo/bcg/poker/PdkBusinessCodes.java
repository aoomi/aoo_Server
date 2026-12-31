package com.aoo.bcg.poker;

import java.util.Set;

/** Stable business identities for the single PDK family. */
final class PdkBusinessCodes {
    static final String CHENGDU = "chengdu2001";
    static final String CHENGDU_TWO = com.aoo.bcg.gamespi.ChengduPdkIdentity.TWO.code();
    static final String NEIJIANG = "neijiang2002";
    static final String LIANGSHAN = "liangshan2003";
    static final String MIANNING = "mianning2004";
    static final String ANYUE = "anyue2005";
    static final String PANZHIHUA = "panzhihua2006";
    static final String WANNIAN = "wannian2007";
    static final String LEPING = "leping2008";
    static final String BOZHOU = "bozhou2009";
    static final String YUGAN = "yugan2010";
    static final String JIAN = "jian2011";
    static final String GUSHI = "gushi2012";
    static final String XIAOGAN = "xiaogan2013";
    static final String NINGDU = "ningdu2014";
    static final String HUAIHUA = "huaihua2015";
    static final String XINXIAN = "xinxian2016";
    static final String JINGDEZHEN = "jingdezhen2017";
    static final String JIANGSU = "jiangsu2018";
    static final String HENAN = "henan2019";
    static final String TAIZHOU = "taizhou2020";
    static final String HUAIBIN = "huaibin2021";
    static final String HUANGCHUAN = "huangchuan2022";
    static final String POYANG = "poyang2023";
    static final String JINTAN = "jintan2024";
    static final String GAOAN = "gaoan2025";
    static final String YIXING = "yixing2026";
    static final String XUANCHENG = "xuancheng2027";
    static final String FUZHOU = "fuzhou2028";
    static final Set<String> SMALL_SETTLEMENT_FIELDS = Set.of(
            "rule_" + NEIJIANG + "_0004",
            "rule_" + MIANNING + "_0001", "rule_" + ANYUE + "_0001", "rule_" + PANZHIHUA + "_0001");
    static final Set<String> XML_OPENINGS = Set.of(CHENGDU, CHENGDU_TWO, LIANGSHAN);
    static final Set<String> ALL = Set.of(CHENGDU, NEIJIANG, LIANGSHAN,
            MIANNING, ANYUE, PANZHIHUA, WANNIAN, LEPING, BOZHOU, YUGAN, JIAN,
            GUSHI, XIAOGAN, NINGDU, HUAIHUA, XINXIAN, JINGDEZHEN, JIANGSU,
            HENAN, TAIZHOU, HUAIBIN, HUANGCHUAN, POYANG, JINTAN, GAOAN,
            YIXING, XUANCHENG, FUZHOU);

    private static final java.util.Map<Integer,String> BY_ID = identities();

    private static java.util.Map<Integer,String> identities() {
        var result = new java.util.HashMap<Integer,String>();
        var codes = new java.util.HashSet<>(ALL);
        codes.add(CHENGDU_TWO);
        for (String code : codes) {
            var identity = com.aoo.bcg.gamespi.GameIdentityPolicy.currentByCode(code)
                    .orElseThrow(() -> new IllegalStateException("Missing registered PDK identity " + code));
            if (!PaoDeKuaiFamily.CODE.equals(identity.family()) || !code.equals(identity.gameCode())
                    || result.putIfAbsent(identity.gameId(), code) != null)
                throw new IllegalStateException("Conflicting registered PDK identity " + code);
        }
        return java.util.Map.copyOf(result);
    }

    static String codeFor(int gameId) { return BY_ID.get(gameId); }

    private PdkBusinessCodes() { }
}
