package com.aoo.bcg.club;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import static com.aoo.bcg.club.JdbcClubService.*;

/** The profile ID and both balances displayed in the confirmation must still match at commit. */
record ClubKickTransfer(long target,long recipient,boolean owner,String displayId,String name,
                        BigDecimal carry,BigDecimal safe) {
    static final String OUT="MEMBER_KICK_OUT", IN="MEMBER_KICK_IN";
    BigDecimal amount(){return carry.add(safe);}
    Map<String,Object> preview() {
        return Map.of("type",0,"clubCent",carry.toPlainString(),"caseClubCent",safe.toPlainString(),"transferAmount",amount().toPlainString(),
                "recipientDisplayId",displayId,"recipientName",name,"recipientOwner",owner);
    }
    private static BigDecimal balance(BigDecimal n) {
        if (n==null || n.signum()<0 || n.stripTrailingZeros().scale()>4 || n.precision()-n.scale()>16)
            throw new IllegalStateException("积分余额异常，无法移出");
        return n;
    }
    static ClubKickTransfer prepare(Connection tx, State club,long actor,long target,boolean commit,long waitingRoom)
            throws SQLException {
        String role=club.members().get(target);
        if (role==null || target==actor || "OWNER".equals(role)
                || ("ADMIN".equals(role) && !"OWNER".equals(club.members().get(actor))))
            throw new SecurityException("无权移出该成员");
        if (club.tables().stream().anyMatch(t->"PLAYING".equals(t.status())))
            throw new IllegalStateException("有正在进行的对局，暂不能移出");
        for (var e:club.memberExtras().entrySet())
            if (club.members().containsKey(e.getKey()) && e.getValue().upPlayerId()==target)
                throw new IllegalStateException("请先调整直属下级归属");
        var person=club.memberExtras().get(target);
        if (person!=null && person.promotionManager()) throw new IllegalStateException("请先取消队长身份");
        BigDecimal carry=person==null?BigDecimal.ZERO:balance(person.clubCent());
        BigDecimal safe=person==null?BigDecimal.ZERO:balance(person.caseClubCent());
        var total=balance(carry.add(safe));
        long recipient=total.signum()==0?0:person.upPlayerId();
        boolean owner="OWNER".equals(club.members().get(recipient));
        String display="",name="";
        if(total.signum()>0) {
            var parent=club.memberExtras().get(recipient);
            if (recipient<=0 || recipient==target || !club.members().containsKey(recipient)
                    || (!owner && (parent==null || !parent.promotionManager())))
                throw new IllegalStateException("没有有效直属队长或圈主，无法转交积分");
            balance(balance(ClubDispatchService.memberClubCent(club,recipient)).add(total));
            if(parent!=null) balance(parent.caseClubCent());
            try(var q=tx.prepareStatement("""
                    SELECT i.normalized_value,p.nickname FROM aoo_account_identity i
                    LEFT JOIN player_profile p ON p.player_id=i.account_id
                    WHERE i.account_id=? AND i.status='ACTIVE' AND i.identity_type='DISPLAY_ID'
                    """+(commit?" FOR UPDATE":""))) {
                q.setLong(1,recipient);
                try(var rows=q.executeQuery()){
                    if (!rows.next()) throw new IllegalStateException("无法确认收款人");
                    display=Objects.toString(rows.getString(1),"");name=Objects.toString(rows.getString(2),"");
                    if (!display.matches("[1-9][0-9]{5}") || rows.next()) throw new IllegalStateException("收款人身份异常");
                }
            }
        }
        checkRooms(tx,club.id(),target,recipient,commit,waitingRoom);
        return new ClubKickTransfer(target,recipient,owner,display,name,carry,safe);
    }
    static void checkRooms(Connection tx,long club,long target,long recipient,boolean commit,long waitingRoom)
            throws SQLException {
        if(commit)try(var lock=tx.prepareStatement("""
                SELECT player_id FROM aoo_club_member WHERE club_id=? AND player_id IN (?,?)
                AND member_status='ACTIVE' ORDER BY player_id FOR UPDATE
                """)){
            lock.setLong(1,club);lock.setLong(2,target);lock.setLong(3,recipient);
            try(var rows=lock.executeQuery()){
                int n=0;while(rows.next())n++;
                if(n!=(recipient>0?2:1))throw new IllegalStateException("成员状态已变更");
            }
        }
        // The Hall seat may already be released while score posting or terminal fees are still due.
        try(var q=tx.prepareStatement("""
                SELECT h.room_id FROM aoo_hall_room_member m JOIN aoo_hall_room h ON h.room_id=m.room_id
                LEFT JOIN aoo_hall_room_entry_policy p ON p.room_id=h.room_id
                LEFT JOIN aoo_settlement_outbox o ON o.room_id=h.room_id AND o.status='PENDING'
                LEFT JOIN aoo_room_authority_route a ON a.room_id=h.room_id
                WHERE m.account_id IN (?,?) AND (
                    (m.status IN ('JOINED','JOINING') AND m.left_at IS NULL AND
                       (h.room_id<>? OR h.state<>'OPEN' OR a.first_round_started_at IS NOT NULL))
                    OR (h.club_id=? AND (p.terminal_fee_due_at IS NOT NULL OR o.room_id IS NOT NULL
                        OR h.state='PLAYING' OR (h.state='OPEN' AND a.first_round_started_at IS NOT NULL))))
                LIMIT 1
                """+(commit?" FOR UPDATE":""))) {
            q.setLong(1,target);q.setLong(2,recipient);q.setLong(3,waitingRoom);q.setLong(4,club);
            try(var rows=q.executeQuery()){
                if(rows.next()) throw new IllegalStateException("仍在房间或有未结算对局，请稍后再试");
            }
        }
    }
    void confirm(Map<String,Object> packet) {
        if (amount().signum()==0 && !packet.containsKey("expectedClubCent")
                && !packet.containsKey("expectedCaseClubCent") && !packet.containsKey("expectedRecipientDisplayId")) return;
        try {
            if (displayId.equals(Objects.toString(packet.get("expectedRecipientDisplayId"),""))
                    && matches(carry,packet.get("expectedClubCent")) && matches(safe,packet.get("expectedCaseClubCent"))) return;
        } catch (NumberFormatException malformed) {
            // Reject without echoing the submitted amount or its parser error.
            throw new IllegalStateException("收款人或积分已变化，请重新确认");
        }
        throw new IllegalStateException("收款人或积分已变化，请重新确认");
    }
    private static boolean matches(BigDecimal amount,Object raw) {
        return amount.compareTo(new BigDecimal(Objects.toString(raw,"")))==0;
    }
    State remove(State club,String key,Instant now) {
        var members=new LinkedHashMap<>(club.members());members.remove(target);
        var extras=new LinkedHashMap<>(club.memberExtras());
        var previous=extras.get(target);
        if(previous!=null)extras.put(target,new MemberExtraState(previous.remarkName(),false,0,
                BigDecimal.ZERO,BigDecimal.ZERO,previous.warningPoint(),previous.eliminatePoint()));
        var settings=new LinkedHashMap<>(club.settings());
        settings.remove("unionAdmin."+club.id()+"."+target);
        // A grant stored on the alliance owner must not reactivate if this account rejoins a child circle.
        if(settings.get("unionOwnerClubId") instanceof Number home && home.longValue()!=club.id())
            settings.put("unionGrantEpoch."+target,key);
        var ledger=new ArrayList<>(club.ledger());
        if(amount().signum()>0){
            // Derive the owner's prior carry from the conserved pool. Never add to the stale projection.
            var old=extras.getOrDefault(recipient,new MemberExtraState("",false,0,
                    BigDecimal.ZERO,BigDecimal.ZERO,BigDecimal.ZERO,0));
            // Removing this member's allocation already credits a derived alliance owner.
            if (!ClubDispatchService.derivedAllianceOwner(club, recipient)) {
                var credited=ClubDispatchService.memberClubCent(club,recipient).add(amount());
                extras.put(recipient,new MemberExtraState(old.remarkName(),old.promotionManager(),old.upPlayerId(),
                        credited,old.caseClubCent(),old.warningPoint(),old.eliminatePoint()));
            }
            ledger.add(new LedgerState(key+":out",target,amount().negate(),OUT,now));
            ledger.add(new LedgerState(key+":in",recipient,amount(),IN,now));
        }
        return JdbcClubService.copy(club,club.name(),club.status(),members,club.templates(),club.tables(),club.invites(),
                club.records(),ledger,settings,club.applications(),extras,club.groupings(),club.roomBans(),club.viewedRooms());
    }
    void verify(Connection tx,long club,String key)throws SQLException {
        if(amount().signum()==0)return;
        try(var q=tx.prepareStatement("SELECT player_id,amount,reason FROM aoo_club_ledger WHERE club_id=? AND business_key=?")){
            for(boolean out:List.of(true,false)){
                q.setLong(1,club);q.setString(2,key+(out?":out":":in"));
                try(var row=q.executeQuery()){
                    if(!row.next() || row.getLong(1)!=(out?target:recipient)
                            || row.getBigDecimal(2).compareTo(out?amount().negate():amount())!=0
                            || !(out?OUT:IN).equals(row.getString(3)))throw new IllegalStateException("移出积分流水不一致");
                }
            }
        }
    }
}
