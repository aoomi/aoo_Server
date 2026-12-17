package com.aoo.bcg.telemetry;

import org.h2.jdbcx.JdbcDataSource;
import org.h2.tools.RunScript;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

final class JdbcRoundStartFactsTest {
    private static final Instant MIDNIGHT = Instant.parse("2026-12-12T16:00:00Z");
    private static final Instant CAPTURED = MIDNIGHT.minusSeconds(86400);
    private static final LocalDate DECEMBER_12 = LocalDate.parse("2026-12-12");
    private static final Set<Integer> PUBLISHED = Set.of(1001, 2001, 9, 2999);
    private final JdbcDataSource source = new JdbcDataSource();
    private final JdbcRoundStartFacts facts = new JdbcRoundStartFacts(source);

    @BeforeEach void schema() throws Exception {
        source.setURL("jdbc:h2:mem:rs" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        try (var connection = source.getConnection();
             Reader schema = new InputStreamReader(getClass().getResourceAsStream("/round-start-test-schema.sql"), StandardCharsets.UTF_8)) {
            RunScript.execute(connection, schema);
        }
    }

    @Test void exactRetryAfterDisconnectAndReopenKeepsSingleFact() throws Exception {
        var dealing = fact("A", 77, 1001, 1, CAPTURED.plusMillis(12), 10, 22);
        add(dealing);
        // A new connection and new store simulate recovery, using only persisted evidence.
        var restarted = new JdbcRoundStartFacts(source);
        try (var tx = source.getConnection()) {
            tx.setAutoCommit(false);
            assertEquals(JdbcRoundStartFacts.AppendResult.EXACT_RETRY, restarted.append(tx, dealing));
            tx.commit();
        }
        var day = read().getFirst();
        assertEquals(1L, day.roundStarts());
        assertEquals(2L, day.participatingAccounts());
        assertEquals(Map.of(1001, 1L), day.byGame());
    }

    @Test void differingRoomGameTimeOrRosterNeverOverwritesExistingProof() throws Exception {
        var first = fact("A", 7, 2001, 1, CAPTURED, 11, 22);
        add(first);
        for (var conflict : Set.of(
                fact("A", 8, 2001, 1, CAPTURED, 11, 22),
                fact("A", 7, 1001, 1, CAPTURED, 11, 22),
                fact("A", 7, 2001, 1, CAPTURED.plusMillis(1), 11, 22),
                fact("A", 7, 2001, 1, CAPTURED, 11, 23),
                new RoundStartFact("A", 7, 2001, 0, 1, CAPTURED, Optional.empty()))) {
            try (var tx = source.getConnection()) {
                tx.setAutoCommit(false);
                assertThrows(IllegalStateException.class, () -> facts.append(tx, conflict));
                assertEquals(JdbcRoundStartFacts.AppendResult.EXACT_RETRY, facts.append(tx, first));
                tx.commit();
            }
        }
        assertEquals(Map.of(2001, 1L), read().getFirst().byGame());
    }

    @Test void lostSnapshotTransactionDoesNotLeakFactOrPeople() throws Exception {
        var opening = fact("A", 77, 2001, 1, CAPTURED, 10, 22);
        try (var tx = source.getConnection()) {
            assertThrows(IllegalArgumentException.class, () -> facts.append(tx, opening));
            tx.setAutoCommit(false);
            assertEquals(JdbcRoundStartFacts.AppendResult.RECORDED, facts.append(tx, opening));
            tx.rollback();
        }
        assertEquals(0L, read().getFirst().roundStarts());
        assertEquals(0L, read().getFirst().participatingAccounts());
        add(opening);
        assertEquals(2L, read().getFirst().participatingAccounts());
    }

    @Test void overlappingRetriesFromTwoWritersDoNotForkTheRound() throws Exception {
        var opening = fact("shared", 77, 9, 1, CAPTURED, 11, 12);
        try (var owner = source.getConnection(); var pool = Executors.newSingleThreadExecutor()) {
            owner.setAutoCommit(false);
            assertEquals(JdbcRoundStartFacts.AppendResult.RECORDED, facts.append(owner, opening));
            var follower = pool.submit(() -> {
                try (var competing = source.getConnection()) {
                    competing.setAutoCommit(false);
                    var outcome = facts.append(competing, opening);
                    competing.commit();
                    return outcome;
                }
            });
            owner.commit();
            assertEquals(JdbcRoundStartFacts.AppendResult.EXACT_RETRY, follower.get(3, TimeUnit.SECONDS));
        }
        assertEquals(1L, read().getFirst().roundStarts());
    }

    @Test void shanghaiMidnightAndRepeatedParticipantsAreCountedByActualDay() throws Exception {
        add(fact("A", 7, 2001, 1, MIDNIGHT.minusMillis(1), 10, 22));
        add(fact("B", 8, 1001, 1, MIDNIGHT.minusSeconds(1), 10, 33));
        add(fact("A", 7, 2001, 2, MIDNIGHT, 10, 33));
        add(fact("C", 7, 9, 1, MIDNIGHT.plusMillis(1), 10, 44));
        add(fact("D", 9, 9, 1, MIDNIGHT.plusMillis(2), 55, 77)); // as-of lower precision boundary
        var history = facts.read(DECEMBER_12, 3, MIDNIGHT.plusMillis(2), PUBLISHED, coverage(CAPTURED, PUBLISHED));
        assertEquals(Map.of(1001, 1L, 2001, 1L), history.get(0).byGame());
        assertEquals(3L, history.get(0).participatingAccounts());
        assertEquals(Map.of(9, 1L, 2001, 1L), history.get(1).byGame());
        assertEquals(3L, history.get(1).participatingAccounts());
        assertNull(history.get(2).roundStarts());
        var exactlyMidnight = facts.read(DECEMBER_12, 2, MIDNIGHT, PUBLISHED, coverage(CAPTURED, PUBLISHED));
        assertEquals(2L, exactlyMidnight.get(0).roundStarts());
        assertEquals(0L, exactlyMidnight.get(1).roundStarts());
    }

    @Test void unknownParticipantsDoNotInvalidateKnownRoundStartsOrBecomeZero() throws Exception {
        add(new RoundStartFact("unknown", 5, 9, 0, 1, CAPTURED, Optional.empty()));
        add(fact("bots-only", 6, 2001, 1, MIDNIGHT)); // confirmed no human participants
        var days = read();
        assertEquals(1L, days.getFirst().roundStarts());
        assertNull(days.getFirst().participatingAccounts());
        assertEquals(0L, days.getLast().participatingAccounts());
        assertEquals(1L, days.getLast().roundStarts());
    }

    @Test void nativeCxScenesCanRestartRoundOneWithoutReusingItsIdentity() throws Exception {
        var first = new RoundStartFact("same-cx-room", 8, 2999, 0, 1, CAPTURED, Optional.of(Set.of(10L, 11L)));
        var second = new RoundStartFact("same-cx-room", 8, 2999, 1, 1, CAPTURED.plusSeconds(60), Optional.of(Set.of(10L, 13L)));
        add(first);
        add(second);
        try (var tx = source.getConnection()) {
            tx.setAutoCommit(false);
            assertEquals(JdbcRoundStartFacts.AppendResult.EXACT_RETRY, facts.append(tx, second));
            tx.commit();
        }
        assertEquals(Map.of(2999, 2L), read().getFirst().byGame());
        assertEquals(3L, read().getFirst().participatingAccounts());
    }

    @Test void outOfCatalogFactsFailClosedRatherThanSilentlyChangingTotals() throws Exception {
        add(fact("unknown-game", 12, 9999, 1, CAPTURED, 10, 11));
        assertThrows(IllegalStateException.class, this::read);
    }

    @Test void partialAndUnsetCoverageStayUnavailableEvenWithKnownEvents() throws Exception {
        add(fact("some-captured", 7, 1001, 1, CAPTURED.plusSeconds(123), 10, 11));
        for (var provenance : java.util.List.of(Optional.<JdbcRoundStartFacts.VerifiedCoverage>empty(),
                coverage(CAPTURED, Set.of(1001)), coverage(CAPTURED.plusSeconds(1), PUBLISHED))) {
            var day = facts.read(DECEMBER_12, 1, MIDNIGHT, PUBLISHED, provenance).getFirst();
            assertNull(day.roundStarts());
            assertNull(day.participatingAccounts());
            assertNull(day.byGame());
        }
    }

    private void add(RoundStartFact fact) throws Exception {
        try (var tx = source.getConnection()) {
            tx.setAutoCommit(false);
            assertEquals(JdbcRoundStartFacts.AppendResult.RECORDED, facts.append(tx, fact));
            tx.commit();
        }
    }
    private java.util.List<JdbcRoundStartFacts.Day> read() throws Exception {
        return facts.read(DECEMBER_12, 2, MIDNIGHT.plusSeconds(1), PUBLISHED, coverage(CAPTURED, PUBLISHED));
    }
    private static Optional<JdbcRoundStartFacts.VerifiedCoverage> coverage(Instant from, Set<Integer> ids) {
        return Optional.of(new JdbcRoundStartFacts.VerifiedCoverage(from, ids));
    }
    private static RoundStartFact fact(String instance, long room, int game, int round, Instant at, long... players) {
        return new RoundStartFact(instance, room, game, 0, round, at, Optional.of(java.util.Arrays.stream(players).boxed().collect(java.util.stream.Collectors.toUnmodifiableSet())));
    }
}
