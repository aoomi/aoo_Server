package com.aoo.bcg.common.room;

/** Durable room-owner identity. Connectivity never implicitly changes ownership. */
public final class RoomOwnership {
    public enum Status { ACTIVE, OWNER_OFFLINE, DISSOLVED }
    private final long ownerId;
    private long revision;
    private Status status;

    public RoomOwnership(long ownerId) { this(ownerId, 0, Status.ACTIVE); }
    private RoomOwnership(long ownerId, long revision, Status status) {
        if (ownerId <= 0 || revision < 0 || status == null) throw new IllegalArgumentException("invalid room ownership");
        this.ownerId = ownerId; this.revision = revision; this.status = status;
    }
    public static RoomOwnership restore(long ownerId, long revision, Status status) { return new RoomOwnership(ownerId, revision, status); }
    public synchronized void disconnected(long playerId) {
        requireActive(); if (playerId == ownerId) status = Status.OWNER_OFFLINE;
    }
    public synchronized void reconnected(long playerId) {
        requireNotDissolved(); if (playerId == ownerId) status = Status.ACTIVE;
    }
    public synchronized boolean ownerLeaving(long actorId, OwnerDeparturePolicy policy) {
        requireNotDissolved();
        if (actorId != ownerId) return false;
        return switch (java.util.Objects.requireNonNull(policy)) {
            case RETAIN_OFFLINE_OWNER -> { status = Status.OWNER_OFFLINE; yield false; }
            case DISSOLVE_ROOM -> { status = Status.DISSOLVED; revision = increment(); yield true; }
        };
    }
    public synchronized void dissolved(long actorId) { requireNotDissolved(); if (actorId != ownerId) throw new SecurityException("owner only"); status = Status.DISSOLVED; revision = increment(); }
    public synchronized long ownerId() { return ownerId; }
    public synchronized long revision() { return revision; }
    public synchronized Status status() { return status; }
    private void requireActive() { if (status == Status.DISSOLVED) throw new IllegalStateException("room dissolved"); }
    private void requireNotDissolved() { requireActive(); }
    private long increment() { return com.aoo.bcg.common.math.ExactDomainMath.increment(revision, "room ownership revision"); }
}
