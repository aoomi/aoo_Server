package com.aoo.bcg.lobby;

import com.aoo.bcg.hall.http.HallError;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import static org.junit.jupiter.api.Assertions.*;

@SuppressWarnings("unchecked")
final class SharedOpeningRestrictionsTest {
    static final ObjectMapper JSON=new ObjectMapper();
    static final String FILE="chessRule_5000_all_game.xml";
    static final List<Integer> FIVE=List.of(50008301,50008401,50008501,50008601,50008701);
    @TempDir Path temp;
    private static Path server(){
        for(Path p=Path.of("").toAbsolutePath();p!=null;p=p.getParent())
            if(Files.isRegularFile(p.resolve("config/xml/"+FILE)))return p;
        throw new AssertionError("unknown server root");
    }
    private static List<Map<String,Object>> rows(Map<String,Object> obj,String key){
        return (List<Map<String,Object>>)obj.get(key);
    }
    private static Map<String,Object> other(Map<String,Object> ui){
        var fields=rows(ui,"fields");
        var row=fields.getLast();
        assertEquals("其他",row.get("label"));
        assertEquals("其他",row.get("openTitle"));
        assertEquals(50000083,row.get("openingSharedGroupId"));
        assertEquals(1,fields.stream().filter(f->Objects.equals(f.get("openingSharedGroupId"),50000083)).count());
        for(var prior:fields.subList(0,fields.size()-1))
            assertTrue(((Number)prior.getOrDefault("order",0)).longValue()<((Number)row.get("order")).longValue());
        return row;
    }
    private static Map<String,Object> choice(String value){
        return Map.of("value",value,"label","原名"+value);
    }
    private static Map<String,Object> render(SharedOpeningRuleBook book,Object... fields){
        return book.openingUi(9988L,"future","future-v2",Map.of("fields",List.of(fields)),false);
    }
    private SharedOpeningRuleBook book()throws Exception{
        return XmlGameConfigurationRepository.openingPresentationFrom(server().resolve("config/xml"));
    }
    @Test void independentTrusteeGroupDoesNotSuppressCommonRestrictions()throws Exception{
        String xml=Files.readString(server().resolve("config/xml/"+FILE));
        String reduced=xml.replaceAll("<commonGroup[^>]*key=\"50000083\"[^>]*/>", "");
        assertNotEquals(xml,reduced);
        assertTrue(reduced.contains("50000079"));
        Files.writeString(temp.resolve(FILE),reduced);
        var book=XmlGameConfigurationRepository.openingPresentationFrom(temp);
        var row=other(render(book,Map.of("key","futureField","order",1)));
        assertEquals(FIVE,rows(row,"options").stream().map(o->o.get("openingSharedRuleId")).toList());
    }
    @Test void futureGameAndSameLabelDoNotGainUnsignedValues()throws Exception{
        var local=Map.of("label","其他","key","localBonus","control","checkbox","order",17,
                "options",List.of(Map.of("label","禁言","value","local_silence")));
        var ui=render(book(),local);
        assertEquals(local,rows(ui,"fields").getFirst());
        var row=other(ui);
        assertEquals("openingShared_50000083",row.get("key"));
        assertEquals(true,row.get("disabled"));
        assertFalse(row.containsKey("defaultValue"));
        assertEquals(FIVE,rows(row,"options").stream().map(o->o.get("openingSharedRuleId")).toList());
        assertTrue(rows(row,"options").stream().allMatch(o->Boolean.TRUE.equals(o.get("disabled"))&&o.containsKey("helpText")));
    }
    @Test void authoredFutureOptionAndSignedDefault()throws Exception{
        String xml=Files.readString(server().resolve("config/xml/"+FILE));
        Files.writeString(temp.resolve(FILE),xml.replace("|50008701\"","|50008701|50008801\"")
                .replace("</objects>","<sample sid='50008801' key='50008801' nativeValue='future_rule' memo='新项'/></objects>"));
        var book=XmlGameConfigurationRepository.openingPresentationFrom(temp);
        var original=Map.of("key","roomRestriction","control","checkbox","options",List.of(choice("future_rule"),choice("local")),
                "defaultValue",List.of("future_rule"),"defaultCandidateIndexes",List.of(1));
        var row=other(render(book,original));
        assertEquals(7,rows(row,"options").size());
        assertEquals("future_rule",rows(row,"options").getFirst().get("value"));
        assertEquals(50008801,rows(row,"options").getFirst().get("openingSharedRuleId"));
        assertEquals(original.get("defaultValue"),row.get("defaultValue"));
        assertEquals(original.get("defaultCandidateIndexes"),row.get("defaultCandidateIndexes"));
        var missing=rows(other(render(book)),"options").getLast();
        assertEquals(50008801,missing.get("value"));
        assertEquals(true,missing.get("disabled"));
    }
    @Test void duplicateOrConflictingBindingsFailClosed()throws Exception{
        var book=book();
        var signed=Map.of("key","roomRestriction","control","checkbox","options",List.of(choice("gps_limit")));
        assertThrows(HallError.class,()->render(book,signed,signed));
        assertThrows(HallError.class,()->render(book,Map.of("key","roomRestriction","control","checkbox",
                "options",List.of(Map.of("value","gps_limit","ruleId",50008401)))));
        assertThrows(HallError.class,()->render(book,Map.of("key","roomRestriction","control","checkbox",
                "options",List.of(choice("gps_limit"),choice("gps_limit")))));
        assertThrows(HallError.class,()->render(book,Map.of("key","openingShared_50000083","control","checkbox")));
    }
    @Test void nativeAndSyntheticOptionsRemainDistinct()throws Exception{
        var blocked=Map.of("value","chat_muted","label","禁言","disabled",true,"helpText","旧版本");
        var row=other(render(book(),Map.of("key","roomRestriction","control","checkbox","options",List.of(blocked,choice("timeout_auto_play")))));
        var options=rows(row,"options");
        assertEquals(6,options.size());
        blocked.forEach((k,v)->assertEquals(v,options.getFirst().get(k)));
        assertEquals("timeout_auto_play",options.get(1).get("value"));
        assertEquals(50008501,options.getFirst().get("openingSharedRuleId"));
    }
    @Test void regionalButtonsRemainIndividuallyAddressable()throws Exception{
        var values=List.of("same_ip_blocked","within_100m_blocked","items_forbidden","within_200m_blocked",
                "kick_unready_30s","voice_forbidden","chat_forbidden");
        var input=Map.<String,Object>of("fields",List.of(Map.of("key","roomRestriction","control","checkbox",
            "defaultValue",List.of("same_ip_blocked"),"options",values.stream().map(SharedOpeningRestrictionsTest::choice).toList())));
        var row=other(book().openingUi(2008L,"leping2008","leping2008-v1.0.0",input,false));
        assertEquals(values,rows(row,"options").stream().map(o->o.get("value")).toList());
        for(int i:List.of(1,3))assertEquals(List.of(50008301,50008601),rows(row,"options").get(i).get("openingSharedRuleIds"));
        assertEquals(List.of("same_ip_blocked"),row.get("defaultValue"));
    }
    @Test void authoredXmlKeepsTheirSignedCapabilitiesAndLockedDefaults()throws Exception{
        Path root=server().resolve("config/xml");
        var repo=new XmlGameConfigurationRepository(root,root.resolve("chessGame_1_allgame.xml"),JSON);
        var games=repo.catalog("ALL","3.8.8");
        assertTrue(games.stream().anyMatch(g->((Number)g.get("gameId")).longValue()==1000));
        for(var entry:games){
            long id=((Number)entry.get("gameId")).longValue();
            String play=(String)entry.get("playVersion");
            var game=repo.require(id,(String)entry.get("classificationRegionCode"),play,"3.8.8");
            Map<String,Object> signed=(Map<String,Object>)game.configuration().get("ui");
            var defaults=repo.normalize(game,Map.of());
            if(id==2001 || id==2003){
                // The two signed 5200 validators deliberately do not import commonGroup.
                assertFalse(rows(signed,"fields").stream().anyMatch(f->"xmlGroup_50000083".equals(f.get("key"))));
                var out=other(repo.sharedOpeningRules().openingUi(id,entry.get("gameCode"),play,signed,true));
                assertEquals("openingShared_50000083",out.get("key"));
                assertEquals(false,out.get("disabled"));
                assertEquals(FIVE,rows(out,"options").stream().map(o->o.get("openingSharedRuleId")).toList());
                for(var raw:rows(out,"options")){
                    assertEquals(false,raw.get("disabled"));
                    var locked=repo.normalize(game,Map.of("openingShared_50000083",List.of(raw.get("value"))));
                    assertEquals(Map.of("ids",List.of(raw.get("value")),"meters",300),locked.get("_openingRestrictionV1"));
                    assertThrows(HallError.class,()->repo.normalize(game,Map.of("openingShared_50000083",List.of(raw.get("value"),raw.get("value")))));
                    assertThrows(HallError.class,()->repo.normalize(game,Map.of("_openingRestrictionV1",locked.get("_openingRestrictionV1"))));
                }
                assertEquals(defaults,repo.normalize(game,Map.of()));
                continue;
            }
            var original=rows(signed,"fields").stream().filter(f->"xmlGroup_50000083".equals(f.get("key"))).findFirst().orElseThrow();
            var ui=repo.sharedOpeningRules().openingUi(id,entry.get("gameCode"),play,signed,true);
            var target=other(ui);
            assertEquals(original.get("key"),target.get("key"));
            assertEquals(original.get("defaultValue"),target.get("defaultValue"));
            assertEquals(FIVE,rows(target,"options").stream().map(o->o.get("ruleId")).toList());
            for(int i=0;i<FIVE.size();i++){
                var signedOption=rows(original,"options").get(i);
                var displayed=rows(target,"options").get(i);
                signedOption.forEach((k,v)->assertEquals(v,displayed.get(k)));
                var request=Map.<String,Object>of("xmlGroup_50000083",List.of(displayed.get("value")));
                if(Boolean.TRUE.equals(signedOption.get("disabled")))assertThrows(HallError.class,()->repo.normalize(game,request));
                else assertDoesNotThrow(()->repo.normalize(game,request));
            }
            assertEquals(defaults,repo.normalize(game,Map.of()));
        }
    }
    @Test @EnabledIfSystemProperty(named="opening.release",matches=".+")
    void archivedMenus()throws Exception{
        Path base=Path.of(System.getProperty("opening.release"));
        Path root=base.resolve("config/xml");
        var repo=new XmlGameConfigurationRepository(root,root.resolve("chessGame_1_allgame.xml"),JSON);
        Map<String,Object> schema=JSON.readValue(server().resolve("database/bootstrap/manifest.json").toFile(),Map.class);
        Map<String,Object> edition=JSON.readValue(base.resolve("runtime-metadata-canonical-manifest.json").toFile(),Map.class);
        var list=rows(edition,"rows");
        Set<Long> seen=new HashSet<>();
        int unsigned=0;
        for(var item:list){
            long id=((Number)item.get("gameId")).longValue();
            assertTrue(seen.add(id));
            String version=(String)item.get("playVersion");
            boolean xml=repo.selects(id,version);
            Map<String,Object> ui;
            if(xml){
                var game=repo.require(id,(String)item.get("regionCode"),version,"3.8.8");
                ui=(Map<String,Object>)game.configuration().get("ui");
                var before=repo.normalize(game,Map.of());
                if(id==3000L){
                    var actual=repo.normalize(game,Map.of("xmlGroup_30000009",List.of(2,4)));
                    assertEquals(false,actual.get("textChatEnabled"));
                    assertEquals(false,actual.get("interactionEnabled"));
                }
                assertEquals(before,repo.normalize(game,Map.of()));
            }else{
                var matches=rows(schema,"publications").stream().map(p->(Map<String,Object>)p.get("uiSchema"))
                    .filter(u->Objects.equals(u.get("gameId"),item.get("gameId")) &&
                            Objects.equals(u.get("roomRuleSourceHash"),item.get("sourceHash"))).toList();
                assertEquals(1,matches.size());
                ui=matches.getFirst();
            }
            var bytes=JSON.writeValueAsBytes(ui);
            var result=repo.sharedOpeningRules().openingUi(id,item.get("gameCode"),version,ui,xml);
            assertArrayEquals(bytes,JSON.writeValueAsBytes(ui));
            var row=other(result);
            var projected=rows(row,"options");
            var source=rows(ui,"fields").stream().filter(f->f.get("key").equals(row.get("key"))).findFirst();
            if(source.isPresent()){
                var original=source.get();
                for(String key:List.of("defaultValue","defaultCandidateIndexes","defaultIndex","disabled","control"))
                    assertEquals(original.get(key),row.get(key));
                var options=rows(original,"options");
                for(int i=0;i<options.size();i++){
                    var actual=projected.get(i);
                    options.get(i).forEach((k,v)->assertEquals(v,actual.get(k)));
                }
                assertTrue(projected.subList(options.size(),projected.size()).stream().allMatch(o->Boolean.FALSE.equals(o.get("disabled"))
                        &&Boolean.TRUE.equals(o.get("openingCommonInput"))));
            }else{
                unsigned++;
                assertTrue(Set.of(5L,9L,2999L,1000L,2001L,2003L).contains(id));
                assertEquals(false,row.get("disabled"));
                assertTrue(projected.stream().allMatch(o->Boolean.FALSE.equals(o.get("disabled"))
                        &&Boolean.TRUE.equals(o.get("openingCommonInput"))));
                assertFalse(row.containsKey("defaultValue"));
            }
            Set<Object> all=new HashSet<>();
            for(var option:projected){
                if(option.containsKey("openingSharedRuleId"))assertTrue(all.add(option.get("openingSharedRuleId")));
                if(option.get("openingSharedRuleIds") instanceof List<?> ids)all.addAll(ids);
            }
            assertEquals(new HashSet<>(FIVE),all);
            System.out.printf("game=%s key=%s choices=%s disabled=%s%n",id,row.get("key"),projected.size(),row.get("disabled"));
        }
        assertEquals(33,seen.size());
        assertEquals(6,unsigned);
    }
}
