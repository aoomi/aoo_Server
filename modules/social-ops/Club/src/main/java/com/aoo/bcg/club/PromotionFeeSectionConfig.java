package com.aoo.bcg.club;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Scoped registration-fee section settings in the existing club aggregate. */
final class PromotionFeeSectionConfig {
    private static final BigDecimal ZERO = new BigDecimal("0.00");
    static final String PREFIX = "promotionShareSection.";

    private PromotionFeeSectionConfig() {}

    static long clubId(Map<String, Object> payload) {
        long clubId = packetId(payload, "clubId");
        long opClubId = packetId(payload, "opClubId");
        if (clubId != 0 && opClubId != 0 && clubId != opClubId)
            throw new SecurityException("promotion section club mismatch");
        requireOrdinaryScope(payload, "unionFlag");
        requireOrdinaryScope(payload, "unionId");
        if (clubId == 0 && opClubId == 0) throw new IllegalArgumentException("clubId is required");
        return clubId != 0 ? clubId : opClubId;
    }

    static long target(Map<String, Object> payload) {
        long target = packetId(payload, "opPid");
        long pid = packetId(payload, "pid");
        if (target == 0) throw new IllegalArgumentException("opPid is required");
        if (pid != 0 && pid != target) throw new SecurityException("promotion section member mismatch");
        return target;
    }

    static Map<String, Object> read(JdbcClubService.State state, long target) {
        Map<Integer, BigDecimal> configured = configured(state, target);
        List<Map<String, Object>> rows = new ArrayList<>();
        BigDecimal minAllowed = null;
        for (var band : PromotionFeeSections.bands()) {
            BigDecimal allowed = allowance(state, target, band);
            if (minAllowed == null || allowed.compareTo(minAllowed) < 0) minAllowed = allowed;
            rows.add(Map.of("unionSectionId", band.id(), "beginValue", band.begin(), "endValue", band.end(),
                    "allowShareToValue", allowed, "shareToSelfValue", configured.getOrDefault(band.id(), ZERO),
                    "configured", configured.containsKey(band.id())));
        }
        return Map.of("promotionShareSectionItems", List.copyOf(rows), "minAllowShareToValue", minAllowed);
    }

    static Map<Integer, BigDecimal> submitted(Object packetRows) {
        if (!(packetRows instanceof List<?> rows) || rows.isEmpty() || rows.size() > PromotionFeeSections.bands().size())
            throw new IllegalArgumentException("promotion section rows required");
        Map<Integer, BigDecimal> submitted = new LinkedHashMap<>();
        for (Object item : rows) {
            if (!(item instanceof Map<?, ?> row)) throw new IllegalArgumentException("invalid promotion section row");
            long rawId = exactInteger(row.get("unionSectionId"), "unionSectionId");
            if (rawId <= 0 || rawId > PromotionFeeSections.bands().size())
                throw new IllegalArgumentException("unknown promotion section id");
            int id = (int) rawId;
            if (submitted.putIfAbsent(id, exactShare(row.get("shareToSelfValue"))) != null)
                throw new IllegalArgumentException("duplicate promotion section id");
        }
        return Map.copyOf(submitted);
    }

    static JdbcClubService.State write(JdbcClubService.State state, long target, Map<Integer, BigDecimal> submitted) {
        Map<Integer, BigDecimal> prior = configured(state, target);
        Map<String, BigDecimal> saved = new LinkedHashMap<>();
        prior.forEach((band, value) -> saved.put(Integer.toString(band), value));
        submitted.forEach((id, value) -> {
            // The current client resubmits untouched rows, including all default zeros.
            // A default zero is not evidence that anyone enabled that band.
            BigDecimal previous = prior.get(id);
            if ((previous == null && value.signum() == 0) || value.equals(previous)) return;
            if (value.compareTo(allowance(state, target, PromotionFeeSections.bands().get(id - 1))) > 0)
                throw new IllegalArgumentException("promotion section share exceeds available amount");
            // Client begin/end values are display data, not authority over the server's bands.
            saved.put(Integer.toString(id), value);
        });
        if (saved.isEmpty()) return state;
        Map<String, Object> settings = new LinkedHashMap<>(state.settings());
        settings.put(PREFIX + target, Map.copyOf(saved));
        return JdbcClubService.copy(state, state.name(), state.status(), state.members(), state.templates(),
                state.tables(), state.invites(), state.records(), state.ledger(), Map.copyOf(settings),
                state.applications(), state.memberExtras(), state.groupings(), state.roomBans(), state.viewedRooms());
    }

    // Build the acknowledgement from authoritative readback, not the request or a stale replay receipt.
    static Map<String, Object> receipt(JdbcClubService.State state, long target, Map<Integer, BigDecimal> submitted) {
        Map<Integer, BigDecimal> exact = configured(state, target);
        Map<String, BigDecimal> matched = new LinkedHashMap<>();
        List<Integer> unchangedDefaults = new ArrayList<>();
        for (Map.Entry<Integer, BigDecimal> entry : submitted.entrySet()) {
            BigDecimal persisted = exact.get(entry.getKey());
            if (persisted == null && entry.getValue().signum() == 0) {
                unchangedDefaults.add(entry.getKey());
            } else if (entry.getValue().equals(persisted)) {
                matched.put(entry.getKey().toString(), persisted);
            } else {
                throw new IllegalArgumentException("promotion section save does not match persisted settings");
            }
        }
        return Map.of("saved", !matched.isEmpty(), "clubId", state.id(), "opPid", target,
                "persistedBands", Map.copyOf(matched), "unchangedDefaultBands", List.copyOf(unchangedDefaults));
    }

    static Map<Integer, BigDecimal> configured(JdbcClubService.State state, long target) {
        if (!(state.settings().get(PREFIX + target) instanceof Map<?, ?> raw)) return Map.of();
        Map<Integer, BigDecimal> result = new LinkedHashMap<>();
        for (var band : PromotionFeeSections.bands()) {
            Object value = raw.get(Integer.toString(band.id()));
            if (value != null) result.put(band.id(), exactShare(value));
        }
        return Map.copyOf(result);
    }

    private static BigDecimal allowance(JdbcClubService.State state, long target, PromotionFeeSections.Band band) {
        List<BigDecimal> ancestors = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        seen.add(target);
        long current = target;
        while (!"OWNER".equals(state.members().get(current))) {
            JdbcClubService.MemberExtraState member = state.memberExtras().get(current);
            if (member == null || member.upPlayerId() <= 0 || member.upPlayerId() == current) break;
            long parent = member.upPlayerId();
            if (!state.members().containsKey(parent) || !seen.add(parent))
                throw new IllegalArgumentException("invalid promotion section hierarchy");
            JdbcClubService.MemberExtraState upstream = state.memberExtras().get(parent);
            if (!"OWNER".equals(state.members().get(parent)) && upstream != null && upstream.promotionManager())
                ancestors.add(configured(state, parent).getOrDefault(band.id(), ZERO));
            current = parent;
        }
        return PromotionFeeSections.allowedAtDepth(band, ancestors);
    }

    private static long packetId(Map<String, Object> packet, String key) {
        if (!packet.containsKey(key)) return 0;
        long id = exactInteger(packet.get(key), key);
        if (id <= 0) throw new IllegalArgumentException(key + " must be positive");
        return id;
    }

    private static void requireOrdinaryScope(Map<String, Object> packet, String key) {
        if (packet.containsKey(key) && exactInteger(packet.get(key), key) != 0)
            throw new SecurityException("promotion section is not a union action");
    }

    private static long exactInteger(Object raw, String field) {
        if (!(raw instanceof Number)) throw new IllegalArgumentException(field + " must be numeric");
        try {
            return new BigDecimal(raw.toString()).longValueExact();
        } catch (NumberFormatException | ArithmeticException invalid) {
            throw new IllegalArgumentException(field + " must be an integer", invalid);
        }
    }

    private static BigDecimal exactShare(Object raw) {
        if (!(raw instanceof Number)) throw new IllegalArgumentException("promotion section share must be numeric");
        try {
            BigDecimal value = new BigDecimal(raw.toString());
            if (value.signum() < 0 || value.compareTo(BigDecimal.valueOf(1_000)) > 0)
                throw new IllegalArgumentException("promotion section share out of range");
            return value.setScale(2);
        } catch (NumberFormatException | ArithmeticException invalid) {
            throw new IllegalArgumentException("promotion section share must be exact to two decimals", invalid);
        }
    }
}
