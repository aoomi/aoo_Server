package com.aoo.bcg.club;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import static com.aoo.bcg.club.JdbcClubService.State;

/** Alliance-scoped operations, committed and redacted with the existing Club aggregate. */
final class UnionOperationFeed {
    static final ScopedValue<String> ACTION = ScopedValue.newInstance();
    private static final String KEY = "memberLifecycle.unionOperations.v1";
    private static final int MAX_RETAINED = 10_000;
    static final int LIMIT = 30;
    private static final List<String> SETTINGS = List.of("unionName", "unionState", "unionJoin", "unionQuit",
            "unionTableNum", "unionMatchRate", "unionOutSports", "unionPrizeType", "unionRanking", "unionValue",
            "unionJoinClubSameUnion", "unionDiamondsAttentionMinister", "unionDiamondsAttentionAll",
            "skinTable", "skinBackColor", "unionTotalScore");
    private static final Set<String> SETTINGS_ACTIONS = Set.of("union.CUnionSetConfig",
            "union.CUnionChangeDimondsAttention", "union.CUnionChangeSkin");

    record Event(String id, long union, long club, String clubName, long actor, long target, Instant time,
                 String action, String message) {}

    private UnionOperationFeed() {}

    static State record(State state, long union, long club, String name, long actor, long target, Instant time,
                        String action, String message) {
        if (union <= 0 || club <= 0 || actor <= 0 || target <= 0) return state;
        var keepFrom=ClubMemberLifecycle.window(time,3).start();
        var records = new ArrayList<>(events(state).stream().filter(e->!e.time().isBefore(keepFrom)).toList());
        records.add(new Event(UUID.randomUUID().toString(),union,club,name,actor,target,time,action,message));
        if (records.size()>MAX_RETAINED) records.subList(0,records.size()-MAX_RETAINED).clear();
        var settings = new LinkedHashMap<>(state.settings());
        settings.put(KEY,records.stream().map(e->Map.of("id",e.id(),"union",e.union(),"club",e.club(),
                "clubName",e.clubName(),"actor",e.actor(),"target",e.target(),"time",e.time().toString(),
                "action",e.action(),"message",e.message())).toList());
        return JdbcClubService.copy(state,state.name(),state.status(),state.members(),state.templates(),state.tables(),
                state.invites(),state.records(),state.ledger(),settings,state.applications(),state.memberExtras(),
                state.groupings(),state.roomBans(),state.viewedRooms());
    }

    static List<Event> newest(List<State> stores,long union,long own,long target,long actor,
                              ClubMemberLifecycle.Window window,long page) {
        long maxEvents=(long)stores.size()*MAX_RETAINED;
        if (page-1>maxEvents/LIMIT) return List.of();
        return stores.stream().flatMap(state->events(state).stream())
            .filter(e->e.union()==union && (own==0 || e.club()==own) && (target==0 || target==e.target())
                && (actor==0 || actor==e.actor()) && !e.time().isBefore(window.start()) && e.time().isBefore(window.end()))
            .sorted(Comparator.comparing(Event::time).thenComparing(Event::club).thenComparing(Event::id).reversed())
            .skip((page-1)*LIMIT).limit(LIMIT).toList();
    }

    private static List<Event> events(State state) {
        if (!(state.settings().get(KEY) instanceof List<?> rows)) return List.of();
        var result = new ArrayList<Event>();
        for (Object item:rows) if (item instanceof Map<?,?> row && row.get("id") instanceof String id
                && row.get("time") instanceof String time && row.get("action") instanceof String action
                && row.get("message") instanceof String message && row.get("clubName") instanceof String name) {
            long union=number(row.get("union")),club=number(row.get("club"));
            long actor=number(row.get("actor")),target=number(row.get("target"));
            if (union>0 && club>0 && actor>0 && target>0)
                result.add(new Event(id,union,club,name,actor,target,Instant.parse(time),action,message));
        }
        return result;
    }

    static long number(Object value) {
        return value instanceof Number n?n.longValue():0;
    }

    static State capture(State before, State after,long actor,Instant time) {
        if (!ACTION.isBound() || before==null || before==after) return after;
        long prior=number(before.settings().get("unionId")), next=number(after.settings().get("unionId"));
        String action=ACTION.get();
        if (prior!=next) {
            long owner=after.members().entrySet().stream().filter(row->"OWNER".equals(row.getValue()))
                .mapToLong(Map.Entry::getKey).findFirst().orElse(0);
            if (next>0 && "union.CUnionCreate".equals(action))
                return record(after,next,after.id(),after.name(),actor,owner,time,action,"创建联盟");
            if (next>0 && "union.CUnionJoin".equals(action))
                return record(after,next,after.id(),after.name(),actor,owner,time,action,"亲友圈加入联盟");
            if (prior>0 && "union.CUnionDissolve".equals(action))
                return record(after,prior,after.id(),after.name(),actor,owner,time,action,"解除联盟关系");
        }
        if (next<=0 || next!=prior) return after;
        if (SETTINGS_ACTIONS.contains(action) && SETTINGS.stream().anyMatch(k->changed(before,after,k))) {
            String message = changed(before,after,"unionState") ? (number(after.settings().get("unionState"))==0
                ? "启用联盟" : "停用联盟") : changed(before,after,"unionName") ? "修改联盟名称" : "修改联盟设置";
            return record(after,next,after.id(),after.name(),actor,actor,time,action,message);
        }
        if ("union.CUnionCreateRoom".equals(action) || "union.CUnionRoomCfgUpdate".equals(action)) {
            var old=new HashMap<String,JdbcClubService.TemplateState>();
            before.templates().forEach(t->old.put(t.id(),t));
            State result=after;
            for (var t:after.templates()) {
                var previous=old.remove(t.id());
                // New rooms first save the template, then commit its alliance scope. Log at the latter step only.
                String scope="templateScope."+t.index();
                if (("UNION:"+next).equals(after.settings().get(scope)) && changed(before,after,scope)) {
                    result=record(result,next,after.id(),after.name(),actor,actor,time,action,"新增联盟房间 "+t.name());
                } else if ("union.CUnionCreateRoom".equals(action) && previous!=null && !previous.equals(t)) {
                    result=record(result,next,after.id(),after.name(),actor,actor,time,action,"修改联盟房间 "+t.name());
                } else if ("union.CUnionRoomCfgUpdate".equals(action) && previous!=null) {
                    String key="templateStatus."+t.index();
                    long was=number(before.settings().get(key)), now=number(after.settings().get(key));
                    if (was!=now) result=record(result,next,after.id(),after.name(),actor,actor,time,action,
                            (now==0?"启用联盟房间 ":"停用联盟房间 ")+t.name());
                }
            }
            for (var t:old.values()) if ("union.CUnionRoomCfgUpdate".equals(action))
                result=record(result,next,after.id(),after.name(),actor,actor,time,action,"删除联盟房间 "+t.name());
            return result;
        }
        if ("union.CUnionMemberExamineOperate".equals(action)) {
            var pending=new HashSet<String>();
            before.applications().stream().filter(a->"PENDING".equals(a.status())
                    && Set.of("JOIN","EXIT","QUIT").contains(a.type()))
                    .forEach(a->pending.add(a.type()+":"+a.playerId()));
            State result=after;
            for (var a:after.applications()) if (pending.contains(a.type()+":"+a.playerId())
                    && Set.of("APPROVED","REJECTED").contains(a.status()))
                result=record(result,next,after.id(),after.name(),actor,a.playerId(),time,action,
                        ("APPROVED".equals(a.status())?"通过":"拒绝")+("JOIN".equals(a.type())?"成员加入申请":"成员退出申请"));
            return result;
        }
        return after;
    }

    private static boolean changed(State before,State after,String key) {
        Object old=before.settings().get(key), next=after.settings().get(key);
        if (old instanceof Number a && next instanceof Number b)
            return new java.math.BigDecimal(a.toString()).compareTo(new java.math.BigDecimal(b.toString()))!=0;
        return !Objects.equals(old,next);
    }
}
