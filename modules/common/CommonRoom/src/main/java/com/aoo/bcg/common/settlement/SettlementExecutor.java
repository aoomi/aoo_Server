package com.aoo.bcg.common.settlement;

import java.util.Objects;

/** Fixed validation and persistence pipeline shared by every game. */
public final class SettlementExecutor {
    private final SettlementRepository repository;

    public SettlementExecutor(SettlementRepository repository) {
        this.repository = Objects.requireNonNull(repository, "repository");
    }

    public SettlementResult persistRoundWithin(java.sql.Connection connection,SettlementResult result) throws Exception {
        return persistRoundWithin(connection,result,SettlementBalancePolicy.ZERO_SUM);
    }

    public SettlementResult persistRoundWithin(java.sql.Connection connection,SettlementResult result,
            SettlementBalancePolicy policy) throws Exception {
        SettlementValidator.validate(result,result.roomId(),result.roundNo(),result.playVersion(),policy);
        if(!(repository instanceof JdbcSettlementRepository jdbc))
            throw new IllegalStateException("transactional JDBC settlement is required");
        return jdbc.saveWithin(connection,SettlementBusinessId.round(result.roomId(),result.roundNo(),result.playVersion()),result);
    }

    public SettlementResult execute(SettlementScope scope, SettlementBalancePolicy balancePolicy,
            long roomId, int roundNo, String playVersion, SettlementResult result) {
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(balancePolicy, "balancePolicy");
        SettlementValidator.validate(result, roomId, roundNo, playVersion, balancePolicy);
        String businessId = switch (scope) {
            case ROUND -> SettlementBusinessId.round(roomId, roundNo, playVersion);
            case FINAL_ROOM -> SettlementBusinessId.finalRoom(roomId, playVersion);
        };
        return repository.save(businessId, result);
    }
}
