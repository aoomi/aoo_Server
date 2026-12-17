package com.aoo.bcg.club;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** XQP room-fee selection semantics adapted to Aoo's two-decimal club-point precision. */
final class XqpClubFeeCalculator {
    static final int RATIO = 1;
    static final int STAGE = 2;
    static final int AA = 5;


    record Condition(BigDecimal minWin, BigDecimal cost, BigDecimal guarantee) {}
    record Result(Map<Long, BigDecimal> playerCharges, BigDecimal roomFee, BigDecimal guarantee) {}

    static Result calculate(int type, List<Condition> configured, Map<Long, BigDecimal> scores, int completedRounds) {
        List<Map.Entry<Long, BigDecimal>> roles = new ArrayList<>(scores.entrySet());
        roles.sort(Map.Entry.<Long, BigDecimal>comparingByValue(Comparator.reverseOrder()));
        List<Condition> conditions = new ArrayList<>(configured);
        conditions.sort(Comparator.comparing(Condition::minWin).reversed());
        if (conditions.isEmpty() || roles.isEmpty() || completedRounds <= 0) return empty();
        Condition rule = type == STAGE ? match(conditions, roles.get(0).getValue()) : conditions.get(0);
        if (rule == null) return empty();
        int payers = type == STAGE ? winnerCount(roles) : roles.size();
        Map<Long, BigDecimal> charges = new LinkedHashMap<>();
        BigDecimal collected = BigDecimal.ZERO;
        for (int i = 0; i < payers; i++) {
            var entry = roles.get(i);
            BigDecimal charge = switch (type) {
                case STAGE -> rule.cost().divide(BigDecimal.valueOf(payers), 2, RoundingMode.DOWN);
                case AA -> points(rule.cost());
                case RATIO -> points(entry.getValue().max(BigDecimal.ZERO).multiply(rule.cost()).movePointLeft(2));
                default -> BigDecimal.ZERO;
            };
            if (charge.signum() <= 0) continue;
            charges.put(entry.getKey(), charge);
            collected = collected.add(charge);
        }
        // A fixed reserve is configured once per table. Ratio reserves use collected fees.
        BigDecimal reserve = completedRounds < 2 ? BigDecimal.ZERO
                : type == RATIO ? collected.multiply(rule.guarantee()).movePointLeft(2) : rule.guarantee();
        reserve = points(reserve.max(BigDecimal.ZERO).min(collected));
        return new Result(Map.copyOf(charges), points(collected.subtract(reserve)), reserve);
    }

    private static int winnerCount(List<Map.Entry<Long, BigDecimal>> roles) {
        if (roles.isEmpty() || roles.get(0).getValue().signum() <= 0) return 0;
        BigDecimal maximum = roles.get(0).getValue();
        int count = 0;
        for (var role : roles) {
            if (role.getValue().signum() <= 0 || role.getValue().compareTo(maximum) != 0) break;
            count++;
        }
        return count;
    }

    private static Condition match(List<Condition> conditions, BigDecimal score) {
        return conditions.stream().filter(condition -> score.compareTo(condition.minWin()) >= 0)
                .findFirst().orElse(null);
    }

    private static Result empty() { return new Result(Map.of(), BigDecimal.ZERO.setScale(2), BigDecimal.ZERO.setScale(2)); }
    private static BigDecimal points(BigDecimal value) { return value.setScale(2, RoundingMode.DOWN); }
}
