package com.aoo.bcg.club;

import java.time.Instant;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.function.BiPredicate;
import java.util.function.LongFunction;
import java.nio.charset.StandardCharsets;

/** Versioned opt-in for the embedded club point ledger. Legacy inputs/outputs stay untouched. */
record ClubPointLedgerQuery(Category category, int dateCode, Instant start, Instant end) {
    private static final ZoneId CLUB_ZONE = ZoneId.of("Asia/Shanghai");
    private static final String TARGET_KEY = "legacy-wss:ledger:";
    private static final String ACTOR_KEY = "legacy-wss:ledger.actor:";

    enum Category {
        ALL, MANUAL_ADJUSTMENT, MATCH_RESULT, ROOM_FEE, SHUFFLE_FEE, SHARE_CHANGE,
        SAFE_BOX, LEAGUE_MANAGEMENT, CROSS_LEVEL_EXCEPTION, PERSONNEL_CHANGE, OTHER
    }

    static Map<String,Object> filtered(JdbcClubService.State state, long pid,
                           Map<String,Object> payload, Instant now, LongFunction<Map<String,Object>> profile,
                           BiPredicate<Long,Long> canNameContributor, LongFunction<Object> contributorName,
                           ToLongFunction<JdbcClubService.LedgerState> manualOperator) {
        var query = read(payload, now);
        int page = pageNumber(payload);
        // Unknown/not backed by this ledger is different from a supported empty result.
        if (!query.isSupported()) return query.response(List.of(),page,"UNSUPPORTED_CATEGORY");
        var scoped = state.ledger().stream().filter(row -> pid <= 0 || row.playerId() == pid).toList();
        var pairs = adjustmentPairs(state.ledger());
        var mirrored = new HashSet<JdbcClubService.LedgerState>();
        var adjustmentTargets = new HashMap<JdbcClubService.LedgerState,JdbcClubService.LedgerState>();
        pairs.forEach((target,actor) -> adjustmentTargets.put(actor,target));
        // Collapse the two accounting legs only when the target row is in
        // scope; a member-specific read must not lose its only record.
        pairs.forEach((target, actor) -> { if (pid <= 0 || target.playerId() == pid) mirrored.add(actor); });
        // Keep filtering and deduplication before slicing; a malformed key must
        // not occupy a page or surface as an unclassified copy in ALL.
        var shareKeys=new HashSet<String>();
        record Item(Instant at, Supplier<Map<String,Object>> projection) {}
        var matching = new ArrayList<Item>();
        var people = new HashMap<Long,Map<String,Object>>();
        LongFunction<Map<String,Object>> person = id -> people.computeIfAbsent(id, profile::apply);
        for (var entry : scoped) {
            if (mirrored.contains(entry) || !query.includes(entry)
                    || isShare(entry) && (contributor(state.id(),entry)<=0 || !shareKeys.add(entry.businessKey()))) continue;
            matching.add(new Item(entry.createdAt(), () -> {
                var subject = person.apply(entry.playerId());
                var view = row(entry, subject.get("name"));
                publicId(view, "targetDisplayId", subject, entry.playerId());
                if (isShare(entry)) {
                    long contributor = contributor(state.id(),entry);
                    if (state.members().containsKey(contributor) && canNameContributor.test(entry.playerId(),contributor)) {
                        Object name = contributorName.apply(contributor);
                        if (realContributorName(name, contributor)) view.put("contributorName", ((String)name).strip());
                    }
                }
                if (source(entry) == Category.MANUAL_ADJUSTMENT) {
                    var target = adjustmentTargets.get(entry);
                    if (target != null && state.members().containsKey(target.playerId())
                            && canNameContributor.test(entry.playerId(),target.playerId())) {
                        var recipient = person.apply(target.playerId());
                        view.put("adjustmentTargetName",recipient.get("name"));
                        publicId(view,"adjustmentTargetDisplayId",recipient,target.playerId());
                        view.put("adjustmentDelta",target.amount());
                        operator(view,subject,entry.playerId());
                    } else if (entry.businessKey().startsWith(TARGET_KEY)) {
                        var paired = pairs.get(entry);
                        long actor = paired == null ? manualOperator.applyAsLong(entry) : paired.playerId();
                        if (actor > 0 && state.members().containsKey(actor)) operator(view,person.apply(actor),actor);
                    }
                }
                return view;
            }));
        }
        for (var event : ClubMemberLifecycle.events(state)) {
            var source = eventCategory(event.kind());
            if (source == Category.OTHER || event.id().isBlank() || pid > 0 && event.target() != pid
                    || !query.includes(source,event.occurredAt())) continue;
            matching.add(new Item(event.occurredAt(), () -> {
                var subject = person.apply(event.target());
                var view = new LinkedHashMap<String,Object>();
                view.put("id", "event:" + event.id());
                view.put("ledgerCategory", source.name());
                view.put("eventKind", event.kind().name());
                view.put("eventDetail", event.detail());
                view.put("execType", switch (event.kind()) {
                    case SHARE -> 3;
                    case REMOVED -> 1022;
                    case JOIN_SELF, JOIN_INVITED, JOIN_ACCEPTED, JOIN_APPROVED -> 1023;
                    default -> 0;
                });
                view.put("execTime",event.occurredAt().toEpochMilli());
                view.put("pid",event.target());
                view.put("playerName",subject.get("name"));
                publicId(view,"targetDisplayId",subject,event.target());
                if (state.members().containsKey(event.operator())
                        && canNameContributor.test(event.target(),event.operator()))
                    operator(view,person.apply(event.operator()),event.operator());
                return view;
            }));
        }
        // Most recent first, including across sources; last appended first when time ties.
        java.util.Collections.reverse(matching);
        matching.sort(Comparator.comparing(Item::at).reversed());
        var result = page(matching, page, 20).stream().map(item -> item.projection().get()).toList();
        return query.response(result, page,"READY");
    }

    private static void operator(Map<String,Object> row, Map<String,Object> profile, long id) {
        Object name = profile.get("name");
        if (realContributorName(name,id)) row.put("operatorName",((String)name).strip());
        publicId(row,"operatorDisplayId",profile,id);
    }

    private static Category eventCategory(ClubMemberLifecycle.Kind kind) {
        return switch (kind) {
            case SHARE -> Category.SHARE_CHANGE;
            case JOIN_SELF, JOIN_INVITED, JOIN_ACCEPTED, JOIN_APPROVED, EXIT_SELF, EXIT_APPROVED, REMOVED ->
                    Category.PERSONNEL_CHANGE;
            case ALLIANCE -> Category.LEAGUE_MANAGEMENT;
            default -> Category.OTHER; // POINT is a notification mirror, not a second accounting entry.
        };
    }

    private static boolean isShare(JdbcClubService.LedgerState row){
        return "PROMOTION_SHARE".equals(row.reason()) || PromotionBaseShare.REASON.equals(row.reason());
    }

    /** A stored share key is evidence only when it matches its amount, scope and payee. */
    private static long contributor(long club,JdbcClubService.LedgerState row){
        if(row.businessKey()==null||row.amount()==null||row.amount().signum()<=0)return 0;
        String[] key=row.businessKey().split(":",-1);
        boolean base=PromotionBaseShare.REASON.equals(row.reason());
        int from=base?5:4;
        if(key.length!=from+2||!"club-match".equals(key[0])||!Long.toString(club).equals(key[1])
                ||parsePositive(key[2])<=0||!"share".equals(key[from-1])||(base&&!"guarantee".equals(key[3]))
                ||!Long.toString(row.playerId()).equals(key[from+1])||row.playerId()<=0)return 0;
        long pid=parsePositive(key[from]);
        return pid==row.playerId()?0:pid;
    }

    private static long parsePositive(String raw){
        if(!raw.matches("[1-9][0-9]{0,18}"))return 0;
        // The lexical bound admits at most 19 decimal digits: all fit in an
        // unsigned long, while values outside signed positive range remain invalid.
        long parsed=Long.parseUnsignedLong(raw);
        return parsed>0?parsed:0;
    }

    static boolean realContributorName(Object raw,long contributor){
        if(!(raw instanceof String value))return false;
        String name=value.strip(),internal=Long.toString(contributor);
        return !name.isEmpty() && name.length()<=80 && !name.matches("[0-9]+")
                && name.codePoints().noneMatch(ch->Character.isISOControl(ch))
                && !name.equals("玩家"+internal) && !name.equalsIgnoreCase("Player"+internal)
                && !name.equals("玩家 "+internal) && !name.equalsIgnoreCase("Player "+internal);
    }

    static Map<JdbcClubService.LedgerState, JdbcClubService.LedgerState> adjustmentPairs(
            List<JdbcClubService.LedgerState> scoped) {
        var targets = new HashMap<String,JdbcClubService.LedgerState>();
        var actors = new HashMap<String,JdbcClubService.LedgerState>();
        var ambiguous = new HashSet<String>();
        for (var entry : scoped) {
            String key = entry.businessKey();
            if (key == null || !"CLUB_CENT".equals(entry.reason())) continue;
            boolean actor = key.startsWith(ACTOR_KEY);
            String prefix = actor ? ACTOR_KEY : TARGET_KEY;
            if (!key.startsWith(prefix) || key.length() <= prefix.length()) continue;
            String request = key.substring(prefix.length());
            if ((actor ? actors : targets).putIfAbsent(request, entry) != null) ambiguous.add(request);
        }
        var result = new HashMap<JdbcClubService.LedgerState,JdbcClubService.LedgerState>();
        targets.forEach((request, target) -> {
            var actor = actors.get(request);
            if (!ambiguous.contains(request) && actor != null && target.playerId() != actor.playerId()
                    && target.amount() != null && actor.amount() != null && target.amount().signum() != 0
                    && target.amount().add(actor.amount()).signum() == 0) result.put(target, actor);
        });
        return result;
    }

    private static void publicId(Map<String,Object> row, String field, Map<?,?> profile, long internalId) {
        if (profile.get("displayId") instanceof String id && id.matches("[1-9][0-9]*")
                && !id.equals(Long.toString(internalId))) row.put(field, id);
    }

    static ClubPointLedgerQuery read(Map<String, Object> input, Instant now) {
        if (!(input.get("ledgerCategory") instanceof String key))
            throw new IllegalArgumentException("invalid club point ledger category");
        Category category = Category.valueOf(key);
        if (category == Category.OTHER) throw new IllegalArgumentException("invalid club point ledger category");
        Object value = input.get("getType");
        int dateCode = switch (value == null ? "" : value.toString()) {
            case "0" -> 0;
            case "1" -> 1;
            case "2" -> 2;
            case "3" -> 3;
            default -> throw new IllegalArgumentException("invalid club point ledger date");
        };
        var today = now.atZone(CLUB_ZONE).toLocalDate();
        var first = today.minusDays(switch (dateCode) {
            case 0 -> 0;
            case 1 -> 1;
            case 2 -> 2;
            default -> 29;
        });
        var lastExclusive = dateCode == 1 ? today : today.plusDays(1);
        return new ClubPointLedgerQuery(category, dateCode, first.atStartOfDay(CLUB_ZONE).toInstant(),
                lastExclusive.atStartOfDay(CLUB_ZONE).toInstant());
    }

    private boolean isSupported() {
        return switch (category) {
            case ALL, MANUAL_ADJUSTMENT, MATCH_RESULT, ROOM_FEE, SHUFFLE_FEE, SAFE_BOX,
                    SHARE_CHANGE, PERSONNEL_CHANGE, LEAGUE_MANAGEMENT -> true;
            default -> false;
        };
    }

    boolean includes(JdbcClubService.LedgerState row) {
        return includes(source(row),row.createdAt());
    }

    private boolean includes(Category source, Instant time) {
        return time != null && !time.isBefore(start) && time.isBefore(end)
                && (category == Category.ALL || category == source);
    }

    static Category source(JdbcClubService.LedgerState row) {
        if (row.reason() == null) return Category.OTHER;
        return switch (row.reason()) {
            case "MATCH_SCORE" -> Category.MATCH_RESULT;
            case "CLUB_BOX" -> Category.SAFE_BOX;
            case "UNION_ALLOCATION" -> Category.LEAGUE_MANAGEMENT;
            case ClubKickTransfer.OUT, ClubKickTransfer.IN -> Category.PERSONNEL_CHANGE;
            case "CLUB_CENT" -> {
                String key = row.businessKey();
                // The actor-side leg is needed on the operator's own personal statement.
                yield key != null && (key.startsWith(TARGET_KEY) && key.length() > TARGET_KEY.length()
                        || key.startsWith(ACTOR_KEY) && key.length() > ACTOR_KEY.length())
                        ? Category.MANUAL_ADJUSTMENT : Category.OTHER;
            }
            case "ENTRY_FEE", "ENTRY_FEE_OWNER_REMAINDER", "ENTRY_FEE_GUARANTEE" -> Category.ROOM_FEE;
            case "PROMOTION_SHARE", PromotionBaseShare.REASON -> Category.SHUFFLE_FEE;
            default -> Category.OTHER;
        };
    }

    static Map<String, Object> row(JdbcClubService.LedgerState entry, Object name) {
        Category source = source(entry);
        int sign = entry.amount() == null ? 0 : entry.amount().signum();
        int displayType = switch (source) {
            case MANUAL_ADJUSTMENT -> sign > 0 ? 114 : sign < 0 ? 115 : 0;
            case MATCH_RESULT -> sign > 0 ? 120 : sign < 0 ? 121 : 0;
            case SAFE_BOX -> sign > 0 ? 1009 : sign < 0 ? 1010 : 0;
            case ROOM_FEE -> 126;
            case SHUFFLE_FEE -> 130; // Existing template; roomFeeKind identifies the actual credit.
            default -> 0;
        };
        var value = new LinkedHashMap<String, Object>();
        value.put("ledgerCategory", source.name());
        if(source==Category.ROOM_FEE || isShare(entry))value.put("roomFeeKind",entry.reason());
        if(source==Category.MANUAL_ADJUSTMENT && entry.businessKey().startsWith(ACTOR_KEY))
            value.put("manualTransferSide","OPERATOR");
        if (ClubKickTransfer.OUT.equals(entry.reason()) || ClubKickTransfer.IN.equals(entry.reason())) {
            value.put("kickTransferKind",entry.reason());
            displayType=sign>0?114:115;
        }
        if ("UNION_ALLOCATION".equals(entry.reason())) {
            value.put("unionTransferKind",entry.reason());
            displayType=sign>0?116:117;
        }
        value.put("execType", displayType);
        value.put("createTime", entry.createdAt().toString());
        value.put("time", entry.createdAt().toString());
        value.put("execTime", entry.createdAt().toEpochMilli());
        value.put("pid", entry.playerId()); // Existing scoped subject; not a new identity lookup.
        value.put("playerName", name);
        value.put("value", entry.amount());
        value.put("pidValue", entry.amount());
        value.put("id",isShare(entry) ? "share:"+java.util.UUID.nameUUIDFromBytes(
                entry.businessKey().getBytes(StandardCharsets.UTF_8)) : entry.businessKey());
        return value; // No operator, historic balance or room ID is inferred from a generic row.
    }

    static int pageNumber(Map<String, Object> input) {
        int page = Integer.parseInt(input.getOrDefault("pageNum", 1).toString());
        if (page < 1) throw new IllegalArgumentException("invalid club point ledger page");
        return page;
    }

    static <T> List<T> page(List<T> rows, int page, int pageSize) {
        int from = (int) Math.min(rows.size(), (page - 1L) * pageSize);
        return rows.subList(from, (int) Math.min(rows.size(), from + (long) pageSize));
    }

    Map<String, Object> response(List<Map<String,Object>> rows, int page, String availability) {
        return Map.of("filterVersion", "club-point-ledger-v1", "appliedCategory", category.name(),
                "appliedDateRange", dateCode, "appliedPageNum", page, "availability", availability, "rows", rows);
    }
}
