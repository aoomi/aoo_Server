package com.aoo.bcg.lobby;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class ClubRoomTitleProjectionTest {
    private static final ObjectMapper JSON=new ObjectMapper();

    @Test void savedTemplateTitleUsesExactHallScopeAndNeverASameGameOrAnotherClub()throws Exception{
        var db=new JdbcDataSource();db.setURL("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL");
        var membership=new LobbyMembershipAuthorityPort(){
            public Map<String,Object> join(long room,long account,int seat,String version,String id,String trace,Map<String,Object> input){throw new AssertionError();}
            public Map<String,Object> leave(long room,long account,String version,String id,String trace,Map<String,Object> identity){throw new AssertionError();}
        };
        var hall=new JdbcLobbyRepository(db,JSON,Clock.systemUTC(),membership);
        try(var c=db.getConnection()){
            try(var s=c.createStatement()){s.execute("CREATE TABLE aoo_club_state (club_id BIGINT PRIMARY KEY,state_json CLOB)");}
            try(var put=c.prepareStatement("INSERT INTO aoo_club_state VALUES(?,?)")){
                put.setLong(1,21);
                put.setString(2,JSON.writeValueAsString(Map.of("id",21,"status","ACTIVE",
                        "settings",Map.of("unionId",9,"unionOwnerClubId",21,"templateScope.1","UNION:9"),
                        "templates",List.of(Map.of("id","shared","index",1,"name","主圈模板")))));
                put.executeUpdate();
                put.setLong(1,22);
                put.setString(2,JSON.writeValueAsString(Map.of("id",22,"status","ACTIVE",
                        "settings",Map.of("unionId",9,"unionOwnerClubId",21),
                        "templates",List.of(Map.of("id","old","index",1,"name","子圈旧模板")))));
                put.executeUpdate();
                var shared=new LinkedHashMap<String,Object>();
                hall.addClubRoomName(c,shared,"CLUB",22,"shared");
                assertEquals("主圈模板",shared.get("roomName"));
                put.setLong(1,11);
                put.setString(2,json(11,Map.of("id","a","name","梅雨茶桌"),Map.of("id","b","name","山中茶桌")));
                put.executeUpdate();
                put.setLong(1,12);put.setString(2,json(12,Map.of("id","a","name","另一亲友圈")));
                put.executeUpdate();
                put.setLong(1,16);
                put.setString(2,JSON.writeValueAsString(Map.of("id",16,
                        "tables",List.of(Map.of("id","731037","templateId","b","displayName","同房号但非其模板"),
                                Map.of("id","731038","templateId","a","displayName","实例已经改名")),
                        "templates",List.of(Map.of("id","a","name","模板改名")))));
                put.executeUpdate();
                put.setLong(1,13);put.setString(2,json(13,Map.of("id","a","name","匹配冲突1"),Map.of("id","a","name","匹配冲突2")));
                put.executeUpdate();
                put.setLong(1,14);put.setString(2,json(11,Map.of("id","a","name","错误归属")));
                put.executeUpdate();
            }
            Map<String,Object> first=new LinkedHashMap<>(Map.of("gameCode","chengdu1000","roomId",731037));
            hall.addClubRoomName(c,first,"CLUB",11,"a");
            assertEquals("梅雨茶桌",first.get("roomName"));
            assertEquals("chengdu1000",first.get("gameCode"));assertEquals(731037,first.get("roomId"));
            var second=new LinkedHashMap<String,Object>();hall.addClubRoomName(c,second,"CLUB",11,"b");
            assertEquals("山中茶桌",second.get("roomName"));
            for(var scope:List.of("CLUB","PERSONAL")){
                for(var candidate:List.of("b","x","")){
                    Map<String,Object> missing=new LinkedHashMap<>();
                    hall.addClubRoomName(c,missing,scope,12,candidate);assertFalse(missing.containsKey("roomName"));
                }
            }
            for(long club:List.of(11L,13L,14L)){
                Map<String,Object> missing=new LinkedHashMap<>();
                hall.addClubRoomName(c,missing,club==11?"PERSONAL":"CLUB",club,"a");
                assertFalse(missing.containsKey("roomName"));
            }
            for (int id : new int[]{731037,731038,731039}) {
                var exact = new LinkedHashMap<String,Object>(Map.of("roomId",id));
                hall.addClubRoomName(c,exact,"CLUB",16,"a");
                assertEquals(id==731038?"实例已经改名":"模板改名",exact.get("roomName"));
            }
            try(var s=c.createStatement()){s.execute("DROP TABLE aoo_club_state");}
            var unavailable=new LinkedHashMap<String,Object>();
            assertDoesNotThrow(()->hall.addClubRoomName(c,unavailable,"CLUB",11,"a"));
            assertTrue(unavailable.isEmpty());
        }
    }
    @SafeVarargs private static String json(long club,Map<String,String>... rows)throws Exception{
        return JSON.writeValueAsString(Map.of("id",club,"templates",List.of(rows)));
    }
}
