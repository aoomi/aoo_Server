package com.aoo.bcg.club;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

class ClubAllianceActionIntegrationTest {
    @Test void unionOpenTableDisplayLimitChangesTheActualRoomProjection() throws Exception {
        JdbcDataSource source = new JdbcDataSource(); source.setURL("jdbc:h2:mem:union_room_limit;MODE=MySQL;DB_CLOSE_DELAY=-1");
        JdbcClubServiceIntegrationTest.schema(source);
        var mapper = new ObjectMapper().findAndRegisterModules(); var clock = Clock.systemUTC();
        var service = new JdbcClubService(source, mapper, clock); service.create("create", 83, 830, "Rooms");
        service.saveTemplate("template", 83, 830, "union-template", "联盟桌", "chengdu2001", "{}");
        for (int index = 1; index <= 6; index++) service.createTable("table-" + index, 83, 830, "room-" + index, "union-template");
        service.update("union-settings", 83, state -> { var settings = new LinkedHashMap<>(state.settings());
            settings.put("unionId", 900L); settings.put("unionSign", 900L); settings.put("unionOwnerClubId", 83L);
            state.templates().forEach(template -> settings.put("templateScope." + template.index(), "UNION:900"));
            settings.put("unionTableNum", 5L);
            return JdbcClubService.copy(state, state.name(), state.status(), state.members(), state.templates(), state.tables(),
                    state.invites(), state.records(), state.ledger(), settings, state.applications(), state.memberExtras(),
                    state.groupings(), state.roomBans(), state.viewedRooms()); });
        var dispatch = new ClubDispatchService(source, mapper, clock, () -> 3L);
        assertEquals(5, ((java.util.List<?>) dispatch.dispatch(830, "limited", "union.CUnionGetAllRoomMin",
                Map.of("clubId", 83, "unionId", 900))).size());
        dispatch.dispatch(830, "show-all", "union.CUnionSetConfig", Map.of(
                "clubId", 83, "name", "Rooms", "unionTotalScore", 2000, "outSports", 0, "tableNum", 0));
        assertEquals(6, ((java.util.List<?>) dispatch.dispatch(830, "all", "union.CUnionGetAllRoomMin",
                Map.of("clubId", 83, "unionId", 900))).size());
    }

    @Test void memberExamineRequiresManagerAndAppliesApprovedJoin() throws Exception {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:alliance_examine;MODE=MySQL;DB_CLOSE_DELAY=-1");
        JdbcClubServiceIntegrationTest.schema(source);
        var mapper = new ObjectMapper().findAndRegisterModules(); var clock = Clock.systemUTC();
        var service = new JdbcClubService(source, mapper, clock); service.create("create", 82, 820, "Audit");
        service.addInvitedMember("join", 82, 820, 821);
        service.update("application", 82, state -> JdbcClubService.copy(state, state.name(), state.status(), state.members(),
                state.templates(), state.tables(), state.invites(), state.records(), state.ledger(), state.settings(),
                java.util.List.of(new JdbcClubService.ApplicationState(822, "JOIN", "PENDING", clock.instant())),
                state.memberExtras(), state.groupings(), state.roomBans(), state.viewedRooms()));
        var dispatch = new ClubDispatchService(source, mapper, clock, () -> 2L);
        assertEquals(1, ((java.util.List<?>) dispatch.dispatch(820, "list", "union.CUnionMemberExamineList",
                Map.of("clubId", 82, "type", 0))).size());
        assertThrows(SecurityException.class, () -> dispatch.dispatch(821, "member-list", "union.CUnionMemberExamineList",
                Map.of("clubId", 82, "type", 0)));
        dispatch.dispatch(820, "approve", "union.CUnionMemberExamineOperate",
                Map.of("clubId", 82, "type", 0, "operate", 0, "opPid", 822));
        assertEquals("MEMBER", service.get(82).members().get(822L));
        assertTrue(((java.util.List<?>) dispatch.dispatch(820, "empty", "union.CUnionMemberExamineList",
                Map.of("clubId", 82, "type", 0))).isEmpty());
    }

    @Test void exitApprovalRejectsCarryOrBoxBalanceAndSameRequestCanRetryAfterSettlement() throws Exception {
        JdbcDataSource source = new JdbcDataSource(); source.setURL("jdbc:h2:mem:alliance_exit_balance;MODE=MySQL;DB_CLOSE_DELAY=-1");
        JdbcClubServiceIntegrationTest.schema(source);
        var mapper = new ObjectMapper().findAndRegisterModules(); var clock = Clock.systemUTC();
        var service = new JdbcClubService(source, mapper, clock); service.create("create", 84, 840, "Exit");
        service.addInvitedMember("join", 84, 840, 841);
        service.update("pending", 84, state -> { var extras = new LinkedHashMap<>(state.memberExtras());
            extras.put(841L, new JdbcClubService.MemberExtraState("", false, 0, BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO, 0));
            return JdbcClubService.copy(state, state.name(), state.status(), state.members(), state.templates(), state.tables(),
                    state.invites(), state.records(), state.ledger(), state.settings(),
                    java.util.List.of(new JdbcClubService.ApplicationState(841, "QUIT", "PENDING", clock.instant())), extras,
                    state.groupings(), state.roomBans(), state.viewedRooms()); });
        var dispatch = new ClubDispatchService(source, mapper, clock, () -> 4L);
        Map<String, Object> packet = Map.of("clubId", 84, "type", 2, "operate", 0, "opPid", 841);
        assertThrows(IllegalArgumentException.class, () -> dispatch.dispatch(840, "approve-exit", "union.CUnionMemberExamineOperate", packet));
        assertTrue(service.get(84).members().containsKey(841L));
        service.update("move-to-box", 84, state -> { var extras = new LinkedHashMap<>(state.memberExtras()); var old = extras.get(841L);
            extras.put(841L, new JdbcClubService.MemberExtraState(old.remarkName(), old.promotionManager(), old.upPlayerId(),
                    BigDecimal.ZERO, BigDecimal.ONE, old.warningPoint(), old.eliminatePoint()));
            return JdbcClubService.copy(state, state.name(), state.status(), state.members(), state.templates(), state.tables(),
                    state.invites(), state.records(), state.ledger(), state.settings(), state.applications(), extras,
                    state.groupings(), state.roomBans(), state.viewedRooms()); });
        assertThrows(IllegalArgumentException.class, () -> dispatch.dispatch(840, "approve-exit", "union.CUnionMemberExamineOperate", packet));
        assertTrue(service.get(84).members().containsKey(841L));
        service.update("settle", 84, state -> { var extras = new LinkedHashMap<>(state.memberExtras()); var old = extras.get(841L);
            extras.put(841L, new JdbcClubService.MemberExtraState(old.remarkName(), old.promotionManager(), old.upPlayerId(),
                    BigDecimal.ZERO, BigDecimal.ZERO, old.warningPoint(), old.eliminatePoint()));
            return JdbcClubService.copy(state, state.name(), state.status(), state.members(), state.templates(), state.tables(),
                    state.invites(), state.records(), state.ledger(), state.settings(), state.applications(), extras,
                    state.groupings(), state.roomBans(), state.viewedRooms()); });
        dispatch.dispatch(840, "approve-exit", "union.CUnionMemberExamineOperate", packet);
        assertFalse(service.get(84).members().containsKey(841L));
    }

    @Test void allianceSettingsGroupingWarningAndSafeBoxPersistAndEnforceRoles() throws Exception {
        JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:alliance_actions;MODE=MySQL;DB_CLOSE_DELAY=-1");
        JdbcClubServiceIntegrationTest.schema(source);
        var mapper = new ObjectMapper().findAndRegisterModules();
        var clock = Clock.systemUTC();
        var service = new JdbcClubService(source, mapper, clock);
        service.create("create", 81, 810, "Alliance");
        service.addInvitedMember("join", 81, 810, 811);
        service.update("seed-cent", 81, state -> {
            var extras = new LinkedHashMap<>(state.memberExtras());
            var old = extras.getOrDefault(810L, new JdbcClubService.MemberExtraState("", false, 0,
                    BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, 0));
            extras.put(810L, new JdbcClubService.MemberExtraState(old.remarkName(), old.promotionManager(), old.upPlayerId(),
                    new BigDecimal("1000"), BigDecimal.ZERO, old.warningPoint(), old.eliminatePoint()));
            return JdbcClubService.copy(state, state.name(), state.status(), state.members(), state.templates(), state.tables(),
                    state.invites(), state.records(), state.ledger(), state.settings(), state.applications(), extras,
                    state.groupings(), state.roomBans(), state.viewedRooms());
        });
        var dispatch = new ClubDispatchService(source, mapper, clock, () -> 1L);

        var defaults = (Map<?, ?>) dispatch.dispatch(810, "config-default", "union.CUnionGetConfig", Map.of("clubId", 81));
        assertEquals(500L, ((Number) defaults.get("unionDiamondsAttentionMinister")).longValue());
        assertEquals(200L, ((Number) defaults.get("unionDiamondsAttentionAll")).longValue());
        var changed = (Map<?, ?>) dispatch.dispatch(810, "diamonds", "union.CUnionChangeDimondsAttention",
                Map.of("clubId", 81, "unionDiamondsAttentionMinister", 700, "unionDiamondsAttentionAll", 300));
        assertEquals(700L, ((Number) changed.get("unionDiamondsAttentionMinister")).longValue());
        assertThrows(SecurityException.class, () -> dispatch.dispatch(811, "member-diamonds", "union.CUnionChangeDimondsAttention",
                Map.of("clubId", 81, "unionDiamondsAttentionMinister", 1, "unionDiamondsAttentionAll", 1)));
        var settings = (Map<?, ?>) dispatch.dispatch(810, "settings", "union.CUnionSetConfig", Map.of(
                "clubId", 81, "name", "Alliance", "unionTotalScore", 2000, "outSports", 0, "state", 1, "tableNum", 10));
        assertEquals(1L, ((Number) settings.get("state")).longValue());
        assertEquals(10L, ((Number) settings.get("tableNum")).longValue());

        var groups = (java.util.List<?>) dispatch.dispatch(810, "group", "union.CUnionGroupingAdd", Map.of("clubId", 81));
        long groupingId = ((Number) ((Map<?, ?>) groups.getFirst()).get("groupingId")).longValue();
        dispatch.dispatch(810, "group-add", "union.CUnionGroupingPidAdd", Map.of("clubId", 81, "groupingId", groupingId, "pid", 811));
        var members = (java.util.List<?>) dispatch.dispatch(810, "group-members", "union.CUnionGroupingMemberList",
                Map.of("clubId", 81, "groupingId", groupingId));
        assertTrue(members.stream().map(Map.class::cast).anyMatch(row -> Boolean.TRUE.equals(row.get("isBan"))));

        dispatch.dispatch(810, "personal-warning", "club.CClubPersonalClubCentWarningChange",
                Map.of("clubId", 81, "pid", 811, "value", 25, "warnStatus", 1));
        assertEquals(0, new BigDecimal("25").compareTo(service.get(81).memberExtras().get(811L).warningPoint()));
        dispatch.dispatch(810, "team-warning", "club.CClubCentWarningChange",
                Map.of("clubId", 81, "pid", 811, "value", 125, "warnStatus", 1));
        var promotion = (Map<?, ?>) dispatch.dispatch(810, "warning-read", "club.CClubPromotionLevelList",
                Map.of("clubId", 81, "pageNum", 1));
        var warned = ((java.util.List<?>) promotion.get("clubPromotionLevelItemList")).stream().map(Map.class::cast)
                .filter(row -> ((Number) row.get("pid")).longValue() == 811L).findFirst().orElseThrow();
        assertEquals(0, new BigDecimal("125").compareTo((BigDecimal) warned.get("clubCentWarning")));

        var box = (Map<?, ?>) dispatch.dispatch(810, "box-store", "club.CModifyClubRankCent", Map.of("clubId", 81, "cent", 250));
        assertEquals(0, new BigDecimal("750").compareTo((BigDecimal) box.get("carryCent")));
        assertEquals(0, new BigDecimal("250").compareTo((BigDecimal) box.get("bankCent")));
        var read = (Map<?, ?>) dispatch.dispatch(810, "box-read", "club.CGetClubRankCent", Map.of("clubId", 81));
        assertEquals(box.get("bankCent"), read.get("bankCent"));
        var records = (Map<?, ?>) dispatch.dispatch(810, "box-records", "club.CGetClubRankRecords", Map.of("clubId", 81));
        assertEquals(0, ((Number) records.get("result")).intValue());
        assertEquals(1, ((java.util.List<?>) records.get("records")).size());
        assertEquals(box, dispatch.dispatch(810, "box-store", "club.CModifyClubRankCent", Map.of("clubId", 81, "cent", 250)),
                "same request id is idempotent");
        assertThrows(IllegalArgumentException.class, () -> dispatch.dispatch(810, "fraction", "club.CModifyClubRankCent",
                Map.of("clubId", 81, "cent", "1.5")));
        assertThrows(IllegalArgumentException.class, () -> dispatch.dispatch(810, "overflow", "club.CModifyClubRankCent",
                Map.of("clubId", 81, "cent", "9007199254740992")));
        assertThrows(IllegalArgumentException.class, () -> dispatch.dispatch(810, "missing-club", "club.CGetClubRankCent", Map.of()));
    }
}
