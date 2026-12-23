package com.aoo.bcg.bootstrap;

import ww.jointdebuggingrobot.*;
import ww.jointdebuggingrobot.mahjong.MahjongRobot;
import ww.jointdebuggingrobot.paodekuai.ChengduPaoDeKuaiRobot;
import com.aoo.bcg.account.UnifiedIdentityService;
import com.aoo.bcg.gamespi.*;
import com.aoo.bcg.gateway.*;
import com.aoo.bcg.lobby.JdbcLobbyRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import javax.sql.DataSource;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static ww.jointdebuggingrobot.RobotGameDriver.*;

/** Gateway-owned development service. Every mutation uses the existing authoritative command path. */
final class ProductionJointDebuggingRobots implements AutoCloseable,JointDebuggingRobotManager.Port {
    private record Spec(Instant confirmedAt,Map<String,Object> rules,long owner){}
    private final DataSource source;private final ObjectMapper json;private final Clock clock;
    private final RuntimeGameRoomRegistry rooms;private final JdbcLobbyRepository hall;
    private final JdbcGatewayRoomAuthority authority;private final GatewayRoomBroadcastHub broadcasts;
    private final JdbcJointDebuggingRobotStore store;private final RobotPool pool;
    private final JointDebuggingRobotManager manager;
    private final Map<Long,Spec> specs=new ConcurrentHashMap<>();
    private final Set<Long> ordinary=ConcurrentHashMap.newKeySet();
    private final Map<Long,Long> errors=new ConcurrentHashMap<>();
    private final ScheduledExecutorService worker=Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"joint-debugging-robots");t.setDaemon(true);return t;});
    ProductionJointDebuggingRobots(DataSource source,ObjectMapper json,Clock clock,RuntimeGameRoomRegistry rooms,
                                  JdbcLobbyRepository hall,JdbcGatewayRoomAuthority authority,GatewayRoomBroadcastHub broadcasts){
        this.source=source;this.json=json;this.clock=clock;this.rooms=rooms;this.hall=hall;this.authority=authority;this.broadcasts=broadcasts;
        var identities=new UnifiedIdentityService(source,clock);
        this.store=new JdbcJointDebuggingRobotStore(source,clock,id->identities.allocate(id,"joint-debugging-robot-"+id));
        int size=Integer.parseInt(System.getenv().getOrDefault("AOO_JOINT_DEBUGGING_ROBOT_POOL_SIZE","64"));
        this.pool=new RobotPool(store,size);
        this.manager=new JointDebuggingRobotManager(pool,this,clock,Map.of(com.aoo.bcg.gamespi.MahjongIdentity.NUMBERED.gameId(),new MahjongRobot(),2001,new ChengduPaoDeKuaiRobot()));
    }
    void start(){worker.scheduleWithFixedDelay(this::tick,500,500,TimeUnit.MILLISECONDS);}
    private void tick(){
        try{store.releaseClosedRooms();}catch(RuntimeException failure){report(0,failure);}
        Set<Long> live=new HashSet<>();live.add(0L);
        for(var room:rooms.snapshot()){
            long id=room.roomId();live.add(id);
            try{
                if(!specs.containsKey(id)&&!ordinary.contains(id))loadSpec(id);
                if(specs.containsKey(id))RoomOrderedExecutor.global().execute(id,()->{manager.tick(id);return null;});
            }catch(Exception failure){report(id,failure);}
        }
        specs.keySet().retainAll(live);ordinary.retainAll(live);errors.keySet().retainAll(live);
    }
    private void loadSpec(long id)throws Exception{
        try(var c=source.getConnection();var q=c.prepareStatement("SELECT s.request_json,s.updated_at,h.owner_account_id FROM aoo_room_create_saga s JOIN aoo_hall_room h ON h.room_id=s.room_id WHERE s.room_id=? AND s.step='CONFIRMED'")){
            q.setLong(1,id);try(var r=q.executeQuery()){
                if(!r.next())return;
                var request=map(json.readValue(r.getString(1),Map.class));
                if(Boolean.TRUE.equals(request.get("jointDebugging")))specs.put(id,new Spec(r.getTimestamp(2).toInstant(),map(request.get("rules")),r.getLong(3)));
                else ordinary.add(id);
            }
        }
    }
    @Override public JointDebuggingRobotManager.Room inspect(long id){
        var room=rooms.require(id);var session=room.requireAuthoritativeSession();
        var spec=Objects.requireNonNull(specs.get(id),"joint debugging room not opted in");
        var state=session.authoritativeState();var view=stringKeys(session.viewFor(spec.owner()));
        Map<Integer,Long> players=new LinkedHashMap<>();
        map(view.get("seats")).forEach((seat,value)->{
            var data=map(value);Object player=data.get("playerId");
            if(player!=null){long account=Long.parseLong(String.valueOf(player));if(account>0)players.put(Integer.parseInt(seat),account);}
        });
        // Membership is shared across games, including providers with a different private-view shape.
        if(players.isEmpty())try(var c=source.getConnection();var q=c.prepareStatement("SELECT seat_no,account_id FROM aoo_hall_room_member WHERE room_id=? AND status='JOINED'")){
            q.setLong(1,id);try(var rows=q.executeQuery()){while(rows.next())players.put(rows.getInt(1),rows.getLong(2));}
        }catch(SQLException failure){throw new IllegalStateException("robot room membership unavailable",failure);}
        int capacity=number(view.get("playerCount"),number(state.get("seatLimit"),number(spec.rules().get("playerCount"),number(spec.rules().get("playerNum"),number(spec.rules().get("maxPlayers"),4)))));
        boolean ended=GenericRobotDriver.ended(view);
        boolean started=Boolean.TRUE.equals(view.get("started"))||!Set.of("WAITING","LOBBY","OPEN").contains(String.valueOf(view.get("phase")));
        return new JointDebuggingRobotManager.Room(id,room.runtimeIdentity().roomInstanceId(),room.gameId(),capacity,started,ended,spec.confirmedAt(),players);
    }
    @Override public void join(JointDebuggingRobotManager.Room room,RobotPool.Lease lease){
        requireLease(room,lease);
        int slot=lease.identity().slot();
        Map<String,Object> admission=Map.of("ipAddress","198.18."+(slot/254)+"."+(slot%254+1),"latitude",20.0+slot*0.05,"longitude",104.0);
        String request="joint-robot-join-"+room.id()+"-"+lease.identity().accountId()+"-"+room.instanceId();
        hall.join(lease.identity().accountId(),request,room.id(),request,admission);
        authority.presence(room.id(),lease.identity().accountId(),true);
        System.out.printf("[JointDebuggingRobot] joined roomId=%d accountId=%d slot=%d%n",room.id(),lease.identity().accountId(),slot);
    }
    @Override public Context context(JointDebuggingRobotManager.Room room,RobotPool.Lease lease,int seat){
        var session=rooms.require(room.id()).requireAuthoritativeSession();
        Map<String,Object> planned=session instanceof DevelopmentActionPlanner planner?planner.developmentAction(lease.identity().accountId()):Map.of();
        return new Context(lease.identity().accountId(),seat,session.stateVersion(),
                RobotViewProjection.playerView(stringKeys(session.viewFor(lease.identity().accountId())),seat),
                RobotViewProjection.ruleFlags(map(json.convertValue(session.authoritativeState(),Map.class)),seat),planned);
    }
    @Override public void execute(JointDebuggingRobotManager.Room expected,RobotPool.Lease lease,Action action){
        requireLease(expected,lease);
        var current=inspect(expected.id());var room=rooms.require(current.id());var session=room.requireAuthoritativeSession();
        int seat=current.players().entrySet().stream().filter(e->e.getValue()==lease.identity().accountId()).map(Map.Entry::getKey).findFirst().orElseThrow();
        long version=session.stateVersion();long sequence=version+1;
        String request="joint-robot-op-"+room.roomId()+"-"+lease.identity().accountId()+"-"+version;
        int round=number(session.authoritativeState().get("roundNo"),0);
        var connection=new ConnectionSession(Long.toString(lease.identity().accountId()),Long.toString(room.roomId()),seat,room.playVersion(),version,"joint-debugging-robot-"+lease.identity().accountId(),1);
        var frame=new WebSocketFrame(action.messageId(),request,sequence,Long.toString(room.roomId()),round,room.playVersion(),clock.millis(),action.body());
        GameCommandResult result;
        if(action.messageId().equals("common.room.ready_req")){
            var ready=authority.readyGameplayThroughRoomOrchestrator(connection,frame,room);
            var latest=room.requireAuthoritativeSession();
            if(latest.stateVersion()!=ready.expectedNextStateVersion())throw new IllegalStateException("robot ready version conflict");
            result=new GameCommandResult("common.room.ready_resp",request,latest.viewFor(lease.identity().accountId()));
        }else result=authority.executeGameplayThroughRoomOrchestrator(connection,frame,room).commandResult();
        // Keep normal private-state publication and terminal/membership completion hooks together.
        broadcasts.publish(connection,frame,result);
    }
    @Override public void releaseMembership(JointDebuggingRobotManager.Room room,RobotPool.Lease lease){
        if(!inspect(room.id()).ended())throw new IllegalStateException("cannot release an active robot");
        store.releaseMembership(lease);
    }
    private void requireLease(JointDebuggingRobotManager.Room room,RobotPool.Lease lease){
        if(!specs.containsKey(room.id())||room.id()!=lease.roomId()||!room.instanceId().equals(lease.roomInstanceId())
            ||!pool.leases(room.id(),room.instanceId()).contains(lease))throw new SecurityException("joint debugging robot lease required");
    }
    private static Map<String,Object> stringKeys(Map<String,Object> raw){
        Map<String,Object> result=new LinkedHashMap<>(raw);Object seats=raw.get("seats");
        if(seats instanceof Map<?,?> values){Map<String,Object> converted=new LinkedHashMap<>();values.forEach((k,v)->converted.put(String.valueOf(k),v));result.put("seats",converted);}
        Object selection=raw.get("openingSelections");if(selection instanceof Map<?,?> values){Map<String,Object> converted=new LinkedHashMap<>();values.forEach((k,v)->{
            if(v instanceof Map<?,?> entries){Map<String,Object> next=new LinkedHashMap<>();entries.forEach((a,b)->next.put(String.valueOf(a),b));converted.put(String.valueOf(k),next);}else converted.put(String.valueOf(k),v);
        });result.put("openingSelections",converted);}return result;
    }
    private void report(long room,Exception failure){long now=clock.millis();Long old=errors.putIfAbsent(room,now);if(old==null||now-old>=10000){errors.put(room,now);System.err.printf("[JointDebuggingRobot] deferred roomId=%d error=%s message=%s%n",room,failure.getClass().getSimpleName(),failure.getMessage());}}
    @Override public void close(){worker.shutdownNow();/* Durable leases intentionally survive a process restart. */}
}
