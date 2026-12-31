package com.aoo.bcg.lobby;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Server-owned definition of a room that may be restored after authentication. */
public final class LobbyActiveRoomRecoveryPolicy {
    private static final Set<String> RECOVERABLE_PHASES = Set.of(
            "OPEN", "LOBBY", "WAITING", "WAITING_EX", "PREPARING", "DEALING",
            "PLAYING", "IN_GAME", "ROUND_PLAYING", "OPERATING", "RESOLVING",
            "PAUSED", "INTER_ROUND", "ROUND_SETTLEMENT");

    private LobbyActiveRoomRecoveryPolicy() {}

    public static boolean isRecoverable(String hallState, String authorityState, Map<String, Object> snapshot) {
        if (!Set.of("OPEN", "PLAYING").contains(normalize(hallState))
                || !"ACTIVE".equals(normalize(authorityState))) return false;
        if (snapshot == null || snapshot.isEmpty()) return "OPEN".equals(normalize(hallState));
        if (truthy(snapshot.get("roomTerminal")) || truthy(snapshot.get("dissolved"))
                || settlementPresent(snapshot.get("finalSettlement"))
                || settlementPresent(snapshot.get("bigSettlement"))) return false;
        if (truthy(snapshot.get("roomFinished")) || "FINISHED".equals(normalize(snapshot.get("roomState")))) return false;
        if ("SETTLED".equals(normalize(snapshot.get("phase"))) && snapshot.containsKey("mahjongAuthority"))
            return hasNextHand(snapshot);
        // A completed hand is recoverable only with an unambiguous remaining match.
        // LobbyActiveRoomSelection still verifies the lease, version, membership and drawn seat.
        if ("ROUND_FINISHED".equals(snapshot.get("phase")) && "ROUND_FINISHED".equals(snapshot.get("state"))) {
            if (!(snapshot.get("rules") instanceof Map<?, ?> rules)
                    || !(snapshot.get("players") instanceof Map<?, ?> players) || players.size() < 2) return false;
            long round = roundNumber(snapshot.get("roundNo"));
            long limit = roundNumber(rules.get("totalRounds"));
            return round > 0 && round < limit && (!snapshot.containsKey("roundLimit")
                    || roundNumber(snapshot.get("roundLimit")) == limit);
        }
        if (isFinalRoundSettlement(snapshot)) return false;
        if (isRoundSettlement(snapshot)) return true;
        if (isStructuredAuthoritySnapshot(snapshot)) return true;
        return RECOVERABLE_PHASES.contains(normalize(snapshot.get("phase")))
                || RECOVERABLE_PHASES.contains(normalize(snapshot.get("state")));
    }

    // The catalog match wraps its native authority. SETTLED alone is ambiguous:
    // require the common envelope to prove that this is only a completed HAND.
    private static boolean hasNextHand(Map<String, Object> snapshot) {
        if (!"SETTLING".equals(normalize(snapshot.get("roomState")))
                || !Boolean.FALSE.equals(snapshot.get("roomFinished"))
                || !Boolean.TRUE.equals(snapshot.get("roundScored"))
                || !(snapshot.get("mahjongAuthority") instanceof Map<?, ?> nativeRoom)
                || !(nativeRoom.get("state") instanceof Map<?, ?> hand)
                || !Boolean.TRUE.equals(hand.get("finished"))
                || !(snapshot.get("players") instanceof Map<?, ?> seats) || seats.size()<2
                || !seats.equals(nativeRoom.get("players"))) return false;
        long round = roundNumber(snapshot.get("roundNo"));
        return round > 0 && round == roundNumber(snapshot.get("completedRounds"))
                && round == roundNumber(nativeRoom.get("roundNo"))
                && round < roundNumber(snapshot.get("totalRounds"));
    }

    private static long roundNumber(Object value) {
        return value instanceof Integer || value instanceof Long ? ((Number) value).longValue() : -1L;
    }

    private static boolean isStructuredAuthoritySnapshot(Map<String, Object> snapshot) {
        Object players = snapshot.get("players");
        Object state = snapshot.get("state");
        if (!(players instanceof Map<?, ?> playerMap) || playerMap.isEmpty()) return false;
        if (!(state instanceof Map<?, ?>)) return false;
        long roundNo = number(snapshot.get("roundNo"));
        long roundLimit = number(snapshot.get("roundLimit"));
        return roundNo >= 0 && (roundLimit <= 0 || roundNo <= roundLimit);
    }

    private static boolean isRoundSettlement(Map<String, Object> snapshot) {
        Object state = snapshot.get("state");
        if (!(state instanceof Map<?, ?> roundState) || !truthy(roundState.get("finished"))) return false;
        long roundNo = number(snapshot.get("roundNo"));
        long roundLimit = number(snapshot.get("roundLimit"));
        return roundNo > 0 && (roundLimit <= 0 || roundNo < roundLimit);
    }

    private static boolean isFinalRoundSettlement(Map<String, Object> snapshot) {
        Object state = snapshot.get("state");
        if (!(state instanceof Map<?, ?> roundState) || !truthy(roundState.get("finished"))) return false;
        long roundNo = number(snapshot.get("roundNo"));
        long roundLimit = number(snapshot.get("roundLimit"));
        return truthy(snapshot.get("roundScored")) && roundLimit > 0 && roundNo >= roundLimit;
    }

    private static long number(Object value) {
        if (value instanceof Number number) return number.longValue();
        try { return Long.parseLong(normalize(value)); }
        catch (NumberFormatException ignored) { return 0; }
    }

    private static String normalize(Object value) {
        return value == null ? "" : String.valueOf(value).strip().toUpperCase(Locale.ROOT);
    }

    private static boolean truthy(Object value) {
        return Boolean.TRUE.equals(value) || "TRUE".equals(normalize(value)) || "1".equals(normalize(value));
    }

    private static boolean settlementPresent(Object value) {
        return value != null && !Boolean.FALSE.equals(value) && !"FALSE".equals(normalize(value))
                && !"0".equals(normalize(value)) && !"".equals(normalize(value));
    }
}
