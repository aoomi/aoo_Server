package com.aoo.bcg.lobby;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class MahjongOpeningHintOptionsTest {
    @Test void numberedChengduProjectsTwoIndependentCheckboxesIntoPinnedRules() {
        Path config = Path.of("config/xml");
        var xml = new XmlGameConfigurationRepository(config,config.resolve("chessGame_1_allgame.xml"),new ObjectMapper());
        var game = xml.require(1000,"CN-51-01","mahjong1000-v1.0.0","3.8.8");
        var ui = (Map<?,?>) game.configuration().get("ui");
        var hint = ((List<?>)ui.get("fields")).stream().map(Map.class::cast)
                .filter(f -> "xmlGroup_10000029".equals(f.get("key"))).findFirst().orElseThrow();
        assertEquals("提示", hint.get("openTitle"));
        assertEquals("checkbox", hint.get("control"));
        assertEquals(List.of(), hint.get("defaultValue"));
        assertEquals(List.of("胡牌提示","换牌提示"),
                ((List<?>)hint.get("options")).stream().map(Map.class::cast).map(o->o.get("label")).toList());
        for (var indexes : List.of(List.<Integer>of(),List.of(0),List.of(1),List.of(0,1))) {
            var selected = xml.normalize(game,Map.of("xmlGroup_10000029",indexes));
            var locked = (Map<?,?>)selected.get("mahjongReferenceRules");
            var types = (Map<?,?>)locked.get("valuesByType");
            var definitions = (Map<?,?>)locked.get("definitions");
            assertTrue(definitions.keySet().containsAll(List.of("51008101","51008201")));
            assertEquals(indexes.contains(0),types.containsKey("81"));
            assertEquals(indexes.contains(1),types.containsKey("82"));
            assertEquals(208,selected.get("xmlRoomCardKey"));
        }
        assertEquals(xml.normalize(game,Map.of()),xml.normalize(game,Map.of("xmlGroup_10000029",List.of())));
    }
    @Test void passPongAndUnanimousAppendToExistingOptionalRulesAndDefaultOff() {
        Path config = Path.of("config/xml");
        var xml = new XmlGameConfigurationRepository(config,config.resolve("chessGame_1_allgame.xml"),new ObjectMapper());
        var game = xml.require(1000,"CN-51-01","mahjong1000-v1.0.0","3.8.8");
        var ui = (Map<?,?>)game.configuration().get("ui");
        var optional = ((List<?>)ui.get("fields")).stream().map(Map.class::cast)
                .filter(f -> "xmlGroup_10000011".equals(f.get("key"))).findFirst().orElseThrow();
        assertEquals("checkbox",optional.get("control"));
        var options = (List<?>)optional.get("options");
        assertEquals(51004502,((Map<?,?>)options.get(15)).get("ruleId"));
        assertEquals(51008301,((Map<?,?>)options.get(16)).get("ruleId"));
        assertEquals(51008401,((Map<?,?>)options.get(17)).get("ruleId"));
        for (var indexes : List.of(List.<Integer>of(),List.of(16),List.of(17),List.of(16,17))) {
            var normalized = xml.normalize(game,Map.of("xmlGroup_10000011",indexes));
            var locked = (Map<?,?>)normalized.get("mahjongReferenceRules");
            var types = (Map<?,?>)locked.get("valuesByType");
            assertEquals(indexes.contains(16),types.containsKey("83"));
            assertEquals(indexes.contains(17),types.containsKey("84"));
        }
        var defaults = (Map<?,?>)((Map<?,?>)xml.normalize(game,Map.of()).get("mahjongReferenceRules")).get("valuesByType");
        assertFalse(defaults.containsKey("83"));
        assertFalse(defaults.containsKey("84"));
    }
}
