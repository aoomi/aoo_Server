package com.aoo.bcg.club;

import com.fasterxml.jackson.databind.ObjectMapper;
import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.*;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;

/** Read-only report and end-of-day balance snapshots; never mutates Club wallets. */
public final class ClubDailyReport {
    static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final LocalTime CLOSE = LocalTime.of(23, 59, 59);
    private static final System.Logger LOG = System.getLogger(ClubDailyReport.class.getName());
    private final DataSource source;
    private final ObjectMapper json;
    private final Clock clock;
    private boolean started;

    public ClubDailyReport(DataSource source, ObjectMapper json, Clock clock) {
        this.source = source;
        this.json = json;
        this.clock = clock;
    }

    /** A single elected write per business day, even when multiple gateways are running. */
    public synchronized void start() {
        if (started) return;
        var timer = Executors.newSingleThreadScheduledExecutor(fn -> {
            var thread = new Thread(fn, "club-end-of-day-report");
            thread.setDaemon(true);
            return thread;
        });
        try {
            Runtime.getRuntime().addShutdownHook(new Thread(timer::shutdownNow, "club-end-of-day-report-shutdown"));
            schedule(timer);
            started = true;
        } catch (RuntimeException failure) {
            timer.shutdownNow();
            throw failure;
        }
    }

    private void schedule(ScheduledExecutorService timer) {
        Instant now = clock.instant();
        LocalDate day = now.atZone(ZONE).toLocalDate();
        Instant target = close(day);
        if (!now.isBefore(target.plusSeconds(1))) {
            day = day.plusDays(1);
            target = close(day);
        }
        LocalDate reportDay = day;
        timer.schedule(() -> {
            try { capture(reportDay); }
            catch (Exception e) { LOG.log(System.Logger.Level.WARNING, "Club daily close capture failed for " + reportDay, e); }
            // Do not spin or capture another observation for the same cut-off.
            timer.schedule(() -> schedule(timer), 1, TimeUnit.SECONDS);
        }, Math.max(0, Duration.between(now, target).toNanos()), TimeUnit.NANOSECONDS);
    }

    private static Instant close(LocalDate day) { return day.atTime(CLOSE).atZone(ZONE).toInstant(); }

    boolean capture(LocalDate day) throws Exception {
        Instant cutoff = close(day);
        if (!clock.instant().truncatedTo(ChronoUnit.SECONDS).equals(cutoff)) return false;
        try (Connection tx = source.getConnection()) {
            tx.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            tx.setAutoCommit(false);
            try (var scan = tx.prepareStatement("SELECT state_json FROM aoo_club_state");
                 var run = tx.prepareStatement("INSERT INTO aoo_club_report_close_run (report_day,captured_at) VALUES (?,?)");
                 var put = tx.prepareStatement("INSERT INTO aoo_club_report_close_balance (club_id,player_id,report_day,points) VALUES (?,?,?,?)")) {
                if (!clock.instant().truncatedTo(ChronoUnit.SECONDS).equals(cutoff)) return false;
                try (var rows = scan.executeQuery()) {
                    Instant observed = clock.instant();
                    if (!observed.truncatedTo(ChronoUnit.SECONDS).equals(cutoff)) return false;
                    run.setObject(1, day);
                    run.setTimestamp(2, Timestamp.from(observed));
                    try { run.executeUpdate(); }
                    catch (SQLIntegrityConstraintViolationException duplicate) { tx.rollback(); return false; }
                    int pending = 0;
                    while (rows.next()) {
                        var state = json.readValue(rows.getString(1), JdbcClubService.State.class);
                        if (!"ACTIVE".equals(state.status())) continue;
                        Map<Long,List<Long>> tree = children(state);
                        if (hasCycle(state, tree)) {
                            LOG.log(System.Logger.Level.WARNING, "Skipped daily balance for invalid hierarchy in club " + state.id());
                            continue;
                        }
                        for (long member : state.members().keySet()) {
                            BigDecimal total=balance(state,team(state, tree, member));
                            put.setLong(1, state.id());
                            put.setLong(2, member);
                            put.setObject(3, day);
                            put.setString(4, number(total));
                            put.addBatch();
                            if (++pending == 256) { put.executeBatch(); pending = 0; }
                        }
                    }
                    if (pending != 0) put.executeBatch();
                }
                tx.commit();
                return true;
            } finally { tx.rollback(); }
        }
    }

    private static BigDecimal balance(JdbcClubService.State state,Set<Long> members) {
        BigDecimal total=BigDecimal.ZERO;
        for(long member:members) {
            var extra=state.memberExtras().get(member);
            total=total.add(ClubDispatchService.walletCarry(state,member));
            if(extra!=null) total=total.add(orZero(extra.caseClubCent()));
        }
        return total;
    }

    Map<String,Object> read(JdbcClubService.State state, long actor, long target) {
        var tree = children(state);
        String role = state.members().get(actor);
        if (!state.members().containsKey(target) || role == null ||
                (target != actor && !Set.of("OWNER", "ADMIN", "MANAGER").contains(role)
                    && !(captain(state, actor) && team(state, tree, actor).contains(target))))
            throw new SecurityException("no permission to view this report");

        boolean showIncome = captain(state, target);
        LocalDate end = LocalDate.now(clock.withZone(ZONE));
        LocalDate start = end.minusDays(7);
        var byDay = new TreeMap<LocalDate, Map<String,Object>>(Comparator.reverseOrder());
        try (var c = source.getConnection();
             var q = c.prepareStatement("SELECT report_day,points FROM aoo_club_report_close_balance "
                     + "WHERE club_id=? AND player_id=? AND report_day>=? AND report_day<=?")) {
            q.setLong(1, state.id()); q.setLong(2, target);
            q.setObject(3, start); q.setObject(4, end);
            try (var rows = q.executeQuery()) {
                while (rows.next()) row(byDay, rows.getObject(1, LocalDate.class)).put("teamPoints", rows.getString(2));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("daily club report unavailable", e);
        }
        if (hasCycle(state,tree)) throw new IllegalStateException("成员上下级关系异常");
        var members=team(state,tree,target);
        row(byDay,end).put("teamPoints",number(balance(state,members)));
        var totals=new HashMap<LocalDate,ClubSettledReport.Total>();
        for (var seat:ClubSettledReport.read(source,state.id(),start,end)) {
            if (members.contains(seat.player())) totals.computeIfAbsent(seat.day(),k->new ClubSettledReport.Total()).accept(seat);
        }
        for(LocalDate day=start;!day.isAfter(end);day=day.plusDays(1)) {
            var total=totals.getOrDefault(day,new ClubSettledReport.Total());
            var line=row(byDay,day);
            line.put("setCount",total.rounds);
            line.put("table",total.tables);
            line.put("winner",total.wins);
            line.put("sportsPointConsume",number(total.points));
        }
        if (showIncome) {
            Map<LocalDate, BigDecimal> earnings = new HashMap<>(), baseEarnings = new HashMap<>();
            for (var entry : state.ledger()) {
                boolean base=PromotionBaseShare.REASON.equals(entry.reason());
                if (!members.contains(entry.playerId()) || (!base&&!"PROMOTION_SHARE".equals(entry.reason()))
                        || entry.createdAt() == null || entry.amount() == null) continue;
                LocalDate day = entry.createdAt().atZone(ZONE).toLocalDate();
                if (!day.isBefore(start) && !day.isAfter(end)) {
                    earnings.merge(day,entry.amount(),BigDecimal::add);
                    if(base)baseEarnings.merge(day,entry.amount(),BigDecimal::add);
                }
            }
            byDay.forEach((day,line)->{
                var total=earnings.getOrDefault(day,BigDecimal.ZERO);
                var base=baseEarnings.getOrDefault(day,BigDecimal.ZERO);
                line.put("roomFeeIncome",number(total));
                line.put("baseShareIncome",number(base));
                line.put("ordinaryShareIncome",number(total.subtract(base)));
            });
        }
        return Map.of("items", List.copyOf(byDay.values()), "showRoomFeeIncome", showIncome, "pageNumTotal", 1);
    }

    private static Map<String,Object> row(Map<LocalDate,Map<String,Object>> rows, LocalDate day) {
        return rows.computeIfAbsent(day, d -> new LinkedHashMap<>(Map.of("dateTime", d.toString())));
    }

    private static boolean captain(JdbcClubService.State state, long pid) {
        var extra = state.memberExtras().get(pid);
        return extra != null && extra.promotionManager();
    }

    private static Set<Long> team(JdbcClubService.State state, Map<Long,List<Long>> tree, long pid) {
        if (!captain(state, pid) && !"OWNER".equals(state.members().get(pid))) return Set.of(pid);
        var reached = new HashSet<Long>();
        var pending = new ArrayDeque<Long>();
        pending.add(pid);
        while (!pending.isEmpty()) {
            long id = pending.removeFirst();
            if (reached.add(id)) pending.addAll(tree.getOrDefault(id, List.of()));
        }
        return reached;
    }

    private static boolean hasCycle(JdbcClubService.State state, Map<Long,List<Long>> tree) {
        var children = new HashSet<Long>();
        tree.values().forEach(children::addAll);
        var reached = new HashSet<Long>();
        var pending = new ArrayDeque<Long>();
        for (long id : state.members().keySet()) if (!children.contains(id)) pending.add(id);
        while (!pending.isEmpty()) {
            long id = pending.removeFirst();
            if (!reached.add(id)) return true;
            pending.addAll(tree.getOrDefault(id, List.of()));
        }
        return reached.size() != state.members().size();
    }

    private static Map<Long,List<Long>> children(JdbcClubService.State state) {
        long owner = state.members().entrySet().stream().filter(e -> "OWNER".equals(e.getValue()))
                .mapToLong(Map.Entry::getKey).findFirst().orElse(0);
        var children = new HashMap<Long,List<Long>>();
        for (long pid : state.members().keySet()) {
            if (pid == owner) continue;
            var extra = state.memberExtras().get(pid);
            long parent = extra == null ? 0 : extra.upPlayerId();
            if (parent <= 0 || (parent == pid && captain(state, pid))) parent = owner;
            if (parent > 0 && state.members().containsKey(parent))
                children.computeIfAbsent(parent, ignored -> new ArrayList<>()).add(pid);
        }
        return children;
    }
    private static BigDecimal orZero(BigDecimal value) { return value == null ? BigDecimal.ZERO : value; }
    private static String number(BigDecimal value) { return value.stripTrailingZeros().toPlainString(); }
}
