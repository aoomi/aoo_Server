package com.aoo.bcg.common.authority;

import java.util.Objects;

/** Durable orchestration boundary for a same-club waiting-table move. */
public final class WaitingTableSwitchCoordinator {
    public enum Phase { PENDING, COMMITTED, ABORTED }
    public record Room(long id, long fence, long stateVersion, boolean waiting) {
        public Room {
            if (id <= 0 || fence <= 0 || stateVersion < 0) throw new IllegalArgumentException("invalid room identity");
        }
    }
    public record Request(String key, long accountId, long clubId, Room source, Room target, String deviceBinding) {
        public Request {
            if (key == null || key.isBlank() || accountId <= 0 || clubId <= 0
                    || deviceBinding == null || !deviceBinding.matches("[0-9a-f]{64}")
                    || source == null || target == null || source.id() == target.id())
                throw new IllegalArgumentException("invalid switch request");
            if (!source.waiting() || !target.waiting()) throw new IllegalArgumentException("waiting rooms required");
        }
    }
    /** Storage namespace prevents a second account from fencing another account's client key. */
    public static String storageKey(long account,String deviceBinding,String key){
        try{
            var bytes=("aoo:waiting-switch:operation:v1:"+account+":"+deviceBinding+":"+key).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        }catch(java.security.NoSuchAlgorithmException failure){throw new IllegalStateException(failure);}
    }
    public record Receipt(Request request, Phase phase, long targetSeat) {
        public Receipt {
            Objects.requireNonNull(request); Objects.requireNonNull(phase);
            if (phase == Phase.COMMITTED && targetSeat < 0) throw new IllegalArgumentException("target seat required");
        }
    }
    /** Claim must durably bind a key to one exact request and serialize concurrent keys per account. */
    public interface Journal {
        Receipt claim(Request request);
        Receipt commit(Request request, long targetSeat);
        Receipt abort(Request request);
    }
    /** A single fenced transaction over both authoritative room snapshots and Hall seats. */
    public interface AtomicTransfer {
        long transfer(Request request) throws Rejected, OutcomeUnknown;
    }
    public static final class Rejected extends RuntimeException {
        public Rejected(String message) { super(message); }
    }
    /** Never compensate or report failure as final after an ambiguous timeout. Retry the same key. */
    public static final class OutcomeUnknown extends IllegalStateException {
        public OutcomeUnknown(String message) { super(message); }
        public OutcomeUnknown(String message,Throwable cause) { super(message,cause); }
    }
    private final Journal journal;
    private final AtomicTransfer authority;
    public WaitingTableSwitchCoordinator(Journal journal, AtomicTransfer authority) {
        this.journal = Objects.requireNonNull(journal);
        this.authority = Objects.requireNonNull(authority);
    }
    public Receipt switchTable(Request request) {
        Objects.requireNonNull(request);
        Receipt prior = journal.claim(request);
        if (prior.phase() == Phase.COMMITTED) return prior;
        if (prior.phase() == Phase.ABORTED) throw new Rejected("switch previously rejected");
        final long seat;
        try { seat = authority.transfer(request); }
        catch (Rejected rejection) { journal.abort(request); throw rejection; }
        // OutcomeUnknown leaves PENDING. Only the same fenced key can resolve it.
        return journal.commit(request, seat);
    }
}
