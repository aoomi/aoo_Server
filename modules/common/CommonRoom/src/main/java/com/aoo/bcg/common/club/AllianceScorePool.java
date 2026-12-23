package com.aoo.bcg.common.club;

import java.math.BigDecimal;
import java.util.function.Function;

/** Owners use the unallocated share of their club's alliance pool, not a second wallet. */
public final class AllianceScorePool {
    public static final long INITIAL_TOTAL = 20_000_000L;

    private AllianceScorePool() {}

    public static boolean isDerivedOwner(long unionId, String clubRole) {
        return unionId > 0 && "OWNER".equals(clubRole);
    }

    public static BigDecimal available(BigDecimal total, BigDecimal netAllocation, BigDecimal reserved) {
        return total.add(netAllocation).subtract(reserved);
    }

    public static <T> BigDecimal reserved(Iterable<T> members, T owner,
                                          Function<T, BigDecimal> carry, Function<T, BigDecimal> safe) {
        BigDecimal reserved = BigDecimal.ZERO;
        for (T member : members) {
            if (!owner.equals(member)) reserved = reserved.add(carry.apply(member));
            reserved = reserved.add(safe.apply(member));
        }
        return reserved;
    }
}
