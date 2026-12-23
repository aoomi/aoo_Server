package com.aoo.bcg.bootstrap;

import ww.jointdebuggingrobot.*;
import ww.jointdebuggingrobot.mahjong.MahjongRobot;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class JointDebuggingRobotDriverTest {
    private RobotGameDriver.Context context(Map<String,Object> view){return new RobotGameDriver.Context(1,0,12,view,Map.of(),Map.of());}
    @Test void floatingSettlementUsesTheGameTimerInsteadOfManualContinue(){
        assertTrue(new GenericRobotDriver().next(context(Map.of("phase","FINISHED","finished",true,"settlementPresentation","FLOATING"))).isEmpty());
    }
    @Test void mahjongUsesItsCatalogContinueProtocol(){
        var action=new MahjongRobot().next(context(Map.of("phase","SETTLED","roundScored",true))).orElseThrow();
        assertEquals("mahjong.mahjong1000.dispatch",action.messageId());assertEquals("continue",action.body().get("action"));
    }
}
