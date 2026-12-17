package com.aoo.bcg.lobby;

import com.aoo.bcg.gamespi.RoomBaseScoreValue;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Shared read-only proof for Hall and Gateway; does not load a Saga writer on Gateway. */
final class RoomCreateConfirmedEvidence {
    private static final TypeReference<Map<String,Object>> RECORD = new TypeReference<>() {};
    static final String MARKER = "__aooRoomCreateReceipt";

    private RoomCreateConfirmedEvidence() {}

    static Optional<LobbyRoomCreateSaga.Command> read(Connection tx, long roomId, ObjectMapper json) throws Exception {
        try (var q = tx.prepareStatement("""
                SELECT s.request_id,s.request_hash,s.request_json,s.response_json,s.account_id,s.room_id,s.game_id,s.play_version,
                       r.event_id,r.request_hash AS receipt_hash,r.creator_id,r.room_id AS receipt_room,
                       r.game_id AS receipt_game,r.play_version AS receipt_version,r.occurred_at,r.schema_version
                FROM aoo_room_create_saga s
                LEFT JOIN aoo_room_create_confirmed_receipt r ON r.source_request_id=s.request_id
                WHERE s.room_id=? AND s.step='CONFIRMED'
                """)) {
            q.setLong(1,roomId);
            try (var row = q.executeQuery()) {
                if (!row.next()) return Optional.empty();
                String id = row.getString("request_id"), hash = row.getString("request_hash");
                var request = document(json,row.getString("request_json"));
                var response = document(json,row.getString("response_json"));
                boolean sourceMarked = hasProvenance(request,id,hash), responseMarked = hasProvenance(response,id,hash);
                if (!sourceMarked) return Optional.empty();
                if (!responseMarked || !eventId(id).equals(row.getString("event_id"))
                        || !Objects.equals(hash,row.getString("receipt_hash"))
                        || row.getLong("account_id") != row.getLong("creator_id")
                        || row.getLong("room_id") != row.getLong("receipt_room")
                        || row.getInt("game_id") != row.getInt("receipt_game")
                        || !Objects.equals(row.getString("play_version"),row.getString("receipt_version"))
                        || row.getObject("occurred_at") == null || row.getInt("schema_version") != 1)
                    throw new IllegalStateException("room final receipt identity mismatch");
                request.remove(MARKER);
                var result = validateRequest(json,request,id,hash,row.getLong("account_id"),
                        roomId,row.getInt("game_id"),row.getString("play_version"));
                if (row.next()) throw new IllegalStateException("rematch source has multiple create receipts");
                return Optional.of(result);
            }
        }
    }

    private static Map<String,Object> document(ObjectMapper json,String value) throws Exception {
        return value == null ? new LinkedHashMap<>() : json.readValue(value,RECORD);
    }

    static Map<String,Object> provenance(String id,String hash) {
        return Map.of("schemaVersion",1,"producer","LobbyRoomCreateSagaStore","eventId",eventId(id),"requestHash",hash);
    }

    static boolean hasProvenance(Map<String,Object> document,String id,String hash) {
        if (!document.containsKey(MARKER)) return false;
        if (!provenance(id,hash).equals(document.get(MARKER)))
            throw new IllegalStateException("room creation receipt provenance is unknown or damaged");
        return true;
    }

    static String eventId(String id) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(("ROOM_CREATED_CONFIRMED:v1:"+id).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static LobbyRoomCreateSaga.Command validateRequest(ObjectMapper json,Map<String,Object> body,String id,
                                                        String persistedHash,long account,long room,int game,String version) throws Exception {
        var parsed = LobbyRoomCreateSaga.Command.parse(account,id,body,
                LobbyRoomCreateSaga.CreationOrigin.persisted(body.get("_creationOrigin")));
        if (!(body.get("admission") instanceof Map<?,?> rawAdmission))
            throw new IllegalStateException("final room request admission provenance is unavailable");
        Map<String,Object> admission = new LinkedHashMap<>();
        for (var entry : rawAdmission.entrySet()) {
            if (!(entry.getKey() instanceof String key)) throw new IllegalStateException("invalid stored admission key");
            admission.put(key,entry.getValue());
        }
        var trusted = new LobbyRoomCreateSaga.Command(parsed.accountId(),parsed.requestId(),parsed.roomId(),
                parsed.gameId(),parsed.playVersion(),parsed.ruleRevision(),parsed.clientVersion(),parsed.stateVersion(),
                parsed.rules(),parsed.scope(),Map.copyOf(admission),parsed.traceId(),parsed.creationOrigin(),parsed.requestHash())
                .withValidatedRules(parsed.rules());
        Map<String,Object> known = json.readValue(json.writeValueAsString(trusted.requestBody()),RECORD);
        if (!body.equals(known) || trusted.roomId()!=room || trusted.gameId()!=game || !trusted.playVersion().equals(version))
            throw new IllegalStateException("final room persisted request identity or hash is damaged");
        if (!trusted.requestHash().equals(persistedHash)) trusted = restoreExactDisplayScore(trusted);
        if (!trusted.requestHash().equals(persistedHash))
            throw new IllegalStateException("final room persisted request identity or hash is damaged");
        return trusted;
    }

    /** MySQL JSON may turn 1.00 into 1.0; allow only the exact independently locked hundredths. */
    private static LobbyRoomCreateSaga.Command restoreExactDisplayScore(LobbyRoomCreateSaga.Command command) {
        int minor = exactLockedDisplayMinor(command.rules());
        if (minor == 0) return command;
        var rehydrated = new LinkedHashMap<>(command.rules());
        rehydrated.put(RoomBaseScore.REQUEST_KEY,RoomBaseScoreValue.decimal(minor));
        return command.withValidatedRules(rehydrated);
    }

    static boolean sameRuleValues(Map<String,Object> confirmed, Map<?,?> stored) {
        for (var entry : confirmed.entrySet()) {
            String key = entry.getKey();
            if (!stored.containsKey(key)) return false;
            if (Objects.equals(entry.getValue(),stored.get(key))) continue;
            // The only allowed representation change is a signed display decimal
            // with the same independently confirmed minor units and currency scale.
            if (!RoomBaseScore.REQUEST_KEY.equals(key)) return false;
            int expected = exactLockedDisplayMinor(confirmed);
            if (expected == 0 || expected != exactLockedDisplayMinor(stored)) return false;
        }
        return true;
    }

    static int exactLockedDisplayMinor(Map<?,?> rules) {
        Object scale = rules.get(RoomBaseScore.RUNTIME_SCALE_KEY), score = rules.get(RoomBaseScore.RUNTIME_VALUE_KEY);
        if (!(scale instanceof Integer || scale instanceof Long) || ((Number) scale).longValue() != RoomBaseScore.SCALE
                || !(score instanceof Integer || score instanceof Long)) return 0;
        try {
            int minor = RoomBaseScoreValue.minorUnits(rules.get(RoomBaseScore.REQUEST_KEY));
            return ((Number) score).longValue() == minor ? minor : 0;
        } catch (IllegalArgumentException invalid) {
            return 0;
        }
    }
}
