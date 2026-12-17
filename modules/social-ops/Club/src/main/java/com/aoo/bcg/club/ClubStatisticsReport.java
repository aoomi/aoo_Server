package com.aoo.bcg.club;

import com.aoo.bcg.club.JdbcClubMatchStatsRepository.Match;
import com.aoo.bcg.club.JdbcClubMatchStatsRepository.MatchQuery;
import com.aoo.bcg.club.JdbcClubMatchStatsRepository.MemberStats;
import com.aoo.bcg.club.JdbcClubMatchStatsRepository.Page;
import com.aoo.bcg.club.JdbcClubMatchStatsRepository.Player;
import com.aoo.bcg.club.JdbcClubMatchStatsRepository.Scope;
import com.aoo.bcg.club.JdbcClubMatchStatsRepository.Sort;
import com.aoo.bcg.club.JdbcClubMatchStatsRepository.StatsQuery;
import com.aoo.bcg.club.JdbcClubMatchStatsRepository.Totals;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Function;
import javax.sql.DataSource;

/** Authenticated club-dispatch projection; not a room/replay capability. */
final class ClubStatisticsReport {
    private static final Set<String> FIELDS = Set.of(
            "clubId", "unionId", "view", "date", "page", "displayId", "roomId", "searchId", "sort");
    private final JdbcClubMatchStatsRepository reports;

    ClubStatisticsReport(DataSource source) {
        reports = new JdbcClubMatchStatsRepository(source);
    }

    Object query(long actor, Map<String, Object> input, BiConsumer<Long, Long> unionOwnerPermission) {
        if (actor <= 0) throw new SecurityException("无权查看战绩");
        if (!FIELDS.containsAll(input.keySet())) throw invalid();
        long clubId = positive(input.get("clubId"), Long.MAX_VALUE);
        LocalDate date = date(input.get("date"));
        int page = input.containsKey("page") ? (int) positive(input.get("page"), Integer.MAX_VALUE) : 1;
        String view = input.get("view") instanceof String text ? text : "";
        if ("alliance".equals(view)) {
            long unionId = positive(input.get("unionId"), Long.MAX_VALUE);
            if (input.containsKey("displayId") || input.containsKey("roomId")
                    || input.containsKey("searchId") || input.containsKey("sort")) throw invalid();
            try {
                reports.requireClubReportPermission(actor, clubId);
                unionOwnerPermission.accept(clubId, unionId);
            } catch (SQLException failure) {
                throw new IllegalStateException("战绩暂时无法查询，请稍后重试", failure);
            }
            return new Response<>("UNAVAILABLE", date.toString(), page, JdbcClubMatchStatsRepository.PAGE_SIZE,
                    null, false, List.of(), null, "ALLIANCE_REPORT_FACTS_UNAVAILABLE");
        }
        if (input.containsKey("unionId")) throw invalid(); // no cross-circle expansion on either report
        String displayId = identifier(input, "displayId");
        String searchId = identifier(input, "searchId");
        Long roomId = input.containsKey("roomId") ? positive(input.get("roomId"), 999_999) : null;
        if (roomId != null && roomId < 100_000) throw invalid();
        Scope scope = Scope.club(clubId);
        try {
            return switch (view) {
                case "matches" -> {
                    if (input.containsKey("sort") || searchId != null && (displayId != null || roomId != null))
                        throw invalid();
                    yield ready(reports.matches(actor, scope, new MatchQuery(date, page, displayId, roomId, searchId)),
                            ClubStatisticsReport::match);
                }
                case "members" -> {
                    if (searchId != null) throw invalid();
                    Sort sort = input.containsKey("sort") ? sort(input.get("sort")) : null;
                    yield ready(reports.stats(actor, scope, new StatsQuery(date, page, displayId, roomId, sort)),
                            ClubStatisticsReport::member);
                }
                default -> throw invalid();
            };
        } catch (SQLException failure) {
            throw new IllegalStateException("战绩暂时无法查询，请稍后重试", failure);
        }
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("战绩查询条件无效");
    }

    private static LocalDate date(Object input) {
        if (!(input instanceof String text) || !text.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"))
            throw invalid();
        try {
            LocalDate day = LocalDate.parse(text);
            if (day.getYear() < 2000 || day.getYear() > 9998) throw invalid();
            return day;
        } catch (DateTimeParseException failure) {
            throw invalid();
        }
    }

    private static long positive(Object value, long max) {
        if (!(value instanceof Number || value instanceof String) || !value.toString().matches("[1-9][0-9]{0,18}"))
            throw invalid();
        try {
            long accepted = Long.parseLong(value.toString());
            if (accepted > max) throw invalid();
            return accepted;
        } catch (NumberFormatException failure) {
            throw invalid();
        }
    }

    private static String identifier(Map<String, Object> input, String field) {
        if (!input.containsKey(field)) return null;
        if (!(input.get(field) instanceof String text) || !text.matches("[0-9]{1,20}"))
            throw invalid();
        return text;
    }

    private static Sort sort(Object value) {
        if (!(value instanceof String word)) throw invalid();
        try {
            return Sort.valueOf(word);
        } catch (IllegalArgumentException failure) {
            throw invalid();
        }
    }

    private static <T,U> Response<U> ready(Page<T> page, Function<T,U> transform) {
        Totals t = page.totals();
        var totals = new TotalsOut(decimal(t.totalScore()), t.bigWinners(), t.activePlayers(), t.distinctMatches(),
                t.participations(), t.memberRows());
        return new Response<>("READY", page.date(), page.page(), page.pageSize(), page.totalRows(), page.hasMore(),
                page.items().stream().map(transform).toList(), totals, null);
    }

    private static MatchOut match(Match m) {
        return new MatchOut(m.roomId(), m.clubId(), m.gameId(), m.playVersion(), m.playedAt(), m.settledRounds(),
                m.endType(), m.endReason(), m.seats().stream().map(s -> new SeatOut(
                        s.player(), s.seatNo(), decimal(s.score()), s.bigWinner())).toList());
    }

    private static MemberOut member(MemberStats m) {
        return new MemberOut(m.clubId(), m.player(), decimal(m.totalScore()), m.bigWinners(), m.matches());
    }

    private static String decimal(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    record Response<T>(String availability, String date, int page, int pageSize, Long totalRows, boolean hasMore,
                       List<T> items, TotalsOut totals, String reasonCode) {}
    record SeatOut(Player player, Integer seatNo, String score, boolean bigWinner) {}
    record MatchOut(long roomId, long clubId, long gameId, String playVersion, String playedAt, int settledRounds,
                    String endType, String endReason, List<SeatOut> seats) {}
    record MemberOut(long clubId, Player player, String totalScore, long bigWinners, long matches) {}
    record TotalsOut(String totalScore, long bigWinners, long activePlayers, long distinctMatches,
                     long participations, long memberRows) {}
}
