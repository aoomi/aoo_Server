package com.aoo.bcg.club;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class XqpClubFeeCalculatorTest {
    @Test void stageChargesOnlyTiedBigWinnersAndSplitsConfiguredCost() {
        var result = XqpClubFeeCalculator.calculate(2,
                List.of(new XqpClubFeeCalculator.Condition(bd("5"), bd("10"), bd("2"))),
                Map.of(84L, bd("9"), 85L, bd("-9")), 2);
        assertEquals(Map.of(84L, bd("10.00")), result.playerCharges());
        assertEquals(bd("8.00"), result.roomFee());
        assertEquals(bd("2.00"), result.guarantee());
    }

    @Test void aaChargesEveryPlayerAndKeepsGuaranteeSeparate() {
        var result = XqpClubFeeCalculator.calculate(5,
                List.of(new XqpClubFeeCalculator.Condition(bd("-9999999"), bd("10"), bd("2"))),
                Map.of(84L, bd("9"), 85L, bd("-9")), 2);
        assertEquals(Map.of(84L, bd("10.00"), 85L, bd("10.00")), result.playerCharges());
        assertEquals(bd("18.00"), result.roomFee());
        assertEquals(bd("2.00"), result.guarantee());
    }

    @Test void ratioUsesXqpIntegerCentRounding() {
        var result = XqpClubFeeCalculator.calculate(1,
                List.of(new XqpClubFeeCalculator.Condition(bd("-9999999"), bd("10"), bd("0"))),
                Map.of(84L, bd("9"), 85L, bd("-9")), 2);
        assertEquals(Map.of(84L, bd("0.90")), result.playerCharges());
        assertEquals(bd("0.90"), result.roomFee());
        assertEquals(bd("0.00"), result.guarantee());
    }

    @Test void ratioWithNoGuaranteeKeepsFractionalPerPlayerCharges() {
        assertEquals(bd("0.15"), assertRatio("10", "0", Map.of(84L, bd("1.21"), 85L, bd("0.39"), 86L, bd("-1.60")),
                Map.of(84L, bd("0.12"), 85L, bd("0.03")), "0.00").roomFee());
    }

    @Test void ratioCollectsGrossBeforeSplittingGuarantee() {
        assertEquals(bd("1.96"), assertRatio("10", "2", Map.of(84L, bd("20"), 85L, bd("-20")),
                Map.of(84L, bd("2.00")), "0.04").roomFee());
    }

    @Test void ratioCollectsGrossFromEachWinnerOnly() {
        assertEquals(bd("14.70"), assertRatio("10", "2", Map.of(84L, bd("100"), 85L, bd("50"), 86L, bd("-150")),
                Map.of(84L, bd("10.00"), 85L, bd("5.00")), "0.30").roomFee());
    }

    @Test void ratioSplitsTheRoundedGrossCollectedFromEachPlayer() {
        assertEquals(bd("0.15"), assertRatio("10", "2", Map.of(84L, bd("1.21"), 85L, bd("0.39"), 86L, bd("-1.60")),
                Map.of(84L, bd("0.12"), 85L, bd("0.03")), "0.00").roomFee());
    }

    @Test void ratioGuaranteeCannotExceedGrossCollected() {
        assertEquals(bd("0.00"), assertRatio("1", "120", Map.of(84L, bd("20"), 85L, bd("-20")),
                Map.of(84L, bd("0.20")), "0.20").roomFee());
    }

    @Test void ratioWithNoFeeDoesNotCreditGuarantee() {
        assertEquals(bd("0.00"), assertRatio("0", "2", Map.of(84L, bd("20"), 85L, bd("-20")), Map.of(), "0.00").roomFee());
    }

    @Test void ratioWithNoWinnerDoesNotCollectOrDistribute() {
        assertEquals(bd("0.00"), assertRatio("10", "2", Map.of(84L, bd("0"), 85L, bd("-20")), Map.of(), "0.00").roomFee());
    }

    @Test void firstCompletedRoundHasNoReserveUntilSecondSettlement() {
        var rule = List.of(new XqpClubFeeCalculator.Condition(bd("0"), bd("50"), bd("20")));
        var score = Map.of(1L, bd("100"), 2L, bd("-100"));
        assertEquals(bd("0.00"), XqpClubFeeCalculator.calculate(1,rule,score,1).guarantee());
        assertEquals(bd("10.00"), XqpClubFeeCalculator.calculate(1,rule,score,2).guarantee());
    }

    @Test void stageIsInclusiveHighestOnlyAndSharesTies() {
        var rules = List.of(new XqpClubFeeCalculator.Condition(bd("50"), bd("10"), bd("0")),
                new XqpClubFeeCalculator.Condition(bd("100"), bd("20"), bd("0")));
        for (int score : new int[]{49,50,99,100,120}) {
            var result = XqpClubFeeCalculator.calculate(2, rules, Map.of(1L,BigDecimal.valueOf(score),
                    2L,BigDecimal.valueOf(-score)), 2);
            assertEquals(bd(score < 50 ? "0.00" : score < 100 ? "10.00" : "20.00"), result.roomFee());
        }
        var tied = XqpClubFeeCalculator.calculate(2, rules,
                Map.of(1L,bd("120"),2L,bd("120"),3L,bd("-240")), 2);
        assertEquals(Map.of(1L,bd("10.00"),2L,bd("10.00")), tied.playerCharges());
    }

    private static XqpClubFeeCalculator.Result assertRatio(String cost, String guarantee, Map<Long, BigDecimal> scores,
                                    Map<Long, BigDecimal> expectedCharges, String expectedGuarantee) {
        var result = XqpClubFeeCalculator.calculate(XqpClubFeeCalculator.RATIO,
                List.of(new XqpClubFeeCalculator.Condition(bd("-9999999"), bd(cost), bd(guarantee))), scores, 2);
        assertEquals(expectedCharges, result.playerCharges());
        assertEquals(bd(expectedGuarantee), result.guarantee());
        assertEquals(result.roomFee().add(result.guarantee()),
                result.playerCharges().values().stream().reduce(bd("0.00"), BigDecimal::add));
        return result;
    }

    private static BigDecimal bd(String value) { return new BigDecimal(value); }
}
