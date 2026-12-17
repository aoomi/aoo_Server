package com.aoo.bcg.lobby;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.*;
import java.util.*;

/** One read-only membership/authority selection used by HTTP Hall and the embedded WSS Hall. */
public final class LobbyActiveRoomSelection {
    public static final int SCAN_LIMIT=256;
    private LobbyActiveRoomSelection(){}
    public record Proof(boolean eligible,Map<String,Object> snapshot,String rejection){}
    private static final String SQL="""
        SELECT r.room_id,r.game_id,r.classification_region_code,r.play_version,r.state,r.route_endpoint,
               r.scope_type,r.club_id,r.club_template_code,r.rules_json,g.game_code,g.family_code,
               a.lifecycle_state,a.first_round_started_at,a.lease_expires_at>CURRENT_TIMESTAMP(3) AS has_live_lease,
               a.game_id authority_game,a.play_version authority_play,a.fencing_token authority_fence,
               s.room_id snapshot_room,s.game_id snapshot_game,s.play_version snapshot_play,s.fencing_token snapshot_fence,
               m.seat_no,s.state_payload,
               (SELECT COUNT(*) FROM aoo_hall_room_member occupied
                 WHERE occupied.room_id=r.room_id AND occupied.status='JOINED' AND occupied.left_at IS NULL) occupied_count
          FROM aoo_hall_room r JOIN aoo_hall_room_member m ON m.room_id=r.room_id
          JOIN aoo_room_authority_route a ON a.room_id=r.room_id
          LEFT JOIN aoo_room_snapshot s ON s.room_id=r.room_id
          LEFT JOIN aoo_game_catalog g ON g.game_id=r.game_id
         WHERE m.account_id=? AND m.status='JOINED' AND m.left_at IS NULL
           AND m.seat_no BETWEEN 0 AND 63 AND r.state IN('OPEN','PLAYING')
         ORDER BY r.updated_at DESC,r.room_id DESC LIMIT 257
        """;
    public static PreparedStatement open(Connection c,long account)throws SQLException{
        var q=c.prepareStatement(SQL);
        try{q.setLong(1,account);return q;}
        catch(SQLException err){try{q.close();}catch(SQLException suppressed){err.addSuppressed(suppressed);}throw err;}
    }
    public static Proof inspect(ResultSet row,ObjectMapper json,long account)throws SQLException{
        String state=row.getString("state"), authority=row.getString("lifecycle_state");
        String route=row.getString("route_endpoint"),playVersion=row.getString("play_version");
        if(route==null||route.isBlank()||playVersion==null||playVersion.isBlank())return no("AUTHORITY_ROUTE_UNCONFIRMED");
        if(!row.getBoolean("has_live_lease")||row.getLong("authority_fence")<=0
           ||row.getLong("game_id")!=row.getLong("authority_game")||!Objects.equals(row.getString("play_version"),row.getString("authority_play")))
            return no("AUTHORITY_ROUTE_UNCONFIRMED");
        String raw=row.getString("state_payload");
        boolean hasSnapshot=row.getLong("snapshot_room")>0;
        if(hasSnapshot&&(row.getLong("snapshot_fence")!=row.getLong("authority_fence")
           ||row.getLong("snapshot_game")!=row.getLong("game_id")||!Objects.equals(row.getString("snapshot_play"),row.getString("play_version"))))
            return no("STALE_AUTHORITY_SNAPSHOT");
        Map<String,Object> snapshot=Map.of();
        if(raw!=null){
            try{
                snapshot=json.readValue(raw,new TypeReference<Map<String,Object>>(){});
                if(snapshot==null)return no("INVALID_AUTHORITY_SNAPSHOT");
            }catch(com.fasterxml.jackson.core.JsonProcessingException malformed){return no("INVALID_AUTHORITY_SNAPSHOT");}
        }else if(hasSnapshot)return no("INVALID_AUTHORITY_SNAPSHOT");
        // A JOINED Hall member can be merely an observer. Only a direct-seat waiting
        // room that has not started may rely on its durable seat before its first snapshot.
        String gameCode=row.getString("game_code"),family=row.getString("family_code");
        boolean directWaiting="OPEN".equals(state)&&row.getTimestamp("first_round_started_at")==null
                &&gameCode!=null&&!gameCode.isBlank()
                &&("mahjong:xue-zhan".equals(family)||"poker:pao-de-kuai".equals(family))
                &&!hasSnapshot;
        if(!LobbyActiveRoomRecoveryPolicy.isRecoverable(state,authority,snapshot))
            return new Proof(false,snapshot,JdbcLobbyRepository.rejectCode(state,authority,snapshot));
        if(directWaiting)return new Proof(true,snapshot,"NONE");
        if(snapshot.containsKey("roomId")&&exactPositive(snapshot.get("roomId"))!=row.getLong("room_id")
           ||snapshot.containsKey("gameId")&&exactPositive(snapshot.get("gameId"))!=row.getLong("game_id")
           ||snapshot.containsKey("playVersion")&&!Objects.equals(snapshot.get("playVersion"),playVersion))
            return no("STALE_AUTHORITY_SNAPSHOT");
        int seat=row.getInt("seat_no");
        if(!(snapshot.get("players") instanceof Map<?,?> roster)||!containsExactSeat(roster,seat,account))
            return no("ORIGINAL_NATIVE_SEAT_UNCONFIRMED");
        if(snapshot.containsKey("mahjongAuthority")&&(!(snapshot.get("mahjongAuthority") instanceof Map<?,?> nativeRoom)
                ||!roster.equals(nativeRoom.get("players")))) return no("ORIGINAL_NATIVE_SEAT_UNCONFIRMED");
        if(snapshot.containsKey("observers")&&(!(snapshot.get("observers") instanceof Map<?,?> observers)
                ||observers.containsKey(Integer.toString(seat))
                ||observers.values().stream().anyMatch(value->exactPositive(value)==account)))
            return no("ORIGINAL_NATIVE_SEAT_UNCONFIRMED");
        if(snapshot.get("state") instanceof Map<?,?> round&&Boolean.TRUE.equals(round.get("finished"))
                &&exactPositive(snapshot.get("roundLimit"))>0
                &&exactPositive(snapshot.get("roundNo"))>=exactPositive(snapshot.get("roundLimit")))
            return no("FINAL_NATIVE_ROUND");
        return new Proof(true,snapshot,"NONE");
    }
    private static boolean containsExactSeat(Map<?,?> roster,int seat,long account){
        if(seat<0||seat>63||account<=0)return false;
        if(exactPositive(roster.get(Integer.toString(seat)))!=account)return false;
        var seen=new HashSet<Long>();
        for(var member:roster.entrySet()){
            long player=exactPositive(member.getValue());
            if(!(member.getKey() instanceof String key)||!key.matches("0|[1-9]|[1-5][0-9]|6[0-3]")||player<=0||!seen.add(player))return false;
        }
        return true;
    }
    private static long exactPositive(Object id){
        if(!(id instanceof String)&&!(id instanceof Integer)&&!(id instanceof Long)&&!(id instanceof java.math.BigInteger))return -1;
        String raw=String.valueOf(id);
        if(!raw.matches("[1-9][0-9]{0,18}"))return -1;
        // The pattern permits 19 digits. Reject overflow before conversion so a malformed
        // account cannot serve as positive membership evidence.
        if(raw.length()==19 && raw.compareTo(Long.toString(Long.MAX_VALUE))>0)return -1;
        return Long.parseLong(raw);
    }
    private static Proof no(String why){return new Proof(false,Map.of(),why);}
}
