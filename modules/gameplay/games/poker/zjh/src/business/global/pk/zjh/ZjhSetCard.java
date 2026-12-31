package business.global.pk.zjh;

import com.aoo.bcg.common.random.GameRandomSource;
import jsproto.c2s.cclass.pk.BasePocker;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

final class ZjhSetCard {
    private final List<Integer> leftCards = new ArrayList<>(Arrays.asList(BasePocker.PockerList_AEnd));
    private final GameRandomSource random;

    ZjhSetCard(GameRandomSource random) {
        this.random = Objects.requireNonNull(random);
    }

    void onXiPai() {
        random.shuffle(leftCards);
    }

    int remaining() {
        return leftCards.size();
    }

    List<Integer> popList(int count) {
        List<Integer> cards = new ArrayList<>(count);
        for (int i = 0; i < count; i++) cards.add(leftCards.remove(random.nextInt(leftCards.size())));
        return cards;
    }
}
