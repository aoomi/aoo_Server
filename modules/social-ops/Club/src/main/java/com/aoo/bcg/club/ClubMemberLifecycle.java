package com.aoo.bcg.club;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Bounded history inside the same durable Club snapshot as the underlying membership change. */
final class ClubMemberLifecycle {
    static final ZoneId ZONE=ZoneId.of("Asia/Shanghai");
    static final int MAX_EVENTS=10_000;
    private static final String KEY="memberLifecycle.v1";
    private static final String TRUNCATED_KEY="memberLifecycle.overflowAt";
    enum Kind {
        JOIN_SELF(true), JOIN_INVITED(true), JOIN_ACCEPTED(true), JOIN_APPROVED(true),
        EXIT_SELF(false), EXIT_APPROVED(false), REMOVED(false),
        ALLIANCE(false), POINT(false), PERMISSION(false), ROOM(false), SHARE(false);
        final boolean join;
        Kind(boolean join){this.join=join;}
    }
    record Event(Kind kind,long target,long operator,Instant occurredAt,String detail,String id){
        String category() {
            return switch(kind) {
                case POINT,PERMISSION,ROOM,SHARE -> kind.name();
                default -> "MEMBER";
            };
        }
    }
    record Window(Instant start,Instant end){}
    private ClubMemberLifecycle(){}

    static JdbcClubService.State record(JdbcClubService.State before,JdbcClubService.State after,
            Kind kind,long target,long operator,Instant at) {
        if(before.members().containsKey(target)==after.members().containsKey(target)
                ||after.members().containsKey(target)!=kind.join) return after;
        if(target<=0||operator<=0||before.id()!=after.id()) throw new IllegalArgumentException("invalid club member change identity");
        return append(after,List.of(new Event(kind,target,operator,at,"",java.util.UUID.randomUUID().toString())),at);
    }

    static JdbcClubService.State append(JdbcClubService.State after,List<Event> additions,Instant at) {
        if (additions.isEmpty()) return after;
        var keepFrom=window(at,3).start();
        var events=new ArrayList<>(events(after).stream().filter(e->!e.occurredAt().isBefore(keepFrom)).toList());
        events.addAll(additions);
        var settings=new LinkedHashMap<>(after.settings());
        int excess=events.size()-MAX_EVENTS;
        if(excess>0) {
            settings.put(TRUNCATED_KEY,events.get(excess-1).occurredAt().toString());
            events.subList(0,excess).clear();
        } else if(truncation(after).isBefore(keepFrom)) settings.remove(TRUNCATED_KEY);
        settings.put(KEY,events.stream().map(e->Map.of("kind",e.kind().name(),"target",e.target(),
                "operator",e.operator(),"occurredAt",e.occurredAt().toString(),"detail",e.detail(),"id",e.id())).toList());
        return JdbcClubService.copy(after,after.name(),after.status(),after.members(),after.templates(),
                after.tables(),after.invites(),after.records(),after.ledger(),settings,after.applications(),
                after.memberExtras(),after.groupings(),after.roomBans(),after.viewedRooms());
    }

    static List<Event> events(JdbcClubService.State state) {
        if(!(state.settings().get(KEY) instanceof List<?> encoded)) return List.of();
        var events=new ArrayList<Event>();
        for(Object value:encoded) if(value instanceof Map<?,?> row) {
            try {
                long target=Long.parseLong(String.valueOf(row.get("target")));
                long operator=Long.parseLong(String.valueOf(row.get("operator")));
                if(target>0&&operator>0) events.add(new Event(Kind.valueOf(String.valueOf(row.get("kind"))),
                        target,operator,Instant.parse(String.valueOf(row.get("occurredAt"))),
                        java.util.Objects.toString(row.get("detail"),""),java.util.Objects.toString(row.get("id"),"")));
            } catch(IllegalArgumentException|java.time.DateTimeException ignored) { /* Never infer malformed or old events. */ }
        }
        return List.copyOf(events);
    }

    static Instant truncation(JdbcClubService.State state) {
        try{return Instant.parse(String.valueOf(state.settings().get(TRUNCATED_KEY)));}
        catch(java.time.DateTimeException missing){return Instant.EPOCH;}
    }

    /** Legacy mutation responses may contain a State; never serialize this private log on those routes. */
    static JdbcClubService.State withoutPrivateHistory(JdbcClubService.State state) {

        var settings=new LinkedHashMap<>(state.settings());
        if (!settings.keySet().removeIf(key->key.startsWith("memberLifecycle."))) return state;
        return JdbcClubService.copy(state,state.name(),state.status(),state.members(),state.templates(),state.tables(),
                state.invites(),state.records(),state.ledger(),settings,state.applications(),
                state.memberExtras(),state.groupings(),state.roomBans(),state.viewedRooms());
    }

    static Window window(Instant now,int date) {
        LocalDate today=now.atZone(ZONE).toLocalDate();
        LocalDate start=switch(date) {
            case 0->today;
            case 1->today.minusDays(1);
            case 2->today.minusDays(2);
            case 3->today.minusDays(29);
            default->throw new IllegalArgumentException("不支持的查询日期");
        };
        LocalDate end=date==1?today:today.plusDays(1);
        return new Window(start.atStartOfDay(ZONE).toInstant(),end.atStartOfDay(ZONE).toInstant());
    }
}
