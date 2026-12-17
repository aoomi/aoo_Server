package ww.jointdebuggingrobot;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Objects;
import java.util.Set;

/** Admission rules for an explicitly enabled, identified club robot session.
 *  Ordinary rooms, unverified policies and unauthorized releases fail closed.
 *  This value object contains no member, card, payment or transport data.
 */
public final class ClubRobotPolicy {
    private ClubRobotPolicy() {}

    public enum Admission {
        ALLOWED, DISABLED, NOT_CLUB_ROBOT_ROOM, CONFIG_MISMATCH, OUTSIDE_WINDOW, TABLE_LIMIT,
        ROOM_INELIGIBLE, ROBOT_NOT_ON_ROSTER
    }

    public record Window(ZoneId zone, LocalTime begins, LocalTime ends) {
        public Window {
            Objects.requireNonNull(zone); Objects.requireNonNull(begins); Objects.requireNonNull(ends);
            if (begins.equals(ends)) throw new IllegalArgumentException("ambiguous opening window");
        }
        boolean contains(Instant now) {
            var time = Objects.requireNonNull(now).atZone(zone).toLocalTime();
            if (begins.isBefore(ends)) return !time.isBefore(begins) && time.isBefore(ends);
            return !time.isBefore(begins) || time.isBefore(ends);
        }
    }

    public record Spec(boolean enabled, long clubId, int gameId, BigDecimal baseScore, Window window,
                       int maxActiveTables, Set<Long> roster) {
        public Spec {
            if (clubId < 1 || gameId < 1 || baseScore == null || baseScore.signum() <= 0
                    || maxActiveTables < 1 || maxActiveTables > 200)
                throw new IllegalArgumentException("invalid club robot policy");
            Objects.requireNonNull(window);
            roster = Set.copyOf(roster);
            if (roster.isEmpty() || roster.size() > 4096 || roster.stream().anyMatch(id -> id <= 0))
                throw new IllegalArgumentException("invalid robot roster");
        }
    }

    public record Room(long clubId, int gameId, BigDecimal baseScore, boolean explicitlyOptedIn,
                       boolean robotsVisible, boolean started, boolean terminal, int activeRobotTables,
                       boolean alreadyCounted, int vacantSeats) {
        public Room {
            if (activeRobotTables < 0 || vacantSeats < 0 || baseScore == null)
                throw new IllegalArgumentException("invalid public room counters");
        }
    }

    public static Admission admit(Spec spec, Room room, long robotId, Instant now) {
        if (spec == null || !spec.enabled()) return Admission.DISABLED;
        if (room == null || !room.explicitlyOptedIn() || !room.robotsVisible() || room.clubId() < 1)
            return Admission.NOT_CLUB_ROBOT_ROOM;
        if (room.clubId() != spec.clubId() || room.gameId() != spec.gameId()
                || room.baseScore().compareTo(spec.baseScore()) != 0)
            return Admission.CONFIG_MISMATCH;
        if (room.started() || room.terminal() || room.vacantSeats() == 0) return Admission.ROOM_INELIGIBLE;
        if (!spec.window().contains(now)) return Admission.OUTSIDE_WINDOW;
        if (!room.alreadyCounted() && room.activeRobotTables() >= spec.maxActiveTables()) return Admission.TABLE_LIMIT;
        return spec.roster().contains(robotId) ? Admission.ALLOWED : Admission.ROBOT_NOT_ON_ROSTER;
    }
}
