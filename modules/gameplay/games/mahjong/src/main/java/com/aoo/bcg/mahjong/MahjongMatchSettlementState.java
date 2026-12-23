package com.aoo.bcg.mahjong;

import java.util.LinkedHashMap;
import java.util.Map;

/** Server-authoritative, replay-safe match totals for the Configured room lifecycle. */
final class MahjongMatchSettlementState {
  private final int totalRounds;
  private final Map<Integer, RoundSettlement> rounds = new LinkedHashMap<>();
  private final Map<Long, Long> totalScore = new LinkedHashMap<>();

  MahjongMatchSettlementState(int totalRounds) {
    if (totalRounds <= 0)
      throw new IllegalArgumentException("mahjong totalRounds must be positive");
    this.totalRounds = totalRounds;
  }

  boolean record(long roomId, int roundNo, String operationId, Map<Long, Long> scoreDelta) {
    if (roomId <= 0
        || roundNo <= 0
        || operationId == null
        || operationId.isBlank()
        || scoreDelta == null) {
      throw new IllegalArgumentException("invalid mahjong round settlement identity");
    }
    RoundSettlement requested = new RoundSettlement(roomId, roundNo, operationId, scoreDelta);
    RoundSettlement existing = rounds.get(roundNo);
    if (existing != null) {
      if (!existing.equals(requested))
        throw new IllegalStateException("conflicting Mahjong round settlement");
      return false;
    }
    if (roundNo != rounds.size() + 1 || roundNo > totalRounds) {
      throw new IllegalStateException("non-sequential Mahjong round settlement");
    }
    long balance = scoreDelta.values().stream().mapToLong(Long::longValue).sum();
    if (balance != 0) throw new IllegalArgumentException("mahjong settlement must be zero-sum");
    rounds.put(roundNo, requested);
    scoreDelta.forEach((playerId, delta) -> totalScore.merge(playerId, delta, Math::addExact));
    return true;
  }

  int roundNo() {
    return rounds.size();
  }

  int totalRounds() {
    return totalRounds;
  }

  boolean roundScored() {
    return !rounds.isEmpty();
  }

  boolean roomFinished() {
    return rounds.size() == totalRounds;
  }

  Map<Long, Long> totalScore() {
    return Map.copyOf(totalScore);
  }

  Map<Long, Long> roundScoreDelta(int roundNo) {
    RoundSettlement round = rounds.get(roundNo);
    if (round == null) throw new IllegalStateException("mahjong round settlement unavailable");
    return round.scoreDelta();
  }

  Map<String, Object> snapshot() {
    Map<String, Object> encodedRounds = new LinkedHashMap<>();
    rounds.forEach(
        (roundNo, round) ->
            encodedRounds.put(
                String.valueOf(roundNo),
                Map.of(
                    "roomId", round.roomId(),
                    "roundNo", round.roundNo(),
                    "operationId", round.operationId(),
                    "scoreDelta", round.scoreDelta())));
    return Map.of(
        "totalRounds", totalRounds,
        "rounds", Map.copyOf(encodedRounds),
        "totalScore", Map.copyOf(totalScore));
  }

  static MahjongMatchSettlementState restoreConfiguredMatch(
      Map<String, Object> state, Map<String, Object> rules, boolean configured) {
    if (!configured) return null;
    Object saved = state.get(com.aoo.bcg.gamespi.MahjongIdentity.MATCH_SETTLEMENT);
    if (!(state.get("mahjongAuthority") instanceof Map<?, ?> authority))
      throw new IllegalArgumentException("Mahjong authority missing");
    Object hand = authority.get("state");
    boolean finished =
        hand instanceof MahjongState live
            ? live.finished()
            : hand instanceof Map<?, ?> raw && Boolean.TRUE.equals(raw.get("finished"));
    int round =
        authority.get("roundNo") instanceof Number n
            ? n.intValue()
            : hand instanceof MahjongState || hand instanceof Map<?, ?> ? 1 : 0;
    int limit = rules.get("setCount") instanceof Number n ? n.intValue() : 1;
    var match =
        saved == null
            ? new MahjongMatchSettlementState(limit)
            : MahjongMatchSettlementState.restore(saved);
    boolean settled =
        finished
            || ("SETTLED".equals(state.get("phase"))
                && !(hand instanceof Map<?, ?> || hand instanceof MahjongState));
    int expected = settled ? round : Math.max(0, round - 1);
    if (round < 0
        || round > limit
        || (state.containsKey("phase") && settled != "SETTLED".equals(state.get("phase")))
        || match.rounds.values().stream()
            .anyMatch(r -> !MahjongVersion.matches(authority.get("roomId"), r.roomId()))
        || settled && round == 0
        || match.totalRounds() != limit
        || match.roundNo() != expected
        || authority.containsKey("roundNo")
            && !MahjongVersion.matches(authority.get("roundNo"), round)
        || state.containsKey("roundNo") && !MahjongVersion.matches(state.get("roundNo"), round)
        || state.containsKey("completedRounds")
            && !MahjongVersion.matches(state.get("completedRounds"), expected))
      throw new IllegalArgumentException("Mahjong settlement history does not match round");
    return match;
  }

  static MahjongMatchSettlementState restore(Object raw) {
    if (!(raw instanceof Map<?, ?> source))
      throw new IllegalArgumentException("mahjong match settlement state required");
    MahjongMatchSettlementState restored =
        new MahjongMatchSettlementState(integer(source.get("totalRounds")));
    Object rawRounds = source.get("rounds");
    if (!(rawRounds instanceof Map<?, ?> encodedRounds))
      throw new IllegalArgumentException("mahjong rounds required");
    encodedRounds.entrySet().stream()
        .sorted(
            Map.Entry.comparingByKey(
                (left, right) -> Integer.compare(integer(left), integer(right))))
        .forEach(
            entry -> {
              if (!(entry.getValue() instanceof Map<?, ?> round))
                throw new IllegalArgumentException("invalid mahjong round");
              if (integer(entry.getKey()) != integer(round.get("roundNo"))
                  || !(round.get("operationId") instanceof String operation)
                  || operation.isBlank())
                throw new IllegalArgumentException("invalid settlement receipt");
              restored.record(
                  longValue(round.get("roomId")),
                  integer(round.get("roundNo")),
                  operation,
                  longMap(round.get("scoreDelta")));
            });
    if (!restored.totalScore.equals(longMap(source.get("totalScore")))) {
      throw new IllegalArgumentException("mahjong cumulative score mismatch");
    }
    return restored;
  }

  private record RoundSettlement(
      long roomId, int roundNo, String operationId, Map<Long, Long> scoreDelta) {
    private RoundSettlement {
      scoreDelta = Map.copyOf(scoreDelta);
    }
  }

  private static int integer(Object value) {
    return Math.toIntExact(longValue(value));
  }

  private static long longValue(Object value) {
    try {
      return new java.math.BigDecimal(String.valueOf(value)).longValueExact();
    } catch (ArithmeticException invalid) {
      throw new IllegalArgumentException("invalid settlement number", invalid);
    }
  }

  private static Map<Long, Long> longMap(Object value) {
    if (!(value instanceof Map<?, ?> source))
      throw new IllegalArgumentException("mahjong score map required");
    Map<Long, Long> result = new LinkedHashMap<>();
    source.forEach((key, item) -> result.put(longValue(key), longValue(item)));
    return Map.copyOf(result);
  }
}
