package business.global.pk.zjh;

import com.aoo.bcg.common.random.GameRandomSource;
import com.aoo.bcg.common.random.SeededGameRandomSource;
import com.aoo.bcg.common.reconnect.CardPerspective;
import com.aoo.bcg.common.room.AuthoritativeRandomSeatAllocator;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Optional;
import com.aoo.bcg.gamespi.FirstRoundReadiness;
import com.aoo.bcg.gamespi.AutomaticNextRoundAuthority;
import java.util.LinkedHashSet;
import java.time.Instant;

/** Authoritative ZJH aggregate hosted by the shared game service. */
public final class ZjhTable {
    public enum State { WAITING, PLAYING, ROUND_FINISHED, FINISHED }
    private static final int SCHEMA_VERSION = 3;
    // XQP glob_1.xml sid=12006, JINHUATYPE ascending: mixed/pair/straight/flush/straight-flush/leopard.
    private static final int[] DEAL_TYPE_WEIGHTS = {7500, 1500, 500, 400, 80, 20};
    private static final long SEAT_RANDOM_DOMAIN_HASH = -1916021683L;
    private static final AuthoritativeRandomSeatAllocator SEAT_ALLOCATOR = new AuthoritativeRandomSeatAllocator();

    private final long roomId;
    private final long ownerId;
    final com.aoo.bcg.common.room.RoomOwnerBinding.Scope scopeBinding = new com.aoo.bcg.common.room.RoomOwnerBinding.Scope();
    long creatorAccount() { return ownerId; }
    private final int seatLimit;
    static final String XQP_FIXED_ROUND_MODE = "FIXED_ROUND_COUNT";
    private final ZjhRules rules;
    private final XqpJinhuaProfile xqpProfile;
    private final XqpJinhuaTurnRules xqpRules;
    private int xqpBanker = -1, xqpRawRound, xqpNextBanker = -1;
    private long xqpLastFullBet;

    String playVersion() { return xqpProfile == null ? ZjhGameProvider.PLAY_VERSION : XqpJinhuaProfile.VERSION; }
    boolean usesXqpProfile() { return xqpProfile != null; }
    private XqpJinhuaTurnRules.Turn xqpTurn() {
        return new XqpJinhuaTurnRules.Turn(xqpBanker, operatorSeat, xqpRawRound);
    }
    private final GameRandomSource random;
    private final long seatRandomSeed;
    private long seatRandomSequence;
    private final Map<Integer, Long> players = new LinkedHashMap<>();
    private final Map<Integer, List<Integer>> hands = new LinkedHashMap<>();
    private final Set<Integer> readySeats = new LinkedHashSet<>();
    private final Set<Integer> lookedSeats = new LinkedHashSet<>();
    private final Set<Integer> comparedOutSeats = new LinkedHashSet<>();
    private final Set<Integer> xqpComparedSeats = new LinkedHashSet<>();
    private final Set<Integer> xqpShowdownSurvivors = new LinkedHashSet<>();
    private final Map<Integer, Long> committedBets = new LinkedHashMap<>();
    private final Map<Integer, Integer> preBets = new LinkedHashMap<>();
    /** Durable per-player totals; updated exactly once when a round reaches its terminal state. */
    private final Map<Long, Long> cumulativeScoreDeltas = new LinkedHashMap<>();
    private final List<Integer> activeSeats = new ArrayList<>();
    private State state = State.WAITING;
    private int operatorSeat = -1;
    private int bettingRound;
    private int actionsInRound;
    private long pot;
    /** XQP-compatible current call expressed as the blind-player amount. */
    private int currentBlindBet;
    private long stateVersion;
    private long operationDeadlineEpochMillis;
    private int roundNo;

    public ZjhTable(long roomId, long ownerId, ZjhRules rules, long randomSeed) {
        this(roomId, ownerId, rules, randomSeed, SeededGameRandomSource.create().seed());
    }

    public ZjhTable(long roomId, long ownerId, int seatLimit, long randomSeed) {
        this(roomId, ownerId, ZjhRules.from(Map.of("seatLimit", seatLimit)), randomSeed,
                SeededGameRandomSource.create().seed());
    }

    ZjhTable(long roomId, long ownerId, ZjhRules rules, long randomSeed, long seatRandomSeed) {
        this(roomId, ownerId, rules, randomSeed, seatRandomSeed, null);
    }

    ZjhTable(long roomId, long ownerId, ZjhRules rules, long randomSeed, long seatRandomSeed, XqpJinhuaProfile profile) {
        if (roomId <= 0 || ownerId <= 0) throw new IllegalArgumentException("invalid room identity");
        int seatLimit = rules.seatLimit();
        this.roomId = roomId;
        this.ownerId = ownerId;
        this.seatLimit = seatLimit;
        this.rules = rules;
        this.xqpProfile = profile;
        this.xqpRules = profile == null ? null : profile.rules(rules);
        this.random = new SeededGameRandomSource(randomSeed);
        this.seatRandomSeed = seatRandomSeed;
    }

    /** Sitting selects and occupies one actual vacant seat under the aggregate lock. */
    public synchronized int sit(long playerId) {
        requireState(State.WAITING);
        if (playerId <= 0) throw new IllegalArgumentException("invalid playerId");
        if (players.containsValue(playerId)) throw new IllegalStateException("player already joined");
        long nextSequence = Math.addExact(seatRandomSequence, 1);
        GameRandomSource seatRandom = new SeededGameRandomSource(
                mixSeatSeed(seatRandomSeed ^ SEAT_RANDOM_DOMAIN_HASH ^ seatRandomSequence));
        int seatId = SEAT_ALLOCATOR.allocate(seatLimit, Set.copyOf(players.keySet()), seatRandom);
        players.put(seatId, playerId);
        seatRandomSequence = nextSequence;
        stateVersion++;
        return seatId;
    }

    /** Source compatibility only: the historic requested seat has no authority. */
    @Deprecated
    public synchronized void sit(int ignoredSeatId, long playerId) { sit(playerId); }

    /** Source compatibility only: JOIN uses the same random seating path. */
    @Deprecated
    public synchronized void join(int ignoredSeatId, long playerId) { sit(playerId); }

    public synchronized void start() {
        requireState(State.WAITING);
        if (!firstRoundReady()) throw new IllegalStateException("ZJH_FIRST_ROUND_NOT_READY");
        roundNo = 1;
        beginRound();
    }

    public synchronized void continueRound() {
        requireState(State.ROUND_FINISHED);
        roundNo++;
        beginRound();
    }

    private void beginRound() {
        hands.clear(); activeSeats.clear(); lookedSeats.clear(); comparedOutSeats.clear();
        committedBets.clear(); preBets.clear();
        xqpComparedSeats.clear(); xqpShowdownSurvivors.clear();
        // New profile's next round must deal identically after durable snapshot recovery.
        // Preserve the v1 stream path exactly. The deal seed stays on the server.
        GameRandomSource roundRandom = usesXqpProfile()
                ? new SeededGameRandomSource(mixSeatSeed(random.seed() ^ (0x2b57e413L * roundNo)))
                : random;
        ZjhSetCard deck = new ZjhSetCard(this, roundRandom);
        deck.onXiPai();
        weightedDeal(deck, roundRandom);
        activeSeats.addAll(players.keySet());
        for (Integer seat : activeSeats) committedBets.put(seat, (long) rules.baseBet());
        pot = Math.multiplyExact((long) activeSeats.size(), rules.baseBet());
        currentBlindBet = rules.baseBet();
        bettingRound = 1;
        actionsInRound = 0;
        operatorSeat = activeSeats.get(0);
        if (usesXqpProfile()) {
            xqpBanker = activeSeats.contains(xqpNextBanker) ? xqpNextBanker
                    : xqpNextBanker >= 0 ? nextActiveSeatAfter(xqpNextBanker) : activeSeats.get(roundRandom.nextInt(activeSeats.size()));
            operatorSeat = nextActiveSeatAfter(xqpBanker);
            xqpRawRound = 1;
            xqpLastFullBet = 0;
        }
        state = State.PLAYING;
        stateVersion++;
        touchDeadline();
    }

    private void weightedDeal(ZjhSetCard deck, GameRandomSource dealRandom) {
        ArrayList<Integer> pool = new ArrayList<>(players.size() * 3);
        for (int index = 0; index < players.size(); index++) pool.addAll(deck.popList(3));

        int[] cumulativeWeights = new int[DEAL_TYPE_WEIGHTS.length];
        int totalWeight = 0;
        for (int index = 0; index < DEAL_TYPE_WEIGHTS.length; index++) {
            totalWeight += DEAL_TYPE_WEIGHTS[index];
            cumulativeWeights[index] = totalWeight;
        }

        for (Integer seat : players.keySet()) {
            int roll = dealRandom.nextInt(totalWeight);
            int targetIndex = 0;
            while (roll >= cumulativeWeights[targetIndex]) targetIndex++;
            for (int attempt = 0; attempt < 1000; attempt++) {
                ArrayList<Integer> hand = new ArrayList<>(3);
                for (int card = 0; card < 3; card++) hand.add(pool.remove(dealRandom.nextInt(pool.size())));
                if (cardTypeIndex(ZjhGameLogic.GetCardType(hand)) == targetIndex || attempt == 999) {
                    hands.put(seat, List.copyOf(hand));
                    break;
                }
                pool.addAll(hand);
            }
        }
    }

    private static int cardTypeIndex(int cardType) {
        if (cardType == ZjhGameLogic.ZJH_VALUE) return 0;
        if (cardType == ZjhGameLogic.ZJH_DUIZI) return 1;
        if (cardType == ZjhGameLogic.ZJH_SHUNZI) return 2;
        if (cardType == ZjhGameLogic.ZJH_JINHUA) return 3;
        if (cardType == ZjhGameLogic.ZJH_SHUNJIN) return 4;
        if (cardType == ZjhGameLogic.ZJH_PAOZI) return 5;
        throw new IllegalStateException("unsupported ZJH card type: " + cardType);
    }

    public synchronized void ready(int seatId, boolean ready) {
        requireState(State.WAITING);
        FirstRoundReadiness.record(readySeats, players, seatId, players.getOrDefault(seatId, 0L), ready);
        stateVersion++;
    }

    private boolean firstRoundReady() {
        return state == State.WAITING && roundNo == 0 && (scopeBinding.club() || (scopeBinding.personal() && players.containsValue(ownerId)))
                && FirstRoundReadiness.allReady(readySeats, players.keySet(), rules.minimumPlayers());
    }

    
    private com.aoo.bcg.common.dissolve.DissolveVoteState vote;
    private String endReason = "";

    synchronized boolean voting() { return vote != null && endReason.isEmpty(); }
    synchronized String endReason() { return endReason; }

    synchronized void dissolve(String command, long actor, java.time.Instant now) {
        if (!endReason.isEmpty() || state == State.WAITING || state == State.FINISHED || !players.containsValue(actor))
            throw new IllegalStateException("DISSOLVE_NOT_ACTIVE");
        if (command.equals("common.room.dissolve_req")) {
            if (vote != null) throw new IllegalStateException("DISSOLVE_ALREADY_PENDING");
            vote = com.aoo.bcg.common.dissolve.DissolveVoteState.start(actor,
                new java.util.LinkedHashSet<>(players.values()), now.plusSeconds(120), true);
        } else {
            if (vote == null) throw new IllegalStateException("DISSOLVE_NOT_PENDING");
            vote = vote.vote(actor, command.equals("common.room.dissolve_agree_req"), now);
        }
        switch (vote.decision(now)) {
            case APPROVED -> endReason = "VOTE_APPROVED";
            case REJECTED -> vote = null;
            default -> { }
        }
        stateVersion++;
    }

    synchronized boolean expireVote(java.time.Instant now) {
        if (!voting() || now.isBefore(vote.deadline())) return false;
        if (vote.decision(now) == com.aoo.bcg.common.dissolve.DissolveDecision.EXPIRED_APPROVED)
            endReason = "VOTE_TIMEOUT_APPROVED";
        else vote = null;
        stateVersion++;
        return true;
    }

    private void writeVote(Map<String,Object> out) {
        if (vote == null) return;
        out.put("dissolveVote", vote.toMap());
        if (endReason.isEmpty()) return;
        out.put("dissolved", true);
        out.put("dissolveReason", endReason);
        out.put("completedRounds", state == State.PLAYING ? roundNo - 1 : roundNo);
        out.put("totalRounds", rules.totalRounds());
        Map<Long,Long> totals = new java.util.TreeMap<>();
        players.forEach((seat,id) -> totals.put(id, cumulativeScoreDeltas.getOrDefault(id,0L)));
        out.put("totalScore", Map.copyOf(totals));
    }

    @SuppressWarnings("unchecked")
    private void readVote(Map<String,Object> source) {
        if (source.get("dissolveVote") instanceof Map<?,?> raw)
            vote = com.aoo.bcg.common.dissolve.DissolveVoteState.from((Map<String,Object>)raw);
        if (Boolean.TRUE.equals(source.get("dissolved")))
            endReason = (String) java.util.Objects.requireNonNull(source.get("dissolveReason"));
    }
    synchronized int nativeSettledRound() {
        return winnerSeat() == null ? 0 : roundNo;
    }

    synchronized Optional<AutomaticNextRoundAuthority.SettledRound> nextRoundOffer() {
        if (vote != null) return java.util.Optional.empty();
        if (state != State.ROUND_FINISHED || roundNo <= 0 || roundNo >= rules.totalRounds()
                || winnerSeat() == null || !players.keySet().equals(hands.keySet())
                || players.size() < rules.minimumPlayers()) return Optional.empty();
        return Optional.of(new AutomaticNextRoundAuthority.SettledRound(roundNo, players, true));
    }

    synchronized Optional<AutomaticNextRoundAuthority.Advance> automaticReady(
            AutomaticNextRoundAuthority.SettledRound expected) {
        if (nextRoundOffer().filter(expected::equals).isEmpty()) return Optional.empty();
        continueRound();
        return Optional.of(new AutomaticNextRoundAuthority.Advance(roundNo, players, false,
                new AutomaticNextRoundAuthority.ReplayFrame(roundNo - 1, "replay.zjh.lifecycle_resp",
                        AutomaticNextRoundAuthority.ReplayView.SEAT_PRIVATE)));
    }

    public synchronized void fold(int seatId) {
        if (usesXqpProfile()) requireActiveSeat(seatId); else requireTurn(seatId);
        activeSeats.remove(Integer.valueOf(seatId));
        preBets.remove(seatId);
        stateVersion++;
        // Reference fold calls checkWinner even for a non-operator fold. Its
        // continuing branch advances from the previous authority operator.
        advanceAfterAction(seatId);
    }

    public synchronized void look(int seatId) {
        if (usesXqpProfile()) {
            requireActiveSeat(seatId);
            if (!xqpRules.canLook(xqpTurn(), seatId)) throw new IllegalStateException("must remain blind in this betting round");
        } else {
            requireTurn(seatId);
            if (bettingRound <= rules.mustBlindRounds()) throw new IllegalStateException("must remain blind in this betting round");
        }
        if (!lookedSeats.add(seatId)) throw new IllegalStateException("cards already viewed");
        stateVersion++;
        if (!usesXqpProfile()) touchDeadline();
    }

    public synchronized long bet(int seatId, int amount) {
        requireTurn(seatId);
        int minimum = minimumBet(seatId);
        if (usesXqpProfile()) xqpLastFullBet = xqpRules.storeFullPoints(xqpTurn(), xqpLastFullBet, amount, lookedSeats.contains(seatId));
        else if (amount < minimum || amount > rules.maximumBet()) throw new IllegalArgumentException("bet outside allowed range");
        committedBets.merge(seatId, (long) amount, Math::addExact);
        pot = Math.addExact(pot, amount);
        currentBlindBet = Math.max(currentBlindBet, lookedSeats.contains(seatId) ? amount / 2 : amount);
        preBets.remove(seatId);
        stateVersion++;
        advanceAfterAction(seatId);
        return pot;
    }

    public synchronized void preBet(int seatId, int amount) {
        if (usesXqpProfile()) throw new UnsupportedOperationException("XQP preset bet intent is not wired to the v1 numeric request");
        requireActiveSeat(seatId);
        if (amount < minimumBet(seatId) || amount > rules.maximumBet()) throw new IllegalArgumentException("preBet outside allowed range");
        preBets.put(seatId, amount);
        stateVersion++;
    }

    /** No trustee status is available; timing out cannot fold a human player's hand. */
    public synchronized void timeout(int seatId, long nowEpochMillis) {
        requireTurn(seatId);
        if (nowEpochMillis < operationDeadlineEpochMillis) throw new IllegalStateException("operation deadline has not elapsed");
        throw new IllegalStateException("ZJH timeout requires manual operation");
    }

    public synchronized int compare(int seatId, int targetSeatId) {
        requireTurn(seatId);
        if (!usesXqpProfile() && bettingRound < rules.compareStartRound()) throw new IllegalStateException("compare is not available in this betting round");
        if (seatId == targetSeatId || !activeSeats.contains(targetSeatId)) throw new IllegalArgumentException("invalid compare target");
        int compareCost = minimumBet(seatId);
        if (usesXqpProfile()) {
            if (!xqpRules.canCompare(xqpTurn(), seatId, targetSeatId, Set.copyOf(activeSeats)))
                throw new IllegalStateException("compare is not available in this betting round");
            xqpLastFullBet = xqpRules.storeFullPoints(xqpTurn(), xqpLastFullBet, compareCost, lookedSeats.contains(seatId));
        } else if (compareCost > rules.maximumBet()) throw new IllegalStateException("compare cost exceeds maximum bet");
        committedBets.merge(seatId, (long) compareCost, Math::addExact);
        pot = Math.addExact(pot, compareCost);
        boolean operatorWins = usesXqpProfile() ? XqpJinhuaHandOrder.compare(hands.get(seatId), hands.get(targetSeatId)) > 0
                : ZjhGameLogic.CompareCard(new ArrayList<>(hands.get(seatId)), new ArrayList<>(hands.get(targetSeatId)));
        int loser = operatorWins ? targetSeatId : seatId;
        activeSeats.remove(Integer.valueOf(loser));
        comparedOutSeats.add(loser);
        if (usesXqpProfile()) { xqpComparedSeats.add(seatId); xqpComparedSeats.add(targetSeatId); }
        preBets.remove(loser);
        stateVersion++;
        advanceAfterAction(seatId);
        return loser;
    }

    public synchronized List<Integer> handView(long authenticatedPlayerId, int seatId) {
        Long owner = players.get(seatId);
        if (owner == null) throw new IllegalArgumentException("seat not found");
        boolean finished = state == State.ROUND_FINISHED || state == State.FINISHED;
        boolean visible = owner == authenticatedPlayerId && (lookedSeats.contains(seatId) || xqpPrivateFoldReveal(authenticatedPlayerId, seatId));
        if (finished) visible = !usesXqpProfile() || xqpShowsHand(authenticatedPlayerId, seatId);

        return CardPerspective.hand(hands.getOrDefault(seatId, List.of()), visible);
    }

    private boolean xqpPrivateFoldReveal(long viewer, int seat) {
        return usesXqpProfile() && state == State.PLAYING && ownsSeat(viewer, seat)
                && !activeSeats.contains(seat) && !comparedOutSeats.contains(seat);
    }

    private boolean xqpShowsHand(long viewer, int seat) {
        if (xqpShowdownSurvivors.size() == 1 && xqpComparedSeats.isEmpty()) {
            return xqpShowdownSurvivors.contains(seat) && ownsSeat(viewer, seat);
        }
        return xqpShowdownSurvivors.contains(seat) || xqpComparedSeats.contains(seat);
    }

    public synchronized boolean ownsSeat(long playerId, int seatId) {
        return Long.valueOf(playerId).equals(players.get(seatId));
    }

    public synchronized int seatOf(long playerId) {
        return players.entrySet().stream().filter(entry -> entry.getValue() == playerId)
                .map(Map.Entry::getKey).findFirst().orElse(-1);
    }

    public synchronized Integer winnerSeat() {
        return (state == State.ROUND_FINISHED || state == State.FINISHED) && activeSeats.size() == 1 ? activeSeats.get(0) : null;
    }

    public synchronized Map<String, Object> viewFor(long viewerPlayerId) {
        Map<Integer, Object> seats = new LinkedHashMap<>();
        for (Map.Entry<Integer, Long> entry : players.entrySet()) {
            int seatId = entry.getKey();
            Map<String,Object> row = new LinkedHashMap<>(Map.of("playerId", entry.getValue(),
                    "cards", handView(viewerPlayerId, seatId),
                    "cardCount", hands.getOrDefault(seatId, List.of()).size(),
                    "active", activeSeats.contains(seatId), "ready", readySeats.contains(seatId),
                    "looked", lookedSeats.contains(seatId), "comparedOut", comparedOutSeats.contains(seatId),
                    "committedBet", committedBets.getOrDefault(seatId, 0L),
                    "preBet", preBets.getOrDefault(seatId, 0)));
            if (usesXqpProfile()) {
                row.put("privateFoldReveal", xqpPrivateFoldReveal(viewerPlayerId, seatId));
                row.put("showdownContender", xqpShowdownSurvivors.contains(seatId));
            }
            seats.put(seatId, Map.copyOf(row));
        }
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("gameCode", ZjhGameProvider.GAME_CODE);
        view.put("playVersion", playVersion());
        view.put("roomId", roomId);
        // Client permissions must be derived from the room aggregate, never inferred from a handoff player.
        view.put("ownerPlayerId", scopeBinding.personal() ? ownerId : 0L);
    view.put("roundControlAllowed", scopeBinding.permits(viewerPlayerId,ownerId) && players.containsValue(viewerPlayerId));
        view.put("seatLimit", seatLimit);
        view.put("minimumPlayers", rules.minimumPlayers());
        view.put("viewerRole", players.containsValue(viewerPlayerId) ? "SEATED" : "SPECTATOR");
        view.put("state", state.name());
        view.put("manualFirstReady", true);
        view.put("readySeats", List.copyOf(readySeats));
        view.put("firstRoundReady", firstRoundReady());
        view.put("roundNo", roundNo);
        view.put("roundLimit", rules.totalRounds());
        view.put("operatorSeat", operatorSeat);
        view.put("bettingRound", bettingRound);
        view.put("compareStartRound", rules.compareStartRound());
        view.put("mustBlindRounds", rules.mustBlindRounds());
        view.put("baseBet", rules.baseBet());
        view.put("maximumBet", rules.maximumBet());
        view.put("minimumBet", players.containsValue(viewerPlayerId) ? minimumBet(seatOf(viewerPlayerId)) : currentBlindBet);
        if (usesXqpProfile()) {
            view.remove("compareStartRound");
            view.put("mustBlindRounds", xqpProfile.blindRounds());
            view.put("forcedShowdownRound", xqpProfile.showdownRound());
            view.put("bankerSeat", xqpBanker);
            view.put("matchMode", XQP_FIXED_ROUND_MODE);
            if (state == State.ROUND_FINISHED || state == State.FINISHED) {
                // XQP settlement UI is stricter than the table showdown. Project
                // privately at the server rather than copying its unmasked wire rows.
                Map<Integer,List<Integer>> settlementHands = new LinkedHashMap<>();
                if (seatOf(viewerPlayerId) >= 0) {
                    for (Integer seat : players.keySet()) if (ownsSeat(viewerPlayerId, seat) || comparedOutSeats.contains(seat))
                        settlementHands.put(seat, List.copyOf(hands.get(seat)));
                    // This is the existing completed-round result, not another command or score write.
                    // Expose it only in the v2 authenticated, seated viewer's same-round projection.
                    view.put("currentSettlement", new ZjhSettlementService().settle(this, roundNo));
                }
                view.put("settlementHands", Map.copyOf(settlementHands));
            }
            int viewerSeat = seatOf(viewerPlayerId);
            if (state == State.PLAYING) {
                var range = xqpRules.betRange(xqpTurn(), xqpLastFullBet, lookedSeats.contains(viewerSeat));
                view.put("maximumBet", range.maximum());
                view.put("minimumBet", range.minimum());
                view.put("quickBets", operatorSeat == viewerSeat ? range.quickValues() : List.of());
                view.put("mayLook", activeSeats.contains(viewerSeat) && !lookedSeats.contains(viewerSeat)
                        && xqpRules.canLook(xqpTurn(), viewerSeat));
                view.put("mayCompareSeats", activeSeats.stream().filter(target ->
                        xqpRules.canCompare(xqpTurn(), viewerSeat, target, Set.copyOf(activeSeats))).toList());
            }
        }
        view.put("pot", pot);
        view.put("operationDeadlineEpochMillis", operationDeadlineEpochMillis);
        view.put("stateVersion", stateVersion);
        view.put("winnerSeat", winnerSeat() == null ? -1 : winnerSeat());
        view.put("seats", Map.copyOf(seats));
        view.put("commonRoom", commonRoomPublicView(viewerPlayerId).asMap());
        writeVote(view);
        return Map.copyOf(view);
    }

    public synchronized com.aoo.bcg.gamespi.CommonRoomPublicView commonRoomPublicView(long viewerId) {
        return com.aoo.bcg.gamespi.CommonRoomPublicView.fromOccupiedSeats(seatLimit,viewerId,players,
                seat -> null, seat -> cumulativeScoreDeltas.getOrDefault(players.get(seat),0L));
    }

    /** Server-only durable state. Never return this map directly to a client. */
    public synchronized Map<String, Object> authoritativeSnapshot() {
        Map<Integer, Object> seats = new LinkedHashMap<>();
        for (Map.Entry<Integer, Long> entry : players.entrySet()) {
            int seatId = entry.getKey();
            seats.put(seatId, Map.of("playerId", entry.getValue(),
                    "cards", List.copyOf(hands.getOrDefault(seatId, List.of())),
                    "active", activeSeats.contains(seatId), "looked", lookedSeats.contains(seatId),
                    "comparedOut", comparedOutSeats.contains(seatId),
                    "committedBet", committedBets.getOrDefault(seatId, 0L),
                    "preBet", preBets.getOrDefault(seatId, 0)));
        }
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("schemaVersion", SCHEMA_VERSION);
        snapshot.put("ownerId", ownerId); snapshot.put("seatLimit", seatLimit); snapshot.put("state", state.name());
        snapshot.put("operatorSeat", operatorSeat); snapshot.put("randomSeed", randomSeed());
        snapshot.put("seatRandomSeed", seatRandomSeed);
        snapshot.put("seatRandomSequence", seatRandomSequence);
        snapshot.put("seatJoinOrder", List.copyOf(players.keySet()));
        snapshot.put("explicitReadySeats", List.copyOf(readySeats));
        snapshot.put("players", Map.copyOf(players));
        snapshot.put("seats", Map.copyOf(seats));
        snapshot.put("bettingRound", bettingRound); snapshot.put("actionsInRound", actionsInRound);
        snapshot.put("pot", pot); snapshot.put("stateVersion", stateVersion);
        snapshot.put("currentBlindBet", currentBlindBet);
        snapshot.put("operationDeadlineEpochMillis", operationDeadlineEpochMillis);
        snapshot.put("roundNo", roundNo);
        snapshot.put("cumulativeScoreDeltas", Map.copyOf(cumulativeScoreDeltas));
        snapshot.put("rules", rules.toMap());
        if (usesXqpProfile()) {
            snapshot.put("playVersion", playVersion());
            snapshot.put("xqpFixedMatch", Map.of("mode", XQP_FIXED_ROUND_MODE, "roundLimit", rules.totalRounds()));
            snapshot.put(XqpJinhuaProfile.SNAPSHOT_KEY, xqpProfile.immutableState());
            snapshot.put("xqpComparedSeats", List.copyOf(xqpComparedSeats));
            snapshot.put("xqpShowdownSurvivors", List.copyOf(xqpShowdownSurvivors));
            snapshot.put("xqpTurnCursor", Map.of("banker", xqpBanker, "rawRound", xqpRawRound,
                    "nextBanker", xqpNextBanker, "lastFullBet", xqpLastFullBet));
        }
        writeVote(snapshot);
        return Map.copyOf(snapshot);
    }

    public synchronized Map<String, Object> authoritativeState() { return authoritativeSnapshot(); }

    static ZjhTable restore(long roomId, Map<String, Object> source) {
        return restore(roomId, source, ZjhGameProvider.PLAY_VERSION);
    }

    static ZjhTable restore(long roomId, Map<String, Object> source, String lockedVersion) {
        boolean newer = XqpJinhuaProfile.VERSION.equals(lockedVersion);
        if (newer ? !lockedVersion.equals(source.get("playVersion"))
                : !ZjhGameProvider.PLAY_VERSION.equals(lockedVersion) || source.containsKey(XqpJinhuaProfile.SNAPSHOT_KEY)
                || source.containsKey("xqpTurnCursor") || source.containsKey("xqpComparedSeats") || source.containsKey("xqpShowdownSurvivors") || source.containsKey("xqpFixedMatch")
                || source.containsKey("playVersion") && !lockedVersion.equals(source.get("playVersion")))
            throw new IllegalArgumentException("ZJH locked version/snapshot mismatch");
        XqpJinhuaProfile profile = newer ? XqpJinhuaProfile.read(source.get(XqpJinhuaProfile.SNAPSHOT_KEY)) : null;
        Object rawSchema = source.get("schemaVersion");
        int schemaVersion = rawSchema == null ? 1 : number(source, "schemaVersion").intValue();
        if (newer ? schemaVersion != SCHEMA_VERSION : schemaVersion != 1 && schemaVersion != 2 && schemaVersion != SCHEMA_VERSION) {
            throw new IllegalArgumentException("unsupported ZJH snapshot schemaVersion: " + schemaVersion);
        }
        long randomSeed = number(source, "randomSeed").longValue();
        Map<?, ?> seats = map(source, "seats");
        long seatSeed = schemaVersion == 1
                ? mixSeatSeed(randomSeed ^ SEAT_RANDOM_DOMAIN_HASH)
                : number(source, "seatRandomSeed").longValue();
        ZjhRules restoredRules = source.get("rules") instanceof Map<?, ?> ruleMap
                ? ZjhRules.from(stringObjectMap(ruleMap))
                : ZjhRules.from(Map.of("seatLimit", number(source, "seatLimit").intValue()));
        ZjhTable table = new ZjhTable(roomId, number(source, "ownerId").longValue(),
                restoredRules, randomSeed, seatSeed, profile);
        Map<Integer, Map<?, ?>> restoredSeats = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : seats.entrySet()) {
            int seat = Integer.parseInt(String.valueOf(entry.getKey()));
            if (seat < 0 || seat >= restoredRules.seatLimit()
                    || restoredSeats.putIfAbsent(seat, requireMap(entry.getValue(), "seat")) != null) {
                throw new IllegalArgumentException("invalid ZJH snapshot seat");
            }
        }
        List<Integer> joinOrder;
        if (schemaVersion == SCHEMA_VERSION) {
            joinOrder = integerList(source.get("seatJoinOrder"));
            if (joinOrder.size() != restoredSeats.size()
                    || !Set.copyOf(joinOrder).equals(restoredSeats.keySet())) {
                throw new IllegalArgumentException("invalid ZJH snapshot seatJoinOrder");
            }
        } else {
            if (restoredSeats.size() > 1) {
                throw new IllegalArgumentException("ZJH v1/v2 multi-seat join order is unavailable");
            }
            joinOrder = List.copyOf(restoredSeats.keySet());
        }
        for (Integer seat : joinOrder) {
            Map<?, ?> value = restoredSeats.get(seat);
            table.players.put(seat, ((Number) value.get("playerId")).longValue());
            table.hands.put(seat, integerList(value.get("cards")));
            if (Boolean.TRUE.equals(value.get("active"))) table.activeSeats.add(seat);
            if (Boolean.TRUE.equals(value.get("looked"))) table.lookedSeats.add(seat);
            if (Boolean.TRUE.equals(value.get("comparedOut"))) table.comparedOutSeats.add(seat);
            Object committedBet = value.get("committedBet");
            if (committedBet instanceof Number number) table.committedBets.put(seat, number.longValue());
            Object preBet = value.get("preBet");
            if (preBet instanceof Number number && number.intValue() > 0) table.preBets.put(seat, number.intValue());
        }
        table.seatRandomSequence = schemaVersion == 1 ? table.players.size()
                : number(source, "seatRandomSequence").longValue();
        if (table.seatRandomSequence < table.players.size()) {
            throw new IllegalArgumentException("invalid ZJH seatRandomSequence");
        }
        // Old readySeats were auto-filled by sit; never import them as manual evidence.
        if (source.containsKey("explicitReadySeats")) {
            table.readySeats.addAll(integerList(source.get("explicitReadySeats")));
            if (!table.players.keySet().containsAll(table.readySeats))
                throw new IllegalArgumentException("invalid ZJH explicitReadySeats");
        }
        table.state = com.aoo.bcg.gamespi.StrictEnumDecoder.byName(State.class, String.valueOf(source.get("state")));
        table.operatorSeat = number(source, "operatorSeat").intValue();
        table.bettingRound = optionalNumber(source, "bettingRound", 0).intValue();
        table.actionsInRound = optionalNumber(source, "actionsInRound", 0).intValue();
        table.pot = optionalNumber(source, "pot", 0).longValue();
        table.currentBlindBet = optionalNumber(source, "currentBlindBet", restoredRules.baseBet()).intValue();
        table.readVote(source);
        table.stateVersion = optionalNumber(source, "stateVersion", 0).longValue();
        table.operationDeadlineEpochMillis = optionalNumber(source, "operationDeadlineEpochMillis", 0).longValue();
        table.roundNo = optionalNumber(source, "roundNo", 0).intValue();
        Object cumulative = source.get("cumulativeScoreDeltas");
        if (cumulative instanceof Map<?, ?> values) values.forEach((playerId, score) -> {
            if (!(score instanceof Number number)) throw new IllegalArgumentException("invalid cumulative score snapshot");
            table.cumulativeScoreDeltas.put(Long.parseLong(String.valueOf(playerId)), number.longValue());
        });
        if (newer) {
            var lockedMatch = stringObjectMap(map(source, "xqpFixedMatch"));
            Object lockedRoundLimit = lockedMatch.get("roundLimit");
            if (!XQP_FIXED_ROUND_MODE.equals(lockedMatch.get("mode")) || !(lockedRoundLimit instanceof Number limit)
                    || limit.doubleValue() != restoredRules.totalRounds() || table.roundNo < 0
                    || table.roundNo > restoredRules.totalRounds()
                    || (table.state == State.FINISHED && table.roundNo != restoredRules.totalRounds())
                    || (table.state == State.ROUND_FINISHED && table.roundNo >= restoredRules.totalRounds()))
                throw new IllegalArgumentException("金花固定整桌局数与归档不一致");
            var cursor = stringObjectMap(map(source, "xqpTurnCursor"));
            List<Integer> compared = integerList(source.get("xqpComparedSeats"));
            List<Integer> survivors = integerList(source.get("xqpShowdownSurvivors"));
            boolean finished = table.state == State.ROUND_FINISHED || table.state == State.FINISHED;
            if (!table.players.keySet().containsAll(compared) || !compared.containsAll(table.comparedOutSeats)
                    || !table.players.keySet().containsAll(survivors) || (finished && (survivors.isEmpty()
                    || !survivors.containsAll(table.activeSeats))) || (!finished && !survivors.isEmpty()))
                throw new IllegalArgumentException("invalid XQP Jinhua disclosure snapshot");
            table.xqpComparedSeats.addAll(compared);
            table.xqpShowdownSurvivors.addAll(survivors);
            table.xqpBanker = number(cursor, "banker").intValue();
            table.xqpRawRound = number(cursor, "rawRound").intValue();
            table.xqpNextBanker = number(cursor, "nextBanker").intValue();
            table.xqpLastFullBet = number(cursor, "lastFullBet").longValue();
            if (table.xqpLastFullBet < 0 || (table.state != State.WAITING && !table.players.containsKey(table.xqpBanker))
                    || (table.state == State.PLAYING && (!table.activeSeats.contains(table.operatorSeat)
                    || table.xqpTurn().displayRound() != table.bettingRound)))
                throw new IllegalArgumentException("invalid XQP Jinhua turn cursor");
        }
        return table;
    }

    private static Number number(Map<String, Object> source, String key) {
        Object value = source.get(key);
        if (!(value instanceof Number number)) throw new IllegalArgumentException("missing numeric snapshot field: " + key);
        return number;
    }
    private static Number optionalNumber(Map<String, Object> source, String key, Number fallback) {
        Object value = source.get(key);
        return value instanceof Number number ? number : fallback;
    }
    private static Map<?, ?> map(Map<String, Object> source, String key) { return requireMap(source.get(key), key); }
    private static Map<?, ?> requireMap(Object value, String key) {
        if (!(value instanceof Map<?, ?> result)) throw new IllegalArgumentException("missing map snapshot field: " + key);
        return result;
    }
    private static Map<String, Object> stringObjectMap(Map<?, ?> source) {
        Map<String, Object> result = new LinkedHashMap<>();
        source.forEach((key, value) -> result.put(String.valueOf(key), value));
        return result;
    }
    private static List<Integer> integerList(Object value) {
        if (!(value instanceof java.util.Collection<?> values)) throw new IllegalArgumentException("invalid snapshot collection");
        List<Integer> result = new ArrayList<>();
        for (Object item : values) result.add(((Number) item).intValue());
        return result;
    }

    private static long mixSeatSeed(long value) {
        value ^= value >>> 30;
        value *= 0xbf58476d1ce4e5b9L;
        value ^= value >>> 27;
        value *= 0x94d049bb133111ebL;
        return value ^ (value >>> 31);
    }

    private void advanceAfterAction(int previousSeat) {
        if (usesXqpProfile()) {
            if (activeSeats.size() == 1) {
                finishXqpRound(activeSeats.get(0));
                return;
            }
            var cursor = xqpRules.advance(xqpTurn(), Set.copyOf(activeSeats));
            operatorSeat = cursor.actor();
            xqpRawRound = cursor.rawRound();
            bettingRound = cursor.displayRound();
            if (xqpRules.endsRound(cursor, activeSeats.size())) {
                int winner = activeSeats.stream().min(Integer::compareTo).orElseThrow();
                for (int contender : activeSeats)
                    if (XqpJinhuaHandOrder.compare(hands.get(contender), hands.get(winner)) > 0) winner = contender;
                finishXqpRound(winner);
            } else touchDeadline();
            return;
        }
        if (activeSeats.size() <= 1) {
            operatorSeat = activeSeats.isEmpty() ? -1 : activeSeats.get(0);
            state = roundNo >= rules.totalRounds() ? State.FINISHED : State.ROUND_FINISHED;
            operationDeadlineEpochMillis = 0;
            accumulateFinishedRound();
            return;
        }
        actionsInRound++;
        if (actionsInRound >= activeSeats.size()) {
            actionsInRound = 0;
            bettingRound++;
        }
        operatorSeat = nextActiveSeatAfter(previousSeat);
        touchDeadline();
        applyQueuedPreBets();
    }

    private void finishXqpRound(int winner) {
        xqpShowdownSurvivors.addAll(activeSeats);
        activeSeats.removeIf(seat -> seat != winner);
        xqpNextBanker = winner;
        operatorSeat = winner;
        state = roundNo >= rules.totalRounds() ? State.FINISHED : State.ROUND_FINISHED;
        operationDeadlineEpochMillis = 0;
        accumulateFinishedRound();
    }

    /** Finds the clockwise successor by seat number, regardless of random join order. */
    private int nextActiveSeatAfter(int previousSeat) {
        int next = Integer.MAX_VALUE;
        int first = Integer.MAX_VALUE;
        for (Integer seat : activeSeats) {
            first = Math.min(first, seat);
            if (seat > previousSeat) next = Math.min(next, seat);
        }
        return next == Integer.MAX_VALUE ? first : next;
    }

    /**
     * 预下注是服务端权威动作：轮到座位时自动入池。若玩家看牌后最低下注翻倍导致预设值失效，
     * 只清除该预设并保留其正常操作机会，不替玩家猜测新的下注额。
     */
    private void applyQueuedPreBets() {
        while (state == State.PLAYING) {
            Integer amount = preBets.remove(operatorSeat);
            if (amount == null) return;
            int minimum = minimumBet(operatorSeat);
            if (amount < minimum || amount > rules.maximumBet()) {
                stateVersion++;
                touchDeadline();
                return;
            }
            int automaticSeat = operatorSeat;
            committedBets.merge(automaticSeat, (long) amount, Math::addExact);
            pot = Math.addExact(pot, amount);
            currentBlindBet = Math.max(currentBlindBet, lookedSeats.contains(automaticSeat) ? amount / 2 : amount);
            stateVersion++;
            advanceAfterAction(automaticSeat);
        }
    }

    private void requireTurn(int seatId) {
        requireState(State.PLAYING);
        if (operatorSeat != seatId) throw new IllegalStateException("not operator seat");
    }

    private int minimumBet(int seatId) {
        if (usesXqpProfile()) return state == State.PLAYING
                ? Math.toIntExact(xqpRules.betRange(xqpTurn(), xqpLastFullBet, lookedSeats.contains(seatId)).minimum())
                : rules.baseBet();
        return Math.multiplyExact(currentBlindBet, lookedSeats.contains(seatId) ? 2 : 1);
    }

    private void requireActiveSeat(int seatId) {
        requireState(State.PLAYING);
        if (!activeSeats.contains(seatId)) throw new IllegalStateException("seat is not active");
    }

    private void touchDeadline() {
        operationDeadlineEpochMillis = Math.addExact(Instant.now().toEpochMilli(), rules.operationSeconds() * 1000L);
    }

    private void requireState(State expected) {
        if (state != expected) throw new IllegalStateException("expected " + expected + " but was " + state);
    }

    public long roomId() { return roomId; }
    public long ownerId() { return ownerId; }
    public long randomSeed() { return random.seed(); }
    public synchronized State state() { return state; }
    public synchronized int operatorSeat() { return operatorSeat; }
    public ZjhRules rules() { return rules; }
    public synchronized int bettingRound() { return bettingRound; }
    public synchronized long pot() { return pot; }
    public synchronized long committedBet(int seatId) { return committedBets.getOrDefault(seatId, 0L); }
    public synchronized Map<Integer, Long> committedBets() { return Map.copyOf(committedBets); }
    public synchronized int winnerBonusPerOpponent() {
        Integer winner = winnerSeat();
        if (winner == null) throw new IllegalStateException("round is not finished");
        List<Integer> cards = hands.get(winner);
        int type = ZjhGameLogic.GetCardType(new ArrayList<>(cards));
        if (type == ZjhGameLogic.ZJH_PAOZI) {
            boolean aaa = cards.stream().allMatch(card -> ZjhGameLogic.GetCardValue(card) == 14);
            int rate = aaa ? rules.aaaBonus() : rules.leopardBonus();
            return usesXqpProfile() ? Math.toIntExact(xqpRules.bonusPoints(rate)) : rate;
        }
        if (type != ZjhGameLogic.ZJH_SHUNJIN) return 0;
        return usesXqpProfile() ? Math.toIntExact(xqpRules.bonusPoints(rules.straightFlushBonus())) : rules.straightFlushBonus();
    }
    private void accumulateFinishedRound() {
        finishedRoundDeltas().forEach((actor,delta)->cumulativeScoreDeltas.merge(actor,delta,Math::addExact));
    }

    synchronized Map<Long,Long> finishedRoundDeltas(){
        Map<Long,Long> deltas=new LinkedHashMap<>();
        Integer winner = winnerSeat();
        if (winner == null) throw new IllegalStateException("finished round has no winner");
        int winnerBonus = winnerBonusPerOpponent();
        long winnerDelta = pot - committedBet(winner);
        for (Map.Entry<Integer, Long> seat : players.entrySet()) {
            if (seat.getKey().equals(winner)) continue;
            long loss = Math.negateExact(Math.addExact(committedBet(seat.getKey()), winnerBonus));
            deltas.put(seat.getValue(),loss);
            winnerDelta = Math.addExact(winnerDelta, winnerBonus);
        }
        deltas.put(players.get(winner),winnerDelta);
        return Map.copyOf(deltas);
    }
    public synchronized Map<Long, Long> cumulativeScoreDeltas() { return Map.copyOf(cumulativeScoreDeltas); }
    public synchronized long stateVersion() { return stateVersion; }
    public synchronized int roundNo() { return roundNo; }
}
