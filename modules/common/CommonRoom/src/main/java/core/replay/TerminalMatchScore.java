package core.replay;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** Score-only projection. Does not grant archive access or expose player hands. */
record TerminalMatchScore(int completedRounds, Map<Long,BigDecimal> points) {
    static TerminalMatchScore fromRaw(int rounds,int scale,Map<Long,Long> raw) {
        if(rounds<1 || (scale!=1 && scale!=100) || raw.size()<2) return null;
        return new TerminalMatchScore(rounds,raw.entrySet().stream().collect(Collectors.toUnmodifiableMap(
                Map.Entry::getKey,e->BigDecimal.valueOf(e.getValue(),scale==100?2:0))));
    }

    /** Match/reporting winner: positive points at the maximum; keep ties. */
    static boolean isWinner(BigDecimal own, Collection<BigDecimal> scores) {
        return own != null && own.signum() > 0
                && scores.stream().noneMatch(score -> score.compareTo(own) > 0);
    }

    Set<Long> winners() {
        return points.entrySet().stream().filter(e -> isWinner(e.getValue(), points.values()))
                .map(Map.Entry::getKey).collect(Collectors.toUnmodifiableSet());
    }
}
