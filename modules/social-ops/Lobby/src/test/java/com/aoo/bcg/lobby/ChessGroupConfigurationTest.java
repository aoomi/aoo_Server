package com.aoo.bcg.lobby;
import com.aoo.bcg.hall.http.HallError;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
final class ChessGroupConfigurationTest {
 private Path config(){Path r=Path.of("").toAbsolutePath();while(r!=null&&!Files.exists(r.resolve("config/xml/chessGame_1_allgame.xml")))r=r.getParent();assertNotNull(r);return r.resolve("config/xml");}
 private XmlGameConfigurationRepository repository(){var p=config();return new XmlGameConfigurationRepository(p,p.resolve("chessGame_1_allgame.xml"),new ObjectMapper());}
 @Test void currentGroupsNormalizeIntoExistingEngineTypesAndRoomCardKey(){
  var xml=repository();for(int id:List.of(1001,2001)){
   var game=xml.require(id,null,"chengdu"+id+"-v1.0.0","3.8.8");var rules=xml.normalize(game,Map.of());
   assertEquals(2,((Number)rules.get(id==1001?"playerNum":"playerCount")).intValue());assertEquals(208,((Number)rules.get("xmlRoomCardKey")).intValue());
   assertEquals(id==1001?4:3,((Number)rules.get("xmlRoomCardCost")).intValue());
   var types=(Map<?,?>)((Map<?,?>)rules.get(id==2001?"_pdkOpeningV1":"chengduReferenceRules")).get("valuesByType");assertTrue(types.containsKey("8"));assertTrue(types.containsKey("10"));
  }
 }
 @Test void chengduMahjongUsesOnlyAuthoredDefaultsWithoutLockingOptionalChoices(){
  var xml=repository();var game=xml.require(1001,null,"chengdu1001-v1.0.0","3.8.8");
  var fields=(List<?>)((Map<?,?>)game.configuration().get("ui")).get("fields");
  Map<String,Map<?,?>> byKey=new HashMap<>();
  for(Object item:fields){var field=(Map<?,?>)item;byKey.put((String)field.get("key"),field);}
  for(var each:Map.of("10000001",2,"10000002",1,"10000003",1,"10000004",1,"10000005",0,
        "10000006",1,"10000007",0,"10000008",1,"10000023",0).entrySet())
    assertEquals(each.getValue(),byKey.get("xmlGroup_"+each.getKey()).get("defaultValue"),each.getKey());
  var optional=byKey.get("xmlGroup_10000011");
  assertEquals(List.of(51005101,51002401,51005602),optional.get("openFixedRuleIds"));
  var normalized=(Map<?,?>)xml.normalize(game,Map.of()).get("chengduReferenceRules");
  var chosen=(List<?>)normalized.get("ruleIds");
  var defaults=List.of(51004401,51002202,51005201,51002301,51003104,51003303,51003601,
          51004001,51003201,51001101,51004701,51004101);
  assertTrue(chosen.containsAll(defaults));
  assertTrue(chosen.contains(51007701));assertFalse(chosen.contains(51007702));
  var toggled=(Map<?,?>)xml.normalize(game,Map.of("xmlGroup_10000011",List.of(3,8,12))).get("chengduReferenceRules");
  assertTrue(Collections.disjoint((List<?>)toggled.get("ruleIds"),defaults));
  var pdk=xml.require(2001,null,"chengdu2001-v1.0.0","3.8.8");
  var pdkRules=(Map<?,?>)xml.normalize(pdk,Map.of()).get("_pdkOpeningV1");
  assertTrue(Collections.disjoint(((Map<?,?>)pdkRules.get("valuesByType")).values().stream().map(row->((Map<?,?>)row).get("ruleId")).toList(),defaults));
 }
 @Test void dingQueIsLockedByConfiguredRoomCountRatherThanSeatCount(){
  var xml=repository();
  var catalog=xml.catalog("ALL","3.8.8").stream().filter(row->"成都麻将".equals(row.get("displayName"))).findFirst().orElseThrow();
  var game=xml.require(((Number)catalog.get("gameId")).longValue(),null,String.valueOf(catalog.get("playVersion")),"3.8.8");
  var schema=(Map<?,?>)game.configuration().get("rules");
  var composition=((List<?>)schema.get("fields")).stream().map(Map.class::cast)
      .filter(field->"xmlGroup_10000002".equals(field.get("key"))).findFirst().orElseThrow();
  var defaults=xml.normalize(game,Map.of());
  assertEquals(List.of(0),((Map<?,?>)((Map<?,?>)((Map<?,?>)defaults.get("chengduReferenceRules"))
      .get("valuesByType")).get("1")).get("array"));
  Set<Integer> players=new HashSet<>(),suits=new HashSet<>();
  for(var raw:(List<?>)composition.get("options")){
   var option=(Map<?,?>)raw;var parameters=(List<?>)option.get("parameters");
   int count=((Number)parameters.get(3)).intValue();
   players.add(((Number)parameters.getFirst()).intValue());suits.add(count);
   var selected=xml.normalize(game,Map.of("xmlGroup_10000002",option.get("value"),"xmlGroup_10000021",2));
   var reference=(Map<?,?>)selected.get("chengduReferenceRules");
   var types=(Map<?,?>)reference.get("valuesByType");
   assertEquals(parameters,((Map<?,?>)types.get("10")).get("array"));
   assertEquals(List.of(count==3?2:0),((Map<?,?>)types.get("1")).get("array"));
   assertTrue(((List<?>)reference.get("ruleIds")).contains(count==3?51001003:51001001));
   assertFalse(((List<?>)reference.get("ruleIds")).contains(count==3?51001001:51001003));
  }
  assertEquals(Set.of(2,3,4),players);assertEquals(Set.of(1,2,3),suits);
 }
 @Test void selfDrawWithoutAdditionAndZeroBasedDefaultsArePreserved(){
  var xml=repository();var game=xml.require(1001,null,"chengdu1001-v1.0.0","3.8.8");var rules=xml.normalize(game,Map.of("xmlGroup_10000006",2));
  var types=(Map<?,?>)((Map<?,?>)rules.get("chengduReferenceRules")).get("valuesByType");assertEquals(List.of(0),((Map<?,?>)types.get("2")).get("array"));
 }
 @Test void bothChengduGamesAdvertiseAndNormalizeTheSameEditableBaseScore(){
  var xml=repository();
  for(int id:List.of(1001,2001)){
   var game=xml.require(id,null,"chengdu"+id+"-v1.0.0","3.8.8");
   assertEquals(RoomBaseScore.input(),((Map<?,?>)game.configuration().get("ui")).get("baseScoreInput"));
   var defaults=xml.normalize(game,Map.of());
   assertEquals(100,defaults.get("baseScore"));
   assertEquals(new BigDecimal("1.00"),defaults.get("baseScoreDisplay"));
   assertEquals(defaults,xml.normalize(game,Map.of("baseScoreDisplay",1)));
   var integer=xml.normalize(game,Map.of("baseScoreDisplay",3));
   assertEquals(300,integer.get("baseScore"));
   assertEquals(new BigDecimal("3.00"),integer.get("baseScoreDisplay"));
   var template=LobbyClubTemplateHttpRoutes.gameplayRules(game.configuration(),Map.of(
       "baseScoreDisplay",new BigDecimal("2.50"),"baseScore",88,"scoreScale",7,"roomName","模板"));
   assertEquals(Map.of("baseScoreDisplay",new BigDecimal("2.50")),template);
   var custom=xml.normalize(game,template);
   assertEquals(250,custom.get("baseScore"));
   assertEquals(new BigDecimal("2.50"),custom.get("baseScoreDisplay"));
   assertEquals(100,custom.get("scoreScale"));
   String projection=id==2001?"_pdkOpeningV1":"chengduReferenceRules";
   assertEquals(defaults.get(projection),custom.get(projection));
   assertEquals(defaults.get("xmlRoomCardKey"),custom.get("xmlRoomCardKey"));
   assertEquals(defaults.get("xmlRoomCardCost"),custom.get("xmlRoomCardCost"));
   assertEquals(Map.of(),LobbyClubTemplateHttpRoutes.gameplayRules(game.configuration(),Map.of("baseScore",5)));
   assertEquals(1,xml.normalize(game,Map.of("baseScoreDisplay",0.01)).get("baseScore"));
   assertEquals(32767,xml.normalize(game,Map.of("baseScoreDisplay",327.67)).get("baseScore"));
   for(Object invalid:List.of(0,-1,new BigDecimal("1.001"),new BigDecimal("327.68"),"2"))
    assertEquals("HALL_RULE_VALUE_INVALID",assertThrows(HallError.class,
      ()->xml.normalize(game,Map.of("baseScoreDisplay",invalid))).code());
   for(var bad:List.of(Map.<String,Object>of("baseScoreDisplay",2.5,"baseScore",250),
                        Map.<String,Object>of("baseScoreDisplay",2.5,"scoreScale",100)))
    assertEquals("HALL_RULE_UNKNOWN_FIELD",assertThrows(HallError.class,()->xml.normalize(game,bad)).code());
  }
 }
 @Test void oldTemplateUsesItsType28ChoiceWhenDisplayInputWasNeverSaved(@org.junit.jupiter.api.io.TempDir Path temp)
         throws Exception{
  try(var paths=Files.list(config())){for(var source:paths.toList())Files.copy(source,temp.resolve(source.getFileName()));}
  var old= temp.resolve("chessAreaRule_1000_chengdu_mahjong.xml");
  Files.writeString(old,Files.readString(old).replace("rule=\"51006701\"", "rule=\"51006701|51006703\""));
  var xml=new XmlGameConfigurationRepository(temp,temp.resolve("chessGame_1_allgame.xml"),new ObjectMapper());
  var game=xml.require(1001,null,"chengdu1001-v1.0.0","3.8.8");
  var legacy=LobbyClubTemplateHttpRoutes.gameplayRules(game.configuration(),Map.of("xmlGroup_10000010",1,"baseScore",9));
  assertEquals(Map.of("xmlGroup_10000010",1),legacy);
  assertEquals(500,xml.normalize(game,legacy).get("baseScore"));
  assertFalse(xml.normalize(game,legacy).containsKey("baseScoreDisplay"));
  assertEquals(100,xml.normalize(game,Map.of("xmlGroup_10000010",1,"baseScoreDisplay",1)).get("baseScore"));
 }
 @Test void hiddenGroupsStayServerSideAndCannotBeForged()throws Exception{
  var temp=Files.createTempDirectory("chess-hidden-");
  try{
   try(var paths=Files.list(config())){for(var source:paths.toList())Files.copy(source,temp.resolve(source.getFileName()));}
   var group=temp.resolve("chessAreaRule_1000_chengdu_mahjong.xml");String s=Files.readString(group);s=s.replace("key=\"10000006\" rule=", "key=\"10000006\" rule=");
   s=s.replace("defaultIndex=\"1\" show=\"1\" text=\"自摸加底", "defaultIndex=\"1\" show=\"0\" text=\"自摸加底");Files.writeString(group,s);
   var xml=new XmlGameConfigurationRepository(temp,temp.resolve("chessGame_1_allgame.xml"),new ObjectMapper());var game=xml.require(1001,null,"chengdu1001-v1.0.0","3.8.8");
   var fields=(List<?>)((Map<?,?>)game.configuration().get("ui")).get("fields");assertTrue(fields.stream().noneMatch(f->"xmlGroup_10000006".equals(((Map<?,?>)f).get("key"))));
   assertThrows(RuntimeException.class,()->xml.normalize(game,Map.of("xmlGroup_10000006",0)));assertNotNull(xml.normalize(game,Map.of()));
  }finally{try(var paths=Files.walk(temp)){for(var p:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(p);}}
 }
}
