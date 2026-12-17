package com.aoo.bcg.bootstrap;

import com.aoo.bcg.common.settlement.SettlementBalancePolicy;
import com.aoo.bcg.common.settlement.SettlementEntry;
import com.aoo.bcg.common.settlement.SettlementExecutor;
import com.aoo.bcg.common.settlement.SettlementResult;
import com.aoo.bcg.common.settlement.SettlementScope;
import com.aoo.bcg.gamespi.GameRegistry;
import com.aoo.bcg.gamespi.GameRoomHandle;
import java.util.List;
import java.util.Map;

/** Single durable/idempotent boundary for every game's round settlement. */
public final class DurableGameSettlementService {
    private final GameRegistry games; private final SettlementExecutor settlements;
    public DurableGameSettlementService(GameRegistry games, SettlementExecutor settlements){this.games=java.util.Objects.requireNonNull(games);this.settlements=java.util.Objects.requireNonNull(settlements);}
    public SettlementResult prepare(GameRoomHandle room,int roundNo){var provider=games.require(room.gameId());var payload=provider.settlementProvider().orElseThrow(()->new IllegalStateException("settlement SPI missing: "+provider.descriptor().code())).settle(room,roundNo);if(payload.roomId()!=room.roomId()||payload.roundNo()!=roundNo||!payload.playVersion().equals(room.playVersion()))throw new IllegalStateException("settlement identity mismatch");List<SettlementEntry>entries=payload.scoreDelta().entrySet().stream().map(e->new SettlementEntry(e.getKey(),e.getValue(),Map.of("game",e.getValue()))).toList();return new SettlementResult(room.roomId(),roundNo,room.playVersion(),entries);}
    java.util.Optional<com.aoo.bcg.gamespi.AuthoritativeGameSession> restoreBeforeSettlementForReadiness(
            GameRoomHandle room, Map<String,Object> snapshot) {
        try {
            return games.require(room.gameId(), room.playVersion()).restoreAuthoritativeSession(snapshot);
        } catch (IllegalArgumentException | IllegalStateException invalidPriorSnapshot) {
            // Unknown prior native state never arms readiness, but must not break the normal round settlement.
            System.getLogger(DurableGameSettlementService.class.getName()).log(System.Logger.Level.WARNING,
                    "Cannot verify previous readiness state for room {0}; leave continuation manual", room.roomId());
            return java.util.Optional.empty();
        }
    }
    SettlementResult persistRoundWithin(java.sql.Connection connection,SettlementResult result) throws Exception {
        return settlements.persistRoundWithin(connection,result);
    }
    public SettlementResult persist(SettlementResult result){return settlements.execute(SettlementScope.ROUND,SettlementBalancePolicy.ZERO_SUM,result.roomId(),result.roundNo(),result.playVersion(),result);}
    public SettlementResult settle(GameRoomHandle room,int roundNo){return persist(prepare(room,roundNo));}
}
