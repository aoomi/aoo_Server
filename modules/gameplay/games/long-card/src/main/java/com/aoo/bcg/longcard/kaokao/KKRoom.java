package com.aoo.bcg.longcard.kaokao;

import java.util.*;

/** XQP ww.chess.kk.KKRoom 规则移植，房间与协议由 AOO 承接。 */
final class KKRoom {
    /** 操作类型(1、出牌   2、翻牌   3、摸牌)*/
    public static final int OPERATETYPE_PLAYCARD = 1, OPERATETYPE_OPENCARD = 2, OPERATETYPE_TOUCHCARD = 3;

    /** 房间状态(2、游戏阶段)*/
    public static final int ROOM_STATUS_GAME = 2;

    /** 能吃牌的玩家*/
    LinkedList<KKMayEatCardInfo> mayEatRoles;

    /** 发牌完毕可偷牌的玩家*/
    LinkedList<KKMayEatCardInfo> dealMayEatRoles;

    /** 定庄牌*/
    private KKCard fixBankerCard;

    /** 发牌偷牌*/
    boolean dealFinesse;

    /** 操作类型(1、出牌   2、翻牌   3、摸牌)*/
    private int operateType;

    /** 操作玩家唯一标识*/
    private String operatePpk;

    /** 操作玩家下标*/
    private int operateIndex;

    /** 操作结束*/
    private boolean operateOver;

    /** 摸牌数量*/
    private int touchNum;

    /** 翻开的牌*/
    private KKCard openCard;

    /** 一副牌*/
    LinkedList<KKCard> cards;

    int playNum;

    /** 牌总数量*/
    int totalCardNum;

    /** 最后操作需要展示的牌*/
    private KKCard lastOperateNeedShowCard;

    /** 最后操作需要展示牌的玩家*/
    private String lastOperateNeedShowPpk;

    Map<Integer, Integer> overScoreMap;

    /** 点击胡牌的玩家*/
    private List<KKMayEatCardInfo> overs;

    LinkedList<KKMayEatCardInfo> tempInfos;

    /** 荒庄*/
    boolean noEveryBobyOverCar;

    /** 巴杠玩家唯一标识*/
    String bgPpk;

    /** 抢杠列表*/
    LinkedList<KKMayEatCardInfo> qgList;

    /** 胡牌者番数*/
    private int overPoint;

    private final KKRule rule;
    private final KKRole[] roles;
    private final String banker;
    private int status;
    KKRule getRule() { return rule; }
    KKRole[] getRoles() { return roles; }
    String getBanker() { return banker; }
    int getStatus() { return status; }
    KKRole getRoleIndex(int i) { return roles[i]; }
    int getRoleIndex(String ppk) { return Integer.parseInt(ppk); }
    KKRole getRolePpk(String ppk) { return roles[getRoleIndex(ppk)]; }

    KKRoom(KKRule rule, List<Integer> deck, int bankerSeat) {
        this.rule = rule;
        this.banker = Integer.toString(bankerSeat);
        roles = new KKRole[rule.players];
        for (int i = 0; i < roles.length; i++) roles[i] = new KKRole(this, Integer.toString(i));
        cards = new LinkedList<KKCard>();
        mayEatRoles = new LinkedList<KKMayEatCardInfo>();
        dealMayEatRoles = new LinkedList<KKMayEatCardInfo>();
        lastOperateNeedShowPpk = "";
        overScoreMap = new LinkedHashMap<Integer, Integer>();
        overs = new ArrayList<KKMayEatCardInfo>();
        tempInfos = new LinkedList<KKMayEatCardInfo>();
        noEveryBobyOverCar = true;
        bgPpk = "";
        qgList = new LinkedList<KKMayEatCardInfo>();

        int uid = 0;
        for (int sid : deck) cards.add(new KKCard(++uid, sid));
        deal();
        if (!dealFinesse) play(banker);
    }
    /** 获取操作类型*/
    int getOperateType()
    {
        return operateType;
    }

    /** 获取操作玩家唯一标识*/
    String getOperatePpk()
    {
        return operatePpk;
    }

    /** 获取操作玩家下标*/
    int getOperateIndex()
    {
        return operateIndex;
    }

    /** 操作是否结束*/
    boolean isOsperateOver()
    {
        return operateOver;
    }

    /** 获取摸牌数量*/
    int getTouchNum()
    {
        return touchNum;
    }

    /** 设置摸牌数量*/
    void setTouchNum(int touchNum)
    {
        this.touchNum = touchNum;
    }

    /** 获取底牌数量*/
    int getCardNum()
    {
        return cards.size();
    }

    /** 获取底牌*/
    LinkedList<Integer> getRemainCards()
    {
        LinkedList<Integer> list = new LinkedList<Integer>();
        for (int i = 0; i < cards.size(); i++)
        {
            list.add(cards.get(i).getId());
        }
        return list;
    }

    /** 获取定庄牌*/
    KKCard getFixBankerCard()
    {
        return fixBankerCard;
    }

    /** 获取翻牌*/
    KKCard getOpenCard()
    {
        return openCard;
    }

    /** 清除最后的玩家操作显示*/
    void clearLastOperateCardShow()
    {
        lastOperateNeedShowPpk = "";
        lastOperateNeedShowCard = null;
    }

    /** 获取最后的玩家操作显示*/
    KKCard getLastOperateCardShow()
    {
        return lastOperateNeedShowCard;
    }

    /** 获取所有点击胡的玩家*/
    List<KKMayEatCardInfo> getOvers()
    {
        return overs;
    }

    /** 清除所有点击胡的玩家*/
    void clearOvers()
    {
        overs.clear();
    }

    /** 发牌*/
    int deal()
    {

        totalCardNum = cards.size();
        KKRole[] rroles = roles;
        int len = roles.length;
        KKCard lastCard = null;
        int max = rule.handSize;

        if (len == 4)
        {
            getRoleIndex((getRoleIndex(getBanker()) + len - 1) % len).setSmallRole(true);
        }
        int bankerIndex = getRoleIndex(getBanker());
        for (int i = 0; i < len; i++)
        {
            int idx = (bankerIndex + i) % len;
            KKRole kkRole = (KKRole) rroles[idx];
            int num = kkRole.getHandNum();

            int n = (kkRole.isSmallRole() ? 5 : max + (idx == bankerIndex ? 1 : 0)) - num;
            if (n <= 0)
            {
                continue;
            }
            for (int j = 0; j < n; j++)
            {

                lastCard = cards.removeFirst();
                kkRole.addHand(lastCard);
            }
            touchOver(kkRole, lastCard);
        }
        dealFinesse = false;
        dealMayEatRoles.clear();
        if (mayEatRoles.size() > 0)
        {
            dealFinesse = true;
            int idx = getRoleIndex(getBanker());
            for (int i = 0; i < len; i++)
            {
                KKRole kkrole = (KKRole) rroles[(idx + i) % len];
                for (int j = 0; j < mayEatRoles.size(); j++)
                {
                    KKMayEatCardInfo info = mayEatRoles.get(j);
                    if (kkrole.getPpk().equals(info.getPpk()))
                    {
                        dealMayEatRoles.add(info);
                        mayEatRoles.remove(j);
                        break;
                    }
                }
            }
            mayEatRoles.clear();
        }
        status = ROOM_STATUS_GAME;

        return 0;
    }

    /** 提示出牌*/
    void play(String ppk)
    {
        openCard = null;
        operateType = OPERATETYPE_PLAYCARD;
        operateOver = false;
        operatePpk = ppk;
        operateIndex = getRoleIndex(operatePpk);
    }

    /** 出牌*/
    Object play(String ppk, int uid, boolean isOutTime)
    {
        if (getStatus() != ROOM_STATUS_GAME)
        {
            throw new IllegalArgumentException("ROOM_STATUS_ERROR");
        }
        KKRole kkrole = getRolePpk(ppk);
        if (kkrole == null)
        {
            throw new IllegalArgumentException("ROOM_NOTINTHEROOM");
        }
        if (operateType != OPERATETYPE_PLAYCARD || operatePpk == null || !ppk.equals(operatePpk) || operateOver)
        {
            throw new IllegalArgumentException("KK_NO_LIMIT_PLAYCARD");
        }
        boolean isHasGuZhui = getRule().isExistType(KKRule.RULETYPE_GUZHUI);
        if (isOutTime)
        {
            if (isHasGuZhui)
            {
                List<List<Integer>> eats = kkrole.getEats();
                int size = eats.size();
                for (int i = 0; i < size; i++)
                {
                    List<Integer> list = eats.get(i);
                    int id = list.get(0);
                    int v1 = KKCard.getVal(id);
                    int val2 = 14 - v1;
                    if ((list.size() > 2) && (KKCard.isTDP(id) && kkrole.getNumByVal(v1) == 0 && kkrole.getNumByVal(val2) == 1))
                    {
                        uid = kkrole.getHandCardByVal(val2).getUid();
                        break;
                    }
                }
            }
        }
        else
        {
            if (isHasGuZhui)
            {
                KKCard card = kkrole.getTouch(uid);
                if (card == null)
                {
                    card = kkrole.getHands().get(uid);
                    if (card == null)
                    {
                        throw new IllegalArgumentException("KK_NOT_THIS_CARD");
                    }
                }
                int val1 = KKCard.getVal(card.getId());
                List<List<Integer>> eats = kkrole.getEats();
                int size = eats.size();
                for (int i = 0; i < size; i++)
                {
                    List<Integer> list = eats.get(i);
                    int id = list.get(0);
                    int v1 = KKCard.getVal(id);
                    int val2 = 14 - v1;
                    if ((list.size() > 2) && (KKCard.isTDP(id) && kkrole.getNumByVal(v1) == 0 && kkrole.getNumByVal(val2) == 1)
                            && (val1 != val2))
                    {
                        throw new IllegalArgumentException("KK_PLAYCARD_ERROR");
                    }
                }
            }
        }
        if (uid < 0)
        {
            LinkedList<KKCard> touchs = kkrole.getTouchs();
            if (touchs.size() > 0)
            {
                uid = touchs.getFirst().getUid();
            }
            else
            {
                Iterator<KKCard> iter = kkrole.getHands().values().iterator();
                while (iter.hasNext())
                {
                    uid = iter.next().getUid();
                    break;
                }
            }
        }
        KKCard card = kkrole.removeHand(uid);
        if (card == null)
        {
            throw new IllegalArgumentException("KK_NOT_THIS_CARD");
        }
        kkrole.addTouchToHand();
        if (!lastOperateNeedShowPpk.equals(""))
        {
            getRolePpk(lastOperateNeedShowPpk).addOpenCard(lastOperateNeedShowCard);
        }
        lastOperateNeedShowPpk = ppk;
        lastOperateNeedShowCard = card;
        kkrole.setLastOperateType(0);
        playNum++;
        operateOver = true;
        playOver(card);
        return card;
    }

    /** 出牌后吃牌检测*/
    boolean playOver(KKCard card)
    {

        if (getRule().getSampleType(KKRule.RULETYPE_HARDPLAY).getArray()[0] == 0)
        {
            return false;
        }
        boolean flag = false;
        int sid = card.getId();
        KKRole[] roles = getRoles();
        int len = roles.length;

        for (int i = 1; i < len; i++)
        {
            KKMayEatCardInfo info = null;
            KKRole kkrole = (KKRole) roles[(operateIndex + i) % len];
            int type = 0;

            if (kkrole.isExistPromptBySid(KKMayEatCardInfo.EAT_PROMPT_DGANG, sid))
            {
                type = KKMayEatCardInfo.EAT_PROMPT_DGANG;
            }
            else if (kkrole.isExistPromptBySid(KKMayEatCardInfo.EAT_PROMPT_PENG, sid))
            {
                type = KKMayEatCardInfo.EAT_PROMPT_PENG;
            }
            if (((type == KKMayEatCardInfo.EAT_PROMPT_PENG) && (cards.size() > 2)) || ((type == KKMayEatCardInfo.EAT_PROMPT_DGANG) && (cards.size() > 2)))
            {
                flag = true;
                info = getEatCardInfo(kkrole.getPpk());
                if (info == null)
                {
                    info = new KKMayEatCardInfo(kkrole.getPpk());
                    mayEatRoles.add(info);
                }
                info.add(KKMayEatCardInfo.EAT_PROMPT_PENG, kkrole.getEatCardBySid(type, card.getId()));
                break;
            }
        }
        return flag;
    }

    /** 提示摸牌*/
    String touch(String ppk, int num)
    {
        bgPpk = "";
        if (cards.size() < num + 2)
        {
            noEveryBobyOverCar = true;
            return null;
        }
        operateType = OPERATETYPE_TOUCHCARD;
        operateOver = false;
        operatePpk = ppk;
        operateIndex = getRoleIndex(operatePpk);
        touchNum = num;
        openCard = null;
        return operatePpk;
    }

    /** 摸牌*/
    int touch(String ppk)
    {
        if (getStatus() != ROOM_STATUS_GAME)
        {
            throw new IllegalArgumentException("ROOM_STATUS_ERROR");
        }
        KKRole kkrole = getRolePpk(ppk);
        if (kkrole == null)
        {
            throw new IllegalArgumentException("ROOM_NOTINTHEROOM");
        }
        if (operateType != OPERATETYPE_TOUCHCARD || operatePpk == null || !ppk.equals(operatePpk) || operateOver)
        {
            throw new IllegalArgumentException("KK_NO_LIMIT_TOUCHCARD");
        }
        kkrole.noMayOver = false;
        kkrole.addTouchToHand();

        operateOver = true;
        KKCard touchCard = null;
        for (int i = 0; i < touchNum; i++)
        {
            KKCard card = null;

            card = cards.removeFirst();

            kkrole.addTouchHand(card);
            touchCard = card;
        }
        int a = touchNum;
        touchNum = 0;
        touchOver(kkrole, touchCard);
        return a;
    }

    /** 摸牌后偷牌检测*/
    void touchOver(KKRole kkrole, KKCard card)
    {

        if (kkrole.isExistPrompt(KKMayEatCardInfo.EAT_PROMPT_MUSTFINESSE) && cards.size() > 2)
        {
            KKMayEatCardInfo info = new KKMayEatCardInfo(kkrole.getPpk());
            info.add(KKMayEatCardInfo.EAT_PROMPT_MUSTFINESSE, kkrole.getMayEatCard(KKMayEatCardInfo.EAT_PROMPT_MUSTFINESSE));
            if (dealFinesse)
            {
                dealMayEatRoles.addFirst(info);
            }
            else
            {
                mayEatRoles.add(info);
            }
            return;
        }

        if (card != null && kkrole.checkOverCard(null, null))
        {
            KKMayEatCardInfo info = new KKMayEatCardInfo(kkrole.getPpk());
            if (dealFinesse)
            {
                dealMayEatRoles.addFirst(info);
            }
            else
            {
                mayEatRoles.add(info);
            }
            info.add(KKMayEatCardInfo.EAT_PROMPT_OVER, card);
            if (playNum == 0)
            {
                return;
            }
        }
        KKMayEatCardInfo info = null;
        kkrole.checkMingGangCardGroup(card);

        if (kkrole.isExistPrompt(KKMayEatCardInfo.EAT_PROMPT_MGANG) && cards.size() > 2)
        {
            info = new KKMayEatCardInfo(kkrole.getPpk());
            info.add(KKMayEatCardInfo.EAT_PROMPT_MGANG, kkrole.getMayEatCard(KKMayEatCardInfo.EAT_PROMPT_MGANG));
            if (dealFinesse)
            {
                dealMayEatRoles.addFirst(info);
            }
            else
            {
                mayEatRoles.add(info);
            }
        }

        if (kkrole.isExistPrompt(KKMayEatCardInfo.EAT_PROMPT_DGANG) && cards.size() > 2)
        {
            if (info == null)
            {
                info = new KKMayEatCardInfo(kkrole.getPpk());
                if (dealFinesse)
                {
                    dealMayEatRoles.addFirst(info);
                }
                else
                {
                    mayEatRoles.add(info);
                }
            }
            info.add(KKMayEatCardInfo.EAT_PROMPT_MAYFINESSE, kkrole.getMayEatCard(KKMayEatCardInfo.EAT_PROMPT_DGANG));
        }

        if (kkrole.isExistPrompt(KKMayEatCardInfo.EAT_PROMPT_AGANG) && cards.size() > 3)
        {
            if (info == null)
            {
                info = new KKMayEatCardInfo(kkrole.getPpk());
                if (dealFinesse)
                {
                    dealMayEatRoles.addFirst(info);
                }
                else
                {
                    mayEatRoles.add(info);
                }
            }
            info.add(KKMayEatCardInfo.EAT_PROMPT_MAYFINESSE, kkrole.getMayEatCard(KKMayEatCardInfo.EAT_PROMPT_AGANG));
        }
    }

    /** 提示翻牌*/
    String open()
    {
        if (cards.size() <= 2)
        {
            noEveryBobyOverCar = true;
            return null;
        }
        operateType = OPERATETYPE_OPENCARD;
        operateOver = false;
        operateIndex = (operateIndex + 1) % getRoles().length;
        operatePpk = getRoleIndex(operateIndex).getPpk();
        openCard = null;
        return operatePpk;
    }

    /** 翻牌*/
    int open(String ppk)
    {
        if (getStatus() != ROOM_STATUS_GAME)
        {
            throw new IllegalArgumentException("ROOM_STATUS_ERROR");
        }
        KKRole kkrole = getRolePpk(ppk);
        if (kkrole == null)
        {
            throw new IllegalArgumentException("ROOM_NOTINTHEROOM");
        }
        if (operateType != OPERATETYPE_OPENCARD || operatePpk == null || !ppk.equals(operatePpk) || operateOver)
        {
            throw new IllegalArgumentException("KK_NO_LIMIT_OPENCARD");
        }
        kkrole.noMayOver = false;
        playNum++;
        operateOver = true;

        openCard = cards.removeFirst();
        if (!lastOperateNeedShowPpk.equals(""))
        {
            getRolePpk(lastOperateNeedShowPpk).addOpenCard(lastOperateNeedShowCard);
        }
        lastOperateNeedShowPpk = ppk;
        lastOperateNeedShowCard = openCard;

        openOver(kkrole);
        return openCard.getId();
    }

    /** 翻牌后吃牌检测*/
    void openOver(KKRole kkrole)
    {
        kkrole.checkMustFinesse(openCard);

        if (kkrole.isExistPrompt(KKMayEatCardInfo.EAT_PROMPT_MUSTFINESSE) && cards.size() > 2)
        {
            KKMayEatCardInfo info = new KKMayEatCardInfo(kkrole.getPpk());
            mayEatRoles.add(info);
            info.add(KKMayEatCardInfo.EAT_PROMPT_MUSTFINESSE, openCard);
            return;
        }
        KKRole[] roles = getRoles();
        int len = roles.length;

        for (int i = 0; i < len && KKCard.getVal(openCard.getId()) != 7; i++)
        {
            KKRole kkrole1 = (KKRole) roles[(operateIndex + i) % len];

            if (!kkrole1.noMayOver && kkrole1.checkOverCard(openCard, null))
            {
                KKMayEatCardInfo info = new KKMayEatCardInfo(kkrole1.getPpk());
                mayEatRoles.add(info);
                info.add(KKMayEatCardInfo.EAT_PROMPT_OVER, openCard);
            }
        }
        int sid = openCard.getId();

        for (int i = 0; i < len; i++)
        {
            KKMayEatCardInfo info = null;
            KKRole kkrole1 = (KKRole) roles[(operateIndex + i) % len];

            if (i == 0)
            {
                if (cards.size() > 2 && kkrole1.checkMingGangCard(openCard, false))
                {
                    info = getEatCardInfo(kkrole1.getPpk());
                    if (info == null)
                    {
                        info = new KKMayEatCardInfo(kkrole1.getPpk());
                        mayEatRoles.add(info);
                    }
                    info.add(KKMayEatCardInfo.EAT_PROMPT_MGANG, openCard);
                    break;
                }
            }

            if (kkrole1.isExistPromptBySid(KKMayEatCardInfo.EAT_PROMPT_DGANG, sid) && cards.size() > 2)
            {
                info = getEatCardInfo(kkrole1.getPpk());
                if (info == null)
                {
                    info = new KKMayEatCardInfo(kkrole1.getPpk());
                    mayEatRoles.add(info);
                }
                Set<KKCard> sets = kkrole1.getEatCardBySid(KKMayEatCardInfo.EAT_PROMPT_DGANG, sid);
                info.add(KKMayEatCardInfo.EAT_PROMPT_PENG, sets);
                break;
            }

            if (kkrole1.isExistPromptBySid(KKMayEatCardInfo.EAT_PROMPT_PENG, sid) && cards.size() > 2)
            {
                info = getEatCardInfo(kkrole1.getPpk());
                if (info == null)
                {
                    info = new KKMayEatCardInfo(kkrole1.getPpk());
                    mayEatRoles.add(info);
                }
                info.add(KKMayEatCardInfo.EAT_PROMPT_PENG, kkrole1.getEatCardBySid(KKMayEatCardInfo.EAT_PROMPT_PENG, sid));
                break;
            }
        }

        for (int i = 0; i < 1; i++)
        {
            KKMayEatCardInfo info = null;
            KKRole kkrole1 = (KKRole) roles[(operateIndex + i) % len];
            if (kkrole1.checkEatCards(openCard))
            {
                info = getEatCardInfo(kkrole1.getPpk());
                if (info == null)
                {
                    info = new KKMayEatCardInfo(kkrole1.getPpk());
                    mayEatRoles.add(info);
                }
                info.add(KKMayEatCardInfo.EAT_PROMPT_EAT, kkrole1.getMayEatCard(KKMayEatCardInfo.EAT_PROMPT_EAT));
            }
        }
    }

    /** 获取吃牌提示信息*/
    KKMayEatCardInfo getEatCardInfo(String ppk)
    {
        if (dealMayEatRoles.size() > 0)
        {
            KKMayEatCardInfo info = dealMayEatRoles.getFirst();
            if (info.getPpk().equals(ppk))
            {
                return info;
            }
            return null;
        }
        for (int i = 0; i < mayEatRoles.size(); i++)
        {
            KKMayEatCardInfo info = mayEatRoles.get(i);
            if (info.getPpk().equals(ppk))
            {
                return info;
            }
        }
        return null;
    }

    /** 可以胡牌*/
    KKMayEatCardInfo mayOverCard(String ppk)
    {
        for (int i = 0; i < dealMayEatRoles.size(); i++)
        {
            KKMayEatCardInfo info = dealMayEatRoles.get(i);
            if (info.getPpk().equals(ppk) && info.isHasType(KKMayEatCardInfo.EAT_PROMPT_OVER))
            {
                return info;
            }
        }
        for (int i = 0; i < mayEatRoles.size(); i++)
        {
            KKMayEatCardInfo info = mayEatRoles.get(i);
            if (info.getPpk().equals(ppk) && info.isHasType(KKMayEatCardInfo.EAT_PROMPT_OVER))
            {
                return info;
            }
        }
        return null;
    }

    /** 移除吃牌提示信息*/
    KKMayEatCardInfo removeEatCardInfo(String ppk)
    {
        KKMayEatCardInfo info = null;
        for (int i = 0; i < dealMayEatRoles.size(); i++)
        {
            KKMayEatCardInfo info1 = dealMayEatRoles.get(i);
            if (info1.getPpk().equals(ppk) && info1.isHasType(KKMayEatCardInfo.EAT_PROMPT_OVER))
            {
                dealMayEatRoles.remove(i);
                info = info1;
                break;
            }
        }
        if (info != null)
        {
            return info;
        }
        if (dealMayEatRoles.size() > 0)
        {
            return dealMayEatRoles.removeFirst();
        }
        for (int i = 0; i < mayEatRoles.size(); i++)
        {
            info = mayEatRoles.get(i);
            if (info.getPpk().equals(ppk))
            {
                return mayEatRoles.remove(i);
            }
        }
        return null;
    }

    /** 获取最终吃牌结果*/
    KKMayEatCardInfo getEatCardInfoResult(KKRoom room, String ppk, int type)
    {

        if (!room.bgPpk.equals(""))
        {
            KKMayEatCardInfo info = room.qgList.getFirst();
            if (info.getOperateType() != 0)
            {
                room.qgList.clear();
                overs.add(info);
                return info;
            }
            return null;
        }
        if (type == KKMayEatCardInfo.EAT_PROMPT_OVER)
        {
            for (int i = 0; i < dealMayEatRoles.size(); i++)
            {
                KKMayEatCardInfo info = dealMayEatRoles.get(i);
                if (info.isHasType(KKMayEatCardInfo.EAT_PROMPT_OVER))
                {
                    if (info.getPpk().equals(ppk))
                    {
                        overs.add(info);
                        return info;
                    }
                    else
                    {
                        return null;
                    }
                }
            }
        }
        else
        {
            if (dealMayEatRoles.size() > 0)
            {
                return dealMayEatRoles.removeFirst();
            }
        }
        KKMayEatCardInfo info = mayEatRoles.getFirst();
        if (info.getOperateType() != 0)
        {
            mayEatRoles.clear();
            if (info.getOperateType() == KKMayEatCardInfo.EAT_PROMPT_OVER)
            {
                overs.add(info);
            }
            return info;
        }
        return null;
    }

    /** 操作后重新排序*/
    boolean mayEatRolesSort(LinkedList<KKMayEatCardInfo> tempInfos, int type)
    {
        KKMayEatCardInfo info = null;
        int size = tempInfos.size();
        if (size <= 0)
        {
            return false;
        }
        KKRole[] roles = getRoles();
        int len = roles.length;
        for (int i = len - 1; i >= 0; i--)
        {
            KKRole kkrole = (KKRole) roles[(operateIndex + i) % len];
            if (kkrole == null)
            {
                continue;
            }
            for (int j = size - 1; j >= 0; j--)
            {
                info = tempInfos.get(j);
                if ((kkrole.getPpk().equals(info.getPpk())) && ((info.getOperateType() == type) || (info.getOperateType() == 0 && info.isHasType(type))))
                {
                    tempInfos.remove(j);
                    mayEatRoles.addFirst(info);
                    break;
                }
            }
            size = tempInfos.size();
            if (size <= 0)
            {
                return false;
            }
        }
        return tempInfos.size() > 0;
    }

    /** 操作后重新排序*/
    void mayEatRolesSort()
    {
        tempInfos.clear();
        tempInfos.addAll(mayEatRoles);
        mayEatRoles.clear();

        if (!mayEatRolesSort(tempInfos, KKMayEatCardInfo.EAT_PROMPT_EAT))
            return;

        if (!mayEatRolesSort(tempInfos, KKMayEatCardInfo.EAT_PROMPT_PENG))
            return;

        if (!mayEatRolesSort(tempInfos, KKMayEatCardInfo.EAT_PROMPT_MGANG))
            return;

        if (!mayEatRolesSort(tempInfos, KKMayEatCardInfo.EAT_PROMPT_MAYFINESSE))
            return;

        if (!mayEatRolesSort(tempInfos, KKMayEatCardInfo.EAT_PROMPT_MUSTFINESSE))
            return;

        if (!mayEatRolesSort(tempInfos, KKMayEatCardInfo.EAT_PROMPT_OVER))
            return;
        int size = tempInfos.size();
        if (size <= 0)
        {
            return;
        }
        for (int i = 0; i < size; i++)
        {
            KKMayEatCardInfo info = tempInfos.get(i);
            mayEatRoles.addLast(info);
        }
    }

    /** 吃牌*/
    int eat(String ppk, int uid)
    {
        if (getStatus() != ROOM_STATUS_GAME)
        {
            throw new IllegalArgumentException("ROOM_STATUS_ERROR");
        }
        KKMayEatCardInfo info = getEatCardInfo(ppk);
        if (info == null)
        {
            throw new IllegalArgumentException("KK_NO_LIMIT_EATCARD");
        }
        if (!info.isHasType(KKMayEatCardInfo.EAT_PROMPT_EAT))
        {
            throw new IllegalArgumentException("KK_NO_LIMIT_EATCARD");
        }
        if (info.getOperateType() != 0)
        {
            throw new IllegalArgumentException("KK_NO_LIMIT_EATCARD");
        }
        KKCard card = info.getCard(KKMayEatCardInfo.EAT_PROMPT_EAT, uid);
        if (card == null)
        {
            throw new IllegalArgumentException("KK_NOT_THIS_CARD");
        }
        Set<KKCard> sets = new LinkedHashSet<KKCard>();
        sets.add(card);
        info.setOperate(KKMayEatCardInfo.EAT_PROMPT_EAT, sets);
        int size = mayEatRoles.size();
        if (size > 1 && info.getTypeNum() > 1)
        {
            mayEatRolesSort();
        }
        return 0;
    }

    /** 扯牌*/
    int che(String ppk, int uid1, int uid2)
    {
        if (getStatus() != ROOM_STATUS_GAME)
        {
            throw new IllegalArgumentException("ROOM_STATUS_ERROR");
        }
        KKMayEatCardInfo info = getEatCardInfo(ppk);
        if (info == null)
        {
            throw new IllegalArgumentException("KK_NO_LIMIT_CHECARD");
        }
        if (!info.isHasType(KKMayEatCardInfo.EAT_PROMPT_PENG))
        {
            throw new IllegalArgumentException("KK_NO_LIMIT_CHECARD");
        }
        if (info.getOperateType() != 0)
        {
            throw new IllegalArgumentException("KK_NO_LIMIT_CHECARD");
        }
        KKCard card1 = info.getCard(KKMayEatCardInfo.EAT_PROMPT_PENG, uid1);
        if (card1 == null)
        {
            throw new IllegalArgumentException("KK_NOT_THIS_CARD");
        }
        KKCard card2 = info.getCard(KKMayEatCardInfo.EAT_PROMPT_PENG, uid2);
        if (card2 == null)
        {
            throw new IllegalArgumentException("KK_NOT_THIS_CARD");
        }
        if (card1.getId() != card2.getId())
        {
            throw new IllegalArgumentException("KK_CHECARD_ERROR");
        }
        Set<KKCard> sets = new LinkedHashSet<KKCard>();
        sets.add(card1);
        sets.add(card2);
        info.setOperate(KKMayEatCardInfo.EAT_PROMPT_PENG, sets);
        if (mayEatRoles.size() > 1 && info.isHasType(KKMayEatCardInfo.EAT_PROMPT_OVER))
        {
            mayEatRolesSort();
        }
        return 0;
    }

    /** 偷牌*/
    int finesse(String ppk, int uid, Set<Integer> uids, int type, boolean isOutTime)
    {
        if (getStatus() != ROOM_STATUS_GAME)
        {
            throw new IllegalArgumentException("ROOM_STATUS_ERROR");
        }
        KKMayEatCardInfo info = getEatCardInfo(ppk);
        if (info == null)
        {
            throw new IllegalArgumentException("KK_NO_LIMIT_FINESSECARD");
        }
        if (info.getOperateType() != 0)
        {
            throw new IllegalArgumentException("KK_NO_LIMIT_FINESSECARD");
        }
        Set<KKCard> sets = null;
        if (uid > 0)
        {
            int promptType = 0;
            if (type == 1)
            {
                promptType = KKMayEatCardInfo.EAT_PROMPT_MUSTFINESSE;
            }
            else if (type == 3)
            {
                promptType = KKMayEatCardInfo.EAT_PROMPT_MGANG;
            }
            else
            {
                throw new IllegalArgumentException("KK_NO_LIMIT_FINESSECARD");
            }
            if (!info.isHasType(promptType))
            {
                throw new IllegalArgumentException("KK_NO_LIMIT_FINESSECARD");
            }
            KKCard card = info.getCard(promptType, uid);
            if (card == null)
            {
                throw new IllegalArgumentException("KK_NO_LIMIT_FINESSECARD");
            }
            sets = new LinkedHashSet<KKCard>();
            sets.add(card);
            info.setOperate(promptType, sets);
        }
        else
        {
            if (!info.isHasType(KKMayEatCardInfo.EAT_PROMPT_MAYFINESSE))
            {
                throw new IllegalArgumentException("KK_NO_LIMIT_FINESSECARD");
            }
            int sid = 0;
            for (Integer uid1 : uids)
            {
                KKCard card1 = info.getCard(KKMayEatCardInfo.EAT_PROMPT_MAYFINESSE, uid1);
                if (card1 == null)
                {
                    throw new IllegalArgumentException("KK_NOT_THIS_CARD");
                }
                int s = card1.getId();
                if (sid == 0)
                {
                    sid = s;
                }
                else
                {
                    if (sid != s)
                    {
                        throw new IllegalArgumentException("KK_FINESSECARD_ERROR");
                    }
                }
            }
            sets = new LinkedHashSet<KKCard>();
            for (Integer uid1 : uids)
            {
                KKCard card1 = info.getCard(KKMayEatCardInfo.EAT_PROMPT_MAYFINESSE, uid1);
                sets.add(card1);
            }
            info.setOperate(KKMayEatCardInfo.EAT_PROMPT_MAYFINESSE, sets);
        }
        return 0;
    }

    /** 过*/
    int pass(String ppk, boolean isOutTime)
    {
        if (getStatus() != ROOM_STATUS_GAME)
        {
            throw new IllegalArgumentException("ROOM_STATUS_ERROR");
        }

        if (!bgPpk.equals(""))
        {
            int index = -1;
            KKMayEatCardInfo info = null;
            for (int i = 0; i < qgList.size(); i++)
            {
                KKMayEatCardInfo info1 = qgList.get(i);
                if (info1.getPpk().equals(ppk))
                {
                    info = info1;
                    index = i;
                    break;
                }
            }
            if (info == null)
            {
                throw new IllegalArgumentException("KK_NO_LIMIT_PASS");
            }
            if (info.isHasType(KKMayEatCardInfo.EAT_PROMPT_OVER))
            {
                throw new IllegalArgumentException("KK_NO_LIMIT_PASS");
            }
            qgList.remove(index);

            return 0;
        }
        KKMayEatCardInfo info = getEatCardInfo(ppk);
        if (info == null)
        {
            throw new IllegalArgumentException("KK_NO_LIMIT_PASS");
        }
        if (info.isHasType(KKMayEatCardInfo.EAT_PROMPT_MUSTFINESSE))
        {
            throw new IllegalArgumentException("KK_NO_LIMIT_PASS");
        }
        removeEatCardInfo(ppk);
        return 0;
    }

    /** 胡牌*/
    int over(String ppk, int uid)
    {
        if (getStatus() != ROOM_STATUS_GAME)
        {
            throw new IllegalArgumentException("ROOM_STATUS_ERROR");
        }
        KKMayEatCardInfo info = null;
        if (bgPpk.equals(""))
        {
            info = mayOverCard(ppk);
        }
        else
        {
            for (int i = 0; i < qgList.size(); i++)
            {
                KKMayEatCardInfo info1 = qgList.get(i);
                if (info1.getPpk().equals(ppk))
                {
                    info = info1;
                    break;
                }
            }
        }
        if (info == null)
        {
            throw new IllegalArgumentException("KK_NO_LIMIT_OVERCARD");
        }
        if (info.getOperateType() != 0)
        {
            throw new IllegalArgumentException("KK_NO_LIMIT_OVERCARD");
        }
        KKCard card = info.getCard(KKMayEatCardInfo.EAT_PROMPT_OVER, uid);
        if (card == null)
        {
            throw new IllegalArgumentException("KK_NOT_THIS_CARD");
        }
        Set<KKCard> sets = new LinkedHashSet<KKCard>();
        sets.add(card);
        info.setOperate(KKMayEatCardInfo.EAT_PROMPT_OVER, sets);
        noEveryBobyOverCar = false;
        return 0;
    }

    /** 抢杠检测*/
    boolean checkQiangGang(String ppk, KKCard card)
    {
        boolean flag = false;
        qgList.clear();
        int index = getRoleIndex(ppk);
        KKRole[] roles = getRoles();
        int len = roles.length;

        for (int i = 1; i < len && KKCard.getVal(card.getId()) != 7; i++)
        {
            KKRole kkrole = (KKRole) roles[(index + i) % len];

            if (!kkrole.noMayOver && kkrole.checkOverCard(card, null))
            {
                KKMayEatCardInfo info = getEatCardInfo(kkrole.getPpk());
                if (info == null)
                {
                    info = new KKMayEatCardInfo(kkrole.getPpk());
                }
                info.add(KKMayEatCardInfo.EAT_PROMPT_OVER, card);
                qgList.add(info);
                flag = true;
            }
        }
        if (flag)
        {
            bgPpk = ppk;
        }
        return flag;
    }

    /** 胡牌*/
    void overCard(String ppk, KKCard card)
    {
        double num = 0;
        KKRule rule = getRule();
        double baseNum = rule.getBaseNum();
        KKRule.Sample extraCentSample = rule.getSampleType(KKRule.RULETYPE_EXTRACENT);
        double extraCent = baseNum;
        if (extraCentSample != null)
        {
            extraCent = extraCentSample.getArray()[0];
        }
        KKRole kkrole = getRolePpk(ppk);

        int[] pointAndScore = kkrole.getPointAndScore(overScoreMap, card);

        if (kkrole.redOrBlackOver)
        {
            pointAndScore[0]++;
            scoreCase(overScoreMap, KKRule.SCORECASE_HONGHEIHU, 1);
        }

        if (playNum == 0)
        {
            pointAndScore[0]++;
            scoreCase(overScoreMap, KKRule.SCORECASE_TIANHU, 1);
        }

        if (ppk.equals(getBanker()))
        {
            pointAndScore[1]++;
            scoreCase(overScoreMap, KKRule.SCORECASE_ZHUANGJIAJIADI, 1);
        }

        int[] maxPoint = getRule().getSampleType(KKRule.RULETYPE_MAXPOINT).getArray();
        if (pointAndScore[0] > maxPoint[0])
        {
            pointAndScore[0] = maxPoint[0];
        }
        KKRole[] roles = getRoles();
        for (int i = 0; i < roles.length; i++)
        {
            KKRole kkrole1 = (KKRole) roles[i];
            if (kkrole1 == null)
            {
                continue;
            }
            if (kkrole1.getPpk().equals(ppk))
            {
                continue;
            }

            int addNum = 0;
            if (kkrole1.getPpk().equals(getBanker()))
            {
                addNum++;
            }
            double n = (extraCent + pointAndScore[1] + addNum) * (int) Math.pow(2, pointAndScore[0]);
            if (extraCentSample != null)
            {
                n *= baseNum;
            }
            if (maxPoint[1] > 0 && n > maxPoint[1])
            {
                n = maxPoint[1];
            }
            num += n;
            kkrole1.modifyCurNum(-1, -n);
        }
        kkrole.modifyCurNum(-1, num);
        kkrole.setOverStatus(KKRole.OVERSTTUS_OVER);
        overPoint = pointAndScore[0];
    }

    /** 分数来源*/
    void scoreCase(Map<Integer, Integer> map, int type, int num)
    {
        if (map == null)
        {
            return;
        }
        Object o = map.get(type);
        if (o == null)
        {
            map.put(type, num);
        }
        else
        {
            map.put(type, (Integer) o + num);
        }
    }
}
