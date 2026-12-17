package com.aoo.bcg.lobby;

import com.aoo.bcg.hall.http.HallError;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ChengduReferenceConfigurationTest {
    private XmlGameConfigurationRepository repository()throws Exception{
        Path root=Path.of("").toAbsolutePath();while(root!=null&&!Files.exists(root.resolve("config/xml/chessGame_1_allgame.xml")))root=root.getParent();assertNotNull(root);
        Path config=root.resolve("config/xml");return new XmlGameConfigurationRepository(config,config.resolve("chessGame_1_allgame.xml"),new ObjectMapper());
    }
    @SuppressWarnings("unchecked") private List<Integer> parameters(Map<String,Object> normalized,int type){
        Map<?,?> snapshot=(Map<?,?>)normalized.get(normalized.containsKey("_pdkOpeningV1")?"_pdkOpeningV1":"chengduReferenceRules");Map<?,?> rows=(Map<?,?>)snapshot.get("valuesByType");return (List<Integer>)((Map<?,?>)rows.get(String.valueOf(type))).get("array");
    }
    @Test void referenceDefaultsCombineClientSelectionsAndServerFixedRules()throws Exception{
        var repository=repository();var pdk=repository.require(2001,null,"chengdu2001-v1.0.0","3.8.8");
        var defaults=repository.normalize(pdk,Map.of());
        assertEquals(List.of(2,16,52009004,52001404,52006904),parameters(defaults,10));
        assertEquals(List.of(2,10),parameters(defaults,160));
        assertEquals(List.of(1),parameters(defaults,154));assertEquals(List.of(1),parameters(defaults,182));
        assertEquals(100,defaults.get("baseScore"));assertEquals(100,defaults.get("scoreScale"));
        var mj=repository.require(1001,null,"chengdu1001-v1.0.0","3.8.8");var mahjong=repository.normalize(mj,Map.of());
        assertEquals(List.of(4,13,30000045,2),parameters(mahjong,10));
        assertEquals(List.of(4),parameters(mahjong,7));assertEquals(List.of(2),parameters(mahjong,2));
        assertEquals(List.of(1),parameters(mahjong,1));assertEquals(List.of(3,0),parameters(mahjong,3));
    }
    @Test void noSelfDrawBonusIsPreservedInsteadOfFallingBackToAddFan()throws Exception{
        var repository=repository();var mj=repository.require(1001,null,"chengdu1001-v1.0.0","3.8.8");
        assertEquals(List.of(0),parameters(repository.normalize(mj,Map.of("referenceSelfDraw",0)),2));
        assertEquals(List.of(1),parameters(repository.normalize(mj,Map.of("referenceSelfDraw",1)),2));
        assertEquals(List.of(2),parameters(repository.normalize(mj,Map.of("referenceSelfDraw",2)),2));
    }
    @Test void combinationsAndFractionalBaseAreValidated()throws Exception{
        var repository=repository();var pdk=repository.require(2001,null,"chengdu2001-v1.0.0","3.8.8");
        assertThrows(HallError.class,()->repository.normalize(pdk,Map.of("playerCount",3,"cutPoker",true)));
        assertEquals(List.of(3,16,52009004,52001404,52006904),parameters(repository.normalize(pdk,Map.of("xmlGroup_20000002",1)),10));
        assertEquals(125,repository.normalize(pdk,Map.of("baseScoreDisplay",1.25)).get("baseScore"));
        var mj=repository.require(1001,null,"chengdu1001-v1.0.0","3.8.8");
        assertThrows(HallError.class,()->repository.normalize(mj,Map.of("playerNum",4,"suitCount",1,"cardsPerPlayer",13)));
        assertEquals(List.of(2),parameters(repository.normalize(mj,Map.of("suitCount",3)),1));
    }
}
