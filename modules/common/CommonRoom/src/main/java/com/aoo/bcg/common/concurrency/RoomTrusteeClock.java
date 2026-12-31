package com.aoo.bcg.common.concurrency;

import java.util.*;

/** Seat counters for server-controlled rooms. Call only from the owning serialized authority. */
public final class RoomTrusteeClock {
    public static final String LOCK="_openingHostAfterV2";
    private final TreeMap<Integer,Integer> misses=new TreeMap<>();
    public static final String SECONDS="_openingTrusteeSecondsV1";
    private int threshold;

    /** Used by validated room creation only, never by client action payloads. */
    public static void lock(Map<String,Object> rules,int after,Integer fallbackSeconds){
        if(after<1||after>1000||fallbackSeconds!=null&&(fallbackSeconds<=0||fallbackSeconds>86400))
            throw new IllegalArgumentException("invalid trustee settings");
        rules.put(LOCK,after);
        if(fallbackSeconds!=null)rules.put(SECONDS,fallbackSeconds);
    }

    private static int positive(Object value,int limit){
        if(!(value instanceof Integer||value instanceof Long)||((Number)value).longValue()<1
                ||((Number)value).longValue()>limit) throw new IllegalArgumentException("invalid trustee integer");
        return ((Number)value).intValue();
    }

    public void read(Map<String,Object> state){
        if(!state.containsKey(LOCK)){threshold=0;misses.clear();return;}
        int next=positive(state.get(LOCK),1000);
        var restored=new TreeMap<Integer,Integer>();
        if(state.containsKey("timeoutCounts")){
            if(!(state.get("timeoutCounts") instanceof Map<?,?> counts))
                throw new IllegalArgumentException("invalid timeout counts");
            counts.forEach((seat,value)->{
                if(!String.valueOf(seat).matches("0|[1-9]|[1-5][0-9]|6[0-3]")
                        ||restored.put(Integer.parseInt(seat.toString()),positive(value,next))!=null)
                    throw new IllegalArgumentException("invalid timeout seat");
            });
        }
        threshold=next;
        misses.clear();
        misses.putAll(restored);
    }

    /** No automatic deadline in disabled rooms. The caller supplies the authoritative seat and time. */
    public OptionalLong deadlineMillis(int seat,int seconds,long now){
        if(!enabled())return OptionalLong.empty();
        if(seat<0||seat>63||seconds<=0||seconds>86400||now<0)
            throw new IllegalArgumentException("invalid trustee deadline");
        return OptionalLong.of(Math.addExact(now,1000L*seconds(seat,seconds)));
    }
    public boolean enabled(){return threshold>0;}
    public boolean hosted(int seat){return enabled() && misses.getOrDefault(seat,0)>=threshold;}
    public int seconds(int seat,int normal){return hosted(seat)?1:normal;}
    public void expired(int seat){
        if(enabled() && seat>=0 && seat<=63 && !hosted(seat))misses.merge(seat,1,Integer::sum);
    }
    public void manual(int seat){if(!hosted(seat))forget(seat);}
    public void forget(int seat){misses.remove(seat);}
    public void cancel(int seat,Map<String,Object> body,long version){
        if(!Boolean.FALSE.equals(body.get("trusteeship")) || !hosted(seat)
                || !(body.get("expectedStateVersion") instanceof Number expected)
                || !(expected instanceof Long || expected instanceof Integer) || expected.longValue()!=version)
            throw new IllegalStateException("invalid or stale trustee cancellation");
        forget(seat);
    }
    private void publicFields(Map<String,Object> state){
        var counts=new TreeMap<String,Integer>();
        misses.forEach((seat,count)->counts.put(seat.toString(),count));
        state.put("timeoutCounts",Map.copyOf(counts));
        state.put("hostingSeats",misses.keySet().stream().filter(this::hosted).toList());
        state.put("hostingMissThreshold",threshold);
    }
    public void save(Map<String,Object> state){if(enabled()){publicFields(state);state.put(LOCK,threshold);}}
    public void view(Map<String,Object> state,int viewer){
        state.remove(LOCK);
        if(enabled()){publicFields(state);state.put("hosting",hosted(viewer));}
    }

    /** One authority-owned counter per occupied seat. Store checkpoints privately, never in a player view. */
    public record Owner(RoomAuthorityChecks.Room room, int seat, long accountId) {
        public Owner {
            if(room==null || accountId<=0 || seat<0 || seat>63) throw new IllegalArgumentException("invalid trustee owner");
        }
    }
    public record Checkpoint(Owner owner, long turn, long deadline, int threshold, int count, boolean resolved,
                             boolean manualWindow, boolean extended) {
        public Checkpoint(Owner owner,long turn,long deadline,int threshold,int count,boolean resolved) {
            this(owner,turn,deadline,threshold,count,resolved,false,false);
        }
    }

    /** The owning serialized room supplies strictly increasing operation IDs and the server's clock. */
    public static final class SeatTimer {
        private final RoomTrusteeClock clock=new RoomTrusteeClock();
        private final Owner owner;
        private long turn, deadline;
        private boolean resolved=true, manualWindow, extended;
        public SeatTimer(Owner owner,Map<String,Object> lockedRules) {
            this.owner=Objects.requireNonNull(owner);
            if(lockedRules.containsKey(LOCK))clock.read(Map.of(LOCK,lockedRules.get(LOCK)));
        }

        public static SeatTimer restore(Owner expected,Map<String,Object> lockedRules,Checkpoint saved) {
            var timer=new SeatTimer(expected,lockedRules);
            if(!expected.equals(saved.owner()) || saved.threshold()!=timer.clock.threshold
                    || saved.turn()<0 || saved.count()<0 || saved.count()>saved.threshold()
                    || saved.deadline()<0 || saved.resolved()!=(saved.deadline()==0)
                    || (saved.turn()==0 && (!saved.resolved() || saved.count()!=0))
                    || (saved.turn()==0 && (saved.extended() || saved.manualWindow()))
                    || (!timer.clock.enabled() && !saved.resolved() && !saved.manualWindow()))
                throw new IllegalStateException("stale trustee checkpoint");
            timer.turn=saved.turn();
            timer.deadline=saved.deadline();
            timer.resolved=saved.resolved();
            timer.manualWindow=saved.manualWindow();
            timer.extended=saved.extended();
            if(saved.count()>0)timer.clock.misses.put(expected.seat(),saved.count());
            return timer;
        }
        public Checkpoint checkpoint(){
            return new Checkpoint(owner,turn,deadline,clock.threshold,clock.misses.getOrDefault(owner.seat(),0),resolved,manualWindow,extended);
        }
        public OptionalLong begin(long operation,int seconds,long now) {
            return open(operation,seconds,now,false);
        }
        /** Use only for a game-authorized, observable manual action window. */
        public OptionalLong beginWindow(Owner live,long operation,int seconds,long now) {
            requireOwner(live);
            return open(operation,seconds,now,true);
        }
        private void requireOwner(Owner live) {
            if(!owner.equals(live))throw new IllegalStateException("stale timer generation");
        }
        private OptionalLong open(long operation,int seconds,long now,boolean observable) {
            if(operation<=0 || operation<turn)throw new IllegalStateException("stale operation");
            if(observable && (seconds<=0 || seconds>86400 || now<0))
                throw new IllegalArgumentException("invalid operation window");
            if(operation>turn) {
                var due=clock.deadlineMillis(owner.seat(),seconds,now);
                if(observable && due.isEmpty())due=OptionalLong.of(Math.addExact(now,1000L*seconds));
                turn=operation;
                manualWindow=observable;
                extended=false;
                deadline=due.orElse(0);
                resolved=due.isEmpty();
            }
            return resolved || (!observable && !clock.enabled()) ? OptionalLong.empty() : OptionalLong.of(deadline);
        }
        /** Authority supplies the extension from locked rules, never from a request body. */
        public long extendOnce(Owner live,long operation,long account,long expectedVersion,
                               long currentVersion,long now,int seconds) {
            requireOwner(live);
            if(operation!=turn || account!=owner.accountId() || currentVersion<0 || expectedVersion!=currentVersion
                    || !manualWindow || resolved || extended || now<0 || now>=deadline || seconds<=0 || seconds>86400)
                throw new IllegalStateException("invalid trustee extension");
            deadline=Math.addExact(deadline,1000L*seconds);
            extended=true;
            return deadline;
        }
        public boolean expire(Owner live,long operation,long now) {
            requireOwner(live);
            return expire(operation,now);
        }
        public boolean expire(long operation,long now) {
            if(!clock.enabled() || operation!=turn || resolved || now<deadline)return false;
            resolved=true;
            deadline=0;
            clock.expired(owner.seat());
            return true;
        }
        public void manual(Owner live,long operation,long authenticatedAccount) {
            requireOwner(live);
            manual(operation,authenticatedAccount);
        }
        public void manual(long operation,long authenticatedAccount) {
            if(authenticatedAccount!=owner.accountId() || operation!=turn || operation<=0 || resolved)
                throw new IllegalStateException("not an active manual response");
            clock.manual(owner.seat());
            resolved=true;
            deadline=0;
        }
        public boolean hosted(){return clock.hosted(owner.seat());}
        public void cancel(long authenticatedAccount, Map<String,Object> request,long authorityVersion) {
            if(authenticatedAccount!=owner.accountId() || authorityVersion<0)
                throw new IllegalStateException("not the current seat owner");
            clock.cancel(owner.seat(),request,authorityVersion);
            resolved=true;
            deadline=0;
        }
    }
}
