package com.aoo.bcg.club;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

final class PromotionFeeSectionDispatchIsolatedTest {
    private static final String READ = "club.CClubPromotionSectionChangeList";
    private static final String SAVE = "club.CClubPromotionShareSectionChangeBatch";

    @Test void usesRealMembershipAndParentsAndPersistsOnlyExplicitSettingsInOwnClub() throws Exception {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:aoo_promotion_fee_sections_isolated;MODE=MySQL;DB_CLOSE_DELAY=-1");
        JdbcClubServiceIntegrationTest.schema(source);
        ObjectMapper json = new ObjectMapper().findAndRegisterModules();
        Clock clock = Clock.systemUTC();
        JdbcClubService clubs = new JdbcClubService(source, json, clock);
        ClubDispatchService dispatch = new ClubDispatchService(source, json, clock, () -> 5000L);

        clubs.create("create-source", 1L, 100L, "Fixture 1");
        clubs.create("create-other", 2L, 200L, "Fixture 2");
        clubs.update("fixture-captains", 1L, state -> {
            Map<Long, String> members = Map.of(100L, "OWNER", 101L, "ADMIN", 102L, "MEMBER", 103L, "MEMBER",
                    104L, "MEMBER", 105L, "MEMBER");
            var extras = Map.of(101L, promoted(100L), 102L, promoted(101L), 103L, promoted(100L),
                    104L, promoted(102L), 105L, new JdbcClubService.MemberExtraState("", false, 101L,
                            BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 0));
            var settings = new LinkedHashMap<>(state.settings());
            settings.put("promotionShareType.101", 2);
            settings.put("promotionShareType.102", 1);
            settings.put("unionActivityShare.pct.900.1.100", new BigDecimal("23.45"));
            settings.put("unionActivityShare.public.fixture", "keep-public");
            settings.put("unionMembers", List.of(Map.of("clubId", 1, "shareValue", 10)));
            settings.put("promotionShareSectionPublic.fixture", "keep-public");
            settings.put("legacyWrite." + SAVE + ".102", Map.of("promotionSectionCalcActiveItems", List.of(row(1, "99"))));
            return JdbcClubService.copy(state, state.name(), state.status(), members,
                    state.templates(), state.tables(), state.invites(), state.records(),
                    state.ledger(), settings, state.applications(), extras,
                    state.groupings(), state.roomBans(), state.viewedRooms());
        });

        var ownerRead = read(dispatch, 100, 101, false);
        assertEquals(16, ownerRead.size());
        assertEquals(0, ownerRead.getFirst().get("beginValue"));
        assertEquals(1, ownerRead.getFirst().get("endValue"));
        assertEquals(-1, ownerRead.getLast().get("endValue"));
        assertEquals(false, ownerRead.get(11).get("configured"));
        assertEquals(ownerRead, read(dispatch, 101, 101, true));
        assertThrows(SecurityException.class, () -> read(dispatch, 102, 101, true));
        assertThrows(SecurityException.class, () -> read(dispatch, 100, 102, false));
        assertThrows(SecurityException.class, () -> read(dispatch, 200, 101, false));
        assertEquals(false, read(dispatch, 101, 102, false).getFirst().get("configured"));

        dispatch.dispatch(100L, "up-one", SAVE, save(101, List.of(row(12, "10.00"))));
        var confirmed = (Map<?, ?>) dispatch.dispatch(101L, "down-one", SAVE, save(102, List.of(row(12, "3.25"), row(1, "0"))));
        assertEquals(true, confirmed.get("saved"));
        assertEquals(1L, confirmed.get("clubId"));
        assertEquals(102L, confirmed.get("opPid"));
        assertEquals(Map.of("12", new BigDecimal("3.25")), confirmed.get("persistedBands"));
        assertEquals(List.of(1), confirmed.get("unchangedDefaultBands"));
        assertEquals(confirmed, dispatch.dispatch(101L, "down-one", SAVE, save(102, List.of(row(12, "3.25"), row(1, "0")))));
        assertThrows(IllegalArgumentException.class, () -> dispatch.dispatch(101, "down-one", SAVE,
                save(102, List.of(row(12, "4.00")))));
        var defaults = (Map<?, ?>) dispatch.dispatch(101L, "empty-default", SAVE, save(102, List.of(row(10, "0"))));
        assertEquals(false, defaults.get("saved"));
        assertEquals(Map.of(), defaults.get("persistedBands"));
        assertEquals(List.of(10), defaults.get("unchangedDefaultBands"));
        assertEquals(new BigDecimal("40.00"), read(dispatch, 101, 102, false).get(11).get("allowShareToValue"));
        assertEquals(new BigDecimal("3.25"), read(dispatch, 102, 102, true).get(11).get("shareToSelfValue"));
        assertEquals(false, read(dispatch, 102, 102, true).get(0).get("configured"));
        assertEquals(1, ((Number) clubs.get(1L).settings().get("promotionShareType.102")).intValue());
        assertFalse(clubs.get(2L).settings().containsKey("promotionShareSection.102"));
        assertFalse(clubs.get(1L).settings().containsKey("promotionShareSection.103"));
        var publicProjection = (JdbcClubService.State) ClubHttpRoutes.redactMembershipHistory(clubs.get(1L));
        assertFalse(publicProjection.settings().containsKey("promotionShareSection.101"));
        assertFalse(publicProjection.settings().containsKey("promotionShareSection.102"));
        assertFalse(publicProjection.settings().containsKey("unionActivityShare.pct.900.1.100"));
        assertEquals("keep-public", publicProjection.settings().get("unionActivityShare.public.fixture"));
        assertEquals("keep-public", publicProjection.settings().get("promotionShareSectionPublic.fixture"));
        assertEquals(List.of(Map.of("clubId", 1, "shareValue", 10)), publicProjection.settings().get("unionMembers"));
        assertTrue(publicProjection.settings().containsKey("promotionShareType.102"));
        assertTrue(clubs.get(1L).settings().containsKey("promotionShareSection.102"));
        assertTrue(clubs.get(1L).settings().containsKey("unionActivityShare.pct.900.1.100"));
        var kickReceipt = new ClubRoomKickCoordinator.Receipt(true, 7, clubs.get(1L));
        var publicKick = (ClubRoomKickCoordinator.Receipt) ClubHttpRoutes.redactMembershipHistory(kickReceipt);
        assertEquals(7L, publicKick.stateVersion());
        assertFalse(publicKick.club().settings().containsKey("promotionShareSection.102"));
        assertFalse(publicKick.club().settings().containsKey("unionActivityShare.pct.900.1.100"));
        assertEquals(publicProjection.settings(), publicKick.club().settings());

        var genericClub = (Map<?, ?>) dispatch.dispatch(101L, "generic-club", "club.CGetClubListById", Map.of("clubId", 1));
        assertFalse(genericClub.containsKey("settings"));
        assertFalse(json.writeValueAsString(genericClub).contains("3.25"));
        var unauthorizedInfo = (Map<?, ?>) dispatch.dispatch(100L, "indirect-info", "club.CClubPromotionShareInfo",
                Map.of("clubId", 1, "pid", 102));
        assertFalse(unauthorizedInfo.containsKey("promotionShareSectionItems"));
        var authorizedInfo = (Map<?, ?>) dispatch.dispatch(101L, "direct-info", "club.CClubPromotionShareInfo",
                Map.of("clubId", 1, "pid", 102));
        assertEquals(read(dispatch, 101, 102, false), authorizedInfo.get("promotionShareSectionItems"));

        var spoofedClub = new LinkedHashMap<>(save(102, List.of(row(12, "5.25")))); spoofedClub.put("clubId", 2);
        var spoofedPid = new LinkedHashMap<>(save(102, List.of(row(12, "5.25")))); spoofedPid.put("pid", 103);
        assertThrows(SecurityException.class, () -> dispatch.dispatch(101, "wrong-club", SAVE, spoofedClub));
        assertThrows(SecurityException.class, () -> dispatch.dispatch(101, "wrong-target", SAVE, spoofedPid));
        assertThrows(SecurityException.class, () -> dispatch.dispatch(102, "no-manager-right", SAVE, save(104, List.of(row(12, "5.25")))));
        assertThrows(SecurityException.class, () -> dispatch.dispatch(101, "not-captain", SAVE, save(105, List.of(row(12, "5.25")))));
        assertThrows(SecurityException.class, () -> dispatch.dispatch(101, "self-edit", SAVE, save(101, List.of(row(12, "5.25")))));

        assertThrows(IllegalArgumentException.class, () -> dispatch.dispatch(101, "excess", SAVE,
                save(102, List.of(row(13, "1.25"), row(12, "40.01")))));
        assertThrows(IllegalArgumentException.class, () -> dispatch.dispatch(101, "duplicate", SAVE,
                save(102, List.of(row(12, "1.25"), row(12, "2.01")))));
        assertThrows(IllegalArgumentException.class, () -> dispatch.dispatch(101, "precision", SAVE,
                save(102, List.of(row(12, "39.999")))));
        assertEquals(false, read(dispatch, 102, 102, true).get(12).get("configured"));
        assertEquals(new BigDecimal("3.25"), read(dispatch, 102, 102, true).get(11).get("shareToSelfValue"));

        clubs.update("fixture-demote-admin", 1L, state -> {
            var members = new LinkedHashMap<>(state.members()); members.put(101L, "MEMBER");
            return JdbcClubService.copy(state,state.status(),members,state.templates(),state.tables(),
                    state.invites(),state.records(),state.ledger());
        });
        assertThrows(SecurityException.class, () -> dispatch.dispatch(101, "down-one", SAVE,
                save(102, List.of(row(12, "3.25")))));
    }

    @Test void selfShareDispatchReadsOnlyTheAuthenticatedMemberAndNeverPersists() throws Exception {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:aoo_promotion_own_share_isolated;MODE=MySQL;DB_CLOSE_DELAY=-1");
        JdbcClubServiceIntegrationTest.schema(source);
        ObjectMapper json = new ObjectMapper().findAndRegisterModules();
        Clock clock = Clock.systemUTC();
        JdbcClubService clubs = new JdbcClubService(source, json, clock);
        ClubDispatchService dispatch = new ClubDispatchService(source, json, clock);
        clubs.create("create-own-test", 1L, 100L, "Own share fixture");
        clubs.create("create-outside-test", 2L, 200L, "Outside club");
        clubs.update("set-own-test-fixture", 1L, state -> {
            var settings = new LinkedHashMap<>(state.settings());
            settings.put("promotionShareType.100", 0);
            settings.put("promotionShareValue.100", new BigDecimal("17.50"));
            settings.put("promotionShareType.101", 1);
            settings.put("promotionShareValue.101", new BigDecimal("8.25"));
            settings.put("promotionShareType.102", 2);
            settings.put("promotionShareSection.102", Map.of("12", new BigDecimal("3.25")));
            return JdbcClubService.copy(state, state.name(), state.status(),
                    Map.of(100L, "OWNER", 101L, "MEMBER", 102L, "MEMBER"),
                    state.templates(), state.tables(), state.invites(), state.records(), state.ledger(),
                    settings, state.applications(), state.memberExtras(), state.groupings(),
                    state.roomBans(), state.viewedRooms());
        });
        var before = clubs.get(1L);
        final String self = "club.CClubMyCommission";
        // Even supplied target fields do not select another player's share.
        var owner = (Map<?, ?>) dispatch.dispatch(100L, "read-own-percentage", self,
                Map.of("clubId", 1, "pid", 101, "opPid", 101));
        assertEquals(100L, ((Map<?, ?>) owner.get("player")).get("pid"));
        assertEquals(owner, dispatch.dispatch(100L, "legacy-read-own", "club.CClubPromotionShareInfoSelf",
                Map.of("clubId", 1, "pid", 101)));
        assertEquals(0, new BigDecimal("17.5").compareTo((BigDecimal) owner.get("shareValue")));
        var member = (Map<?, ?>) dispatch.dispatch(101L, "read-own-fixed", self,
                Map.of("clubId", 1, "pid", 101));
        assertEquals(1, ((Number) member.get("shareType")).intValue());
        assertEquals(new BigDecimal("8.25"), member.get("shareFixedValue"));
        var interval = (Map<?, ?>) dispatch.dispatch(102L, "read-own-range", self, Map.of("clubId", 1));
        assertEquals(2, ((Number) interval.get("shareType")).intValue());
        assertEquals(new BigDecimal("3.25"), ((Map<?, ?>) ((List<?>) interval.get("promotionShareSectionItems")).get(11)).get("shareToSelfValue"));
        assertThrows(SecurityException.class, () -> dispatch.dispatch(200L, "read-foreign-club", self,
                Map.of("clubId", 1, "pid", 100)));
        assertThrows(SecurityException.class, () -> dispatch.dispatch(100L, "read-other-club", self,
                Map.of("clubId", 2, "pid", 200)));
        var after = clubs.get(1L);
        assertEquals(before, after, "every successful or denied read leaves the club unchanged");
        assertFalse(after.settings().keySet().stream().anyMatch(key -> key.startsWith("legacyWrite.")));
    }

    private static JdbcClubService.MemberExtraState promoted(long parent) {
        return new JdbcClubService.MemberExtraState("", true, parent, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 0);
    }

    private static Map<String, Object> save(long pid, List<Map<String, Object>> rows) {
        return Map.of("opClubId", 1, "opPid", pid, "promotionSectionCalcActiveItems", rows);
    }

    private static Map<String, Object> row(int id, String value) {
        return Map.of("unionSectionId", id, "beginValue", 100_000, "endValue", 100_001,
                "shareToSelfValue", new BigDecimal(value));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> read(ClubDispatchService dispatcher, long actor, long target, boolean self) {
        var response = (Map<?, ?>) dispatcher.dispatch(actor,"isolated-read",READ,
                Map.of("clubId", 1, "opClubId", 1, "opPid", target, "isShowSelf", self, "unionId", 0, "unionFlag", 0));
        return (List<Map<String,Object>>) response.get("promotionShareSectionItems");
    }
}
