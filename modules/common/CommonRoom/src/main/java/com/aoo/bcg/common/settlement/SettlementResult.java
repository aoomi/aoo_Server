package com.aoo.bcg.common.settlement;
import java.util.List;
public record SettlementResult(long roomId, int roundNo, String playVersion, List<SettlementEntry> entries,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
        java.util.Map<String,Long> tableAdjustments) {
    public SettlementResult(long roomId,int roundNo,String playVersion,List<SettlementEntry> entries) {
        this(roomId,roundNo,playVersion,entries,java.util.Map.of());
    }
    public SettlementResult { entries = List.copyOf(entries); tableAdjustments = tableAdjustments==null ? java.util.Map.of() : java.util.Map.copyOf(tableAdjustments); }
}
