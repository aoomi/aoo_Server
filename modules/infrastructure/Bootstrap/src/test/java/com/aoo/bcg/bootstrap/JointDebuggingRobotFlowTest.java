package com.aoo.bcg.bootstrap;

import ww.jointdebuggingrobot.*;
import ww.jointdebuggingrobot.mahjong.MahjongRobot;
import ww.jointdebuggingrobot.paodekuai.ChengduPaoDeKuaiRobot;
import com.aoo.bcg.gamespi.*;
import com.aoo.bcg.lobby.XmlGameConfigurationRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Runs actual game providers with a simulated human and pooled robots, including JSON restart. */
final class JointDebuggingRobotFlowTest {
    final ObjectMapper json=new ObjectMapper().findAndRegisterModules();
    static final long OWNER=900000;
    private final class Port implements JointDebuggingRobotManager.Port {
        final int game;final String version;final GameProvider provider;final long room;
        final JointDebuggingRobotManagerTest.Time clock=new JointDebuggingRobotManagerTest.Time();
        final java.time.Instant created=clock.instant();final int capacity;
        AuthoritativeGameSession session;int joins,commands;
        Port(int game,int players)throws Exception{
            this.game=game;this.version=(game==1000?"mahjong":"chengdu")+game+"-v1.0.0";this.room=970000+game;this.capacity=players;
            Path root=Path.of("").toAbsolutePath();while(root!=null&&!Files.exists(root.resolve("config/xml/chessGame_1_allgame.xml")))root=root.getParent();assertNotNull(root);
            var config=Path.of(System.getProperty("aoo.robot.test.xml",root.resolve("config/xml").toString()));var xml=new XmlGameConfigurationRepository(config,config.resolve("chessGame_1_allgame.xml"),json);
            var selected=new LinkedHashMap<String,Object>();selected.put(game==1000?"playerNum":"playerCount",players);if(game==2001&&players==3)selected.put("cutPoker",false);
            var gameConfig=xml.require(game,null,version,"3.8.8");
            if(gameConfig.configuration().containsKey("xmlGroupData")){
                selected.clear();var ui=(Map<?,?>)gameConfig.configuration().get("ui");
                for(Object raw:(List<?>)ui.get("fields")){
                    var field=(Map<?,?>)raw;for(Object optionRaw:(List<?>)field.get("options")){
                        var option=(Map<?,?>)optionRaw;var parameters=(List<?>)option.get("parameters");
                        if(((Number)option.get("runtimeType")).intValue()==10&&((Number)parameters.get(0)).intValue()==players
                            &&((Number)parameters.get(1)).intValue()==(game==1000?13:16)){
                            selected.put(String.valueOf(field.get("key")),option.get("value"));break;
                        }
                    }
                }
            }
            var rules=xml.normalize(gameConfig,selected);
            var descriptor=new GameDescriptor(game,(game==1000?"mahjong":"chengdu")+game,"robot regression",game==1000?GameCategory.MAHJONG:GameCategory.POKER,
                game==1000?"mahjong:xue-zhan":"poker:pao-de-kuai",RegionScope.CITY,"SC","CD",version);
            provider=game==1000?com.aoo.bcg.mahjong.MahjongCatalogRuntimeRegistry.providerFor(descriptor).orElseThrow():
                com.aoo.bcg.poker.PokerFamilyProviderFactories.providerFor(descriptor).orElseThrow();
            session=provider.roomFactory().create(new RoomCreationContext(room,OWNER,rules)).requireAuthoritativeSession();
            if(session instanceof RoomAdmissionAuthority admission)admission.admitParticipant(OWNER,0,new RoomAdmissionAuthority.Admission("198.18.0.250",10.0,104.0));
            command(OWNER,0,new RobotGameDriver.Action("common.room.join_req",Map.of()));
        }
        @SuppressWarnings("unchecked") Map<String,Object> asMap(Object value){return json.convertValue(value,Map.class);}
        Map<String,Object> view(long account){return asMap(session.viewFor(account));}
        public JointDebuggingRobotManager.Room inspect(long id){
            Map<Integer,Long> players=new LinkedHashMap<>();RobotGameDriver.map(view(OWNER).get("seats")).forEach((k,v)->players.put(Integer.parseInt(k),Long.parseLong(String.valueOf(RobotGameDriver.map(v).get("playerId")))));
            var state=view(OWNER);return new JointDebuggingRobotManager.Room(room,"instance-"+room,game,capacity,Boolean.TRUE.equals(state.get("started")),GenericRobotDriver.ended(state),created,players);
        }
        public void join(JointDebuggingRobotManager.Room r,RobotPool.Lease lease){
            var players=inspect(room).players();int seat=0;while(players.containsKey(seat))seat++;
            if(session instanceof RoomAdmissionAuthority admission)admission.admitParticipant(lease.identity().accountId(),seat,new RoomAdmissionAuthority.Admission("198.18.0."+lease.identity().slot(),20.0+lease.identity().slot(),104.0));
            command(lease.identity().accountId(),seat,new RobotGameDriver.Action("common.room.join_req",Map.of()));joins++;
        }
        public RobotGameDriver.Context context(JointDebuggingRobotManager.Room r,RobotPool.Lease lease,int seat){return context(lease.identity().accountId(),seat);}
        RobotGameDriver.Context context(long account,int seat){
            Map<String,Object> planned=session instanceof DevelopmentActionPlanner planner?planner.developmentAction(account):Map.of();
            return new RobotGameDriver.Context(account,seat,session.stateVersion(),view(account),asMap(session.authoritativeState()),planned);
        }
        public void execute(JointDebuggingRobotManager.Room r,RobotPool.Lease lease,RobotGameDriver.Action action){int seat=inspect(room).players().entrySet().stream().filter(e->e.getValue()==lease.identity().accountId()).map(Map.Entry::getKey).findFirst().orElseThrow();command(lease.identity().accountId(),seat,action);}
        void command(long account,int seat,RobotGameDriver.Action action){
            int round=RobotGameDriver.number(session.authoritativeState().get("roundNo"),0);
            session.execute(new GameCommandRequest(action.messageId(),"robot-test-"+room+"-"+(++commands),session.stateVersion()+1,room,round,version,Long.toString(account),seat,action.body()));
        }
        void recover(){session=provider.restoreAuthoritativeSession(asMap(session.authoritativeState())).orElseThrow();}
        public void releaseMembership(JointDebuggingRobotManager.Room r,RobotPool.Lease lease){assertTrue(r.ended());}
    }
    private void play(int game,int players)throws Exception{
        var port=new Port(game,players);var store=new JointDebuggingRobotManagerTest.Store();var pool=new RobotPool(store,8);
        RobotGameDriver driver=game==1000?new MahjongRobot():new ChengduPaoDeKuaiRobot();
        var manager=new JointDebuggingRobotManager(pool,port,port.clock,Map.of(game,driver));
        manager.tick(port.room);assertEquals(0,port.joins);port.clock.now=port.clock.now.plusSeconds(5);
        boolean recovered=false;
        for(int step=0;step<3000;step++){
            manager.tick(port.room);var room=port.inspect(port.room);
            if(room.ended()){
                manager.tick(port.room);assertTrue(pool.leases(port.room,room.instanceId()).isEmpty());
                assertEquals(players-1,port.joins);assertTrue(recovered);
                int round=RobotGameDriver.number(port.session.authoritativeState().get("roundNo"),0);
                assertEquals(0L,port.session.settlement(round,port.version).scoreDelta().values().stream().mapToLong(Long::longValue).sum());return;
            }
            var context=port.context(OWNER,0);
            var view=context.view();
            if(game==1000&&!room.started()&&room.players().size()==players
                &&RobotGameDriver.integers(view.get("readySeats")).size()==players){
                port.command(OWNER,0,new RobotGameDriver.Action("mahjong.mahjong1000.dispatch",Map.of("action","start","payload",Map.of())));
            }else{
                var action=driver.next(context);if(action.isPresent())port.command(OWNER,0,action.get());
            }
            if(step==20){port.recover();manager=new JointDebuggingRobotManager(new RobotPool(store,8),port,port.clock,Map.of(game,driver));recovered=true;}
            assertTrue(port.session.invariantViolations().isEmpty(),port.session.invariantViolations().toString());
        }
        fail("robot match did not finish: "+port.view(OWNER));
    }
    @Test void twoPlayerPaoDeKuaiCompletesEightRoundsAndReturnsItsRobot()throws Exception{play(2001,2);}
    @Test void threePlayerPaoDeKuaiCompletesEightRoundsAndReturnsItsRobots()throws Exception{play(2001,3);}
    @Test void twoPlayerMahjongCompletesEightRoundsAndReturnsItsRobot()throws Exception{play(1000,2);}
    @Test void fourPlayerMahjongCompletesEightRoundsAndReturnsItsRobots()throws Exception{play(1000,4);}
}
