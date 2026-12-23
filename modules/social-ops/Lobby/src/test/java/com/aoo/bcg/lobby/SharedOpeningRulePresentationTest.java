package com.aoo.bcg.lobby;

import com.aoo.bcg.hall.http.HallError;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.xml.parsers.DocumentBuilderFactory;
import java.nio.file.*;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

final class SharedOpeningRulePresentationTest {
    private static final String SHARED="chessRule_5000_all_game.xml";
    private static final List<Integer> PUBLIC_IDS=List.of(50008301,50008401,50008501,50008601,50008701);
    @TempDir Path scratch;

    @Test void migratedGamesKeepSignedRulesAndIndicesButShow5000Last()throws Exception{
        Path root=configurationRoot();
        var repo=new XmlGameConfigurationRepository(root,root.resolve("chessGame_1_allgame.xml"),new ObjectMapper());
        for(var game:Map.of(1001L,"chengdu1001-v1.0.0").entrySet()){
            var original=repo.require(game.getKey(),"CN-51-01",game.getValue(),"3.8.8");
            var config=original.configuration();
            var signedUi=map(config.get("ui"));
            var signedRules=map(config.get("rules"));
            var before=repo.normalize(original,Map.of());
            var projected=repo.sharedOpeningRules().openingUi(game.getKey(),signedUi,true);
            var fields=rows(projected,"fields");
            var row=fields.getLast();
            assertEquals("xmlGroup_50000083",row.get("key"));
            assertEquals("公共选项",row.get("label"));
            assertEquals(PUBLIC_IDS,rows(row,"options").stream().map(o->o.get("ruleId")).toList());
            assertEquals(List.of(0,1,2,3,4),rows(row,"options").stream().map(o->o.get("value")).toList());
            assertEquals(List.of(true,true,false,true,false),rows(row,"options").stream()
                    .map(o->Boolean.TRUE.equals(o.get("disabled"))).toList());
            assertEquals(rows(signedUi,"fields").stream().filter(f->!"xmlGroup_50000083".equals(f.get("key"))).toList(),
                    fields.subList(0,fields.size()-1));
            assertEquals(original.sourceHash(),projected.get("roomRuleSourceHash"));
            assertSame(signedRules,config.get("rules"));
            assertEquals(before,repo.normalize(original,Map.of()));
            assertThrows(HallError.class,()->repo.normalize(original,Map.of("xmlGroup_50000083",List.of(0))));
            var selected=repo.normalize(original,Map.of("xmlGroup_50000083",List.of(2,4)));
            assertEquals(false,selected.get("textChatEnabled"));
            assertEquals(false,selected.get("interactionEnabled"));
            assertEquals(before.get("payerMode"),selected.get("payerMode"));
            assertEquals(before.get("xmlRoomCardCost"),selected.get("xmlRoomCardCost"));
        }
    }

    @Test void futurePublishedGameAutomaticallyInheritsDisabledChoicesInXmlOrder(){
        // New registered ID using the ordinary published database configuration;
        // its signed regional schema does not need to repeat any 5000 data.
        long gameId=9876;
        var book=XmlGameConfigurationRepository.openingPresentationFrom(configurationRoot());
        var region=Map.<String,Object>of("key","roomRestriction","control","checkbox","order",11,
                "options",List.of(Map.of("value","old_region_restriction","label","本地独有规则")));
        var ui=Map.<String,Object>of("fields",List.of(region),"roomRuleSourceHash","pinned-schema");
        var added=book.openingUi(gameId,ui,false);
        assertEquals(region,rows(added,"fields").getFirst());
        assertEquals("pinned-schema",added.get("roomRuleSourceHash"));
        var row=rows(added,"fields").getLast();
        assertEquals("openingShared_50000083",row.get("key"));
        assertEquals(true,row.get("disabled"));
        assertFalse(row.containsKey("defaultValue"));
        assertEquals(PUBLIC_IDS,rows(row,"options").stream().map(o->o.get("value")).toList());
        assertEquals(List.of("定位未接通","真实IP未接通","玩法未接通","提醒未接通","玩法未接通"),
                rows(row,"options").stream().map(o->o.get("helpText")).toList());
        assertTrue(rows(row,"options").stream().allMatch(o->Boolean.TRUE.equals(o.get("disabled"))));
        assertEquals(1,rows(ui,"fields").size()); // immutable signed schema remains intact
    }

    @Test void newOptionInOnly5000IsShownWithoutCodeOrSignedIndexRewrite()throws Exception{
        Path actual=configurationRoot();
        var repo=new XmlGameConfigurationRepository(actual,actual.resolve("chessGame_1_allgame.xml"),new ObjectMapper());
        var game=repo.require(1001L,"CN-51-01","chengdu1001-v1.0.0","3.8.8");
        var original=map(game.configuration().get("ui"));
        var book=XmlGameConfigurationRepository.openingPresentationFrom(fixtureWithExtraChoice());
        var row=rows(book.openingUi(1001L,original,true),"fields").getLast();
        assertEquals("xmlGroup_50000083",row.get("key"));
        var choices=rows(row,"options");
        assertEquals(List.of(0,1,2,3,4,50008801),choices.stream().map(o->o.get("value")).toList());
        assertEquals(false,Boolean.TRUE.equals(choices.get(2).get("disabled")));
        assertEquals(true,choices.getLast().get("disabled"));
        assertEquals("新增测试限制（测试能力未接通）",choices.getLast().get("label"));
        assertEquals(game.sourceHash(),book.openingUi(1001L,original,true).get("roomRuleSourceHash"));
        assertThrows(HallError.class,()->repo.normalize(game,Map.of("xmlGroup_50000083",List.of(50008801))));
        var future=rows(book.openingUi(9876,original,false),"fields").getLast();
        assertEquals("新增测试限制（测试能力未接通）",rows(future,"options").getLast().get("label"));
    }

    @Test void aNewCapabilityOnlyEnablesThePublishedNativeChoice()throws Exception{
        var book=XmlGameConfigurationRepository.openingPresentationFrom(fixtureWithExtraChoice());
        var registered=DocumentBuilderFactory.newInstance().newDocumentBuilder().newDocument().createElement("game");
        registered.setAttribute("gameId","9876");
        registered.setAttribute("roomSyntheticRestriction","true");
        var available=book.nativeFields(registered,new HashSet<>(),new ArrayList<>(),6);
        var nativeRule=rows(book.openingUi(9876,Map.of("fields",available),true),"fields").getLast();
        assertEquals("roomRestriction",nativeRule.get("key"));
        assertEquals("synthetic_restriction",rows(nativeRule,"options").getLast().get("value"));
        assertFalse(Boolean.TRUE.equals(rows(nativeRule,"options").getLast().get("disabled")));
        assertTrue(rows(nativeRule,"options").subList(0,5).stream().allMatch(o->Boolean.TRUE.equals(o.get("disabled"))));
        assertEquals(List.of(),nativeRule.get("defaultValue"));
    }

    @Test void unifiedSmallSettlementKeepsPublishedChoicesAndLegacyDefaults() throws Exception {
        Path root=configurationRoot();
        var repo=new XmlGameConfigurationRepository(root,root.resolve("chessGame_1_allgame.xml"),new ObjectMapper());
        for (var info : Map.of(1001L,List.of(10000023,51007701,51007702,0),2001L,List.of(20000009,52007701,52007702,1)).entrySet()) {
            long gameId=info.getKey();var expected=info.getValue();int group=expected.getFirst();
            var game=repo.require(gameId,"CN-51-01","chengdu"+gameId+"-v1.0.0","3.8.8");
            var fields=rows(map(game.configuration().get("rules")),"fields");
            var mode=fields.stream().filter(f->f.get("key").equals("xmlGroup_"+group)).findFirst().orElseThrow();
            assertEquals(expected.get(3),mode.get("defaultValue"));
            assertEquals(expected.subList(1,3),rows(mode,"options").stream().map(o->o.get("ruleId")).toList());
            for (int idx=0; idx<=1; idx++) {
                var locked=repo.normalize(game,Map.of("xmlGroup_"+group,idx));
                var reference=map(locked.get(gameId==2001?"_pdkOpeningV1":"mahjongReferenceRules"));
                assertEquals(List.of(idx),map(map(reference.get("valuesByType")).get("64")).get("array"));
            }
            var defaults=repo.normalize(game,Map.of());
            var reference=map(defaults.get(gameId==2001?"_pdkOpeningV1":"mahjongReferenceRules"));
            assertEquals(List.of(expected.get(3)),map(map(reference.get("valuesByType")).get("64")).get("array"));
            String baseline=System.getProperty("aoo.previous.opening.rules");
            if (gameId!=2001 && baseline!=null) {
                Path old=Path.of(baseline);
                var legacyRepo=new XmlGameConfigurationRepository(old,old.resolve("chessGame_1_allgame.xml"),new ObjectMapper());
                var original=legacyRepo.require(gameId,"CN-51-01",game.playVersion(),"3.8.8");
                assertEquals(original.sourceHash(),game.sourceHash(),"same signed XML projection");
                assertEquals(legacyRepo.normalize(original,Map.of()),defaults,"no locked option/fee/score drift");
            }
        }
        var shared=repo.sharedOpeningRules();
        var unregistered=DocumentBuilderFactory.newInstance().newDocumentBuilder().newDocument().createElement("game");
        unregistered.setAttribute("gameId","2998");
        assertTrue(shared.nativeFields(unregistered,new HashSet<>(),new ArrayList<>(),0).stream()
                .noneMatch(field->field.get("key").equals("settlementPresentation")));
        unregistered.setAttribute("roomSettlementPresentation","true");
        var supported=shared.nativeFields(unregistered,new HashSet<>(),new ArrayList<>(),0).stream()
                .filter(field->field.get("key").equals("settlementPresentation")).findFirst().orElseThrow();
        assertEquals("FLOATING",supported.get("defaultValue"));
        assertEquals(List.of("FLOATING","POPUP"),rows(supported,"options").stream().map(o->o.get("value")).toList());
    }

    private Path fixtureWithExtraChoice()throws Exception{
        var xml=Files.readString(configurationRoot().resolve(SHARED));
        assertTrue(xml.contains("|50008701\""));
        Files.writeString(scratch.resolve(SHARED),xml.replace("|50008701\"","|50008701|50008801\"")
                .replace("</objects>","""
                  <sample sid="50008801" key="50008801" type="8800" array="0" memo="新增测试限制" runtimeType="88"
                    nativeValue="synthetic_restriction" openingCapability="roomSyntheticRestriction" unavailableReason="测试能力未接通"/>
                </objects>
                """));
        return scratch;
    }

    private static Path configurationRoot(){
        for(Path p=Path.of("").toAbsolutePath();p!=null;p=p.getParent()){
            Path root=p.resolve("config/xml");
            if(Files.isRegularFile(root.resolve(SHARED)))return root;
        }
        throw new IllegalStateException("5000 config not found");
    }
    @SuppressWarnings("unchecked")
    private static Map<String,Object> map(Object value){return (Map<String,Object>)value;}
    @SuppressWarnings("unchecked")
    private static List<Map<String,Object>> rows(Map<String,Object> value,String key){return (List<Map<String,Object>>)value.get(key);}
}
