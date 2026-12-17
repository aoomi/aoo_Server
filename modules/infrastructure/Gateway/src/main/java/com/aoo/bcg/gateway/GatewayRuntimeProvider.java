package com.aoo.bcg.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import javax.sql.DataSource;
import java.time.Clock;
import java.util.Map;

/** Production assembly SPI. A Gateway process must have exactly one real authority runtime provider. */
public interface GatewayRuntimeProvider {
    Runtime create(DataSource source, ObjectMapper json, Clock clock);
    /**
     * Stable, deliberately non-diagnostic readiness result.  Implementations
     * must fail closed; the public route never exposes provider/database
     * details through this value.
     */
    record Readiness(boolean ready, String code) {
        public Readiness {
            if (code == null || code.isBlank() || !code.matches("[A-Z0-9_]+")) {
                throw new IllegalArgumentException("invalid readiness code");
            }
        }

        public static Readiness readyResult() {
            return new Readiness(true, "READY");
        }

        public static Readiness notReady() {
            return new Readiness(false, "ROOM_AUTHORITY_NOT_READY");
        }
    }

    /** Use the exact mode verified before constructing the authority. */
    default Runtime create(DataSource source,ObjectMapper json,Clock clock,DataSource seatGuardSource,
                           com.aoo.bcg.common.authority.WaitingSwitchRollout mode){
        if(mode.servesReceipts())throw new IllegalStateException("verified waiting switch provider required");
        return create(source,json,clock,seatGuardSource);
    }

    /** V1 optional operator installation, never substitutes the ordinary runtime provider. */
    default Runtime create(DataSource source,ObjectMapper json,Clock clock,DataSource seatGuardSource){
        if(seatGuardSource!=null)throw new IllegalStateException("waiting switch provider was not installed");
        return create(source,json,clock);
    }

    record Runtime(GameWebSocketRouter router, GatewayWebSocketFrameHandler.SessionResolver sessions,
                   GatewayWebSocketFrameHandler.BroadcastSink broadcasts,
                   GatewayWebSocketFrameHandler.NonRoomDispatcher nonRoom,
                   GatewayWebSocketFrameHandler.HandoffOwnerRegistrar handoffOwnerRegistrar,
                   RoomAuthority authority,GatewayWebSocketFrameHandler.RoomContinuation continuation,
                   RoomPortraitLease roomPortraits,
                   GatewayWebSocketFrameHandler.RoomMaskedPlayerIds roomMaskedPlayerIds) {
        public Runtime {
            java.util.Objects.requireNonNull(router);java.util.Objects.requireNonNull(sessions);
            java.util.Objects.requireNonNull(broadcasts);java.util.Objects.requireNonNull(nonRoom);
            java.util.Objects.requireNonNull(handoffOwnerRegistrar);java.util.Objects.requireNonNull(authority);
            java.util.Objects.requireNonNull(continuation);
        }
        public Runtime(GameWebSocketRouter router, GatewayWebSocketFrameHandler.SessionResolver sessions,
                       GatewayWebSocketFrameHandler.BroadcastSink broadcasts,
                       GatewayWebSocketFrameHandler.NonRoomDispatcher nonRoom,
                       GatewayWebSocketFrameHandler.HandoffOwnerRegistrar owner,
                       RoomAuthority authority, GatewayWebSocketFrameHandler.RoomContinuation continuation,
                       RoomPortraitLease portraits) {
            this(router,sessions,broadcasts,nonRoom,owner,authority,continuation,portraits,null);
        }
        public Runtime(GameWebSocketRouter router, GatewayWebSocketFrameHandler.SessionResolver sessions,
                       GatewayWebSocketFrameHandler.BroadcastSink broadcasts,
                       GatewayWebSocketFrameHandler.NonRoomDispatcher nonRoom,
                       GatewayWebSocketFrameHandler.HandoffOwnerRegistrar owner,
                       RoomAuthority authority, GatewayWebSocketFrameHandler.RoomContinuation continuation) {
            this(router,sessions,broadcasts,nonRoom,owner,authority,continuation,null);
        }

        public Runtime(GameWebSocketRouter router,GatewayWebSocketFrameHandler.SessionResolver sessions,
                       GatewayWebSocketFrameHandler.BroadcastSink broadcasts,
                       GatewayWebSocketFrameHandler.NonRoomDispatcher nonRoom,
                       GatewayWebSocketFrameHandler.HandoffOwnerRegistrar handoffOwnerRegistrar,
                       RoomAuthority authority){
            this(router,sessions,broadcasts,nonRoom,handoffOwnerRegistrar,authority,
                    GatewayWebSocketFrameHandler.RoomContinuation.disabled());
        }

        public Runtime(GameWebSocketRouter router, GatewayWebSocketFrameHandler.SessionResolver sessions,
                       GatewayWebSocketFrameHandler.BroadcastSink broadcasts,
                       GatewayWebSocketFrameHandler.NonRoomDispatcher nonRoom, RoomAuthority authority) {
            this(router, sessions, broadcasts, nonRoom,
                    GatewayWebSocketFrameHandler.HandoffOwnerRegistrar.none(), authority);
        }
        GatewayWebSocketFrameHandler.Factory factory(ObjectMapper json,Clock clock) {
            return identity -> new GatewayWebSocketFrameHandler(identity,router,sessions,broadcasts,
                    nonRoom,handoffOwnerRegistrar,json,clock,continuation).roomPortraits(roomPortraits)
                    .roomMaskedPlayerIds(roomMaskedPlayerIds);
        }
    }
    interface RoomAuthority extends AutoCloseable {
        Map<String,Object> create(Map<String,Object> command);
        Map<String,Object> recover(Map<String,Object> command);
        /** Typed destroy adapter; the map must carry the complete expected room identity. */
        default Map<String,Object> destroy(Map<String,Object> command) {
            throw new IllegalStateException("ROOM_AUTHORITY_TYPED_DESTROY_REQUIRED");
        }
        Map<String,Object> join(Map<String,Object> command);
        Map<String,Object> leave(Map<String,Object> command);
        void remove(long roomId,long fencingToken);
        default void mountWaitingSwitchInternal(com.sun.net.httpserver.HttpServer server,ObjectMapper json,String token) {}
        /** Read-only bounded health probe. The default is fail-closed. */
        default Readiness readiness() { return Readiness.notReady(); }
        @Override default void close() { }
    }
}
