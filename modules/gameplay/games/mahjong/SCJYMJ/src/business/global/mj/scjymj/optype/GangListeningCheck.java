package business.global.mj.scjymj.optype;

import business.global.mj.MJCard;
import business.global.mj.manage.MJFactory;
import business.global.mj.scjymj.SCJYMJSetPos;
import java.util.ArrayList;

/** The caller has already identified the proposed kong and its source. */
final class GangListeningCheck {
    private GangListeningCheck() {}

    static boolean allows(SCJYMJSetPos seat, int type) {
        if (!seat.isTing()) return true;
        var remaining = new ArrayList<>(seat.allCards());
        var removed = new ArrayList<MJCard>();
        for (MJCard card : remaining) {
            if (card.getType() == type) removed.add(card);
        }
        remaining.removeAll(removed);
        return !MJFactory.getTingCard(seat.getmActMrg()).checkTingCard(seat, remaining).isEmpty();
    }
}
