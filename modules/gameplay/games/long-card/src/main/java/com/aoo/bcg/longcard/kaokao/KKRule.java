package com.aoo.bcg.longcard.kaokao;

import java.util.*;

/** XQP ww.chess.kk.KKRule 规则移植，房间与协议由 AOO 承接。 */
final class KKRule {
    /** 规则类型（ 100、25作财神    101、硬打、软打    102、最大番数    103、古追    104、额外底分）*/
    public static final int RULETYPE_TWOFIVEASMAMMON = 100, RULETYPE_HARDPLAY = 101, RULETYPE_MAXPOINT = 102, RULETYPE_GUZHUI = 103, RULETYPE_EXTRACENT = 104;

    /** 分数来源（5、庄家加底   7、红黑胡   10、财神*n  12、七门红n番   13、黑四张n番   14、天胡  15、财神n番）*/
    public static final int SCORECASE_ZHUANGJIAJIADI = 5, SCORECASE_HONGHEIHU = 7, SCORECASE_MAMMON = 10, SCORECASE_SEVENREDPOINT = 12, SCORECASE_BLACKFOURPOINT = 13, SCORECASE_TIANHU = 14, SCORECASE_MAMMONPOINT = 15;

    record Sample(int[] getArray) {}
    private final Map<Integer,Sample> samples = new LinkedHashMap<>();
    final int players, handSize;
    final List<Integer> deck;
    private final int baseScore;

    KKRule(Map<String,Object> rules) {
        Map<?,?> opening = (Map<?,?>) Objects.requireNonNull(rules.get("_kaokaoOpeningV1"), "kaokao rules");
        ((Map<?,?>)opening.get("valuesByType")).forEach((key,row) ->
            samples.put(Integer.parseInt(key.toString()), new Sample(array(row))));
        int[] members = samples.get(10).getArray();
        players = members[0];
        handSize = members[1];
        baseScore = Integer.parseInt(rules.getOrDefault("baseScore",100).toString());
        if (players < 2 || players > 4 || handSize != 15 || baseScore <= 0) throw new IllegalArgumentException("room rules");
        int[] pairs = array(((Map<?,?>)opening.get("definitions")).get(String.valueOf(members[2])));
        List<Integer> cards = new ArrayList<>();
        for (int i=0; i<pairs.length; i+=2) {
            if (pairs[i+1] <= 0 || pairs[i+1] > 4) throw new IllegalArgumentException("card count");
            cards.addAll(Collections.nCopies(pairs[i+1], pairs[i]));
        }
        deck = List.copyOf(cards);
        if (deck.size() != 92 || getSampleType(101).getArray().length < 1 || getSampleType(102).getArray().length < 2)
            throw new IllegalArgumentException("invalid kaokao deck or limits");
    }
    private static int[] array(Object row) {
        return ((List<?>)((Map<?,?>)row).get("array")).stream().mapToInt(v -> Integer.parseInt(v.toString())).toArray();
    }
    int seconds(int type) {
        var sample = getSampleType(type);
        if (sample == null || sample.getArray().length == 0 || sample.getArray()[0] <= 0)
            throw new IllegalArgumentException("kaokao time limit " + type);
        return sample.getArray()[0];
    }
    boolean isExistType(int type) { return samples.containsKey(type); }
    Sample getSampleType(int type) { return samples.get(type); }
    double getBaseNum() { return baseScore / 100.0; }
}
