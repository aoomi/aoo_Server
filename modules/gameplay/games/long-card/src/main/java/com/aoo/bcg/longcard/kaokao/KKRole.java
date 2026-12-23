package com.aoo.bcg.longcard.kaokao;

import java.util.*;

/** XQP ww.chess.kk.KKRole 规则移植，房间与协议由 AOO 承接。 */
final class KKRole {
    private final String ppk;
    long score;
    String getPpk() { return ppk; }
    void modifyCurNum(int slot, double amount) { score += Math.round(amount * 100); }
    /** 胡牌状态(0、无  1、点炮  2、胡牌)*/
    public static final int OVERSTTUS_NONE = 0, OVERSTTUS_PLAY = 1, OVERSTTUS_OVER = 2;

    /** 胡牌状态*/
    private int overStatus;

    /** 摸牌*/
    LinkedList<KKCard> touchs;

    /** 手牌*/
    Map<Integer, KKCard> hands;

    /** 翻起的牌*/
    LinkedList<KKCard> openCards;

    /** 吃牌*/
    List<List<Integer>> eatCards;

    /** 能吃、碰、杠、偷的牌*/
    private Set<KKCard>[] mayEatCards;

    /** 全红、全黑*/
    boolean redOrBlackOver;

    /** 上次操作类型*/
    private int lastOperateType;

    /** 本轮不可胡牌*/
    boolean noMayOver;

    /** 是否小家*/
    private boolean smallRole;

    /** */
    private KKRoom room;

    /***/
    private Map<Integer, Integer> tempMap;

    /***/
    private Map<Integer, Integer> tempMap1;

    /***/
    private List<Integer> tempList;

    KKRole(KKRoom room, String ppk)
    {
        this.ppk = ppk;
        touchs = new LinkedList<KKCard>();
        hands = new LinkedHashMap<Integer, KKCard>();
        openCards = new LinkedList<KKCard>();
        eatCards = new ArrayList<List<Integer>>();
        mayEatCards = new Set[KKMayEatCardInfo.EAT_PROMPT_MAX];
        for (int i = 0; i < KKMayEatCardInfo.EAT_PROMPT_MAX; i++)
        {
            mayEatCards[i] = new LinkedHashSet<KKCard>();
        }
        this.room = room;
        tempMap = new LinkedHashMap<Integer, Integer>();
        tempMap1 = new LinkedHashMap<Integer, Integer>();
        tempList = new ArrayList<Integer>();
        reset(true);
    }

    /** 获取摸牌*/
    int getTouchUid()
    {
        return touchs.getFirst().getUid();
    }

    /** 获取摸牌*/
   KKCard getTouch(int uid)
    {
        for (int i = 0; i < touchs.size(); i++)
        {
            KKCard card = touchs.get(i);
            if (card.getUid() == uid)
            {
                return card;
            }
        }
        return null;
    }

    /** 添加手牌*/
    void addHand(KKCard card)
    {
        hands.put(card.getUid(), card);
        if (checkMustFinesse(card))
        {
            return;
        }
        checkHands(card);
    }

    /** 获取摸牌*/
    LinkedList<KKCard> getTouchs()
    {
        return touchs;
    }

    /** 添加摸牌*/
    void addTouchHand(KKCard card)
    {
        touchs.add(card);
        if (checkMustFinesse(card))
        {
            return;
        }
        checkHands(card);
    }

    /** 添加摸牌进手牌*/
    void addTouchToHand()
    {
        for (int i = 0; i < touchs.size(); i++)
        {
            KKCard card = touchs.get(i);
            hands.put(card.getUid(), card);
        }
        touchs.clear();
    }

    /** 是否存在此手牌*/
    boolean isExsitHand(int uid)
    {
        if (hands.containsKey(uid))
        {
            return true;
        }
        for (int i = 0; i < touchs.size(); i++)
        {
            if (touchs.get(i).getUid() == uid)
            {
                return true;
            }
        }
        return false;
    }

    /** 移除手牌*/
    KKCard removeHand(int uid)
    {
        KKCard card = hands.remove(uid);
        if (card == null)
        {
            for (int i = 0; i < touchs.size(); i++)
            {
                if (touchs.get(i).getUid() == uid)
                {
                    card = touchs.remove(i);
                    break;
                }
            }
        }
        if (card != null)
        {
            checkHands(card);
        }
        return card;
    }

    /** 移除自摸手牌*/
    void removeSelfTouchHand(int uid)
    {
        KKCard card = hands.remove(uid);
        if (card == null)
        {
            for (int i = 0; i < touchs.size(); i++)
            {
                if (touchs.get(i).getUid() == uid)
                {
                    card = touchs.remove(i);
                    break;
                }
            }
        }
    }

    /** 获取某牌张数*/
    int getHandNum(int id)
    {
        int num = 0;
        Iterator<KKCard> iter = hands.values().iterator();
        while (iter.hasNext())
        {
            if (iter.next().getId() == id)
            {
                num++;
            }
        }
        for (int i = 0; i < touchs.size(); i++)
        {
            if (touchs.get(i).getId() == id)
            {
                num++;
            }
        }
        return num;
    }

    /** 获取某牌张数*/
    int getNumByVal(int val)
    {
        int num = 0;
        Iterator<KKCard> iter = hands.values().iterator();
        while (iter.hasNext())
        {
            if (KKCard.getVal(iter.next().getId()) == val)
            {
                num++;
            }
        }
        for (int i = 0; i < touchs.size(); i++)
        {
            if (KKCard.getVal(touchs.get(i).getId()) == val)
            {
                num++;
            }
        }
        return num;
    }

    /** 获取手牌*/
    KKCard getHandCardByUid(int uid)
    {
        for (int i = 0; i < touchs.size(); i++)
        {
            KKCard card = touchs.get(i);
            if (card.getUid() == uid)
            {
                return card;
            }
        }
        Iterator<KKCard> iter = hands.values().iterator();
        while (iter.hasNext())
        {
            KKCard card = iter.next();
            if (card.getUid() == uid)
            {
                return card;
            }
        }
        return null;
    }

    /** 获取手牌*/
    KKCard getHandCardById(int id)
    {
        for (int i = 0; i < touchs.size(); i++)
        {
            KKCard card = touchs.get(i);
            if (card.getId() == id)
            {
                return card;
            }
        }
        Iterator<KKCard> iter = hands.values().iterator();
        while (iter.hasNext())
        {
            KKCard card = iter.next();
            if (card.getId() == id)
            {
                return card;
            }
        }
        return null;
    }

    /** 获取手牌*/
    KKCard getHandCardByVal(int val)
    {
        for (int i = 0; i < touchs.size(); i++)
        {
            KKCard card = touchs.get(i);
            if (KKCard.getVal(card.getId()) == val)
            {
                return card;
            }
        }
        Iterator<KKCard> iter = hands.values().iterator();
        while (iter.hasNext())
        {
            KKCard card = iter.next();
            if (KKCard.getVal(card.getId()) == val)
            {
                return card;
            }
        }
        return null;
    }

    /** 获取手牌数量*/
    int getHandNum()
    {
        return hands.size();
    }

    /** 获取摸牌数量*/
    int getTouchNum()
    {
        return touchs.size();
    }

    /** 获取吃牌*/
    List<List<Integer>> getEats()
    {
        return eatCards;
    }

    /** 添加翻起牌*/
    void addOpenCard(KKCard card)
    {
        for (int i = 0; i < openCards.size(); i++)
        {
            KKCard c = openCards.get(i);
            if (c.getUid() == card.getUid())
            {
                return;
            }
        }
        openCards.add(card);
    }

    /** 移除翻起牌*/
    KKCard removeOpenCard()
    {
        return openCards.removeLast();
    }

    /** 获取翻牌数量*/
    int getOpenNum(int id)
    {
        int num = 0;
        for (int i = 0; i < openCards.size(); i++)
        {
            if (openCards.get(i).getId() == id)
            {
                num++;
            }
        }
        return num;
    }

    /** 添加吃、扯、偷牌*/
    void addEatCard(List<KKCard> eats)
    {
        if (eats.size() > 1)
        {
            List<Integer> list = new ArrayList<Integer>();
            for (int i = 0; i < eats.size(); i++)
            {
                KKCard card = eats.get(i);
                list.add(card.getId());
            }
            eatCards.add(list);
            return;
        }
        KKCard card = eats.get(0);
        int k1 = KKCard.getKey(card.getId());
        for (int i = 0; i < eatCards.size(); i++)
        {
            List<Integer> list = eatCards.get(i);
            int sid = list.get(0);
            int k2 = KKCard.getKey(sid);
            if (k1 == k2)
            {
                list.add(card.getId());
                return;
            }
        }
        List<Integer> list = new ArrayList<Integer>();
        list.add(card.getId());
        eatCards.add(list);
    }

    /** 移除巴杠牌*/
    void removeBaGangCard(KKCard card)
    {
        int k1 = KKCard.getKey(card.getId());
        for (int i = 0; i < eatCards.size(); i++)
        {
            List<Integer> list = eatCards.get(i);
            int size = list.size();
            if (size == 4)
            {
                int k2 = KKCard.getKey(list.get(0));
                if (k1 == k2)
                {
                    list.remove(size - 1);
                    break;
                }
            }
        }
    }

    /** 设置胡牌状态*/
    void setOverStatus(int overStatus)
    {
        this.overStatus = overStatus;
    }

    /** 获得胡牌状态*/
    int getOverStatus()
    {
        return overStatus;
    }

    /** */
    Map<Integer, KKCard> getHands()
    {
        return hands;
    }

    /** 设置上次操作提示类型*/
    int getLastOperateType()
    {
        return lastOperateType;
    }

    /** 设置上次操作提示类型*/
    void setLastOperateType(int type)
    {
        lastOperateType = type;
    }

    /** 是否小家*/
    boolean isSmallRole()
    {
        return smallRole;
    }

    /** 设置小家*/
    void setSmallRole(boolean smallRole)
    {
        this.smallRole = smallRole;
    }

    /** 是否此吃牌提示*/
    boolean isExistPrompt(int promptType)
    {
        return mayEatCards[promptType].size() > 0;
    }

    /** 是否存在碰、杠牌提示*/
    boolean isExistPromptBySid(int promptType, int id)
    {
        Set<KKCard> sets = mayEatCards[promptType];
        for (KKCard card : sets)
        {
            if (card.getId() == id)
            {
                return true;
            }
        }
        return false;
    }

    /** 是否存在吃牌提示*/
    boolean isExistCardPrompt(int promptType, int uid)
    {
        Set<KKCard> sets = mayEatCards[promptType];
        for (KKCard card : sets)
        {
            if (card.getUid() == uid)
            {
                return true;
            }
        }
        return false;
    }

    /** 获取某sid的所有牌*/
    Set<KKCard> getEatCardBySid(int promptType, int id)
    {
        int count = 0;
        Set<KKCard> s = new LinkedHashSet<KKCard>();
        Set<KKCard> sets = mayEatCards[promptType];
        for (KKCard card : sets)
        {
            if (id == card.getId())
            {
                count++;
                s.add(card);
                if (count >= 2)
                {
                    break;
                }
            }
        }
        return s;
    }

    /** 获取吃牌集合*/
    Set<KKCard> getMayEatCard(int promptType)
    {
        return mayEatCards[promptType];
    }

    /** 添加吃牌*/
    private void addMayEatCard(int promptType, KKCard card)
    {
        mayEatCards[promptType].add(card);
    }

    /** 移除吃牌*/
    private void removeMayEatCard(int promptType, int id)
    {
        Set<KKCard> sets = mayEatCards[promptType];
        Set<KKCard> sets1 = mayEatCards[KKMayEatCardInfo.EAT_PROMPT_PASS];
        sets1.clear();
        for (KKCard card : sets)
        {
            if (card.getId() == id)
            {
                sets1.add(card);
            }
        }
        sets.removeAll(sets1);
        sets1.clear();
        sets1 = null;
    }

    /** 移除吃牌*/
    void removeMayEatCard(int promptType, KKCard card)
    {
        mayEatCards[promptType].remove(card);
    }

    /** 清除能吃的牌*/
    void clearMayEatCard(int promptType)
    {
        mayEatCards[promptType].clear();
    }

    /** 检测必偷牌*/
    boolean checkMustFinesse(KKCard card)
    {
        int id = card.getId();
        int t = KKCard.getType(id);
        if (t == KKCard.TYPE_CARD_MAMMON)
        {
            addMayEatCard(KKMayEatCardInfo.EAT_PROMPT_MUSTFINESSE, card);
            return true;
        }
        int v = KKCard.getKey(id);
        if ((v == KKCard.CARD_TWOFIVE) && (room.getRule().getSampleType(KKRule.RULETYPE_TWOFIVEASMAMMON) != null))
        {
            addMayEatCard(KKMayEatCardInfo.EAT_PROMPT_MUSTFINESSE, card);
            return true;
        }
        return false;
    }

    /** 检测明杠牌*/
    boolean checkMingGangCard(KKCard card, boolean isHas)
    {
        removeMayEatCard(KKMayEatCardInfo.EAT_PROMPT_MGANG, card.getId());
        int size = eatCards.size();
        if (size > 0)
        {
            for (int i = 0; i < size; i++)
            {
                List<Integer> list = eatCards.get(i);

                if (list.size() == 3 && list.get(0) == card.getId())
                {
                    if (isHas)
                    {
                        addMayEatCard(KKMayEatCardInfo.EAT_PROMPT_MGANG, card);
                    }
                    return true;
                }
            }
        }
        return false;
    }

    /** 每轮摸牌完毕检测明杠牌*/
    void checkMingGangCardGroup(KKCard card)
    {
        int id = card.getId();
        Iterator<KKCard> iter = hands.values().iterator();
        while (iter.hasNext())
        {
            KKCard c = iter.next();
            checkMingGangCard(c, true);
        }
        for (int i = 0; i < touchs.size(); i++)
        {
            KKCard c = touchs.get(i);
            checkMingGangCard(c, true);
        }
    }

    /** 检测吃牌*/
    boolean checkEatCards(KKCard card)
    {
        if (hands.size() <= 1)
        {
            return false;
        }
        boolean flag = false;
        clearMayEatCard(KKMayEatCardInfo.EAT_PROMPT_EAT);
        int val = KKCard.getVal(card.getId());
        Iterator<KKCard> iter = hands.values().iterator();
        while (iter.hasNext())
        {
            KKCard c = iter.next();
            int v = KKCard.getVal(c.getId());
            if (val + v == 14)
            {
                flag = true;
                addMayEatCard(KKMayEatCardInfo.EAT_PROMPT_EAT, c);
            }
        }
        for (int i = 0; i < touchs.size(); i++)
        {
            KKCard c = touchs.get(i);
            int v = KKCard.getVal(c.getId());
            if (val + v == 14)
            {
                flag = true;
                addMayEatCard(KKMayEatCardInfo.EAT_PROMPT_EAT, c);
            }
        }
        return flag;
    }

    /** 全红、全黑检测(小家检测  过滤丁丁和斧头)*/
    int checkRedOrBlack(KKCard card)
    {
        boolean twoFiveAsMammon = (room.getRule().getSampleType(KKRule.RULETYPE_TWOFIVEASMAMMON) != null);
        int type = 0;
        if (card != null && !KKCard.isDDFT(card.getId()))
        {
            int t = KKCard.getType(card.getId());
            if (t == KKCard.TYPE_CARD_MAMMON)
            {
                return 0;
            }
            int k = KKCard.getKey(card.getId());
            if (k == KKCard.CARD_TWOFIVE && twoFiveAsMammon)
            {
                return 0;
            }
            if (t == KKCard.TYPE_CARD_SPADE)
            {
                type = 1;
            }
            else
            {
                type = 2;
            }
        }
        Iterator<KKCard> iter = hands.values().iterator();
        while (iter.hasNext())
        {
            KKCard c = iter.next();
            if (KKCard.isDDFT(c.getId()))
            {
                continue;
            }
            int t = KKCard.getType(c.getId());
            if (t == KKCard.TYPE_CARD_MAMMON)
            {
                return 0;
            }
            int k = KKCard.getKey(c.getId());
            if (k == KKCard.CARD_TWOFIVE && twoFiveAsMammon)
            {
                return 0;
            }
            if (t == KKCard.TYPE_CARD_SPADE)
            {
                t = 1;
            }
            else
            {
                t = 2;
            }
            if (type == 0)
            {
                type = t;
            }
            else
            {
                if (type != t)
                {
                    return 0;
                }
            }
        }
        for (int i = 0; i < touchs.size(); i++)
        {
            KKCard c = touchs.get(i);
            if (KKCard.isDDFT(c.getId()))
            {
                continue;
            }
            int t = KKCard.getType(c.getId());
            if (t == KKCard.TYPE_CARD_MAMMON)
            {
                return 0;
            }
            int k = KKCard.getKey(c.getId());
            if (k == KKCard.CARD_TWOFIVE && twoFiveAsMammon)
            {
                return 0;
            }
            if (t == KKCard.TYPE_CARD_SPADE)
            {
                t = 1;
            }
            else
            {
                t = 2;
            }
            if (type == 0)
            {
                type = t;
            }
            else
            {
                if (type != t)
                {
                    return 0;
                }
            }
        }
        for (int i = 0; i < eatCards.size(); i++)
        {
            List<Integer> list = eatCards.get(i);
            for (int j = 0; j < list.size(); j++)
            {
                int id = list.get(j);
                if (KKCard.isDDFT(id))
                {
                    continue;
                }
                int t = KKCard.getType(id);
                if (t == KKCard.TYPE_CARD_MAMMON)
                {
                    continue;
                }
                int k = KKCard.getKey(id);
                if (k == KKCard.CARD_TWOFIVE && twoFiveAsMammon)
                {
                    continue;
                }
                if (t == KKCard.TYPE_CARD_SPADE)
                {
                    t = 1;
                }
                else
                {
                    t = 2;
                }
                if (type == 0)
                {
                    type = t;
                }
                else
                {
                    if (type != t)
                    {
                        return 0;
                    }
                }
            }
        }
        return type;
    }

    /** 检测胡牌*/
    int checkOverCard(KKCard c, boolean twoFiveAsMammon)
    {
        int t = KKCard.getType(c.getId());
        if (t == KKCard.TYPE_CARD_MAMMON)
        {
            return -1;
        }
        if (twoFiveAsMammon && KKCard.getKey(c.getId()) == KKCard.CARD_TWOFIVE)
        {
            return -1;
        }
        int v = KKCard.getVal(c.getId());
        Object o = tempMap.get(v);
        if (o == null)
        {
            tempMap.put(v, 1);
        }
        else
        {
            tempMap.put(v, (Integer) o + 1);
        }
        return 0;
    }

    /** 统计相同牌的张数 */
    void RedPointTotalSameCardNum(int id)
    {
        Object o = tempMap1.get(id);
        if (o == null)
        {
            tempMap1.put(id, 1);
        }
        else
        {
            tempMap1.put(id, (Integer) o + 1);
        }
    }

    /** 获取红点数 */
    int getRedPoint()
    {
        int num = 0;
        boolean twoFiveAsMammon = (room.getRule().getSampleType(KKRule.RULETYPE_TWOFIVEASMAMMON) != null);
        Iterator<Integer> iter = tempMap1.keySet().iterator();
        while (iter.hasNext())
        {
            int id = iter.next();
            int n = tempMap1.get(id);
            int type = KKCard.getType(id);
            if ((type == KKCard.TYPE_CARD_MAMMON) || (twoFiveAsMammon && KKCard.getKey(id) == KKCard.CARD_TWOFIVE))
            {
                num += (n * 2);
            }
            else if (type == KKCard.TYPE_CARD_HEART)
            {
                num += n;
            }
        }
        return num;
    }

    /** 检测胡牌(只有自摸的7才可以胡牌)*/
    boolean checkOverCard(KKCard card, Object[] objs)
    {
        tempMap.clear();
        tempMap1.clear();
        boolean twoFiveAsMammon = (room.getRule().getSampleType(KKRule.RULETYPE_TWOFIVEASMAMMON) != null);
        if (card != null)
        {
            int result = checkOverCard(card, twoFiveAsMammon);
            if (result < 0)
            {
                return false;
            }
            RedPointTotalSameCardNum(card.getId());
        }
        Iterator<KKCard> iter = hands.values().iterator();
        while (iter.hasNext())
        {
            KKCard c = iter.next();
            int result = checkOverCard(c, twoFiveAsMammon);
            if (result < 0)
            {
                return false;
            }
            RedPointTotalSameCardNum(c.getId());
        }
        for (int i = 0; i < touchs.size(); i++)
        {
            KKCard c = touchs.get(i);
            int result = checkOverCard(c, twoFiveAsMammon);
            if (result < 0)
            {
                return false;
            }
            RedPointTotalSameCardNum(c.getId());
        }

        for (int v = 1; v < 8; v++)
        {

            int n = tempMap.getOrDefault(v, 0);
            if (v == 7 && n % 2 != 0)
            {
                if (objs != null)
                {
                    objs[0] = -1;
                }
                return false;
            }
            int n1 = tempMap.getOrDefault(14 - v, 0);
            if (n != n1)
            {
                if (objs == null || (int)objs[0] > 0 || !(n + 1 == n1 || n1 + 1 == n))
                {
                    if (objs != null)
                    {
                        objs[0] = -1;
                    }
                    return false;
                }
                objs[0] = (n > n1 ? v : 14 - v);
            }
        }
        boolean flag = false;

        if (smallRole)
        {

            int t = checkRedOrBlack(card);
            if (t != 0)
            {
                flag = true;
                if (objs == null)
                {
                    redOrBlackOver = true;
                }
                else
                {
                    objs[1] = -t;
                    objs[2] = Integer.MAX_VALUE;
                }
            }
            else
            {
                int needRed = 5;
                int red = getRedPoint();
                red += getEatRedPoint(twoFiveAsMammon);
                if (red >= needRed)
                {
                    flag = true;
                }
                if (objs != null)
                {
                    objs[1] = needRed;
                    objs[2] = red;
                }
            }
        }
        else
        {
            int needRed = 14;
            if (room.getBanker().endsWith(getPpk()))
            {
                needRed = 16;
            }
            int red = getRedPoint();
            red += getEatRedPoint(twoFiveAsMammon);
            if (red >= needRed)
            {
                flag = true;
            }
            if (objs != null)
            {
                objs[1] = needRed;
                objs[2] = red;
            }
        }
        tempMap.clear();
        tempMap1.clear();
        return flag;
    }

    /** 检查红点数*/
    void checkRedPointNum(Object[] objs)
    {
        tempMap1.clear();
        boolean twoFiveAsMammon = (room.getRule().getSampleType(KKRule.RULETYPE_TWOFIVEASMAMMON) != null);
        Iterator<KKCard> iter = hands.values().iterator();
        while (iter.hasNext())
        {
            RedPointTotalSameCardNum(iter.next().getId());
        }
        for (int i = 0; i < touchs.size(); i++)
        {
            RedPointTotalSameCardNum(touchs.get(i).getId());
        }

        if (smallRole)
        {

            int t = checkRedOrBlack(null);
            if (t != 0)
            {
                objs[1] = -t;
                objs[2] = Integer.MAX_VALUE;
            }
            else
            {
                int needRed = 5;
                int red = getRedPoint();
                red += getEatRedPoint(twoFiveAsMammon);
                objs[1] = needRed;
                objs[2] = red;
            }
        }
        else
        {
            int needRed = 14;
            if (room.getBanker().endsWith(getPpk()))
            {
                needRed = 16;
            }
            int red = getRedPoint();
            red += getEatRedPoint(twoFiveAsMammon);
            objs[1] = needRed;
            objs[2] = red;
        }
        tempMap1.clear();
    }

    /** 获取吃牌红点数*/
    private int getEatRedPoint(boolean twoFiveAsMammon)
    {
        int red = 0;
        for (int i = 0; i < eatCards.size(); i++)
        {
            List<Integer> list = eatCards.get(i);
            int size = list.size();
            int sid = list.get(0);
            int type = KKCard.getType(sid);
            boolean flag = true;
            if ((type == KKCard.TYPE_CARD_MAMMON) || (twoFiveAsMammon && KKCard.getKey(sid) == KKCard.CARD_TWOFIVE))
            {
                red += (size * 2);
            }
            else if (type == KKCard.TYPE_CARD_SPADE)
            {
                if (size == 3)
                {
                    red += 4;
                }
                else if (size == 4)
                {
                    red += 6;
                }
                else
                {
                    flag = false;
                }
            }
            else if (type == KKCard.TYPE_CARD_HEART)
            {
                if (size == 3)
                {
                    red += 8;
                }
                else if (size == 4)
                {
                    red += 10;
                }
                else
                {
                    flag = false;
                }
            }
            if (!flag)
            {
                for (int j = 0; j < size; j++)
                {
                    int s = list.get(j);
                    int t = KKCard.getType(s);
                    if (t == KKCard.TYPE_CARD_HEART)
                    {
                        red++;
                    }
                }
            }
        }
        return red;
    }

    /** 获取吃牌数量*/
    int getEatNum(int id)
    {
        int num = 0;
        for (int i = 0; i < eatCards.size(); i++)
        {
            List<Integer> list = eatCards.get(i);
            for (int j = 0; j < list.size(); j++)
            {
                if (list.get(j) == id)
                {
                    num++;
                }
            }
        }
        return num;
    }

    /** 检测手牌(碰、明杠、点杠、暗杠)*/
    void checkHands(KKCard card)
    {
        int id = card.getId();
        removeMayEatCard(KKMayEatCardInfo.EAT_PROMPT_PENG, id);
        removeMayEatCard(KKMayEatCardInfo.EAT_PROMPT_MGANG, id);
        removeMayEatCard(KKMayEatCardInfo.EAT_PROMPT_DGANG, id);
        removeMayEatCard(KKMayEatCardInfo.EAT_PROMPT_AGANG, id);

        int num = getHandNum(id);
        if (num == 1)
        {
            checkMingGangCard(card, true);
        }
        else if (num == 2)
        {
            addHands(KKMayEatCardInfo.EAT_PROMPT_PENG, card);
        }
        else if (num == 3)
        {
            addHands(KKMayEatCardInfo.EAT_PROMPT_DGANG, card);
        }
        else if (num == 4)
        {
            addHands(KKMayEatCardInfo.EAT_PROMPT_AGANG, card);
        }
    }

    /** 检测手牌(碰、明杠、点杠、暗杠)*/
    private void addHands(int type, KKCard card)
    {
        int id = card.getId();
        Set<KKCard> sets = mayEatCards[type];
        Iterator<KKCard> iter = hands.values().iterator();
        while (iter.hasNext())
        {
            KKCard c = iter.next();
            if (c.getId() == id)
            {
                sets.add(c);
            }
        }
        for (int i = 0; i < touchs.size(); i++)
        {
            KKCard c = touchs.get(i);
            if (c.getId() == id)
            {
                sets.add(c);
            }
        }
    }

    /** 获取番数和分数*/
    public int[] getPointAndScore(Map<Integer, Integer> map, KKCard overCard)
    {
        int point = 0;
        int score = 0;
        Map<Integer, Integer> m = new LinkedHashMap<Integer, Integer>();
        boolean twoFiveAsMammon = (room.getRule().getSampleType(KKRule.RULETYPE_TWOFIVEASMAMMON) != null);
        for (int i = 0; i < eatCards.size(); i++)
        {
            List<Integer> list = eatCards.get(i);
            int size = list.size();
            int id = list.get(0);
            if ((KKCard.getType(id) == KKCard.TYPE_CARD_MAMMON) || (KKCard.getKey(id) == KKCard.CARD_TWOFIVE && twoFiveAsMammon))
            {
                score += size;
                room.scoreCase(map, KKRule.SCORECASE_MAMMON, size);
            }
            for (int j = 0; j < size; j++)
            {
                id = list.get(j);
                Object o = m.get(id);
                if (o == null)
                {
                    m.put(id, 1);
                }
                else
                {
                    m.put(id, (Integer) o + 1);
                }
            }
        }
        Iterator<KKCard> iter = hands.values().iterator();
        while (iter.hasNext())
        {
            KKCard card = iter.next();
            int id = card.getId();
            Object o = m.get(id);
            if (o == null)
            {
                m.put(id, 1);
            }
            else
            {
                m.put(id, (Integer) o + 1);
            }
        }
        for (int i = 0; i < touchs.size(); i++)
        {
            KKCard card = touchs.get(i);
            int id = card.getId();
            Object o = m.get(id);
            if (o == null)
            {
                m.put(id, 1);
            }
            else
            {
                m.put(id, (Integer) o + 1);
            }
        }
        if (overCard != null)
        {
            int id = overCard.getId();
            Object o = m.get(id);
            if (o == null)
            {
                m.put(id, 1);
            }
            else
            {
                m.put(id, (Integer) o + 1);
            }
        }
        Iterator<Integer> iter1 = m.keySet().iterator();
        while (iter1.hasNext())
        {
            int id = iter1.next();
            int num = m.get(id);
            if (num >= 3)
            {
                int n = 0;

                boolean flag = false;
                for (int i = 0; i < KKCard.SEVENREED.length; i++)
                {
                    if (id == KKCard.SEVENREED[i])
                    {
                        flag = true;
                        break;
                    }
                }
                if (flag)
                {
                    n = (num == 3 ? 1 : 2) * (smallRole ? 2 : 1);
                }
                else
                {
                    n = (num == 3 ? (smallRole ? 1 : 0) : (smallRole ? 2 : 1));
                }
                if (n > 0)
                {
                    point += n;
                    room.scoreCase(map, (KKCard.getType(id) == KKCard.TYPE_CARD_MAMMON) || (KKCard.getKey(id) == KKCard.CARD_TWOFIVE && twoFiveAsMammon) ? KKRule.SCORECASE_MAMMONPOINT : KKRule.SCORECASE_SEVENREDPOINT, n);
                }

            }
        }
        m.clear();
        m = null;
        return new int[] { point, score };
    }

    /** 重置*/
    public void reset(boolean isInit)
    {
        score = 0;
        touchs.clear();
        hands.clear();
        openCards.clear();
        eatCards.clear();
        overStatus = OVERSTTUS_NONE;
        for (int i = 0; i < KKMayEatCardInfo.EAT_PROMPT_MAX; i++)
        {
            mayEatCards[i].clear();
        }
        redOrBlackOver = false;
        noMayOver = false;
        tempMap.clear();
        tempMap1.clear();
        tempList.clear();
        smallRole = false;
        lastOperateType = 0;
    }
}
