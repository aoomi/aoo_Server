package com.aoo.bcg.lobby;

import com.aoo.bcg.common.club.AllianceScorePool;

import com.aoo.bcg.hall.http.HallError;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import javax.sql.DataSource;
import java.io.IOException;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/** Authenticated Hall projection for the caller's own active alliance seat. */
public final class LobbyOwnCarriedScore {
    private static final String PREFIX = "/api/v2/hall/own-carried-score/";
    private static final Pattern ROOM = Pattern.compile("[1-9][0-9]{0,18}");
    private static final ObjectMapper NUMBERS = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    private LobbyOwnCarriedScore() {}

    public static void mount(HttpServer server, DataSource dataSource, LobbyRequestAuthenticator auth, ObjectMapper json) {
        server.createContext(PREFIX, exchange -> handle(exchange, dataSource, auth, json));
    }

    private static void handle(HttpExchange e, DataSource source, LobbyRequestAuthenticator auth, ObjectMapper json) throws IOException {
        String trace = UUID.randomUUID().toString();
        int status;
        Map<String, Object> response;
        e.getResponseHeaders().set("Cache-Control","private, no-store");
        e.getResponseHeaders().set("Content-Type","application/json; charset=utf-8");
        e.getResponseHeaders().set("X-Content-Type-Options","nosniff");
        try {
            if (!"GET".equals(e.getRequestMethod())) {
                e.getResponseHeaders().set("Allow","GET");
                throw new HallError(405,"HALL_METHOD_NOT_ALLOWED","only GET is supported");
            }
            long actor = auth.authenticate(e.getRequestHeaders().getFirst("Authorization"));
            String path = e.getRequestURI().getRawPath();
            if (!path.startsWith(PREFIX) || !ROOM.matcher(path.substring(PREFIX.length())).matches()
                    || e.getRequestURI().getRawQuery() != null)
                throw HallError.bad("HALL_INVALID_REQUEST","invalid own carried score request");
            long room = Long.parseLong(path.substring(PREFIX.length()));
            response = Map.of("code","OK","data",read(source,actor,room),"traceId",trace);
            status = 200;
        } catch (HallError failure) {
            status = failure.status();
            response = Map.of("code",failure.code(),"message",failure.getMessage(),"traceId",trace);
        } catch (NumberFormatException failure) {
            status = 400;
            response = Map.of("code","HALL_INVALID_REQUEST","message","invalid room id","traceId",trace);
        } catch (SQLException | com.fasterxml.jackson.core.JsonProcessingException failure) {
            // Private wallet values, room ids, SQL and causes are deliberately excluded from the response/log.
            status = 503;
            response = Map.of("code","HALL_CARRY_UNAVAILABLE","message","暂无法读取本人携带积分","traceId",trace);
        }
        byte[] body = json.writeValueAsBytes(response);
        try (e) {
            e.sendResponseHeaders(status, body.length);
            e.getResponseBody().write(body);
        }
    }

    private static Map<String,Object> read(DataSource source, long actor, long room)
            throws SQLException, com.fasterxml.jackson.core.JsonProcessingException {
        try (var cn = source.getConnection()) {
            // Qualifying room/seat and the owner-only aggregate use one consistent read snapshot.
            cn.setReadOnly(true);
            cn.setTransactionIsolation(java.sql.Connection.TRANSACTION_REPEATABLE_READ);
            cn.setAutoCommit(false);
            try {
                return readFromSnapshot(cn, actor, room);
            } finally {
                cn.rollback();
            }
        }
    }

    private static Map<String,Object> readFromSnapshot(java.sql.Connection cn,long actor,long room)
            throws SQLException, com.fasterxml.jackson.core.JsonProcessingException {
        // The database projects only the authorized account's own carry (neither full aggregate nor other wallet fields).
        // Exact active club-membership and room-seat checks share the same current database snapshot.
        String stmt = """
                SELECT r.club_id, t.template_index,
                    JSON_EXTRACT(s.state_json,'$.id'),
                    JSON_EXTRACT(s.state_json,'$.settings.unionId'),
                    JSON_EXTRACT(registry.state_json,CONCAT('$.settings."templateScope.',
                        IF(t.template_index REGEXP '^[1-9][0-9]{0,9}$', t.template_index,'0'),'"')),
                    JSON_EXTRACT(registry.state_json,'$.settings.unionTemplateStartIndex'),
                    JSON_EXTRACT(s.state_json,CONCAT('$.members."',m.account_id,'"')),
                    JSON_EXTRACT(s.state_json,CONCAT('$.memberExtras."',m.account_id,'".clubCent')),
                    JSON_TYPE(JSON_EXTRACT(s.state_json,'$.memberExtras')),
                    JSON_CONTAINS_PATH(s.state_json,'one',CONCAT('$.memberExtras."',m.account_id,'"')),
                    JSON_EXTRACT(s.state_json,'$.settings.unionOwnerId'),
                    JSON_EXTRACT(s.state_json,'$.settings.unionOwnerClubId'),
                    roster.member_role
                FROM aoo_hall_room r
                JOIN aoo_hall_room_member m ON m.room_id=r.room_id AND m.account_id=? AND m.status='JOINED'
                JOIN aoo_club_member roster ON roster.club_id=r.club_id AND roster.player_id=m.account_id
                    AND roster.member_status='ACTIVE'
                JOIN aoo_club_state s ON s.club_id=r.club_id
                    AND JSON_UNQUOTE(JSON_EXTRACT(s.state_json,'$.status'))='ACTIVE'
                JOIN aoo_club_state registry
                    ON registry.club_id=JSON_EXTRACT(s.state_json,'$.settings.unionOwnerClubId')
                    AND registry.club_id=JSON_EXTRACT(registry.state_json,'$.id')
                    AND registry.club_id=JSON_EXTRACT(registry.state_json,'$.settings.unionOwnerClubId')
                    AND JSON_EXTRACT(registry.state_json,'$.settings.unionId')=JSON_EXTRACT(s.state_json,'$.settings.unionId')
                    AND JSON_UNQUOTE(JSON_EXTRACT(registry.state_json,'$.status'))='ACTIVE'
                JOIN JSON_TABLE(
                    IF(JSON_TYPE(JSON_EXTRACT(registry.state_json,'$.templates'))='ARRAY',
                        JSON_EXTRACT(registry.state_json,'$.templates'),JSON_ARRAY()), '$[*]'
                    COLUMNS(template_id VARCHAR(128) PATH '$.id' NULL ON EMPTY NULL ON ERROR,
                            template_index VARCHAR(32) PATH '$.index' NULL ON EMPTY NULL ON ERROR)
                ) t ON BINARY t.template_id=BINARY r.club_template_code
                    OR BINARY CONCAT('template-',t.template_index)=BINARY r.club_template_code
                WHERE r.room_id=? AND r.scope_type='CLUB' AND r.state IN ('OPEN','PLAYING')
                """;
        try (var q = cn.prepareStatement(stmt)) {
            q.setLong(1,actor); q.setLong(2,room);
            try (var rs = q.executeQuery()) {
                if (!rs.next()) return Map.of();
                long clubId=rs.getLong(1);
                String indexText=rs.getString(2);
                if (clubId <= 0 || indexText==null || !indexText.matches("[1-9][0-9]{0,9}")) return Map.of();
                long index=Long.parseLong(indexText), aggregateId=integer(node(rs.getString(3))), unionId=integer(node(rs.getString(4)));
                JsonNode marker=node(rs.getString(5)), boundary=node(rs.getString(6)),
                        actorRole=node(rs.getString(7)), amount=node(rs.getString(8));
                boolean noWalletEntry="OBJECT".equals(rs.getString(9)) && rs.getInt(10)==0 && !rs.wasNull();
                long allianceOwner=integer(node(rs.getString(11))), ownerClub=integer(node(rs.getString(12)));
                String currentRole=rs.getString(13);
                if (rs.next() || aggregateId!=clubId || unionId<=0 || actorRole==null
                        || !actorRole.isTextual() || actorRole.asText().isBlank()) return Map.of();
                if (marker==null || marker.isNull()) {
                    long cutoff=integer(boundary);
                    if (cutoff<0 || index<=cutoff) return Map.of();
                } else if (!marker.isTextual() || !marker.asText().equals("UNION:"+unionId)) {
                    return Map.of();
                }
                // The authoritative owner balance is the current remainder of this circle only.
                if (AllianceScorePool.isDerivedOwner(unionId, actorRole.asText())) {
                    if (!"OWNER".equals(currentRole) || allianceOwner<=0 || ownerClub<=0
                            || (ownerClub==clubId && allianceOwner!=actor)) return Map.of();
                    return ownerCarry(cn,room,clubId,unionId,actor);
                }
                // A member's normal game carry never includes the safe-box amount.
                // The active Club CGetClubRankCent initializes an entirely absent member entry to
                // zero after membership is confirmed. A present but corrupt/incomplete entry is unknown.
                if (noWalletEntry) return projection(room,clubId,unionId,"0");
                if (amount==null || (!amount.isTextual()&&!amount.isNumber())) return Map.of();
                BigDecimal carry;
                try { carry=new BigDecimal(amount.asText()); }
                catch (NumberFormatException invalid) { return Map.of(); }
                if (carry.precision()>38 || carry.scale() < -30 || carry.scale()>18) return Map.of();
                String exact=carry.stripTrailingZeros().toPlainString();
                if (exact.length()>40) return Map.of();
                return projection(room,clubId,unionId,exact);
            }
        }
    }

    /** Fetch one owner-specific remainder, never another member's amount or insurance balance. */
    private static Map<String,Object> ownerCarry(java.sql.Connection cn,long room,long club,long union,long owner)
            throws SQLException, com.fasterxml.jackson.core.JsonProcessingException {
        final String stmt = """
                WITH scoped AS (
                    SELECT state_json j FROM aoo_club_state WHERE club_id=?
                      AND JSON_TYPE(JSON_EXTRACT(state_json,'$.members'))='OBJECT'
                      AND JSON_TYPE(JSON_EXTRACT(state_json,'$.memberExtras'))='OBJECT'
                ), projected AS (
                    SELECT m.uid,
                      JSON_CONTAINS_PATH(j,'one',CONCAT('$.memberExtras."',m.uid,'"')) has_entry,
                      JSON_UNQUOTE(JSON_EXTRACT(j,CONCAT('$.memberExtras."',m.uid,'".clubCent'))) v
                    FROM scoped
                    JOIN JSON_TABLE(JSON_KEYS(j,'$.members'),'$[*]' COLUMNS(uid VARCHAR(255) PATH '$'
                      NULL ON EMPTY NULL ON ERROR)) m
                      ON m.uid REGEXP '^[1-9][0-9]{0,19}$'
                      AND BINARY m.uid<>BINARY CAST(? AS CHAR)
                    UNION ALL
                    SELECT m.uid,
                      JSON_CONTAINS_PATH(j,'one',CONCAT('$.memberExtras."',m.uid,'".caseClubCent')),
                      JSON_UNQUOTE(JSON_EXTRACT(j,CONCAT('$.memberExtras."',m.uid,'".caseClubCent')))
                    FROM scoped
                    JOIN JSON_TABLE(JSON_KEYS(j,'$.members'),'$[*]' COLUMNS(uid VARCHAR(255) PATH '$'
                      NULL ON EMPTY NULL ON ERROR)) m
                      ON m.uid REGEXP '^[1-9][0-9]{0,19}$'
                )
                , normalized AS (
                    SELECT has_entry,
                      CASE WHEN v REGEXP '^[+-]?(0|[1-9][0-9]{0,37})([.][0-9]{1,38})?([eE][+-]?[0-9]{1,2})?$'
                        THEN LOWER(v) END v
                    FROM projected
                ), decimal_shape AS (
                    SELECT has_entry,v,
                      REGEXP_REPLACE(SUBSTRING_INDEX(v,'e',1),'^[+-]','') mantissa,
                      CASE WHEN LOCATE('e',v)>0 THEN CAST(SUBSTRING_INDEX(v,'e',-1) AS SIGNED) ELSE 0 END exponent
                    FROM normalized
                ), exact_allocations AS (
                    SELECT has_entry,
                           CASE WHEN v IS NOT NULL
                             AND LENGTH(SUBSTRING_INDEX(mantissa,'.',1))+exponent<=47
                             AND (CASE WHEN LOCATE('.',mantissa)>0 THEN LENGTH(SUBSTRING_INDEX(mantissa,'.',-1)) ELSE 0 END)
                               - exponent - (LENGTH(REPLACE(mantissa,'.','')) -
                                 LENGTH(TRIM(TRAILING '0' FROM REPLACE(mantissa,'.','')))) <= 18
                             THEN CAST(v AS DECIMAL(65,18)) END exact_cent
                    FROM decimal_shape
                ), aggregated AS (
                    SELECT COALESCE(SUM(exact_cent),0) allocated,
                      COALESCE(SUM(CASE WHEN has_entry IS NULL OR (has_entry=1 AND exact_cent IS NULL)
                        THEN 1 ELSE 0 END),0) invalid_entries,
                      COUNT(*) member_count
                    FROM exact_allocations
                )
                SELECT JSON_EXTRACT(j,'$.settings.unionTotalScore'),
                       allocated,invalid_entries,2*JSON_LENGTH(j,'$.members')-1,member_count,
                       JSON_EXTRACT(j,'$.settings.unionBalanceOffset')
                FROM scoped CROSS JOIN aggregated
                """;
        try (var q=cn.prepareStatement(stmt)) {
            q.setLong(1,club);q.setLong(2,owner);
            try (var rs=q.executeQuery()) {
                if (!rs.next() || rs.getLong(3)!=0 || rs.getLong(4)!=rs.getLong(5)) return Map.of();
                long total=integer(node(rs.getString(1)));
                if (total<0) return Map.of();
                BigDecimal balance=AllianceScorePool.available(BigDecimal.valueOf(total),
                        AllianceRoomEntryScore.decimal(node(rs.getString(6))), rs.getBigDecimal(2)).max(BigDecimal.ZERO);
                String exact=balance.stripTrailingZeros().toPlainString();
                if (exact.length()>40) return Map.of();
                return projection(room,club,union,exact);
            }
        }
    }

    private static Map<String,Object> projection(long room,long club,long union,String exact) {
        return Map.of("roomId",room,"clubId",club,"unionId",union,"carryCent",exact);
    }
    private static JsonNode node(String raw) throws com.fasterxml.jackson.core.JsonProcessingException {
        return raw==null ? null : NUMBERS.readTree(raw);
    }
    private static long integer(JsonNode node) {
        if (node==null || (!node.isTextual()&&!node.isNumber())) return -1;
        try { return new BigDecimal(node.asText()).longValueExact(); }
        catch (ArithmeticException | NumberFormatException invalid) { return -1; }
    }
}
