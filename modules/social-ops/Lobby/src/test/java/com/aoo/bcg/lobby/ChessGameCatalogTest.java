package com.aoo.bcg.lobby;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import static org.junit.jupiter.api.Assertions.*;

class ChessGameCatalogTest {
    @TempDir Path directory;
    private String game(int key,long id,int sort,String active) {
        return """
            <sample sid="%d" key="%d" area="1" type="%d" isActive="%s" sort="%d" enabled="false"
              gameId="%d" gameCode="game%d" displayName="XML游戏%d" categoryCode="POKER" familyCode="poker:test"
              playVersion="test-v1" classificationRegionCode="CN-51-01" classificationName="成都"
              regionType="CITY" regionScope="CITY" sourceModule="poker" compatibilityFloor="3.8.8"
              releaseId="%d" indexGeneration="%d" snapshotSchemaVersion="room-snapshot-v1"
              cardCodecVersion="card-v3" eventInterpreterVersion="events-v4" protocolVersion="protocol-v2"/>
            """.formatted(key,key,key-10000,active,sort,id,id,id,id+100,id+1000);
    }
    private ChessGameCatalog load(String records)throws Exception {
        Path file=directory.resolve("chessGame_1_allgame.xml");
        Files.writeString(file,"<objects>"+records+"</objects>");
        return new ChessGameCatalog(file);
    }
    @Test void isActiveOverridesLegacyEnabledAndSortControlsOrder()throws Exception {
        var catalog=load(game(10001,1001,2,"1")+game(10005,2001,1,"1"));
        assertEquals(2,catalog.catalog("ALL","3.8.8").size());
        assertEquals(2001L,catalog.catalog("ALL","3.8.8").getFirst().get("gameId"));
        assertEquals("XML游戏2001",catalog.catalog("ALL","3.8.8").getFirst().get("displayName"));
    }
    @Test void inactiveRowsDoNotNeedModernFieldsAndNoActiveRowsIsValid()throws Exception {
        var catalog=load("<sample sid=\"10001\" key=\"10001\" isActive=\"0\"/>");
        assertTrue(catalog.catalog("ALL","3.8.8").isEmpty());assertEquals(1,catalog.filters("3.8.8").size());
    }
    @Test void everyActiveGameIsIncludedWithoutAHardcodedTwoGameLimit()throws Exception {
        assertEquals(3,load(game(10001,1001,1,"1")+game(10005,2001,2,"1")+game(10006,3001,3,"1")).catalog("ALL","3.8.8").size());
    }
    @Test void regionAndClientCompatibilityRemainEnforced()throws Exception {
        var catalog=load(game(10001,1001,1,"1"));
        assertEquals(1,catalog.catalog("CN-51","3.8.8").size());
        assertTrue(catalog.catalog("CN-11","3.8.8").isEmpty());assertTrue(catalog.catalog("ALL","3.8.7").isEmpty());
        assertEquals("成都",catalog.filters("3.8.8").get(1).get("displayName"));
    }
    @Test void duplicateAndMissingActiveFieldsFail()throws Exception {
        assertThrows(IllegalStateException.class,()->load(game(10001,1001,1,"1")+game(10001,2001,2,"1")));
        assertThrows(IllegalStateException.class,()->load("<sample sid=\"1\" key=\"10001\" isActive=\"1\"/>"));
        assertThrows(IllegalStateException.class,()->load(game(10001,1001,1,"2")));
    }
    private String splitMahjong(int id,int seats,String active) {
        return game(10001,id,2,active)
                .replace("<sample sid=\"10001\" key=\"10001\"", "<game sid=\""+(id+20)
                        +"\" legacyKey=\"10001\" ruleTable=\""+id+"\" roomCardTable=\"6000\" fixedPlayers=\""
                        +seats+"\" format=\"chess-groups-v1\"")
                .replace("gameCode=\"game"+id+"\"", "gameCode=\"mahjong"+id+"\"")
                .replace("categoryCode=\"POKER\"", "categoryCode=\"MAHJONG\"")
                .replace("poker:test", "mahjong:xue-zhan")
                .replace("test-v1", "mahjong"+id+"-v1.0.0");
    }
    @Test void activeSplitGamesShareLegacyKeyWithoutDisappearingFromCatalog()throws Exception {
        var catalog=load(game(10001,1000,1,"1")+splitMahjong(1001,3,"1")+splitMahjong(1002,2,"1"));
        assertEquals(java.util.List.of(1000L,1001L,1002L),catalog.catalog("ALL","3.8.8").stream()
                .map(row->row.get("gameId")).toList());
        assertEquals(2,catalog.catalog("CN-51-01","3.8.8").stream().filter(row->"MAHJONG".equals(row.get("categoryCode"))).count());
        assertEquals(1,load(game(10001,1000,1,"1")+splitMahjong(1001,3,"0")).catalog("ALL","3.8.8").size());
        assertThrows(IllegalStateException.class,()->load(game(10001,1000,1,"1")+splitMahjong(1001,2,"1")));
    }
    @Test void configuredCatalogUsesSameDirectoryAsTableStartup()throws Exception {
        load(game(10001,1001,1,"1"));String before=System.getProperty("aoo.config.xml.dir");
        try{System.setProperty("aoo.config.xml.dir",directory.toString());
            assertEquals(1,ChessGameCatalog.configured().catalog("ALL","3.8.8").size());
            Files.delete(directory.resolve("chessGame_1_allgame.xml"));assertNull(ChessGameCatalog.configured());
        }finally{if(before==null)System.clearProperty("aoo.config.xml.dir");else System.setProperty("aoo.config.xml.dir",before);}
    }
    @Test void externalEntitiesAreRejected()throws Exception {
        Path file=directory.resolve("evil.xml");Files.writeString(file,"<!DOCTYPE objects [<!ENTITY x SYSTEM 'file:///etc/passwd'>]><objects>&x;</objects>");
        assertThrows(IllegalStateException.class,()->new ChessGameCatalog(file));
    }
}
