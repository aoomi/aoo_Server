package com.aoo.bcg.poker.cx;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Exact 510042/510043/510047 evaluator. Lower comparison value means the stronger pair. */
public final class CxHandEvaluator {
    private static final int[] TYPES=load("/cx/card-type-order.txt"), SINGLES=load("/cx/single-card-order.txt"), FLOWERS=load("/cx/three-flower.txt");
    public record PairRank(int type,int point,int singleOrder,List<Integer>cards,int nameKey) implements Comparable<PairRank>{
        public PairRank{cards=List.copyOf(cards);if(cards.size()!=2)throw new IllegalArgumentException("CX pair requires two cards");}
        public int compareTo(PairRank other){int c=Integer.compare(type,other.type);if(c!=0)return c;c=Integer.compare(other.point,point);if(c!=0)return c;if(point==0)return 0;return Integer.compare(singleOrder,other.singleOrder);}
    }
    public record SplitRank(PairRank head,PairRank tail) implements Comparable<SplitRank>{
        public SplitRank{if(head.compareTo(tail)>0)throw new IllegalArgumentException("CX tail cannot outrank head");}
        public int compareTo(SplitRank other){int c=tail.compareTo(other.tail);return c!=0?c:head.compareTo(other.head);}
    }
    public PairRank pair(List<Integer>cards,boolean earthNineKing){
        if(cards==null||cards.size()!=2||cards.get(0).equals(cards.get(1)))throw new IllegalArgumentException("invalid CX pair");
        return bestPair(cards,earthNineKing);
    }
    // CXSplitPokerType.getSplitPokerType: first matching special, otherwise
    // highest points in 510043 order. Equal points keep the first encounter.
    private PairRank bestPair(List<Integer> cards,boolean earthNineKing){
        for(int i=0;i<TYPES.length;i+=8){if(!earthNineKing&&TYPES[i]==10)continue;Integer first=null;for(int card:cards){for(int z=i+2;z<i+8;z+=3)if(value(card)==TYPES[z+2]&&(suit(card)==TYPES[z]||suit(card)==TYPES[z+1])){if(first!=null)return new PairRank(TYPES[i],0,0,List.of(first,card),TYPES[i+1]);first=card;break;}}}
        List<int[]>found=new ArrayList<>();for(int i=0;i<SINGLES.length;i+=2)for(int c:cards)if(c==SINGLES[i+1]){found.add(new int[]{c,SINGLES[i]});break;}
        if(found.size()!=cards.size())throw new IllegalArgumentException("card absent from CX 510043 order: "+cards);
        int best=-1,order=-1,a=0,b=0;for(int i=0;i<found.size();i++)for(int j=i+1;j<found.size();j++){int p=(value(found.get(i)[0])+value(found.get(j)[0]))%10;if(p>best){best=p;order=found.get(i)[1];a=found.get(i)[0];b=found.get(j)[0];}}
        return new PairRank(100,best,order,List.of(a,b),0);
    }
    private static void requireFour(List<Integer> cards){
        if(cards==null||cards.size()!=4||new HashSet<>(cards).size()!=4)
            throw new IllegalArgumentException("invalid CX split");
    }

    public SplitRank split(List<Integer> ordered,boolean earthNineKing){
        requireFour(ordered);
        PairRank first=pair(ordered.subList(0,2),earthNineKing);
        PairRank second=pair(ordered.subList(2,4),earthNineKing);
        // CXRoom.splitPoker sorts BOTH manual and automatic results, strongest head first.
        return first.compareTo(second)<=0 ? new SplitRank(first,second) : new SplitRank(second,first);
    }

    public List<Integer> bigLeftOrder(List<Integer> ordered,boolean earthNineKing){
        SplitRank rank=split(ordered,earthNineKing);
        List<Integer> canonical=new ArrayList<>(rank.head().cards());
        canonical.addAll(rank.tail().cards());
        return List.copyOf(canonical);
    }

    public List<Integer> automaticSplit(List<Integer> cards,boolean earthNineKing){
        requireFour(cards);
        // XQP chooses from all four first, then pairs the remaining two.
        List<Integer> best=bestPair(cards,earthNineKing).cards();
        List<Integer> order=new ArrayList<>(best);
        for(int card:cards)if(!best.contains(card))order.add(card);
        return bigLeftOrder(order,earthNineKing);
    }

    public boolean isThreeFlower(List<Integer>cards){if(cards==null||cards.size()<3)return false;for(int i=0;i<FLOWERS.length;i+=9){boolean ok=true;for(int z=i;z<i+9;z+=3){boolean hit=false;for(int c:cards)if(value(c)==FLOWERS[z+2]&&(suit(c)==FLOWERS[z]||suit(c)==FLOWERS[z+1])){hit=true;break;}if(!hit){ok=false;break;}}if(ok){if(cards.size()>3){Set<Integer>s=new HashSet<>(cards);if(pairPresent(s,110,310)||pairPresent(s,210,410)||pairPresent(s,106,306)||pairPresent(s,206,406)||pairPresent(s,203,506)||pairPresent(s,111,311))return false;}return true;}}return false;}
    private static boolean pairPresent(Set<Integer>s,int a,int b){return s.contains(a)&&s.contains(b);}private static int suit(int c){return c/100;}private static int value(int c){return c%100;}
    /** Lower is stronger; equal ranks retain the reference dealing order. */
    int singleOrder(int card){for(int i=0;i<SINGLES.length;i+=2)if(SINGLES[i+1]==card)return SINGLES[i];throw new IllegalArgumentException("unknown CX card: "+card);}
    private static int[]load(String path){try(var in=CxHandEvaluator.class.getResourceAsStream(path)){if(in==null)throw new IllegalStateException("missing "+path);String t=new String(in.readAllBytes(),StandardCharsets.UTF_8).trim();return Arrays.stream(t.split(",")).mapToInt(Integer::parseInt).toArray();}catch(IOException e){throw new IllegalStateException("cannot load "+path,e);}}
}
