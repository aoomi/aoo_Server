package com.aoo.bcg.gateway;

import com.aoo.bcg.common.error.ErrorCodeCatalog;

import com.aoo.bcg.gamespi.GameCommandResult;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.CloseWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PingWebSocketFrame;
import io.netty.handler.codec.http.websocketx.PongWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketCloseStatus;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** Post-upgrade V2 frame adapter. It owns transport concerns only and delegates every command to the real router. */
public final class GatewayWebSocketFrameHandler extends SimpleChannelInboundHandler<io.netty.handler.codec.http.websocketx.WebSocketFrame> {
    @FunctionalInterface public interface SessionResolver {
        SessionBinding resolve(ConnectionIdentity identity, WebSocketFrame frame);
    }
    public record SessionBinding(long accountId,ConnectionSession session) {
        public SessionBinding { if(accountId<=0)throw new IllegalArgumentException("invalid account binding");Objects.requireNonNull(session); }
    }
    @FunctionalInterface public interface BroadcastSink {
        Iterable<Broadcast> publish(ConnectionSession session, WebSocketFrame request, GameCommandResult result);
        default void connected(ChannelHandlerContext context,ConnectionIdentity identity,ConnectionSession session){}
        default void disconnected(ChannelHandlerContext context){}
        default int scopedMagicAudienceVersion(ChannelHandlerContext context,ConnectionSession session){return 0;}
        static BroadcastSink none() { return (session, request, result) -> java.util.List.of(); }
    }
    public record Broadcast(String msgId,String requestId,Map<String,Object> body) {
        public Broadcast { if(msgId==null||msgId.isBlank()||requestId==null||requestId.isBlank())throw new IllegalArgumentException("invalid broadcast");body=Map.copyOf(body==null?Map.of():body); }
    }
    @FunctionalInterface public interface Factory {
        GatewayWebSocketFrameHandler create(ConnectionIdentity identity);
    }
    @FunctionalInterface public interface NonRoomDispatcher {
        Object dispatch(ConnectionIdentity identity, WebSocketFrame frame);
        static NonRoomDispatcher rejecting() { return (identity, frame) -> { throw new IllegalArgumentException("non-room message is unsupported"); }; }
    }
    /**
     * Registers the authenticated transport connection as the current handoff
     * owner. Implementations are authoritative and must reject stale or
     * conflicting registrations; the handler deliberately has no fallback.
     */
    @FunctionalInterface public interface HandoffOwnerRegistrar {
        void register(ConnectionIdentity identity, ConnectionSession session);
        static HandoffOwnerRegistrar none() { return (identity, session) -> { }; }
    }

    /** Optional scoped continuation hook. Ordinary heartbeats and READY traffic do not use it. */
    public interface RoomContinuation {
        default boolean summary(ConnectionIdentity identity,ConnectionSession session){return false;}
        default void summaryClosed(ConnectionIdentity identity,ConnectionSession session){}
        default boolean permitsFirstReady(ConnectionIdentity identity,ConnectionSession session,String requestId){return false;}
        static RoomContinuation disabled(){return new RoomContinuation(){};}
    }

    private static final TypeReference<Map<String,Object>> MAP = new TypeReference<>() { };
    private final ConnectionIdentity identity;
    private final GameWebSocketRouter router;
    private final SessionResolver sessions;
    private final BroadcastSink broadcasts;
    private final NonRoomDispatcher nonRoom;
    private final HandoffOwnerRegistrar handoffOwnerRegistrar;
    private final RoomContinuation continuation;
    private RoomPortraitLease portraits;
    @FunctionalInterface
    public interface RoomMaskedPlayerIds {
        String read(ConnectionIdentity viewer, ConnectionSession binding, int targetSeat, long expectedOccupant);
    }
    private RoomMaskedPlayerIds maskedPlayerIds;
    public GatewayWebSocketFrameHandler roomMaskedPlayerIds(RoomMaskedPlayerIds reader) {
        if (session != null) throw new IllegalStateException("scope already active");
        maskedPlayerIds = reader;
        return this;
    }
    /** Opt in only after the production authority has wired a read-only album port. */
    public GatewayWebSocketFrameHandler roomPortraits(RoomPortraitLease scoped) {
        if (session != null) throw new IllegalStateException("scope already active");
        portraits = scoped;
        return this;
    }
    private boolean summaryReported;
    private final ObjectMapper json;
    private final Clock clock;
    private ConnectionSession session;
    /** Client sequence is connection-scoped across heartbeat, account and room traffic. */
    private long lastSequence;

    /** Registers a room-ticket socket before its first command so peer mutations can already reach it. */
    public void activateRoomScope(ChannelHandlerContext ctx) {
        if(session!=null||!identity.roomScoped())return;
        String requestId="room-socket-bind:"+ctx.channel().id().asShortText();
        WebSocketFrame bindingFrame=new WebSocketFrame("common.room.state_req",requestId,1,
                Long.toString(identity.roomId()),0,identity.playVersion(),clock.millis(),Map.of());
        SessionBinding binding=sessions.resolve(identity,bindingFrame);
        session=bindAuthenticatedRoomSession(binding);
        broadcasts.connected(ctx,identity,session);
        System.out.printf("gateway room socket bound roomId=%d playerId=%d seatId=%d playVersion=%s connectionId=%s generation=%d%n",
                identity.roomId(),identity.userId(),identity.seatId(),identity.playVersion(),session.connectionId(),session.generation());
    }

    public GatewayWebSocketFrameHandler(ConnectionIdentity identity, GameWebSocketRouter router,
            SessionResolver sessions, BroadcastSink broadcasts, ObjectMapper json, Clock clock) {
        this(identity,router,sessions,broadcasts,NonRoomDispatcher.rejecting(),HandoffOwnerRegistrar.none(),json,clock);
    }

    public GatewayWebSocketFrameHandler(ConnectionIdentity identity, GameWebSocketRouter router,
            SessionResolver sessions, BroadcastSink broadcasts, NonRoomDispatcher nonRoom, ObjectMapper json, Clock clock) {
        this(identity,router,sessions,broadcasts,nonRoom,HandoffOwnerRegistrar.none(),json,clock);
    }

    public GatewayWebSocketFrameHandler(ConnectionIdentity identity, GameWebSocketRouter router,
            SessionResolver sessions, BroadcastSink broadcasts, NonRoomDispatcher nonRoom,
            HandoffOwnerRegistrar handoffOwnerRegistrar, ObjectMapper json, Clock clock) {
        this(identity,router,sessions,broadcasts,nonRoom,handoffOwnerRegistrar,json,clock,RoomContinuation.disabled());
    }

    public GatewayWebSocketFrameHandler(ConnectionIdentity identity, GameWebSocketRouter router,
            SessionResolver sessions, BroadcastSink broadcasts, NonRoomDispatcher nonRoom,
            HandoffOwnerRegistrar handoffOwnerRegistrar, ObjectMapper json, Clock clock,RoomContinuation continuation) {
        this.identity=Objects.requireNonNull(identity);this.router=Objects.requireNonNull(router);
        this.sessions=Objects.requireNonNull(sessions);this.broadcasts=Objects.requireNonNull(broadcasts);
        this.nonRoom=Objects.requireNonNull(nonRoom);
        this.handoffOwnerRegistrar=Objects.requireNonNull(handoffOwnerRegistrar);
        this.continuation=Objects.requireNonNull(continuation);
        this.json=Objects.requireNonNull(json);this.clock=Objects.requireNonNull(clock);
    }

    @Override protected void channelRead0(ChannelHandlerContext ctx, io.netty.handler.codec.http.websocketx.WebSocketFrame wire) {
        if (wire instanceof PingWebSocketFrame ping) { ctx.writeAndFlush(new PongWebSocketFrame(ping.content().retain())); return; }
        if (wire instanceof PongWebSocketFrame) return;
        if (wire instanceof CloseWebSocketFrame close) { ctx.writeAndFlush(close.retain()).addListener(ChannelFutureListener.CLOSE); return; }
        if (wire instanceof BinaryWebSocketFrame) { close(ctx, WebSocketCloseStatus.INVALID_MESSAGE_TYPE, "text JSON required"); return; }
        if (!(wire instanceof TextWebSocketFrame text)) { close(ctx, WebSocketCloseStatus.PROTOCOL_ERROR, "unsupported frame"); return; }
        WebSocketFrame request=null;
        try {
            Map<String,Object> raw=json.readValue(text.text(),MAP);
            request=json.convertValue(raw,WebSocketFrame.class);
            acceptConnectionSequence(request.seq());
            if ("gateway.heartbeat".equals(request.msgId())) {
                heartbeat(ctx, request);
                return;
            }
            if (WebSocketFrame.isNonRoomMessage(request.msgId())) {
                Object result=nonRoom.dispatch(identity, request);
                success(ctx, request, result, false);
                publishClubTemplateInvalidation(request);
                return;
            }
            if(session==null){SessionBinding binding=sessions.resolve(identity,request);session=bindAuthenticatedRoomSession(binding);broadcasts.connected(ctx,identity,session);}
            session=withLastSequence(session,request.seq()-1);
            if(request.requestId().startsWith("chengdu-rematch-ready:")
                    && (!"common.room.ready_req".equals(request.msgId()) || request.roundNo()!=0
                    || !sameTicketScope() || !session.roomId().equals(request.roomId())
                    || !session.playVersion().equals(request.playVersion()) || !continuation.permitsFirstReady(identity,session,request.requestId())))
                throw new IllegalArgumentException("ROOM_REMATCH_FIRST_READY_NOT_AUTHORIZED");
            GameWebSocketRouter.RoutedResult routed=router.route(session,request);session=routed.session();
            GameCommandResult result=routed.result();
            Map<String,Object> response=new LinkedHashMap<>();
            response.put("protocolVersion","2.0");response.put("msgId",request.msgId());response.put("kind","resp");
            response.put("requestId",request.requestId());response.put("seq",request.seq());response.put("timestamp",clock.millis());
            response.put("traceId",request.traceId());response.put("code",0);response.put("message",routed.replayed()?"replayed":"OK");
            response.put("body",result.body().asMap());
            ctx.writeAndFlush(new TextWebSocketFrame(json.writeValueAsString(response)));
            if(routed.broadcast())for(Broadcast push:broadcasts.publish(session,request,result)){
                Map<String,Object> event=new LinkedHashMap<>();event.put("protocolVersion","2.0");event.put("msgId",push.msgId());event.put("kind","push");event.put("requestId",push.requestId());event.put("seq",request.seq());event.put("timestamp",clock.millis());event.put("traceId",request.traceId());event.put("body",push.body());ctx.writeAndFlush(new TextWebSocketFrame(json.writeValueAsString(event)));
            }
        } catch (ServerAuthorityInputGuard.StateVersionConflictException failure) {
            String trace=request==null?"unknown":request.traceId(),message=request==null?"unknown":request.msgId();
            System.err.printf("gateway websocket state conflict trace=%s msgId=%s context=%s cause=%s%n",
                    trace,message,rejectedCommandContext(request),String.valueOf(failure.getMessage()));
            failure(ctx, GatewayErrorCode.ROOM_STATE_CONFLICT, request, false, userMessage(failure));
        } catch (GatewayTicketException failure) {
            String trace=request==null?"unknown":request.traceId(),message=request==null?"unknown":request.msgId();
            System.err.printf("gateway websocket ticket rejected trace=%s msgId=%s code=%s cause=%s%n",
                    trace,message,failure.code().name(),String.valueOf(failure.getMessage()));
            failure(ctx, failure.code(), request, failure.code()==GatewayErrorCode.UNAUTHORIZED);
        } catch (SecurityException failure) {
            String trace=request==null?"unknown":request.traceId(),message=request==null?"unknown":request.msgId();
            System.err.printf("gateway websocket authorization rejected trace=%s msgId=%s cause=%s%n",trace,message,String.valueOf(failure.getMessage()));
            if(request!=null&&WebSocketFrame.isNonRoomMessage(request.msgId()))
                failure(ctx, GatewayErrorCode.ROOM_ADMIN_FORBIDDEN, request, false, userMessage(failure));
            else failure(ctx, GatewayErrorCode.UNAUTHORIZED, request, true);
        } catch (GameWebSocketRouter.RequestOutcomeUnknownException failure) {
            failure(ctx, GatewayErrorCode.IDEMPOTENCY_CONFLICT, request, false);
        } catch (IllegalArgumentException failure) {
            String trace=request==null?"unknown":request.traceId(),message=request==null?"unknown":request.msgId();
            System.err.printf("gateway websocket request rejected trace=%s msgId=%s context=%s cause=%s%n",
                    trace,message,rejectedCommandContext(request),String.valueOf(failure.getMessage()));
            GatewayErrorCode code=classifyFailure(failure,request);
            failure(ctx, code, request, request==null||code==GatewayErrorCode.VERSION_INCOMPATIBLE&&request==null, userMessage(failure));
        } catch (Exception failure) {
            String trace=request==null?"unknown":request.traceId(),message=request==null?"unknown":request.msgId();
            System.err.printf("gateway websocket command failed trace=%s msgId=%s cause=%s:%s%n",trace,message,
                    failure.getClass().getSimpleName(),String.valueOf(failure.getMessage()));
            failure.printStackTrace(System.err);
            GatewayErrorCode code=classifyFailure(failure,request);
            failure(ctx, code, request, false, userMessage(failure));
        }
    }

    private ConnectionSession bindAuthenticatedRoomSession(SessionBinding binding) {
        if(binding.accountId()!=identity.userId())throw new SecurityException("ticket/session identity mismatch");
        ConnectionSession resolved=binding.session();
        if(identity.roomScoped())handoffOwnerRegistrar.register(identity,resolved);
        return resolved;
    }

    /** Stable, non-sensitive evidence for rejected room commands. */
    private static Map<String,Object> rejectedCommandContext(WebSocketFrame request) {
        if(request==null)return Map.of();
        Map<String,Object> result=new LinkedHashMap<>();
        result.put("roomId",request.roomId());
        result.put("roundNo",request.roundNo());
        copyDiagnosticFields(request.body(),result);
        Object payload=request.body().get("payload");
        if(payload instanceof Map<?,?> nested)copyDiagnosticFields(nested,result);
        return result;
    }

    private static void copyDiagnosticFields(Map<?,?> source,Map<String,Object> target) {
        for(String key:new String[]{"action","operationId","stateVersion","trickId","pos","seat","opCardType","cards"}) {
            Object value=source.get(key);
            if(value!=null)target.put(key,value);
        }
    }

    static GatewayErrorCode classifyFailure(Throwable failure, WebSocketFrame request) {
        String message=String.valueOf(failure==null?null:failure.getMessage()).toLowerCase(java.util.Locale.ROOT);
        if(request==null)return GatewayErrorCode.INVALID_ENVELOPE;
        if(message.startsWith("room does not exist:"))return GatewayErrorCode.ROUTE_NOT_FOUND;
        return GatewayErrorCode.fromRegistryCode(ErrorCodeCatalog.classify(failure, "ROOM_STATE_CONFLICT"));
    }

    @Override public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) { close(ctx,WebSocketCloseStatus.INTERNAL_SERVER_ERROR,"gateway failure"); }
    @Override public void channelInactive(ChannelHandlerContext ctx){
        try { if(summaryReported && session!=null)continuation.summaryClosed(identity,session); }
        catch(RuntimeException ignored) { /* The summary lease expires if close cannot be recorded. */ }
        finally { GatewaySessionRegistry.global().disconnected(ctx.channel());broadcasts.disconnected(ctx); }
    }

    private boolean sameTicketScope(){
        return identity.roomScoped() && session!=null && session.seatId()==identity.seatId()
                && Long.toString(identity.roomId()).equals(session.roomId())
                && Long.toString(identity.userId()).equals(session.userId())
                && identity.playVersion().equals(session.playVersion());
    }

    private void heartbeat(ChannelHandlerContext ctx, WebSocketFrame request) throws Exception {
        Object raw=request.body().get("payload");
        if (raw instanceof Map<?,?> target && target.containsKey("roomSeatIdProbe")) {
            Map<String,Object> reply = Map.of("serverTime", clock.millis());
            if (maskedPlayerIds != null && ctx.channel().isActive() && sameTicketScope()
                    && session.seatId() >= 0 && target.size() == 3
                    && Integer.valueOf(1).equals(target.get("roomSeatIdProbe"))
                    && target.get("targetSeatId") instanceof Integer seat && seat >= 0 && seat < 10
                    && seat != session.seatId()) {
                Object rawPlayer = target.get("expectedTargetPlayerId");
                if ((rawPlayer instanceof Integer || rawPlayer instanceof Long)
                        && ((Number)rawPlayer).longValue() > 0) {
                    var bound = session;
                    try {
                        var value = maskedPlayerIds.read(identity,bound,seat,((Number)rawPlayer).longValue());
                        if (value != null && value.matches("[1-9][0-9]\\*{2,251}[0-9]{2}")
                                && session == bound && ctx.channel().isActive()) {
                            reply = Map.of("serverTime",clock.millis(),"roomSeatIdVersion",1,
                                    "roomId",bound.roomId(),"playVersion",bound.playVersion(),
                                    "viewerSeatId",bound.seatId(),"targetSeatId",seat,"maskedDisplayId",value);
                        }
                    } catch (RuntimeException unavailable) { /* no fallback to an internal or unmasked ID */ }
                }
            }
            if (ctx.channel().isActive()) success(ctx,request,reply,false);
            return;
        }
        if (raw instanceof Map<?,?> profile && Integer.valueOf(1).equals(profile.get("roomPortraitProbe"))) {
            if(portraits==null || !sameTicketScope()){
                success(ctx,request,Map.of("serverTime",clock.millis()),false);
                return;
            }
            var verified=session;
            try {
                RoomPortraitLease.execute(()->{
                    Map<String,Object> response=new LinkedHashMap<>();
                    response.put("serverTime",clock.millis());
                    try {
                        var lease=portraits.issue(ctx.channel(),identity,verified);
                        response.put("roomPortraitLease",lease.token());
                        response.put("roomPortraitLeaseMs",lease.remainingMs());
                    } catch(RuntimeException denied) {
                        System.getLogger(GatewayWebSocketFrameHandler.class.getName()).log(System.Logger.Level.DEBUG, "Optional room portrait lease unavailable: {0}", denied.getClass().getSimpleName());
                    }
                    ctx.executor().execute(()->{
                        if(!ctx.channel().isActive())return;
                        try {
                            if(session==null || !session.connectionId().equals(verified.connectionId())
                                    || session.generation()!=verified.generation() || session.seatId()!=verified.seatId())
                                success(ctx,request,Map.of("serverTime",clock.millis()),false);
                            else success(ctx,request,response,false);
                        }catch(Exception ignored){/* connection already closing */}
                    });
                });
            } catch(java.util.concurrent.RejectedExecutionException busy) {
                success(ctx,request,Map.of("serverTime",clock.millis()),false);
            }
            return;
        }
        if(raw instanceof Map<?,?> summary && summary.get("rematchSummaryRoomId") instanceof Number room){
            boolean available=false;
            if(sameTicketScope() && Long.toString(room.longValue()).equals(session.roomId())){
                try{
                    if(Boolean.TRUE.equals(summary.get("rematchSummaryClose"))){
                        if(summaryReported)continuation.summaryClosed(identity,session);
                        summaryReported=false;
                    }else{
                        available=continuation.summary(identity,session);
                        summaryReported|=available;
                    }
                }catch(RuntimeException ignored){/* A pending final commit never blocks ordinary heartbeats. */}
            }
            success(ctx,request,Map.of("serverTime",clock.millis(),"rematchSummaryAvailable",available),false);
            return;
        }
        if (raw instanceof Map<?,?> probe && Integer.valueOf(GatewayRoomBroadcastHub.SCOPED_MAGIC_VERSION)
                .equals(probe.get("magicAudienceProbe")) && identity.roomScoped() && session!=null
                && Long.toString(identity.roomId()).equals(session.roomId())
                && identity.playVersion().equals(session.playVersion())
                && Long.toString(identity.userId()).equals(session.userId())) {
            int capability=broadcasts.scopedMagicAudienceVersion(ctx,session);
            if (capability==GatewayRoomBroadcastHub.SCOPED_MAGIC_VERSION) {
                success(ctx,request,Map.of("serverTime",clock.millis(),"magicAudienceVersion",capability,
                        "roomId",session.roomId(),"playVersion",session.playVersion()),false);
                return;
            }
        }
        success(ctx, request, Map.of("serverTime",clock.millis()), false);
    }

    private void publishClubTemplateInvalidation(WebSocketFrame request) {
        if(!"club.dispatch".equals(request.msgId()))return;
        String action=String.valueOf(request.body().getOrDefault("action",""));
        if(!java.util.Set.of("club.CClubCreateGameSet","club.CClubRoomCfgSave",
                "club.CClubCreateGameSetChangge","union.CUnionCreateRoom",
                "union.CUnionRoomCfgUpdate").contains(action))return;
        Object raw=request.body().get("payload");
        if(!(raw instanceof Map<?,?> payload))return;
        long clubId=number(payload.get("clubId")),unionId=number(payload.get("unionId"));
        GatewaySessionRegistry.global().publishClubRoomTemplatesChanged(clubId,unionId,action,
                request.requestId(),request.traceId(),json,clock);
    }

    private static long number(Object value) {
        if(value instanceof Number number)return number.longValue();
        try{return Long.parseLong(String.valueOf(value));}catch(Exception ignored){return 0L;}
    }

    private void acceptConnectionSequence(long sequence) {
        if(sequence!=lastSequence+1)throw new IllegalArgumentException("sequence must be continuous");
        lastSequence=sequence;
    }

    private static ConnectionSession withLastSequence(ConnectionSession value,long sequence) {
        return new ConnectionSession(value.userId(),value.roomId(),value.seatId(),value.playVersion(),sequence,
                value.connectionId(),value.generation());
    }

    private void success(ChannelHandlerContext ctx, WebSocketFrame request, Object body, boolean replayed) throws Exception {
        Map<String,Object> response=new LinkedHashMap<>();
        response.put("protocolVersion","2.0");response.put("msgId",request.msgId());response.put("kind","resp");
        response.put("requestId",request.requestId());response.put("seq",request.seq());response.put("timestamp",clock.millis());
        response.put("traceId",request.traceId());response.put("code",0);response.put("message",replayed?"replayed":"OK");
        response.put("body",body==null?Map.of():body);
        ctx.writeAndFlush(new TextWebSocketFrame(json.writeValueAsString(response)));
    }

    private void failure(ChannelHandlerContext ctx,GatewayErrorCode code,WebSocketFrame request,boolean close) {
        failure(ctx, code, request, close, code.defaultMessage());
    }

    private void failure(ChannelHandlerContext ctx,GatewayErrorCode code,WebSocketFrame request,boolean close,String message) {
        try {
            String requestId=request==null?"unknown":request.requestId(),traceId=request==null?"unknown":request.traceId(),msgId=request==null?"gateway.error":request.msgId();long seq=request==null?0:request.seq();
            Map<String,Object> response=Map.of("protocolVersion","2.0","msgId",msgId,"kind","resp",
                    "requestId",requestId,"seq",seq,"timestamp",clock.millis(),"traceId",traceId,
                    "code",code.code(),"message",message==null||message.isBlank()?code.defaultMessage():message,"body",Map.of());
            var future=ctx.writeAndFlush(new TextWebSocketFrame(json.writeValueAsString(response)));
            if(close)future.addListener(ignored -> close(ctx,WebSocketCloseStatus.POLICY_VIOLATION,code.name()));
        } catch(Exception writeFailure) {
            System.err.printf("gateway websocket error response write failed code=%s cause=%s:%s%n",
                    code.name(),writeFailure.getClass().getSimpleName(),String.valueOf(writeFailure.getMessage()));
            ctx.close();
        }
    }

    private static String userMessage(Throwable failure) {
        String message = failure.getMessage();
        if (message == null || message.isBlank()) return "房间操作失败，请重试";
        return switch (message) {
            case "not current seat" -> "当前还没轮到你操作";
            case "must beat when possible" -> "有可出的牌时不能选择不出";
            case "card not in hand" -> "所选牌不在当前手牌中";
            case "combination cannot beat previous" -> "所选牌型压不过上家";
            case "round not started" -> "牌局尚未开始";
            case "round finished" -> "本局已经结束";
            default -> message;
        };
    }
    private static void close(ChannelHandlerContext ctx,WebSocketCloseStatus status,String reason) {
        ctx.writeAndFlush(new CloseWebSocketFrame(status.code(),reason)).addListener(ChannelFutureListener.CLOSE);
    }
}
