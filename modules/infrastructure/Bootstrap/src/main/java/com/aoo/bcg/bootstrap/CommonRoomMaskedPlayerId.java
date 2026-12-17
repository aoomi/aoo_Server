package com.aoo.bcg.bootstrap;

import com.aoo.bcg.gamespi.CommonRoomPublicViewProvider;
import com.aoo.bcg.gamespi.GameRoomHandle;
import com.aoo.bcg.gateway.ConnectionIdentity;
import com.aoo.bcg.gateway.ConnectionSession;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.util.function.Supplier;

/** Read-only, mask-before-projection seat lookup on the route owner; independent of profile media. */
final class CommonRoomMaskedPlayerId {
    private CommonRoomMaskedPlayerId() {}

    static String read(DataSource source, Supplier<GameRoomHandle> currentRoom, String nodeId, ConnectionIdentity viewer,
                       ConnectionSession binding, int targetSeat, long expectedOccupant) {
        var room = currentRoom.get();
        if (!viewer.roomScoped() || binding.seatId() < 0 || targetSeat < 0 || binding.seatId() == targetSeat
                || viewer.roomId() != room.roomId() || !Long.toString(room.roomId()).equals(binding.roomId())
                || !Long.toString(viewer.userId()).equals(binding.userId()) || viewer.seatId() != binding.seatId()
                || !room.playVersion().equals(viewer.playVersion()) || !room.playVersion().equals(binding.playVersion())
                || room.runtimeIdentity() == null || expectedOccupant <= 0 || expectedOccupant == viewer.userId()
                || !(room.requireAuthoritativeSession() instanceof CommonRoomPublicViewProvider provider)) return "";
        var identity = room.runtimeIdentity();
        var view = provider.commonRoomPublicView(viewer.userId());
        if (view.localSeatId() != binding.seatId() || view.seats().stream().noneMatch(seat->
                seat.occupied() && seat.seatId() == targetSeat && Long.valueOf(expectedOccupant).equals(seat.playerId()))) return "";
        var value = maskedFromCurrentSeat(source,nodeId,viewer,binding,identity.roomInstanceId(),
                identity.lifecycleEpoch(),identity.fencingToken(),targetSeat,expectedOccupant);
        // For native room handles whose game can move seats outside the CARRY reader, do not emit
        // a result detached from the current visible seat or the current runtime incarnation.
        var latest = currentRoom.get();
        if (!identity.sameGeneration(latest.runtimeIdentity()) || !room.playVersion().equals(latest.playVersion())
                || !(latest.requireAuthoritativeSession() instanceof CommonRoomPublicViewProvider fresh)) return "";
        var after = fresh.commonRoomPublicView(viewer.userId());
        if (after.localSeatId() != binding.seatId() || after.seats().stream().noneMatch(seat->
                seat.occupied() && seat.seatId() == targetSeat && Long.valueOf(expectedOccupant).equals(seat.playerId()))) return "";
        return value;
    }

    static String maskedFromCurrentSeat(DataSource source, String nodeId, ConnectionIdentity viewer,
                                        ConnectionSession binding, String instance, long epoch, long fence,
                                        int targetSeat, long occupant) {
        // Pair the target occupancy and viewer authorization in a single read consistency view.
        // The raw DISPLAY_ID is never selected into Java, wire or logs; missing/ambiguous IDs fail closed.
        String sql = """
                SELECT CONCAT(LEFT(id.normalized_value,2),REPEAT('*',CHAR_LENGTH(id.normalized_value)-4),
                              RIGHT(id.normalized_value,2))
                  FROM aoo_connection_generation c
                  JOIN aoo_hall_room_member m ON m.room_id=c.room_id AND m.account_id=?
                  JOIN aoo_hall_room_member target ON target.room_id=c.room_id AND target.account_id=?
                    AND target.status='JOINED' AND target.seat_no=?
                  JOIN aoo_room_authority_route a ON a.room_id=c.room_id
                  JOIN aoo_room_runtime_identity_authority i ON i.room_id=c.room_id
                  JOIN aoo_account ac ON ac.account_id=m.account_id
                  JOIN aoo_account_session auth ON auth.account_id=ac.account_id AND auth.session_id=?
                  JOIN aoo_account_device dv ON dv.account_id=ac.account_id AND dv.device_id=?
                  JOIN aoo_account_identity id ON id.account_id=target.account_id AND id.status='ACTIVE'
                    AND id.identity_type='DISPLAY_ID' AND id.normalized_value REGEXP '^[1-9][0-9]{5,254}$'
                 WHERE auth.auth_generation=ac.auth_generation AND auth.auth_generation=?
                   AND auth.device_id=dv.device_id AND auth.revoked_at IS NULL AND dv.revoked_at IS NULL
                   AND auth.access_expires_at>CURRENT_TIMESTAMP(3)
                   AND (ac.banned_until IS NULL OR ac.banned_until<=CURRENT_TIMESTAMP(3))
                   AND c.user_id=? AND c.room_id=? AND c.seat_id=? AND c.generation=?
                   AND m.status='JOINED' AND m.seat_no=c.seat_id
                   AND a.node_id=? AND a.lifecycle_state='ACTIVE' AND a.lease_expires_at>CURRENT_TIMESTAMP(3)
                   AND a.play_version=? AND a.fencing_token=? AND i.lifecycle_state='ACTIVE'
                   AND i.room_instance_id=? AND i.lifecycle_epoch=? AND i.fencing_token=a.fencing_token
                 LIMIT 2
                """;
        try (var connection=source.getConnection(); var query=connection.prepareStatement(sql)) {
            query.setQueryTimeout(1);
            query.setLong(1,viewer.userId()); query.setLong(2,occupant); query.setInt(3,targetSeat);
            query.setString(4,viewer.sessionId()); query.setString(5,viewer.deviceFingerprint());
            query.setLong(6,viewer.authGeneration()); query.setString(7,binding.userId());
            query.setLong(8,viewer.roomId()); query.setInt(9,binding.seatId()); query.setLong(10,binding.generation());
            query.setString(11,nodeId); query.setString(12,binding.playVersion()); query.setLong(13,fence);
            query.setString(14,instance); query.setLong(15,epoch);
            try (var rows=query.executeQuery()) {
                if (!rows.next()) return "";
                var value=rows.getString(1);
                return !rows.next() && value!=null && value.matches("[1-9][0-9]\\*{2,251}[0-9]{2}") ? value : "";
            }
        } catch (SQLException unavailable) {
            return "";
        }
    }
}
