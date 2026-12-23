package com.aoo.bcg.lobby;

import com.aoo.bcg.common.authority.WaitingTableSwitchCoordinator.Rejected;
import com.aoo.bcg.hall.http.HallError;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.*;
import java.util.Map;

/**
 * Isolated same-transaction seat gate for already-created Club target rooms.
 * Reuses exactly the Hall's alliance checks. Never opens a room, reserves or
 * confirms room cards, posts points, changes grants, or makes a network call.
 */
public final class WaitingSwitchHallGate {
    private WaitingSwitchHallGate() {}
    public static void verifyRuntimeDependencies(){
        try{
            var loader=WaitingSwitchHallGate.class.getClassLoader();
            Class.forName("com.aoo.bcg.lobby.AllianceRoomEntryScore",false,loader);
            Class.forName("com.aoo.bcg.lobby.RoomOnboardingStore",false,loader);
        }catch(ClassNotFoundException|LinkageError brokenAssembly){
            throw new IllegalStateException("waiting switch needs the established Hall score and onboarding classes",brokenAssembly);
        }
    }
    public static void require(Connection c,long account,long club,long room,String pinnedCode,ObjectMapper json)throws SQLException {
        if(c.getAutoCommit())throw new IllegalStateException("target approval requires the same transaction");
        if(AllianceRoomEntryScore.spectateFirst(pinnedCode))throw new Rejected("spectator entry cannot transfer a seat");
        try(var q=c.prepareStatement("""
            SELECT 1 FROM aoo_club_member WHERE club_id=? AND player_id=? AND member_status='ACTIVE' FOR UPDATE
            """)){
            q.setLong(1,club);q.setLong(2,account);
            try(var row=q.executeQuery()){if(!row.next())throw new Rejected("active club membership required");}
        }
        String template,rules;
        try(var q=c.prepareStatement("""
            SELECT club_template_code,rules_json FROM aoo_hall_room
             WHERE room_id=? AND club_id=? AND scope_type='CLUB' AND state='OPEN' FOR UPDATE
            """)){
            q.setLong(1,room);q.setLong(2,club);
            try(var row=q.executeQuery()){
                if(!row.next())throw new Rejected("target no longer an open Club desk");
                template=row.getString(1);
                rules=row.getString(2);
            }
        }
        try {
            Map<String,Object> immutable=new com.aoo.bcg.common.serialization.DomainJsonDecoder(json).decode(rules,
                new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>() {},
                com.aoo.bcg.common.serialization.DomainJsonDecoder::requireDocument);
            // This receipt-only shortcut has no trusted location capture or admission persistence.
            if (OpeningAdmission.needsFacts(immutable)) throw new Rejected("target requires normal Hall admission");
            var p=AllianceRoomEntryScore.policy(c,room);
            if(p!=null){
                if(p.clubId()!=club)throw new Rejected("target alliance changed");
                p.require(c,account);
            }else{
                AllianceRoomEntryScore.requireJoin(c,club,template==null?"default":template,account,immutable);
            }
        }catch(HallError e){throw new Rejected("Hall denied this seat ("+e.code()+")");}
    }
}
