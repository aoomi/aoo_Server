package com.aoo.bcg.lobby;

import com.aoo.bcg.hall.http.HallError;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Performs three separate read-only checks before actual seating. No currency mutation. */
final class AllianceSeatWarnings {
    private AllianceSeatWarnings() {}

    static void require(JsonNode club,long actor,BigDecimal minimum){
        JsonNode members=club.path("members"), settings=club.path("settings"), extras=club.path("memberExtras");
        long owner=0;
        for(var row:members.properties()){
            if("OWNER".equals(row.getValue().asText())){
                if(owner!=0)throw unavailable();
                owner=id(row.getKey());
            }
        }
        if(!members.path(Long.toString(actor)).isTextual())throw forbidden();
        BigDecimal carry=carry(extras,actor);
        if(minimum!=null&&carry.compareTo(minimum)<0)
            throw new HallError(403,"HALL_ALLIANCE_ENTRY_SCORE_INSUFFICIENT","联盟入场携带积分不足，需至少 "+minimum.stripTrailingZeros().toPlainString()+" 分");

        String actorKey=Long.toString(actor);
        JsonNode personal=extras.path(actorKey).path("warningPoint");
        if(enabled(settings,"personalWarningStatus."+actor,actor,personal)
                && carry.add(safe(extras,actor)).compareTo(requiredScore(personal))<0)
            throw new HallError(403,"HALL_ALLIANCE_PERSONAL_WARNING","个人积分低于预警值，暂不能入座");

        var groups=new ArrayList<Long>();var visited=new HashSet<Long>();
        long player=actor;
        while(player>0){
            if(!visited.add(player)||!members.path(Long.toString(player)).isTextual())throw unavailable();
            String key=Long.toString(player);
            JsonNode offered=extras.path(key);
            if(promoter(offered)){
                String statusKey="teamWarningStatus."+key;
                // Legacy promotionWarning can also be a whole-club union setting.
                JsonNode knownOrLegacy=settings.has(statusKey)
                    ?settings.path("teamWarning."+key):settings.path("promotionWarning."+key);
                if(enabled(settings,statusKey,player,knownOrLegacy))groups.add(player);
            }
            player=parent(extras,player,owner);
        }
        if(groups.isEmpty())return;
        Map<Long,ArrayList<Long>> children=new HashMap<>();
        for(var row:members.properties()){
            long member=id(row.getKey()),parent=parent(extras,member,owner);
            if(parent!=0){
                if(!members.path(Long.toString(parent)).isTextual())continue; // unrelated retired branch is not part of checked teams
                children.computeIfAbsent(parent,k->new ArrayList<>()).add(member);
            }
        }
        // Each applicable ancestor group is evaluated on its own same-club subtree:
        // captain themself + all descendant levels, no union-wide or cross-club balances.
        for(long group:groups){
            BigDecimal sum=BigDecimal.ZERO;
            var pending=new ArrayDeque<Long>();Set<Long> counted=new HashSet<>();pending.add(group);
            while(!pending.isEmpty()){
                long member=pending.removeFirst();if(!counted.add(member))throw unavailable();
                sum=sum.add(carry(extras,member)).add(safe(extras,member));
                var down=children.get(member);if(down!=null)pending.addAll(down);
            }
            if(sum.compareTo(requiredScore(settings.path("teamWarning."+group)))<0)
                throw new HallError(403,"HALL_ALLIANCE_TEAM_WARNING","所在团队积分低于已启用的预警值，暂不能入座");
        }
    }

    private static BigDecimal carry(JsonNode extras,long member){
        // Same balance as club.CGetClubRankCent, including for a club owner.
        // memberClubCent() on legacy rosters is a different role-dependent pool projection.
        return AllianceRoomEntryScore.decimal(extras.path(Long.toString(member)).path("clubCent"));
    }
    private static BigDecimal safe(JsonNode extras,long member){
        return AllianceRoomEntryScore.decimal(extras.path(Long.toString(member)).path("caseClubCent"));
    }
    private static boolean enabled(JsonNode settings,String key,long member,JsonNode threshold){
        JsonNode status=settings.path(key);
        if(status.isMissingNode()||status.isNull()){
            // No historical mixed enable bit is read into financial enforcement. A
            // pre-existing nonzero threshold needs an explicit unambiguous choice.
            if(!threshold.isMissingNode()&&!threshold.isNull()
                    &&AllianceRoomEntryScore.decimal(threshold).signum()!=0)throw unavailable();
            if(!threshold.isMissingNode()&&!settings.path("promotionWarningStatus."+member).isMissingNode())
                throw unavailable();
            return false;
        }
        if(status.isIntegralNumber()&&status.canConvertToInt()&&(status.asInt()==0||status.asInt()==1))
            return status.asInt()==1;
        throw unavailable();
    }
    private static BigDecimal requiredScore(JsonNode threshold){
        if(threshold.isMissingNode()||threshold.isNull())throw unavailable();
        return AllianceRoomEntryScore.decimal(threshold);
    }
    private static boolean promoter(JsonNode member){return member.path("promotionManager").isBoolean()&&member.path("promotionManager").asBoolean();}
    private static long parent(JsonNode extras,long member,long owner){
        if(member==owner)return 0;
        JsonNode entry=extras.path(Long.toString(member));
        long raw=AllianceRoomEntryScore.integer(entry.path("upPlayerId"));
        // Existing ClubDispatchService.effectiveParent normalizes unassigned and legacy captain-self to the owner.
        return raw==0||(raw==member&&promoter(entry))?owner:raw;
    }
    private static long id(String input){
        try{long id=Long.parseLong(input);if(id>0&&Long.toString(id).equals(input))return id;}catch(NumberFormatException ignored){}
        throw unavailable();
    }
    private static HallError forbidden(){return new HallError(403,"HALL_CLUB_MEMBERSHIP_REQUIRED","无法核实入座者所属俱乐部");}
    private static HallError unavailable(){return new HallError(503,"HALL_ALLIANCE_WARNING_CONFIG_UNCONFIRMED","暂无法核对独立的个人或团队预警设置");}
}
