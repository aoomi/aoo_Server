package com.aoo.bcg.bootstrap;

import ww.jointdebuggingrobot.*;
import ww.jointdebuggingrobot.mahjong.ChengduMahjongRobot;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class RobotViewProjectionTest {
    @Test void projectionKeepsOwnCardsAndPublicChoicesButNotOtherSecrets() {
        var player=RobotViewProjection.playerView(Map.of(
                "phase","PLAYING","openingPhase","PLAYING","legalActions",List.of("DISCARD"),"lastDiscard",33,
                "deckSeed","private","scores",Map.of("2",85000),
                "seats",Map.of("0",Map.of("playerId",101,"cards",List.of(11,29,28)),
                        "1",Map.of("playerId",102,"cards",List.of(13,13,13))),
                "openingSelections",Map.of("missingSuits",Map.of("0",true,"1",true))),0);
        var flags=RobotViewProjection.ruleFlags(Map.of(
                "readySeats",List.of(0,1),"continueSeats",List.of(),
                "mahjongAuthority",Map.of("state",Map.of(
                        "openingSelections",Map.of("missingSuits",Map.of("0","TIAO","1","WAN")),
                        "wall",List.of(39,39,39),"hands",Map.of("1",List.of(22)) ))),0);
        assertFalse(player.containsKey("deckSeed"));
        assertFalse(player.containsKey("scores"));
        assertFalse(RobotGameDriver.map(player.get("seats")).containsKey("1"));
        assertFalse(flags.toString().contains("wall"));
        assertFalse(flags.toString().contains("hands"));
        assertFalse(flags.toString().contains("WAN"));
        var action=new ChengduMahjongRobot().next(new RobotGameDriver.Context(101,0,15,player,flags,Map.of()))
                .orElseThrow();
        assertEquals("discard",action.body().get("action"));
        assertEquals(28,RobotGameDriver.map(action.body().get("payload")).get("tile"));
    }
}
