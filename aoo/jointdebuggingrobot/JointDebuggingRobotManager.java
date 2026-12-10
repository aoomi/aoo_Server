package ww.jointdebuggingrobot;

import java.time.*;
import java.util.*;

/** Shared scheduling policy; the production port owns actor locking, persistence and normal admission. */
public final class JointDebuggingRobotManager {
    public static final Duration FILL_DELAY=Duration.ofSeconds(5);
    public record Room(long id,String instanceId,int gameId,int capacity,boolean started,boolean ended,
                       Instant confirmedAt,Map<Integer,Long> players) {
        public Room {players=Map.copyOf(players);Objects.requireNonNull(confirmedAt);}
    }
    public interface Port {
        Room inspect(long roomId);
        void join(Room room,RobotPool.Lease lease);
        RobotGameDriver.Context context(Room room,RobotPool.Lease lease,int seat);
        void execute(Room room,RobotPool.Lease lease,RobotGameDriver.Action action);
        void releaseMembership(Room room,RobotPool.Lease lease);
    }
    private final RobotPool pool;private final Port port;private final Clock clock;
    private final Map<Integer,RobotGameDriver> drivers;
    private final RobotGameDriver generic=new GenericRobotDriver();
    public JointDebuggingRobotManager(RobotPool pool,Port port,Clock clock,Map<Integer,RobotGameDriver> drivers){
        this.pool=Objects.requireNonNull(pool);this.port=Objects.requireNonNull(port);this.clock=Objects.requireNonNull(clock);this.drivers=Map.copyOf(drivers);
    }
    /** Caller serializes this whole operation against human joins/commands in the same room. */
    public void tick(long roomId){
        Room room=port.inspect(roomId);
        if(room.ended()){
            for(var lease:pool.leases(room.id(),room.instanceId())){port.releaseMembership(room,lease);pool.release(lease);}
            return;
        }
        if(!room.started()&&!clock.instant().isBefore(room.confirmedAt().plus(FILL_DELAY))){
            // A crash may have persisted a lease before the Hall admission completed.
            for(var lease:pool.leases(room.id(),room.instanceId()))if(!room.players().containsValue(lease.identity().accountId())){
                port.join(room,lease);room=port.inspect(roomId);
            }
            int remaining=Math.max(0,room.capacity()-room.players().size());
            for(int index=0;index<remaining;index++){
                var lease=pool.acquire(room.id(),room.instanceId());if(lease.isEmpty())break;
                port.join(room,lease.get());room=port.inspect(roomId);
                if(room.started()||room.ended())break;
            }
        }
        for(var lease:pool.leases(room.id(),room.instanceId())){
            room=port.inspect(roomId);if(room.ended())break;
            final long account=lease.identity().accountId();
            var seat=room.players().entrySet().stream().filter(e->e.getValue()==account).map(Map.Entry::getKey).findFirst();
            if(seat.isEmpty())continue;
            var action=drivers.getOrDefault(room.gameId(),generic).next(port.context(room,lease,seat.get()));
            if(action.isPresent())port.execute(room,lease,action.get());
        }
    }
}
