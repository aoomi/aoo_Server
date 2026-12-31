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

    @Test void freshRoomsUseRegionalDefaultsButExplicitSelectionsWin() {
        var repo=new XmlGameConfigurationRepository(xml(),xml().resolve("chessGame_1_allgame.xml"),new ObjectMapper());
        var game=repo.require(2999,"CN-51-01","cx-v1.0.0","3.8.8");
        var fresh=repo.normalize(game,Map.of());
        assertEquals(3,fresh.get("mangoRaise"));
        var enabled=Set.of("restMango","beatMango","everyHandMango","firstRoundCanRest","earthNineKing","fireproofCard");
        var none=repo.normalize(game,Map.of("mangoRaise",0,"cxFeatures",List.of()));
        var selected=repo.normalize(game,Map.of("mangoRaise",4,"cxFeatures",List.of("bigHeadKeepsBase")));
        assertEquals(0,none.get("mangoRaise"));
        assertEquals(4,selected.get("mangoRaise"));
        for(var key:List.of("restMango","beatMango","everyHandMango","firstRoundCanRest","earthNineKing",
                "fireproofCard","eachPlayerMustFollow","bigHeadKeepsBase")){
            assertEquals(enabled.contains(key),fresh.get(key),key);
            assertEquals(false,none.get(key),key);
            assertEquals("bigHeadKeepsBase".equals(key),selected.get(key),key);
        }
        assertEquals(fresh,repo.normalize(game,Map.of()));
    }

    @Test void featureDefaultsUseGroupIdsAndKeepPriorTablesReadable() throws Exception {
        var groups=rows("chessAreaRule_2999_chengdu_chexuan.xml");
        var definitions=rows("chessRule_5299_5299_chexuan.xml");
        var group=groups.get(29990007);
        java.util.function.Supplier<Object> defaults=()->CxXmlRules.fields(groups,definitions,new LinkedHashMap<>())
                .stream().filter(row->"cxFeatures".equals(row.get("key"))).findFirst().orElseThrow().get("defaultValue");
        group.removeAttribute("openDefaultRuleIds");
        assertEquals(List.of(),defaults.get());
        group.setAttribute("defaultIndex","2");
        assertEquals(List.of("fireproofCard"),defaults.get());
        group.setAttribute("openDefaultRuleIds","52992001|52991301");
        assertThrows(IllegalArgumentException.class,defaults::get);
        group.setAttribute("defaultIndex","-1");
        assertEquals(List.of("earthNineKing","bigHeadKeepsBase"),defaults.get());
        for(String invalid:List.of("52991204","52991301|52991301","52991301|","bad")){
            group.setAttribute("openDefaultRuleIds",invalid);
            assertThrows(IllegalArgumentException.class,defaults::get,invalid);
        }
    }

    @Test void newRoomsRequirePositiveScoresAndOpeningAtLeastMango() throws Exception {
        var fields=CxXmlRules.fields(rows("chessAreaRule_2999_chengdu_chexuan.xml"),
                rows("chessRule_5299_5299_chexuan.xml"),new LinkedHashMap<>());
        for(String key:List.of("mangoScore","openingBet")){
            var field=fields.stream().filter(f->key.equals(f.get("key"))).findFirst().orElseThrow();
            assertEquals(1,field.get("min"));
            assertEquals(3,field.get("defaultValue"));
            assertEquals(100000,field.get("max"));
        }
        var repo=new XmlGameConfigurationRepository(xml(),xml().resolve("chessGame_1_allgame.xml"),new ObjectMapper());
        var game=repo.require(2999,"CN-51-01","cx-v1.0.0","3.8.8");
        for(int mango:new int[]{-1,0,1,2,3,99999,100000,100001}){
            for(int opening:new int[]{-1,0,1,2,3,99999,100000,100001}){
                Map<String,Object> values=Map.of("mangoScore",mango,"openingBet",opening);
                if(mango>=1 && opening>=mango && opening<=100000){
                    var result=repo.normalize(game,values);
                    assertEquals(mango,result.get("mangoScore"));
                    assertEquals(opening,result.get("openingBet"));
                }else{
                    assertThrows(com.aoo.bcg.hall.http.HallError.class,()->repo.normalize(game,values),values.toString());
                }
            }
        }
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
