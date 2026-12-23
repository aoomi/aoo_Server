package com.aoo.bcg.common.concurrency;

import java.util.*;

/** Adapter inputs are read under the authority's transaction, never deserialized from commands. */
public final class RoomAuthorityChecks {
    private RoomAuthorityChecks() {}

    private static void require(boolean ok) {
        if (!ok) throw new IllegalStateException("missing or mismatched authority evidence");
    }
    public record Release(int gameId, String playVersion, long releaseId, long indexGeneration, String sourceHash) {
        public Release {
            require(gameId>0 && playVersion!=null && !playVersion.isBlank() && releaseId>0 && indexGeneration>0
                    && sourceHash!=null && sourceHash.matches("[a-f0-9]{64}"));
        }
    }
    public record Room(Release release, long roomId, String instance, long fence) {
        public Room {
            require(release!=null && roomId>0 && instance!=null && !instance.isBlank() && fence>0);
        }
    }

    /** The candidate harness supplies its own probe; the declaring game may not authorize itself. */
    public record Declaration(Release release, Set<Integer> ruleIds) {
        public Declaration {
            ruleIds=Set.copyOf(ruleIds);
            require(release!=null && !ruleIds.isEmpty() && ruleIds.stream().allMatch(id -> id>0));
        }
    }
    public record Observation(Release release, int ruleId, boolean selected, boolean locked, boolean applied) {}
    @FunctionalInterface public interface Probe {
        Observation observe(Release release, int ruleId, boolean selected);
    }
    public static void verify(Release current, Set<Integer> required, Declaration declaration, Probe probe) {
        require(current!=null && declaration!=null && current.equals(declaration.release())
                && declaration.ruleIds().equals(required) && probe!=null);
        for (int id : new TreeSet<>(required)) {
            for (boolean on : new boolean[]{false,true}) {
                Observation seen=probe.observe(current,id,on);
                require(seen!=null && current.equals(seen.release()) && seen.ruleId()==id && seen.selected()==on
                        && seen.locked()==on && seen.applied()==on);
            }
        }
    }

    /** Bind every durable receipt to exactly the same match, final state and effective rules. */
    public record Match(Room room, long stateVersion, String matchId, int rounds) {
        public Match {
            require(room!=null && stateVersion>0 && matchId!=null && !matchId.isBlank() && rounds>0);
        }
    }
    public record Completion(Match match, int completed, boolean finalResult, boolean pendingSeats) {}
    public record Settlement(Match match, String settlementId, boolean committed, boolean pendingBilling,
                             boolean pendingRefund, boolean billingConfirmed) {}
    public record Replay(Match match, String settlementId, Set<Integer> archivedSets, boolean committed) {
        public Replay { archivedSets=Set.copyOf(archivedSets); }
    }

    /** A precondition only. Authority rechecks permissions, lease, CAS and idempotency in the same transaction. */
    public static void requireComplete(Match locked, Completion result, Settlement billing, Replay replay) {
        require(locked!=null && result!=null && billing!=null && replay!=null
                && locked.equals(result.match()) && locked.equals(billing.match()) && locked.equals(replay.match())
                && result.finalResult() && !result.pendingSeats() && result.completed()==locked.rounds()
                && billing.committed() && billing.billingConfirmed() && !billing.pendingBilling() && !billing.pendingRefund()
                && billing.settlementId()!=null && !billing.settlementId().isBlank()
                && billing.settlementId().equals(replay.settlementId()) && replay.committed()
                && replay.archivedSets().size()==locked.rounds()
                && replay.archivedSets().stream().allMatch(set -> set>=0 && set<locked.rounds()));
    }
}
