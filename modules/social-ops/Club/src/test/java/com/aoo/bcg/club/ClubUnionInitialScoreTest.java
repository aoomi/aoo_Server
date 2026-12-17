package com.aoo.bcg.club;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

final class ClubUnionInitialScoreTest {
    @Test void sendingExplicitNewDefaultWorksOnTheOriginalGatewayAndLeavesOldUnionUnchanged() throws Exception {
        var f = new Fixture();
        f.newClub(74, 740);
        f.request(740, "legacy-explicit-74", "union.CUnionCreate", Map.of(
                "clubId", 74, "unionName", "Old union", "unionTotalScore", 2000, "outSports", 71));
        var previousRecord = f.clubs.get(74);
        var previousSettings = f.config(74, 740);

        f.newClub(75, 750);
        var packet = Map.<String,Object>of("clubId", 75, "unionName", "New union", "unionTotalScore", 20_000_000,
                "outSports", 0);
        var created = f.request(750, "explicit-default-75", "union.CUnionCreate", packet);
        assertEquals(20_000_000L, value(created, "unionTotalScore"));
        assertEquals(20_000_000L, value(f.config(75, 750), "unionTotalScore"));
        assertEquals(20_000_000L, value(f.clubs.get(75).settings(), "unionTotalScore"));
        assertEquals(created, f.request(750, "explicit-default-75", "union.CUnionCreate", packet));
        assertEquals(previousSettings, f.config(74, 740));
        assertEquals(previousRecord, f.clubs.get(74));
    }

    @Test void newUnionPersistsTwentyMillionAndFirstSettingsReadAndSaveUseThatValue() throws Exception {
        var f = new Fixture();
        f.newClub(71, 710);
        var form = Map.<String,Object>of("clubId", 71, "unionName", "New synthetic union");
        var created = f.request(710, "new-default-71", "union.CUnionCreate", form);
        assertEquals(20_000_000L, value(created, "unionTotalScore"));
        assertEquals(created, f.request(710, "new-default-71", "union.CUnionCreate", form));

        var readBack = f.config(71, 710);
        assertEquals(20_000_000L, value(readBack, "unionTotalScore"));
        assertEquals(20_000_000L, value(f.clubs.get(71).settings(), "unionTotalScore"));
        assertEquals(500L, value(readBack, "unionDiamondsAttentionMinister"));
        assertEquals(200L, value(readBack, "unionDiamondsAttentionAll"));
        assertEquals(0L, value(readBack, "outSports"));

        var saved = f.request(710, "save-default-71", "union.CUnionSetConfig", Map.of(
                "clubId", 71, "name", created.get("name"), "unionTotalScore", "20000000", "outSports", 0));
        assertEquals(20_000_000L, value(saved, "unionTotalScore"));
        assertEquals(20_000_000L, value(f.config(71, 710), "unionTotalScore"));
    }

    @Test void previousExplicitAndMissingScoresAreNeverRetroactivelyDefaulted() throws Exception {
        var f = new Fixture();
        for (int amount : new int[]{2_000, 42_000, 35_000}) {
            int club = amount / 100;
            long actor = club * 10L;
            f.newClub(club, actor);
            var old = f.request(actor, "legacy-union-" + club, "union.CUnionCreate",
                    Map.of("clubId", club, "unionName", "Previous synthetic union", "unionTotalScore", amount));
            assertEquals(amount, value(old, "unionTotalScore"));
        }
        f.clubs.update("simulate-historical-missing-score", 350, current -> {
            var saved = new LinkedHashMap<>(current.settings());
            saved.remove("unionTotalScore");
            return JdbcClubService.copy(current, current.name(), current.status(), current.members(), current.templates(),
                    current.tables(), current.invites(), current.records(), current.ledger(), saved,
                    current.applications(), current.memberExtras(), current.groupings(), current.roomBans(), current.viewedRooms());
        });
        var oldWithMissingScore = f.clubs.get(350);

        f.newClub(78, 780);
        f.request(780, "another-new-default", "union.CUnionCreate", Map.of("clubId", 78, "unionName", "New union"));
        assertEquals(2_000L, value(f.config(20, 200), "unionTotalScore"));
        assertEquals(42_000L, value(f.config(420, 4200), "unionTotalScore"));
        assertEquals(2_000L, value(f.config(350, 3500), "unionTotalScore"), "unchanged legacy read fallback");
        assertEquals(oldWithMissingScore, f.clubs.get(350), "reading must not backfill old rows");
        assertFalse(f.clubs.get(350).settings().containsKey("unionTotalScore"));
    }

    @Test void missingScoreDoesNotChangeOwnerPermissionOrRelaxOtherScoreValidation() throws Exception {
        var f = new Fixture();
        f.newClub(77, 770);
        f.clubs.addInvitedMember("fixture-member-771", 77, 770, 771);
        var base = Map.<String,Object>of("clubId", 77, "unionName", "Not allowed yet");
        assertThrows(SecurityException.class, () -> f.request(771, "unauthorized-77", "union.CUnionCreate", base));
        var invalidScore = new LinkedHashMap<>(base);
        invalidScore.put("unionTotalScore", "20000000.1");
        assertThrows(IllegalArgumentException.class, () -> f.request(770, "invalid-score-77", "union.CUnionCreate", invalidScore));
        var outSportsAboveTotal = new LinkedHashMap<>(base);
        outSportsAboveTotal.put("outSports", 20_000_001);
        assertThrows(IllegalArgumentException.class, () -> f.request(770, "invalid-cutoff-77", "union.CUnionCreate", outSportsAboveTotal));
        assertFalse(f.clubs.get(77).settings().containsKey("unionTotalScore"));
    }

    private static long value(Map<?,?> row, String key) { return ((Number) row.get(key)).longValue(); }

    private static final class Fixture {
        final JdbcDataSource source = new JdbcDataSource();
        final JdbcClubService clubs;
        final ClubDispatchService dispatch;
        private final AtomicLong requests = new AtomicLong();
        Fixture() throws Exception {
            source.setURL("jdbc:h2:mem:union_initial_score_" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
            JdbcClubServiceIntegrationTest.schema(source);
            var mapper = new ObjectMapper().findAndRegisterModules();
            var clock = Clock.systemUTC();
            clubs = new JdbcClubService(source, mapper, clock);
            dispatch = new ClubDispatchService(source, mapper, clock, new AtomicLong(12_000)::incrementAndGet);
        }
        void newClub(long club, long actor) { clubs.create("fixture-club-" + club, club, actor, "Synthetic club"); }
        Map<?,?> request(long actor, String key, String action, Map<String,Object> payload) {
            return (Map<?,?>) dispatch.dispatch(actor, key, action, payload);
        }
        Map<?,?> config(long club, long actor) {
            return request(actor, "read-settings-" + requests.incrementAndGet(), "union.CUnionGetConfig",
                    Map.of("clubId", club));
        }
    }
}
