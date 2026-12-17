package com.aoo.bcg.lobby;

import com.aoo.bcg.gamespi.PublishedPdkDisplayBaseScore;
import com.aoo.bcg.gamespi.RuntimeMetadataProjection;
import com.aoo.bcg.hall.http.HallError;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** Hall boundary for the opt-in, signed, ordinary PDK bottom score. */
final class LobbyPublishedPdkBaseScore {
    private LobbyPublishedPdkBaseScore() {}

    static Map<String,Object> ui(Map<String,Object> existing, RuntimeMetadataProjection projection,
                                 RuntimeMetadataProjection.Entry row) {
        boolean supported = PublishedPdkDisplayBaseScore.supports(projection, row);
        if (!supported && !existing.containsKey(RoomBaseScore.UI_KEY)) return existing;
        Map<String,Object> result = new LinkedHashMap<>(existing);
        if (supported) result.put(RoomBaseScore.UI_KEY, RoomBaseScore.input());
        else result.remove(RoomBaseScore.UI_KEY); // Do not expose an unbound SQL UI descriptor.
        return Collections.unmodifiableMap(result);
    }

    static boolean ordinaryConfiguration(Map<String,Object> configuration) {
        return configuration.get("gameId") instanceof Number game
                && game.longValue() > 0 && game.longValue() <= Integer.MAX_VALUE
                && configuration.get("playVersion") instanceof String version
                && PublishedPdkDisplayBaseScore.ordinaryCurrent(game.intValue(), version);
    }

    static boolean advertises(Map<String,Object> configuration) {
        return ordinaryConfiguration(configuration)
                && configuration.get("ui") instanceof Map<?,?> ui
                && RoomBaseScore.input().equals(ui.get(RoomBaseScore.UI_KEY));
    }

    /** Missing score opts in only when Hall can prove the advertised signed contract. */
    static boolean usesDisplayInput(Map<String,Object> submitted, RuntimeMetadataProjection projection,
                                    int gameId, String playVersion) {
        if (!PublishedPdkDisplayBaseScore.ordinaryCurrent(gameId, playVersion)) return false;
        if (submitted.containsKey(RoomBaseScore.REQUEST_KEY)) return true; // Invalid explicit input must reject, not fall back.
        if (submitted.containsKey(RoomBaseScore.RUNTIME_VALUE_KEY) || projection == null) return false;
        return projection.rows().stream().filter(r -> r.gameId() == gameId && r.playVersion().equals(playVersion))
                .anyMatch(r -> PublishedPdkDisplayBaseScore.supports(projection, r));
    }

    static Map<String,Object> normalize(Object signedValidator, Map<String,Object> submitted,
            RuntimeMetadataProjection projection, RuntimeMetadataProjection.Entry bound) {
        if (!PublishedPdkDisplayBaseScore.supports(projection, bound)) throw unavailable();
        int minor = RoomBaseScore.forDisplayOnlyRequest(submitted);
        Map<String,Object> legacySelections = new LinkedHashMap<>(submitted);
        legacySelections.remove(RoomBaseScore.REQUEST_KEY);
        Map<String,Object> validated = LobbyRoomRuleSchemaValidator.validate(signedValidator, legacySelections,
                bound.gameId(), bound.playVersion());
        Map<String,Object> output = new LinkedHashMap<>(validated);
        output.putAll(RoomBaseScore.lockedValues(minor));
        return Map.copyOf(output);
    }

    static HallError unavailable() {
        return HallError.bad("HALL_RULE_DISABLED", "该玩法尚未开放可编辑底分");
    }
}
