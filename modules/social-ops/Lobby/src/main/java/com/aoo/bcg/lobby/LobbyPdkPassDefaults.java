package com.aoo.bcg.lobby;

import com.aoo.bcg.gamespi.GameIdentityPolicy;
import java.util.*;

/** Applies a new-room default to the verified opening schema without rewriting a published release. */
final class LobbyPdkPassDefaults {
    private static final Set<String> PASS = Set.of("may_pass", "manual_pass", "not_required_beat");
    private LobbyPdkPassDefaults() {}

    @SuppressWarnings("unchecked")
    static Map<String,Object> projectUi(Map<String,Object> schema, long gameId, String version) {
        return (Map<String,Object>) project((Object) schema, gameId, version);
    }

    static Object project(Object schema, Long gameId, String version) {
        if (!(schema instanceof Map<?,?> root) || !(root.get("fields") instanceof List<?> fields)) return schema;
        if (gameId == null && root.get("gameId") instanceof Number n) gameId = n.longValue();
        if (version == null && root.get("playVersion") instanceof String v) version = v;
        if (gameId == null || gameId < 1 || gameId > Integer.MAX_VALUE) return schema;
        var identity = GameIdentityPolicy.currentById(gameId.intValue()).orElse(null);
        if (identity == null || !"poker:pao-de-kuai".equals(identity.family())
                || !identity.playVersion().equals(version)) return schema;
        List<Object> revised = new ArrayList<>(fields.size());
        boolean changed = false;
        for (Object value : fields) {
            if (value instanceof Map<?,?> f && "playRule".equals(f.get("key"))
                    && f.get("defaultValue") instanceof List<?> defaults
                    && defaults.stream().anyMatch(PASS::contains)) {
                var field = copy(f);
                var selected = defaults.stream().filter(v -> !PASS.contains(v)).toList();
                field.put("defaultValue", selected);
                if (f.get("options") instanceof List<?> options) {
                    List<Integer> indexes = new ArrayList<>();
                    for (int i=0; i<options.size(); i++)
                        if (options.get(i) instanceof Map<?,?> option && selected.contains(option.get("value")))
                            indexes.add(i);
                    field.put("defaultCandidateIndexes", List.copyOf(indexes));
                }
                revised.add(Map.copyOf(field));
                changed = true;
            } else revised.add(value);
        }
        if (!changed) return schema;
        var projected = copy(root);
        projected.put("fields", List.copyOf(revised));
        return Map.copyOf(projected);
    }

    private static Map<String,Object> copy(Map<?,?> map) {
        var out = new LinkedHashMap<String,Object>();
        map.forEach((key,value) -> out.put(String.valueOf(key),value));
        return out;
    }
}
