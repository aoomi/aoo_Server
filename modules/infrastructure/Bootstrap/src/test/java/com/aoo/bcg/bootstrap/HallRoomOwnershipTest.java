package com.aoo.bcg.bootstrap;

import com.aoo.bcg.common.room.RoomOwnerBinding;
import com.aoo.bcg.gamespi.*;
import com.aoo.bcg.mahjong.MahjongCatalogRuntimeRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class HallRoomOwnershipTest {
    private static final long ROOM=151003;
    private final GameIdentityPolicy.PublishedIdentity id=GameIdentityPolicy.currentByCode("mahjong1000").orElseThrow();
    private final GameProvider provider=MahjongCatalogRuntimeRegistry.providerFor(new GameDescriptor(id.gameId(),id.gameCode(),
            id.gameCode(),GameCategory.MAHJONG,id.family(),RegionScope.CITY,"SC","CD",id.playVersion())).orElseThrow();

    private AuthoritativeGameSession fresh(){
        var rows=Map.of("10",Map.of("array",List.of(2,7,520045,2)),
                "8",Map.of("array",List.of(8,3)),"7",Map.of("array",List.of(4)),
                "2",Map.of("array",List.of(2)),"1",Map.of("array",List.of(1)),
                "52",Map.of("array",List.of(10)), "71",Map.of("array",List.of(3)));
        var reference=Map.of("source","NEWSERVER_CHENGDU_V1","gameId",id.gameId(),"valuesByType",rows,
                "definitions",Map.of("520045",Map.of("array",java.util.stream.IntStream.range(0,18).boxed().toList())));
        return provider.roomFactory().create(new RoomCreationContext(ROOM,10,
                Map.of("playerNum",2,"setCount",8,"chengduReferenceRules",reference))).requireAuthoritativeSession();
    }

    private void command(AuthoritativeGameSession session,int seat,long account,String action){
        long seq=session.stateVersion()+1;
        session.execute(new GameCommandRequest("common.room."+action+"_req","OP"+seq,seq,ROOM,0,
                id.playVersion(),String.valueOf(account),seat,Map.of()));
    }

    @Test void directHallCreatorOwnsPersonalRoom()throws Exception{verify(null,null);}
    @Test void clubCreatorIsOrdinarySeat()throws Exception{verify(33L,null);}
    @Test void allianceCreatorIsOrdinarySeat()throws Exception{verify(33L,77L);}

    @SuppressWarnings("unchecked")
    private void verify(Long club,Long union)throws Exception{
        var db=new JdbcDataSource();db.setURL("jdbc:h2:mem:room-owner-"+club+"-"+union+";MODE=MySQL");
        try(var c=db.getConnection();var q=c.createStatement()){
            q.execute("CREATE TABLE aoo_hall_room(room_id BIGINT PRIMARY KEY,game_id INT,play_version VARCHAR,owner_account_id BIGINT,scope_type VARCHAR,club_id BIGINT,club_template_code VARCHAR)");
            q.execute("CREATE TABLE aoo_hall_room_entry_policy(room_id BIGINT PRIMARY KEY,club_id BIGINT,union_id BIGINT)");
            q.execute("INSERT INTO aoo_hall_room VALUES("+ROOM+","+id.gameId()+",'"+id.playVersion()+"',10,"+
                    (club==null?"'PERSONAL',NULL,NULL":"'CLUB',33,'template'")+")");
            if(union!=null)q.execute("INSERT INTO aoo_hall_room_entry_policy VALUES("+ROOM+","+club+","+union+")");
            var game=fresh();
            assertFalse(((RoomOwnerBinding)game).hasPlayerOwner());
            assertThrows(SecurityException.class,()->command(game,0,10,"dissolve"));
            HallRoomOwnership.bind(db,ROOM,id.gameId(),id.playVersion(),game);
            assertEquals(club==null,((RoomOwnerBinding)game).hasPlayerOwner());
            command(game,0,10,"join");command(game,1,20,"join");
            assertThrows(SecurityException.class,()->command(game,1,20,"dissolve"));
            assertThrows(IllegalStateException.class,()->command(game,0,10,"start"));
            var json=new ObjectMapper();
            Map<String,Object> saved=json.readValue(json.writeValueAsBytes(game.authoritativeState()),Map.class);
            var restored=provider.restoreAuthoritativeSession(saved).orElseThrow();
            assertFalse(((RoomOwnerBinding)restored).hasPlayerOwner());
            assertThrows(SecurityException.class,()->command(restored,0,10,"dissolve"));
            HallRoomOwnership.bind(c,ROOM,id.gameId(),id.playVersion(),restored);
            assertEquals(club==null,((RoomOwnerBinding)restored).hasPlayerOwner());
            assertEquals(10L,((Number)restored.authoritativeState().get("ownerId")).longValue());
            command(restored,0,10,"leave");
            assertEquals(club==null,((RoomLifecycleAuthority)restored).isTerminal());
            if(club==null){
                var owner=provider.restoreAuthoritativeSession(saved).orElseThrow();
                HallRoomOwnership.bind(c,ROOM,id.gameId(),id.playVersion(),owner);
                command(owner,0,10,"dissolve");
                assertEquals("OWNER_DISSOLVED",((RoomLifecycleAuthority)owner).terminalReason());
            }else{
                assertThrows(SecurityException.class,()->command(game,0,10,"dissolve"));
                command(restored,0,30,"join");
                command(restored,0,30,"ready");command(restored,1,20,"ready");command(restored,0,30,"start");
                ((Map<?,?>)saved.get("mahjongAuthority")).remove("playerOwnerId");
                var legacy=provider.restoreAuthoritativeSession(saved).orElseThrow();
                HallRoomOwnership.bind(c,ROOM,id.gameId(),id.playVersion(),legacy);
                assertThrows(SecurityException.class,()->command(legacy,0,10,"dissolve"));
            }
            command(game,0,10,"ready");command(game,1,20,"ready");
            if(club==null)assertThrows(SecurityException.class,()->command(game,1,20,"start"));
            command(game,club==null?0:1,club==null?10:20,"start");
            assertEquals(1,game.authoritativeState().get("roundNo"));
            q.execute("UPDATE aoo_hall_room SET scope_type='PERSONAL',club_id=33");
            assertThrows(SecurityException.class,()->HallRoomOwnership.bind(c,ROOM,id.gameId(),id.playVersion(),fresh()));
        }
    }
}
