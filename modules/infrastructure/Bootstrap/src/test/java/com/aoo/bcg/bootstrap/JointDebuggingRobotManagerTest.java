package com.aoo.bcg.bootstrap;

import ww.jointdebuggingrobot.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class JointDebuggingRobotManagerTest {
    static final class Time extends Clock{
        Instant now=Instant.parse("2026-12-10T00:00:00Z");public ZoneId getZone(){return ZoneOffset.UTC;}public Clock withZone(ZoneId zone){return this;}public Instant instant(){return now;}
    }
    static final class Store implements RobotPool.Store{
        final Map<Integer,RobotPool.Lease> leased=new LinkedHashMap<>();int size;
        public void initialize(int n){size=n;}
        public Optional<RobotPool.Lease> acquire(long room,String instance){for(int n=1;n<=size;n++)if(!leased.containsKey(n)){var lease=new RobotPool.Lease(new RobotIdentity(n,900000+n,RobotIdentity.nickname(n)),room,instance);leased.put(n,lease);return Optional.of(lease);}return Optional.empty();}
        public List<RobotPool.Lease> leases(long room,String instance){return leased.values().stream().filter(v->v.roomId()==room&&v.roomInstanceId().equals(instance)).toList();}
        public void release(RobotPool.Lease expected){leased.remove(expected.identity().slot(),expected);}
    }
    static final class Port implements JointDebuggingRobotManager.Port{
        final Time clock;final Instant created;Map<Integer,Long> players=new LinkedHashMap<>(Map.of(0,42L));int capacity=4,joins,released;boolean ended,started;
        Port(Time clock){this.clock=clock;created=clock.instant();}
        public JointDebuggingRobotManager.Room inspect(long id){return new JointDebuggingRobotManager.Room(id,"instance-a",1001,capacity,started,ended,created,players);}
        public void join(JointDebuggingRobotManager.Room room,RobotPool.Lease lease){assertFalse(clock.instant().isBefore(created.plusSeconds(5)));assertTrue(players.size()<capacity);int seat=0;while(players.containsKey(seat))seat++;players.put(seat,lease.identity().accountId());joins++;}
        public RobotGameDriver.Context context(JointDebuggingRobotManager.Room room,RobotPool.Lease lease,int seat){return new RobotGameDriver.Context(lease.identity().accountId(),seat,1,Map.of("phase","WAITING","started",false,"readySeats",List.copyOf(players.keySet())),Map.of(),Map.of());}
        public void execute(JointDebuggingRobotManager.Room room,RobotPool.Lease lease,RobotGameDriver.Action action){fail("already-ready robots should not send duplicate ready");}
        public void releaseMembership(JointDebuggingRobotManager.Room room,RobotPool.Lease lease){released++;}
    }
    @Test void fillsOnlyVacanciesAtFiveSecondsAndKeepsTheHumanSeats(){
        var time=new Time();var store=new Store();var pool=new RobotPool(store,8);var port=new Port(time);
        var manager=new JointDebuggingRobotManager(pool,port,time,Map.of());
        time.now=time.now.plusMillis(4999);manager.tick(123456);assertEquals(0,port.joins);
        port.players.put(2,43L);time.now=time.now.plusMillis(1);manager.tick(123456);
        assertEquals(2,port.joins);assertEquals(42L,port.players.get(0));assertEquals(43L,port.players.get(2));assertEquals(4,port.players.size());
        manager.tick(123456);assertEquals(2,port.joins);
        new JointDebuggingRobotManager(new RobotPool(store,8),port,time,Map.of()).tick(123456);assertEquals(2,port.joins);
        port.ended=true;manager.tick(123456);assertEquals(2,port.released);assertTrue(pool.leases(123456,"instance-a").isEmpty());
    }
    @Test void resumesALeasePersistedBeforeAdmissionWithoutLeakingAnotherRobot(){
        var time=new Time();var store=new Store();var pool=new RobotPool(store,8);var lease=pool.acquire(123456,"instance-a").orElseThrow();
        var port=new Port(time);port.capacity=2;time.now=time.now.plusSeconds(5);
        new JointDebuggingRobotManager(pool,port,time,Map.of()).tick(123456);
        assertEquals(1,port.joins);assertTrue(port.players.containsValue(lease.identity().accountId()));assertEquals(1,pool.leases(123456,"instance-a").size());
    }
}
