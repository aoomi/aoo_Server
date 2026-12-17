package com.aoo.bcg.telemetry;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * Transaction-scoped journal and bounded reporting projection for actual deals.
 * This module does not subscribe to client traffic, start a room, commit a caller's
 * transaction, or mark a published family as covered merely because its schema exists.
 */
public final class JdbcRoundStartFacts {
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final int QUERY_TIMEOUT_SECONDS = 3;

    public enum AppendResult { RECORDED, EXACT_RETRY }

    /** Explicit all-provider instrumentation boundary; never derive this from the oldest row. */
    public record VerifiedCoverage(Instant since, Set<Integer> gameIds) {
        public VerifiedCoverage {
            Objects.requireNonNull(since);
            gameIds = Set.copyOf(gameIds);
            if (gameIds.isEmpty() || gameIds.stream().anyMatch(id -> id <= 0))
                throw new IllegalArgumentException("published coverage is required");
        }
    }

    /** participatingAccounts means dealt real participants, not all authenticated daily activity. */
    public record Day(LocalDate date, Long roundStarts, Long participatingAccounts, Map<Integer, Long> byGame) {
        public Day {
            Objects.requireNonNull(date);
            if (byGame != null) byGame = Map.copyOf(byGame);
        }
    }

    private final DataSource source;
    public JdbcRoundStartFacts(DataSource source) { this.source = Objects.requireNonNull(source); }

    /**
     * The authority caller must already hold its room/revision fence. Rolling
     * back its snapshot also rolls back this event and the attached roster.
     */
    public AppendResult append(Connection transaction, RoundStartFact fact) throws SQLException {
        Objects.requireNonNull(transaction);
        Objects.requireNonNull(fact);
        if (transaction.getAutoCommit()) throw new IllegalArgumentException("caller transaction required");
        var point = transaction.setSavepoint();
        try {
            try (var parent = transaction.prepareStatement("""
                    INSERT INTO aoo_round_started
                      (room_instance_id,series_ordinal,round_no,room_id,game_id,started_millis,people_known)
                    VALUES (?,?,?,?,?,?,?)
                    """)) {
                key(parent, fact);
                parent.setLong(4, fact.roomId());
                parent.setInt(5, fact.gameId());
                parent.setLong(6, fact.startedAt().toEpochMilli());
                parent.setBoolean(7, fact.playerAccounts().isPresent());
                try {
                    parent.executeUpdate();
                } catch (SQLException constraint) {
                    if (!isDuplicateKey(constraint)) throw constraint;
                    transaction.rollback(point);
                    if (!matchesExisting(transaction, fact))
                        throw new IllegalStateException("conflicting round start retry", constraint);
                    return AppendResult.EXACT_RETRY;
                }
            }
            if (fact.playerAccounts().isPresent() && !fact.playerAccounts().orElseThrow().isEmpty()) {
                try (var roster = transaction.prepareStatement("""
                        INSERT INTO aoo_round_start_player(room_instance_id,series_ordinal,round_no,player_id) VALUES(?,?,?,?)
                        """)) {
                    key(roster, fact);
                    for (long player : fact.playerAccounts().orElseThrow()) {
                        roster.setLong(4, player);
                        roster.addBatch();
                    }
                    roster.executeBatch();
                }
            }
            return AppendResult.RECORDED;
        } catch (SQLException | RuntimeException failure) {
            transaction.rollback(point);
            throw failure;
        } finally {
            transaction.releaseSavepoint(point);
        }
    }

    public List<Day> read(LocalDate firstDay, int days, Instant snapshotAt, Set<Integer> publishedGameIds,
                          Optional<VerifiedCoverage> coverage) throws SQLException {
        Objects.requireNonNull(firstDay);
        Objects.requireNonNull(snapshotAt);
        Set<Integer> expectedGames = Set.copyOf(publishedGameIds);
        Objects.requireNonNull(coverage);
        if (days < 1 || days > 31 || expectedGames.isEmpty() || expectedGames.stream().anyMatch(id -> id <= 0))
            throw new IllegalArgumentException("a bounded published reporting window is required");

        var known = coverage.filter(value -> value.gameIds().equals(expectedGames)).orElse(null);
        if (known == null) return firstDay.datesUntil(firstDay.plusDays(days)).map(JdbcRoundStartFacts::unknown).toList();
        try (Connection db = source.getConnection()) {
            db.setReadOnly(true);
            db.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            db.setAutoCommit(false);
            try {
                var result = new ArrayList<Day>(days);
                for (int offset = 0; offset < days; offset++) {
                    LocalDate day = firstDay.plusDays(offset);
                    Instant floor = day.atStartOfDay(SHANGHAI).toInstant();
                    Instant ceiling = day.plusDays(1).atStartOfDay(SHANGHAI).toInstant();
                    // At exactly midnight the new window is valid but empty;
                    // no event from the next day can spill into the old one.
                    if (floor.isBefore(known.since()) || floor.isAfter(snapshotAt)) {
                        result.add(unknown(day));
                    } else {
                        Instant upper = snapshotAt.isBefore(ceiling) ? snapshotAt : ceiling;
                        result.add(queryDay(db, day, floor, upper, expectedGames));
                    }
                }
                db.commit();
                return List.copyOf(result);
            } catch (SQLException | RuntimeException failure) {
                db.rollback();
                throw failure;
            }
        }
    }

    private static Day queryDay(Connection db, LocalDate day, Instant floor, Instant upper, Set<Integer> expected) throws SQLException {
        var byGame = new TreeMap<Integer, Long>();
        long total = 0;
        boolean allPeopleKnown = true;
        try (var query = db.prepareStatement("""
                SELECT game_id, COUNT(*), SUM(CASE WHEN people_known THEN 0 ELSE 1 END)
                FROM aoo_round_started WHERE started_millis >= ? AND started_millis < ? GROUP BY game_id
                """)) {
            window(query, floor, upper);
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    int gameId = rows.getInt(1);
                    if (!expected.contains(gameId)) throw new IllegalStateException("unverified round start game identity");
                    long count = rows.getLong(2);
                    total = Math.addExact(total, count);
                    byGame.put(gameId, count);
                    allPeopleKnown &= rows.getLong(3) == 0;
                }
            }
        }
        Long uniquePlayers = null;
        if (allPeopleKnown) {
            try (var query = db.prepareStatement("""
                    SELECT COUNT(DISTINCT p.player_id)
                      FROM aoo_round_started e JOIN aoo_round_start_player p
                      ON p.room_instance_id=e.room_instance_id AND p.series_ordinal=e.series_ordinal AND p.round_no=e.round_no
                     WHERE e.started_millis >= ? AND e.started_millis < ?
                    """)) {
                window(query, floor, upper);
                try (var rows = query.executeQuery()) {
                    if (!rows.next()) throw new SQLException("round start participant count was unavailable");
                    uniquePlayers = rows.getLong(1);
                }
            }
        }
        return new Day(day, total, uniquePlayers, byGame);
    }

    private static Day unknown(LocalDate day) { return new Day(day, null, null, null); }

    private static void window(PreparedStatement statement, Instant floor, Instant upper) throws SQLException {
        statement.setQueryTimeout(QUERY_TIMEOUT_SECONDS);
        statement.setLong(1, floor.toEpochMilli());
        statement.setLong(2, upper.toEpochMilli());
    }

    private static void key(PreparedStatement statement, RoundStartFact fact) throws SQLException {
        statement.setString(1, fact.roomInstanceId());
        statement.setLong(2, fact.seriesOrdinal());
        statement.setInt(3, fact.roundNo());
    }

    private static boolean isDuplicateKey(SQLException problem) {
        return "23505".equals(problem.getSQLState()) || ("23000".equals(problem.getSQLState()) && problem.getErrorCode() == 1062);
    }

    private static boolean matchesExisting(Connection db, RoundStartFact fact) throws SQLException {
        try (var record = db.prepareStatement("""
                SELECT room_instance_id,room_id,game_id,started_millis,people_known FROM aoo_round_started
                 WHERE room_instance_id=? AND series_ordinal=? AND round_no=? FOR UPDATE
                """)) {
            key(record, fact);
            try (var row = record.executeQuery()) {
                if (!row.next() || !fact.roomInstanceId().equals(row.getString(1)) || row.getLong(2) != fact.roomId()
                        || row.getInt(3) != fact.gameId() || row.getLong(4) != fact.startedAt().toEpochMilli()
                        || row.getBoolean(5) != fact.playerAccounts().isPresent()) return false;
            }
        }
        try (var roster = db.prepareStatement("""
                SELECT player_id FROM aoo_round_start_player
                 WHERE room_instance_id=? AND series_ordinal=? AND round_no=? FOR UPDATE
                """)) {
            key(roster, fact);
            var accounts = new HashSet<Long>();
            try (var rows = roster.executeQuery()) {
                while (rows.next()) accounts.add(rows.getLong(1));
            }
            return accounts.equals(fact.playerAccounts().orElse(Set.of()));
        }
    }
}
