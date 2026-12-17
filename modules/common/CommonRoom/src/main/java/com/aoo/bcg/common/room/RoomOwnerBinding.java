package com.aoo.bcg.common.room;

/** Player privileges are independent of the creator retained for receipts and recovery. */
public interface RoomOwnerBinding {
    void bindPlayerOwner(long creatorAccountId, boolean personal);
    boolean hasPlayerOwner();

    /** Only a verified Hall record may establish a role. Never derive one from a seat or command. */
    final class Scope {
        private volatile Boolean personal;

        public synchronized void bind(long creator, long confirmedCreator, boolean personalRoom) {
            if (creator <= 0 || creator != confirmedCreator || (personal != null && personal != personalRoom))
                throw new SecurityException("room creator or source mismatch");
            personal = personalRoom;
        }
        public boolean personal() { return Boolean.TRUE.equals(personal); }
        public boolean club() { return Boolean.FALSE.equals(personal); }
        public boolean permits(long actor, long creator) {
            return actor > 0 && (club() || (personal() && actor == creator));
        }
    }

    /** Drafts may inherit only a live, already verified session's source. */
    static void copyVerified(Object live, Object draft) {
        if (live instanceof Bound source && draft instanceof Bound target) {
            var role = source.roomScope();
            if (role.personal() || role.club()) target.bindPlayerOwner(source.roomCreator(),role.personal());
        }
    }

    interface Bound extends RoomOwnerBinding {
        Scope roomScope();
        long roomCreator();
        @Override default void bindPlayerOwner(long creator, boolean personal) {
            roomScope().bind(roomCreator(),creator,personal);
        }
        @Override default boolean hasPlayerOwner() { return roomScope().personal(); }
    }
}
