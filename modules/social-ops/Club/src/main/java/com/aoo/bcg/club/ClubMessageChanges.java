package com.aoo.bcg.club;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.*;
import static com.aoo.bcg.club.ClubMemberLifecycle.*;
import static com.aoo.bcg.club.JdbcClubService.*;

/** Record differences in the locked aggregate, never unverified request fields or cached replies. */
final class ClubMessageChanges {
    static final ScopedValue<Long> OPERATOR = ScopedValue.newInstance();
    private final long actor;
    private final Instant at;
    private final List<Event> pending = new ArrayList<>();

    private ClubMessageChanges(long actor, Instant at) {
        this.actor = actor;
        this.at = at;
    }

    static State capture(State before, State after, Instant at) {
        if (!OPERATOR.isBound() || before == null || before == after) return after;
        var changes = new ClubMessageChanges(OPERATOR.get(), at);
        changes.collect(before, after);
        return UnionOperationFeed.capture(before,append(after, changes.pending, at),OPERATOR.get(),at);
    }

    private void add(Kind kind, long target, String description) {
        if (target > 0) pending.add(new Event(kind,target,actor,at,description,UUID.randomUUID().toString()));
    }

    private static final MemberExtraState EMPTY = new MemberExtraState("",false,0,null,null,null,0);
    private static BigDecimal amount(BigDecimal value) { return value == null ? BigDecimal.ZERO : value; }
    private static String number(BigDecimal value) { return value.abs().stripTrailingZeros().toPlainString(); }

    private void collect(State before, State after) {
        for (var member : after.members().entrySet()) {
            long id = member.getKey();
            var old = before.memberExtras().getOrDefault(id, EMPTY);
            var next = after.memberExtras().getOrDefault(id, EMPTY);
            String role = before.members().get(id);
            if (role != null && !member.getValue().equals(role))
                add(Kind.PERMISSION,id,"MEMBER".equals(member.getValue()) ? "撤销亲友圈管理员" : "任命亲友圈管理员");
            if (old.promotionManager() != next.promotionManager())
                add(Kind.PERMISSION,id,next.promotionManager() ? "任命队长" : "撤销队长");
            if (role != null && old.upPlayerId() != next.upPlayerId())
                add(Kind.PERMISSION,id,"调整直属上级");
        }
        if (before.members().containsKey(actor) && after.members().containsKey(actor)) {
            var delta = amount(after.memberExtras().getOrDefault(actor, EMPTY).caseClubCent())
                    .subtract(amount(before.memberExtras().getOrDefault(actor, EMPTY).caseClubCent()));
            if (delta.signum()!=0) add(Kind.POINT,actor,(delta.signum()>0?"保险箱存入":"保险箱取出")+number(delta)+"分");
        }
        for (int i=before.ledger().size(); i<after.ledger().size(); ++i) {
            var row = after.ledger().get(i);
            boolean plus = row.amount().signum()>0;
            String label = switch(row.reason()) {
                case "CLUB_CENT" -> plus ? "增加积分" : "扣减积分";
                case "UNION_ALLOCATION" -> plus ? "联盟调入" : "联盟调出";
                case ClubKickTransfer.OUT -> "移出转出";
                case ClubKickTransfer.IN -> "移出转入";
                default -> null;
            };
            if (label!=null) add(Kind.POINT,row.playerId(),label+number(row.amount())+"分");
        }
        var oldTemplates = new HashMap<String,TemplateState>();
        before.templates().forEach(t->oldTemplates.put(t.id(),t));
        for (var t : after.templates()) {
            var old = oldTemplates.remove(t.id());
            if (!t.equals(old)) add(Kind.ROOM,actor,(old==null?"新增玩法模板 ":"修改玩法模板 ")+t.name());
        }
        oldTemplates.values().forEach(t->add(Kind.ROOM,actor,"删除玩法模板 "+t.name()));
        if (!Objects.equals(before.settings().get("unionId"),after.settings().get("unionId"))) {
            long owner=after.members().entrySet().stream().filter(row->"OWNER".equals(row.getValue()))
                    .mapToLong(Map.Entry::getKey).findFirst().orElse(0);
            var id=after.settings().get("unionId");
            String description=id==null || "0".equals(id.toString()) ? "解除联盟关系"
                    : String.valueOf(after.id()).equals(String.valueOf(after.settings().get("unionOwnerClubId")))
                    ? "创建联盟" : "亲友圈加入联盟";
            add(Kind.ALLIANCE,owner,description);
        }
        var keys = new TreeSet<>(before.settings().keySet());
        keys.addAll(after.settings().keySet());
        for (String key:keys) {
            var value = after.settings().get(key);
            if (Objects.equals(value,before.settings().get(key))) continue;
            if (key.startsWith("templateStatus.") && before.settings().containsKey(key) && value!=null)
                after.templates().stream().filter(t->t.index()==suffix(key)).findFirst()
                        .ifPresent(t->add(Kind.ROOM,actor,("0".equals(value.toString())?"启用":"停用")+"玩法模板 "+t.name()));
            else if ("unionState".equals(key) && before.settings().containsKey(key))
                add(Kind.PERMISSION,actor,"调整联盟启停状态");
            else if ("unionName".equals(key) && before.settings().containsKey(key))
                add(Kind.PERMISSION,actor,"修改联盟名称");
            else if ("unionTotalScore".equals(key) && before.settings().containsKey(key))
                add(Kind.POINT,actor,"调整联盟总分为"+value);
            else if (key.startsWith("unionAdmin.")) add(Kind.PERMISSION,suffix(key),value==null?"撤销联盟管理员":"任命联盟管理员");
            else if (key.startsWith("promotionShareType.") && value!=null
                    && Objects.equals(before.settings().get("promotionShareValue."+suffix(key)),
                        after.settings().get("promotionShareValue."+suffix(key))))
                add(Kind.SHARE,suffix(key),"调整普通分成方式");
            else if (value!=null && key.startsWith("promotionShareValue."))
                add(Kind.SHARE,suffix(key),"调整普通分成为"+value);
            else if (value!=null && key.startsWith("promotionBaseSharePercent."))
                add(Kind.SHARE,suffix(key),"调整保底分成为"+value+"%");
            else if (value!=null && key.startsWith(PromotionFeeSectionConfig.PREFIX))
                add(Kind.SHARE,suffix(key),"调整分段分成");
            else if (value!=null && key.startsWith(ClubDispatchService.UNION_ACTIVITY_SHARE_OVERRIDE_PREFIX))
                add(Kind.SHARE,suffix(key),"调整活跃分成为"+value+"%");
        }
    }

    private static long suffix(String key) {
        int at=key.lastIndexOf('.')+1;
        if (at==key.length()) return 0;
        if (key.charAt(at)=='+') at++;
        long target=0;
        for (;at<key.length();at++) {
            int digit=Character.digit(key.charAt(at),10);
            // Only positive account IDs are eligible. Do not wrap a malformed
            // or out-of-range persisted key onto an unrelated member.
            if (digit<0 || target>(Long.MAX_VALUE-digit)/10) return 0;
            target=target*10+digit;
        }
        return target;
    }
}
