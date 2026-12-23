package com.aoo.bcg.lobby;
import java.nio.file.Path;
import java.util.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.aoo.bcg.gamespi.MahjongIdentity;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class SharedTrusteeAndExchangeOpeningTest {
  final Path root=findConfig();
  static Path findConfig() {
    String explicit=System.getProperty("xml.config");
    if(explicit!=null)return Path.of(explicit);
    for(Path cwd=Path.of("").toAbsolutePath();cwd!=null;cwd=cwd.getParent()) {
      Path candidate=cwd.resolve("config/xml");
      if(java.nio.file.Files.isRegularFile(candidate.resolve("chessGame_1_allgame.xml")))return candidate;
    }
    throw new IllegalStateException("project config/xml not found");
  }
  final XmlGameConfigurationRepository repo=new XmlGameConfigurationRepository(root,root.resolve("chessGame_1_allgame.xml"),new ObjectMapper());
  @SuppressWarnings("unchecked") static Map<String,Object> map(Object t){return (Map<String,Object>)t;}
  @SuppressWarnings("unchecked") static List<Map<String,Object>> rows(Map<String,Object> src,String key){return (List<Map<String,Object>>)src.get(key);}
  static List<Map<String,Object>> fields(XmlGameConfigurationRepository.Game g){return rows(map(g.configuration().get("ui")),"fields");}
  static Map<String,Object> field(XmlGameConfigurationRepository.Game g,String id){return fields(g).stream().filter(x->id.equals(x.get("key"))).findFirst().orElseThrow();}
  @Test void opensExactlyOneCommonTrusteeWithOriginalThresholdAndOffDefault(){
    Object[][] cases={{1000,"mahjong1000-v2.0.0","xmlGroup_10000026",3,51007902},{2001,"chengdu2001-v2.0.0","xmlGroup_20000028",5,52007901},
        {2003,"liangshan2003-v1.0.0","xmlGroup_20010028",3,52007903}};
    for(var c:cases) {
      var g=repo.require((int)c[0],null,(String)c[1],"3.8.8");
      List<Map<String,Object>> rows=fields(g).stream().filter(x->rows(x,"options").stream().anyMatch(o->Integer.valueOf(71).equals(o.get("runtimeType")))).toList();
      assertEquals(1,rows.size());
      var row=rows.getFirst();
      assertEquals(c[2],row.get("key"));assertEquals("超时托管",row.get("openTitle"));
      assertEquals(List.of(),row.get("defaultValue"));assertEquals(c[4],row.get("openOptInRuleId"));
      var before=repo.normalize(g,Map.of()); assertEquals(-1,before.get("hostingMissThreshold"));
      var after=repo.normalize(g,Map.of((String)c[2],List.of(0)));
      assertEquals(c[3],after.get("hostingMissThreshold"));
      assertEquals(before.get("xmlRoomCardCost"),after.get("xmlRoomCardCost"));
    }
  }
  @Test void newExchangeRadioTakesPrecedenceOverHistoricalCheckboxWithoutMovingItsSlot(){
    var g=repo.require(1000,null,"mahjong1000-v2.0.0","3.8.8");
    var row=field(g,"xmlGroup_10000030");
    assertEquals("换三张",row.get("openTitle"));assertEquals(0,row.get("defaultValue"));
    assertEquals(List.of("同花色","随便换"),rows(row,"options").stream().map(o->o.get("label")).toList());
    var old=rows(field(g,"xmlGroup_10000011"),"options").stream().filter(o->o.get("ruleId").equals(51001101)).findFirst().orElseThrow();
    assertEquals(11,old.get("value"));
    for(int n=0;n<2;n++){
      var result=repo.normalize(g,Map.of("xmlGroup_10000030",n,"xmlGroup_10000011",List.of(11)));
      var locked=map(MahjongIdentity.referenceRules(result));
      assertEquals(List.of(3,n),map(map(locked.get("valuesByType")).get("3")).get("array"));
      var ids=(List<?>)locked.get("ruleIds");
      assertEquals(1,ids.stream().filter(i->i.equals(51001101)||i.equals(51001102)).count());
    }
    assertThrows(Exception.class,()->repo.normalize(g,Map.of("xmlGroup_10000030",List.of(0,1))));
  }
}
