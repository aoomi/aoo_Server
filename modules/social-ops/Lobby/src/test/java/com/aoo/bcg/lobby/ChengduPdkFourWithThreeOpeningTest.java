package com.aoo.bcg.lobby;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ChengduPdkFourWithThreeOpeningTest {
    @Test void appendsAnIndependentUncheckedChoiceWithoutChangingOldWireIndicesOrPrices() {
        Path root = Path.of("").toAbsolutePath();
        while (root != null && !Files.isDirectory(root.resolve("config/xml"))) root = root.getParent();
        assertNotNull(root);
        Path config = root.resolve("config/xml");
        var xml = new XmlGameConfigurationRepository(config, config.resolve("chessGame_1_allgame.xml"),
                new ObjectMapper());
        var chengdu = xml.require(2001, null, "chengdu2001-v1.0.0", "3.8.8");
        var ui = (Map<?, ?>) chengdu.configuration().get("ui");
        var field = ((List<?>) ui.get("fields")).stream().map(Map.class::cast)
                .filter(row -> "xmlGroup_20000014".equals(row.get("key"))).findFirst().orElseThrow();
        assertEquals("checkbox", field.get("control"));
        assertEquals("可选玩法", field.get("label"));
        assertEquals(List.of(), field.get("defaultValue"));
        var options = ((List<?>) field.get("options")).stream().map(Map.class::cast).toList();
        assertEquals(List.of(52005301, 52001501, 52004002, 52002001, 52004901, 52005501, 52005601),
                options.stream().map(option -> option.get("ruleId")).toList());
        assertEquals("四带三", options.get(4).get("label"));
        assertEquals(4, options.get(4).get("value"));
        var old = xml.normalize(chengdu, Map.of("xmlGroup_20000014", List.of(2)));
        var next = xml.normalize(chengdu, Map.of("xmlGroup_20000014", List.of(2, 4)));
        assertEquals(Map.of("ruleId", 52004901, "type", 185, "xmlType", 4900, "array", List.of(0),
                "memo", "四带三"), types(next).get("185"));
        assertFalse(types(old).containsKey("185"));
        assertFalse(types(xml.normalize(chengdu, Map.of())).containsKey("185"));
        assertEquals(types(old).get("159"), types(next).get("159"));
        assertEquals(old.get("xmlRoomCardCost"), next.get("xmlRoomCardCost"));
        assertEquals("首局随机先出", options.get(5).get("label"));
        var randomOnly = xml.normalize(chengdu, Map.of("xmlGroup_20000014", List.of(5)));
        assertEquals(52005501, ((Map<?, ?>) types(randomOnly).get("186")).get("ruleId"));
        assertFalse(types(randomOnly).containsKey("185"));
        assertFalse(types(next).containsKey("186"));
        var both = xml.normalize(chengdu, Map.of("xmlGroup_20000014", List.of(1, 4, 5)));
        assertTrue(types(both).keySet().containsAll(List.of("181", "185", "186")));

        assertEquals("最后一手飞机允许少带", options.getLast().get("label"));
        var finishing = xml.normalize(chengdu, Map.of("xmlGroup_20000014", List.of(6)));
        assertEquals(52005601, ((Map<?, ?>) types(finishing).get("187")).get("ruleId"));
        assertFalse(types(finishing).containsKey("185"));
        assertFalse(types(finishing).containsKey("186"));
        assertFalse(types(xml.normalize(chengdu, Map.of())).containsKey("187"));
        assertEquals(types(old).get("157"), types(finishing).get("157"));
        var liangshan = xml.require(2003, "CN-51-34", "liangshan2003-v1.0.0", "3.8.8");
        var book = (Map<?, ?>) ((Map<?, ?>) liangshan.configuration().get("xmlGroupData")).get("definitions");
        assertFalse(book.containsKey("52004901"));
        assertFalse(book.containsKey("52005501"));
        assertFalse(book.containsKey("52005601"));
    }

    private static Map<?, ?> types(Map<String, Object> normalized) {
        return (Map<?, ?>) ((Map<?, ?>) normalized.get("_pdkOpeningV1")).get("valuesByType");
    }
}
