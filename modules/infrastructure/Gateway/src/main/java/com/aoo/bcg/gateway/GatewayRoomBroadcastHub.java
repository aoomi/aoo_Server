package com.aoo.bcg.gateway;

import com.aoo.bcg.gamespi.GameCommandResult;
import com.aoo.bcg.gamespi.RoomSocialDispatch;
import com.aoo.bcg.gamespi.AuthoritativeGameSession;
import com.aoo.bcg.gamespi.CommonRoomPublicViewProvider;
import com.aoo.bcg.gamespi.protocol.ProtocolRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import com.aoo.bcg.gamespi.RoomLifecycleAuthority;
import com.aoo.bcg.gamespi.RoomMembershipLifecycle;

/** Connection-aware room broadcaster. Every recipient receives only its server-produced perspective. */
public final class GatewayRoomBroadcastHub implements GatewayWebSocketFrameHandler.BroadcastSink {
    public record Perspective(String playVersion,Map<String,Object> body){public Perspective{if(playVersion==null||playVersion.isBlank())throw new IllegalArgumentException("perspective playVersion required");java.util.Objects.requireNonNull(body);}}
    @FunctionalInterface public interface PerspectiveView { Perspective view(long roomId,long playerId); }
    private record SocialViewer(long roomId,String playVersion,long playerId) {}
    public boolean liveRoomViewer(long room,long actor) {
        return GatewaySessionRegistry.global().hasLiveRoomChannel(room,actor) || bindings.values().stream().anyMatch(b -> b.roomId()==room && (actor==0 || actor==b.playerId())
                && b.context().channel().isActive());
    }

    private record Binding(long playerId,long roomId,String playVersion,int authSeat,String connectionId,long generation,ChannelHandlerContext context){
        SocialViewer socialViewer(){return new SocialViewer(roomId,playVersion,playerId);}
    }
    private final Map<String,Binding> bindings=new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicBoolean scopedMagicAuthorityActive=new java.util.concurrent.atomic.AtomicBoolean();
    static final int SCOPED_MAGIC_VERSION=1;
    // Retain the latest generation while any older connection still exists,
    // so losing the new socket cannot make an already superseded tab eligible.
    private final Map<SocialViewer,Binding> latestSocialBindings=new ConcurrentHashMap<>();
    private final PerspectiveView views;private final ObjectMapper json;private final Clock clock;
    @FunctionalInterface public interface LifecycleCompletion { void complete(long roomId,String requestId,String traceId,String reason); }
    @FunctionalInterface public interface MembershipCompletion { void left(long roomId,long accountId,String requestId,String traceId); }
    @FunctionalInterface public interface PresenceSink { void update(long roomId,long accountId,boolean online); }
    private final AtomicReference<LifecycleCompletion> lifecycleCompletion=new AtomicReference<>((roomId,requestId,traceId,reason)->{});
    private final AtomicReference<MembershipCompletion> membershipCompletion=new AtomicReference<>((roomId,accountId,requestId,traceId)->{});
    private final AtomicReference<PresenceSink> presenceSink=new AtomicReference<>((roomId,accountId,online)->{});
    public GatewayRoomBroadcastHub(PerspectiveView views,ObjectMapper json,Clock clock){this.views=java.util.Objects.requireNonNull(views);this.json=java.util.Objects.requireNonNull(json);this.clock=java.util.Objects.requireNonNull(clock);}
    public static Map<String,Object> withCommonRoom(Map<String,Object> body,
            AuthoritativeGameSession session,long viewerPlayerId,boolean required){
        java.util.Objects.requireNonNull(body);java.util.Objects.requireNonNull(session);
        if(!(session instanceof CommonRoomPublicViewProvider provider)){
            if(required)throw new IllegalStateException("COMMON_ROOM_PUBLIC_VIEW_PROVIDER_REQUIRED");
            return body;
        }
        Map<String,Object> decorated=new LinkedHashMap<>(body);
        decorated.put("commonRoom",java.util.Objects.requireNonNull(
                provider.commonRoomPublicView(viewerPlayerId),"common room public view").asMap());
        return Map.copyOf(decorated);
    }
    @Override public void connected(ChannelHandlerContext context,ConnectionIdentity identity,ConnectionSession session){
        long room=Long.parseLong(session.roomId());
        var binding=new Binding(identity.userId(),room,session.playVersion(),session.seatId(),session.connectionId(),session.generation(),context);
        bindings.put(context.channel().id().asLongText(),binding);
        latestSocialBindings.merge(binding.socialViewer(),binding,(current,next)->current.authSeat()==next.authSeat()&&current.generation()>next.generation()?current:next);
        presenceSink.get().update(room,identity.userId(),true);
    }
    /** Opt in only when Bootstrap wired the authority that returns typed, scoped delivery. */
    public void enableScopedMagicAudience() {
        if (!scopedMagicAuthorityActive.compareAndSet(false,true))
            throw new IllegalStateException("ROOM_MAGIC_AUTHORITY_ALREADY_CONFIGURED");
    }
    @Override public int scopedMagicAudienceVersion(ChannelHandlerContext context,ConnectionSession session) {
        if (!scopedMagicAuthorityActive.get() || session==null || !context.channel().isActive()) return 0;
        Binding binding=bindings.get(context.channel().id().asLongText());
        if (binding==null || binding.context()!=context || binding.generation()!=session.generation()
                || !binding.connectionId().equals(session.connectionId())
                || !Long.toString(binding.roomId()).equals(session.roomId())
                || !binding.playVersion().equals(session.playVersion())
                || !Long.toString(binding.playerId()).equals(session.userId())
                || latestSocialBindings.get(binding.socialViewer())!=binding) return 0;
        return SCOPED_MAGIC_VERSION;
    }
    /** Post-commit only: retire exactly the original member's old room sockets. */
    public void retireWaitingSwitchSource(long room,long actor){
        for(var e:bindings.entrySet()){
            var b=e.getValue();
            if(b.roomId()!=room||b.playerId()!=actor)continue;
            if(bindings.remove(e.getKey(),b)){
                latestSocialBindings.remove(b.socialViewer(),b);
                b.context().close();
            }
        }
    }
    @Override public void disconnected(ChannelHandlerContext context){
        Binding binding=bindings.remove(context.channel().id().asLongText());
        if(binding==null)return;
        SocialViewer viewer=binding.socialViewer();
        latestSocialBindings.computeIfPresent(viewer,(key,current)->bindings.values().stream()
                .anyMatch(other->other.socialViewer().equals(key))?current:null);
        if(bindings.values().stream().noneMatch(other->other.roomId()==binding.roomId()
                &&other.playerId()==binding.playerId()&&other.context().channel().isActive()))
            presenceSink.get().update(binding.roomId(),binding.playerId(),false);
    }
    @Override public Iterable<GatewayWebSocketFrameHandler.Broadcast> publish(ConnectionSession session,WebSocketFrame request,GameCommandResult result){
        long roomId=Long.parseLong(session.roomId());
        var action=RoomSocialDispatch.Action.fromDispatch(request.msgId(),request.body());
        if (action != null) {
            publishScopedSocial(session, request, result, roomId, action);
            return java.util.List.of();
        }
        // A scoped result is never allowed to enter a generic broadcast path.
        if (result.roomSocialDelivery() != null) return java.util.List.of();
        String socialEvent=socialEvent(request);
        for(Binding binding:bindings.values())if(binding.roomId()==roomId&&binding.context().channel().isActive())try{
            Perspective perspective=socialEvent==null?views.view(roomId,binding.playerId()):null;
            if(socialEvent==null&&(perspective==null||!binding.playVersion().equals(perspective.playVersion())))continue;
            Map<String,Object> event=new LinkedHashMap<>();event.put("protocolVersion","2.0");event.put("msgId",socialEvent!=null?socialEvent:statePushId(request.msgId()));event.put("kind","push");event.put("requestId",request.requestId());event.put("seq",request.seq());event.put("timestamp",clock.millis());event.put("traceId",request.traceId());if(perspective!=null)event.put("playVersion",perspective.playVersion());event.put("body",perspective==null?result.body().asMap():perspective.body());binding.context().writeAndFlush(new TextWebSocketFrame(json.writeValueAsString(event)));
        }catch(Exception failure){System.err.println("room broadcast failed roomId="+roomId+" playerId="+binding.playerId()+" cause="+failure.getMessage());}
        if(Boolean.TRUE.equals(result.body().get(RoomLifecycleAuthority.TERMINAL_FIELD))){String reason=String.valueOf(result.body().getOrDefault(RoomLifecycleAuthority.TERMINAL_REASON_FIELD,"ROOM_DISSOLVED"));try{lifecycleCompletion.get().complete(roomId,request.requestId(),request.traceId(),reason);}catch(RuntimeException failure){System.err.println("room lifecycle completion deferred roomId="+roomId+" cause="+failure.getMessage());}}
        if(Boolean.TRUE.equals(result.body().get(RoomMembershipLifecycle.MEMBER_LEFT_FIELD))){long accountId=Long.parseLong(String.valueOf(result.body().get(RoomMembershipLifecycle.MEMBER_LEFT_ACCOUNT_ID_FIELD)));if(accountId!=Long.parseLong(session.userId()))throw new SecurityException("room membership lifecycle identity mismatch");membershipCompletion.get().left(roomId,accountId,request.requestId(),request.traceId());}
        return java.util.List.of();
    }
    private void publishScopedSocial(ConnectionSession session, WebSocketFrame request, GameCommandResult result,
                                     long roomId, RoomSocialDispatch.Action action) {
        var delivery = result.roomSocialDelivery();
        if (delivery == null || delivery.action() != action || delivery.roomId() != roomId || !session.roomId().equals(request.roomId())
                || !session.playVersion().equals(request.playVersion()) || !session.playVersion().equals(delivery.playVersion())
                || !session.userId().equals(Long.toString(delivery.senderAccountId()))
                || !request.requestId().equals(result.requestId())) return;
        // A socket is not a seat. It may be stale or may belong to an unrelated
        // observer. Only accounts admitted by the authority's roster can get this event.
        Map<String,Object> event = new LinkedHashMap<>();
        event.put("protocolVersion","2.0");event.put("msgId",action.event());event.put("kind","push");
        event.put("requestId",request.requestId());event.put("seq",request.seq());event.put("timestamp",clock.millis());
        event.put("traceId",request.traceId());event.put("playVersion",delivery.playVersion());
        Map<String,Object> body=result.body().asMap();
        if (action==RoomSocialDispatch.Action.MAGIC_EXPRESSION) {
            // A typed delivery has passed the authoritative roster and exact
            // recipient checks above. Old generic broadcasts never get this stamp.
            body=new LinkedHashMap<>(body);
            body.put("audience",delivery.audience().name());
            body.put("roomId",Long.toString(delivery.roomId()));
            body.put("magicAudienceVersion",SCOPED_MAGIC_VERSION);
        }
        event.put("body",body);
        final String encoded;
        try { encoded=json.writeValueAsString(event); }
        catch (Exception failure) {
            System.err.println("room social encoding failed roomId="+roomId+" cause="+failure.getClass().getSimpleName());
            return;
        }
        for (long accountId : delivery.recipients()) {
            var viewer=new SocialViewer(roomId,delivery.playVersion(),accountId);
            Binding binding = latestSocialBindings.get(viewer);
            if (binding == null) continue;
            var context=binding.context();
            var channel=context.channel();
            Runnable send=()->{
                if (!channel.isActive() || latestSocialBindings.get(viewer)!=binding
                        || bindings.get(channel.id().asLongText())!=binding) return;
                context.writeAndFlush(new TextWebSocketFrame(encoded));
            };
            try {
                if(context.executor().inEventLoop()) send.run();
                else context.executor().execute(send);
            }catch(RuntimeException failure){
                System.err.println("room social delivery failed roomId="+roomId+" cause="+failure.getClass().getSimpleName());
            }
        }
    }

    private static final java.util.regex.Pattern POKER_REGION_DISPATCH =
            java.util.regex.Pattern.compile("^poker\\.([A-Z]{2}[1-5][0-9]{2})\\.dispatch$");
    /**
     * Region-scoped room snapshot id is taken from the generated protocol registry: a region
     * uses `poker.&lt;CODE&gt;.state_push` only when the machine source declares both its dispatch and
     * its region snapshot; every other room command keeps `common.room.state_push`. New regions
     * therefore need no gateway change.
     */
    private static String statePushId(String msgId){
        if(msgId==null)return "common.room.state_push";
        if (ProtocolRegistry.MAHJONG_MAHJONG1000_DISPATCH.equals(msgId))
            return ProtocolRegistry.MAHJONG_MAHJONG1000_STATE_PUSH;
        java.util.regex.Matcher region=POKER_REGION_DISPATCH.matcher(msgId);
        if(!region.matches()||!com.aoo.bcg.gamespi.protocol.ProtocolRegistry.isDeclared(msgId))return "common.room.state_push";
        String regionPush="poker."+region.group(1)+".state_push";
        return com.aoo.bcg.gamespi.protocol.ProtocolRegistry.isDeclared(regionPush)?regionPush:"common.room.state_push";
    }
    private static String socialEvent(WebSocketFrame request){
        if(!"common.room.dispatch".equals(request.msgId()))return null;
        return "voice".equals(request.body().get("action")) ? "room.voice" : null;
    }
    public void configureLifecycleCompletion(LifecycleCompletion completion){if(!lifecycleCompletion.compareAndSet(lifecycleCompletion.get(),java.util.Objects.requireNonNull(completion)))throw new IllegalStateException("room lifecycle completion already configured");}
    public void configureMembershipCompletion(MembershipCompletion completion){if(!membershipCompletion.compareAndSet(membershipCompletion.get(),java.util.Objects.requireNonNull(completion)))throw new IllegalStateException("room membership completion already configured");}
    public void configurePresenceSink(PresenceSink sink){if(!presenceSink.compareAndSet(presenceSink.get(),java.util.Objects.requireNonNull(sink)))throw new IllegalStateException("room presence sink already configured");}
    public void publishAuthoritativeState(long roomId,String requestId,String traceId,long sequence){for(Binding binding:bindings.values())if(binding.roomId()==roomId&&binding.context().channel().isActive())try{Perspective perspective=views.view(roomId,binding.playerId());if(!binding.playVersion().equals(perspective.playVersion()))continue;Map<String,Object>event=new LinkedHashMap<>();event.put("protocolVersion","2.0");event.put("msgId","common.room.state_push");event.put("kind","push");event.put("requestId",requestId);event.put("seq",Math.max(1L,sequence));event.put("timestamp",clock.millis());event.put("traceId",traceId);event.put("playVersion",perspective.playVersion());event.put("body",perspective.body());binding.context().writeAndFlush(new TextWebSocketFrame(json.writeValueAsString(event)));}catch(Exception failure){System.err.println("room lifecycle broadcast failed roomId="+roomId+" playerId="+binding.playerId()+" cause="+failure.getMessage());}}
    public void publishWaitingRoomExpired(long roomId,String requestId,String traceId){for(Binding binding:bindings.values())if(binding.roomId()==roomId&&binding.context().channel().isActive())try{Map<String,Object>payload=Map.of("roomId",roomId,"reasonCode","WAITING_ROOM_EXPIRED","message","房间超过2小时未开始，已自动解散");Map<String,Object>event=GatewayEnvelopeFactory.push("common.room.auto_dissolved",requestId,1L,traceId,"common.room.auto_dissolved",payload,clock);binding.context().writeAndFlush(new TextWebSocketFrame(json.writeValueAsString(event)));}catch(Exception failure){System.err.println("room expiration broadcast failed roomId="+roomId+" playerId="+binding.playerId()+" cause="+failure.getMessage());}}
    public void publishInactiveRoomExpired(long roomId,String requestId,String traceId){for(Binding binding:bindings.values())if(binding.roomId()==roomId&&binding.context().channel().isActive())try{Map<String,Object>payload=Map.of("roomId",roomId,"reasonCode","ROOM_INACTIVITY_EXPIRED","message","房间已12小时无任何游戏操作，已自动解散");Map<String,Object>event=GatewayEnvelopeFactory.push("common.room.auto_dissolved",requestId,1L,traceId,"common.room.auto_dissolved",payload,clock);binding.context().writeAndFlush(new TextWebSocketFrame(json.writeValueAsString(event)));}catch(Exception failure){System.err.println("inactive room expiration broadcast failed roomId="+roomId+" playerId="+binding.playerId()+" cause="+failure.getMessage());}}
    /** Uses the existing authoritative room-exit event for the exact closed room. */
    public void publishFinalSettlementExpired(long roomId,String requestId,String traceId){
        for(Binding binding:bindings.values())if(binding.roomId()==roomId&&binding.context().channel().isActive())try{
            Map<String,Object> payload=Map.of("roomId",roomId,"reasonCode","FINAL_SETTLEMENT_EXPIRED","message","你已退出房间");
            Map<String,Object> event=GatewayEnvelopeFactory.push("common.room.auto_dissolved",requestId,1L,traceId,
                    "common.room.auto_dissolved",payload,clock);
            binding.context().writeAndFlush(new TextWebSocketFrame(json.writeValueAsString(event)));
        }catch(Exception failure){
            System.err.println("final room exit broadcast failed roomId="+roomId+" playerId="+binding.playerId());
        }
    }

    /** Private readiness leases for the exact native players; no credential is persisted. */
    public Map<Integer,String> currentReadinessBindings(long roomId, String playVersion, Map<Integer,Long> seats) {
        Map<Integer,String> leases = new LinkedHashMap<>();
        for (var seat : seats.entrySet()) {
            var binding = latestSocialBindings.get(new SocialViewer(roomId, playVersion, seat.getValue()));
            if (binding == null || !binding.context().channel().isActive()
                    || bindings.get(binding.context().channel().id().asLongText()) != binding) return Map.of();
            leases.put(seat.getKey(), java.util.UUID.nameUUIDFromBytes((binding.connectionId() + ":" + binding.generation())
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString());
        }
        return Map.copyOf(leases);
    }

    public int connectionCount(){return bindings.size();}
}
