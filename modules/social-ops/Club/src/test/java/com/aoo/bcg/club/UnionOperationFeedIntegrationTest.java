package com.aoo.bcg.club;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class UnionOperationFeedIntegrationTest {
    private static final long LEADER=750, OWNER=751, MEMBER=753, OTHER=754, HOME=401, CHILD=402, FOREIGN=403;

    @Test void realActionsCommitToTheirOwnLeagueAndRespectScopeAndPublicIdentity() throws Exception {
        var f=new Fixture();
        f.call(LEADER,"settings","union.CUnionSetConfig",HOME,Map.of("name","New Union","unionTotalScore",20000000));
        f.call(LEADER,"settings","union.CUnionSetConfig",HOME,Map.of("name","ignored replay","unionTotalScore",20000000));
        f.call(LEADER,"settings-noop","union.CUnionSetConfig",HOME,Map.of("name","New Union","unionTotalScore",20000000));
        assertThrows(SecurityException.class,()->f.call(MEMBER,"denied","union.CUnionSetConfig",CHILD,
                Map.of("name","unauthorized","unionTotalScore",20000000)));
        assertThrows(IllegalArgumentException.class,()->f.call(LEADER,"bad","union.CUnionSetConfig",HOME,Map.of("unionTotalScore",-1)));
        var pair=Map.<String,Object>of("opClubId",CHILD,"opDisplayId","900753","value",1);
        f.call(LEADER,"appoint","union.CUnionPostTypeUpdate",HOME,pair);
        List<Map<String,Object>> all=f.rows(LEADER,HOME,Map.of());
        assertEquals(4,all.size()); // create, join, real setting change, grant
        assertEquals(all,f.rows(MEMBER,CHILD,Map.of())); // role 2 sees the whole league
        assertEquals(2,f.rows(OWNER,CHILD,Map.of()).size());
        assertTrue(f.rows(OWNER,CHILD,Map.of()).stream().allMatch(row->row.get("clubId").equals(CHILD)));
        assertThrows(SecurityException.class,()->f.rows(OTHER,FOREIGN,Map.of()));
        assertThrows(SecurityException.class,()->f.rows(LEADER,HOME,Map.of("unionId",f.union+1)));
        var grant=f.rows(LEADER,HOME,Map.of("execPid",900750,"pid",900753)).getFirst();
        assertEquals("900750",grant.get("execPid"));
        assertEquals("900753",grant.get("pid"));
        assertEquals("P753",grant.get("name"));
        assertEquals("任命联盟管理员",grant.get("msg"));
        assertTrue(f.rows(LEADER,HOME,Map.of("pid",900999)).isEmpty());
        assertTrue(f.rows(LEADER,HOME,Map.of("pageNum",2)).isEmpty());
        assertFalse(f.mapper.writeValueAsString(ClubHttpRoutes.redactMembershipHistory(f.clubs.get(HOME))).contains("unionOperations"));
        f.call(LEADER,"revoke","union.CUnionPostTypeUpdate",HOME,Map.of("opClubId",CHILD,"opDisplayId","900753","value",0));
        assertThrows(SecurityException.class,()->f.rows(MEMBER,CHILD,Map.of()));
    }

    @Test void confirmedTotalOnlyWritePersistsWithoutOverwritingOtherSettings() throws Exception {
        var f=new Fixture();
        f.call(LEADER,"initial-config","union.CUnionSetConfig",HOME,
                Map.of("name","Keep name","unionTotalScore",20000000,"outSports",35,"tableNum",10,"state",1));
        Map<?,?> read=(Map<?,?>) f.call(LEADER,"before","union.CUnionGetConfig",HOME,Map.of());
        var partial=Map.of("unionTotalScore",900000,"outSports",read.get("outSports"));
        Map<?,?> saved=(Map<?,?>) f.call(LEADER,"confirm-total","union.CUnionSetConfig",HOME,partial);
        Map<?,?> loaded=(Map<?,?>) f.call(LEADER,"after","union.CUnionGetConfig",HOME,Map.of());
        assertEquals(900000L,((Number)saved.get("unionTotalScore")).longValue());
        assertEquals(900000L,((Number)loaded.get("unionTotalScore")).longValue());
        for (String key : List.of("outSports","name","tableNum","state","join","quit")) {
            assertEquals(read.get(key),loaded.get(key),key);
        }
        assertThrows(IllegalArgumentException.class,()->f.call(LEADER,"too-low","union.CUnionSetConfig",HOME,
                Map.of("unionTotalScore",34,"outSports",35)));
        assertEquals(900000L,((Number)((Map<?,?>) f.call(LEADER,"after-reject","union.CUnionGetConfig",HOME,Map.of()))
                .get("unionTotalScore")).longValue());
    }

    @Test void shanghaiBoundariesLatestThirtyStableAndOrdinaryOperationsExcluded() throws Exception {
        var f=new Fixture();
        f.clock.now=Instant.parse("2026-12-20T15:59:59Z");
        f.call(LEADER,"yesterday","union.CUnionSetConfig",HOME,Map.of("name","Yesterday","unionTotalScore",20000000));
        f.clock.now=Instant.parse("2026-12-20T16:00:00Z"); // Shanghai midnight
        f.clubs.postLedger("ordinary-point",HOME,LEADER,LEADER,java.math.BigDecimal.ONE,"ROUND");
        f.call(LEADER,"no-wrong-events","club.CClubTop",HOME,Map.of());
        for(int i=0;i<35;i++) f.call(LEADER,"settings"+i,"union.CUnionSetConfig",HOME,
                Map.of("name","Updated"+i,"unionTotalScore",20000000));
        var rows=f.rows(LEADER,HOME,Map.of("getType",0));
        assertEquals(30,rows.size());
        assertEquals(30,new HashSet<>(rows.stream().map(row->row.get("id")).toList()).size());
        assertEquals(rows,f.rows(LEADER,HOME,Map.of("getType",0)));
        var second=f.rows(LEADER,HOME,Map.of("getType",0,"pageNum",2));
        assertEquals(5,second.size());
        assertEquals(second,f.rows(LEADER,HOME,Map.of("getType",0,"pageNum",2)));
        assertTrue(second.stream().noneMatch(rows::contains));
        assertTrue(f.rows(LEADER,HOME,Map.of("getType",0,"pageNum",Long.MAX_VALUE)).isEmpty());
        assertTrue(rows.stream().allMatch(row->row.get("execTime").equals(f.clock.now.getEpochSecond())));
        var old=f.rows(LEADER,HOME,Map.of("getType",1));
        assertEquals(3,old.size());
        assertTrue(old.stream().anyMatch(row->row.get("execTime").equals(f.clock.now.minusSeconds(1).getEpochSecond())));
        assertEquals(30,f.rows(LEADER,HOME,Map.of("getType",2)).size());
        assertThrows(IllegalArgumentException.class,()->f.rows(LEADER,HOME,Map.of("getType",4)));
    }

    @Test void pairApprovalRecordsApplicantScopeOnlyAfterCommit() throws Exception {
        var f=new Fixture();
        f.call(LEADER,"require-audit","union.CUnionSetConfig",HOME,Map.of("join",0,"unionTotalScore",20000000));
        assertEquals(1,((Number)f.call(OTHER,"apply","union.CUnionJoin",FOREIGN,Map.of("unionSign",f.union))).intValue());
        assertThrows(SecurityException.class,()->f.rows(OTHER,FOREIGN,Map.of()));
        var packet=Map.<String,Object>of("opClubId",FOREIGN,"opPid",OTHER,"type",0,"operate",0);
        f.call(LEADER,"approve","union.CUnionMemberExamineOperate",HOME,packet);
        f.call(LEADER,"approve","union.CUnionMemberExamineOperate",HOME,packet);
        var rows=f.rows(OTHER,FOREIGN,Map.of());
        assertEquals(1,rows.size());
        assertEquals("通过亲友圈入盟申请",rows.getFirst().get("msg"));
        assertEquals("900754",rows.getFirst().get("pid"));
        assertEquals("900750",rows.getFirst().get("execPid"));
        assertTrue(f.rows(OWNER,CHILD,Map.of()).stream().noneMatch(row->row.get("clubId").equals(FOREIGN)));
    }

    @Test void roomEventsReflectOnlyCommittedTemplateActions() throws Exception {
        var f=new Fixture();
        var room=(Map<?,?>)f.call(LEADER,"room","union.CUnionCreateRoom",HOME,Map.of("roomName","跑得快1分",
                "gameCode","chengdu2001","gameId",2001,"gameIndex",0));
        int index=((Number)room.get("id")).intValue();
        f.call(LEADER,"room-edit","union.CUnionCreateRoom",HOME,Map.of("roomName","跑得快新房名",
                "gameCode","chengdu2001","gameId",2001,"gameIndex",index));
        for(int status:List.of(1,1,0,2)) f.call(LEADER,"room-"+UUID.randomUUID(),"union.CUnionRoomCfgUpdate",HOME,
                Map.of("unionRoomCfgId",index,"status",status));
        var messages=f.rows(LEADER,HOME,Map.of()).stream().map(row->(String)row.get("msg")).filter(msg->msg.contains("联盟房间")).toList();
        assertEquals(5,messages.size());
        assertTrue(messages.containsAll(List.of("新增联盟房间 跑得快1分","修改联盟房间 跑得快新房名","停用联盟房间 跑得快新房名",
                "启用联盟房间 跑得快新房名","删除联盟房间 跑得快新房名")));
        assertTrue(f.rows(OWNER,CHILD,Map.of()).stream().noneMatch(row->((String)row.get("msg")).contains("联盟房间")));
    }

    private static final class Fixture {
        final JdbcDataSource ds=new JdbcDataSource();
        final ObjectMapper mapper=new ObjectMapper().findAndRegisterModules();
        final ManualClock clock=new ManualClock();
        final JdbcClubService clubs;
        final ClubDispatchService dispatch;
        final long union;

        Fixture() throws Exception {
            ds.setURL("jdbc:h2:mem:union_ops_"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1");
            JdbcClubServiceIntegrationTest.schema(ds);
            clubs=new JdbcClubService(ds,mapper,clock);
            dispatch=new ClubDispatchService(ds,mapper,clock);
            clubs.create("home",HOME,LEADER,"盟主圈");
            clubs.create("child",CHILD,OWNER,"成员圈");
            clubs.create("foreign",FOREIGN,OTHER,"无关圈");
            clubs.addInvitedMember("member",CHILD,OWNER,MEMBER);
            try(var db=ds.getConnection();var q=db.createStatement()){
                for(long id:List.of(LEADER,OWNER,MEMBER,OTHER)){
                    q.execute("INSERT INTO aoo_account_identity VALUES("+id+",'DISPLAY_ID','"+(900000+id)+"','ACTIVE')");
                    q.execute("INSERT INTO player_profile VALUES("+id+",'P"+id+"',NULL,NULL)");
                }
            }
            union=((Number)((Map<?,?>)dispatch.dispatch(LEADER,"union","union.CUnionCreate",
                    Map.of("clubId",HOME,"unionName","Test Union","join",1))).get("unionId")).longValue();
            dispatch.dispatch(OWNER,"join","union.CUnionJoin",Map.of("clubId",CHILD,"unionSign",union));
        }
        Object call(long actor,String id,String action,long club,Map<String,Object> data) {
            var packet=new java.util.LinkedHashMap<String,Object>(Map.of("clubId",club,"unionId",union));
            packet.putAll(data);
            return dispatch.dispatch(actor,id,action,packet);
        }
        @SuppressWarnings("unchecked")
        List<Map<String,Object>> rows(long actor,long club,Map<String,Object> data) {
            return (List<Map<String,Object>>)call(actor,"read","union.CUnionDynamic",club,data);
        }
    }
    private static final class ManualClock extends Clock {
        Instant now=Instant.parse("2026-12-20T10:00:00Z");
        @Override public ZoneId getZone() {return ZoneOffset.UTC;}
        @Override public Clock withZone(ZoneId zone) {return Clock.fixed(now,zone);}
        @Override public Instant instant() {return now;}
    }
}
