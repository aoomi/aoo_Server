package business.global.pk.zjh;

import java.util.ArrayList;
import java.util.List;
import jsproto.c2s.cclass.pk.BasePocker;
import jsproto.c2s.cclass.pk.BasePockerLogic;

/** Shared ordering for weighted deals, comparison and winner bonuses. */
public final class ZjhGameLogic {
    public static final int MAX_COUNT = 3;
    public static final int ZJH_VALUE = 0;
    public static final int ZJH_DUIZI = 101;
    public static final int ZJH_SHUNZI = 102;
    public static final int ZJH_JINHUA = 103;
    public static final int ZJH_SHUNJIN = 104;
    public static final int ZJH_PAOZI = 105;

    private ZjhGameLogic() {}

    public static int GetCardValue(Integer card) {
        return BasePocker.getCardValue(card);
    }

    private record Hand(List<Integer> cards, int type, boolean aceLow) {
        static Hand evaluate(List<Integer> input) {
            var cards = new ArrayList<>(input);
            cards.sort(BasePockerLogic.sorterBigToSmallNotTrump);
            int high = GetCardValue(cards.get(0));
            int middle = GetCardValue(cards.get(1));
            int low = GetCardValue(cards.get(2));
            boolean aceLow = high == 14 && middle == 3 && low == 2;
            boolean straight = aceLow || high == middle + 1 && middle == low + 1;
            int suit = BasePocker.getCardColor(cards.get(0));
            boolean flush = suit == BasePocker.getCardColor(cards.get(1))
                    && suit == BasePocker.getCardColor(cards.get(2));
            int type;
            if (high == low) type = ZJH_PAOZI;
            else if (flush) type = straight ? ZJH_SHUNJIN : ZJH_JINHUA;
            else if (straight) type = ZJH_SHUNZI;
            else if (high == middle || middle == low) type = ZJH_DUIZI;
            else type = ZJH_VALUE;
            return new Hand(cards, type, aceLow);
        }

        int rank(int index) {
            return GetCardValue(cards.get(aceLow ? (index + 1) % MAX_COUNT : index));
        }
    }

    public static int GetCardType(List<Integer> cards) {
        return cards.size() == MAX_COUNT ? Hand.evaluate(cards).type() : ZJH_VALUE;
    }

    public static boolean CompareCard(List<Integer> left, List<Integer> right) {
        if (left.size() != MAX_COUNT || right.size() != MAX_COUNT) return false;
        Hand a = Hand.evaluate(left);
        Hand b = Hand.evaluate(right);
        if (a.type() != b.type()) return a.type() > b.type();
        // For pairs the middle rank is always the pair. Equal pairs then compare kickers.
        if (a.type() == ZJH_DUIZI && a.rank(1) != b.rank(1)) return a.rank(1) > b.rank(1);
        for (int i = 0; i < MAX_COUNT; i++) {
            if (a.rank(i) != b.rank(i)) return a.rank(i) > b.rank(i);
        }
        // A23 is low for rank only. The published tie-break keeps the original suit order.
        for (int i = 0; i < MAX_COUNT; i++) {
            int first = BasePocker.getCardColor(a.cards().get(i));
            int second = BasePocker.getCardColor(b.cards().get(i));
            if (first != second) return first > second;
        }
        return false;
    }
}
