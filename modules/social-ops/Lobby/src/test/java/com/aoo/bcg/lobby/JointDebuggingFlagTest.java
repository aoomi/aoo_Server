package com.aoo.bcg.lobby;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class JointDebuggingFlagTest {
    private Map<String,Object> body(){return new LinkedHashMap<>(Map.of("roomId",123456,"gameId",1001,"playVersion","chengdu1001-v1.0.0","clientVersion","3.8.8","stateVersion",1,
        "ruleRevision",Map.of("classificationRegionCode","CN-51-01","releaseId",1,"indexGeneration",1,"sourceHash","hash"),"rules",Map.of("playerNum",2)));}
    private LobbyRoomCreateSaga.Command parse(Map<String,Object> body){return LobbyRoomCreateSaga.Command.parse(42,"joint-debugging-flag-test-0001",body);}
    @Test void omittedAndFalsePreserveTheOriginalHashAndDoNotEnableRobots(){
        var body=body();var omitted=parse(body);body.put("jointDebugging",false);var explicit=parse(body);
        assertFalse(omitted.jointDebugging());assertFalse(explicit.jointDebugging());assertEquals(omitted.requestHash(),explicit.requestHash());
    }
    @Test void trueSurvivesNormalizationAndDurableRequestRecoveryAndChangesTheRequestHash(){
        var body=body();String normal=parse(body).requestHash();body.put("jointDebugging",true);var enabled=parse(body);
        assertTrue(enabled.jointDebugging());assertNotEquals(normal,enabled.requestHash());
        var normalized=enabled.withValidatedRules(Map.of("playerNum",2,"setCount",8));
        assertTrue(normalized.jointDebugging());assertEquals(true,normalized.requestBody().get("jointDebugging"));
        var recovered=parse(normalized.requestBody()).withValidatedRules(normalized.rules());
        assertTrue(recovered.jointDebugging());assertEquals(normalized.requestHash(),recovered.requestHash());
    }
    @Test void onlyJsonBooleansAreAccepted(){for(Object invalid:List.of("true",1,0,List.of(true))){var body=body();body.put("jointDebugging",invalid);assertThrows(RuntimeException.class,()->parse(body));}}
}
