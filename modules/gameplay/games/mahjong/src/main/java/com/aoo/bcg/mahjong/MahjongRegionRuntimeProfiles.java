package com.aoo.bcg.mahjong;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Native bridges share the regional table but never enter the catalog router. */
final class MahjongRegionRuntimeProfiles {
    private static final String RESOURCE = "/mahjong-family-region-config.tsv";
    private static final Map<String,MahjongRegionRuntimeProfile> BY_CODE = load();
    private MahjongRegionRuntimeProfiles() {}

    private static final List<MahjongRegionRuntimeProfile> CATALOG = BY_CODE.values().stream()
            .filter(profile -> !isBridge(profile)).toList();

    private static boolean isBridge(MahjongRegionRuntimeProfile profile) {
        return profile.archetype().startsWith("mahjong/native-bridge/");
    }

    static Optional<MahjongRegionRuntimeProfile> find(String code) {
        return Optional.ofNullable(BY_CODE.get(code)).filter(profile -> !isBridge(profile));
    }

    static Collection<MahjongRegionRuntimeProfile> all() { return CATALOG; }

    static MahjongRegionRuntimeProfile nativeProfile(int gameId, String code) {
        var profile = BY_CODE.get(code);
        if (profile == null || profile.gameId() != gameId || !isBridge(profile) || !profile.sourceAvailable()
                || profile.usesTableSettlement() || !profile.ruleComponents().isEmpty()
                || !profile.family().equals("mahjong:standard")
                || !profile.lifecycleComponents().equals(Set.of("standard-round", "single-winner"))
                || !profile.archetype().equals("mahjong/native-bridge/standard-round/single-winner")
                || !profile.allowedCreateFields().equals(Set.of("baseRoomConfigure", "roomKey", "seatLimit")))
            throw new IllegalArgumentException("invalid native Mahjong profile " + code);
        return profile;
    }

    private static Map<String,MahjongRegionRuntimeProfile> load() {
        LinkedHashMap<String,MahjongRegionRuntimeProfile> out = new LinkedHashMap<>();
        Set<Integer> ids = new HashSet<>();
        try (InputStream input = MahjongRegionRuntimeProfiles.class.getResourceAsStream(RESOURCE)) {
            if (input == null) throw new IllegalStateException("missing " + RESOURCE);
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
                String header = reader.readLine();
                if (header == null || !header.startsWith("gameId\tcode\tfamily\t")) throw new IllegalStateException("invalid Mahjong profile header");
                String line;
                while ((line = reader.readLine()) != null) {
                    String[] v = line.split("\t", -1);
                    if (v.length != 11) throw new IllegalStateException("invalid Mahjong profile columns: " + line);
                    MahjongRegionRuntimeProfile profile = new MahjongRegionRuntimeProfile(Integer.parseInt(v[0]),v[1],v[2],v[3],v[4],
                            csv(v[5]),csv(v[6]),v[7],v[8],csv(v[9]),v[10]);
                    if (!ids.add(profile.gameId())) throw new IllegalStateException("duplicate Mahjong id " + profile.gameId());
                    if (out.putIfAbsent(profile.code(),profile) != null) throw new IllegalStateException("duplicate Mahjong profile " + profile.code());
                }
            }
        } catch (IOException error) { throw new IllegalStateException("cannot read Mahjong profiles",error); }
        if (out.size() != 367 || out.values().stream().filter(MahjongRegionRuntimeProfiles::isBridge).count() != 1)
            throw new IllegalStateException("expected 366 catalog profiles and one native bridge");
        return Collections.unmodifiableMap(out);
    }
    private static Set<String> csv(String value) {
        if (value == null || value.isBlank() || "none".equals(value)) return Set.of();
        return Set.copyOf(Arrays.stream(value.split(",")).map(String::trim).filter(s->!s.isEmpty()).toList());
    }
}
