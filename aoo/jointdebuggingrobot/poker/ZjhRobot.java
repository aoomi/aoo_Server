package ww.jointdebuggingrobot.poker;

import ww.jointdebuggingrobot.RobotGameDriver;
import java.time.Clock;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import static ww.jointdebuggingrobot.poker.PokerRobotView.*;

/** 炸金花: only a version-fenced decline on the bot's own authoritative turn. */
public final class ZjhRobot implements RobotGameDriver {
    private static final String CODE="quanguo2997", VERSION="zjh-v1.0.0", ROUTE="poker."+CODE+".";
    private final Clock clock;
    public ZjhRobot() { this(Clock.systemUTC()); }
    public ZjhRobot(Clock clock) { this.clock=Objects.requireNonNull(clock); }

    @Override public Optional<Action> next(Context context) {
        if (!owns(context,CODE,VERSION)) return Optional.empty();
        Map<String,Object> view=context.view();
        long round=exactLong(view.get("roundNo"));
        if ("WAITING".equals(view.get("state"))) {
            return round==0&&notReady(context) ? dispatch(context,"ready_req",Map.of("ready",true)) : Optional.empty();
        }
        if (!"PLAYING".equals(view.get("state")) || round<1
                || exactLong(view.get("operatorSeat"))!=context.seat()
                || exactLong(view.get("operationDeadlineEpochMillis"))<=clock.millis()
                || !Boolean.TRUE.equals(object(seatValue(view.get("seats"),context.seat())).get("active")))
            return Optional.empty();
        return dispatch(context,"fold_req",Map.of());
    }

    private static Optional<Action> dispatch(Context c,String action,Map<String,Object> payload) {
        return request("common.room.dispatch",Map.of(
                "action", ROUTE+action, "expectedStateVersion", c.stateVersion(), "payload", payload));
    }
}
