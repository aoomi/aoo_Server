package com.aoo.bcg.bootstrap;

import com.aoo.bcg.gamespi.*;
import com.aoo.bcg.lobby.XmlGameConfigurationRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Exercises real catalog providers and JSON recovery; no database or live accounts are used. */
final class MahjongReferenceGameplayTest {
    private final ObjectMapper json=new ObjectMapper().findAndRegisterModules();
    private XmlGameConfigurationRepository xml()throws Exception {
        Path root=Path.of("").toAbsolutePath();while(root!=null&&!Files.exists(root.resolve("config/xml/chessGame_1_allgame.xml")))root=root.getParent();
        assertNotNull(root);Path config=root.resolve("config/xml");return new XmlGameConfigurationRepository(config,config.resolve("chessGame_1_allgame.xml"),json);
    }
    private GameProvider provider(long id,String version){
        var descriptor=new GameDescriptor((int)id,id==1000?"mahjong1000":"chengdu2001","成都参考规则",
            id==1000?GameCategory.MAHJONG:GameCategory.POKER,id==1000?"mahjong:xue-zhan":"poker:pao-de-kuai",RegionScope.CITY,"SC","CD",version);
        return id==1000?com.aoo.bcg.mahjong.MahjongCatalogRuntimeRegistry.providerFor(descriptor).orElseThrow():
            com.aoo.bcg.poker.PokerFamilyProviderFactories.providerFor(descriptor).orElseThrow();
    }
    private record Running(GameProvider provider,AuthoritativeGameSession session,long room,int players,boolean mahjong,String version){}
    private Running start(long id,Map<String,Object> selected,int serial)throws Exception{
        var xml=xml();String version=id==1000?"mahjong1000-v1.0.0":"chengdu2001-v1.0.0";
        var config=xml.require(id,null,version,"3.8.8");var rules=xml.normalize(config,selected);int players=((Number)rules.get(id==1000?"playerNum":"playerCount")).intValue();
        var provider=provider(id,version);long room=980000+serial;RoomCreationContext create;
        if(id==2001){
            var book=(Map<?,?>)rules.get("_pdkOpeningV1");
            String digest="a".repeat(64);
            var source=new RoomSnapshotMetadataSource(Long.valueOf((String)book.get("releaseId")),digest,digest,"card-v3","events-v4","protocol-v2","room-snapshot-v1",
                    Long.valueOf((String)book.get("indexGeneration")),config.region(),config.sourceHash());
            create=new RoomCreationContext(room,900001,rules,null,source);
        }else create=new RoomCreationContext(room,900001,rules);
        var session=provider.roomFactory().create(create).requireAuthoritativeSession();
        var running=new Running(provider,session,room,players,id==1000,version);
        if(id==1000){
            var readyState=JdbcGatewayRoomAuthority.class.getDeclaredMethod("requireReadyRoomState",Map.class);
            readyState.setAccessible(true);
            assertEquals(RoomState.WAITING,readyState.invoke(null,session.authoritativeState()));
        }
        for(int seat=0;seat<players;seat++){
            if(session instanceof RoomAdmissionAuthority admission)admission.admitParticipant(900001+seat,seat,new RoomAdmissionAuthority.Admission("192.0.2."+(seat+1),30.0+seat*.1,104.0+seat*.1));
            if(id==1000||seat>0)command(running,seat,"join");
        }
        for(int seat=0;seat<players;seat++){
            long beforeReady=session.stateVersion();command(running,seat,"ready");
            if(id==1000)assertEquals(beforeReady+1,session.stateVersion(),"ready must publish one version");
        }
        if(id==1000)command(running,0,"start");return running;
    }
    private void command(Running r,int seat,String action){
        var session=r.session();int round=((Number)session.authoritativeState().getOrDefault("roundNo",0)).intValue();
        Map<String,Object> body=r.mahjong()?Map.of("action",action,"payload",Map.of()):Map.of();
        String msg=r.mahjong()&& !action.equals("join")?"mahjong.mahjong1000.dispatch":"common.room."+action+"_req";
        session.execute(new GameCommandRequest(msg,"smoke-"+r.room()+"-"+session.stateVersion()+"-"+seat+"-"+action,session.stateVersion()+1,r.room(),round,r.version(),Long.toString(900001+seat),seat,body));
    }
    private Running recover(Running r)throws Exception{
        Map<String,Object> saved=json.readValue(json.writeValueAsBytes(r.session().authoritativeState()),new TypeReference<>(){});
        var restored=r.provider().restoreAuthoritativeSession(saved).orElseThrow();
        assertEquals(r.session().stateVersion(),restored.stateVersion());assertTrue(restored.invariantViolations().isEmpty(),restored.invariantViolations().toString());
        return new Running(r.provider(),restored,r.room(),r.players(),r.mahjong(),r.version());
    }
    private Running finishRound(Running r,boolean recover)throws Exception{
        for(int step=0;step<500;step++){
            Map<String,Object> view=r.session().viewFor(900001);
            boolean finished=r.mahjong()?Boolean.TRUE.equals(view.get("roundScored")):
                Set.of("FINISHED","DIRECT_WIN").contains(String.valueOf(view.get("phase")));
            if(finished){
                int round=((Number)view.get("roundNo")).intValue();var scores=r.session().settlement(round,r.version()).scoreDelta();
                GameRoomHandle handle=new GameRoomHandle(r.room(),r.mahjong()?1000:2001,r.version(),r.session());
                assertEquals(round,JdbcGatewayGameCommandCommitter.completedRound(handle,r.session().authoritativeState()));
                var replayRequest=new GameCommandRequest("state","test",1,r.room(),round,r.version(),"900001",0,Map.of());
                assertEquals(round-1,JdbcGatewayGameCommandCommitter.replaySetId(handle,r.session().authoritativeState(),replayRequest));
                assertEquals(r.players(),scores.size());assertEquals(0L,scores.values().stream().mapToLong(Long::longValue).sum());return r;
            }
            if(recover&&step==4)r=recover(r);
            var deadline=r.session().operationDeadline();assertTrue(deadline.open(),"missing operation window: "+r.session().viewFor(900001));
            assertTrue(((RoomLifecycleAuthority)r.session()).tickLifecycle(deadline.deadline().plusMillis(1)),"expired operation did not advance");
            assertTrue(r.session().invariantViolations().isEmpty(),r.session().invariantViolations().toString());
        }
        fail("round failed to finish: "+r.session().viewFor(900001));return r;
    }
    @Test void configuredMahjongRepeatedJoinPreservesStartedRoundAndVersion()throws Exception{
        Running running=start(1000,Map.of("playerNum",2),99);
        long version=running.session().stateVersion();
        Map<String,Object> before=running.session().authoritativeState();
        assertEquals(900001L,((Number)before.get("ownerId")).longValue());
        assertEquals(Map.of(0,900001L,1,900002L),before.get("players"));
        command(running,1,"join");
        assertEquals(version,running.session().stateVersion());
        assertEquals(before,running.session().authoritativeState());
        Running restored=recover(running);
        command(restored,1,"join");
        assertEquals(version,restored.session().stateVersion());
        assertThrows(IllegalStateException.class,()->command(restored,2,"join"));
    }
    @Test void pdkDeckCompositionsReachSettlementAndSurviveJsonRecovery()throws Exception{
        int serial=1;
        for(int i=0;i<2;i++)finishRound(start(2001,Map.of("xmlGroup_20000002",i,"xmlGroup_20000028",List.of(0)),serial++),true);
    }
    @Test void mahjongCompositionsReachSettlementAndSurviveJsonRecovery()throws Exception{
        int serial=20;for(int players:List.of(2,3,4))for(int suits:List.of(1,2,3))for(int cards:List.of(7,13)){
            if(suits==1&&cards==13&&players>2)continue;
            finishRound(start(1000,Map.of("playerNum",players,"suitCount",suits,"cardsPerPlayer",cards),serial++),true);
        }
    }
    @Test void selfDrawWithoutAdditionSurvivesConfigurationNormalizationAndRecovery()throws Exception {
        var config=xml();var game=config.require(1000,null,"mahjong1000-v1.0.0","3.8.8");
        var rules=config.normalize(game,Map.of("referenceSelfDraw",0));
        var snapshot=(Map<?,?>)rules.get("mahjongReferenceRules");
        var types=(Map<?,?>)snapshot.get("valuesByType");
        var selfDraw=(Map<?,?>)types.get("2");
        assertEquals(List.of(0),selfDraw.get("array"));
        var running=recover(start(1000,Map.of("playerNum",2,"referenceSelfDraw",0),121));
        assertTrue(running.session().invariantViolations().isEmpty());
    }
    @Test void bothDefaultGamesReachBigSettlementAcrossAllEightRounds()throws Exception{
        int serial=80;for(long id:List.of(1001L,2001L)){
            Running running=start(id,id==2001?Map.of("xmlGroup_20000028",List.of(0)):Map.of(),serial++);
            for(int round=1;round<=8;round++){
                running=finishRound(running,round==4);
                if(round<8)for(int seat=0;seat<running.players();seat++)command(running,seat,"continue");
            }
            Map<String,Object> view=running.session().viewFor(900001);assertEquals(true,view.get(id==1000?"roomFinished":"matchFinished"));
        }
    }
}
