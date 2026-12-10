package com.aoo.bcg.lobby;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.util.HexFormat;
import java.util.Map;

/** Shared verified reader for persisted room configuration, not a global configuration table. */
public final class XmlRoomConfigurationSnapshot {
    private XmlRoomConfigurationSnapshot() {}
    public static void requireCompleteForActiveRooms(javax.sql.DataSource source) {
        String sql="SELECT COUNT(*) FROM aoo_hall_room h LEFT JOIN aoo_hall_room_configuration_snapshot s ON s.room_id=h.room_id "
                +"WHERE h.game_id IN (1001,2001) AND h.state IN ('CREATING','OPEN','PLAYING') AND s.room_id IS NULL";
        try(var c=source.getConnection();var q=c.prepareStatement(sql);var r=q.executeQuery()){
            if(!r.next()||r.getLong(1)!=0)throw new IllegalStateException("XML_CUTOVER_REQUIRES_EXISTING_ROOM_SNAPSHOTS");
        }catch(Exception failure){throw new IllegalStateException("XML configuration cutover preflight failed",failure);}
    }
    public static boolean migratedRoom(Connection connection,long roomId)throws java.sql.SQLException {
        try(var q=connection.prepareStatement("SELECT game_id FROM aoo_hall_room WHERE room_id=?")){
            q.setLong(1,roomId);try(var r=q.executeQuery()){return r.next()&&XmlGameConfigurationRepository.migratedGame(r.getLong(1));}
        }
    }
    public static Map<String,Object> read(Connection connection,ObjectMapper json,long roomId)throws Exception {
        try(var q=connection.prepareStatement("SELECT configuration_payload,content_hash FROM aoo_hall_room_configuration_snapshot WHERE room_id=?")) {
            q.setLong(1,roomId);try(var r=q.executeQuery()) {
                if(!r.next())throw new IllegalStateException("XML_ROOM_CONFIGURATION_SNAPSHOT_MISSING room="+roomId);
                String payload=r.getString(1);
                if(!hash(payload).equals(r.getString(2)))throw new IllegalStateException("XML_ROOM_CONFIGURATION_SNAPSHOT_HASH_MISMATCH");
                // Schema bounds originate as BigDecimal in XML. Converting them to Double
                // changes e.g. 21474836.47 to scientific notation when reserialized,
                // invalidating the pinned validator hash during room recovery.
                Map<String,Object> result=json.readerFor(new TypeReference<Map<String,Object>>() {})
                        .with(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                        .readValue(payload);
                if(!"NEWSERVER_XML".equals(result.get("configurationSource")))throw new IllegalStateException("XML_ROOM_CONFIGURATION_SOURCE_MISMATCH");
                return result;
            }
        }
    }
    public static String hash(String text)throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    }
}
