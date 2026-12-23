package com.aoo.bcg.longcard.kaokao;

import java.util.*;

/** XQP ww.chess.kk.KKMayEatCardInfo 规则移植，房间与协议由 AOO 承接。 */
final class KKMayEatCardInfo {
    /** 吃牌提示(0、过  1、必偷  2、可偷  3、巴  4、扯  5、吃  6、点杠  7、暗杠  8、胡  9、报叫  10、飘  11、招)*/
    public static final int EAT_PROMPT_PASS = 0, EAT_PROMPT_MUSTFINESSE = 1, EAT_PROMPT_MAYFINESSE = 2, EAT_PROMPT_MGANG = 3, EAT_PROMPT_PENG = 4, EAT_PROMPT_EAT = 5, EAT_PROMPT_DGANG = 6, EAT_PROMPT_AGANG = 7, EAT_PROMPT_OVER = 8, EAT_PROMPT_MAX = 8, EAT_PROMPT_BAOJIAO = 9, EAT_PROMPT_PIAO = 10, EAT_PROMPT_ZHAO = 11;

    /** 玩家唯一标识*/
    private String ppk;

    /** 操作类型*/
    private int operateType;

    /** 操作数据*/
    private Set<KKCard> operateData;

    /** 所有牌*/
    private Map<Integer, Set<KKCard>> map;

    KKMayEatCardInfo(String ppk)
    {
        this.ppk = ppk;
        map = new LinkedHashMap<Integer, Set<KKCard>>();
    }

    /** 获取玩家唯一标识*/
    String getPpk()
    {
        return ppk;
    }

    /** 获取操作类型*/
    int getOperateType()
    {
        return operateType;
    }

    /** 获取操作数据*/
    Set<KKCard> getOperateData()
    {
        return operateData;
    }

    /** 设置操作*/
    void setOperate(int operateType, Set<KKCard> operateData)
    {
        this.operateType = operateType;
        this.operateData = operateData;
    }

    /** 是否有某种类型*/
    boolean isHasType(int type)
    {
        return map.get(type) != null;
    }

    /** 获取某种牌型*/
    Set<KKCard> getCard(int type)
    {
        return map.get(type);
    }

    /** 获取类型数量*/
    int getTypeNum()
    {
        return map.size();
    }

    /** 获取牌*/
    KKCard getCard(int type, int uid)
    {
        Set<KKCard> sets = map.get(type);
        for (KKCard card : sets)
        {
            if (card.getUid() == uid)
            {
                return card;
            }
        }
        return null;
    }

    /** 添加牌*/
    void add(int type, KKCard card)
    {
        Set<KKCard> sets = map.get(type);
        if (sets == null)
        {
            sets = new LinkedHashSet<KKCard>();
            map.put(type, sets);
        }
        sets.add(card);
    }

    /** 添加牌*/
    void add(int type, Set<KKCard> sets)
    {
        Set<KKCard> s = map.get(type);
        if (s == null)
        {
            s = new LinkedHashSet<KKCard>();
            map.put(type, s);
        }
        s.addAll(sets);
    }

}
