package com.aoo.bcg.gateway;

import com.aoo.bcg.common.idempotency.InMemoryIdempotencyStore;
import com.aoo.bcg.gamespi.GameRegistryFactory;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

final class GatewayMahjongRematchSocketTest {
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final Clock CLOCK=Clock.fixed(Instant.parse("2026-12-11T00:00:00Z"),ZoneOffset.UTC);
    private static final String VERSION="mahjong1000-v1.0.0",KEY="mahjong-rematch-ready:105026:205026:100";

    @Test void summaryHeartbeatUsesBoundRoomTicketNotAClientSuppliedAuthorityEnvelope()throws Exception{
        AtomicInteger opened=new AtomicInteger(),closed=new AtomicInteger();
        var continuation=new GatewayWebSocketFrameHandler.RoomContinuation(){
            public boolean summary(ConnectionIdentity identity,ConnectionSession session){
                assertEquals("session-100",identity.sessionId());assertEquals("test-connection",session.connectionId());
                assertEquals(3,session.generation());opened.incrementAndGet();return true;
            }
            public void summaryClosed(ConnectionIdentity identity,ConnectionSession session){closed.incrementAndGet();}
        };
        var handler=handler(continuation,new AtomicInteger());
        var socket=new EmbeddedChannel(handler);
        try{
            handler.activateRoomScope(socket.pipeline().context(handler));
            var wrong=heartbeat(socket,1,105026);
            assertEquals(false,((Map<?,?>)wrong.get("body")).get("rematchSummaryAvailable"));
            var current=heartbeat(socket,2,205026);
            assertEquals(true,((Map<?,?>)current.get("body")).get("rematchSummaryAvailable"));
            assertEquals(1,opened.get());
        }finally{socket.finishAndReleaseAll();}
        assertEquals(1,closed.get());
    }

    @Test void readyTicketStillRequiresSameRoomSameRoundAndExplicitGrant()throws Exception{
        AtomicInteger routed=new AtomicInteger(),checks=new AtomicInteger();
        var handler=handler(new GatewayWebSocketFrameHandler.RoomContinuation(){
            public boolean permitsFirstReady(ConnectionIdentity identity,ConnectionSession session,String requestId){
                checks.incrementAndGet();assertEquals("session-100",identity.sessionId());return KEY.equals(requestId);
            }
        },routed);
        var socket=new EmbeddedChannel(handler);
        try{
            handler.activateRoomScope(socket.pipeline().context(handler));
            ready(socket,1,"205027",0,KEY);assertEquals(0,checks.get());assertEquals(0,routed.get());
            ready(socket,2,"205026",1,KEY);assertEquals(0,checks.get());assertEquals(0,routed.get());
            ready(socket,3,"205026",0,KEY+"-forged");assertEquals(1,checks.get());assertEquals(0,routed.get());
            ready(socket,4,"205026",0,KEY);
            assertEquals(2,checks.get());assertTrue(routed.get()>0,"valid frame continues through real Gateway router");
        }finally{socket.finishAndReleaseAll();}
        var disabled=handler(GatewayWebSocketFrameHandler.RoomContinuation.disabled(),new AtomicInteger());
        var disabledSocket=new EmbeddedChannel(disabled);
        try{
            disabled.activateRoomScope(disabledSocket.pipeline().context(disabled));
            assertEquals(false,((Map<?,?>)heartbeat(disabledSocket,1,205026).get("body")).get("rematchSummaryAvailable"));
        }finally{disabledSocket.finishAndReleaseAll();}
    }

    private static GatewayWebSocketFrameHandler handler(GatewayWebSocketFrameHandler.RoomContinuation opt,AtomicInteger lookup){
        var router=new GameWebSocketRouter(GameRegistryFactory.compatibility(),r->{lookup.incrementAndGet();throw new IllegalArgumentException("room does not exist: test fixture");},
                new WebSocketRequestGuard(CLOCK,Duration.ofSeconds(30)),new InMemoryIdempotencyStore<>(CLOCK),Duration.ofHours(24));
        var identity=new ConnectionIdentity(100,"device","https://example.test","session-100",2,"page",205026L,0,VERSION);
        return new GatewayWebSocketFrameHandler(identity,router,(principal,frame)->new GatewayWebSocketFrameHandler.SessionBinding(
            principal.userId(),new ConnectionSession("100",frame.roomId(),0,VERSION,0,"test-connection",3)),
            GatewayWebSocketFrameHandler.BroadcastSink.none(),GatewayWebSocketFrameHandler.NonRoomDispatcher.rejecting(),
            GatewayWebSocketFrameHandler.HandoffOwnerRegistrar.none(),JSON,CLOCK,opt);
    }
    private static Map<?,?> heartbeat(EmbeddedChannel socket,long seq,int id)throws Exception{
        return send(socket,new WebSocketFrame("gateway.heartbeat","hb-"+seq,seq,null,0,null,CLOCK.millis(),
                Map.of("action","gateway.heartbeat","payload",Map.of("rematchSummaryRoomId",id))));
    }
    private static void ready(EmbeddedChannel socket,long seq,String room,int round,String key)throws Exception{
        var reply=send(socket,new WebSocketFrame("common.room.ready_req",key,seq,room,round,VERSION,CLOCK.millis(),
                Map.of("roomId",Long.valueOf(room),"roundNo",round,"playVersion",VERSION)));
        assertNotEquals(0,reply.get("code"),"there is deliberately no room runtime in this transport-only fixture");
    }
    private static Map<?,?> send(EmbeddedChannel socket,WebSocketFrame frame)throws Exception{
        socket.writeInbound(new TextWebSocketFrame(JSON.writeValueAsString(frame)));
        TextWebSocketFrame response=socket.readOutbound();
        assertNotNull(response);
        try{return JSON.readValue(response.text(),Map.class);}finally{response.release();}
    }
}
