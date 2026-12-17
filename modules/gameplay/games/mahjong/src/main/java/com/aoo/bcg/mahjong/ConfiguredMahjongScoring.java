package com.aoo.bcg.mahjong;

import java.util.*;

/** Tile-visible fan calculation translated from NewServer MahjongOver.getPoints. */
final class ConfiguredMahjongScoring {
    private ConfiguredMahjongScoring() {}
    record FanPattern(String label,int fan) {}
    static int contribution(List<FanPattern> details,String label,int fan){
        if(details!=null&&fan!=0)details.add(new FanPattern(label,fan));
        return fan;
    }
    static int handFan(MahjongRuleConfig rules,MahjongState state,int seat,int winningTile){
        return handFan(rules,state,seat,winningTile,null);
    }
    static int handFan(MahjongRuleConfig rules,MahjongState state,int seat,int winningTile,List<FanPattern> details){
        List<Integer> hand=new ArrayList<>(state.hands().get(seat));
        if(hand.size()%3==1)hand.add(winningTile);
        List<MahjongState.Meld> melds=state.melds().getOrDefault(seat,List.of());
        Map<Integer,Integer> counts=counts(hand);List<Integer> all=new ArrayList<>(hand);
        melds.forEach(m->all.addAll(m.tiles()));
        int fan=0;
        if(rules.suitCount()>=2&&all.stream().map(t->t/10).distinct().count()==1)fan+=contribution(details,"清一色",rules.valueOr(37,2));
        int roots=(int)counts.values().stream().filter(n->n==4).count();
        boolean pairs=melds.isEmpty()&&counts.values().stream().allMatch(n->n==2||n==4);
        int pairFan=pairs?2+roots*rules.valueOr(14,1):0;
        int tripletFan=0;
        if(pairs){fan+=contribution(details,"七对",2);fan+=contribution(details,"暗归",pairFan-2);}
        else {
            if(counts.values().stream().noneMatch(n->n==1||n==4)&&counts.values().stream().filter(n->n==2).count()==1){
                tripletFan=rules.valueOr(36,1);fan+=contribution(details,"对子胡",tripletFan);
            }
            if(rules.has(22))fan+=contribution(details,"杠算番",roots+(int)melds.stream().filter(m->m.operation()==MahjongOperation.GANG
                ||m.operation()==MahjongOperation.PENG&&counts.getOrDefault(m.tiles().get(0),0)>0).count());
            if(rules.has(13))fan+=contribution(details,"明归",rules.at(13,0)*(int)melds.stream().filter(m->
                m.operation()==MahjongOperation.PENG&&counts.getOrDefault(m.tiles().get(0),0)>0
                ||m.operation()==MahjongOperation.GANG&&m.tiles().get(0)==winningTile).count());
            if(rules.has(14))fan+=contribution(details,"暗归",rules.at(14,0)*roots);
            if(rules.has(20)&&hand.size()==2)fan+=contribution(details,"金钩钓",rules.at(20,0));
        }
        if(rules.has(27)&&melds.stream().allMatch(m->m.operation()==MahjongOperation.GANG&&m.sourceSeat()==seat))fan+=contribution(details,"门清",rules.at(27,0));
        if(rules.has(5)&&terminals(counts,melds))fan+=contribution(details,"幺九",Math.max(0,rules.at(5,0)-pairFan));
        if(rules.has(9)&&all.stream().allMatch(t->Set.of(2,5,8).contains(t%10)))
            fan+=contribution(details,"将对",rules.at(9,0)-tripletFan-(pairs?1:0));
        if(rules.has(6)&&all.stream().noneMatch(t->t%10==1||t%10==9))fan+=contribution(details,"中张",rules.at(6,0));
        if(rules.has(31)&&straight(counts))fan+=contribution(details,"一条龙",rules.at(31,0));
        if(rules.has(4)&&(pairs||waitShape(hand,winningTile)!=0))fan+=contribution(details,"边卡吊",rules.at(4,0));
        if(!pairs&&!rules.has(4)&&rules.has(34)&&winningTile%10==5&&waitShape(hand,winningTile)==2)fan+=contribution(details,"卡心五",rules.at(34,0));
        if(rules.missingSuitMode()==3&&all.stream().map(t->t/10).distinct().count()<3)fan+=contribution(details,"选缺",1);
        return Math.max(0,fan);
    }
    private static Map<Integer,Integer> counts(List<Integer> tiles){Map<Integer,Integer> out=new TreeMap<>();tiles.forEach(t->out.merge(t,1,Integer::sum));return out;}
    static boolean isYaoJiu(MahjongState state,int seat,int tile){
        List<Integer> hand=new ArrayList<>(state.hands().get(seat));if(hand.size()%3==1)hand.add(tile);
        return terminals(counts(hand),state.melds().getOrDefault(seat,List.of()));
    }
    private static boolean terminals(Map<Integer,Integer> counts,List<MahjongState.Meld> melds){
        if(melds.stream().anyMatch(m->m.tiles().get(0)%10!=1&&m.tiles().get(0)%10!=9))return false;
        for(int suit=1;suit<=3;suit++){
            for(int rank=4;rank<=6;rank++)if(counts.getOrDefault(suit*10+rank,0)>0)return false;
            int a=counts.getOrDefault(suit*10+2,0),b=counts.getOrDefault(suit*10+3,0);
            if(a!=b||counts.getOrDefault(suit*10+1,0)<a)return false;
            a=counts.getOrDefault(suit*10+7,0);b=counts.getOrDefault(suit*10+8,0);
            if(a!=b||counts.getOrDefault(suit*10+9,0)<a)return false;
        }return true;
    }
    private static boolean straight(Map<Integer,Integer> counts){
        for(int suit=1;suit<=3;suit++){
            boolean found=true;for(int rank=1;rank<=9;rank++)found&=counts.getOrDefault(suit*10+rank,0)>0;
            if(found){List<Integer> rest=new ArrayList<>();counts.forEach((tile,n)->{for(int i=0;i<n;i++)rest.add(tile);});
                for(int rank=1;rank<=9;rank++)rest.remove(Integer.valueOf(suit*10+rank));
                if(new StandardMahjongWinDetector().isWinning(rest,0))return true;
            }
        }return false;
    }
    private static int waitShape(List<Integer> hand,int tile){
        int rank=tile%10;
        if(rank==3&&removeSequence(hand,tile-2,tile-1,tile)||rank==7&&removeSequence(hand,tile,tile+1,tile+2))return 1;
        if(rank>=2&&rank<=8&&removeSequence(hand,tile-1,tile,tile+1))return 2;
        List<Integer> rest=new ArrayList<>(hand);
        if(rest.remove(Integer.valueOf(tile))&&rest.remove(Integer.valueOf(tile))&&meldOnly(counts(rest)))return 3;
        return 0;
    }
    private static boolean removeSequence(List<Integer> hand,int a,int b,int c){
        List<Integer> rest=new ArrayList<>(hand);
        return rest.remove(Integer.valueOf(a))&&rest.remove(Integer.valueOf(b))&&rest.remove(Integer.valueOf(c))
            &&new StandardMahjongWinDetector().isWinning(rest,0);
    }
    private static boolean meldOnly(Map<Integer,Integer> counts){
        Integer tile=counts.entrySet().stream().filter(e->e.getValue()>0).map(Map.Entry::getKey).findFirst().orElse(null);
        if(tile==null)return true;
        int n=counts.get(tile);
        if(n>=3){counts.put(tile,n-3);if(meldOnly(counts))return true;counts.put(tile,n);}
        if(tile%10<=7&&counts.getOrDefault(tile+1,0)>0&&counts.getOrDefault(tile+2,0)>0){
            counts.put(tile,n-1);counts.merge(tile+1,-1,Integer::sum);counts.merge(tile+2,-1,Integer::sum);
            if(meldOnly(counts))return true;
            counts.put(tile,n);counts.merge(tile+1,1,Integer::sum);counts.merge(tile+2,1,Integer::sum);
        }return false;
    }
}
