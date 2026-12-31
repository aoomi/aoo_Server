package business.global.pk.zjh;

import com.aoo.bcg.common.random.GameRandomSource;
import com.aoo.bcg.common.random.SeededGameRandomSource;
import com.aoo.bcg.common.reconnect.CardPerspective;
import com.aoo.bcg.common.room.AuthoritativeRandomSeatAllocator;

import com.aoo.bcg.common.settlement.SettlementEntry;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Optional;
import com.aoo.bcg.gamespi.FirstRoundReadiness;
import com.aoo.bcg.gamespi.AutomaticNextRoundAuthority;
import com.aoo.bcg.gamespi.RoundSettlementPresentation;
import com.aoo.bcg.common.concurrency.RoomTrusteeClock;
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
    private final ZjhRules rules;
    private final GameRandomSource random;
    private int dealsConsumed;
    private final long seatRandomSeed;
    private long seatRandomSequence;
    private final Map<Integer, Long> players = new LinkedHashMap<>();
    private final Map<Integer, List<Integer>> hands = new LinkedHashMap<>();
    private final Set<Integer> readySeats = new LinkedHashSet<>();
    private final Set<Integer> lookedSeats = new LinkedHashSet<>();
    private final Set<Integer> comparedOutSeats = new LinkedHashSet<>();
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
    private final RoomTrusteeClock trustee = new RoomTrusteeClock();
    // Snapshots written before the 5000 lock keep the original popup and dwell.
    private RoundSettlementPresentation presentation = RoundSettlementPresentation.POPUP;
    RoundSettlementPresentation presentation() { return presentation; }
    void bindOpeningRules(Map<String,Object> locked) {
        if (locked.containsKey(RoomTrusteeClock.LOCK)) {
            trustee.read(Map.of(RoomTrusteeClock.LOCK, locked.get(RoomTrusteeClock.LOCK)));
        }
        presentation = RoundSettlementPresentation.fromLockedMode(locked.get("settlementPresentation"),
                RoundSettlementPresentation.FLOATING);
    }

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
        if (roomId <= 0 || ownerId <= 0) throw new IllegalArgumentException("invalid room identity");
        int seatLimit = rules.seatLimit();
        this.roomId = roomId;
        this.ownerId = ownerId;
        this.seatLimit = seatLimit;
        this.rules = rules;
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

    public synchronized void start() {
        requireState(State.WAITING);
        if (!firstRoundReady()) throw new IllegalStateException("ZJH_FIRST_ROUND_NOT_READY");
        roundNo = 1;
        beginRound();
    }

    public synchronized void continueRound() {
        requireState(State.ROUND_FINISHED);
        // Historical frames without a round number remain readable. They cannot
        // authorize a new deal because the stream position is unknown.
        if (roundNo < 1 || roundNo >= rules.totalRounds()) throw new IllegalStateException("invalid prior round");
        roundNo++;
        beginRound();
    }

    private void beginRound() {
        hands.clear(); activeSeats.clear(); lookedSeats.clear(); comparedOutSeats.clear();
        committedBets.clear(); preBets.clear();
        // Seats cannot change after start. A restored stream starts at zero.
        // Replay only on the next deal, never on a view, command or replay restore.
        // The bounded round number and locked join order cover old snapshots too.
        while (dealsConsumed < roundNo) {
            weightedDeal();
            dealsConsumed++;
        }
        activeSeats.addAll(players.keySet());
        for (Integer seat : activeSeats) committedBets.put(seat, (long) rules.baseBet());
        pot = Math.multiplyExact((long) activeSeats.size(), rules.baseBet());
        currentBlindBet = rules.baseBet();
        bettingRound = 1;
        actionsInRound = 0;
        operatorSeat = activeSeats.get(0);
        state = State.PLAYING;
        stateVersion++;
        touchDeadline();
    }

    private void weightedDeal() {
        ZjhSetCard deck = new ZjhSetCard(random);
        deck.onXiPai();
        ArrayList<Integer> pool = new ArrayList<>(players.size() * 3);
        for (int index = 0; index < players.size(); index++) pool.addAll(deck.popList(3));

        int[] cumulativeWeights = new int[DEAL_TYPE_WEIGHTS.length];
        int totalWeight = 0;
        for (int index = 0; index < DEAL_TYPE_WEIGHTS.length; index++) {
            totalWeight += DEAL_TYPE_WEIGHTS[index];
            cumulativeWeights[index] = totalWeight;
        }

        for (Integer seat : players.keySet()) {
            int roll = random.nextInt(totalWeight);
            int targetIndex = 0;
            while (roll >= cumulativeWeights[targetIndex]) targetIndex++;
            for (int attempt = 0; attempt < 1000; attempt++) {
                ArrayList<Integer> hand = new ArrayList<>(3);
                for (int card = 0; card < 3; card++) hand.add(pool.remove(random.nextInt(pool.size())));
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

    synchronized int nativeSettledRound() {
        return winnerSeat() == null ? 0 : roundNo;
    }

    synchronized Optional<AutomaticNextRoundAuthority.SettledRound> nextRoundOffer() {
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
        requireTurn(seatId);
        requireManual(seatId);
        trustee.manual(seatId);
        applyFold(seatId);
    }

    private void applyFold(int seatId) {
        activeSeats.remove(Integer.valueOf(seatId));
        preBets.remove(seatId);
        stateVersion++;
        advanceAfterAction(seatId);
    }

    public synchronized void look(int seatId) {
        requireTurn(seatId);
        requireManual(seatId);
        if (bettingRound <= rules.mustBlindRounds()) throw new IllegalStateException("must remain blind in this betting round");
        if (!lookedSeats.add(seatId)) throw new IllegalStateException("cards already viewed");
        trustee.manual(seatId);
        stateVersion++;
        touchDeadline();
    }

    public synchronized long bet(int seatId, int amount) {
        requireTurn(seatId);
        int minimum = minimumBet(seatId);
        if (amount < minimum || amount > rules.maximumBet()) throw new IllegalArgumentException("bet outside allowed range");
        requireManual(seatId);
        applyBet(seatId, amount);
        advanceAfterAction(seatId);
        return pot;
    }

    private void commitChips(int seatId, int amount) {
        long total = Math.addExact(pot, amount);
        committedBets.merge(seatId, (long) amount, Math::addExact);
        pot = total;
    }

    private void applyBet(int seatId, int amount) {
        commitChips(seatId, amount);
        // A player-selected pre-bet counts only when it legally takes effect.
        trustee.manual(seatId);
        currentBlindBet = Math.max(currentBlindBet, lookedSeats.contains(seatId) ? amount / 2 : amount);
        preBets.remove(seatId);
        stateVersion++;
    }

    public synchronized void preBet(int seatId, int amount) {
        requireActiveSeat(seatId);
        if (seatId == operatorSeat) throw new IllegalStateException("cannot preBet on own turn");
        if (amount < minimumBet(seatId) || amount > rules.maximumBet()) throw new IllegalArgumentException("preBet outside allowed range");
        requireManual(seatId);
        preBets.put(seatId, amount);
        stateVersion++;
    }

    private void requireManual(int seat) {
        if (trustee.hosted(seat)) throw new IllegalStateException("cancel hosting before acting");
    }

    synchronized boolean usesTrusteeClock() { return trustee.enabled(); }
    synchronized long operationDeadlineMillis() { return operationDeadlineEpochMillis; }

    synchronized boolean expireTurn(Instant now) {
        if (!trustee.enabled() || state != State.PLAYING || operationDeadlineEpochMillis <= 0
                || now.toEpochMilli() < operationDeadlineEpochMillis) return false;
        int seat = operatorSeat;
        requireTurn(seat);
        // Each timeout folds once. Only the common clock decides when the seat is hosted.
        trustee.expired(seat);
        applyFold(seat);
        return true;
    }

    synchronized void cancelHosting(int seat, long player, Map<String,Object> payload, Object expected) {
        if (!ownsSeat(player, seat) || (state != State.PLAYING && state != State.ROUND_FINISHED)
                || !payload.equals(Map.of("trusteeship", false)) || expected == null)
            throw new SecurityException("invalid trustee cancellation");
        trustee.cancel(seat, Map.of("trusteeship", false, "expectedStateVersion", expected), stateVersion);
        stateVersion++;
        if (state == State.PLAYING && seat == operatorSeat) touchDeadline();
    }

    /** Client timeout messages have no authority to advance the table. */
    public synchronized void timeout(int seatId, long nowEpochMillis) {
        requireTurn(seatId);
        if (nowEpochMillis < operationDeadlineEpochMillis) throw new IllegalStateException("operation deadline has not elapsed");
        throw new IllegalStateException("ZJH timeout requires manual operation");
    }

    public synchronized int compare(int seatId, int targetSeatId) {
        requireTurn(seatId);
        if (bettingRound < rules.compareStartRound()) throw new IllegalStateException("compare is not available in this betting round");
        if (seatId == targetSeatId || !activeSeats.contains(targetSeatId)) throw new IllegalArgumentException("invalid compare target");
        int compareCost = minimumBet(seatId);
        if (compareCost > rules.maximumBet()) throw new IllegalStateException("compare cost exceeds maximum bet");
        requireManual(seatId);
        trustee.manual(seatId);
        commitChips(seatId, compareCost);
        boolean operatorWins = ZjhGameLogic.CompareCard(hands.get(seatId), hands.get(targetSeatId));
        int loser = operatorWins ? targetSeatId : seatId;
        activeSeats.remove(Integer.valueOf(loser));
        comparedOutSeats.add(loser);
        preBets.remove(loser);
        stateVersion++;
        advanceAfterAction(seatId);
        return loser;
    }

    public synchronized List<Integer> handView(long authenticatedPlayerId, int seatId) {
        Long owner = players.get(seatId);
        if (owner == null) throw new IllegalArgumentException("seat not found");
        boolean visible = state == State.ROUND_FINISHED || state == State.FINISHED
                || (owner == authenticatedPlayerId && lookedSeats.contains(seatId));
        return CardPerspective.hand(hands.getOrDefault(seatId, List.of()), visible);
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
            seats.put(seatId, Map.of("playerId", entry.getValue(),
                    "cards", handView(viewerPlayerId, seatId),
                    "cardCount", hands.getOrDefault(seatId, List.of()).size(),
                    "active", activeSeats.contains(seatId), "ready", readySeats.contains(seatId),
                    "looked", lookedSeats.contains(seatId), "comparedOut", comparedOutSeats.contains(seatId),
                    "committedBet", committedBets.getOrDefault(seatId, 0L),
                    "preBet", entry.getValue() == viewerPlayerId ? preBets.getOrDefault(seatId, 0) : 0));
        }
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("gameCode", ZjhGameProvider.GAME_CODE);
        view.put("playVersion", ZjhGameProvider.PLAY_VERSION);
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
        view.put("settlementPresentation", presentation.name());
        view.put("operatorSeat", operatorSeat);
        view.put("bettingRound", bettingRound);
        view.put("compareStartRound", rules.compareStartRound());
        view.put("mustBlindRounds", rules.mustBlindRounds());
        view.put("baseBet", rules.baseBet());
        view.put("maximumBet", rules.maximumBet());
        view.put("minimumBet", players.containsValue(viewerPlayerId) ? minimumBet(seatOf(viewerPlayerId)) : currentBlindBet);
        view.put("pot", pot);
        view.put("operationDeadlineEpochMillis", operationDeadlineEpochMillis);
        view.put("stateVersion", stateVersion);
        view.put("winnerSeat", winnerSeat() == null ? -1 : winnerSeat());
        view.put("seats", Map.copyOf(seats));
        view.put("commonRoom", commonRoomPublicView(viewerPlayerId).asMap());
        trustee.view(view, seatOf(viewerPlayerId));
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
        snapshot.put("settlementPresentation", presentation.name());
        trustee.save(snapshot);
        return Map.copyOf(snapshot);
    }

    public synchronized Map<String, Object> authoritativeState() { return authoritativeSnapshot(); }

    static ZjhTable restore(long roomId, Map<String, Object> source) {
        Object rawSchema = source.get("schemaVersion");
        int schemaVersion = rawSchema == null ? 1 : number(source, "schemaVersion").intValue();
        if (schemaVersion != 1 && schemaVersion != 2 && schemaVersion != SCHEMA_VERSION) {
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
                restoredRules, randomSeed, seatSeed);
        table.trustee.read(source);
        table.presentation = RoundSettlementPresentation.fromLockedMode(source.get("settlementPresentation"),
                RoundSettlementPresentation.POPUP);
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
        table.stateVersion = optionalNumber(source, "stateVersion", 0).longValue();
        table.operationDeadlineEpochMillis = optionalNumber(source, "operationDeadlineEpochMillis", 0).longValue();
        Number round = source.containsKey("roundNo") ? number(source, "roundNo") : 0;
        table.roundNo = round.intValue();
        if (round.doubleValue() != table.roundNo || table.roundNo < 0 || table.roundNo > restoredRules.totalRounds()
                || (table.state == State.WAITING && table.roundNo != 0)) {
            throw new IllegalArgumentException("invalid ZJH snapshot roundNo");
        }
        Object cumulative = source.get("cumulativeScoreDeltas");
        if (cumulative instanceof Map<?, ?> values) values.forEach((playerId, score) -> {
            if (!(score instanceof Number number)) throw new IllegalArgumentException("invalid cumulative score snapshot");
            table.cumulativeScoreDeltas.put(Long.parseLong(String.valueOf(playerId)), number.longValue());
        });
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
        if (activeSeats.size() <= 1) {
            operatorSeat = activeSeats.isEmpty() ? -1 : activeSeats.get(0);
            state = roundNo >= rules.totalRounds() ? State.FINISHED : State.ROUND_FINISHED;
            operationDeadlineEpochMillis = 0;
            accumulateFinishedRound();
            return;
        }
        // Each pass consumes one queued bet or stops on a player's decision.
        while (true) {
            actionsInRound++;
            if (actionsInRound >= activeSeats.size()) {
                actionsInRound = 0;
                bettingRound++;
            }
            operatorSeat = nextActiveSeatAfter(previousSeat);
            touchDeadline();
            Integer amount = preBets.get(operatorSeat);
            if (amount == null) return;
            if (amount < minimumBet(operatorSeat) || amount > rules.maximumBet()) {
                // An obsolete pre-bet clears without losing the current turn.
                preBets.remove(operatorSeat);
                stateVersion++;
                return;
            }
            applyBet(operatorSeat, amount);
            previousSeat = operatorSeat;
        }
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

    private void requireTurn(int seatId) {
        requireState(State.PLAYING);
        if (operatorSeat != seatId) throw new IllegalStateException("not operator seat");
    }

    private int minimumBet(int seatId) {
        return Math.multiplyExact(currentBlindBet, lookedSeats.contains(seatId) ? 2 : 1);
    }

    private void requireActiveSeat(int seatId) {
        requireState(State.PLAYING);
        if (!activeSeats.contains(seatId)) throw new IllegalStateException("seat is not active");
    }

    private void touchDeadline() {
        long now = Instant.now().toEpochMilli();
        operationDeadlineEpochMillis = trustee.deadlineMillis(operatorSeat, rules.operationSeconds(), now)
                .orElseGet(() -> Math.addExact(now, rules.operationSeconds() * 1000L));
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
        int type = ZjhGameLogic.GetCardType(cards);
        if (type == ZjhGameLogic.ZJH_PAOZI) {
            boolean aaa = cards.stream().allMatch(card -> ZjhGameLogic.GetCardValue(card) == 14);
            return aaa ? rules.aaaBonus() : rules.leopardBonus();
        }
        return type == ZjhGameLogic.ZJH_SHUNJIN ? rules.straightFlushBonus() : 0;
    }
    private void accumulateFinishedRound() {
        finishedRoundDeltas().forEach((actor,delta)->cumulativeScoreDeltas.merge(actor,delta,Math::addExact));
    }

    synchronized List<SettlementEntry> finishedRoundEntries() {
        Integer winner = winnerSeat();
        if (winner == null) throw new IllegalStateException("finished round has no winner");
        long bonus = winnerBonusPerOpponent();
        List<SettlementEntry> entries = new ArrayList<>(players.size());
        for (var seat : Map.copyOf(players).entrySet()) {
            if (!seat.getKey().equals(winner)) {
                entries.add(roundEntry(seat.getValue(), Math.negateExact(committedBet(seat.getKey())), -bonus));
            }
        }
        entries.add(roundEntry(players.get(winner), Math.subtractExact(pot, committedBet(winner)),
                Math.multiplyExact(bonus, players.size() - 1)));
        return List.copyOf(entries);
    }

    private static SettlementEntry roundEntry(long playerId, long base, long bonus) {
        return new SettlementEntry(playerId, Math.addExact(base, bonus), Map.of("quanguo2997", base, "xi", bonus));
    }

    synchronized Map<Long, Long> finishedRoundDeltas() {
        Map<Long, Long> deltas = new LinkedHashMap<>();
        for (var entry : finishedRoundEntries()) deltas.put(entry.playerId(), entry.scoreDelta());
        return Map.copyOf(deltas);
    }

    public synchronized Map<Long, Long> cumulativeScoreDeltas() { return Map.copyOf(cumulativeScoreDeltas); }
    public synchronized long stateVersion() { return stateVersion; }
    public synchronized int roundNo() { return roundNo; }
}
