package com.aoo.bcg.lobby;

import com.aoo.bcg.gamespi.MahjongIdentity;
import com.aoo.bcg.hall.http.HallError;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.Map;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class MahjongPinnedSourceLocalTest {
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="aoo.test.chengduPinnedXml",matches=".+")
    @Test void bothCatalogs(@TempDir Path scratch) throws Exception {
        String original;
        try(var in=getClass().getResourceAsStream("/current-game-identities.tsv")){
            original=new String(in.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);
        }
        var urls=new java.util.ArrayList<java.net.URL>();
        urls.add(scratch.toUri().toURL());
        for(String path:System.getProperty("java.class.path").split(java.io.File.pathSeparator))
            urls.add(Path.of(path).toUri().toURL());
        for(boolean migrated:new boolean[]{false,true}){
            String staged=original.replace("1001\tchengdu1001\tchengdu1001-v1.0.0","1000\tmahjong1000\tmahjong1000-v1.0.0");
            assertNotEquals(original, staged);
            Files.writeString(scratch.resolve("current-game-identities.tsv"),migrated?staged:original);
            try(var loader=new java.net.URLClassLoader(urls.toArray(java.net.URL[]::new),ClassLoader.getPlatformClassLoader())){
                var method=loader.loadClass(getClass().getName()).getDeclaredMethod("checkCatalog",Path.class,boolean.class);
                method.setAccessible(true);
                method.invoke(null,scratch,migrated);
            }
        }
    }
    static void checkCatalog(Path scratch,boolean migrated) throws Exception {
        Path active=Path.of(System.getProperty("aoo.test.chengduPinnedXml")), table=active.resolve("chessGame_1_allgame.xml");
        String workbook=Files.readString(table);
        var old=new MahjongIdentity(1001, "chengdu1001", "chengdu1001-v1.0.0");
        var next=MahjongIdentity.NUMBERED;
        String staged=workbook.replace("gameId=\"1001\"","gameId=\"1000\"")
                .replace("gameCode=\"chengdu1001\"","gameCode=\"mahjong1000\"")
                .replace("playVersion=\"chengdu1001-v1.0.0\"","playVersion=\"mahjong1000-v1.0.0\"")
                .replace("releaseId=\"1003026121001\"","releaseId=\"" + Long.getLong("aoo.test.proposedRelease",910000000001L) + "\"")
                .replace("indexGeneration=\"2026121001\"","indexGeneration=\"" + Long.getLong("aoo.test.proposedGeneration",91000001L) + "\"");
        Path overlay=Files.writeString(scratch.resolve("test-only-unsigned.xml"),staged);
        var json=new ObjectMapper();
        var historical=new XmlGameConfigurationRepository(active,table,json);
        var candidate=new XmlGameConfigurationRepository(active,overlay,json);
        var oldGame=historical.require(old.gameId(),"CN-51-01",old.playVersion(),"3.8.8");
        var newGame=candidate.require(next.gameId(),"CN-51-01",next.playVersion(),"3.8.8");
        assertEquals("0fe74bf0ddc3526fa1d02a80c9e474678807153f8089aab7db15c598422be8e5",oldGame.sourceHash());
        var costs=((Map<?,?>)oldGame.configuration().get("xmlGroupData")).get("roomCardCosts");
        assertEquals(9, ((Map<?,?>)costs).size());
        assertEquals(costs, ((Map<?,?>)newGame.configuration().get("xmlGroupData")).get("roomCardCosts"));
        System.out.println("Identical compiled costs "+costs);
        if (migrated && System.getProperty("aoo.test.chengduExport") != null) {
            var export = Map.of("activationAllowed",false,"testOnly",true,
                "old",Map.of("catalog",oldGame.catalog(),"configuration",oldGame.configuration(),"sourceHash",oldGame.sourceHash()),
                "candidate",Map.of("catalog",newGame.catalog(),"configuration",newGame.configuration(),"sourceHash",newGame.sourceHash()));
            Files.write(Path.of(System.getProperty("aoo.test.chengduExport")),json.writeValueAsBytes(export),
                java.nio.file.StandardOpenOption.CREATE_NEW);
        }
        assertNotEquals(oldGame.sourceHash(), newGame.sourceHash());
        var oldRules=historical.normalize(oldGame,Map.of());
        var newRules=candidate.normalize(newGame,Map.of());
        assertEquals(208,newRules.get("xmlRoomCardKey"));
        assertEquals(oldRules.get("xmlRoomCardCost"),newRules.get("xmlRoomCardCost"));
        assertEquals(oldGame.configuration().get("ui"), replaceSourceHash(newGame,oldGame));
        assertEquals(oldRules.get("referenceRuleSummary"),newRules.get("referenceRuleSummary"));
        assertEquals(next.gameId(), ((Number)((Map<?,?>)newRules.get("mahjongReferenceRules")).get("gameId")).intValue());
        assertFalse(candidate.selects(old.gameId(),old.playVersion()));

        DataSource noDatabase=(DataSource)java.lang.reflect.Proxy.newProxyInstance(
                MahjongPinnedSourceLocalTest.class.getClassLoader(),new Class<?>[]{DataSource.class},(p,m,a)->{
                    throw new AssertionError("draft publication must not acquire a database connection: "+m.getName());
                });
        var lobby=new JdbcLobbyRepository(noDatabase,json,Clock.systemUTC(),new LobbyMembershipAuthorityPort(){
            public Map<String,Object> join(long room,long actor,int seat,String play,String key,String trace,Map<String,Object> admission){throw new AssertionError();}
            public Map<String,Object> leave(long room,long actor,String play,String key,String trace,Map<String,Object> admission){throw new AssertionError();}
        },null,candidate);
        var sqlLobby=new JdbcLobbyRepository(noDatabase,json,Clock.systemUTC(),new LobbyMembershipAuthorityPort(){
            public Map<String,Object> join(long room,long actor,int seat,String play,String key,String trace,Map<String,Object> admission){throw new AssertionError();}
            public Map<String,Object> leave(long room,long actor,String play,String key,String trace,Map<String,Object> admission){throw new AssertionError();}
        },null,null);
        var rejected=migrated?old:next;
        var accepted=migrated?next:old;
        MahjongCreateAdmission.requireCurrent(accepted.gameId(),accepted.playVersion());
        for(var repo:java.util.List.of(lobby, sqlLobby)){
            assertEquals(migrated?"HALL_CHENGDU_1001_RETIRED":"HALL_CHENGDU_1000_NOT_PUBLISHED",
                assertThrows(HallError.class,()->repo.configuration(rejected.gameId(),"CN-51-01",rejected.playVersion(),"3.8.8")).code());
        }
        System.out.println("Catalog admits "+accepted.gameId()+"; XML and SQL reject "+rejected.gameId());
        Files.writeString(overlay, staged.replace("gameCode=\"mahjong1000\"","gameCode=\"jianyang1001\""));
        assertThrows(HallError.class, ()->new XmlGameConfigurationRepository(active,overlay,json));
    }

    private static Map<String,Object> replaceSourceHash(XmlGameConfigurationRepository.Game game,
                                                        XmlGameConfigurationRepository.Game old) {
        var ui=new java.util.LinkedHashMap<String,Object>();
        ((Map<?,?>)game.configuration().get("ui")).forEach((key,value)->ui.put(String.valueOf(key),value));
        ui.put("roomRuleSourceHash",old.sourceHash());
        return ui;
    }
}
