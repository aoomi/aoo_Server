package com.aoo.bcg.bootstrap;

import com.aoo.bcg.club.ClubDispatchService;
import com.aoo.bcg.lobby.XmlGameConfigurationRepository;
import com.aoo.bcg.lobby.XmlRoomConfigurationSnapshot;
import com.aoo.bcg.gateway.ConnectionIdentity;
import com.aoo.bcg.gateway.GatewaySessionRegistry;
import com.aoo.bcg.gateway.GatewayWebSocketFrameHandler;
import com.aoo.bcg.gateway.WebSocketFrame;
import com.fasterxml.jackson.databind.ObjectMapper;
import javax.sql.DataSource;
import java.sql.*;
import java.time.Clock;
import java.util.*;

/**
 * Hall/Lobby compatibility adapter for authenticated non-room WSS traffic.
 * Club capability behavior remains owned by {@link ClubDispatchService}; this
 * class only derives identity from the ticket and forwards the action.
 */
final class JdbcHallWebSocketDispatcher implements GatewayWebSocketFrameHandler.NonRoomDispatcher {
    private final DataSource source;
    private final ObjectMapper json;
    private final ClubDispatchService clubs;
    private final Clock clock;
    JdbcHallWebSocketDispatcher(DataSource source) { this(source,new ObjectMapper().findAndRegisterModules(),Clock.systemUTC()); }
    JdbcHallWebSocketDispatcher(DataSource source,ObjectMapper json,Clock clock) { this(source,json,clock,null,null); }
    JdbcHallWebSocketDispatcher(DataSource source,ObjectMapper json,Clock clock,Object ignoredHall,Object ignoredRoomCreate) {
        this.source=Objects.requireNonNull(source);this.json=Objects.requireNonNull(json);this.clock=Objects.requireNonNull(clock);this.clubs=new ClubDispatchService(source,json,clock);
    }
    JdbcHallWebSocketDispatcher(DataSource source,ObjectMapper json,Clock clock,Object ignoredHall,Object ignoredRoomCreate,
                               com.aoo.bcg.club.ClubCreatePolicy clubCreatePolicy) {
        this.source=Objects.requireNonNull(source);this.json=Objects.requireNonNull(json);this.clock=Objects.requireNonNull(clock);
        this.clubs=new ClubDispatchService(source,json,clock,Objects.requireNonNull(clubCreatePolicy));
    }
    @Override public Object dispatch(ConnectionIdentity identity, WebSocketFrame frame) {
        String action=String.valueOf(frame.body().getOrDefault("action",""));
        Map<String,Object> payload=payload(frame.body().get("payload"));
        if ("account.session_dispatch".equals(frame.msgId())) return switch(action) {
            case "base.C1004Login" -> Map.of("isNeedCreateRole",false);
            case "base.C1001CreateRole", "base.C1006RoleLogin", "base.C1008Login" -> profile(identity.userId());
            default -> throw new IllegalArgumentException("unsupported account session action");
        };
        if ("hall.dispatch".equals(frame.msgId()) && "game.C1101GetRoomID".equals(action))
            return currentRoom(identity.userId());
        if ("hall.dispatch".equals(frame.msgId()) && "player.CPlayerSignInterface".equals(action))
            return Map.of("sign",payload.getOrDefault("sign",0),"ok",true);
        if ("club.dispatch".equals(frame.msgId()) && "club.CClubInvited".equals(action))
            return Map.of("items",clubs.invitations(identity.userId()));
        if ("club.dispatch".equals(frame.msgId()) && "union.CUnionNotify".equals(action))
            return Map.of("items",unionNotifications(identity.userId()));
        if ("club.dispatch".equals(frame.msgId())) return clubs.dispatch(identity.userId(),frame.requestId(),action,payload,
                change -> GatewaySessionRegistry.global().publishClubPermissionsChanged(
                        change.clubId(),change.accountId(),change.kind().name().toLowerCase(Locale.ROOT),
                        frame.requestId(),frame.traceId(),json,clock));
        throw new IllegalArgumentException("unsupported hall action");
    }
    private Map<String,Object> currentRoom(long accountId) {
        try(Connection c=source.getConnection();
            PreparedStatement q=com.aoo.bcg.lobby.LobbyActiveRoomSelection.open(c,accountId);
            ResultSet row=q.executeQuery()){
            for(int scanned=0;row.next();scanned++){
                if(scanned==com.aoo.bcg.lobby.LobbyActiveRoomSelection.SCAN_LIMIT)
                    throw new IllegalStateException("ACTIVE_ROOM_SCAN_LIMIT_EXCEEDED");
                if(!com.aoo.bcg.lobby.LobbyActiveRoomSelection.inspect(row,json,accountId).eligible())continue;
                long room=row.getLong("room_id"),game=row.getLong("game_id");
                String code=row.getString("game_code");
                if(XmlGameConfigurationRepository.enabled()&&(XmlRoomConfigurationSnapshot.migratedRoom(c,room)
                      ||XmlGameConfigurationRepository.isPinnedXmlIdentity(game,code,row.getString("play_version")))){
                    try{
                        var pinned=XmlRoomConfigurationSnapshot.read(c,json,room);
                        if(!(pinned.get("gameId") instanceof Number id)||id.doubleValue()!=game
                            ||!Objects.equals(pinned.get("playVersion"),row.getString("play_version"))
                            ||!Objects.equals(pinned.get("classificationRegionCode"),row.getString("classification_region_code"))
                            ||!(pinned.get("gameCode") instanceof String verified)
                            ||!(pinned.get("catalog") instanceof Map<?,?> catalog)
                            ||!verified.equals(catalog.get("gameCode"))
                            ||!XmlGameConfigurationRepository.isPinnedXmlIdentity(game,verified,row.getString("play_version")))
                            throw new IllegalStateException("XML room identity mismatch");
                        code=verified;
                    }catch(Exception invalid){throw new IllegalStateException("XML room identity mismatch",invalid);}
                }
                if(code==null||code.isBlank())throw new IllegalStateException("frozen game code unavailable");
                Map<String,Object> result=new LinkedHashMap<>();
                Map<String,Object> rules=jsonObject(row.getString("rules_json"));
                int playerNum=number(rules.get("playerCount"),number(rules.get("playerNum"),0));
                int occupied=row.getInt("occupied_count");
                result.put("roomID",room);result.put("roomId",room);result.put("roomKey",room);result.put("practiceId",0);
                result.put("gameType",Long.toString(game));result.put("gameCode",code);result.put("clubId",row.getLong("club_id"));
                result.put("rules",rules);result.put("playerNum",playerNum);result.put("occupiedCount",occupied);
                result.put("waitingFull",playerNum>0&&occupied>=playerNum);result.put("playVersion",row.getString("play_version"));
                result.put("state",row.getString("state"));result.put("route",row.getString("route_endpoint"));return result;
            }
            return Map.of("roomID",0,"practiceId",0,"gameType","NOT","roomKey",0);
        }catch(SQLException failure){throw new IllegalStateException("current hall room lookup failed",failure);}
    }
    private static int number(Object value,int fallback){try{return Integer.parseInt(String.valueOf(value));}catch(Exception ignored){return fallback;}}
    private List<Map<String,Object>> clubInvitations(long accountId) {
        String sql="SELECT s.club_id,JSON_UNQUOTE(JSON_EXTRACT(s.state_json,'$.name')) club_name,i.token,i.expires_at FROM aoo_club_state s JOIN JSON_TABLE(s.state_json,'$.invites[*]' COLUMNS(token VARCHAR(64) PATH '$.token',player_id BIGINT PATH '$.playerId',expires_at DATETIME(3) PATH '$.expiresAt',accepted BOOLEAN PATH '$.accepted')) i WHERE i.player_id=? AND i.accepted=FALSE AND i.expires_at>CURRENT_TIMESTAMP(3) ORDER BY s.updated_at DESC";
        try(Connection connection=source.getConnection();PreparedStatement query=connection.prepareStatement(sql)){query.setLong(1,accountId);try(ResultSet rows=query.executeQuery()){List<Map<String,Object>> out=new ArrayList<>();while(rows.next())out.add(Map.of("clubId",rows.getLong("club_id"),"clubName",Objects.toString(rows.getString("club_name"),""),"token",rows.getString("token"),"expiresAt",rows.getString("expires_at")));return out;}}
        catch(SQLException failure){throw new IllegalStateException("club invitation lookup failed",failure);}
    }
    private List<Map<String,Object>> unionNotifications(long accountId) {
        String sql="SELECT id,type,payload,created_at FROM social_notification WHERE recipient_id=? AND type LIKE 'UNION%' ORDER BY id DESC LIMIT 100";
        try(Connection connection=source.getConnection();PreparedStatement query=connection.prepareStatement(sql)){query.setLong(1,accountId);try(ResultSet rows=query.executeQuery()){List<Map<String,Object>> out=new ArrayList<>();while(rows.next())out.add(Map.of("id",rows.getLong("id"),"type",rows.getString("type"),"payload",rows.getString("payload"),"createdAt",rows.getTimestamp("created_at").toInstant().toString()));return out;}}
        catch(SQLException failure){throw new IllegalStateException("union notification lookup failed",failure);}
    }
    private Map<String,Object> profile(long accountId) {
        String sql="SELECT a.account_id,a.guest,p.nickname,p.gender_code,di.normalized_value display_id,"
                + "COALESCE(rc.balance,0) room_card,COALESCE(g.balance,0) gold "
                + "FROM aoo_account a LEFT JOIN player_profile p ON p.player_id=a.account_id "
                + "LEFT JOIN aoo_account_identity di ON di.account_id=a.account_id AND di.identity_type='DISPLAY_ID' AND di.status='ACTIVE' "
                + "LEFT JOIN aoo_currency_balance rc ON rc.player_id=a.account_id AND rc.currency='ROOM_CARD' AND rc.currency_scope_id=0 "
                + "LEFT JOIN aoo_currency_balance g ON g.player_id=a.account_id AND g.currency='GOLD' AND g.currency_scope_id=0 "
                + "WHERE a.account_id=?";
        try(Connection connection=source.getConnection();PreparedStatement query=connection.prepareStatement(sql)) {
            query.setLong(1,accountId);try(ResultSet rows=query.executeQuery()) {
                if(!rows.next())throw new SecurityException("ticket account no longer exists");
                String name=rows.getString("nickname");if(name==null||name.isBlank())name=(rows.getBoolean("guest")?"游客":"玩家")+accountId;
                String displayId=rows.getString("display_id");
                if(displayId==null||displayId.isBlank())throw new IllegalStateException("player display ID is missing");
                Map<String,Object> result=new LinkedHashMap<>();result.put("pid",displayId);result.put("accountID",accountId);result.put("name",name);result.put("nickName",name);
                result.put("sex",gender(rows.getString("gender_code")));result.put("headImageUrl","");result.put("roomCard",rows.getLong("room_card"));result.put("gold",rows.getLong("gold"));return result;
            }
        } catch(SecurityException failure) { throw failure; }
        catch(Exception failure) { throw new IllegalStateException("hall profile lookup failed",failure); }
    }
    private static Map<String,Object> payload(Object value){if(!(value instanceof Map<?,?> raw))return Map.of();Map<String,Object> out=new LinkedHashMap<>();raw.forEach((k,v)->{if(k!=null)out.put(String.valueOf(k),v);});return out;}
    @SuppressWarnings("unchecked") private Map<String,Object> jsonObject(String value){try{Object decoded=json.readValue(Objects.toString(value,"{}"),Map.class);return decoded instanceof Map<?,?> raw?payload(raw):Map.of();}catch(Exception ignored){return Map.of();}}
    private static int gender(String value) { return "MALE".equals(value)?1:"FEMALE".equals(value)?2:0; }
}
