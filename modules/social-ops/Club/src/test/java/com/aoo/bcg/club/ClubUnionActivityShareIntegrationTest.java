package com.aoo.bcg.club;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

final class ClubUnionActivityShareIntegrationTest {
    private static final String SAVE = "union.CUnionPromotionShareInfo";
    private static final String LIST = "union.CUnionMemberList";
    private static final long LEADER_CLUB = 401, MEMBER_CLUB = 402, OTHER_CLUB = 403;
    private static final long LEADER = 750, CLUB_OWNER = 751, CLUB_ADMIN = 752, MEMBER = 753;

    @Test void ordinaryChildMemberMayManageOnlyAfterAppointmentAndCannotDelegateOrDissolve() throws Exception {
        var f=new Fixture();
        try(var db=f.source.getConnection();var q=db.createStatement()){
            q.execute("INSERT INTO aoo_account_identity VALUES(753,'DISPLAY_ID','900753','ACTIVE')");
        }
        var command="union.CUnionPostTypeUpdate";
        Map<String,Object> grant=new LinkedHashMap<>(Map.of("clubId",LEADER_CLUB,"opClubId",MEMBER_CLUB,
                "opDisplayId",900753,"unionId",f.unionId,"value",1));
        Map<String,Object> child=Map.of("clubId",MEMBER_CLUB,"unionId",f.unionId);
        assertThrows(SecurityException.class,()->f.dispatch.dispatch(MEMBER,"before",LIST,child));
        assertEquals(0,f.dispatch.dispatch(LEADER,"appoint",command,grant));
        assertEquals(0,f.dispatch.dispatch(LEADER,"appoint",command,grant));
        assertEquals(2,((List<?>)f.dispatch.dispatch(MEMBER,"after",LIST,child)).size());
        assertThrows(SecurityException.class,()->f.dispatch.dispatch(MEMBER,"cannot-delegate",command,grant));
        assertThrows(SecurityException.class,()->f.dispatch.dispatch(MEMBER,"cannot-close","union.CUnionDissolve",child));
        assertThrows(SecurityException.class,()->f.dispatch.dispatch(MEMBER,"foreign","union.CUnionData",
                Map.of("clubId",MEMBER_CLUB,"unionId",f.unionId,"opClubId",OTHER_CLUB)));
        var save=new LinkedHashMap<>(child);
        save.put("state",1); save.put("unionTotalScore",2000);
        f.dispatch.dispatch(MEMBER,"disable","union.CUnionSetConfig",save);
        assertEquals(1,numeric(f.clubs.get(LEADER_CLUB).settings().get("unionState")));
        grant.put("value",0);
        assertEquals(0,f.dispatch.dispatch(LEADER,"remove",command,grant));
        assertThrows(SecurityException.class,()->f.dispatch.dispatch(MEMBER,"denied",LIST,child));
        assertThrows(SecurityException.class,()->f.dispatch.dispatch(MEMBER,"disable","union.CUnionSetConfig",save));
    }

    @Test void persistsPercentAndIndependentlyReadsItWithoutTouchingFeeOrLedger() throws Exception {
        var fixture = new Fixture();
        var beforeFees = fixture.clubs.get(MEMBER_CLUB);
        var beforeLeaderLedger = fixture.clubs.get(LEADER_CLUB).ledger();

        assertShare(40, fixture.save("set40", LEADER, fixture.packet(40)));
        assertShare(40, fixture.readBack("Member Circle"));
        Map<?, ?> saved = fixture.save("set46", LEADER, fixture.packet(46));
        assertEquals(true, saved.get("saved"));
        assertEquals(CLUB_OWNER, numeric(saved.get("opPid")));
        assertEquals(MEMBER_CLUB, numeric(saved.get("opClubId")));
        assertShare(46, saved);

        var readBack = fixture.readBack(Long.toString(MEMBER_CLUB));
        assertEquals(CLUB_OWNER, numeric(readBack.get("createId")));
        assertShare(46, readBack);
        assertEquals(13, new BigDecimal(readBack.get("shareFixedValue").toString()).intValueExact());
        assertShare(46, fixture.save("set46", LEADER, fixture.packet(46)));
        assertEquals(beforeFees, fixture.clubs.get(MEMBER_CLUB));
        assertEquals(beforeLeaderLedger, fixture.clubs.get(LEADER_CLUB).ledger());
    }

    @Test void keepsTheNewActivityValuePrivateWithoutChangingTheLegacyRows() throws Exception {
        var fixture = new Fixture();
        var prior = fixture.clubs.get(LEADER_CLUB);
        var legacyRows = prior.settings().get("unionMembers");
        assertShare(40, fixture.save("private40", LEADER, fixture.packet(40)));
        assertShare(46, fixture.save("private46", LEADER, fixture.packet(46)));

        var stored = fixture.clubs.get(LEADER_CLUB);
        String prefix = ClubDispatchService.UNION_ACTIVITY_SHARE_OVERRIDE_PREFIX;
        assertEquals(legacyRows, stored.settings().get("unionMembers"));
        String key = prefix + fixture.unionId + "." + MEMBER_CLUB + "." + CLUB_OWNER;
        assertEquals(0, BigDecimal.valueOf(46).compareTo(new BigDecimal(stored.settings().get(key).toString())));
        assertShare(46, fixture.readBack("Member Circle"));

        var outward = (JdbcClubService.State) ClubHttpRoutes.redactMembershipHistory(stored);
        assertEquals(legacyRows, outward.settings().get("unionMembers"));
        assertEquals(prior.settings().get("unionName"), outward.settings().get("unionName"));
        assertFalse(outward.settings().containsKey(key));
        assertFalse(fixture.mapper.writeValueAsString(outward).contains(prefix));

        var kick = new ClubRoomKickCoordinator.Receipt(true, 4L, stored);
        var redactedKick = (ClubRoomKickCoordinator.Receipt) ClubHttpRoutes.redactMembershipHistory(kick);
        assertEquals(4L, redactedKick.stateVersion());
        assertEquals(legacyRows, redactedKick.club().settings().get("unionMembers"));
        assertFalse(fixture.mapper.writeValueAsString(redactedKick).contains(prefix));

        var clubDetail = fixture.dispatch.dispatch(MEMBER, "club-detail", "club.CGetClubListById",
                Map.of("clubId", LEADER_CLUB));
        assertFalse(fixture.mapper.writeValueAsString(clubDetail).contains(prefix));
        assertThrows(SecurityException.class, () -> fixture.dispatch.dispatch(MEMBER, "member-read", LIST,
                Map.of("clubId", LEADER_CLUB, "unionId", fixture.unionId)));
    }

    @Test void rejectsUntrustedRolesTargetScopesAndUnsupportedModesWithoutChangingExistingValue() throws Exception {
        var fixture = new Fixture();
        fixture.save("set40", LEADER, fixture.packet(40));
        assertThrows(SecurityException.class, () -> fixture.save("set40", CLUB_ADMIN, fixture.packet(99)));
        assertThrows(SecurityException.class, () -> fixture.save("ordinary-member", MEMBER, fixture.packet(99)));
        assertThrows(SecurityException.class, () -> fixture.save("member-club-owner", CLUB_OWNER,
                changed(fixture.packet(99), "clubId", MEMBER_CLUB)));
        assertThrows(SecurityException.class, () -> fixture.save("wrong-pid", LEADER,
                changed(fixture.packet(99), "opPid", MEMBER)));
        assertThrows(SecurityException.class, () -> fixture.save("foreign-club", LEADER,
                changed(fixture.packet(99), "opClubId", OTHER_CLUB)));
        assertThrows(SecurityException.class, () -> fixture.save("foreign-union", LEADER,
                changed(fixture.packet(99), "unionId", fixture.unionId + 1)));
        assertThrows(IllegalArgumentException.class, () -> fixture.save("too-large", LEADER, fixture.packet(101)));
        assertThrows(IllegalArgumentException.class, () -> fixture.save("negative", LEADER, fixture.packet(-1)));
        assertThrows(IllegalArgumentException.class, () -> fixture.save("empty", LEADER, fixture.packet("")));
        assertThrows(IllegalArgumentException.class, () -> fixture.save("fixed", LEADER,
                changed(fixture.packet(99), "shareType", 1)));
        assertThrows(IllegalArgumentException.class, () -> fixture.save("interval", LEADER,
                changed(fixture.packet(99), "shareType", 2)));
        assertShare(40, fixture.readBack("Member Circle"));
    }

    private static void assertShare(int value, Map<?, ?> row) {
        assertEquals(0, numeric(row.get("shareType")));
        assertEquals(0, BigDecimal.valueOf(value).compareTo(new BigDecimal(row.get("shareValue").toString())));
    }

    private static long numeric(Object value) {
        return ((Number) value).longValue();
    }

    private static Map<String, Object> changed(Map<String, Object> source, String key, Object value) {
        var packet = new LinkedHashMap<>(source);
        packet.put(key, value);
        return packet;
    }

    private static final class Fixture {
        private final JdbcDataSource source = new JdbcDataSource();
        private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        private final Clock clock = Clock.systemUTC();
        private final JdbcClubService clubs = new JdbcClubService(source, mapper, clock);
        private final ClubDispatchService dispatch = new ClubDispatchService(source, mapper, clock);
        private final long unionId;

        private Fixture() throws Exception {
            source.setURL("jdbc:h2:mem:club_union_activity_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
            JdbcClubServiceIntegrationTest.schema(source);
            clubs.create("leader", LEADER_CLUB, LEADER, "Leader Circle");
            clubs.create("member", MEMBER_CLUB, CLUB_OWNER, "Member Circle");
            clubs.create("other", OTHER_CLUB, MEMBER, "Other Circle");
            clubs.addInvitedMember("invite-admin", LEADER_CLUB, LEADER, CLUB_ADMIN);
            clubs.addInvitedMember("invite-member", LEADER_CLUB, LEADER, MEMBER);
            clubs.addInvitedMember("invite-target", MEMBER_CLUB, CLUB_OWNER, MEMBER);
            clubs.update("admin-role", LEADER_CLUB, club -> {
                var roles = changedRoles(club);
                roles.put(CLUB_ADMIN, "ADMIN");
                return JdbcClubService.copy(club, club.status(), Map.copyOf(roles),
                        club.templates(), club.tables(), club.invites(), club.records(), club.ledger());
            });
            unionId = numeric(((Map<?, ?>) dispatch.dispatch(LEADER, "new-union", "union.CUnionCreate",
                    Map.of("clubId", LEADER_CLUB, "unionName", "Fixture Union", "join", 1))).get("unionId"));
            assertEquals(0, numeric(dispatch.dispatch(CLUB_OWNER, "join-union", "union.CUnionJoin",
                    Map.of("clubId", MEMBER_CLUB, "unionSign", unionId))));

            // Existing fee and inactive fixed-mode value must not change.
            clubs.update("seed-promotion-fee", MEMBER_CLUB, club -> settings(club,
                    changed(club.settings(), "promotionShareValue." + CLUB_OWNER, new BigDecimal("61.25"))));
            clubs.update("seed-existing-fixed", LEADER_CLUB, club -> {
                var rows = ((List<?>) club.settings().get("unionMembers")).stream().map(raw -> {
                    var row = new LinkedHashMap<String, Object>();
                    ((Map<?, ?>) raw).forEach((key, value) -> row.put(key.toString(), value));
                    if (numeric(row.get("clubId")) == MEMBER_CLUB) row.put("shareFixedValue", 13);
                    return row;
                }).toList();
                return settings(club, changed(club.settings(), "unionMembers", rows));
            });
        }

        private static LinkedHashMap<Long, String> changedRoles(JdbcClubService.State club) {
            return new LinkedHashMap<>(club.members());
        }

        private static JdbcClubService.State settings(JdbcClubService.State club, Map<String, Object> settings) {
            return JdbcClubService.copy(club, club.name(), club.status(), club.members(),
                    club.templates(), club.tables(), club.invites(), club.records(), club.ledger(), settings,
                    club.applications(), club.memberExtras(), club.groupings(), club.roomBans(), club.viewedRooms());
        }

        private Map<String, Object> packet(Object share) {
            return Map.of("clubId", LEADER_CLUB, "unionId", unionId, "opClubId", MEMBER_CLUB,
                    "opPid", CLUB_OWNER, "shareType", 0, "value", share);
        }

        private Map<?, ?> save(String requestId, long actor, Map<String, Object> request) {
            return (Map<?, ?>) dispatch.dispatch(actor, requestId, SAVE, request);
        }

        private Map<?, ?> readBack(String query) {
            var newInstance = new ClubDispatchService(source, mapper, clock);
            var members = (List<?>) newInstance.dispatch(LEADER, "read", LIST, Map.of("clubId", LEADER_CLUB,
                    "unionId", unionId, "pageNum", 1, "query", query));
            assertEquals(1, members.size());
            return (Map<?, ?>) members.getFirst();
        }
    }
}
