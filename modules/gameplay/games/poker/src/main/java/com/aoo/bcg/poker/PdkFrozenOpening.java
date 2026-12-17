package com.aoo.bcg.poker;

import com.aoo.bcg.gamespi.RoomCreationContext;
import java.util.Map;
import java.util.Set;

/** Consumes a reserved projection supplied only by the verified Hall room-lock writer. */
final class PdkFrozenOpening {
    static final String KEY = "_pdkOpeningV1";
    private static final Set<String> ENVELOPE = Set.of("gameCode","releaseId","indexGeneration",
            "regionCode","sourceHash","valuesByType","definitions");
    private PdkFrozenOpening() {}
    static Map<String,Object> compile(RoomCreationContext room, String code) {
        var rules=room.immutableRules().asMap();
        
        var source=room.snapshotMetadataSource();
        if (source==null || room.compatibilityOrigin()!=null
                || !(rules.get(KEY) instanceof Map<?,?> value) || !value.keySet().equals(ENVELOPE)
                || !code.equals(value.get("gameCode"))
                || !source.releaseId().toString().equals(value.get("releaseId"))
                || !source.indexGeneration().toString().equals(value.get("indexGeneration"))
                || !source.regionCode().equals(value.get("regionCode"))
                || !source.sourceHash().equals(value.get("sourceHash"))
                || !(value.get("valuesByType") instanceof Map<?,?> rows)
                || !(value.get("definitions") instanceof Map<?,?> defs)) {
            throw new IllegalArgumentException("invalid frozen PDK opening projection");
        }
        return PdkXmlOpeningParameters.read(rows,defs);
    }
}
