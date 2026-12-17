package com.aoo.bcg.gateway;

import com.aoo.bcg.common.idempotency.InMemoryIdempotencyStore;
import com.aoo.bcg.gamespi.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.DefaultChannelId;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class GatewayMagicExpressionAudienceTest {
    private static final String VERSION="known-v1";
    private static final Clock TIME=Clock.fixed(Instant.parse("2026-12-10T12:00:00Z"),ZoneOffset.UTC);
    private static final Map<Integer,Long> SEATS=Map.of(0,11L,1,22L,2,33L);
    private static final List<Long> OBSERVERS=List.of(44L);
    private final ObjectMapper json=new ObjectMapper();
    private final List<EmbeddedChannel> channels=new ArrayList<>();
    private final GatewayRoomBroadcastHub hub=new GatewayRoomBroadcastHub(
            (room,pid)->fail("private room magic must not build/broadcast state snapshots"),json,TIME);

    @AfterEach void release(){channels.forEach(EmbeddedChannel::finishAndReleaseAll);}

    @Test void targetedRoomEventGoesToOneCurrentAccountOnly() throws Exception {
        var sender=connect(11,9001,0,VERSION,2);
        var target=connect(22,9001,1,VERSION,2);
        var oldTarget=connect(22,9001,1,VERSION,1);
        var third=connect(33,9001,2,VERSION,1);
        var admittedObserver=connect(44,9001,-1,VERSION,1);
        var unrelatedObserver=connect(55,9001,-1,VERSION,1);
        var otherRoomWithTargetIdentity=connect(22,9002,1,VERSION,8);
        var oldVersion=connect(22,9001,1,"old-v1",8);
        var request=frame(9001,VERSION,"targeted","PLAYER",1);
        var result=confirmed(sender.session,request);
        hub.publish(sender.session,request,result);
        assertEvent(target,"PLAYER",1);
        for (var none:List.of(sender,oldTarget,third,admittedObserver,unrelatedObserver,otherRoomWithTargetIdentity,oldVersion)) {
            assertNull(none.wire.readOutbound());
        }
        // The normal request/response goes only to the sending socket; its body carries no recipient IDs.
        assertEquals("targeted",result.body().get("messageId"));
        assertFalse(result.body().containsKey("recipients"));
        assertNull(target.wire.readOutbound());
        hub.disconnected(target.wire.pipeline().firstContext());
        var afterDisconnect=frame(9001,VERSION,"targeted-after-disconnect","PLAYER",1);
        hub.publish(sender.session,afterDisconnect,confirmed(sender.session,afterDisconnect));
        assertNull(oldTarget.wire.readOutbound(),"a superseded socket must not return to service");
    }

    @Test void selfAvatarReachesOnlyOtherSeatedPlayersInTheCurrentRoom() throws Exception {
        var sender=connect(11,9001,0,VERSION,1);
        var peer=connect(22,9001,1,VERSION,1);
        var third=connect(33,9001,2,VERSION,1);
        var observer=connect(44,9001,-1,VERSION,1);
        var outside=connect(66,9002,0,VERSION,1);
        var unauthorized=connect(77,9001,-1,VERSION,1);
        var stale=connect(33,9001,2,"old-v1",7);
        var req=frame(9001,VERSION,"room-event","ROOM",0);
        hub.publish(sender.session,req,confirmed(sender.session,req));
        for(var received:List.of(peer,third))assertEvent(received,"ROOM",0);
        for(var none:List.of(sender,observer,outside,unauthorized,stale))assertNull(none.wire.readOutbound());
    }

    @Test void noTypedAudienceNoPushAndNoDeliveryForWrongFrameOrDisconnectedTarget() {
        var sender=connect(11,9001,0,VERSION,1);
        var target=connect(22,9001,1,VERSION,1);
        var req=frame(9001,VERSION,"specific","PLAYER",1);
        var result=confirmed(sender.session,req);
        hub.publish(sender.session,req,new GameCommandResult("common.room.dispatch","specific",
                Map.of("accepted",true,"audience","ROOM","targetSeatId",0))); // untyped old/replayed receipt
        hub.publish(sender.session,frame(9002,VERSION,"specific","PLAYER",1),result);
        hub.publish(sender.session,frame(9001,"old-v1","specific","PLAYER",1),result);
        assertNull(target.wire.readOutbound());
        hub.disconnected(target.wire.pipeline().firstContext());
        hub.publish(sender.session,req,result);
        assertNull(target.wire.readOutbound());
        assertNull(sender.wire.readOutbound());
    }

    @Test void authenticatedSenderReceivesReceiptAndExactRetryDoesNotRepublish() throws Exception {
        String version="chengdu1001-v1.0.0";
        var room=new GameRoomHandle(9001,1001,version,new Object(),new RoomRuntimeIdentity("r-9001",1L,9L,10L));
        var registry=GameRegistryFactory.production();
        registry.register(new GameProvider(){
            public GameDescriptor descriptor(){
                return new GameDescriptor(1001,"chengdu1001","CD1001",GameCategory.MAHJONG,
                        "mahjong:xue-zhan",RegionScope.CITY,"SC","CD",version);
            }
            public GameRoomFactory roomFactory(){return ignored->room;}
        });
        var router=new GameWebSocketRouter(registry,id->{assertEquals(9001,id);return room;},
                new WebSocketRequestGuard(TIME,Duration.ofSeconds(30)),new InMemoryIdempotencyStore<>(TIME),Duration.ofMinutes(10));
        var authorityCalls=new AtomicInteger();
        router.configureExecuteAuthority((session,frame,canonicalRoom)->{
            assertEquals(room,canonicalRoom);
            assertTrue(GameCommandRequest.isEphemeralRoomChat(frame.msgId(),frame.body()));
            var identity=new RoomOrchestrator.RoomIdentity(9001,"r-9001",1001,"chengdu1001",version,1L,9L,10L);
            if(authorityCalls.getAndIncrement()>0)return new RoomOrchestrator.ExecuteResult(identity,
                new GameCommandResult(frame.msgId(),frame.requestId(),Map.of("accepted",true,"messageId",frame.requestId())),true);
            return new RoomOrchestrator.ExecuteResult(identity,confirmed(session,frame));
        });
        var target=connect(22,9001,1,version,1);
        var third=connect(33,9001,2,version,1);
        var sender=new EmbeddedChannel(DefaultChannelId.newInstance(),true,false,new GatewayWebSocketFrameHandler(
                new ConnectionIdentity(11,"test-device","https://game.example","test-page"),router,
                (principal,frame)->new GatewayWebSocketFrameHandler.SessionBinding(principal.userId(),
                    new ConnectionSession("11","9001",0,version,0)), hub,json,TIME));
        channels.add(sender);
        for(int sequence=1;sequence<=2;sequence++){
            var request=new WebSocketFrame("common.room.dispatch","matching-request",sequence,"9001",1,version,TIME.millis(),
                    Map.of("action","magic_expression","audience","PLAYER","targetSeatId",1,"expressionId",7));
            sender.writeInbound(new TextWebSocketFrame(json.writeValueAsString(request)));
            TextWebSocketFrame wire=sender.readOutbound();
            assertNotNull(wire);
            try {
                var response=json.readTree(wire.text());
                assertEquals("resp",response.path("kind").asText());
                assertEquals(0,response.path("code").asInt());
                assertEquals(sequence==1?"OK":"replayed",response.path("message").asText());
                assertEquals("matching-request",response.path("body").path("messageId").asText());
            }finally{wire.release();}
            assertNull(sender.readOutbound(),"no targeted push for the sender");
            if(sequence==1){
                TextWebSocketFrame delivered=target.wire.readOutbound();
                assertNotNull(delivered);
                try{
                    var push=json.readTree(delivered.text());
                    assertEquals("room.magic_expression",push.path("msgId").asText());
                    assertEquals("PLAYER",push.path("body").path("audience").asText());
                }finally{delivered.release();}
            }
            assertNull(target.wire.readOutbound(),"one delivery, not repeated by the retry");
            assertNull(third.wire.readOutbound());
        }
    }

    @Test void waitingRoundZeroFramesDeliverEverySocialActionBeforeReadyAndRejectNonSeatedSending() throws Exception {
        String version="chengdu1001-v1.0.0";
        var room=new GameRoomHandle(9001,1001,version,new Object(),new RoomRuntimeIdentity("waiting-room",1L,9L,0L));
        var registry=GameRegistryFactory.production();
        registry.register(new GameProvider(){
            public GameDescriptor descriptor(){
                return new GameDescriptor(1001,"chengdu1001","CD1001",GameCategory.MAHJONG,
                        "mahjong:xue-zhan",RegionScope.CITY,"SC","CD",version);
            }
            public GameRoomFactory roomFactory(){return ignored->room;}
        });
        var router=new GameWebSocketRouter(registry,id->{assertEquals(room.roomId(),id);return room;},
                new WebSocketRequestGuard(TIME,Duration.ofSeconds(30)),new InMemoryIdempotencyStore<>(TIME),Duration.ofMinutes(10));
        var roster=new RoomSocialDispatch.Roster(Map.of(0,11L,1,22L),List.of(44L),true,true);
        router.configureExecuteAuthority((session,frame,canonicalRoom)->{
            assertEquals(0,frame.roundNo());
            assertEquals(0,room.runtimeIdentity().stateVersion());
            var identity=new RoomOrchestrator.RoomIdentity(9001,"waiting-room",1001,"chengdu1001",version,1L,9L,0L);
            var command=new GameCommandRequest(frame.msgId(),frame.requestId(),frame.seq(),9001,
                    frame.roundNo(),frame.playVersion(),session.userId(),session.seatId(),frame.body());
            return new RoomOrchestrator.ExecuteResult(identity,RoomSocialDispatch.accept(
                    RoomSocialDispatch.Action.fromDispatch(frame.msgId(),frame.body()),
                    RoomSocialDispatch.bindCurrentSeat(command,roster),roster));
        });
        var sender=authenticated(router,11,0,version);
        var peer=connect(22,9001,1,version,1);
        var observer=authenticated(router,44,-1,version);
        var nonmember=authenticated(router,55,-1,version);
        var controls=List.of(
            Map.<String,Object>of("action","quick_text","quickId",1,"content","你好"),
            Map.<String,Object>of("action","quick_text","quickId",107,"content",""),
            Map.<String,Object>of("action","magic_expression","targetSeatId",0,"expressionId",7,"audience","ROOM"),
            Map.<String,Object>of("action","magic_expression","targetSeatId",1,"expressionId",7,"audience","PLAYER"));
        for(int i=0;i<controls.size();i++){
            String id="waiting-"+i;
            var request=new WebSocketFrame("common.room.dispatch",id,i+1,"9001",0,version,TIME.millis(),controls.get(i));
            sender.writeInbound(new TextWebSocketFrame(json.writeValueAsString(request)));
            JsonNode response=outbound(sender);
            assertEquals(0,response.path("code").asInt());
            assertEquals(id,response.path("body").path("messageId").asText());
            JsonNode received=outbound(peer.wire);
            assertEquals(i<2?"room.quick_text":"room.magic_expression",received.path("msgId").asText());
            assertEquals(id,received.path("body").path("messageId").asText());
            if(i>=2) assertNull(sender.readOutbound(),"magic never sends a push back to the sender");
            else assertEquals(id,outbound(sender).path("body").path("messageId").asText());
            assertNull(nonmember.readOutbound());
        }
        for(var unseated:List.of(observer,nonmember)){
            var request=new WebSocketFrame("common.room.dispatch","forbidden",1,"9001",0,version,TIME.millis(),controls.get(1));
            unseated.writeInbound(new TextWebSocketFrame(json.writeValueAsString(request)));
            assertNotEquals(0,outbound(unseated).path("code").asInt());
            assertNull(sender.readOutbound());
            assertNull(peer.wire.readOutbound());
        }
        hub.disconnected(peer.wire.pipeline().firstContext());
        var request=new WebSocketFrame("common.room.dispatch","peer-disconnected",5,"9001",0,version,TIME.millis(),controls.get(3));
        sender.writeInbound(new TextWebSocketFrame(json.writeValueAsString(request)));
        assertEquals(0,outbound(sender).path("code").asInt());
        assertNull(peer.wire.readOutbound());
    }

    private EmbeddedChannel authenticated(GameWebSocketRouter router,long account,int seat,String version){
        var channel=new EmbeddedChannel(DefaultChannelId.newInstance(),true,false,new GatewayWebSocketFrameHandler(
                new ConnectionIdentity(account,"test-device","https://game.example","test-page"),router,
                (principal,frame)->new GatewayWebSocketFrameHandler.SessionBinding(principal.userId(),
                    new ConnectionSession(Long.toString(principal.userId()),"9001",seat,version,0)), hub,json,TIME));
        channels.add(channel);
        return channel;
    }

    private JsonNode outbound(EmbeddedChannel channel)throws Exception {
        TextWebSocketFrame wire=channel.readOutbound();
        assertNotNull(wire);
        try { return json.readTree(wire.text()); }
        finally { wire.release(); }
    }

    @Test void magicProbeRequiresWiredAudienceAuthorityAndTheCurrentRoomTicketSocket() throws Exception {
        var router=new GameWebSocketRouter(GameRegistryFactory.production(),id->fail("heartbeat must not access rooms"),
                new WebSocketRequestGuard(TIME,Duration.ofSeconds(30)),new InMemoryIdempotencyStore<>(TIME),Duration.ofMinutes(10));
        var hall=probeSocket(router,new ConnectionIdentity(11,"test-device","https://game.example","test-page"),
                "9001",VERSION,1,false);
        var account=roomTicket(11,9001,0,VERSION);
        var prior=probeSocket(router,account,"9001",VERSION,1,true);
        var notYetBound=probeSocket(router,account,"9001",VERSION,2,false);
        var nonmatching=probeSocket(router,roomTicket(33,9002,0,"other-v2"),"9002",VERSION,1,true);
        var sequenced=probeSocket(router,roomTicket(22,9002,1,"other-v2"),"9002","other-v2",1,true);

        assertFalse(heartbeat(prior,1,1).has("magicAudienceVersion"),"an unpaired Gateway stays old-compatible");
        hub.enableScopedMagicAudience();
        assertThrows(IllegalStateException.class,hub::enableScopedMagicAudience);

        assertFalse(heartbeat(hall,1,1).has("magicAudienceVersion"),"a Hall/account ticket does not advertise");
        assertFalse(heartbeat(notYetBound,1,1).has("magicAudienceVersion"),"an unregistered room socket does not advertise");
        assertFalse(heartbeat(nonmatching,1,1).has("magicAudienceVersion"),"ticket and resolved room version must agree");

        var didNegotiate=heartbeat(prior,2,1);
        assertEquals(1,didNegotiate.path("magicAudienceVersion").asInt());
        assertEquals("9001",didNegotiate.path("roomId").asText());
        assertEquals(VERSION,didNegotiate.path("playVersion").asText());
        assertFalse(didNegotiate.has("recipients"));
        assertFalse(didNegotiate.has("accountId"));
        assertFalse(heartbeat(prior,3,null).has("magicAudienceVersion"),"ordinary heartbeat responds unchanged");
        assertFalse(heartbeat(prior,4,"1").has("magicAudienceVersion"),"not a loose string/numeric opt in");
        assertEquals("9002",heartbeat(sequenced,1,1).path("roomId").asText());

        var newSocket=probeSocket(router,account,"9001",VERSION,2,true);
        assertFalse(heartbeat(prior,5,1).has("magicAudienceVersion"),"superseded socket cannot get fresh proof");
        assertEquals(didNegotiate,heartbeat(newSocket,1,1));
        newSocket.close();
        assertFalse(heartbeat(prior,6,1).has("magicAudienceVersion"),"old socket does not become eligible after replacement closes");
    }

    private static ConnectionIdentity roomTicket(long account,long room,int seat,String version) {
        return new ConnectionIdentity(account,"test-device","https://game.example","test-session",1,"test-page",room,seat,version);
    }

    private EmbeddedChannel probeSocket(GameWebSocketRouter router,ConnectionIdentity ticket,
            String room,String version,long generation,boolean activate) {
        var handler=new GatewayWebSocketFrameHandler(ticket,router,
                (principal,frame)->new GatewayWebSocketFrameHandler.SessionBinding(principal.userId(),
                    new ConnectionSession(Long.toString(principal.userId()),room,
                            principal.seatId()==null?-1:principal.seatId(),
                            version,0,"probe-"+principal.userId()+"-"+generation,generation)),
                hub,json,TIME);
        var wire=new EmbeddedChannel(DefaultChannelId.newInstance(),true,false,handler);
        channels.add(wire);
        if(activate)handler.activateRoomScope(wire.pipeline().firstContext());
        return wire;
    }

    private JsonNode heartbeat(EmbeddedChannel wire,long sequence,Object version)throws Exception {
        var body=version==null?Map.of("clientTime",TIME.millis()):Map.of("magicAudienceProbe",version);
        var request=new WebSocketFrame("gateway.heartbeat","probe-"+sequence,sequence,null,0,null,TIME.millis(),
                Map.of("action","gateway.heartbeat","payload",body));
        wire.writeInbound(new TextWebSocketFrame(json.writeValueAsString(request)));
        JsonNode response=outbound(wire);
        assertEquals("resp",response.path("kind").asText()); assertEquals("gateway.heartbeat",response.path("msgId").asText());
        assertEquals(0,response.path("code").asInt()); assertEquals(sequence,response.path("seq").asLong());
        assertEquals(request.requestId(),response.path("requestId").asText());
        assertEquals(request.traceId(),response.path("traceId").asText());
        assertNull(wire.readOutbound(),"a probe never emits a room event");
        return response.path("body");
    }

    @Test void chatEmojiUsesOnlyRosterAndRejectsMagicDeliveryOnChatFrame() throws Exception {
        var sender=connect(11,9001,0,VERSION,1);
        var peer=connect(22,9001,1,VERSION,1);
        var waiting=connect(77,9001,-1,VERSION,1);
        var observer=connect(44,9001,-1,VERSION,1);
        var quick=new WebSocketFrame("common.room.dispatch","same-id",4,"9001",1,VERSION,TIME.millis(),
                Map.of("action","quick_text","quickId",107,"content",""));
        var magic=frame(9001,VERSION,"same-id","ROOM",0);
        hub.publish(sender.session,quick,confirmed(sender.session,magic));
        assertNull(peer.wire.readOutbound(),"authority action must match wire dispatch");
        hub.publish(sender.session,quick,confirmed(sender.session,quick));
        for (var received:List.of(sender,peer,observer)) {
            TextWebSocketFrame wire=received.wire.readOutbound();
            assertNotNull(wire);
            try {
                var push=json.readTree(wire.text());
                assertEquals("room.quick_text",push.path("msgId").asText());
                assertEquals(107,push.path("body").path("quickId").asInt());
                assertFalse(push.path("body").has("recipients"));
            } finally { wire.release(); }
        }
        assertNull(waiting.wire.readOutbound());
    }

    private static WebSocketFrame frame(long room,String version,String id,String audience,int to) {
        return new WebSocketFrame("common.room.dispatch",id,3,Long.toString(room),1,version,TIME.millis(),
                Map.of("action","magic_expression","audience",audience,"targetSeatId",to,"expressionId",7));
    }
    private static GameCommandResult confirmed(ConnectionSession sender,WebSocketFrame request) {
        return RoomSocialDispatch.accept(RoomSocialDispatch.Action.fromDispatch(request.msgId(),request.body()),
                new GameCommandRequest(request.msgId(),request.requestId(),request.seq(),
                    Long.parseLong(sender.roomId()),request.roundNo(),request.playVersion(),sender.userId(),sender.seatId(),request.body()),
                new RoomSocialDispatch.Roster(SEATS,OBSERVERS,true,true));
    }
    private Bound connect(long id,long room,int seat,String version,long generation) {
        var wire=new EmbeddedChannel(DefaultChannelId.newInstance(),true,false,new ChannelInboundHandlerAdapter());
        channels.add(wire);
        var session=new ConnectionSession(Long.toString(id),Long.toString(room),seat,version,0,"synthetic-"+id+"-"+generation,generation);
        hub.connected(wire.pipeline().firstContext(),new ConnectionIdentity(id,"test-device","https://game.example","test-page"),session);
        return new Bound(wire,session);
    }
    private void assertEvent(Bound target,String audience,int seat)throws Exception {
        TextWebSocketFrame wire=target.wire.readOutbound();
        assertNotNull(wire);
        try{
            JsonNode event=json.readTree(wire.text());
            assertEquals("push",event.path("kind").asText());
            assertEquals("room.magic_expression",event.path("msgId").asText());
            assertEquals(VERSION,event.path("playVersion").asText());
            assertEquals(audience,event.path("body").path("audience").asText());
            assertEquals(1,event.path("body").path("magicAudienceVersion").asInt());
            assertEquals(target.session.roomId(),event.path("body").path("roomId").asText());
            assertEquals(seat,event.path("body").path("targetSeatId").asInt());
            assertFalse(event.path("body").has("roomSocialDelivery"));
            assertFalse(event.path("body").has("recipients"));
        }finally{wire.release();}
    }
    private record Bound(EmbeddedChannel wire,ConnectionSession session){}
}
