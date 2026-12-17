package com.aoo.bcg.lobby;

import com.aoo.bcg.hall.http.HallError;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.Objects;

/** Uses the Club aggregate, not a score sent by a player or the Hall roster projection. */
public final class AllianceRoomEntryScore {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);

    private AllianceRoomEntryScore() {}

    /** The viewer modes already selected by Gateway do not acquire a real seat on Hall join. */
    public static boolean spectateFirst(String gameCode) {
        return java.util.Set.of("chengdu2999","quanguo2998","quanguo2997").contains(gameCode);
    }

    static Policy newRoomPolicy(Connection tx, LobbyRoomCreateSaga.Command command,
                                Map<String,Object> validatedRules,String trustedGameCode) throws SQLException {
        if (!command.scope().club()) return null;
        long clubId = command.scope().clubId();
        JsonNode state = clubState(tx, clubId);
        JsonNode settings = state.path("settings");
        long unionId = integer(settings.path("unionId"));
        JsonNode template = allianceTemplate(state, settings, command.scope().templateCode(), unionId);
        if (template == null) return null;
        JsonNode floor = entry(validatedRules == null
                || command.creationOrigin() != LobbyRoomCreateSaga.CreationOrigin.CLUB_TEMPLATE_ENTRY
                ? null : JSON.valueToTree(validatedRules));
        if (floor == null && !template.isMissingNode()) floor = entry(object(template.path("rules").asText()));
        BigDecimal minimum = decimal(floor);
        if (minimum.signum() < 0) throw unavailable();
        String gameCode=trustedGameCode;
        if(gameCode==null)try(var q=tx.prepareStatement("SELECT game_code FROM aoo_game_catalog WHERE game_id=?")) {
            q.setLong(1,command.gameId());
            try(var rows=q.executeQuery()) {
                if(!rows.next())throw unavailable();
                gameCode=rows.getString(1);
            }
        }
        if (!spectateFirst(gameCode)) AllianceSeatWarnings.require(state, command.accountId(), minimum);
        return new Policy(clubId, unionId, minimum);
    }

    public record Policy(long clubId, long unionId, BigDecimal minimum) {
        void insert(Connection tx,long roomId) throws SQLException { insert(tx,roomId,null); }

        void insert(Connection tx,long roomId,String trustedGameCode) throws SQLException {
            try (var q = tx.prepareStatement("""
                    INSERT INTO aoo_hall_room_entry_policy(room_id,club_id,union_id,minimum_score,round_points)
                    VALUES (?,?,?,?,?)
                    """)) {
                q.setLong(1,roomId); q.setLong(2,clubId); q.setLong(3,unionId);
                q.setString(4,minimum.toPlainString());
                String rollout=System.getenv("AOO_ALLIANCE_ROUND_POINTS_GAME_CODES");
                // CX can carry a pooled amount across rounds; a player-only recollection is not safe.
                q.setBoolean(5,trustedGameCode!=null&&!"chengdu2999".equals(trustedGameCode)&&rollout!=null&&java.util.Arrays.stream(rollout.split(","))
                        .map(String::strip).anyMatch(trustedGameCode::equals));
                q.executeUpdate();
            }
        }

        void require(Connection tx,long account) throws SQLException {
            JsonNode state=clubState(tx,clubId);
            if (integer(state.path("settings").path("unionId"))!=unionId) throw unavailable();
            AllianceSeatWarnings.require(state,account,minimum);
        }
    }

    static Policy policy(Connection tx,long roomId) throws SQLException {
        try (var q = tx.prepareStatement("""
                SELECT club_id,union_id,minimum_score FROM aoo_hall_room_entry_policy WHERE room_id=? FOR UPDATE
                """)) {
            q.setLong(1,roomId);
            try(var rows=q.executeQuery()) {
                return rows.next()?new Policy(rows.getLong(1),rows.getLong(2),
                        decimal(JSON.getNodeFactory().textNode(rows.getString(3)))):null;
            }
        }
    }

    public static void requireNativeSeat(Connection tx,long roomId,long actor) throws SQLException {
        // This is called inside the authoritative snapshot transaction. Hall's
        // observer slot alone does not establish a real seat.
        try(var q=tx.prepareStatement("""
                SELECT h.club_id,m.status FROM aoo_hall_room h
                   LEFT JOIN aoo_hall_room_member m ON m.room_id=h.room_id AND m.account_id=?
                 WHERE h.room_id=? FOR UPDATE
                """)) {
            q.setLong(1,actor); q.setLong(2,roomId);
            try(var rows=q.executeQuery()) {
                if (!rows.next() || rows.getLong(1)<=0) return;
                long clubId=rows.getLong(1);
                Policy policy=policy(tx,roomId);
                if (policy==null) return; // Never infer an old room from today's template.
                if (policy.clubId()!=clubId || !"JOINED".equals(rows.getString(2))) throw unavailable();
                policy.require(tx,actor);
            }
        }
    }

    /** Billing must refuse before binding or reserving a charge. */
    public static void requireNewCreate(Connection tx,LobbyRoomCreateSaga.Command command) throws SQLException {
        requireNewCreate(tx,command,null);
    }

    public static void requireNewCreate(Connection tx,LobbyRoomCreateSaga.Command command,
                                       String trustedGameCode) throws SQLException {
        newRoomPolicy(tx,command,command.creationOrigin()==LobbyRoomCreateSaga.CreationOrigin.CLUB_TEMPLATE_ENTRY
                ?command.rules():null,trustedGameCode);
    }

    static void requireCreate(Connection tx, LobbyRoomCreateSaga.Command command) throws SQLException {
        if (!command.scope().club()) return;
        boolean fromTemplate = command.creationOrigin() == LobbyRoomCreateSaga.CreationOrigin.CLUB_TEMPLATE_ENTRY;
        require(tx, command.scope().clubId(), command.scope().templateCode(), command.accountId(),
                fromTemplate ? command.rules() : null);
    }

    static void requireJoin(Connection tx, long clubId, String templateCode, long account,
                            Map<String,Object> lockedRules) throws SQLException {
        if (clubId > 0) require(tx, clubId, templateCode, account, lockedRules);
    }

    private static void require(Connection tx, long clubId, String templateCode, long account,
                                Map<String,Object> lockedRules) throws SQLException {
        JsonNode state=clubState(tx,clubId);
        JsonNode settings = state.path("settings");
        long unionId = integer(settings.path("unionId"));
        JsonNode template = allianceTemplate(state, settings, templateCode, unionId);
        if (template == null) return; // A verified ordinary Club template is not an alliance room.

        JsonNode entry = entry(lockedRules == null ? null : JSON.valueToTree(lockedRules));
        if (entry == null && !template.isMissingNode()) entry = entry(object(template.path("rules").asText()));
        if (entry == null) return; // No entry threshold is configured.
        BigDecimal minimum = decimal(entry);
        if (minimum.signum() < 0) throw unavailable();
        if (minimum.signum() == 0) return;

        String accountKey = Long.toString(account);
        JsonNode members = state.path("members");
        JsonNode role = members.path(accountKey);
        if (!role.isTextual() || role.asText().isBlank())
            throw new HallError(403, "HALL_CLUB_MEMBERSHIP_REQUIRED", "active club membership required");
        JsonNode extras = state.path("memberExtras");
        BigDecimal balance;
        if ("OWNER".equals(role.asText())) {
            // Same authority as ClubDispatchService.memberClubCent: the owner holds
            // the unallocated remainder of this club's score pool.
            balance = BigDecimal.valueOf(integer(settings.path("unionTotalScore")));
            var accounts = members.fieldNames();
            while (accounts.hasNext()) {
                String member = accounts.next();
                balance = balance.subtract(decimal(extras.path(member).path("caseClubCent")));
                if (!member.equals(accountKey))
                    balance = balance.subtract(decimal(extras.path(member).path("clubCent")));
            }
        } else balance = decimal(extras.path(accountKey).path("clubCent"));
        if (balance.compareTo(minimum) < 0)
            throw new HallError(403, "HALL_ALLIANCE_ENTRY_SCORE_INSUFFICIENT",
                    "联盟入场积分不足，需至少 " + minimum.stripTrailingZeros().toPlainString() + " 分");
    }

    private static JsonNode clubState(Connection tx,long clubId) throws SQLException {
        JsonNode state;
        try (var query = tx.prepareStatement("SELECT state_json FROM aoo_club_state WHERE club_id=? FOR UPDATE")) {
            query.setLong(1, clubId);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) throw unavailable();
                state = object(rows.getString(1));
            }
        }
        if (integer(state.path("id")) != clubId || !"ACTIVE".equals(state.path("status").asText()))
            throw unavailable();
        return state;
    }

    private static JsonNode allianceTemplate(JsonNode state, JsonNode settings, String code, long unionId) {
        JsonNode templates = state.path("templates");
        JsonNode found = null;
        for (JsonNode item : templates) {
            if (Objects.equals(code, item.path("id").asText()) ||
                    Objects.equals(code, "template-" + integer(item.path("index")))) {
                if (found != null) throw unavailable();
                found = item;
            }
        }
        if (found == null) {
            if (unionId == 0) return null;
            if ("default".equals(code) && templates.isEmpty()) return templates.path(0);
            throw unavailable(); // Do not guess the mode from an unmatched table.
        }
        long index = integer(found.path("index"));
        JsonNode marker = settings.path("templateScope." + index);
        if ("CLUB".equals(marker.asText())) return null;
        if (unionId > 0 && ("UNION:" + unionId).equals(marker.asText())) return found;
        if (!marker.isMissingNode() && !marker.isNull()) throw unavailable();
        JsonNode boundary = settings.path("unionTemplateStartIndex");
        if (boundary.isNull() || boundary.isMissingNode()) {
            if (unionId == 0) return null;
            throw unavailable();
        }
        if (index <= integer(boundary)) return null;
        if (unionId == 0) throw unavailable();
        return found;
    }

    private static JsonNode entry(JsonNode rules) {
        if (rules == null) return null;
        // The UI and stored configuration prefer JoinGamePoint over the legacy alias.
        JsonNode point = rules.get("JoinGamePoint");
        if (point == null || point.isNull()) point = rules.get("roomSportsThreshold");
        return point == null || point.isNull() ? null : point;
    }

    private static JsonNode object(String raw) {
        try {
            JsonNode node = JSON.readTree(raw);
            if (node != null && node.isObject()) return node;
        } catch (JsonProcessingException invalid) { /* Reject unverified authority below. */ }
        throw unavailable();
    }

    static BigDecimal decimal(JsonNode value) {
        if (value.isNull() || value.isMissingNode()) return BigDecimal.ZERO;
        if (value.isNumber() || value.isTextual()) {
            try {
                BigDecimal score = new BigDecimal(value.asText());
                if (score.precision() <= 40 && Math.abs((long)score.scale()) <= 40) return score;
            }
            catch (NumberFormatException invalid) { /* Reject malformed amounts. */ }
        }
        throw unavailable();
    }

    static long integer(JsonNode value) {
        try {
            long n = decimal(value).longValueExact();
            if (n >= 0) return n;
        } catch (ArithmeticException invalid) { /* Reject malformed identifiers. */ }
        throw unavailable();
    }

    private static HallError unavailable() {
        return new HallError(503, "HALL_ALLIANCE_ENTRY_SCORE_UNAVAILABLE", "暂无法核对联盟入场积分，请刷新后重试");
    }
}
