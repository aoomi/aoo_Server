package business.global.pk.zjh;

import com.aoo.bcg.common.settlement.SettlementBalancePolicy;
import com.aoo.bcg.common.settlement.SettlementEntry;
import com.aoo.bcg.common.settlement.SettlementResult;
import com.aoo.bcg.common.settlement.SettlementValidator;
import com.aoo.bcg.gamespi.SettlementPayload;
import java.util.List;
import java.util.Map;

public final class ZjhSettlementService {
    public Map<String, Object> settle(ZjhTable table, int roundNo) {
        if (roundNo != table.roundNo()) throw new IllegalArgumentException("roundNo does not match authoritative table state");
        Integer winner = table.winnerSeat();
        if (winner == null) throw new IllegalStateException("room is not finished");
        List<SettlementEntry> entries = table.finishedRoundEntries();
        int winnerBonus = table.winnerBonusPerOpponent();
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
