package com.aoo.bcg.lobby;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.util.*;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Element;
import static org.junit.jupiter.api.Assertions.*;

class CxXmlRulesTest {
    private Path xml() {
        Path p=Path.of("").toAbsolutePath();
        while(p!=null&&!Files.isDirectory(p.resolve("config/xml")))p=p.getParent();
        return Objects.requireNonNull(p).resolve("config/xml");
    }

    private Map<Integer,Element> rows(String name) throws Exception {
        var factory=DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl",true);
        var nodes=factory.newDocumentBuilder().parse(xml().resolve(name).toFile()).getElementsByTagName("sample");
        Map<Integer,Element> rows=new LinkedHashMap<>();
        for(int i=0;i<nodes.getLength();i++){
            Element row=(Element)nodes.item(i);
            rows.put(Integer.parseInt(row.getAttribute("key")),row);
        }
        return rows;
    }

    @Test void activeCatalogNormalizesAllThreeModesAlongsideMahjongAndPdk() {
        var repo=new XmlGameConfigurationRepository(xml(),xml().resolve("chessGame_1_allgame.xml"),new ObjectMapper());
        var game=repo.require(2999,"CN-51-01","cx-v1.0.0","3.8.8");
        assertTrue(XmlGameConfigurationRepository.xmlOpening(repo,2999,"cx-v1.0.0"));
        assertThrows(RuntimeException.class,()->XmlGameConfigurationRepository.xmlOpening(null,2999,"cx-v1.0.0"));
        assertThrows(RuntimeException.class,()->XmlGameConfigurationRepository.xmlOpening(repo,2999,"stale"));
        assertFalse(XmlGameConfigurationRepository.xmlOpening(null,1001,"mahjong1001-v1.0.0"));
        assertTrue(XmlRoomConfigurationSnapshot.roomVersionSql("h").contains("h.game_id=2999"));
        assertEquals("ROOM_ROUNDS",repo.normalize(game,Map.of()).get("settlementMode"));
        assertEquals(1,repo.normalize(game,Map.of()).get("splitExtensionRoomCards"));
        assertThrows(RuntimeException.class,()->repo.normalize(game,Map.of("splitExtensionRoomCards",0)));
        assertEquals(45,repo.normalize(game,Map.of("cxCycle","PLAYER_TIME:45")).get("playerDurationMinutes"));
        assertEquals(20,repo.normalize(game,Map.of("cxCycle","PLAYER_ROUNDS:20")).get("playerRoundCount"));
        assertThrows(RuntimeException.class,()->repo.normalize(game,Map.of("cxCycle","PLAYER_ROUNDS:60")));
        assertTrue(repo.selects(1001,"mahjong1001-v1.0.0"));
        assertTrue(repo.selects(2001,"chengdu2001-v2.0.0"));
    }

    @Test void originalGroupsProduceDistinctValidatedCycles() throws Exception {
        var defaults=new LinkedHashMap<String,Object>();
        var opening=CxXmlRules.fields(rows("chessAreaRule_2999_chengdu_chexuan.xml"),
                rows("chessRule_5299_5299_chexuan.xml"),defaults);
        assertEquals(30,defaults.get("seatConfirmationSeconds"));
        assertEquals(120,defaults.get("seatRetentionSeconds"));
        assertEquals(true,defaults.get("spectatorEntry"));
        for(Object option:(List<?>)opening.getFirst().get("options")){
            String value=(String)((Map<?,?>)option).get("value");
            var selected=new LinkedHashMap<>(LobbyRoomRuleSchemaValidator.validate(Map.of("fields",opening),
                    Map.of("cxCycle",value,"cxFeatures",List.of("fireproofCard","beatMango")),2999,"cx-v1.0.0"));
            CxXmlRules.normalize(selected);
            assertEquals(value.split(":")[0],selected.get("settlementMode"));
            assertEquals(true,selected.get("fireproofCard"));
            assertEquals(false,selected.get("restMango"));
            assertEquals(2,selected.get("startPlayers"));
            assertEquals(10,selected.get("operationSeconds"));
        }
    }
}
