package com.aoo.bcg.admin;

import com.aoo.bcg.billing.JdbcRoomCardCostQuery;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

final class AdminRoomCardCost {
    static final String PATH = "/api/v2/admin/room-card-cost";
    static final String BUTTON = "room-card-cost-list";
    static final String READ = "room-card-cost.read";
    static final String SCOPE = "ROOM_CARD";
    static final String SCOPE_GRANT_PREFIX = "scope." + SCOPE + ".";

    private static final Set<String> FILTERS = Set.of("from", "to", "payerId", "page", "pageSize");

    static boolean validScope(String value) {
        if ("hall".equals(value)) return true;
        if (value == null || !value.startsWith("club-")) return false;
        try {
            positive(value.substring(5));
            return true;
        } catch (IllegalArgumentException error) {
            return false;
        }
    }

    static boolean canQuery(AdminAuthorizationService authorization, long operatorId, String target, boolean owner) {
        return validScope(target) && (owner || authorization.allowed(operatorId, READ)
                && authorization.allowed(operatorId, SCOPE_GRANT_PREFIX + target));
    }

    static JdbcRoomCardCostQuery.Filter filter(String path, String rawQuery) {
        if (!path.startsWith(PATH + "/")) throw new IllegalArgumentException("room-card scope required");
        String scope = path.substring(PATH.length() + 1);
        if (!validScope(scope)) throw new IllegalArgumentException("invalid room-card scope");
        long club = "hall".equals(scope) ? 0 : positive(scope.substring(5));
        Map<String, String> params = new HashMap<>();
        if (rawQuery != null && !rawQuery.isEmpty()) {
            if (rawQuery.length() > 512) throw new IllegalArgumentException("room-card query too long");
            for (String entry : rawQuery.split("&", -1)) {
                String[] pair = entry.split("=", 2);
                if (pair.length != 2 || !FILTERS.contains(pair[0]) || params.putIfAbsent(pair[0], pair[1]) != null)
                    throw new IllegalArgumentException("invalid room-card query");
            }
        }
        Long payer = params.containsKey("payerId") ? positive(params.get("payerId")) : null;
        return new JdbcRoomCardCostQuery.Filter(club, date(params.get("from")), date(params.get("to")), payer,
                integer(params.get("page"), 1), integer(params.get("pageSize"), 20));
    }

    private static long positive(String v) {
        if (v == null || !v.matches("[1-9][0-9]{0,18}")) throw new IllegalArgumentException("invalid room-card ID");
        return Long.parseLong(v);
    }

    private static int integer(String v, int fallback) {
        if (v == null) return fallback;
        if (!v.matches("[1-9][0-9]{0,2}")) throw new IllegalArgumentException("invalid room-card paging");
        return Integer.parseInt(v);
    }

    private static LocalDate date(String v) {
        if (v == null || !v.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"))
            throw new IllegalArgumentException("room-card dates are required");
        try {
            return LocalDate.parse(v);
        } catch (DateTimeParseException error) {
            throw new IllegalArgumentException("invalid room-card date", error);
        }
    }

    private AdminRoomCardCost() {}
}
