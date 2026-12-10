package ww.jointdebuggingrobot;

import java.util.*;

/** The store provides cross-process transactional leases; there is no process-local free-list. */
public final class RobotPool {
    public record Lease(RobotIdentity identity, long roomId, String roomInstanceId) {
        public Lease {
            Objects.requireNonNull(identity);
            if (roomId <= 0 || roomInstanceId == null || roomInstanceId.isBlank()) throw new IllegalArgumentException("invalid robot lease");
        }
    }
    public interface Store {
        void initialize(int size);
        Optional<Lease> acquire(long roomId, String instanceId);
        List<Lease> leases(long roomId, String instanceId);
        void release(Lease expected);
    }
    private final Store store;
    public RobotPool(Store store, int size) {
        this.store=Objects.requireNonNull(store);
        if(size<1||size>1024)throw new IllegalArgumentException("robot pool size must be 1..1024");
        store.initialize(size);
    }
    public Optional<Lease> acquire(long roomId,String instanceId){return store.acquire(roomId,instanceId);}
    public List<Lease> leases(long roomId,String instanceId){return store.leases(roomId,instanceId);}
    public void release(Lease expected){store.release(Objects.requireNonNull(expected));}
}
