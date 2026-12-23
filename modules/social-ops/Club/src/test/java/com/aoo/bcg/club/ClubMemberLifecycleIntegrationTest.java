package com.aoo.bcg.club;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ClubMemberLifecycleIntegrationTest {
    private static final String QUERY="club.CClubMemberLifecycleMessages";
    private static final class AdjustableClock extends Clock {
        Instant point=Instant.parse("2026-12-10T15:59:00Z");
        @Override public ZoneId getZone(){return ZoneOffset.UTC;}
        @Override public Clock withZone(ZoneId zone){return Clock.fixed(point,zone);}
        @Override public Instant instant(){return point;}
    }

    @Test void actualChangesPersistAtomicallyAndFilterBeforePageWithExactClubAndPermissions() throws Exception {
        var source=new JdbcDataSource();source.setURL("jdbc:h2:mem:member_lifecycle_isolated;MODE=MySQL;DB_CLOSE_DELAY=-1");
        JdbcClubServiceIntegrationTest.schema(source);
        ClubKickTransferTest.rooms(source);
        try(var connection=source.getConnection();var sql=connection.createStatement()) {
            for(long id:List.of(100L,101L,102L,103L,104L,105L,106L,200L)) {
                sql.execute("INSERT INTO aoo_account_identity VALUES("+id+",'DISPLAY_ID','"+(7000+id)+"','ACTIVE')");
                sql.execute("INSERT INTO player_profile VALUES("+id+",'Fixture-"+id+"',NULL,NULL)");
            }
            sql.execute("CREATE TABLE aoo_account(account_id BIGINT PRIMARY KEY)");
        }
        var clock=new AdjustableClock();
        var json=new ObjectMapper().findAndRegisterModules();
        var clubs=new JdbcClubService(source,json,clock);
        var dispatch=new ClubDispatchService(source,json,clock,()->5000);
        clubs.create("create-1",1,100,"fixture");
        clubs.create("create-2",2,200,"other fixture");
        assertEquals(List.of(),items(dispatch,100,Map.of("clubId",1)));
        dispatch.dispatch(101,"direct-join","club.CClubJoin",Map.of("clubSign",1));
        dispatch.dispatch(101,"direct-join-again","club.CClubJoin",Map.of("clubSign",1));
        var invite=clubs.invite("invite-102",1,100,102,60);
        clubs.acceptInvite("accept-102",1,102,invite.token());
        clubs.acceptInvite("accept-102",1,102,invite.token());
        clubs.addInvitedMember("add-admin",1,100,104);
        clubs.setRole("role-admin",1,100,104,"ADMIN");
        clubs.addInvitedMember("other-105",2,200,105);
        assertEquals(1,items(dispatch,101,Map.of("clubId",1)).size());
        assertThrows(SecurityException.class,()->items(dispatch,200,Map.of("clubId",1)));
        assertThrows(SecurityException.class,()->items(dispatch,100,Map.of("clubId",2)));
        assertEquals(3,items(dispatch,104,Map.of("clubId",1)).size());

        clock.point=Instant.parse("2026-12-10T16:02:00Z");
        clubs.update("seed-real-approval-fixture",1,state->{
            var apps=new ArrayList<>(state.applications());
            apps.add(new JdbcClubService.ApplicationState(103,"JOIN","PENDING",clock.instant().minusSeconds(300)));
            apps.add(new JdbcClubService.ApplicationState(101,"EXIT","PENDING",clock.instant().minusSeconds(300)));
            apps.add(new JdbcClubService.ApplicationState(106,"JOIN","PENDING",clock.instant().minusSeconds(300)));
            return JdbcClubService.copy(state,state.name(),state.status(),state.members(),state.templates(),state.tables(),
                    state.invites(),state.records(),state.ledger(),state.settings(),apps,state.memberExtras(),
                    state.groupings(),state.roomBans(),state.viewedRooms());
        });
        assertEquals(List.of(),items(dispatch,100,Map.of("clubId",1,"getType",0)),"pending requests and prior Shanghai day are not actual events today");
        Map<String,Object> approval=Map.of("clubId",1,"type",0,"opPid",103,"operate",0);
        dispatch.dispatch(104,"approve-join","union.CUnionMemberExamineOperate",approval);
        dispatch.dispatch(104,"approve-join","union.CUnionMemberExamineOperate",approval);
        dispatch.dispatch(104,"approve-exit","union.CUnionMemberExamineOperate",Map.of("clubId",1,"type",1,"opPid",101,"operate",0));
        dispatch.dispatch(104,"reject-join","union.CUnionMemberExamineOperate",Map.of("clubId",1,"type",0,"opPid",106,"operate",1));
        dispatch.dispatch(100,"remark-target","club.CClubChangePlayerRemarkName",Map.of("clubId",1,"pid",103,"remarkName","圈内成员备注"));
        dispatch.dispatch(100,"remark-operator","club.CClubChangePlayerRemarkName",Map.of("clubId",1,"pid",104,"remarkName","圈内管理备注"));
        dispatch.dispatch(102,"leave-102","club.CClubChangePlayerStatus",Map.of("clubId",1,"status",0x40));
        clubs.kick("remove-103",1,104,103);
        clubs.kick("remove-missing-103",1,104,103);
        assertEquals(List.of("REMOVED","EXIT_SELF","EXIT_APPROVED","JOIN_APPROVED"),
                items(dispatch,100,Map.of("clubId",1)).stream().map(row->row.get("kind")).toList());
        assertTrue(items(dispatch,100,Map.of("clubId",1,"kind",1,"pid","7106")).isEmpty(),"rejected applications do not become actual joins");
        assertEquals(3,items(dispatch,100,Map.of("clubId",1,"getType",1,"kind",1)).size());
        var filter=items(dispatch,100,Map.of("clubId",1,"kind",2,"pid","7103","execPid","7104"));
        assertEquals(1,filter.size());
        assertEquals("REMOVED",filter.getFirst().get("kind"));
        assertEquals("7103",filter.getFirst().get("targetDisplayId"));
        assertEquals("7104",filter.getFirst().get("operatorDisplayId"));
        assertEquals("2026-12-10T16:02:00Z",filter.getFirst().get("occurredAt"));
        assertEquals(List.of(),items(dispatch,100,Map.of("clubId",1,"pid","7200")));
        assertEquals(1,items(dispatch,100,Map.of("clubId",1,"kind",2,"pid","成员备注","execPid","管理备注")).size());
        assertTrue(items(dispatch,100,Map.of("clubId",1,"kind",2,"pid","Fixture-103")).isEmpty(),"remarks may not turn into global profile/nickname search");
        var saved=clubs.get(1);
        var privateReceipt=new ClubRoomKickCoordinator.Receipt(true,3,saved);
        assertFalse(json.writeValueAsString(ClubHttpRoutes.redactMembershipHistory(saved)).contains("memberLifecycle."));
        assertFalse(json.writeValueAsString(ClubHttpRoutes.redactMembershipHistory(privateReceipt)).contains("memberLifecycle."));
        assertFalse(ClubMemberLifecycle.events(clubs.get(1)).isEmpty(),"wire redaction must not erase durable history");

        for(int i=0;i<22;i++){
            dispatch.dispatch(106,"repeat-join-"+i,"club.CClubJoin",Map.of("clubSign",1));
            dispatch.dispatch(106,"repeat-exit-"+i,"club.CClubChangePlayerStatus",Map.of("clubId",1,"status",0x40));
        }
        var pageOne=query(dispatch,100,Map.of("clubId",1,"kind",1,"pid","7106"));
        var pageTwo=query(dispatch,100,Map.of("clubId",1,"kind",1,"pid","7106","pageNum",2));
        assertEquals(20,((List<?>)pageOne.get("items")).size());assertEquals(true,pageOne.get("hasMore"));
        assertEquals(2,((List<?>)pageTwo.get("items")).size());assertEquals(false,pageTwo.get("hasMore"));
    }
    @Test void realActorScopeChangesAndCursorCannotAcknowledgeHiddenOrLaterMessages() throws Exception {
        var source=new JdbcDataSource();source.setURL("jdbc:h2:mem:club_message_access;MODE=MySQL;DB_CLOSE_DELAY=-1");
        JdbcClubServiceIntegrationTest.schema(source);
        try(var connection=source.getConnection();var sql=connection.createStatement()) {
            for(long id=100;id<=105;id++){
                sql.execute("INSERT INTO aoo_account_identity VALUES("+id+",'DISPLAY_ID','"+(7000+id)+"','ACTIVE')");
                sql.execute("INSERT INTO player_profile VALUES("+id+",'Fixture-"+id+"',NULL,NULL)");
            }
        }
        var clock=new AdjustableClock();
        var json=new ObjectMapper().findAndRegisterModules();
        var clubs=new JdbcClubService(source,json,clock);
        var dispatch=new ClubDispatchService(source,json,clock,()->5000);
        clubs.create("create",1,100,"fixture");
        for(long pid=101;pid<=105;pid++) clubs.addInvitedMember("add"+pid,1,100,pid);
        clubs.update("fixture",1,state->{
            var extras=new java.util.LinkedHashMap<>(state.memberExtras());
            for(long pid=101;pid<=105;pid++)
                extras.put(pid,new JdbcClubService.MemberExtraState("",pid==101||pid==102,
                        pid==102?101:pid==103?102:100,java.math.BigDecimal.TEN,java.math.BigDecimal.ZERO,null,0));
            return JdbcClubService.copy(state,state.name(),state.status(),state.members(),state.templates(),state.tables(),
                    state.invites(),state.records(),state.ledger(),state.settings(),state.applications(),extras,
                    state.groupings(),state.roomBans(),state.viewedRooms());
        });
        var packet=Map.<String,Object>of("clubId",1);
        var before=query(dispatch,101,packet);
        assertEquals("TEAM",before.get("scope"));
        assertEquals(3,items(dispatch,101,packet).size());
        assertEquals(1,items(dispatch,103,packet).size());
        assertThrows(SecurityException.class,()->query(dispatch,103,Map.of("clubId",1,"unionId",5)));
        assertThrows(SecurityException.class,()->query(dispatch,103,Map.of("clubId",1,"category","ROOM")));
        var ack=Map.<String,Object>of("clubId",1,"markRead",true,"readThrough",before.get("readThrough"));
        assertEquals(true,query(dispatch,103,ack).get("unread"));
        assertEquals(false,query(dispatch,101,ack).get("unread"));
        var deposit=Map.<String,Object>of("clubId",1,"type",0,"value",1);
        dispatch.dispatch(104,"outside","club.CClubGetCaseSprotsChange",deposit);
        assertEquals(false,query(dispatch,101,packet).get("unread"));
        dispatch.dispatch(103,"deposit","club.CClubGetCaseSprotsChange",deposit);
        dispatch.dispatch(103,"deposit","club.CClubGetCaseSprotsChange",deposit);
        assertEquals(true,query(dispatch,101,ack).get("unread"));
        var points=Map.<String,Object>of("clubId",1,"category","POINT");
        assertEquals(1,items(dispatch,101,points).size());
        assertEquals(2,items(dispatch,100,points).size());
        assertEquals("7103",items(dispatch,101,points).getFirst().get("operatorDisplayId"));
        assertFalse(json.writeValueAsString(ClubHttpRoutes.redactMembershipHistory(clubs.get(1))).contains("memberLifecycle."));
        dispatch.dispatch(100,"appoint","club.CClubSetMinister",Map.of("clubId",1,"pid",105,"minister",1));
        assertEquals("CLUB",query(dispatch,105,packet).get("scope"));
        dispatch.dispatch(100,"revoke","club.CClubSetMinister",Map.of("clubId",1,"pid",105,"minister",0));
        assertEquals("SELF",query(dispatch,105,packet).get("scope"));
        assertTrue(items(dispatch,105,points).isEmpty());
        assertEquals(2,items(dispatch,105,Map.of("clubId",1,"category","PERMISSION")).size());

        // Both safe-box routes post exactly one canonical ledger row per committed change.
        var put=Map.<String,Object>of("clubId",1,"cent",1);
        dispatch.dispatch(103,"put","club.CModifyClubRankCent",put);
        dispatch.dispatch(103,"put","club.CModifyClubRankCent",put);
        dispatch.dispatch(103,"same-time","club.CModifyClubRankCent",put);
        dispatch.dispatch(103,"take","club.CModifyClubRankCent",Map.of("clubId",1,"cent",-1));
        assertEquals(List.of("保险箱取出1分","保险箱存入1分","保险箱存入1分","保险箱存入1分"),
                items(dispatch,103,points).stream().map(row->row.get("detail")).toList());
        assertEquals(4,clubs.get(1).ledger().stream().filter(row->row.playerId()==103 && "CLUB_BOX".equals(row.reason())).count());
    }

    @Test void shanghaiMidnightKeepsYesterdayUnreadUntilAllHistoryIsDisplayed() throws Exception {
        var source=new JdbcDataSource();source.setURL("jdbc:h2:mem:club_message_midnight;MODE=MySQL;DB_CLOSE_DELAY=-1");
        JdbcClubServiceIntegrationTest.schema(source);
        var clock=new AdjustableClock();
        var json=new ObjectMapper().findAndRegisterModules();
        var clubs=new JdbcClubService(source,json,clock);
        var dispatch=new ClubDispatchService(source,json,clock,()->5000);
        clubs.create("create",1,100,"fixture");
        clubs.addInvitedMember("join",1,100,101);
        clock.point=Instant.parse("2026-12-10T16:00:00Z");
        var today=Map.<String,Object>of("clubId",1,"category","ALL","getType",0);
        var all=Map.<String,Object>of("clubId",1,"category","ALL","getType",3,"pageNum",1);
        assertTrue(items(dispatch,100,today).isEmpty());
        assertEquals(true,query(dispatch,100,today).get("unread"));
        assertEquals(1,items(dispatch,100,Map.of("clubId",1,"getType",1)).size());
        assertEquals(1,items(dispatch,100,all).size());
        Object token=query(dispatch,100,all).get("readThrough");
        clubs.addInvitedMember("join-next-day",1,100,102);
        var stale=Map.<String,Object>of("clubId",1,"readThrough",token,"unreadOnly",true,"markRead",true);
        assertEquals(true,query(dispatch,100,stale).get("unread"));
        assertEquals(2,items(dispatch,100,all).size());
        var ack=Map.<String,Object>of("clubId",1,"readThrough",query(dispatch,100,all).get("readThrough"),
                "unreadOnly",true,"markRead",true);
        assertEquals(false,query(dispatch,100,ack).get("unread"));
        assertEquals(true,query(dispatch,101,all).get("unread"));
        clock.point=Instant.parse("2027-01-09T16:00:00Z");
        assertEquals(false,query(dispatch,101,all).get("unread"));
        assertTrue(items(dispatch,101,all).isEmpty());
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String,Object>> items(ClubDispatchService dispatch,long actor,Map<String,Object> search){
        return (List<Map<String,Object>>)query(dispatch,actor,search).get("items");
    }
    private static Map<?,?> query(ClubDispatchService dispatch,long actor,Map<String,Object> search){
        return (Map<?,?>)dispatch.dispatch(actor,"fixture-read",QUERY,search);
    }
}
