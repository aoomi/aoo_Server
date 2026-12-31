package com.aoo.bcg.poker.cx;

import java.util.*;
import java.util.Map.Entry;

/** Frozen reference settlement, extracted without control-flow edits from NewServer CXRoom.
 * Source SHA-256: 41b1dd68187bdf18977336f2f40b1f6fe49827e2ded4e16a3a7aa8894c537d17
 * Only surrounding room/player APIs are stubbed; production never depends on this fixture.
 * One current integer unit is one reference cent.
 */
final class NewServerSettlementOracle {
    private final CXRole[] roles=new CXRole[8];
    private final RoomRule rule;
    private double poolMangoNum,settlementPoolMangoNum;
    private int winnerIndex,upMangNum;
    record Outcome(Map<Long,Long> delta,long pool){}
    static Outcome settle(List<CxSettlementEngine.Player> players,boolean headBig,long pool){
        var oracle=new NewServerSettlementOracle(players,headBig,pool);
        long active=players.stream().filter(p->!p.dropped()).count();
        oracle.settelment(active==1?1:4);
        Map<Long,Long> delta=new LinkedHashMap<>();
        for(CXRole role:oracle.roles)if(role!=null)delta.put(role.p.playerId(),Math.round(role.delta*100));
        return new Outcome(delta,Math.round(oracle.poolMangoNum*100));
    }
    private NewServerSettlementOracle(List<CxSettlementEngine.Player> players,boolean headBig,long pool){
        rule=new RoomRule(headBig,players.getFirst().base()/100.0);poolMangoNum=pool/100.0;
        for(var p:players){roles[p.seat()]=new CXRole(p);if(!p.dropped()&&!p.threeFlower())winnerIndex=p.seat();}
    }
    private RoomRule getRule(){return rule;}
    private RoomRole[] getRoles(){return roles;}
    private CXRole getRoleIndex(int seat){return roles[seat];}
    private int getRoleTotalBetNum(int seat){return (int)(getRoleIndex(seat).getBetNum()*100);}
    private CXSplitPokerType getSplitPokerType(List<CXSplitPokerType> list,int seat){return list.stream().filter(p->p.getIndex()==seat).findFirst().orElseThrow();}
    private void balance(boolean ignored){}
    private void addAutoOperate(CXAuto ignored){}
    private static class RoomRole {}
    private static final class CXRole extends RoomRole {
        final CxSettlementEngine.Player p;double delta;
        private final List<CXSplitPokerType> splits=new ArrayList<>();
        CXRole(CxSettlementEngine.Player p){
            this.p=p;
            delta=-(p.exposure()+p.mango())/100.0;
            if(p.rank()!=null){
                // Independently reproduce CXRoom:945. Never trust the engine's head/tail assignment.
                splits.add(new CXSplitPokerType(p.seat(),p.rank().head()));
                splits.add(new CXSplitPokerType(p.seat(),p.rank().tail()));
                CXSplitPokerType.splitPokerTypeSort(splits);
            }
        }
        boolean isValid(){return true;}
        double getMangoNum(){return p.mango()/100.0;}
        double getBetNum(){return p.exposure()/100.0;}
        boolean isSanHua(){return p.threeFlower();}
        int getBetType(){return p.dropped()?CXRule.BETTYPE_DROP:2;}
        int getIndex(){return p.seat();}
        void modifyCurNum(int ignored,double value){delta+=value;}
        void setUpMangNum(int ignored){}
        CXSplitPokerType getSplitPoker(int pair){return splits.get(pair);}
    }
    private record RoomRule(boolean headBig,double base){double getBaseNum(){return base;}boolean isExistType(int ignored){return headBig;}}
    private record CXSplitPokerType(int index,CxHandEvaluator.PairRank rank){
        int getIndex(){return index;}
        static int compare(CXSplitPokerType a,CXSplitPokerType b){
            if(a.rank.type()!=b.rank.type())return Integer.compare(a.rank.type(),b.rank.type());
            if(a.rank.point()!=b.rank.point())return Integer.compare(b.rank.point(),a.rank.point());
            if(a.rank.point()==0)return 0;
            return Integer.compare(a.rank.singleOrder(),b.rank.singleOrder());
        }
        static void splitPokerTypeSort(List<CXSplitPokerType> list){list.sort(CXSplitPokerType::compare);}
    }
    private record CXTailPokerSort(CXSplitPokerType head,CXSplitPokerType tail){
        CXSplitPokerType getTail(){return tail;}
        static void sort(List<CXTailPokerSort> list){list.sort((a,b)->{int c=CXSplitPokerType.compare(a.tail,b.tail);return c!=0?c:CXSplitPokerType.compare(a.head,b.head);});}
    }
    private static final class CXRule {static final int SCORECASE_BACK=1,BETTYPE_NONE=0,BETTYPE_DROP=1,RULETYPE_TOUDABUSHUDI=110;}
    private static final class CXAuto {static final int TYPE_NEXTGAME=1;CXAuto(int t,String p,int delay,Object x){}}
    private static final class Util {static final int HUNDRED=100;static int getMapNum(Map<Integer,Integer> m,int key){return m.getOrDefault(key,0);}}
    void settelment(int overType)
    {
        RoomRule rule = getRule();
        double baseNum = rule.getBaseNum();
        RoomRole[] rroles = getRoles();
        int len = rroles.length;
        if (overType == 1 || overType == 2)
        {
            double totalBetNum = 0;
            double totalMangoNum = 0;
            for (int i = 0; i < len; i++)
            {
                CXRole cxRole = (CXRole)rroles[i];
                if (cxRole == null || !cxRole.isValid())
                {
                    continue;
                }
                totalMangoNum += cxRole.getMangoNum();
                double num = cxRole.getBetNum();
                if (cxRole.isSanHua())
                {
                    cxRole.modifyCurNum(CXRule.SCORECASE_BACK, num);
                }
                else
                {
                    totalBetNum += num;
                }
            }
            poolMangoNum += totalMangoNum;
            settlementPoolMangoNum = poolMangoNum;
            CXRole cxRole = getRoleIndex(winnerIndex);
            double mangoNum = 0;
            if (overType == 1 || cxRole.getBetType() != CXRule.BETTYPE_NONE)
            {
                mangoNum = cxRole.getBetNum();
                if (mangoNum > poolMangoNum)
                {
                    mangoNum = poolMangoNum;
                }
                poolMangoNum -= mangoNum;
            }
            cxRole.modifyCurNum(-1, totalBetNum + mangoNum);
        }
        else if (overType == 3 || overType == 5)
        {
            for (int i = 0; i < len; i++)
            {
                CXRole cxRole = (CXRole)rroles[i];
                if (cxRole == null || !cxRole.isValid())
                {
                    continue;
                }
                poolMangoNum += cxRole.getMangoNum();
                cxRole.modifyCurNum(CXRule.SCORECASE_BACK, cxRole.getBetNum());
            }
            settlementPoolMangoNum = poolMangoNum;
        }
        else
        {
            double maxBet = 0;
            List<Integer> dropIndexs = new ArrayList<Integer>();
            List<CXSplitPokerType> headList = new ArrayList<CXSplitPokerType>();
            List<CXSplitPokerType> tailList = new ArrayList<CXSplitPokerType>();
            List<CXTailPokerSort> tailPokerSortList = new ArrayList<CXTailPokerSort>();
            for (int i = 0; i < len; i++)
            {
                CXRole cxRole = (CXRole)rroles[i];
                if (cxRole == null || !cxRole.isValid())
                {
                    continue;
                }
                poolMangoNum += cxRole.getMangoNum();
                maxBet = Math.max(maxBet, cxRole.getBetNum());
                if (cxRole.isSanHua())
                {
                    continue;
                }
                if (cxRole.getBetType() == CXRule.BETTYPE_DROP)
                {
                    dropIndexs.add(cxRole.getIndex());
                    continue;
                }
                CXSplitPokerType head = cxRole.getSplitPoker(0);
                CXSplitPokerType tail = cxRole.getSplitPoker(1);
                headList.add(head);
                tailList.add(tail);
                tailPokerSortList.add(new CXTailPokerSort(head, tail));
            }
            settlementPoolMangoNum = poolMangoNum;
            if (headList.size() < 1)
            {
                for (int i = 0; i < len; i++)
                {
                    CXRole cxRole = (CXRole)rroles[i];
                    if (cxRole == null || !cxRole.isValid() || !cxRole.isSanHua())
                    {
                        continue;
                    }
                    cxRole.modifyCurNum(CXRule.SCORECASE_BACK, cxRole.getBetNum());
                }
            }
            else
            {
                CXSplitPokerType.splitPokerTypeSort(headList);
                CXTailPokerSort.sort(tailPokerSortList);
                tailList.clear();
                for (int i = 0; i < tailPokerSortList.size(); i++)
                {
                    tailList.add(tailPokerSortList.get(i).getTail());
                }
                LinkedList<Integer> maxheadIndexs = new LinkedList<Integer>();
                CXSplitPokerType maxHead = headList.get(0);
                maxheadIndexs.add(maxHead.getIndex());
                for (int i = 1; i < headList.size(); i++)
                {
                    CXSplitPokerType head = headList.get(i);
                    if (CXSplitPokerType.compare(maxHead, head) == 0)
                    {
                        maxheadIndexs.add(head.getIndex());
                        continue;
                    }
                    break;
                }
                LinkedList<Integer> maxTailIndexs = new LinkedList<Integer>();
                CXSplitPokerType maxTail = tailList.get(0);
                maxTailIndexs.add(maxTail.getIndex());
                maxHead = getSplitPokerType(headList, maxTail.getIndex());
                for (int i = 1; i < tailList.size(); i++)
                {
                    CXSplitPokerType tail = tailList.get(i);
                    if (CXSplitPokerType.compare(maxTail, tail) == 0)
                    {
                        CXSplitPokerType head = getSplitPokerType(headList, tail.getIndex());
                        int headType = CXSplitPokerType.compare(head, maxHead);
                        if (headType <= 0)
                        {
                            if (headType < 0)
                            {
                                maxTailIndexs.clear();
                                maxTail = tail;
                                maxHead = head;
                            }
                            maxTailIndexs.add(tail.getIndex());
                        }
                        continue;
                    }
                    break;
                }
                if (maxBet > poolMangoNum)
                {
                    maxBet = poolMangoNum;
                }
                int maxTailWinTotalMangoNum = (int)(maxBet * Util.HUNDRED);
                int remainMangoNum = 0;
                List<Integer> indexs = new ArrayList<Integer>();
                int size = maxTailIndexs.size();
                int averageTailNum = maxTailWinTotalMangoNum / size;
                for (int i = 0; i < size; i++)
                {
                    int mangoNum = (i == 0 ? maxTailWinTotalMangoNum - averageTailNum * (size - 1) : averageTailNum);
                    int index = maxTailIndexs.get(i);
                    CXRole cxRole = getRoleIndex(index);
                    int betNum = (int)(cxRole.getBetNum() * Util.HUNDRED);
                    if (betNum < mangoNum)
                    {
                        indexs.add(index);
                        remainMangoNum += (mangoNum - betNum);
                        double n = betNum * 1.0d / Util.HUNDRED;
                        poolMangoNum -= n;
                        maxBet -= n;
                        cxRole.modifyCurNum(-1, n);
                    }
                }
                int remainAverageTailNum = (size > indexs.size() ? remainMangoNum / (size - indexs.size()) : 0);
                for (int i = 0; i < size; i++)
                {
                    int index = maxTailIndexs.get(i);
                    if (indexs.contains(index))
                    {
                        continue;
                    }
                    int num1 = (i == 0 ? maxTailWinTotalMangoNum - averageTailNum * (size - 1) : averageTailNum);
                    int num2 = (i == 0 ? remainMangoNum - remainAverageTailNum * (size - indexs.size() - 1) : remainAverageTailNum);
                    int mangoNum = num1 + num2;
                    CXRole cxRole = getRoleIndex(index);
                    int betNum = (int)(cxRole.getBetNum() * Util.HUNDRED);
                    if (mangoNum > betNum)
                    {
                        mangoNum = betNum;
                    }
                    double n = mangoNum * 1.0d / Util.HUNDRED;
                    poolMangoNum -= n;
                    maxBet -= n;
                    cxRole.modifyCurNum(-1, n);
                }
                for (int i = 0; i < tailList.size(); i++)
                {
                    CXSplitPokerType tail = tailList.get(i);
                    if (maxTailIndexs.contains(tail.getIndex()))
                    {
                        continue;
                    }
                    CXRole cxRole = getRoleIndex(tail.getIndex());
                    double n = cxRole.getBetNum();
                    if (n > maxBet)
                    {
                        n = maxBet;
                    }
                    poolMangoNum -= n;
                    maxBet -= n;
                    cxRole.modifyCurNum(-1, n);
                    if (maxBet <= 0)
                    {
                        break;
                    }
                }
                if (rule.isExistType(CXRule.RULETYPE_TOUDABUSHUDI))
                {
                    for (int i = 0; i < maxheadIndexs.size(); i++)
                    {
                        int index = maxheadIndexs.get(i);
                        if (!maxTailIndexs.contains(index))
                        {
                            getRoleIndex(index).modifyCurNum(CXRule.SCORECASE_BACK, baseNum);
                        }
                    }
                }
                for (int i = 0; i < len; i++)
                {
                    CXRole cxRole = (CXRole)rroles[i];
                    if (cxRole == null || !cxRole.isValid() || !cxRole.isSanHua())
                    {
                        continue;
                    }
                    cxRole.modifyCurNum(CXRule.SCORECASE_BACK, cxRole.getBetNum());
                }
                int n = (dropIndexs.size() > 0 ? 2 : 1);
                Map<Integer, List<Integer>>[] sameHeadTailMap = new HashMap[n];
                for (int i = 0; i < n; i++)
                {
                    sameHeadTailMap[i] = new HashMap<Integer, List<Integer>>();
                }
                size = tailList.size();
                for (int i = 0; i < size; i++)
                {
                    CXSplitPokerType tail1 = tailList.get(i);
                    if (sameHeadTailMap[0].containsKey(tail1.getIndex()))
                    {
                        continue;
                    }
                    CXSplitPokerType head1 = getSplitPokerType(headList, tail1.getIndex());
                    for (int j = i + 1; j < size; j++)
                    {
                        CXSplitPokerType tail2 = tailList.get(j);
                        CXSplitPokerType head2 = getSplitPokerType(headList, tail2.getIndex());
                        int headType = CXSplitPokerType.compare(head1, head2);
                        int tailType = CXSplitPokerType.compare(tail1, tail2);
                        if (headType == 0 && tailType == 0)
                        {
                            for (int z = 0; z < n; z++)
                            {
                                Map<Integer, List<Integer>> map = sameHeadTailMap[z];
                                List<Integer> list = map.get(tail1.getIndex());
                                if (list == null)
                                {
                                    list = new ArrayList<Integer>();
                                    list.add(tail1.getIndex());
                                    map.put(tail1.getIndex(), list);
                                }
                                list.add(tail2.getIndex());
                                map.put(tail2.getIndex(), list);
                            }
                        }
                    }
                }
                Map<Integer, Integer> remainBetNumMap = new HashMap<Integer, Integer>();
                for (int i = 0; i < size; i++)
                {
                    CXSplitPokerType tail1 = tailList.get(i);
                    CXSplitPokerType head1 = getSplitPokerType(headList, tail1.getIndex());
                    for (int j = i + 1; j < size; j++)
                    {
                        CXSplitPokerType tail2 = tailList.get(j);
                        CXSplitPokerType head2 = getSplitPokerType(headList, tail2.getIndex());
                        int tailType = CXSplitPokerType.compare(tail1, tail2);
                        int headType = CXSplitPokerType.compare(head1, head2);
                        int winerIndex = -1;
                        int failIndex = -1;
                        if (tailType < 0 && headType <= 0)
                        {
                            winerIndex = tail1.getIndex();
                            failIndex = tail2.getIndex();
                        }
                        else if (tailType == 0 && headType != 0)
                        {
                            winerIndex = (headType < 0 ? tail1.getIndex() : tail2.getIndex());
                            failIndex = (headType < 0 ? tail2.getIndex() : tail1.getIndex());
                        }
                        if (winerIndex >= 0)
                        {
                            int maxWinNum = getRoleTotalBetNum(winerIndex);
                            int maxFailNum = getRoleTotalBetNum(failIndex);
                            maxFailNum = (maxWinNum > maxFailNum ? maxFailNum : maxWinNum);
                            Integer num = remainBetNumMap.get(failIndex);
                            if (num == null || maxFailNum > num)
                            {
                                remainBetNumMap.put(failIndex, maxFailNum);
                            }
                        }
                    }
                }
                Map<Integer, Integer> remainMaxBetNumMap = new HashMap<Integer, Integer>();
                remainMaxBetNumMap.putAll(remainBetNumMap);
                Iterator<Entry<Integer, Integer>> iter = remainBetNumMap.entrySet().iterator();
                while (iter.hasNext())
                {
                    Entry<Integer, Integer> en = iter.next();
                    int index = en.getKey();
                    int num = en.getValue();
                    int totalBetNum = getRoleTotalBetNum(index);
                    int n1 = totalBetNum - num;
                    if (n1 > 0)
                    {
                        getRoleIndex(index).modifyCurNum(-1, n1 * 1.0d / Util.HUNDRED);
                    }
                }
                Map<Integer, Integer> failMaxNumMap = new HashMap<Integer, Integer>();
                List<Integer> winerSortIndexs = new ArrayList<Integer>();
                size = tailList.size();
                for (int i = 0; i < size; i++)
                {
                    CXSplitPokerType tail1 = tailList.get(i);
                    CXSplitPokerType head1 = getSplitPokerType(headList, tail1.getIndex());
                    int windex = tail1.getIndex();
                    List<Integer> sameHeadTailList = sameHeadTailMap[0].get(tail1.getIndex());
                    for (int j = i + 1; j < size; j++)
                    {
                        CXSplitPokerType tail2 = tailList.get(j);
                        CXSplitPokerType head2 = getSplitPokerType(headList, tail2.getIndex());
                        int tailType = CXSplitPokerType.compare(tail1, tail2);
                        int headType = CXSplitPokerType.compare(head1, head2);
                        int winerIndex = -1;
                        int failIndex = -1;
                        if (tailType < 0 && headType <= 0)
                        {
                            winerIndex = tail1.getIndex();
                            failIndex = tail2.getIndex();
                        }
                        else if (tailType == 0 && headType != 0)
                        {
                            winerIndex = (headType < 0 ? tail1.getIndex() : tail2.getIndex());
                            failIndex = (headType < 0 ? tail2.getIndex() : tail1.getIndex());
                        }
                        if (winerIndex >= 0)
                        {
                            windex = winerIndex;
                            settelment(winerIndex, failIndex, sameHeadTailList, remainBetNumMap, remainMaxBetNumMap, failMaxNumMap);
                        }
                    }
                    if (!winerSortIndexs.contains(windex))
                    {
                        winerSortIndexs.add(windex);
                    }
                    if (sameHeadTailList != null)
                    {
                        sameHeadTailList.remove((Integer)tail1.getIndex());
                    }
                    Integer num = remainBetNumMap.get(tail1.getIndex());
                    if (num == null || num > 0)
                    {
                        if (num == null)
                        {
                            num = getRoleTotalBetNum(tail1.getIndex());
                        }
                        getRoleIndex(tail1.getIndex()).modifyCurNum(-1, num * 1.0d / Util.HUNDRED);
                    }
                }
                failMaxNumMap.clear();
                int droperSize = dropIndexs.size();
                if (droperSize > 0)
                {
                    remainBetNumMap.clear();
                    for (int i = 0; i < winerSortIndexs.size(); i++)
                    {
                        int winerIndex = winerSortIndexs.get(i);
                        List<Integer> sameHeadTailList = sameHeadTailMap[1].get(winerIndex);
                        for (int j = 0; j < dropIndexs.size(); j++)
                        {
                            settelment(winerIndex, dropIndexs.get(j), sameHeadTailList, remainBetNumMap, remainMaxBetNumMap, failMaxNumMap);
                        }
                        if (sameHeadTailList != null)
                        {
                            sameHeadTailList.remove((Integer)winerIndex);
                        }
                    }
                }
            }
        }
        if (!(overType == 2 || overType == 3))
        {
            upMangNum = 0;
        }
        for (int i = 0; i < len; i++)
        {
            CXRole cxRole = (CXRole)rroles[i];
            if (cxRole == null)
            {
                continue;
            }
            if (upMangNum == 0)
            {
                cxRole.setUpMangNum(0);
                continue;
            }
            if (cxRole.isValid())
            {
                cxRole.setUpMangNum(upMangNum - 1);
            }
        }
        balance(false);
        addAutoOperate(new CXAuto(CXAuto.TYPE_NEXTGAME, "", 2500, null));
    }
    private void settelment(int winerIndex, int failIndex, List<Integer> sameHeadTailList, Map<Integer, Integer> remainBetNumMap, Map<Integer, Integer> remainMaxBetNumMap, Map<Integer, Integer> failMaxNumMap)
    {
        Integer num = remainBetNumMap.get(failIndex);
        if (num == null)
        {
            num = getRoleTotalBetNum(failIndex);
        }
        if (num <= 0)
        {
            return;
        }
        int totalBetNum = 0;
        if (sameHeadTailList == null || sameHeadTailList.size() < 1)
        {
            totalBetNum = getRoleTotalBetNum(winerIndex);
        }
        else
        {
            for (int z = 0; z < sameHeadTailList.size(); z++)
            {
                int index = sameHeadTailList.get(z);
                totalBetNum += getRoleTotalBetNum(index);
            }
        }
        int n = 0;
        if (sameHeadTailList == null || sameHeadTailList.size() < 1 || totalBetNum <= num)
        {
            n = getRoleTotalBetNum(winerIndex);
        }
        else
        {
            int sum = 0;
            if (winerIndex == sameHeadTailList.get(0))
            {
                for (int z = 1; z < sameHeadTailList.size(); z++)
                {
                    int index = sameHeadTailList.get(z);
                    sum += (int)((getRoleTotalBetNum(index)) * 1.0d / totalBetNum  * Util.HUNDRED);
                }
                n = num - num * sum / Util.HUNDRED;
            }
            else
            {
                n = num * (int)((getRoleTotalBetNum(winerIndex)) * 1.0d / totalBetNum  * Util.HUNDRED) / Util.HUNDRED;
            }
        }
        int n2 = Util.getMapNum(failMaxNumMap, failIndex);
        int n1 = (totalBetNum - n2);
        if (n1 <= 0)
        {
            n = 0;
        }
        else if (n1 < n)
        {
            n = n1;
        }
        if (n > num)
        {
            n = num;
        }
        if (n > n2)
        {
            failMaxNumMap.put(failIndex, n);
        }
        getRoleIndex(winerIndex).modifyCurNum(-1, n * 1.0d / Util.HUNDRED);
        remainBetNumMap.put(failIndex, num - n);
    }
}
