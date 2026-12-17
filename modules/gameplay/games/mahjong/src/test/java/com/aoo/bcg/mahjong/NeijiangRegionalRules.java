package com.aoo.bcg.mahjong;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import com.aoo.bcg.gamespi.RulePayload;
import com.aoo.bcg.mahjong.MahjongRegionalRules.SettlementDetail;
import com.aoo.bcg.mahjong.MahjongRegionalRules.SettlementLine;

/** Verified Sichuan Neijiang building blocks. Merely calling these does not admit a published game. */
public final class NeijiangRegionalRules {
    public static final String GAME_CODE = "scnjmj";
    public static final List<Integer> ROUND_COUNTS = List.of(8, 12, 16);

    private NeijiangRegionalRules() {}

    public static boolean supports(String gameCode) {
        return GAME_CODE.equals(gameCode);
    }

    /**
     * Validate the authoritative, normalized room-create input. A missing choice
     * is an error; neither a historical setCount nor a duration is a round choice.
     */
    public static MatchRoundLimit requireMatchRoundLimit(String gameCode, RulePayload roomRules) {
        requireNeijiang(gameCode);
        Objects.requireNonNull(roomRules, "SCNJMJ room rules");
        if (roomRules.containsKey("setCount") || roomRules.containsKey("roomDurationMinutes")
                || roomRules.containsKey("roomEndSelection")) {
            throw new IllegalArgumentException("SCNJMJ requires the canonical roundCount alone");
        }
        if (!(roomRules.get("roundCount") instanceof Number supplied)) {
            throw new IllegalArgumentException("SCNJMJ roundCount must be specified as 8, 12 or 16");
        }
        int rounds;
        try {
            rounds = new BigDecimal(supplied.toString()).intValueExact();
        } catch (ArithmeticException | NumberFormatException invalid) {
            throw new IllegalArgumentException("SCNJMJ roundCount must be specified as 8, 12 or 16", invalid);
        }
        if (!ROUND_COUNTS.contains(rounds)) {
            throw new IllegalArgumentException("SCNJMJ roundCount must be specified as 8, 12 or 16");
        }
        return new MatchRoundLimit(rounds);
    }

    public enum AfterSettlement { CONTINUE, END_MATCH }

    /** Immutable create-rule limit; pass only the authority's persisted count of settled rounds. */
    public static final class MatchRoundLimit {
        private final int roundCount;

        private MatchRoundLimit(int roundCount) {
            this.roundCount = roundCount;
        }

        public int roundCount() {
            return roundCount;
        }

        public AfterSettlement afterVerifiedSettlement(int completedRounds) {
            if (completedRounds < 1 || completedRounds > roundCount) {
                throw new IllegalStateException("SCNJMJ completed round is outside the match limit");
            }
            return completedRounds == roundCount ? AfterSettlement.END_MATCH : AfterSettlement.CONTINUE;
        }

        /** First start requires zero completed rounds; subsequent requests require the immediately next round. */
        public void requireRoundToStart(int completedRounds, int requestedRound) {
            if (completedRounds < 0 || completedRounds >= roundCount || requestedRound != completedRounds + 1) {
                throw new IllegalStateException("SCNJMJ round cannot start outside the authorized sequence");
            }
        }
    }

    /** SCNJMJSetCard.randomCard uses four of each 条 and 筒, no 万, honors or flowers. */
    public static MahjongTileSet tileSet(String gameCode, String playVersion) {
        requireNeijiang(gameCode);
        var copies = new LinkedHashMap<Integer, Integer>();
        for (var suit : List.of(MahjongSuit.TIAO, MahjongSuit.TONG)) {
            for (int rank = 1; rank <= 9; rank++) copies.put(suit.prefix * 10 + rank, 4);
        }
        return new MahjongTileSet(playVersion, copies, Set.of());
    }

    /**
     * A seat's result must come from the authority's verified listening and rule evaluation.
     * highestVerifiedHuPoints is already expressed in score units, not fan or a client option.
     * Zero for a listening seat means the score is not yet known, not a free payment.
     * reportedTing is a separate declaration (报叫), not the hand's actual listening status.
     */
    public record SeatAssessment(int seatId, boolean listening, long highestVerifiedHuPoints,
                                 boolean reportedTing) {
        public SeatAssessment {
            if (seatId < 0 || seatId > 3 || highestVerifiedHuPoints < 0
                    || (!listening && highestVerifiedHuPoints != 0)) {
                throw new IllegalArgumentException("invalid SCNJMJ seat assessment");
            }
        }
    }

    /** Explicit rule and arbitration inputs; no regional options default here. */
    public record ChaDaJiaoRound(boolean finished, boolean ruleEnabled, boolean anyPlayerWon,
                                 boolean chaGuanSiTakesPrecedence, List<SeatAssessment> seats) {
        public ChaDaJiaoRound {
            seats = List.copyOf(seats);
            if (seats.size() < 2 || seats.size() > 4
                    || seats.stream().map(SeatAssessment::seatId).distinct().count() != seats.size()) {
                throw new IllegalArgumentException("SCNJMJ requires two to four distinct seats");
            }
        }
    }

    /**
     * SCNJMJCalcPosEnd.calcChaJiao / calc1V3OChaJiao: for a finished no-winner round,
     * each non-listening seat pays each listening seat that seat's verified highest hu points.
     * This narrow branch excludes declared-ting modifiers; never guess their effect.
     */
    public static SettlementDetail settleChaDaJiao(String gameCode, ChaDaJiaoRound round) {
        requireNeijiang(gameCode);
        Objects.requireNonNull(round, "verified round");
        if (!round.finished()) throw new IllegalStateException("SCNJMJ round is not finished");

        var seats = round.seats().stream().sorted(Comparator.comparingInt(SeatAssessment::seatId)).toList();
        var seatIds = seats.stream().map(SeatAssessment::seatId).toList();
        var listening = seats.stream().filter(SeatAssessment::listening).toList();
        if (!round.ruleEnabled() || round.anyPlayerWon() || round.chaGuanSiTakesPrecedence()
                || listening.isEmpty() || listening.size() == seats.size()) {
            return MahjongRegionalRules.settle(seatIds, List.of());
        }
        if (seats.stream().anyMatch(SeatAssessment::reportedTing)) {
            throw new IllegalStateException("SCNJMJ declared-ting scoring is not implemented");
        }
        if (listening.stream().anyMatch(seat -> seat.highestVerifiedHuPoints() == 0)) {
            throw new IllegalArgumentException("SCNJMJ highest hu points must be verified");
        }

        var lines = new ArrayList<SettlementLine>();
        long totalTransferred = 0;
        for (SeatAssessment receiver : listening) {
            for (SeatAssessment payer : seats) {
                if (payer.listening()) continue;
                long points = receiver.highestVerifiedHuPoints();
                // Bound the total payable and receivable before handing it to the common ledger.
                totalTransferred = Math.addExact(totalTransferred, points);
                lines.add(new SettlementLine(payer.seatId(), receiver.seatId(), points,
                        "CHA_DA_JIAO", "SCNJMJ_VERIFIED_HIGHEST_HU"));
            }
        }
        return MahjongRegionalRules.settle(seatIds, lines);
    }

    private static void requireNeijiang(String gameCode) {
        if (!supports(gameCode)) throw new IllegalArgumentException("SCNJMJ canonical game code required");
    }
}
