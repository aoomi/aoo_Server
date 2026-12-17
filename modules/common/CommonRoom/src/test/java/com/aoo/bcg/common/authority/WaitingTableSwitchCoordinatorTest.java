package com.aoo.bcg.common.authority;

import org.junit.jupiter.api.Test;
import java.util.HashMap;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static com.aoo.bcg.common.authority.WaitingTableSwitchCoordinator.*;

class WaitingTableSwitchCoordinatorTest {
    private static final Request REQUEST = new Request("switch-1", 11, 5,
            new Room(101, 2, 7, true), new Room(102, 3, 4, true),"a".repeat(64));
    private static final class JournalStub implements Journal {
        final Map<String, Receipt> rows = new HashMap<>();
        @Override public Receipt claim(Request request) {
            Receipt prior = rows.get(request.key());
            if (prior != null && !prior.request().equals(request)) throw new IllegalStateException("key rebound");
            if (prior == null && rows.values().stream().anyMatch(row -> row.request().accountId() == request.accountId()
                    && row.phase() == Phase.PENDING)) throw new IllegalStateException("concurrent account switch");
            return rows.computeIfAbsent(request.key(), ignored -> new Receipt(request, Phase.PENDING, -1));
        }
        @Override public Receipt commit(Request request, long seat) {
            Receipt prior = claim(request);
            if (prior.phase() == Phase.ABORTED || prior.phase() == Phase.COMMITTED && prior.targetSeat() != seat)
                throw new IllegalStateException("receipt conflict");
            Receipt done = new Receipt(request, Phase.COMMITTED, seat); rows.put(request.key(), done); return done;
        }
        @Override public Receipt abort(Request request) {
            Receipt prior = claim(request);
            if (prior.phase() == Phase.COMMITTED) throw new IllegalStateException("committed switch cannot abort");
            Receipt done = new Receipt(request, Phase.ABORTED, -1); rows.put(request.key(), done); return done;
        }
    }
    private static final class AtomicStub implements AtomicTransfer {
        final Map<String, Long> committed = new HashMap<>();
        boolean reject, timeoutBefore, timeoutAfter;
        int calls;
        @Override public long transfer(Request request) {
            calls++;
            if (committed.containsKey(request.key())) return committed.get(request.key());
            if (reject) throw new Rejected("target full");
            if (timeoutBefore) throw new OutcomeUnknown("timeout before transfer");
            committed.put(request.key(), 2L);
            if (timeoutAfter) throw new OutcomeUnknown("reply lost after commit");
            return 2;
        }
    }
    @Test void rejectedTargetLeavesSourceUntouchedAndAborted() {
        var journal = new JournalStub(); var authority = new AtomicStub(); authority.reject = true;
        assertThrows(Rejected.class, () -> new WaitingTableSwitchCoordinator(journal, authority).switchTable(REQUEST));
        assertEquals(Phase.ABORTED, journal.rows.get(REQUEST.key()).phase());
        assertTrue(authority.committed.isEmpty());
        assertThrows(Rejected.class, () -> new WaitingTableSwitchCoordinator(journal, authority).switchTable(REQUEST));
        assertEquals(1, authority.calls);
    }
    @Test void lostReplyAfterCommitResolvesBySameKeyAfterRestart() {
        var journal = new JournalStub(); var authority = new AtomicStub(); authority.timeoutAfter = true;
        assertThrows(OutcomeUnknown.class, () -> new WaitingTableSwitchCoordinator(journal, authority).switchTable(REQUEST));
        assertEquals(Phase.PENDING, journal.rows.get(REQUEST.key()).phase());
        assertEquals(Phase.COMMITTED, new WaitingTableSwitchCoordinator(journal, authority).switchTable(REQUEST).phase());
        assertEquals(1, authority.committed.size());
        assertEquals(2, authority.calls);
    }
    @Test void timeoutBeforeTransferNeverReleasesSourceAndCanRetry() {
        var journal = new JournalStub(); var authority = new AtomicStub(); authority.timeoutBefore = true;
        assertThrows(OutcomeUnknown.class, () -> new WaitingTableSwitchCoordinator(journal, authority).switchTable(REQUEST));
        assertTrue(authority.committed.isEmpty());
        authority.timeoutBefore = false;
        assertEquals(2, new WaitingTableSwitchCoordinator(journal, authority).switchTable(REQUEST).targetSeat());
    }
    @Test void duplicateAndReboundKeysAreFenced() {
        var journal = new JournalStub(); var authority = new AtomicStub();
        var coordinator = new WaitingTableSwitchCoordinator(journal, authority);
        Receipt first = coordinator.switchTable(REQUEST);
        assertEquals(first, coordinator.switchTable(REQUEST));
        assertEquals(1, authority.calls);
        Request rebound = new Request(REQUEST.key(), REQUEST.accountId(), REQUEST.clubId(),
                REQUEST.source(), new Room(103, 1, 0, true),"a".repeat(64));
        assertThrows(IllegalStateException.class, () -> coordinator.switchTable(rebound));
    }
    @Test void concurrentKeysForAccountCannotOvertakePendingTransfer() {
        var journal = new JournalStub(); var authority = new AtomicStub(); authority.timeoutBefore = true;
        var coordinator = new WaitingTableSwitchCoordinator(journal, authority);
        assertThrows(OutcomeUnknown.class, () -> coordinator.switchTable(REQUEST));
        Request later = new Request("switch-2", REQUEST.accountId(), REQUEST.clubId(), REQUEST.source(),
                new Room(103, 1, 0, true),"a".repeat(64));
        assertThrows(IllegalStateException.class, () -> coordinator.switchTable(later));
    }
}
