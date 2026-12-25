package com.aoo.bcg.lobby;

import com.aoo.bcg.gamespi.MahjongIdentity;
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
                +"WHERE "+roomVersionSql("h")+" AND h.state IN ('CREATING','OPEN','PLAYING') AND s.room_id IS NULL";
        try(var c=source.getConnection();var q=c.prepareStatement(sql);var r=q.executeQuery()){
            if(!r.next()||r.getLong(1)!=0)throw new IllegalStateException("XML_CUTOVER_REQUIRES_EXISTING_ROOM_SNAPSHOTS");
        }catch(Exception failure){throw new IllegalStateException("XML configuration cutover preflight failed",failure);}
    }
    public static boolean migratedRoom(Connection connection,long roomId)throws java.sql.SQLException {
        try(var q=connection.prepareStatement("SELECT 1 FROM aoo_hall_room h WHERE h.room_id=? AND "+roomVersionSql("h"))){
            q.setLong(1,roomId);try(var r=q.executeQuery()){return r.next();}
        }
    }
    /**
     * Uses the durable row's version to choose the pinned-source reader. The hash
     * and full identity, including the code, are verified by read before data is used.
     * Callers supply a fixed SQL alias, never request input.
     */
    public static String roomVersionSql(String alias) {
        if (!java.util.Set.of("a", "h", "r").contains(alias)) throw new IllegalArgumentException("unexpected room SQL alias");
        return "(" + MahjongIdentity.numberedIdentities().stream().map(id->at(alias,id.gameId(),id.playVersion()))
                .collect(java.util.stream.Collectors.joining(" OR "))
                + " OR " + com.aoo.bcg.gamespi.ChengduPdkIdentity.VARIANTS.stream()
                    .map(id->at(alias,id.gameId(),id.version())).collect(java.util.stream.Collectors.joining(" OR "))
                + " OR " + at(alias, 2001, "chengdu2001-v1.0.0") + " OR " + at(alias, 2003, "liangshan2003-v1.0.0")
                + " OR " + at(alias, 2999, "cx-v1.0.0")
                + " OR " + at(alias, 3000, "jintang3000-v1.0.0") + ")";
    }
    private static String at(String alias, int id, String version) {
        return "(" + alias + ".game_id=" + id + " AND " + alias + ".play_version='" + version + "')";
    }

    public static Map<String,Object> read(Connection connection,ObjectMapper json,long roomId)throws Exception {
        try(var q=connection.prepareStatement("""
                SELECT x.configuration_payload,x.content_hash,h.game_id,h.play_version,h.classification_region_code
                FROM aoo_hall_room_configuration_snapshot x
                JOIN aoo_hall_room h ON h.room_id=x.room_id
                WHERE x.room_id=?
                """)) {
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
                Object source=result.get("configurationSource");
                // Earliest pinned XML writers emitted the marker only inside the immutable UI.
                if (source == null && result.get("ui") instanceof Map<?,?> ui) source=ui.get("configurationSource");
                if(!"NEWSERVER_XML".equals(source))throw new IllegalStateException("XML_ROOM_CONFIGURATION_SOURCE_MISMATCH");
                if (!(result.get("gameId") instanceof Number id) || id.doubleValue()!=r.getLong("game_id")
                        || !java.util.Objects.equals(result.get("playVersion"),r.getString("play_version"))
                        || !java.util.Objects.equals(result.get("classificationRegionCode"),r.getString("classification_region_code"))
                        || !XmlGameConfigurationRepository.isPinnedXmlIdentity(r.getLong("game_id"),result.get("gameCode"),result.get("playVersion"))
                        || !(result.get("catalog") instanceof Map<?,?> catalog)
                        || !java.util.Objects.equals(result.get("gameCode"),catalog.get("gameCode")))
                    throw new SecurityException("XML_ROOM_CONFIGURATION_IDENTITY_MISMATCH");
                return result;
            }
        }
    }
    public static String hash(String text)throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
    }
}
