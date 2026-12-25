package com.aoo.bcg.poker.cx;

import java.util.*;

/** NewServer CXRoom settlement in the current runtime's integer score units. */
public final class CxSettlementEngine {
    public record Player(int seat,long playerId,long base,long mango,long bet,boolean dropped,
            boolean threeFlower,CxHandEvaluator.SplitRank rank){
        public Player{if(seat<0||playerId<=0||base<0||mango<0||bet<0)throw new IllegalArgumentException("invalid CX settlement player");}
        long exposure(){return Math.addExact(base,bet);}
    }
    /** NewServer's head-big option explicitly grants an additional base refund. */
    public record Result(Map<Long,Long> scoreDelta,long mangoPoolBefore,long mangoPool,
            List<Integer> tailWinnerSeats,long baseRefund,long unallocatedDroppedStake){
        public Result(Map<Long,Long> delta,long before,long pool,List<Integer> winners){this(delta,before,pool,winners,0,0);}
        public Result{scoreDelta=Map.copyOf(scoreDelta);tailWinnerSeats=List.copyOf(tailWinnerSeats);
            if(mangoPoolBefore<0||mangoPool<0||baseRefund<0||unallocatedDroppedStake<0
                    ||Math.addExact(scoreDelta.values().stream().mapToLong(Long::longValue).sum(),mangoPool-mangoPoolBefore)!=baseRefund-unallocatedDroppedStake)
                throw new IllegalArgumentException("CX settlement accounting mismatch");}
    }
    public Result settle(List<Player> input,boolean headBigKeepsBase){return settle(input,headBigKeepsBase,0);}
    public Result settle(List<Player> input,boolean headBigKeepsBase,long carriedMangoPool){
        return settle(input,headBigKeepsBase,carriedMangoPool,true);
    }
    Result settle(List<Player> input,boolean headBigKeepsBase,long carriedMangoPool,boolean winnerMayCollectMango){
        if(carriedMangoPool<0||input==null||input.size()<2)throw new IllegalArgumentException("invalid CX settlement");
        List<Player> players=input.stream().sorted(Comparator.comparingInt(Player::seat)).toList();
        Set<Integer> seats=new HashSet<>();Set<Long> ids=new HashSet<>();
        for(Player p:players)if(!seats.add(p.seat())||!ids.add(p.playerId()))throw new IllegalArgumentException("duplicate CX player");
        Map<Long,Long> delta=new LinkedHashMap<>();players.forEach(p->delta.put(p.playerId(),-p.mango()));
        long pool=Math.addExact(carriedMangoPool,players.stream().mapToLong(Player::mango).sum());
        List<Player> active=players.stream().filter(p->!p.dropped()&&!p.threeFlower()).toList();
        if(active.isEmpty()){
            long unallocated=0;for(Player p:players)if(p.dropped()&&!p.threeFlower()){credit(delta,p,-p.exposure());unallocated+=p.exposure();}
            return new Result(delta,carriedMangoPool,pool,List.of(),0,unallocated);
        }
        if(active.size()==1&&players.stream().filter(p->!p.dropped()).count()==1){
            Player winner=active.getFirst();
            for(Player p:players)if(p.dropped()&&!p.threeFlower())transfer(delta,p,winner,p.exposure());
            long award=winnerMayCollectMango?Math.min(pool,winner.exposure()):0;credit(delta,winner,award);
            return new Result(delta,carriedMangoPool,pool-award,List.of(winner.seat()),0,0);
        }
        if(active.stream().anyMatch(p->p.rank()==null))throw new IllegalArgumentException("comparable CX players need split ranks");
        List<Player> ordered=new ArrayList<>(active);
        ordered.sort((a,b)->compareTailFirst(a.rank(),b.rank()));
        Player best=ordered.getFirst();
        List<Player> tailWinners=ordered.stream().takeWhile(p->compareTailFirst(best.rank(),p.rank())==0).toList();
        long payout=Math.min(pool,players.stream().mapToLong(Player::exposure).max().orElse(0));
        Map<Player,Long> awards=mangoAwards(tailWinners,payout);
        long paid=awards.values().stream().mapToLong(Long::longValue).sum();
        awards.forEach((p,n)->credit(delta,p,n));
        for(Player p:ordered)if(!tailWinners.contains(p)&&paid<payout){long n=Math.min(p.exposure(),payout-paid);credit(delta,p,n);paid+=n;}
        pool-=paid;
        // Reserve each loser's maximum payable stake. Crossed heads/tails do not beat each other.
        Map<Integer,Long> remaining=new HashMap<>();
        for(int i=0;i<ordered.size();i++)for(int j=i+1;j<ordered.size();j++){
            Player a=ordered.get(i),b=ordered.get(j),winner=winner(a,b);
            if(winner!=null){Player loser=winner==a?b:a;remaining.merge(loser.seat(),Math.min(winner.exposure(),loser.exposure()),Math::max);}
        }
        Map<Integer,List<Player>> ties=tiedGroups(ordered),dropTies=tiedGroups(ordered);
        Map<Integer,Long> maxPaid=new HashMap<>();List<Player> dropOrder=new ArrayList<>();
        for(int i=0;i<ordered.size();i++){
            Player a=ordered.get(i),lastWinner=a;List<Player> group=ties.get(a.seat());
            for(int j=i+1;j<ordered.size();j++){
                Player b=ordered.get(j),winner=winner(a,b);
                if(winner!=null){lastWinner=winner;pay(delta,winner,winner==a?b:a,group,remaining,maxPaid);}
            }
            if(!dropOrder.contains(lastWinner))dropOrder.add(lastWinner);
            if(group!=null)group.remove(a);
        }
        remaining.clear();maxPaid.clear();
        for(Player winner:dropOrder){
            List<Player> group=dropTies.get(winner.seat());
            for(Player loser:players)if(loser.dropped()&&!loser.threeFlower())pay(delta,winner,loser,group,remaining,maxPaid);
            if(group!=null)group.remove(winner);
        }
        // NewServer does not refund the remainder of a dropped stake after winner caps.
        long unallocated=0;
        for(Player p:players)if(p.dropped()&&!p.threeFlower()){
            long left=remaining.getOrDefault(p.seat(),p.exposure());credit(delta,p,-left);unallocated=Math.addExact(unallocated,left);
        }
        long baseRefund=0;
        if(headBigKeepsBase){
            var strongestHead=active.stream().map(p->p.rank().head()).min(Comparator.naturalOrder()).orElseThrow();
            for(Player p:active)if(p.rank().head().compareTo(strongestHead)==0&&!tailWinners.contains(p)){
                credit(delta,p,p.base());baseRefund=Math.addExact(baseRefund,p.base());
            }
        }
        return new Result(delta,carriedMangoPool,pool,tailWinners.stream().map(Player::seat).toList(),baseRefund,unallocated);
    }
    static int compareTailFirst(CxHandEvaluator.SplitRank a,CxHandEvaluator.SplitRank b){int c=a.tail().compareTo(b.tail());return c!=0?c:a.head().compareTo(b.head());}
    private static Player winner(Player a,Player b){int tail=a.rank().tail().compareTo(b.rank().tail()),head=a.rank().head().compareTo(b.rank().head());if(tail<0&&head<=0)return a;if(tail==0&&head!=0)return head<0?a:b;return null;}
    private static Map<Integer,List<Player>> tiedGroups(List<Player> ordered){
        Map<Integer,List<Player>> groups=new HashMap<>();
        for(Player p:ordered)if(!groups.containsKey(p.seat())){
            List<Player> tied=new ArrayList<>(ordered.stream().filter(q->compareTailFirst(p.rank(),q.rank())==0).toList());
            if(tied.size()>1)for(Player q:tied)groups.put(q.seat(),tied);
        }
        return groups;
    }
    private static void pay(Map<Long,Long> delta,Player winner,Player loser,List<Player> tied,
            Map<Integer,Long> remaining,Map<Integer,Long> maxPaid){
        long left=remaining.getOrDefault(loser.seat(),loser.exposure());if(left<=0)return;
        long capacity=tied==null||tied.isEmpty()?winner.exposure():tied.stream().mapToLong(Player::exposure).sum();
        long amount=winner.exposure();
        if(tied!=null&&!tied.isEmpty()&&capacity>left){
            // Reference rounds stake ratios to whole percentages before applying them.
            if(winner.equals(tied.getFirst())){
                long percentages=0;for(int i=1;i<tied.size();i++)percentages+=Math.multiplyExact(tied.get(i).exposure(),100)/capacity;
                amount=left-Math.multiplyExact(left,percentages)/100;
            }else amount=Math.multiplyExact(left,Math.multiplyExact(winner.exposure(),100)/capacity)/100;
        }
        long previousMax=maxPaid.getOrDefault(loser.seat(),0L);
        amount=Math.min(Math.min(amount,Math.max(0,capacity-previousMax)),left);
        maxPaid.merge(loser.seat(),amount,Math::max);
        transfer(delta,loser,winner,amount);remaining.put(loser.seat(),left-amount);
    }
    private static Map<Player,Long> mangoAwards(List<Player> winners,long target){
        Map<Player,Long> awards=new LinkedHashMap<>();Set<Player> capped=new HashSet<>();
        int size=winners.size();long average=target/size,remainder=0;
        for(int i=0;i<size;i++){
            Player p=winners.get(i);long share=i==0?target-average*(size-1):average;
            if(p.exposure()<share){capped.add(p);remainder+=share-p.exposure();awards.put(p,p.exposure());}
        }
        long extraAverage=size>capped.size()?remainder/(size-capped.size()):0;
        for(int i=0;i<size;i++){
            Player p=winners.get(i);if(capped.contains(p))continue;
            long share=i==0?target-average*(size-1):average;
            long extra=i==0?remainder-extraAverage*(size-capped.size()-1):extraAverage;
            awards.put(p,Math.min(p.exposure(),share+extra));
        }
        return awards;
    }
    private static void credit(Map<Long,Long> delta,Player p,long amount){delta.merge(p.playerId(),amount,Math::addExact);}
    private static void transfer(Map<Long,Long> delta,Player from,Player to,long amount){if(amount<=0)return;credit(delta,from,-amount);credit(delta,to,amount);}
}
