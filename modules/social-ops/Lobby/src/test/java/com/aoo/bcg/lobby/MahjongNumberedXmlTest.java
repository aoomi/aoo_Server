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

final class MahjongNumberedXmlTest {
    @Test void localCandidateCompilesWithoutChangingRulesFeesOrPublishing(@TempDir Path scratch) throws Exception {
        Path root=Path.of("").toAbsolutePath();
        while(root!=null&&!Files.exists(root.resolve("config/xml/chessGame_1_allgame.xml")))root=root.getParent();
        assertNotNull(root);
        Path active=root.resolve("config/xml"), table=active.resolve("chessGame_1_allgame.xml");
        String workbook=Files.readString(table);
        var old=new MahjongIdentity(1001, "chengdu1001", "chengdu1001-v1.0.0");
        var next=MahjongIdentity.NUMBERED;
        String staged=workbook.replace("gameId=\"1001\"","gameId=\"1000\"")
                .replace("gameCode=\"chengdu1001\"","gameCode=\"mahjong1000\"")
                .replace("playVersion=\"chengdu1001-v1.0.0\"","playVersion=\"mahjong1000-v1.0.0\"")
                .replace("releaseId=\"1003026121001\"","releaseId=\"910000000001\"")
                .replace("indexGeneration=\"2026121001\"","indexGeneration=\"91000001\"");
        Path overlay=Files.writeString(scratch.resolve("test-only-unsigned.xml"),staged);
        var json=new ObjectMapper();
        var historical=new XmlGameConfigurationRepository(active,table,json);
        var candidate=new XmlGameConfigurationRepository(active,overlay,json);
        var oldGame=historical.require(old.gameId(),"CN-51-01",old.playVersion(),"3.8.8");
        var newGame=candidate.require(next.gameId(),"CN-51-01",next.playVersion(),"3.8.8");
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
                getClass().getClassLoader(),new Class<?>[]{DataSource.class},(p,m,a)->{
                    throw new AssertionError("draft publication must not acquire a database connection: "+m.getName());
                });
        var lobby=new JdbcLobbyRepository(noDatabase,json,Clock.systemUTC(),new LobbyMembershipAuthorityPort(){
            public Map<String,Object> join(long room,long actor,int seat,String play,String key,String trace,Map<String,Object> admission){throw new AssertionError();}
            public Map<String,Object> leave(long room,long actor,String play,String key,String trace,Map<String,Object> admission){throw new AssertionError();}
        },null,candidate);
        assertEquals("HALL_CHENGDU_1000_NOT_PUBLISHED", assertThrows(HallError.class,
                ()->lobby.configuration(next.gameId(),"CN-51-01",next.playVersion(),"3.8.8")).code());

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
