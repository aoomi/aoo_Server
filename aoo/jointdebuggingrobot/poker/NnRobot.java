package ww.jointdebuggingrobot.poker;

import ww.jointdebuggingrobot.RobotGameDriver;
import java.util.Map;
import java.util.Optional;
import static ww.jointdebuggingrobot.poker.PokerRobotView.*;

/** 牛牛: the bot may decline banker and arrange its own cards, but never wager a positive amount. */
public final class NnRobot implements RobotGameDriver {
    private static final String CODE="quanguo2998", VERSION="nn-v1.0.0", ROUTE="poker."+CODE+".";

    @Override public Optional<Action> next(Context context) {
        if (!owns(context,CODE,VERSION)) return Optional.empty();
        Map<String,Object> view=context.view();
        long round=exactLong(view.get("round"));
        if ("WAITING".equals(view.get("phase"))) {
            return round==0&&notReady(context) ? request(ROUTE+"ready_req",Map.of("ready",true)) : Optional.empty();
        }
        if (round<1||!includes(view.get("pendingSeats"),context.seat())) return Optional.empty();
        return switch (String.valueOf(view.get("phase"))) {
            case "ROBBING" -> includes(view.get("robOptions"),0)
                    ? request(ROUTE+"rob_req",Map.of("multiplier",0)) : Optional.empty();
            // The real betting phase exposes only positive multipliers today. No paid or
            // mandatory wager is submitted by this readonly decision policy.
            case "BETTING" -> Optional.empty();
            case "SPLITTING" -> {
                var cards=ownCards(context,5);
                yield cards.isEmpty() ? Optional.empty() : request(ROUTE+"split_req",Map.of("cards",cards.subList(0,3)));
            }
            default -> Optional.empty(); // especially server-owned next round and settlement
        };
    }
}
