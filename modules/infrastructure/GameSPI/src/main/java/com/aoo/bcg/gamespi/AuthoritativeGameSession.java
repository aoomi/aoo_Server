package com.aoo.bcg.gamespi;

import java.util.Map;
import java.util.List;
import com.aoo.bcg.gamespi.time.OperationDeadline;
import com.aoo.bcg.gamespi.time.OperationDeadlineArbiter;

/** The only mutable authority used by the unified Gateway path. */
public interface AuthoritativeGameSession {
    GameCommandResult execute(GameCommandRequest request);
    Map<String, Object> viewFor(long viewerPlayerId);
    Map<String, Object> authoritativeState();
    /** Default public room social policy: seated members only, unless genuine room rules say otherwise. */
    default RoomSocialDispatch.Roster roomSocialRoster(Map<String,Object> authorityState) {
        return RoomSocialDispatch.Roster.seatedOnly(authorityState);
    }
    /** Monotonic server-owned revision. It must never be derived from a client sequence. */
    long stateVersion();
    OperationDeadline operationDeadline();
    OperationDeadlineArbiter deadlineArbiter();
    List<String> invariantViolations();
    SettlementPayload settlement(int roundNo, String playVersion);
    /** Denominator for this authority's raw settlement deltas, not a score multiplier. */
    default int settlementScoreScale() { return 1; }
    /** Exact immutable native small-settlement result, distinct from simulated/carry projections. */
    default SettlementPayload nativeClubRound(int roundNo,String playVersion) {
        return settlement(roundNo,playVersion);
    }

    /** No automatic next-round action unless the exact native provider explicitly opts in. */
    default java.util.Optional<AutomaticNextRoundAuthority> automaticNextRound() {
        return java.util.Optional.empty();
    }
}
