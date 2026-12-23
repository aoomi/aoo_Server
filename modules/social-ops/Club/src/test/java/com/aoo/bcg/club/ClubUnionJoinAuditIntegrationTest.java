package com.aoo.bcg.club;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

class ClubUnionJoinAuditIntegrationTest {
    private static final long UNION = 165001L;

    private static final String SEND="union.CUnionFindClubSignAdd", JOIN="union.CUnionJoin";
    private static final Map<String,Object> INVITE=Map.of("clubId",61L,"unionId",UNION,"clubSign","610002");
    private static final Map<String,Object> ACCEPT=Map.of("clubId",610002L,"unionSign",UNION,"inviteId",1L);

    private static Fixture invitation() throws Exception {
        var f=fixture();
        f.service.create("target",610002,620,"Invited club");
        try(var c=f.source.getConnection();var q=c.createStatement()){
            q.execute("CREATE TABLE social_notification(id BIGINT AUTO_INCREMENT PRIMARY KEY,recipient_id BIGINT NOT NULL,type VARCHAR(32),dedupe_key VARCHAR(128),payload CLOB,created_at TIMESTAMP, UNIQUE(recipient_id,dedupe_key))");
            q.execute("INSERT INTO aoo_account_identity VALUES (620,'DISPLAY_ID','900620','ACTIVE')");
            q.execute("INSERT INTO player_profile VALUES(620,'Owner 620',null,null)");
        }
        return f;
    }

    private static final String TRANSFER="union.CUnionClubCentUpdate";
    private static Map<String,Object> allocation(int type,int amount){
        return Map.of("clubId",61,"opClubId",62,"opPid",620,"type",type,"value",amount,
                "unionId",UNION,"unionAllocation",true);
    }
    private static Fixture joined() throws Exception {
        var f=fixture();
        ClubKickTransferTest.rooms(f.source);
        f.service.update("fund",61,s->settings(s,Map.of("unionTotalScore",20000,"unionAdmin.61.611",true)));
        f.apply(62,620);
        f.operate(610,"approve",62,620,0);
        return f;
    }
    private static void carry(Fixture f,long club,long person,String expected) {
        assertEquals(0,new java.math.BigDecimal(expected).compareTo(ClubDispatchService.memberClubCent(f.service.get(club),person)));
    }

    @Test void administratorActsForFounderAndChildSpendsOnlyAllocatedCarry() throws Exception {
        var f=joined();
        carry(f,62,620,"0");
        assertThrows(SecurityException.class,()->f.dispatch.dispatch(612,"denied",TRANSFER,allocation(0,1)));
        f.dispatch.dispatch(611,"grant",TRANSFER,allocation(0,500));
        f.dispatch.dispatch(611,"grant",TRANSFER,allocation(0,500));
        carry(f,61,610,"19500");carry(f,61,611,"0");carry(f,62,620,"500");
        assertEquals(1,f.service.get(62).ledger().size());
        assertEquals(1,f.service.get(61).ledger().size());
        assertTrue(f.service.get(61).ledger().getFirst().businessKey().startsWith("ua:611:"));
        f.service.addInvitedMember("player",62,620,621);
        var packet=Map.<String,Object>of("clubId",62,"opPid",621,"value",300,"type",0);
        f.dispatch.dispatch(620,"local","club.CClubCentUpdate",packet);
        carry(f,62,620,"200");carry(f,62,621,"300");
        assertThrows(IllegalArgumentException.class,()->f.dispatch.dispatch(620,"over","club.CClubCentUpdate",packet));
        assertThrows(IllegalArgumentException.class,()->f.dispatch.dispatch(610,"over",TRANSFER,allocation(1,201)));
        f.dispatch.dispatch(610,"recover",TRANSFER,allocation(1,200));
        carry(f,61,610,"19700");carry(f,62,620,"0");
        assertThrows(IllegalArgumentException.class,()->f.dispatch.dispatch(610,"low","union.CUnionSetConfig",
                Map.of("clubId",61,"unionId",UNION,"unionTotalScore",200,"outSports",0)));
        f.dispatch.dispatch(610,"save","union.CUnionSetConfig",
                Map.of("clubId",61,"unionId",UNION,"unionTotalScore",20000,"outSports",0));
        carry(f,61,610,"19700");
    }

    @Test void pendingRoomAndExistingWalletCannotBeOverwritten() throws Exception {
        var f=joined();
        try(var c=f.source.getConnection();var q=c.createStatement()){
            q.execute("INSERT INTO aoo_hall_room VALUES (5,62,'OPEN')");
            q.execute("INSERT INTO aoo_hall_room_member VALUES(5,620,'JOINED',null)");
        }
        assertThrows(IllegalStateException.class,()->f.dispatch.dispatch(610,"blocked",TRANSFER,allocation(0,500)));
        carry(f,61,610,"20000");carry(f,62,620,"0");
        f.service.update("legacy",64,s->settings(s,Map.of("unionTotalScore",5)));
        f.apply(64,640);
        assertThrows(IllegalStateException.class,()->f.operate(610,"bad",64,640,0));
        carry(f,64,640,"5");
    }

    @Test void simultaneousAllocationsCannotOverdraw() throws Exception {
        var f=joined();
        var start=new java.util.concurrent.CountDownLatch(1);
        var accepted=new java.util.concurrent.atomic.AtomicInteger();
        try(var pool=java.util.concurrent.Executors.newFixedThreadPool(2)){
            var tasks=List.of("one","two").stream().map(k->pool.submit(()->{
                start.await();
                try{f.dispatch.dispatch(610,k,TRANSFER,allocation(0,15000));accepted.incrementAndGet();}
                catch(IllegalArgumentException refused){assertTrue(refused.getMessage().contains("积分"));}
                return true;
            })).toList();
            start.countDown();
            for(var task:tasks)task.get();
        }
        assertEquals(1,accepted.get());carry(f,61,610,"5000");carry(f,62,620,"15000");
    }

    @Test void allocatedClubCannotRejoinOrDissolveWithUnreturnedFunds() throws Exception {
        var f=joined();
        var originalOwnerWallet = f.service.get(61).memberExtras().get(610L);
        f.dispatch.dispatch(610,"grant",TRANSFER,allocation(0,500));
        var packet=Map.<String,Object>of("clubId",61,"unionId",UNION);
        assertThrows(IllegalStateException.class,()->f.apply(62,620));
        assertThrows(IllegalStateException.class,()->f.dispatch.dispatch(610,"close","union.CUnionDissolve",packet));
        f.dispatch.dispatch(611,"edit","union.CUnionSetConfig",
                Map.of("clubId",61,"unionId",UNION,"unionTotalScore",19000,"outSports",0));
        carry(f,61,610,"18500");carry(f,62,620,"500");
        assertEquals(originalOwnerWallet, f.service.get(61).memberExtras().get(610L));
        f.dispatch.dispatch(611,"return",TRANSFER,allocation(1,500));
        carry(f,61,610,"19000");carry(f,62,620,"0");
        assertEquals(0,((Number)f.dispatch.dispatch(610,"close","union.CUnionDissolve",packet)).intValue());
    }

    @Test void childAdministratorActsWithoutMembershipInFoundingClub() throws Exception {
        var f=joined();
        f.service.addInvitedMember("admin",62,620,621);
        f.service.update("grant-admin",61,s->settings(s,Map.of("unionAdmin.62.621",true)));
        var packet=new LinkedHashMap<>(allocation(0,500));
        packet.put("clubId",62);
        f.dispatch.dispatch(621,"add",TRANSFER,packet);
        carry(f,61,610,"19500");carry(f,62,620,"500");carry(f,62,621,"0");
        f.service.update("revoke",61,s->settings(s,Map.of("unionAdmin.62.621",false)));
        assertThrows(SecurityException.class,()->f.dispatch.dispatch(621,"add",TRANSFER,packet));
    }

    @Test void projectionFailureRollsBackBothWalletsAndReceipt() throws Exception {
        var f=joined();
        try(var c=f.source.getConnection();var q=c.createStatement()) {
            q.execute("ALTER TABLE aoo_club_ledger ADD CONSTRAINT fault CHECK (club_id<>61)");
            assertThrows(IllegalStateException.class,()->f.dispatch.dispatch(610,"retry",TRANSFER,allocation(0,500)));
            carry(f,61,610,"20000");carry(f,62,620,"0");
            assertTrue(f.service.get(62).ledger().isEmpty());
            q.execute("ALTER TABLE aoo_club_ledger DROP CONSTRAINT fault");
        }
        f.dispatch.dispatch(610,"retry",TRANSFER,allocation(0,500));
        carry(f,61,610,"19500");carry(f,62,620,"500");
    }

    @Test void onlyIndependentClubsMayApplyOrAccept() throws Exception {
        var f=invitation();
        assertThrows(IllegalStateException.class,()->f.dispatch.dispatch(610,"own",JOIN,Map.of("clubId",61L,"unionSign",UNION)));
        assertEquals(0,f.dispatch.dispatch(610,"send",SEND,INVITE));
        f.service.update("other",610002,state->settings(state,Map.of("unionId",165002L,"unionOwnerClubId",63L)));
        assertThrows(IllegalStateException.class,()->f.apply(610002,620));
        assertThrows(IllegalStateException.class,()->f.dispatch.dispatch(620,"changed",JOIN,ACCEPT));
        assertFalse(f.service.get(61).settings().containsKey("unionMembers"));
    }

    @Test void explicitInvitationRequiresTheRightOwnerAndConsumesExactlyOnce() throws Exception {
        var f=invitation();
        assertThrows(SecurityException.class,()->f.dispatch.dispatch(611,"foreign",SEND,INVITE));
        assertEquals("Owner 620",((Map<?,?>)f.dispatch.dispatch(610,"find","union.CUnionFindClubSignInfo",INVITE)).get("createName"));
        f.apply(610002,620);
        assertEquals(0,f.dispatch.dispatch(610,"send",SEND,INVITE));
        assertEquals(0,f.dispatch.dispatch(610,"send-again",SEND,INVITE));
        assertFalse(f.service.get(610002).settings().containsKey("unionId"));
        assertThrows(SecurityException.class,()->f.dispatch.dispatch(640,"wrong",JOIN,ACCEPT));
        assertThrows(IllegalStateException.class,()->f.dispatch.dispatch(620,"incorrect-id",JOIN,
                Map.of("clubId",610002L,"unionSign",UNION,"inviteId",2L)));
        assertEquals(0,f.dispatch.dispatch(620,"accept",JOIN,ACCEPT));
        assertEquals(0,f.dispatch.dispatch(620,"retry",JOIN,ACCEPT));
        assertEquals(UNION,((Number)f.service.get(610002).settings().get("unionId")).longValue());
        assertEquals(1,((List<?>)f.service.get(61).settings().get("unionMembers")).size());
        assertTrue(f.list(610,61,UNION).isEmpty());
        try(var c=f.source.getConnection();var q=c.createStatement();var rows=q.executeQuery("SELECT type FROM social_notification")){
            assertTrue(rows.next());assertEquals("CLOSED_UNION_INVITE",rows.getString(1));assertFalse(rows.next());
        }
    }

    @Test void revokedInviterCannotAdmitAClub() throws Exception {
        var f=invitation();
        String post="union.CUnionPostTypeUpdate";
        var packet=new LinkedHashMap<String,Object>(Map.of("clubId",61,"opClubId",61,"unionId",UNION,"opPid",611,"value",1));
        f.dispatch.dispatch(610,"grant",post,packet);
        f.dispatch.dispatch(611,"send",SEND,INVITE);
        packet.put("value",0);
        f.dispatch.dispatch(610,"revoke",post,packet);
        assertThrows(SecurityException.class,()->f.dispatch.dispatch(620,"accept",JOIN,ACCEPT));
        assertFalse(f.service.get(610002).settings().containsKey("unionId"));
    }

    @Test void invitationAcceptanceRollsBackNotificationAndApplicantTogether() throws Exception {
        var f=invitation();
        f.dispatch.dispatch(610,"send",SEND,INVITE);
        try(var c=f.source.getConnection();var q=c.createStatement()){
            q.execute("ALTER TABLE aoo_club_state ADD CONSTRAINT fail_accept CHECK(club_id<>61 OR state_json NOT LIKE '%unionMembers%')");
            assertThrows(IllegalStateException.class,()->f.dispatch.dispatch(620,"accept",JOIN,ACCEPT));
            assertFalse(f.service.get(610002).settings().containsKey("unionId"));
            try(var row=q.executeQuery("SELECT type FROM social_notification")){
                assertTrue(row.next());assertEquals("UNION_INVITE",row.getString(1));
            }
            q.execute("ALTER TABLE aoo_club_state DROP CONSTRAINT fail_accept");
        }
        assertEquals(0,f.dispatch.dispatch(620,"retry",JOIN,ACCEPT));
    }

    @Test void existingPendingClubShowsOnlyToCorrectUnionManagementAndCanBeApproved() throws Exception {
        Fixture f = fixture();
        f.apply(62, 620);
        var rows = f.list(610, 61, UNION);
        assertEquals(1, rows.size());
        var row = (Map<?, ?>) rows.getFirst();
        assertEquals(62L, row.get("clubId"));
        assertEquals(620L, row.get("createId"));
        assertEquals("Applicant A", row.get("clubName"));
        assertEquals(1, row.get("number"));
        assertEquals(rows, f.list(612, 61, UNION));
        assertThrows(SecurityException.class, () -> f.list(611, 61, UNION));
        assertThrows(SecurityException.class, () -> f.list(630, 63, UNION));
        assertThrows(SecurityException.class, () -> f.list(610, 61, 165002));
        assertThrows(SecurityException.class, () -> f.list(620, 61, UNION));

        assertThrows(SecurityException.class, () -> f.operate(611, "wrong-actor", 62, 620, 0));
        assertThrows(IllegalStateException.class, () -> f.operate(610, "wrong-applicant", 62, 640, 0));
        assertEquals(1, f.list(610, 61, UNION).size());
        var result = f.operate(610, "approve", 62, 620, 0);
        assertEquals(true, result.get("approved"));
        assertEquals(result, f.operate(610, "approve", 62, 620, 0));
        assertEquals(165001, ((Number) f.service.get(62).settings().get("unionId")).intValue());
        assertFalse(f.service.get(61).members().containsKey(620L), "club approval must not add a player");
        assertEquals(1, ((List<?>) f.service.get(61).settings().get("unionMembers")).size());
        assertTrue(f.list(610, 61, UNION).isEmpty());
    }

    @Test void rejectOnlyRemovesPendingAndSameRequestDoesNotConsumeNewApplication() throws Exception {
        Fixture f = fixture();
        f.apply(64, 640);
        assertEquals(false, f.operate(610, "reject", 64, 640, 1).get("approved"));
        assertTrue(f.list(610, 61, UNION).isEmpty());
        assertFalse(f.service.get(64).settings().containsKey("unionId"));
        assertFalse(f.service.get(61).settings().containsKey("unionMembers"));
        f.applyWithKey(64, 640, "reapply");
        assertEquals(false, f.operate(610, "reject", 64, 640, 1).get("approved"));
        assertEquals(1, f.list(610, 61, UNION).size());
    }

    @Test void anotherUnionMembershipInvalidatesTheOldApplicationWithoutWrites() throws Exception {
        Fixture f = fixture();
        f.apply(62, 620);
        f.service.update("other-union", 62, state -> settings(state, Map.of("unionId", 165002L, "unionOwnerClubId", 63L)));
        assertTrue(f.list(610, 61, UNION).isEmpty());
        assertThrows(IllegalStateException.class, () -> f.operate(610, "expired", 62, 620, 0));
        assertEquals(165002, ((Number) f.service.get(62).settings().get("unionId")).intValue());
        assertFalse(f.service.get(61).settings().containsKey("unionMembers"));
    }

    @Test void ownerWriteFailureRollsBackApplicantAndAllowsSameRequestRetry() throws Exception {
        Fixture f = fixture();
        f.apply(62, 620);
        try (var connection = f.source.getConnection(); var sql = connection.createStatement()) {
            try (var row = sql.executeQuery("SELECT row_version FROM aoo_club_state WHERE club_id=61")) {
                assertTrue(row.next());
                long version = row.getLong(1);
                assertTrue(version > 0);
                sql.execute("ALTER TABLE aoo_club_state ADD CONSTRAINT owner_audit_failure CHECK (club_id <> 61 OR row_version <= " + version + ")");
            }
            assertThrows(IllegalStateException.class, () -> f.operate(610, "retry-after-rollback", 62, 620, 0));
            assertFalse(f.service.get(62).settings().containsKey("unionId"));
            assertEquals(1, f.list(610, 61, UNION).size());
            sql.execute("ALTER TABLE aoo_club_state DROP CONSTRAINT owner_audit_failure");
        }
        assertEquals(true, f.operate(610, "retry-after-rollback", 62, 620, 0).get("approved"));
        assertEquals(165001, ((Number) f.service.get(62).settings().get("unionId")).intValue());
    }

    @Test void concurrentApprovalRequestsCommitExactlyOneDecision() throws Exception {
        Fixture f = fixture();
        f.apply(62, 620);
        var gate = new java.util.concurrent.CyclicBarrier(2);
        try (var threads = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            final java.util.concurrent.Callable<String> approve = () -> {
                gate.await(3, java.util.concurrent.TimeUnit.SECONDS);
                try {
                    f.operate(610, UUID.randomUUID().toString(), 62, 620, 0);
                    return "approved";
                } catch (IllegalStateException closed) {
                    assertEquals("该入盟申请已失效或已处理，请重新打开审核列表", closed.getMessage());
                    return "closed";
                }
            };
            var a = threads.submit(approve);
            var b = threads.submit(approve);
            assertEquals(java.util.Set.of("approved", "closed"), java.util.Set.of(
                    a.get(5, java.util.concurrent.TimeUnit.SECONDS), b.get(5, java.util.concurrent.TimeUnit.SECONDS)));
        }
        assertEquals(1, ((List<?>) f.service.get(61).settings().get("unionMembers")).size());
        assertEquals(165001, ((Number) f.service.get(62).settings().get("unionId")).intValue());
    }

    private static Fixture fixture() throws Exception {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:union_join_audit_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        JdbcClubServiceIntegrationTest.schema(source);
        var json = new ObjectMapper().findAndRegisterModules();
        var clock = Clock.systemUTC();
        var service = new JdbcClubService(source, json, clock);
        service.create("owner", 61, 610, "Alliance owner");
        service.addInvitedMember("regular", 61, 610, 611);
        service.addInvitedMember("manager", 61, 610, 612);
        service.setRole("manager-role", 61, 610, 612, "ADMIN");
        service.create("app-a", 62, 620, "Applicant A");
        service.create("other-owner", 63, 630, "Other alliance");
        service.create("app-b", 64, 640, "Applicant B");
        service.update("union-a", 61, s -> settings(s, Map.of("unionId", UNION, "unionSign", UNION,
                "unionOwnerClubId", 61L, "unionOwnerId", 610L, "unionJoin", 0)));
        service.update("union-b", 63, s -> settings(s, Map.of("unionId", 165002L, "unionSign", 165002L,
                "unionOwnerClubId", 63L, "unionOwnerId", 630L, "unionJoin", 0)));
        return new Fixture(source, service, new ClubDispatchService(source, json, clock, () -> 9000L));
    }

    private static JdbcClubService.State settings(JdbcClubService.State state, Map<String, Object> additions) {
        Map<String, Object> settings = new LinkedHashMap<>(state.settings());
        settings.putAll(additions);
        return JdbcClubService.copy(state, state.name(), state.status(), state.members(), state.templates(),
                state.tables(), state.invites(), state.records(), state.ledger(), settings, state.applications(),
                state.memberExtras(), state.groupings(), state.roomBans(), state.viewedRooms());
    }

    private record Fixture(JdbcDataSource source, JdbcClubService service, ClubDispatchService dispatch) {
        void apply(long club, long actor) { applyWithKey(club, actor, "apply-" + club); }
        void applyWithKey(long club, long actor, String key) {
            assertEquals(1, ((Number) dispatch.dispatch(actor, key, "union.CUnionJoin",
                    Map.of("clubId", club, "unionSign", UNION))).intValue());
        }
        List<?> list(long actor, long club, long union) {
            return (List<?>) dispatch.dispatch(actor, "list", "union.CUnionMemberExamineList",
                    Map.of("clubId", club, "unionId", union, "type", 0, "pageNum", 1));
        }
        Map<?, ?> operate(long actor, String key, long club, long owner, int decision) {
            return (Map<?, ?>) dispatch.dispatch(actor, key, "union.CUnionMemberExamineOperate",
                    Map.of("clubId", 61, "unionId", UNION, "type", 0, "opClubId", club, "opPid", owner, "operate", decision));
        }
    }
}
