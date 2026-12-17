package ww.jointdebuggingrobot.poker;

import ww.jointdebuggingrobot.RobotGameDriver;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** Read only the robot's own seat and typed control values from the filtered view. */
final class PokerRobotView {
    private PokerRobotView() {}

    static boolean owns(RobotGameDriver.Context context, String gameCode, String playVersion) {
        if (context == null || context.view() == null || context.seat() < 0
                || context.accountId() < 1 || context.stateVersion() < 0) return false;
        Map<String,Object> view = context.view();
        if (!gameCode.equals(view.get("gameCode")) || !playVersion.equals(view.get("playVersion"))
                || exactLong(view.get("stateVersion")) != context.stateVersion()) return false;
        if (Boolean.TRUE.equals(view.get("roomFinished")) || Boolean.TRUE.equals(view.get("matchFinished"))
                || Boolean.TRUE.equals(view.get("roomTerminal")) || Boolean.TRUE.equals(view.get("dissolved"))) return false;
        String statusKey = "quanguo2998".equals(gameCode) ? "viewerStatus" : "viewerRole";
        if (!"SEATED".equals(view.get(statusKey))) return false;
        if (!"quanguo2997".equals(gameCode) && exactLong(view.get("viewerSeat")) != context.seat()) return false;
        Object listed = seatValue(view.get("players"), context.seat());
        Object seatAccount = object(seatValue(view.get("seats"), context.seat())).get("playerId");
        if (listed != null && exactLong(listed) != context.accountId()) return false;
        if (seatAccount != null && exactLong(seatAccount) != context.accountId()) return false;
        return listed != null || seatAccount != null;
    }

    static Optional<RobotGameDriver.Action> request(String message, Map<String,Object> body) {
        return Optional.of(new RobotGameDriver.Action(message, body));
    }

    static boolean notReady(RobotGameDriver.Context context) {
        Object readiness = context.view().get("readySeats");
        return readiness instanceof Collection<?> seats
                && seats.stream().allMatch(PokerRobotView::isSeat)
                && !seats.stream().anyMatch(value -> exactLong(value) == context.seat());
    }

    static boolean includes(Object candidate, int value) {
        return candidate instanceof Collection<?> values
                && values.stream().allMatch(PokerRobotView::isSeat)
                && values.stream().anyMatch(item -> exactLong(item) == value);
    }

    static boolean allowed(Object candidate, String action) {
        return candidate instanceof Collection<?> values && values.stream().allMatch(String.class::isInstance)
                && values.contains(action);
    }

    static List<Integer> ownCards(RobotGameDriver.Context context, int expected) {
        Object raw = seatValue(context.view().get("hands"), context.seat());
        if (!(raw instanceof List<?> values) || values.size() != expected) return List.of();
        var cards = new ArrayList<Integer>(expected);
        for (Object value : values) {
            long card = exactLong(value);
            if (card <= 0 || card > Integer.MAX_VALUE) return List.of();
            cards.add((int) card);
        }
        return new HashSet<>(cards).size() == cards.size() ? List.copyOf(cards) : List.of();
    }

    static Map<?,?> object(Object value) { return value instanceof Map<?,?> map ? map : Map.of(); }

    static Object seatValue(Object value, int seat) {
        Map<?,?> seats = object(value);
        return seats.containsKey(seat) ? seats.get(seat) : seats.get(String.valueOf(seat));
    }

    static long exactLong(Object value) {
        if (value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte)
            return ((Number) value).longValue();
        return Long.MIN_VALUE;
    }

    private static boolean isSeat(Object value) {
        long seat = exactLong(value);
        return seat >= 0 && seat <= Integer.MAX_VALUE;
    }
}
