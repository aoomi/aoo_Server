package com.aoo.bcg.lobby;

import com.aoo.bcg.hall.http.HallError;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

final class XmlGameConfigurationRepositoryTest {
    @TempDir Path root;
    private final ObjectMapper json=new ObjectMapper();

    private Path fixture()throws Exception {
        Files.writeString(root.resolve("chessGame_5.xml"),"""
                <objects><sample sid="1" key="10005" area="1" type="5"/></objects>
                """);
        Files.writeString(root.resolve("chessAreaRule_150.xml"),"""
                <objects>
                  <sample key="1500001" rule="500001|500002" isCheckBox="0" defaultIndex="0" text="局数"/>
                  <sample key="1500002" rule="500003" isCheckBox="1" defaultIndex="-1" text="选项"/>
                </objects>
                """);
        Files.writeString(root.resolve("chessRule_50.xml"),"""
                <objects>
                  <sample key="500001" type="8" array="8" memo="8局"/>
                  <sample key="500002" type="8" array="12" memo="12局"/>
                  <sample key="500003" type="100" array="2|3" memo="示例组合规则"/>
                </objects>
                """);
        Path mapping=root.resolve("game-mapping.xml");
        Files.writeString(mapping,"""
                <games><game enabled="true" legacyKey="10005" gameId="2001" code="chengdu2001"
                  displayName="成都跑得快" category="POKER" family="poker:pao-de-kuai"
                  playVersion="chengdu2001-v1.0.0" regionCode="CN-51-01" regionName="成都" regionType="CITY"
                  releaseId="1001" indexGeneration="1002" compatibilityFloor="3.8.8"
                  endpoint="ws://localhost:19000" bundle="poker-pdk" scene="Game" componentsJson="[]"
                  bundleHash="aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
                  snapshotSchemaVersion="room-snapshot-v1" cardCodecVersion="card-v3"
                  eventInterpreterVersion="events-v4" protocolVersion="protocol-v2">
                  <group id="1500001" key="xmlRound">
                    <option ruleId="500001"><set key="roundCount" arrayIndex="0"/></option>
                    <option ruleId="500002"><set key="roundCount" arrayIndex="0"/></option>
                  </group>
                  <group id="1500002" key="xmlFlags">
                    <option ruleId="500003" expectedArray="2|3" expectedType="100"><set key="bombScore" json="20"/><set key="allowSpecial" json="true"/></option>
                  </group>
                </game></games>
                """);
        return mapping;
    }

    @Test void catalogAndRulesComeFromXmlAndSelectionsBecomeRuntimeRules()throws Exception {
        var repo=new XmlGameConfigurationRepository(root,fixture(),json);
        var game=repo.require(2001,"CN-51-01","chengdu2001-v1.0.0","3.8.8");
        assertEquals("成都跑得快",repo.catalog("ALL","3.8.8").getFirst().get("displayName"));
        assertEquals(1,repo.catalog("CN-51","3.8.8").size());
        assertTrue(repo.catalog("CN-32","3.8.8").isEmpty());
        assertEquals(Map.of("roundCount",8),repo.normalize(game,Map.of()));
        assertEquals(Map.of("roundCount",12,"bombScore",20,"allowSpecial",true),repo.normalize(game,Map.of("xmlRound",500002,"xmlFlags",List.of(500003))));
        assertThrows(HallError.class,()->repo.normalize(game,Map.of("xmlRound",999)));
        assertThrows(HallError.class,()->repo.normalize(game,Map.of("injectedRuntimeField",true)));
        assertTrue(repo.catalog("ALL","3.8.7").isEmpty());
        assertThrows(HallError.class,()->repo.require(2001,"CN-32","chengdu2001-v1.0.0","3.8.8"));
    }

    @Test void xmlChangesTakeEffectOnNextSnapshotWithoutMutatingExistingSnapshot()throws Exception {
        Path mapping=fixture();var old=new XmlGameConfigurationRepository(root,mapping,json);
        String before=old.require(2001,null,"chengdu2001-v1.0.0","3.8.8").sourceHash();
        Path file=root.resolve("chessAreaRule_150.xml");Files.writeString(file,Files.readString(file).replace("defaultIndex=\"0\"","defaultIndex=\"1\""));
        var next=new XmlGameConfigurationRepository(root,mapping,json);
        assertNotEquals(before,next.require(2001,null,"chengdu2001-v1.0.0","3.8.8").sourceHash());
        assertEquals(8,old.normalize(old.require(2001,null,"chengdu2001-v1.0.0","3.8.8"),Map.of()).get("roundCount"));
        assertEquals(12,next.normalize(next.require(2001,null,"chengdu2001-v1.0.0","3.8.8"),Map.of()).get("roundCount"));
    }

    @Test void rejectsMissingReferencesAndIncompleteRuntimeAssignments()throws Exception {
        Path mapping=fixture();Files.writeString(mapping,Files.readString(mapping).replace("ruleId=\"500002\"","ruleId=\"599999\""));
        assertThrows(HallError.class,()->new XmlGameConfigurationRepository(root,mapping,json));
        Path finalMapping=fixture();Files.writeString(root.resolve("chessRule_50.xml"),"<objects/>");
        assertThrows(HallError.class,()->new XmlGameConfigurationRepository(root,finalMapping,json));
    }

    @Test void rejectsOutOfBoundsDefaultsAndEmptyEnabledCatalog()throws Exception {
        Path mapping=fixture();Path file=root.resolve("chessAreaRule_150.xml");
        Files.writeString(file,Files.readString(file).replace("defaultIndex=\"0\"","defaultIndex=\"2\""));
        assertThrows(HallError.class,()->new XmlGameConfigurationRepository(root,mapping,json));
        Path disabled=fixture();Files.writeString(disabled,Files.readString(disabled).replace("enabled=\"true\"","enabled=\"false\""));
        assertThrows(HallError.class,()->new XmlGameConfigurationRepository(root,disabled,json));
    }

    @Test void rejectsExternalEntitiesAndDuplicateKeysButUsesLegacyKeyRatherThanSid()throws Exception {
        Path mapping=fixture();
        Files.writeString(root.resolve("chessGame_5.xml"),"<objects><sample sid=\"1\" key=\"10005\" area=\"1\" type=\"5\"/><sample sid=\"1\" key=\"10006\" area=\"1\" type=\"6\"/></objects>");
        assertEquals(1,new XmlGameConfigurationRepository(root,mapping,json).catalog("ALL","3.8.8").size());
        Files.writeString(root.resolve("chessGame_5.xml"),"<!DOCTYPE objects [<!ENTITY x SYSTEM 'file:///missing'>]><objects/>");
        assertThrows(IllegalStateException.class,()->new XmlGameConfigurationRepository(root,mapping,json));
    }

    @Test void configurationIsDeeplyImmutable()throws Exception {
        var repo=new XmlGameConfigurationRepository(root,fixture(),json);
        var game=repo.require(2001,null,"chengdu2001-v1.0.0","3.8.8");
        assertThrows(UnsupportedOperationException.class,()->game.configuration().put("rules",Map.of()));
        assertThrows(UnsupportedOperationException.class,()->((Map<?,?>)game.configuration().get("ui")).clear());
    }

    @Test void numericArrayEditsChangeRuntimeValuesAndLiteralMappingsRejectChangedSemantics()throws Exception {
        Path mapping=fixture();Path rules=root.resolve("chessRule_50.xml");
        Files.writeString(rules,Files.readString(rules).replace("array=\"8\"","array=\"16\""));
        var repo=new XmlGameConfigurationRepository(root,mapping,json);
        assertEquals(16,repo.normalize(repo.require(2001,null,"chengdu2001-v1.0.0","3.8.8"),Map.of()).get("roundCount"));
        Files.writeString(rules,Files.readString(rules).replace("array=\"2|3\"","array=\"3|4\""));
        assertThrows(HallError.class,()->new XmlGameConfigurationRepository(root,mapping,json));
    }

    @Test void pinnedRoomConfigurationAndResourcesReadOnlyBusinessSnapshotTables()throws Exception {
        var repo=new XmlGameConfigurationRepository(root,fixture(),json);
        var game=repo.require(2001,null,"chengdu2001-v1.0.0","3.8.8");
        var source=new org.h2.jdbcx.JdbcDataSource();source.setURL("jdbc:h2:mem:xml-pinned;MODE=MySQL;DB_CLOSE_DELAY=-1");
        Map<String,Object> snapshot=new java.util.LinkedHashMap<>(game.configuration());snapshot.put("catalog",game.catalog());
        String payload=json.writeValueAsString(snapshot);
        String checksum=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        try(var c=source.getConnection();var s=c.createStatement()){
            s.execute("CREATE TABLE aoo_hall_room(room_id BIGINT PRIMARY KEY,game_id INT,play_version VARCHAR,classification_region_code VARCHAR)");s.execute("INSERT INTO aoo_hall_room VALUES(100001,2001,'chengdu2001-v1.0.0','CN-51-01')");s.execute("CREATE TABLE aoo_hall_room_configuration_snapshot(room_id BIGINT PRIMARY KEY,configuration_payload CLOB,content_hash VARCHAR)");
            try(var q=c.prepareStatement("INSERT INTO aoo_hall_room_configuration_snapshot VALUES(100001,?,?)")){q.setString(1,payload);q.setString(2,checksum);q.executeUpdate();}
            // There are deliberately no catalog, release, or compiled-index tables in this database.
            var repository=new JdbcLobbyRepository(source,json,java.time.Clock.systemUTC(),new LobbyMembershipAuthorityPort(){
                public Map<String,Object> join(long r,long a,int seat,String p,String request,String trace,Map<String,Object> admission){throw new AssertionError();}
                public Map<String,Object> leave(long r,long a,String p,String request,String trace,Map<String,Object> identity){throw new AssertionError();}
            },null,repo);
            var method=JdbcLobbyRepository.class.getDeclaredMethod("roomConfiguration",java.sql.Connection.class,long.class);method.setAccessible(true);
            assertEquals("chengdu2001",((Map<?,?>)method.invoke(repository,c,100001L)).get("gameCode"));
            var resources=JdbcLobbyRepository.class.getDeclaredMethod("resourceRoute",java.sql.Connection.class,long.class);resources.setAccessible(true);
            assertEquals(Map.of("bundleName","poker-pdk","sceneName","Game"),resources.invoke(repository,c,100001L));
            s.execute("UPDATE aoo_hall_room_configuration_snapshot SET content_hash='bad'");
            var rejected=assertThrows(java.lang.reflect.InvocationTargetException.class,()->method.invoke(repository,c,100001L));
            assertInstanceOf(HallError.class,rejected.getCause());
        }
    }

    private Path nativePackage()throws Exception{
        for(String name:List.of("chessGame_5.xml","chessAreaRule_110.xml","chessAreaRule_150.xml","chessRule_50.xml","chessRule_52.xml")){
            try(var input=getClass().getResourceAsStream("/legacy-native-fields-v1/"+name)){
                assertNotNull(input,"legacy test fixture must exist: "+name);
                Files.copy(input,root.resolve(name));
            }
        }
        return root.resolve("chessGame_5.xml");
    }

    @Test void migratedPackageExposesOnlyTwoGamesAndKeepsCurrentFieldNames()throws Exception{
        var repo=new XmlGameConfigurationRepository(root,nativePackage(),json);
        assertEquals(java.util.Set.of(1001L,2001L),repo.catalog("ALL","3.8.8").stream().map(r->((Number)r.get("gameId")).longValue()).collect(java.util.stream.Collectors.toSet()));
        var pdk=repo.require(2001,"CN-51-01","chengdu2001-v1.0.0","3.8.8");
        var selected=repo.normalize(pdk,Map.of("roundCount",12,"playerCount",3,"operationTimeoutSeconds",20));
        assertEquals(12,selected.get("roundCount"));assertEquals(3,selected.get("playerCount"));
        assertEquals("OWNER",selected.get("payerMode"));assertEquals(48,((List<?>)selected.get("deckCards")).size());
        assertThrows(HallError.class,()->repo.normalize(pdk,Map.of("bombScore",30)));
        var mj=repo.require(1001,null,"chengdu1001-v1.0.0","3.8.8");
        assertEquals(Map.of("payerMode","OWNER","setCount",8,"playerNum",4),repo.normalize(mj,Map.of()));
        assertEquals(3,repo.normalize(mj,Map.of("playerNum",3)).get("playerNum"));
        assertThrows(HallError.class,()->repo.normalize(mj,Map.of("setCount",2)));
        assertFalse(((List<?>)((Map<?,?>)mj.configuration().get("ui")).get("unavailableRules")).isEmpty());
    }

    @Test void nativeBindingsRejectUnreviewedCompoundArrayChanges()throws Exception{
        Path mapping=nativePackage();Path file=root.resolve("chessRule_50.xml");
        String data=Files.readString(file);assertTrue(data.contains("2|16|500092|500102|500096"));
        Files.writeString(file,data.replace("2|16|500092|500102|500096","2|16|500114|500102|500096"));
        assertThrows(HallError.class,()->new XmlGameConfigurationRepository(root,mapping,json));
    }

    @Test void xmlCatalogAndConfigurationDoNotTouchDatabaseAndRejectStaleReleaseMetadata()throws Exception{
        var xml=new XmlGameConfigurationRepository(root,nativePackage(),json);
        var rows=new java.util.ArrayList<com.aoo.bcg.gamespi.RuntimeMetadataProjection.Entry>();
        for(int i=1;i<=30;i++)rows.add(new com.aoo.bcg.gamespi.RuntimeMetadataProjection.Entry(i,"test"+i,"poker:test","v1","GLOBAL",
                "snapshot-v1","card-v1","events-v1","protocol-v1","common-v1","a".repeat(64),10000+i,20000+i));
        for(long id:List.of(1001L,2001L)){
            var g=xml.require(id,null,id==1001?"chengdu1001-v1.0.0":"chengdu2001-v1.0.0","3.8.8");var c=g.configuration();
            rows.add(new com.aoo.bcg.gamespi.RuntimeMetadataProjection.Entry((int)id,String.valueOf(g.catalog().get("gameCode")),String.valueOf(g.catalog().get("familyCode")),g.playVersion(),g.region(),
                    String.valueOf(c.get("snapshotSchemaVersion")),String.valueOf(c.get("cardCodecVersion")),String.valueOf(c.get("eventInterpreterVersion")),String.valueOf(c.get("protocolVersion")),"common-room-v1",g.sourceHash(),
                    ((Number)c.get("releaseId")).longValue(),((Number)c.get("indexGeneration")).longValue()));
        }
        // Synthetic trusted projection is restricted to this unit fixture; production still requires its classpath authority.
        var factory=com.aoo.bcg.gamespi.RuntimeMetadataProjection.class.getDeclaredMethod("trusted",String.class,String.class,java.util.Collection.class,com.aoo.bcg.gamespi.RuntimeMetadataProjection.Trust.class);
        factory.setAccessible(true);
        var projection=(com.aoo.bcg.gamespi.RuntimeMetadataProjection)factory.invoke(null,"b".repeat(64),"xml-unit-test",rows,com.aoo.bcg.gamespi.RuntimeMetadataProjection.Trust.SIGNED_CANONICAL);
        var noSql=(javax.sql.DataSource)java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{javax.sql.DataSource.class},(p,m,a)->{throw new AssertionError("SQL must not be reached: "+m.getName());});
        var authority=new LobbyMembershipAuthorityPort(){
            public Map<String,Object> join(long r,long a,int seat,String p,String request,String trace,Map<String,Object> admission){throw new AssertionError();}
            public Map<String,Object> leave(long r,long a,String p,String request,String trace,Map<String,Object> identity){throw new AssertionError();}
        };
        var repository=new JdbcLobbyRepository(noSql,json,java.time.Clock.systemUTC(),authority,projection,xml);
        // Mixed catalog intentionally also reads the unchanged games from the database.
        assertEquals("NEWSERVER_XML",((Map<?,?>)repository.configuration(2001,"CN-51-01","chengdu2001-v1.0.0","3.8.8").get("ui")).get("configurationSource"));
        // Region filters likewise merge the existing database regions.
        assertThrows(HallError.class,()->repository.configuration(2001,"CN-32","chengdu2001-v1.0.0","3.8.8"));
    }

    @Test void cutoverPreflightRejectsActiveRoomsWithoutSnapshots()throws Exception{
        var ds=new org.h2.jdbcx.JdbcDataSource();ds.setURL("jdbc:h2:mem:xml-cutover;DB_CLOSE_DELAY=-1");
        try(var c=ds.getConnection();var s=c.createStatement()){
            s.execute("CREATE TABLE aoo_hall_room(room_id BIGINT PRIMARY KEY,game_id INT,state VARCHAR,play_version VARCHAR)");
            s.execute("CREATE TABLE aoo_hall_room_configuration_snapshot(room_id BIGINT PRIMARY KEY)");
            s.execute("INSERT INTO aoo_hall_room VALUES(100002,1001,'OPEN','jianyang1001-v1.0.0')");
            assertDoesNotThrow(()->XmlRoomConfigurationSnapshot.requireCompleteForActiveRooms(ds),
                    "a future Jianyang identity does not use the historical Chengdu snapshot");
            s.execute("INSERT INTO aoo_hall_room VALUES(100001,2001,'OPEN','chengdu2001-v1.0.0')");
            assertThrows(IllegalStateException.class,()->XmlRoomConfigurationSnapshot.requireCompleteForActiveRooms(ds));
            s.execute("INSERT INTO aoo_hall_room_configuration_snapshot VALUES(100001)");
            assertDoesNotThrow(()->XmlRoomConfigurationSnapshot.requireCompleteForActiveRooms(ds));
        }
    }
}
