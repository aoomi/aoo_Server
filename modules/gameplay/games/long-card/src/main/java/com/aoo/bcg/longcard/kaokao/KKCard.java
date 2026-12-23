package com.aoo.bcg.longcard.kaokao;

import java.util.*;

/** XQP ww.chess.kk.KKCard 规则移植，房间与协议由 AOO 承接。 */
final class KKCard {
    private final int uid, id;
    KKCard(int uid, int id) { this.uid = uid; this.id = id; }
    int getUid() { return uid; }
    int getId() { return id; }
    int getType() { return getType(id); }
    int getVal() { return getVal(id); }
    static int getKey(int id) { return id % 100; }
    static int getType(int id) { return id / 100; }
    static int getVal(int id) { return id % 100 / 10 + id % 10; }
    static final int TYPE_CARD_SPADE = 1, TYPE_CARD_HEART = 2, TYPE_CARD_MAMMON = 5;
    static final int SPEUID_REPLACE = 520, SPEUID_MAMMON = 521;
    /** 牌(25)*/
    public static final int CARD_TWOFIVE = 25;

    /** 天牌、地牌*/
    public static final int[] TPDP = { 66, 11 };

    /** 丁丁、斧头*/
    public static final int[] DDFT = { 12, 56 };

    /** 7门红*/
    public static final int[] SEVENREED = { 211, 213, 214, 234, 244, 245, 266 };

    /** 是否天地牌*/
    public static boolean isTDP(int id)
    {
        int key = KKCard.getKey(id);
        for (int i = 0; i < TPDP.length; i++)
        {
            if (key == TPDP[i])
            {
                return true;
            }
        }
        return false;
    }

    /** 是否丁丁斧头*/
    public static boolean isDDFT(int id)
    {
        int key = KKCard.getKey(id);
        for (int i = 0; i < DDFT.length; i++)
        {
            if (key == DDFT[i])
            {
                return true;
            }
        }
        return false;
    }

    /** 是否番牌*/
    public static boolean isAddPointCard(int id)
    {
        for (int i = 0; i < KKCard.SEVENREED.length; i++)
        {
            if (id == KKCard.SEVENREED[i])
            {
                return true;
            }
        }
        return false;
}
}
