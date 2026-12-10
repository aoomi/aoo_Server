package com.aoo.bcg.bootstrap;

import com.aoo.bcg.lobby.XmlGameConfigurationRepository;
import com.aoo.bcg.lobby.XmlRoomConfigurationSnapshot;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class XmlRoomConfigurationCompatibilityTest {
    @Test void xmlSelectionsReachBothRealGameProviders()throws Exception{
        Path root=Path.of("").toAbsolutePath();while(root!=null&&!Files.exists(root.resolve("config/xml/chessGame_5.xml")))root=root.getParent();assertNotNull(root);
        var xml=new XmlGameConfigurationRepository(root.resolve("config/xml"),root.resolve("config/xml/chessGame_5.xml"),new ObjectMapper());
        var pdk=xml.require(2001,null,"chengdu2001-v1.0.0","3.8.8");
        var pd=new com.aoo.bcg.gamespi.GameDescriptor(2001,"chengdu2001","成都跑得快",com.aoo.bcg.gamespi.GameCategory.POKER,"poker:pao-de-kuai",com.aoo.bcg.gamespi.RegionScope.CITY,"sichuan","chengdu",pdk.playVersion());
        var provider=com.aoo.bcg.poker.PokerFamilyProviderFactories.providerFor(pd).orElseThrow();
        var referenceDefaults=provider.roomFactory().create(new com.aoo.bcg.gamespi.RoomCreationContext(100000,7,xml.normalize(pdk,Map.of()))).requireAuthoritativeSession();
        var defaultOptions=(Map<?,?>)referenceDefaults.authoritativeState().get("pdkRuleOptions");
        assertEquals(40,((java.util.List<?>)defaultOptions.get("deckCards")).size());
        assertEquals("CHENGDU_REFERENCE_EFFECTIVE_BOMBS",defaultOptions.get("bombScoreMode"));
        assertEquals(false,defaultOptions.get("mustBeatWhenPossible"));
        assertEquals(100,referenceDefaults.viewFor(7).get("scoreScale"));
        for(int players:java.util.List.of(2,3)){
            var rules=xml.normalize(pdk,Map.of("playerCount",players,"cutPoker",false,"roundCount",12,"operationTimeoutSeconds",20));
            var session=provider.roomFactory().create(new com.aoo.bcg.gamespi.RoomCreationContext(100001+players,7,rules)).requireAuthoritativeSession();
            var state=session.authoritativeState();assertEquals(players,state.get("seatLimit"));assertEquals(12,state.get("roundLimit"));
            var options=(Map<?,?>)state.get("pdkRuleOptions");assertEquals(20,options.get("operationTimeoutSeconds"));assertEquals(48,((java.util.List<?>)options.get("deckCards")).size());
        }
        var mj=xml.require(1001,null,"chengdu1001-v1.0.0","3.8.8");
        var md=new com.aoo.bcg.gamespi.GameDescriptor(1001,"chengdu1001","成都麻将",com.aoo.bcg.gamespi.GameCategory.MAHJONG,"mahjong:xue-zhan",com.aoo.bcg.gamespi.RegionScope.CITY,"sichuan","chengdu",mj.playVersion());
        var mahjong=com.aoo.bcg.mahjong.MahjongCatalogRuntimeRegistry.providerFor(md).orElseThrow();
        for(int players:java.util.List.of(2,3,4)){
            var rules=xml.normalize(mj,Map.of("playerNum",players,"setCount",16));
            var session=mahjong.roomFactory().create(new com.aoo.bcg.gamespi.RoomCreationContext(100010+players,7,rules)).requireAuthoritativeSession();
            var actual=(Map<?,?>)session.viewFor(7).get("createRules");assertEquals(players,actual.get("playerNum"));assertEquals(16,actual.get("setCount"));
        }
    }

    @Test void gatewayReadsXmlRoomSnapshotAndLockWithoutConfigurationTables()throws Exception{
        Path root=Path.of("").toAbsolutePath();while(root!=null&&!Files.exists(root.resolve("config/xml/chessGame_5.xml")))root=root.getParent();
        assertNotNull(root);var json=new ObjectMapper();
        var xml=new XmlGameConfigurationRepository(root.resolve("config/xml"),root.resolve("config/xml/chessGame_5.xml"),json);
        var game=xml.require(2001,null,"chengdu2001-v1.0.0","3.8.8");var config=game.configuration();
        var rules=xml.normalize(game,Map.of("playerCount",3,"cutPoker",false,"roundCount",12));
        String payload=json.writeValueAsString(config),rulesJson=json.writeValueAsString(rules);
        String components=json.writeValueAsString(config.get("components")),validator=json.writeValueAsString(config.get("rules"));
        var ds=new JdbcDataSource();ds.setURL("jdbc:h2:mem:xml-gateway;MODE=MySQL;DB_CLOSE_DELAY=-1");
        try(var c=ds.getConnection();var s=c.createStatement()){
            s.execute("CREATE TABLE aoo_hall_room(room_id BIGINT PRIMARY KEY,game_id INT,play_version VARCHAR,release_id BIGINT,index_generation BIGINT,classification_region_code VARCHAR,rules_json CLOB)");
            s.execute("CREATE TABLE aoo_room_rule_lock(room_id BIGINT PRIMARY KEY,game_id INT,play_version VARCHAR,release_id BIGINT,index_generation BIGINT,region_code VARCHAR,component_chain CLOB,immutable_rules CLOB,rule_hash VARCHAR,component_hash VARCHAR,bundle_hash VARCHAR,source_hash VARCHAR)");
            s.execute("CREATE TABLE aoo_hall_room_configuration_snapshot(room_id BIGINT PRIMARY KEY,configuration_payload CLOB,content_hash VARCHAR)");
            try(var q=c.prepareStatement("INSERT INTO aoo_hall_room VALUES(100001,2001,?,?,?,?,?)")){
                q.setString(1,game.playVersion());q.setObject(2,config.get("releaseId"));q.setObject(3,config.get("indexGeneration"));q.setString(4,game.region());q.setString(5,rulesJson);q.executeUpdate();
            }
            try(var q=c.prepareStatement("INSERT INTO aoo_room_rule_lock VALUES(100001,2001,?,?,?,?,?,?,?,?,?,?)")){
                q.setString(1,game.playVersion());q.setObject(2,config.get("releaseId"));q.setObject(3,config.get("indexGeneration"));q.setString(4,game.region());
                q.setString(5,components);q.setString(6,rulesJson);q.setString(7,XmlRoomConfigurationSnapshot.hash(validator));q.setString(8,XmlRoomConfigurationSnapshot.hash(components));q.setObject(9,config.get("bundleHash"));q.setString(10,game.sourceHash());q.executeUpdate();
            }
            try(var q=c.prepareStatement("INSERT INTO aoo_hall_room_configuration_snapshot VALUES(100001,?,?)")){
                q.setString(1,payload);q.setString(2,XmlRoomConfigurationSnapshot.hash(payload));q.executeUpdate();
            }
            String previous=System.getProperty("aoo.hall.configuration.source");System.setProperty("aoo.hall.configuration.source","xml");
            try{
                // JDBC JSON restores integers using JSON numeric types, not compiler Long wrappers.
                assertEquals(json.readValue(rulesJson,new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>() {}),
                        JdbcGatewayRoomAuthority.loadHallRoomRuleSnapshot(ds,json,100001,2001,game.playVersion(),"chengdu2001"));
                assertThrows(IllegalStateException.class,()->JdbcGatewayRoomAuthority.loadHallRoomRuleSnapshot(ds,json,100001,1001,game.playVersion(),"chengdu2001"));
                s.execute("UPDATE aoo_room_rule_lock SET component_hash='corrupt'");
                assertThrows(IllegalStateException.class,()->JdbcGatewayRoomAuthority.loadHallRoomRuleSnapshot(ds,json,100001,2001,game.playVersion(),"chengdu2001"));
            }finally{if(previous==null)System.clearProperty("aoo.hall.configuration.source");else System.setProperty("aoo.hall.configuration.source",previous);}
        }
    }
}
