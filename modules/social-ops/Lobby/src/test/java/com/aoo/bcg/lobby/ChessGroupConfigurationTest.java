package com.aoo.bcg.lobby;
import com.fasterxml.jackson.databind.ObjectMapper;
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
   var types=(Map<?,?>)((Map<?,?>)rules.get("chengduReferenceRules")).get("valuesByType");assertTrue(types.containsKey("8"));assertTrue(types.containsKey("10"));
  }
 }
 @Test void selfDrawWithoutAdditionAndZeroBasedDefaultsArePreserved(){
  var xml=repository();var game=xml.require(1001,null,"chengdu1001-v1.0.0","3.8.8");var rules=xml.normalize(game,Map.of("xmlGroup_10000006",2));
  var types=(Map<?,?>)((Map<?,?>)rules.get("chengduReferenceRules")).get("valuesByType");assertEquals(List.of(0),((Map<?,?>)types.get("2")).get("array"));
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
