package ww.jointdebuggingrobot.poker;

import ww.jointdebuggingrobot.RobotGameDriver;
import java.time.Clock;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import static ww.jointdebuggingrobot.poker.PokerRobotView.*;

/** 扯旋: decline or perform zero-cost actions in its own legal window, without betting escalation. */
public final class CxRobot implements RobotGameDriver {
    private static final String CODE="chengdu2999", VERSION="cx-v1.0.0", ROUTE="poker."+CODE+".";
    private final Clock clock;
    public CxRobot() { this(Clock.systemUTC()); }
    public CxRobot(Clock clock) { this.clock=Objects.requireNonNull(clock); }

    @Override public Optional<Action> next(Context context) {
        if (!owns(context,CODE,VERSION)) return Optional.empty();
        Map<String,Object> view=context.view();
        long round=exactLong(view.get("round"));
        if ("WAITING".equals(view.get("phase"))) {
            return round==0&&Boolean.TRUE.equals(view.get("manualFirstReady"))&&notReady(context) ? request(ROUTE+"ready_req",Map.of("ready",true)) : Optional.empty();
        }
        if (round<1) return Optional.empty();
        return switch (String.valueOf(view.get("phase"))) {
            case "BETTING" -> hasTurn(context) ? safeBet(view) : Optional.empty();
            case "SPLITTING" -> {
                long deadline=exactLong(seatValue(view.get("splitDeadlineEpochMillis"),context.seat()));
                var cards=ownCards(context,4);
                yield deadline<=clock.millis()||cards.isEmpty() ? Optional.empty()
                        : request(ROUTE+"split_req",Map.of("cards",cards));
            }
            default -> Optional.empty();
        };
    }

    private boolean hasTurn(Context context) {
        Map<String,Object> view=context.view();
        Map<?,?> cursor=object(view.get("operationDeadline"));
        return exactLong(view.get("currentSeat"))==context.seat()
                && exactLong(cursor.get("seatId"))==context.seat()
                && cursor.get("operationId") instanceof String token && !token.isBlank()
                && (Boolean.TRUE.equals(cursor.get("unlimited")) && exactLong(cursor.get("deadlineEpochMillis"))==0
                    || exactLong(cursor.get("deadlineEpochMillis"))>clock.millis());
    }

    private static Optional<Action> safeBet(Map<String,Object> view) {
        Object allowed=view.get("allowedBetActions");
        if (allowed(allowed,"FOLLOW") && exactLong(view.get("followAmount"))==0)
            return request(ROUTE+"bet_req",Map.of("action","FOLLOW","amount",0));
        if (allowed(allowed,"DROP")) return request(ROUTE+"bet_req",Map.of("action","DROP"));
        // REST can contribute held round points under some rules. A mandatory positive
        // first follow or an unknown action does not become authorization to risk them.
        return Optional.empty();
    }
}
