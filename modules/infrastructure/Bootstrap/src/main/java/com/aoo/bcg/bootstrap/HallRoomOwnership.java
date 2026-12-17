package com.aoo.bcg.bootstrap;

import com.aoo.bcg.common.room.RoomOwnerBinding;
import com.aoo.bcg.gamespi.AuthoritativeGameSession;
import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;

/** Resolve player privileges from the Hall room, never from player-supplied options or seat zero. */
final class HallRoomOwnership {
    private HallRoomOwnership() {}

    static void bind(DataSource db, long room, int game, String version, AuthoritativeGameSession session) {
        if (!(session instanceof RoomOwnerBinding)) return;
        try (var c=db.getConnection()) {
            bind(c,room,game,version,session);
        } catch (SQLException failure) {
            throw new IllegalStateException("cannot verify Hall room source",failure);
        }
    }

    static void bind(Connection c,long room,int game,String version,AuthoritativeGameSession session) throws SQLException {
        if (!(session instanceof RoomOwnerBinding binding)) return;
        try (var q=c.prepareStatement("""
                SELECT owner_account_id,scope_type,club_id,club_template_code
                FROM aoo_hall_room WHERE room_id=? AND game_id=? AND play_version=?
                """)) {
            q.setLong(1,room); q.setInt(2,game); q.setString(3,version);
            try(var row=q.executeQuery()){
                if(!row.next())throw new SecurityException("missing Hall room source");
                boolean personal="PERSONAL".equals(row.getString(2)) && row.getObject(3)==null && row.getString(4)==null;
                // Both ordinary and alliance-backed club tables use CLUB; neither has a player owner.
                boolean club="CLUB".equals(row.getString(2)) && row.getLong(3)>0;
                if(!personal && !club)throw new SecurityException("invalid Hall room source");
                binding.bindPlayerOwner(row.getLong(1),personal);
            }
        }
    }
}
