package business.global.pk.zjh;

import com.aoo.bcg.common.settlement.SettlementBalancePolicy;
import com.aoo.bcg.common.settlement.SettlementEntry;
import com.aoo.bcg.common.settlement.SettlementResult;
import com.aoo.bcg.common.settlement.SettlementValidator;
import com.aoo.bcg.gamespi.SettlementPayload;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public final class ZjhSettlementService {
    public Map<String, Object> settle(ZjhTable table, int roundNo) {
        if (roundNo != table.roundNo()) throw new IllegalArgumentException("roundNo does not match authoritative table state");
        Integer winner = table.winnerSeat();
        if (winner == null) throw new IllegalStateException("room is not finished");
        @SuppressWarnings("unchecked") Map<Integer, Object> seats =
                (Map<Integer, Object>) table.authoritativeSnapshot().get("seats");
        List<SettlementEntry> entries = new ArrayList<>();
        int winnerBonus = table.winnerBonusPerOpponent();
        long winnerDelta = table.pot() - table.committedBet(winner);
        for (Map.Entry<Integer, Object> seat : seats.entrySet()) {
            @SuppressWarnings("unchecked") Map<String, Object> state = (Map<String, Object>) seat.getValue();
            long playerId = ((Number) state.get("playerId")).longValue();
            if (seat.getKey().equals(winner)) continue;
            long committedLoss = Math.negateExact(table.committedBet(seat.getKey()));
            long loss = Math.subtractExact(committedLoss, winnerBonus);
            entries.add(new SettlementEntry(playerId, loss,
                    Map.of("quanguo2997", committedLoss, "xi", (long) -winnerBonus)));
            winnerDelta = Math.addExact(winnerDelta, winnerBonus);
        }
        @SuppressWarnings("unchecked") Map<String, Object> winnerState = (Map<String, Object>) seats.get(winner);
        entries.add(new SettlementEntry(((Number) winnerState.get("playerId")).longValue(), winnerDelta,
                Map.of("quanguo2997", table.pot() - table.committedBet(winner),
                        "xi", (long) winnerBonus * (seats.size() - 1))));
        List<SettlementEntry> cumulativeEntries = table.cumulativeScoreDeltas().entrySet().stream()
                .map(entry -> new SettlementEntry(entry.getKey(), entry.getValue(),
                        Map.of("quanguo2997", entry.getValue(), "xi", 0L)))
                .toList();
        SettlementResult result = new SettlementResult(table.roomId(), roundNo, ZjhGameProvider.PLAY_VERSION, entries);
        SettlementValidator.validate(result, table.roomId(), roundNo, ZjhGameProvider.PLAY_VERSION,
                SettlementBalancePolicy.ZERO_SUM);
        return Map.of("winnerSeat", winner, "winnerBonusPerOpponent", winnerBonus,
                "roundNo", roundNo, "final", table.state() == ZjhTable.State.FINISHED,
                "entries", result.entries(), "cumulativeEntries", cumulativeEntries);
    }

    public SettlementPayload payload(ZjhTable table, int roundNo, String playVersion) {
        Map<String, Object> result = settle(table, roundNo);
        @SuppressWarnings("unchecked") List<SettlementEntry> entries = (List<SettlementEntry>) result.get("entries");
        Map<Long, Long> deltas = new java.util.LinkedHashMap<>();
        entries.forEach(entry -> deltas.put(entry.playerId(), entry.scoreDelta()));
        return new SettlementPayload(table.roomId(), roundNo, playVersion, deltas);
    }
}
