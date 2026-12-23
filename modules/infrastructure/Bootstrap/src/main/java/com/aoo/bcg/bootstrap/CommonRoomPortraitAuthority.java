package com.aoo.bcg.bootstrap;

import com.aoo.bcg.gamespi.*;
import com.aoo.bcg.gateway.*;
import java.util.*;
import javax.sql.DataSource;
import java.sql.SQLException;

/** Shared native public room adapter. Never reads a game's private hands or arbitrary player ids. */
final class CommonRoomPortraitAuthority implements RoomPortraitLease.Authority {
    record Current(GameRoomHandle handle, RoomPortraitRead.Role role) {}
    // This callback must independently verify room ticket/lifecycle/current binding and (for observers)
    // the actual admitted role against the exact room's locked rule. It may never infer role from a null seat.
    @FunctionalInterface interface CurrentAuthority {
        Optional<Current> current(ConnectionIdentity identity, ConnectionSession session);
    }
    private final CurrentAuthority current;
    private final RoomPortraitRead.PublishedMedia media;

    CommonRoomPortraitAuthority(CurrentAuthority current, RoomPortraitRead.PublishedMedia media) {
        this.current=Objects.requireNonNull(current);
        this.media=Objects.requireNonNull(media);
    }

    @Override public Optional<RoomPortraitLease.Generation> current(ConnectionIdentity user, ConnectionSession session) {
        return view(user,session).map(CommonRoomPortraitAuthority::generation);
    }

    @Override public Optional<RoomPortraitLease.Bytes> read(ConnectionIdentity user, ConnectionSession session,
            RoomPortraitLease.Generation expected,int seat) {
        var start=view(user,session).filter(v->generation(v).equals(expected))
                .orElseThrow(()->new SecurityException("room portrait unavailable"));
        return new RoomPortraitRead(binding->view(user,session).filter(v->generation(v).equals(expected)),media)
                .read(start.binding(),seat).map(p->new RoomPortraitLease.Bytes(p.mime(),p.bytes()));
    }

    private Optional<RoomPortraitRead.View> view(ConnectionIdentity user,ConnectionSession room) {
        try {
            var live=current.current(user,room).orElseThrow(()->new SecurityException("room portrait unavailable"));
            var generation=live.handle().runtimeIdentity();
            if(generation==null||!Long.toString(live.handle().roomId()).equals(room.roomId())
                    ||!live.handle().playVersion().equals(room.playVersion()))return Optional.empty();
            if(!(live.handle().requireAuthoritativeSession() instanceof CommonRoomPublicViewProvider provider))return Optional.empty();
            var binding=new RoomPortraitRead.Binding(room.authenticatedViewerScope(),room.playVersion(),
                    generation.roomInstanceId(),generation.lifecycleEpoch(),generation.fencingToken());
            return Optional.of(RoomPortraitRead.fromVerifiedPublicView(binding,live.role(),provider.commonRoomPublicView(user.userId())));
        } catch(SecurityException|IllegalArgumentException denied){return Optional.empty();}
    }

    private static RoomPortraitLease.Generation generation(RoomPortraitRead.View v) {
        return new RoomPortraitLease.Generation(v.binding().roomInstanceId(),v.binding().lifecycleEpoch(),
                v.binding().fencingToken(),v.role().name());
    }

    /** Applied only to the immutable, already verified rule lock, never client input. */
    static boolean allowsObservation(Map<String,Object> locked) {
        if(com.aoo.bcg.gamespi.MahjongIdentity.referenceRules(locked) instanceof Map<?,?> ref
                && "NEWSERVER_CHENGDU_V1".equals(ref.get("source"))
                && ref.get("valuesByType") instanceof Map<?,?> values) {
            Object value=values.get("65");
            if(value instanceof Map<?,?> option && option.get("array") instanceof java.util.List<?> a
                    && a.size()==1 && a.getFirst() instanceof Number n && n.doubleValue()==1.0d &&
                    (!locked.containsKey("entryMode") || "OBSERVER".equals(locked.get("entryMode"))))return true;
            return false;
        }
        boolean explicit=locked.containsKey("entryMode");
        if(explicit && !"OBSERVER".equals(locked.get("entryMode")))return false;
        for(String key:java.util.List.of("allowSpectating","spectatorEntry","spectatorEnabled")){
            if(!locked.containsKey(key))continue;
            if(!Boolean.TRUE.equals(locked.get(key)))return false;
            explicit=true;
        }
        return explicit;
    }

    /** Durable current ticket binding for the room-bound, native, seated route. */
    static boolean currentTicketAccess(DataSource source,ConnectionIdentity who,ConnectionSession session,
            GameRoomHandle room,String nodeId) {
        if(!who.roomScoped() || who.roomId()!=room.roomId() || !room.playVersion().equals(who.playVersion())
                || !session.userId().equals(Long.toString(who.userId())) || who.seatId()!=session.seatId()
                || !Long.toString(who.roomId()).equals(session.roomId()) || room.runtimeIdentity()==null) return false;
        var v=room.runtimeIdentity();
        String sql="""
                SELECT 1 FROM aoo_connection_generation c
                JOIN aoo_hall_room_member m ON m.room_id=c.room_id AND m.account_id=?
                JOIN aoo_room_authority_route a ON a.room_id=c.room_id
                JOIN aoo_room_runtime_identity_authority i ON i.room_id=c.room_id
                JOIN aoo_account ac ON ac.account_id=m.account_id
                JOIN aoo_account_session auth ON auth.account_id=ac.account_id AND auth.session_id=?
                JOIN aoo_account_device dv ON dv.account_id=ac.account_id AND dv.device_id=?
                WHERE auth.auth_generation=ac.auth_generation AND auth.auth_generation=?
                  AND auth.device_id=dv.device_id AND auth.revoked_at IS NULL AND dv.revoked_at IS NULL
                  AND auth.access_expires_at>CURRENT_TIMESTAMP(3)
                  AND (ac.banned_until IS NULL OR ac.banned_until<=CURRENT_TIMESTAMP(3)) AND c.user_id=? AND c.room_id=? AND c.seat_id=? AND c.generation=?
                  AND m.status='JOINED' AND m.seat_no=c.seat_id
                  AND a.node_id=? AND a.lifecycle_state='ACTIVE' AND a.lease_expires_at>CURRENT_TIMESTAMP(3)
                  AND a.play_version=? AND a.fencing_token=? AND i.lifecycle_state='ACTIVE'
                  AND i.room_instance_id=? AND i.lifecycle_epoch=? AND i.fencing_token=a.fencing_token
                """;
        try(var connection=source.getConnection();var q=connection.prepareStatement(sql)){
            q.setLong(1,who.userId());q.setString(2,who.sessionId());q.setString(3,who.deviceFingerprint());
            q.setLong(4,who.authGeneration());q.setString(5,session.userId());q.setLong(6,who.roomId());
            q.setInt(7,session.seatId());q.setLong(8,session.generation());q.setString(9,nodeId);
            q.setString(10,room.playVersion());q.setLong(11,v.fencingToken());
            q.setString(12,v.roomInstanceId());q.setLong(13,v.lifecycleEpoch());
            try(var result=q.executeQuery()){return result.next();}
        }catch(SQLException failure){throw new IllegalStateException("room portrait authority unavailable",failure);}
    }
}
