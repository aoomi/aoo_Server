package com.aoo.bcg.poker.cx;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Fixed card IDs from XQP 510038. Expected ranks and payments are independent of the evaluator. */
class CxXqpSettlementTest {
    private final CxHandEvaluator cards = new CxHandEvaluator();
    private final CxSettlementEngine engine = new CxSettlementEngine();

    private CxSettlementEngine.Player player(int seat, List<Integer> order) {
        assertFalse(cards.isThreeFlower(order));
        return new CxSettlementEngine.Player(seat, 100L+seat, 100, 300, 500,
                false, false, cards.split(order, true));
    }

    @Test void crossedPairsPayTheStrongerTailOnlyAndRefundTheOtherHeadWhenEnabled() {
        for (var first : List.of(List.of(203,506,208,408), List.of(208,408,203,506))) {
            for (var second : List.of(List.of(212,412,202,402), List.of(202,402,212,412))) {
                var a = player(0,first);
                var b = player(5,second);
                assertEquals(1,a.rank().head().type());
                assertEquals(4,a.rank().tail().type());
                assertEquals(2,b.rank().head().type());
                assertEquals(3,b.rank().tail().type());
                assertTrue(b.rank().compareTo(a.rank()) < 0);
                var players = List.of(b,a);
                for (boolean refund : List.of(false,true)) {
                    var expected = Map.of(100L,refund ? -200L : -300L,105L,300L);
                    var actual = engine.settle(players,refund);
                    assertEquals(List.of(5),actual.tailWinnerSeats());
                    assertEquals(expected,actual.scoreDelta());
                    assertEquals(0,actual.mangoPool());
                    assertEquals(refund ? 100 : 0,actual.baseRefund());
                    assertEquals(expected,NewServerSettlementOracle.settle(players,refund,0).delta());
                }
            }
        }
    }

    @Test void automaticSplitFindsSpecialAcrossSubmittedPairsAndRespectsEarthNineSwitch() {
        var cardsInHand = List.of(208,203,408,506);
        assertEquals(List.of(203,506,208,408),cards.automaticSplit(cardsInHand,true));
        var earth = List.of(202,104,109,206);
        assertEquals(10,cards.split(cards.automaticSplit(earth,true),true).head().type());
        var ordinary = cards.split(cards.automaticSplit(earth,false),false);
        assertEquals(100,ordinary.head().type());
        assertEquals(8,ordinary.head().point());
        assertEquals(List.of(202,206),ordinary.head().cards());
        assertThrows(IllegalArgumentException.class,()->cards.automaticSplit(List.of(202,202,104,109),true));
    }
}
