package com.aoo.bcg.poker;

import com.aoo.bcg.common.dissolve.DissolveDecision;
import com.aoo.bcg.common.dissolve.DissolveVoteState;
import com.aoo.bcg.common.random.SeededGameRandomSource;
import com.aoo.bcg.gamespi.*;
import com.aoo.bcg.gamespi.time.*;
import java.time.Duration;
import java.util.*;

/** 跑得快唯一权威房间状态机。生命周期、座位、轮转、牌权、超时、重连、回放和解散均在此闭环； 地方牌型与算分只能经 PdkVariantPolicy 注入，避免形成地区状态机或反向依赖。 */
  public final class PokerAuthoritativeSession
    implements NewRoundArchive, AuthoritativeGameSession, com.aoo.bcg.gamespi.WaitingSeatAuthority, DevelopmentActionPlanner,
        CommonRoomPublicViewProvider,
        RoomLifecycleAuthority,
        ParticipantPresenceAuthority,
        RoomAdmissionAuthority, ScoredRoundAuthority, AutomaticNextRoundAuthority, com.aoo.bcg.common.room.RoomOwnerBinding.Bound {
    private final com.aoo.bcg.common.room.RoomOwnerBinding.Scope scopeBinding = new com.aoo.bcg.common.room.RoomOwnerBinding.Scope();
    @Override public com.aoo.bcg.common.room.RoomOwnerBinding.Scope roomScope() { return scopeBinding; }
    @Override public long roomCreator() { return ownerId; }

  @Override public synchronized RoomSocialDispatch.Roster roomSocialRoster(Map<String,Object> authorityState) {
    var governance = family.rules().config().advancedRules().governance();
    return new RoomSocialDispatch.Roster(players, observers.values(),
        governance.textChatEnabled(), governance.interactionEnabled());
  }

  private static final System.Logger LOGGER = System.getLogger(PokerAuthoritativeSession.class.getName());
  private static final Map<String, Boolean> DEFAULT_UI_CAPABILITIES =
      Map.of("addDouble", false, "robDoor", false, "openCard", false, "manualStart", false);
  private static final Duration DISSOLVE_VOTE_TIMEOUT = Duration.ofSeconds(120);
  private static final Duration FLOATING_SETTLEMENT_NEXT_ROUND_DELAY =
      com.aoo.bcg.gamespi.RoundSettlementPresentation.FLOATING.displayDuration();
  private static final Set<String> PUBLISHED_PDK_VERSIONS = java.util.stream.Stream.concat(
      java.util.stream.IntStream.rangeClosed(2001,2028)
        .mapToObj(GameIdentityPolicy::currentById).flatMap(Optional::stream)
        .filter(id -> "poker:pao-de-kuai".equals(id.family()))
        .map(GameIdentityPolicy.PublishedIdentity::playVersion),
      java.util.stream.Stream.concat(java.util.stream.Stream.of(com.aoo.bcg.gamespi.ChengduPdkIdentity.LEGACY_VERSION),
        com.aoo.bcg.gamespi.ChengduPdkIdentity.VARIANTS.stream().map(com.aoo.bcg.gamespi.ChengduPdkIdentity::version)))
      .collect(java.util.stream.Collectors.toUnmodifiableSet());
  private final long roomId, seed;
  /** Seed used by the current dealt round; persisted for recovery and audit. */
  private long currentRoundSeed;
  /** Monotonic deal identity, including an aborted pre-deal dealer competition. */
  private long shuffleSequence;
  private final long ownerId;
  private final int seatLimit, roundLimit;
  private Integer previousWinnerSeat;
  private final PdkVariantPolicy policy;
  private final PaoDeKuaiFamily family;
  private final Map<String,Object> lockedRuleOptions;

  PaoDeKuaiFamily family() { return family; }
  private final Map<Integer, Long> players = new LinkedHashMap<>(),
      observers = new LinkedHashMap<>();
  private final Set<Integer> readySeats = new LinkedHashSet<>(),
      continueSeats = new LinkedHashSet<>(),
      competeRespondedSeats = new LinkedHashSet<>(),
      hostingSeats = new LinkedHashSet<>();
  private final Map<Integer, Integer> plays = new LinkedHashMap<>(),
      bombs = new LinkedHashMap<>(),
      playedCardCounts = new LinkedHashMap<>(),
      initialPatternCounts = new LinkedHashMap<>(),
      missedOperations = new LinkedHashMap<>();
  /** Exact server-evaluated opening patterns used by settlement presentation. */
  private final Map<Integer, List<String>> initialPatternsBySeat = new LinkedHashMap<>();
  private final Map<Integer, Long> totalScores = new LinkedHashMap<>();
  private final Map<Integer, List<Integer>> playedCardsBySeat = new LinkedHashMap<>();
  /** Room-owner pre-deal selection. Consumed atomically when the next round starts. */
  private final Map<Integer, List<Integer>> selectedInitialHands = new LinkedHashMap<>();
  private final Map<Long, Long> offlineSinceEpochMillis = new LinkedHashMap<>();
  private final Map<Long, RoomAdmissionAuthority.Admission> admissions = new LinkedHashMap<>();
  private final List<Object> events = new ArrayList<>();
  private final List<CardCombination> playedCards = new ArrayList<>();
  private final List<Map<String, Object>> playHistory = new ArrayList<>();
  /** Ordered, reconnect-safe operation ledger; the table snapshot is projected only from this ledger and PokerTurnState. */
  private final List<Map<String, Object>> tableOperations = new ArrayList<>();
  private final List<Integer> undealtCards = new ArrayList<>();
  private Integer activeRequiredFirstCard;
  private int initialLeadSeat = -1,
      bankerSeat = -1,
      directWinnerSeat = -1,
      jinHuaWinnerSeat = -1,
      competeDealerSeat = -1,
      competeCursor = -1,
      roundNo;
  private long scoredAtMillis;
  private boolean roundScored, competeDealerPhase, automaticNextRoundCancelled;
  private boolean referenceAutomaticOperation;
  private boolean openingPassPolicy;
  private boolean exactOpeningLocation;
  private boolean hallLocationAdmission;

  PokerAuthoritativeSession useOpeningLocation(Map<String,Object> locked) {
    // Only the server-authored same-location policy authorizes a zero threshold.
    var policy = family.rules().config().advancedRules().governance();
    hallLocationAdmission = policy.gpsAdmissionRequired()
        && locked.get("_openingRestrictionV1") instanceof Map<?,?> proof
        && Integer.valueOf(policy.gpsMinimumDistanceMeters()).equals(proof.get("meters"))
        && proof.get("ids") instanceof List<?> checked && checked.contains(50008301);
    exactOpeningLocation = policy.gpsAdmissionRequired() && policy.gpsMinimumDistanceMeters() == 0
        && locked.get("_openingRestrictionV1") instanceof Map<?,?> common
        && Integer.valueOf(0).equals(common.get("meters"))
        && common.get("ids") instanceof List<?> ids && ids.contains(50008301)
        && locked.get("roomRestriction") instanceof List<?> original && original.contains("same_location_blocked");
    return this;
  }
  private boolean manualPassWhenUnbeatable;

  PokerAuthoritativeSession useOpeningPassPolicy(boolean manualPassWhenUnbeatable) {
    openingPassPolicy = true;
    this.manualPassWhenUnbeatable = manualPassWhenUnbeatable;
    return this;
  }
  // Process-local proof only. A room restore/rebind must not invent continuous presence.
  private final Set<Long> connectedPopupParticipants = new HashSet<>();
  private int continuousPopupOfferRound;

  private PokerTurnState checkedResponseState;
  private boolean checkedResponseContainsLegalPlay;
  private PokerTurnState state;
  private final AuthoritativeTimeSource time = AuthoritativeTimeSource.systemUtc();
  // Independent of the per-turn timer. The published round duration is separate from turn expiry.
  private static final int PUBLISHED_ROUND_LIMIT_SECONDS = 86_400;
  private static final String ROUND_LIMIT_AT = "roundLimitAtEpochMillis";
  private boolean publishedRoundLimit;
  private long roundLimitAtEpochMillis;
  private OperationDeadline deadline = OperationDeadline.none();
  private OperationDeadline nextRoundDeadline = OperationDeadline.none();
  private long nextRoundDeadlineStateVersion = -1;
  private final OperationDeadlineArbiter arbiter = new OperationDeadlineArbiter();
  private final Map<Integer, Integer> winCounts = new LinkedHashMap<>(),
      loseCounts = new LinkedHashMap<>();
  private long stateVersion;
  // Only intervening off-turn trustee changes preserve a pending human gesture.
  private long preservedTurnVersion = -1;
  private long trickId;
  private DissolveVoteState dissolveVote;
  private boolean dissolved;
  private String dissolveReason = "";
  private final Map<Integer, Map<String, Object>> lastActions = new LinkedHashMap<>();

  public PokerAuthoritativeSession(
      long roomId, long ownerId, int seatLimit, long seed, PaoDeKuaiFamily family) {
    this(
        roomId,
        ownerId,
        seatLimit,
        seed,
        PdkVariantPolicy.standard(family),
        null,
        Integer.MAX_VALUE);
  }

  public PokerAuthoritativeSession(
      long roomId, long ownerId, int seatLimit, long seed, PaoDeKuaiFamily family, int roundLimit) {
    this(roomId, ownerId, seatLimit, seed, PdkVariantPolicy.standard(family), null, roundLimit);
  }

  public PokerAuthoritativeSession(
      long roomId, long ownerId, int seatLimit, long seed, PdkVariantPolicy policy) {
    this(roomId, ownerId, seatLimit, seed, policy, null, Integer.MAX_VALUE);
  }

  public PokerAuthoritativeSession(
      long roomId,
      long ownerId,
      int seatLimit,
      long seed,
      PdkVariantPolicy policy,
      int roundLimit) {
    this(roomId, ownerId, seatLimit, seed, policy, null, roundLimit);
  }

  private PokerAuthoritativeSession(
      long roomId,
      long ownerId,
      int seatLimit,
      long seed,
      PdkVariantPolicy policy,
      Integer previousWinnerSeat,
      int roundLimit) {
    if (roomId <= 0 || ownerId <= 0 || seatLimit < 2 || seatLimit > 4 || roundLimit <= 0)
      throw new IllegalArgumentException("invalid poker session");
    this.roomId = roomId;
    this.ownerId = ownerId;
    this.seatLimit = seatLimit;
    this.seed = seed;
    this.policy = Objects.requireNonNull(policy);
    this.family = policy.family();
    this.lockedRuleOptions = PdkPublishedRuleOptions.snapshot(family);
    this.previousWinnerSeat = previousWinnerSeat;
    this.roundLimit = roundLimit;
    players.put(0, ownerId);
    plays.put(0, 0);
    bombs.put(0, 0);
    playedCardCounts.put(0, 0);
    initialPatternCounts.put(0, 0);
    initialPatternsBySeat.put(0, List.of());
    missedOperations.put(0, 0);
    totalScores.put(0, 0L);
    ensureStatistics(0);
  }

  PokerAuthoritativeSession enablePublishedRoundLimit() {
    publishedRoundLimit = family.rules().config().advancedRules().governance().declaredRoundTimeoutSeconds()
        == PUBLISHED_ROUND_LIMIT_SECONDS;
    // Missing legacy timestamps must never be invented at restore time.
    if (!publishedRoundLimit || state == null || roundFinished() || competeDealerPhase || dissolved)
      roundLimitAtEpochMillis = 0;
    return this;
  }

  private void armPublishedRoundLimit() {
    if (publishedRoundLimit && roundLimitAtEpochMillis == 0L)
      roundLimitAtEpochMillis = Math.addExact(time.epochMillis(), Duration.ofSeconds(PUBLISHED_ROUND_LIMIT_SECONDS).toMillis());
  }

  private boolean publishedRoundLimitReached(java.time.Instant now) {
    return publishedRoundLimit && roundLimitAtEpochMillis > 0L && !dissolved
        && state != null && !competeDealerPhase && !roundFinished()
        && now.toEpochMilli() >= roundLimitAtEpochMillis
        && players.values().stream().anyMatch(id -> id > 0);
  }

  private void ensureStatistics(int seat) {
    winCounts.putIfAbsent(seat, 0);
    loseCounts.putIfAbsent(seat, 0);
  }

  @Override
  public synchronized CommonRoomPublicView commonRoomPublicView(long viewerPlayerId) {
    Integer viewerSeat = seatOfNullable(viewerPlayerId);
    List<CommonRoomPublicSeat> seats = new ArrayList<>(seatLimit);
    for (int seat = 0; seat < seatLimit; seat++) {
      Long playerId = players.get(seat);
      seats.add(
          playerId == null
              ? new CommonRoomPublicSeat(seat, false, null, null, null, null)
              : new CommonRoomPublicSeat(
                  seat, true, playerId, null, null, totalScores.getOrDefault(seat, 0L)));
    }
    return new CommonRoomPublicView(seatLimit, viewerSeat == null ? -1 : viewerSeat, seats);
  }

  private static void requireCurrentSnapshot(Map<String,Object> snapshot) {
    for (String field : List.of("stateVersion", "trickId", "shuffleSequence", "currentRoundSeed",
        "roundNo", "roundLimit", "bankerSeat", "initialLeadSeat")) {
      if (!(snapshot.get(field) instanceof Number))
        throw new IllegalStateException("missing current PDK field: " + field);
    }
    if (!(snapshot.get("variantPolicyId") instanceof String)
        || !(snapshot.get("roundScored") instanceof Boolean)
        || !(snapshot.get("readySeats") instanceof Collection<?>)
        || !(snapshot.get("players") instanceof Map<?,?>)
        || !(snapshot.get("operationDeadline") instanceof Map<?,?>)
        || !(snapshot.get("playedCardsBySeat") instanceof Map<?,?>)
        || !(snapshot.get("tableOperations") instanceof Collection<?>)
        || !(snapshot.get("undealtCards") instanceof Collection<?>)
        || !(snapshot.get("playHistory") instanceof Collection<?>))
      throw new IllegalStateException("invalid current PDK snapshot");
  }

  public static PokerAuthoritativeSession restore(Map<String, Object> s, PaoDeKuaiFamily family) {
    return restore(s, PdkVariantPolicy.standard(family));
  }

  public static PokerAuthoritativeSession restore(Map<String, Object> s, PdkVariantPolicy policy) {
    PaoDeKuaiFamily family = policy.family();
    if (!family.profile().version().equals(String.valueOf(s.get("ruleVersion")))
        || !family.ruleSnapshotKey().equals(String.valueOf(s.get("ruleSnapshotKey"))))
      throw new IllegalStateException("rule snapshot mismatch");
    if (family.usesXmlOpening()) requireCurrentSnapshot(s);
    if (s.containsKey("variantPolicyId")
        && !policy.policyId().equals(String.valueOf(s.get("variantPolicyId"))))
      throw new IllegalStateException("variant policy mismatch");
    Integer previous =
        s.get("previousWinnerSeat") instanceof Number n && n.intValue() >= 0 ? n.intValue() : null;
    int roundLimit = s.get("roundLimit") instanceof Number n ? n.intValue() : Integer.MAX_VALUE;
    var x =
        new PokerAuthoritativeSession(
            lng(s.get("roomId")),
            lng(s.get("ownerId")),
            num(s.get("seatLimit")),
            lng(s.get("seed")),
            policy,
            previous,
            roundLimit);
    x.stateVersion = s.get("stateVersion") instanceof Number n ? n.longValue() : 0;
    x.hallLocationAdmission = Boolean.TRUE.equals(s.get("hallLocationAdmission"));
    x.exactOpeningLocation = Boolean.TRUE.equals(s.get("exactOpeningLocation"));
    x.openingPassPolicy = Boolean.TRUE.equals(s.get("openingPassPolicy"));
    x.manualPassWhenUnbeatable = x.openingPassPolicy && Boolean.TRUE.equals(s.get("manualPassWhenUnbeatable"));
    x.currentRoundSeed = s.get("currentRoundSeed") instanceof Number n ? n.longValue() : 0L;
    x.trickId = s.get("trickId") instanceof Number n ? n.longValue() : 0;
    x.initialLeadSeat = s.get("initialLeadSeat") instanceof Number n ? n.intValue() : -1;
    x.bankerSeat = s.get("bankerSeat") instanceof Number n ? n.intValue() : x.initialLeadSeat;
    x.directWinnerSeat = s.get("directWinnerSeat") instanceof Number n ? n.intValue() : -1;
    x.jinHuaWinnerSeat = s.get("jinHuaWinnerSeat") instanceof Number n ? n.intValue() : -1;
    x.competeDealerSeat = s.get("competeDealerSeat") instanceof Number n ? n.intValue() : -1;
    x.competeCursor = s.get("competeCursor") instanceof Number n ? n.intValue() : -1;
    x.activeRequiredFirstCard =
        s.get("activeRequiredFirstCard") instanceof Number n ? n.intValue() : null;
    x.competeDealerPhase = bool(s.getOrDefault("competeDealerPhase", false));
    x.players.clear();
    x.observers.clear();
    x.plays.clear();
    x.bombs.clear();
    x.playedCardCounts.clear();
    x.initialPatternCounts.clear();
    x.initialPatternsBySeat.clear();
    x.missedOperations.clear();
    x.totalScores.clear();
    x.winCounts.clear();
    x.loseCounts.clear();
    x.players.putAll(longMap(s.get("players")));
    x.observers.putAll(longMap(s.get("observers")));
    if (s.get("readySeats") instanceof Collection<?> c) c.forEach(v -> x.readySeats.add(num(v)));
    if (s.get("continueSeats") instanceof Collection<?> c)
      c.forEach(v -> x.continueSeats.add(num(v)));
    if (s.get("competeRespondedSeats") instanceof Collection<?> c)
      c.forEach(v -> x.competeRespondedSeats.add(num(v)));
    if (s.get("hostingSeats") instanceof Collection<?> c)
      c.forEach(v -> x.hostingSeats.add(num(v)));
    x.plays.putAll(intMap(s.get("plays")));
    x.bombs.putAll(intMap(s.get("bombs")));
    x.playedCardCounts.putAll(intMap(s.get("playedCardCounts")));
    x.initialPatternCounts.putAll(intMap(s.get("initialPatternCounts")));
    if (s.get("initialPatternsBySeat") instanceof Map<?, ?> patterns) {
      patterns.forEach((seat, values) -> {
        if (values instanceof Collection<?> collection)
          x.initialPatternsBySeat.put(num(seat), collection.stream()
              .map(String::valueOf).toList());
      });
    }
    x.missedOperations.putAll(intMap(s.get("missedOperations")));
    x.totalScores.putAll(longMap(s.get("totalScores")));
    x.winCounts.putAll(intMap(s.get("winCounts")));
    x.loseCounts.putAll(intMap(s.get("loseCounts")));
    x.offlineSinceEpochMillis.putAll(longLongMap(s.get("offlineSinceEpochMillis")));
    x.admissions.putAll(admissionMap(s.get("admissions")));
    x.players
        .keySet()
        .forEach(
            seat -> {
              x.totalScores.putIfAbsent(seat, 0L);
              x.playedCardCounts.putIfAbsent(seat, 0);
              x.initialPatternCounts.putIfAbsent(seat, 0);
              x.initialPatternsBySeat.putIfAbsent(seat, List.of());
              x.missedOperations.putIfAbsent(seat, 0);
              x.ensureStatistics(seat);
            });
    x.playedCards.addAll(cardCombinations(s.get("playedCards")));
    if (s.get("selectedInitialHands") instanceof Map<?, ?> selected) {
      selected.forEach((seat, cards) -> {
        if (cards instanceof Collection<?> values)
          x.selectedInitialHands.put(num(seat), cardList(values));
      });
    }
    x.playHistory.addAll(playHistory(s.get("playHistory")));
    x.lastActions.putAll(lastActions(s.get("lastActions")));
    x.tableOperations.addAll(tableOperations(s.get("tableOperations")));
    // Older recovery snapshots omitted playHistory. Preserve the committed
    // ledger's ordinals and faces without assigning a time to unrecorded plays.
    if (!family.usesXmlOpening() && x.playHistory.isEmpty()) {
      for (Map<String,Object> operation : x.tableOperations) {
        if (!"play".equals(operation.get("action"))) continue;
        var play = new LinkedHashMap<String,Object>(Map.of(
            "playIndex", x.playHistory.size() + 1,
            "seat", num(operation.get("seat")),
            "type", String.valueOf(operation.get("cardType")),
            "cards", operation.get("cards")));
        if (operation.containsKey("occurredAtEpochMillis"))
          play.put("playedAtEpochMillis", operation.get("occurredAtEpochMillis"));
        x.playHistory.add(Map.copyOf(play));
      }
    }
    if (!family.usesXmlOpening() && x.tableOperations.isEmpty()) {
      int playIndex = 1;
      for (Map<String, Object> legacyAction : x.lastActions.values()) {
        Map<String, Object> operation = new LinkedHashMap<>(legacyAction);
        operation.putIfAbsent("trickId", x.trickId);
        operation.putIfAbsent("playIndex", playIndex++);
        x.tableOperations.add(Map.copyOf(operation));
      }
    }
    if (s.get("playedCardsBySeat") instanceof Map<?, ?> m)
      m.forEach(
          (seat, cards) ->
              x.playedCardsBySeat.put(
                  Integer.parseInt(String.valueOf(seat)), new ArrayList<>(numbers(cards))));
    if (s.get("state") instanceof Map<?, ?> m) x.state = restoreState(m);
    else if (s.get("state") instanceof PokerTurnState p) x.state = p;
    if (s.get("undealtCards") instanceof Collection<?> cards)
      x.undealtCards.addAll(cardList(cards));
    else if (x.state != null) {
      // Legacy snapshots did not persist the stock. Reconstruct only from authoritative
      // zones; new snapshots always store it explicitly and are checked as a full deck.
      x.undealtCards.addAll(family.profile().deck());
      x.state.hands().values().forEach(hand -> hand.forEach(card -> x.undealtCards.remove(card)));
      x.playedCardsBySeat.values().forEach(cards -> cards.forEach(card -> x.undealtCards.remove(card)));
    }
    x.roundNo = s.get("roundNo") instanceof Number n ? n.intValue() : (x.state == null ? 0 : 1);
    x.shuffleSequence = s.get("shuffleSequence") instanceof Number n
        ? n.longValue() : Math.max(0, x.roundNo);
    if (s.get("pdkScoredAtMillis") instanceof Long millis) x.scoredAtMillis = millis;
    x.roundScored = bool(s.getOrDefault("roundScored", x.state != null && x.state.finished()));
    if (s.get(ROUND_LIMIT_AT) instanceof Number n && n.longValue() > 0)
      x.roundLimitAtEpochMillis = n.longValue();
    x.automaticNextRoundCancelled = bool(s.getOrDefault("automaticNextRoundCancelled", false));
    x.deadline = OperationDeadline.from(s.get("operationDeadline"));
    if (x.family.usesXmlOpening() && s.containsKey("preservedTurnVersion")) {
      x.preservedTurnVersion = lng(s.get("preservedTurnVersion"));
      if (!x.deadline.open() || x.preservedTurnVersion < 0 || x.preservedTurnVersion >= x.stateVersion)
        throw new IllegalStateException("invalid preserved PDK turn");
    }
    x.nextRoundDeadline = OperationDeadline.from(s.get("nextRoundDeadline"));
    x.nextRoundDeadlineStateVersion =
        s.get("nextRoundDeadlineStateVersion") instanceof Number n ? n.longValue() : -1;
    // An old local timer isn't proof of a durable settlement or retained sockets.
    if (x.usesSharedReadiness()) x.clearAutomaticNextRound();
    x.dissolved = bool(s.getOrDefault("dissolved", false));
    x.dissolveReason = String.valueOf(s.getOrDefault("dissolveReason", ""));
    if (s.get("dissolveVote") instanceof Map<?, ?> m)
      x.dissolveVote = DissolveVoteState.from(stringMap(m));
    if (!family.usesXmlOpening())
      x.deadline = migrateLegacyContinueOperationDeadline(x.deadline, x.state, x.roundNo, x.stateVersion);
    return com.aoo.bcg.gamespi.fsm.RestoredAuthorityValidator.requireConsistent(x);
  }

  /**
   * Releases made before the continuation boundary fix persisted the newly dealt round with the
   * triggering command suffix.  Only this exact, self-describing legacy shape is rewritten; the
   * seat and expiry remain authoritative and no unrelated operation id is interpreted.
   */
  private static OperationDeadline migrateLegacyContinueOperationDeadline(
      OperationDeadline deadline, PokerTurnState state, int roundNo, long stateVersion) {
    String legacy = roundNo + "-" + stateVersion + "-continue";
    if (!deadline.open() || state == null || state.finished() || !legacy.equals(deadline.operationId()))
      return deadline;
    return new OperationDeadline(
        roundNo + "-" + stateVersion + "-play", deadline.seatId(), deadline.deadline());
  }

  @Override
  public synchronized GameCommandResult execute(GameCommandRequest r) {
    long player = player(r.authenticatedUserId());
    String op = operation(r);
    if (dissolved) {
      // Gateway request-id replay covers the normal retry.  This additionally makes a
      // separately delivered duplicate approval harmless after the room reached its terminal
      // snapshot, which is important when the final two vote frames race on different links.
      if (op.equals("state")
          || (op.equals("dissolve_agree")
              && dissolveVote != null
              && Boolean.TRUE.equals(dissolveVote.votes().get(player))))
        return new GameCommandResult(r.msgId().replace("_req", "_resp"), r.requestId(), viewFor(player));
      throw new IllegalStateException("room is dissolved");
    }
    if (publishedRoundLimit && !op.equals("state")) {
      java.time.Instant now = java.time.Instant.ofEpochMilli(time.epochMillis());
      // The serialized lifecycle writer owns terminal persistence and broadcast.
      // Don't let a late play beat its next tick or bypass an existing vote.
      if (publishedRoundLimitReached(now) && !(dissolveVote != null
          && dissolveVote.decision(now) == DissolveDecision.WAITING
          && (op.equals("dissolve_agree") || op.equals("dissolve_refuse"))))
        throw new IllegalStateException("round time limit reached");
    }
    Map<String, Object> body = null;
    boolean preserveTurn = false;
    boolean changed = !op.equals("state");
    boolean startedRoundByContinue = false;
    switch (op) {
      case "join" -> {
        Long seatPlayer = players.get(r.seatId()), observer = observers.get(r.seatId());
        Integer playerSeat = seatOfNullable(player), observerSeat = observerSeatOf(player);
        PdkAdvancedRules.RoomGovernance governance =
            family.rules().config().advancedRules().governance();
        if (governance.entryMode() == PdkAdvancedRules.EntryMode.OBSERVER) {
          if (Objects.equals(observer, player) && Objects.equals(observerSeat, r.seatId()))
            changed = false;
          else {
            if (state != null
                || r.seatId() < 0
                || r.seatId() >= seatLimit
                || seatPlayer != null
                || observer != null
                || playerSeat != null
                || observerSeat != null)
              throw new IllegalStateException("observer reservation occupied");
            observers.put(r.seatId(), player);
          }
        } else if (Objects.equals(seatPlayer, player) && Objects.equals(playerSeat, r.seatId())) {
          changed = false;
        } else {
          if (state != null
              || r.seatId() < 0
              || r.seatId() >= seatLimit
              || seatPlayer != null
              || observer != null
              || playerSeat != null
              || observerSeat != null) throw new IllegalStateException("seat/player occupied");
          players.put(r.seatId(), player);
          plays.put(r.seatId(), 0);
          bombs.put(r.seatId(), 0);
          playedCardCounts.put(r.seatId(), 0);
          initialPatternCounts.put(r.seatId(), 0);
          initialPatternsBySeat.put(r.seatId(), List.of());
          missedOperations.put(r.seatId(), 0);
          totalScores.put(r.seatId(), 0L);
          ensureStatistics(r.seatId());
        }
      }
      case "take_seat" -> {
        if (state != null) throw new IllegalStateException("cannot take seat after round start");
        if (!Long.valueOf(player).equals(observers.get(r.seatId()))
            || players.containsKey(r.seatId()))
          throw new SecurityException("observer reservation not owned");
        enforceAdmission(player, admissions.get(player));
        observers.remove(r.seatId());
        players.put(r.seatId(), player);
        plays.put(r.seatId(), 0);
        bombs.put(r.seatId(), 0);
        playedCardCounts.put(r.seatId(), 0);
        initialPatternCounts.put(r.seatId(), 0);
        initialPatternsBySeat.put(r.seatId(), List.of());
        initialPatternCounts.put(r.seatId(), 0);
        missedOperations.put(r.seatId(), 0);
        totalScores.put(r.seatId(), 0L);
        ensureStatistics(r.seatId());
      }
      case "ready" -> {
        if (state != null) {
          if (!Long.valueOf(player).equals(players.get(r.seatId())))
            throw new SecurityException("seat not owned");
          changed = false;
        } else {
          if (!Long.valueOf(player).equals(players.get(r.seatId())))
            throw new SecurityException("seat not owned");
          boolean readyChanged = readySeats.add(r.seatId());
          changed = autoStartIfAllReady() || readyChanged;
        }
      }
      case "unready" -> {
        if (state != null) throw new IllegalStateException("round already started");
        if (!Long.valueOf(player).equals(players.get(r.seatId())))
          throw new SecurityException("seat not owned");
        changed = readySeats.remove(r.seatId());
      }
      case "start" ->
          throw new IllegalStateException("players must click ready; manual start is disabled");
      case "trusteeship" -> {
        own(player, r.seatId());
        // An automatic dealer decision can be cancelled before cards are visible.
        Object requested = commandBody(r).get("trusteeship");
        boolean cancelDealerTrustee = family.usesXmlOpening() && competeDealerPhase
            && Boolean.FALSE.equals(requested) && hostingSeats.contains(r.seatId())
            && state != null && !roundFinished() && deadline.open();
        if (!cancelDealerTrustee) requirePlaying();
        if (!(requested instanceof Boolean enabled))
          throw new IllegalArgumentException("trusteeship must be boolean");
        if(enabled&&family.usesXmlOpening()
            &&family.rules().config().advancedRules().hostingMissThreshold()<0)throw new IllegalStateException("automatic flow disabled");
        if (family.usesXmlOpening()) {
          if (hostingSeats.contains(r.seatId()) == enabled)
            throw new IllegalStateException("trusteeship already in requested state");
          preserveTurn = deadline.open() && deadline.seatId() != r.seatId();
        }
        if (enabled) hostingSeats.add(r.seatId());
        else resetHosting(r.seatId());
      }
      case "state" -> { /* Project once after dispatch. */ }
      case "select_cards" -> {
        if (!hasPlayerOwner() || player != ownerId || seatOfNullable(player) == null) throw new SecurityException("only seated owner can select cards");
        Map<String, Object> command = commandBody(r);
        int targetSeat = num(command.get("targetSeat"));
        long targetPlayerId = lng(command.get("targetPlayerId"));
        if (!Long.valueOf(targetPlayerId).equals(players.get(targetSeat)))
          throw new IllegalArgumentException("card-selection target player changed");
        List<Integer> selected = numbers(command.get("cards"));
        if ("APPEND".equals(String.valueOf(command.getOrDefault("selectionMode", "REPLACE")))) {
          List<Integer> combined = new ArrayList<>(selectedInitialHands.getOrDefault(targetSeat, List.of()));
          combined.addAll(selected);
          selected = combined;
        }
        validateInitialSelection(targetSeat, selected);
        if (selected.isEmpty()) selectedInitialHands.remove(targetSeat);
        else selectedInitialHands.put(targetSeat, List.copyOf(selected));
        LOGGER.log(System.Logger.Level.INFO,
            "[PokerCardSelection] configured roomId={0} ownerId={1} targetPlayerId={2} targetSeat={3} cardCount={4} applyRound={5} stateVersion={6}",
            roomId, ownerId, targetPlayerId, targetSeat, selected.size(),
            roundNo + 1, stateVersion + 1);
      }
      case "pass" -> {
        own(player, r.seatId());
        requirePlaying();
        boolean automatic = Boolean.TRUE.equals(commandBody(r).get("automaticPass"));
        if (family.usesXmlOpening() || openingPassPolicy || automatic) requireCurrentTurn(r);
        if (automatic && manualPassWhenUnbeatable)
          throw new IllegalStateException("this room requires manual pass");
        if ((automatic || (openingPassPolicy && family.profile().mustBeatWhenPossible()))
            && hasLegalResponse(r.seatId()))
          throw new IllegalStateException("cannot pass while a legal response exists");
        commitPass(r.seatId(), r.requestId());
        resetHosting(r.seatId());
      }
      case "compete_dealer", "rob_dealer" -> {
        own(player, r.seatId());
        boolean compete = bool(commandBody(r).getOrDefault("compete", true));
        competeDealer(r.seatId(), compete);
        resetHosting(r.seatId());
      }
      case "play", "play_cards", "play_card" -> {
        own(player, r.seatId());
        requirePlaying();
        if (family.usesXmlOpening()) {
          requireCurrentTurn(r);
          if (Boolean.TRUE.equals(commandBody(r).get("automaticPass")))
            throw new IllegalArgumentException("automaticPass is only valid for pass");
        }
        List<Integer> cards = numbers(commandBody(r).get("cards"));
        PaoDeKuaiContext c = context(r);
        CardCombination combination;
        PokerTurnState next;
        try {
          family.rules().validatePlay(cards, c);
          // PokerCoreEngine returns a new immutable turn. Only commit after the policy accepts.
          next = new PokerCoreEngine<PaoDeKuaiContext>().play(state, r.seatId(), cards, family.rules(), c);
          combination = next.previous();
          policy.validatePattern(r, combination, c);
        } catch (RuntimeException rejected) {
          LOGGER.log(
              System.Logger.Level.WARNING,
              "[PdkPlayRejected] roomId={0} seatId={1} operationId={2} stateVersion={3} roundNo={4} count={5} error={6}",
              roomId,
              r.seatId(),
              deadline.operationId(),
              stateVersion,
              roundNo,
              cards.size(),
              rejected.getClass().getSimpleName());
          throw rejected;
        }
        CardCombination previous = state.previous();
        int previousSeat = state.previousSeat();
        state = next;
        consumeRequiredFirstCard(c, r.seatId(), cards);
        recordPlay(r.seatId(), combination);
        Map<String, Object> committed =
            lastAction(r.seatId(), "play", cards, combination.type(), r.requestId());
        tableOperations.add(committed);
        lastActions.put(r.seatId(), committed);
        playedCardCounts.merge(r.seatId(), cards.size(), Integer::sum);
        if (family.rules().isBomb(combination)) {
          bombs.merge(r.seatId(), 1, Integer::sum);
          if ((family.rules().config().advancedRules().bombScore().mode()
                  == PdkAdvancedRules.BombMode.FIXED_POINTS
                  || family.rules().config().advancedRules().bombScore().mode()
                  == PdkAdvancedRules.BombMode.EFFECTIVE_BOMBS)
              && previous != null
              && family.rules().isBomb(previous))
            bombs.computeIfPresent(previousSeat, (seat, count) -> Math.max(0, count - 1));
        }
        resetHosting(r.seatId());
        if (endsRobberSpringRound(r.seatId())) completeRobberSpringRound(r.seatId());
        else {
          // A claimed dealer lead must first be broadcast on its own.  The forced opponent
          // response is committed by the reconnect-safe 500ms authority deadline below.
          if (state.finished() && !roundScored) completeRound();
        }
      }
      case "continue" -> {
        own(player, r.seatId());
        if (!roundFinished()) throw new IllegalStateException("round not finished");
        if (roundNo >= roundLimit) throw new IllegalStateException("match already finished");
        if (usesAutomaticNextRound() && !usesSharedReadiness())
          throw new IllegalStateException("floating settlement advances by authoritative timer");
        continueSeats.add(r.seatId());
        if (continueSeats.containsAll(players.keySet())) {
          previousWinnerSeat = winnerSeat();
          state = null;
          readySeats.clear();
          readySeats.addAll(players.keySet());
          start();
          startedRoundByContinue = true;
        }
      }
      case "rematch" -> {
        own(player, r.seatId());
        if (!roundFinished() || roundNo < roundLimit)
          throw new IllegalStateException("match not finished");
        continueSeats.add(r.seatId());
        if (continueSeats.containsAll(players.keySet())) {
          state = null;
          roundNo = 0;
          roundScored = false;
          previousWinnerSeat = null;
          totalScores.clear();
          winCounts.clear();
          loseCounts.clear();
          players.keySet().forEach(this::ensureStatistics);
          plays.clear();
          bombs.clear();
          playedCardCounts.clear();
          initialPatternCounts.clear();
          initialPatternsBySeat.clear();
          readySeats.clear();
          continueSeats.clear();
        }
      }
      case "leave" -> {
        leave(player, r.seatId());
      }
      case "dissolve" -> {
        requestDissolve(player);
      }
      case "dissolve_agree" -> {
        voteDissolve(player, true);
      }
      case "dissolve_refuse" -> {
        voteDissolve(player, false);
      }
      case "text_chat" -> {
        seatOf(player);
        if (!family.rules().config().advancedRules().governance().textChatEnabled())
          throw new SecurityException("text chat disabled by room rule");
      }
      case "preset_interaction", "voice_interaction" -> {
        seatOf(player);
        if (!family.rules().config().advancedRules().governance().interactionEnabled())
          throw new SecurityException("interaction disabled by room rule");
      }
      case "quick_text", "magic_expression" -> {
        var action = op.equals("quick_text") ? RoomSocialDispatch.Action.QUICK_TEXT : RoomSocialDispatch.Action.MAGIC_EXPRESSION;
        return RoomSocialDispatch.accept(action, r, roomSocialRoster(Map.of()));
      }
      case "voice" -> {
        ownRoomSeat(player, r.seatId());
        if (!family.rules().config().advancedRules().governance().interactionEnabled())
          throw new SecurityException("interaction disabled by room rule");
        CommandPayload command = commandBody(r);
        long assetId = lng(command.getOrDefault("assetId", 0));
        long durationMs = lng(command.getOrDefault("durationMs", 0));
        String mimeType = String.valueOf(command.getOrDefault("mimeType", "")).trim();
        if (assetId <= 0) throw new IllegalArgumentException("assetId required");
        if (durationMs <= 0 || durationMs > 10_000)
          throw new IllegalArgumentException("authoritative voice duration required");
        if (mimeType.isEmpty() || mimeType.length() > 80)
          throw new IllegalArgumentException("authoritative voice mime type required");
        changed = false;
        body = Map.of(
            "messageId", r.requestId(),
            "requestId", r.requestId(),
            "serverSeq", r.sequence(),
            "seatId", r.seatId(),
            "sourceSeatId", r.seatId(),
            "senderPid", player,
            "assetId", assetId,
            "durationMs", durationMs,
            "mimeType", mimeType,
            "state", "READY");
      }
      default -> throw new IllegalArgumentException("unsupported poker command: " + r.msgId());
    }
    if (changed) {
      if (openingPassPolicy && !manualPassWhenUnbeatable && !dissolved && state != null && !roundFinished()
          && !competeDealerPhase && (op.equals("play") || op.equals("play_cards")
              || op.equals("play_card") || op.equals("pass"))) {
        // Every skipped seat is recorded in order with the triggering action, in the same commit.
        while (state.previous() != null && !hasLegalResponse(state.currentSeat())) {
          int seat = state.currentSeat();
          commitPass(seat, r.requestId() + ":auto-pass:" + seat);
        }
      }
      if (!preserveTurn) preservedTurnVersion = -1;
      else if (preservedTurnVersion < 0) preservedTurnVersion = stateVersion;
      stateVersion = Math.addExact(stateVersion, 1);
      if (!dissolved && state != null && !roundFinished()) {
        if (!preserveTurn) openDeadline(startedRoundByContinue ? "play" : op);
      }
      if (!dissolved && roundFinished()) {
        deadline = OperationDeadline.none();
        armAutomaticNextRound();
      }
      events.add(Map.of("version", stateVersion, "after", authoritativeState()));
    } else if (roundFinished()) deadline = OperationDeadline.none();
    // Internal hosted commands discard the private response. Keep events and snapshots intact.
    if (body == null) body = referenceAutomaticOperation ? Map.of() : viewFor(player);
    return new GameCommandResult(r.msgId().replace("_req", "_resp"), r.requestId(), body);
  }

  private void commitPass(int seat, String actionId) {
    var passed = new PokerCoreEngine<Void>().pass(state, seat);
    Map<String, Object> committed = lastAction(seat, "pass", List.of(), "PASS", actionId);
    tableOperations.add(committed);
    state = passed;
    if (state.previous() == null) {
      lastActions.clear();
      trickId = Math.addExact(trickId, 1);
    } else lastActions.put(seat, committed);
  }

  @Override
  public synchronized long stateVersion() {
    return stateVersion;
  }

  private boolean autoStartIfAllReady() {
    if (state != null || players.size() != seatLimit || !readySeats.containsAll(players.keySet()))
      return false;
    start();
    return true;
  }

  private void validateInitialSelection(int targetSeat, List<Integer> selected) {
    int handLimit = family.rules().cardsPerPlayer(players.size());
    if (selected.size() > handLimit)
      throw new IllegalArgumentException("selected cards exceed player hand limit");
    Set<Integer> unique = new LinkedHashSet<>(selected);
    if (unique.size() != selected.size())
      throw new IllegalArgumentException("selected cards contain duplicates");
    Set<Integer> deck = new LinkedHashSet<>(family.profile().deck());
    if (!deck.containsAll(unique))
      throw new IllegalArgumentException("selected cards are not in the current game deck");
    for (Map.Entry<Integer, List<Integer>> entry : selectedInitialHands.entrySet()) {
      if (entry.getKey() == targetSeat) continue;
      for (int card : entry.getValue()) {
        if (unique.contains(card))
          throw new IllegalArgumentException("selected card is already assigned to another player");
      }
    }
  }

  private void start() {
    if (state != null) throw new IllegalStateException("already started");
    PokerRuleProfile p = family.profile();
    int count = family.rules().cardsPerPlayer(players.size());
    List<Integer> deck = new ArrayList<>(p.deck());
    int nextRound = Math.addExact(roundNo, 1);
    shuffleSequence = Math.addExact(shuffleSequence, 1L);
    currentRoundSeed = deriveRoundSeed(seed, roomId, nextRound, shuffleSequence);
    new SeededGameRandomSource(currentRoundSeed).shuffle(deck);
    LOGGER.log(
        System.Logger.Level.INFO,
        "[PdkShuffle] dealt roomId={0} roundNo={1} stateVersion={2} shuffleSequence={3} deckSize={4} randomSource=SERVER_SECURE_DERIVED",
        roomId,
        nextRound,
        stateVersion,
        shuffleSequence,
        deck.size());
    Map<Integer, List<Integer>> hands = new LinkedHashMap<>();
    // Card selection applies to the whole deal, not to one seat at a time. Reserve
    // every selected card before filling any hand, otherwise an earlier seat's
    // random fill can consume a card explicitly assigned to a later seat.
    for (int seat : players.keySet().stream().sorted().toList()) {
      for (int card : selectedInitialHands.getOrDefault(seat, List.of())) {
        if (!deck.remove(Integer.valueOf(card))) {
          throw new IllegalStateException("selected card unavailable at deal: roomId="
              + roomId + ", seat=" + seat + ", card=" + card);
        }
      }
    }
    playedCards.clear();
    playedCardsBySeat.clear();
    playHistory.clear();
    tableOperations.clear();
    lastActions.clear();
    trickId = Math.addExact(trickId, 1);
    continueSeats.clear();
    clearAutomaticNextRound();
    competeRespondedSeats.clear();
    directWinnerSeat = -1;
    jinHuaWinnerSeat = -1;
    competeDealerSeat = -1;
    competeCursor = -1;
    competeDealerPhase = false;
    for (int seat : players.keySet().stream().sorted().toList()) {
      List<Integer> hand = new ArrayList<>(selectedInitialHands.getOrDefault(seat, List.of()));
      int remaining = count - hand.size();
      hand.addAll(deck.subList(0, remaining));
      deck.subList(0, remaining).clear();
      hands.put(seat, hand);
      plays.put(seat, 0);
      bombs.put(seat, 0);
      playedCardCounts.put(seat, 0);
      List<String> initialPatterns = PdkInitialHandEvaluator
          .presentationPatterns(hands.get(seat), family.rules().config());
      initialPatternCounts.put(seat, initialPatterns.size());
      initialPatternsBySeat.put(seat, initialPatterns);
    }
    undealtCards.clear();
    undealtCards.addAll(deck);
    selectedInitialHands.clear();
    bankerSeat = resolveBanker(p, hands, nextRound);
    initialLeadSeat = bankerSeat;
    activeRequiredFirstCard = resolveRequiredFirstCard(hands, nextRound);
    LOGGER.log(System.Logger.Level.INFO,
        "[PdkRequiredFirstCard] resolved roomId={0} roundNo={1} stateVersion={2} bankerSeat={3} previousWinnerSeat={4} configuredCard={5} configuredRounds={6} activeCard={7}",
        roomId, nextRound, stateVersion, bankerSeat, previousWinnerSeat,
        family.rules().config().requiredFirstCard(),
        family.rules().config().advancedRules().requiredFirstCardRounds(),
        activeRequiredFirstCard);
    roundNo = Math.addExact(roundNo, 1);
    roundLimitAtEpochMillis = 0;
    roundScored = false;
    automaticNextRoundCancelled = false;
    continueSeats.clear();
    state = new PokerTurnState(hands, bankerSeat, null, -1, Set.of(), false, -1);
    PdkAdvancedRules advanced = family.rules().config().advancedRules();
    if (advanced.jinHuaScoreUnit() > 0)
      jinHuaWinnerSeat =
          hands.keySet().stream()
              .max(
                  (left, right) ->
                      PdkInitialHandEvaluator.bestJinHua(hands.get(left))
                          .compareTo(PdkInitialHandEvaluator.bestJinHua(hands.get(right))))
              .orElse(-1);
    directWinnerSeat =
        hands.keySet().stream()
            .sorted()
            .filter(seat -> PdkInitialHandEvaluator.directWin(hands.get(seat), advanced))
            .findFirst()
            .orElse(-1);
    if (directWinnerSeat >= 0) {
      completeRound();
      return;
    }
    PdkAdvancedRules.DealerRule dealer = advanced.dealerRule();
    if (dealer.enabled() && !(dealer.skipFirstRound() && roundNo == 1)) {
      competeDealerPhase = true;
      competeCursor = dealer.startAfterBanker() ? nextSeat(bankerSeat) : bankerSeat;
    } else armPublishedRoundLimit();
  }

  private boolean randomFirstRound(int round) {
    return round == 1 && family.profile().firstLead() == PokerRuleProfile.FirstLead.RANDOM_FIRST_ROUND;
  }

  private int resolveBanker(
      PokerRuleProfile profile, Map<Integer, List<Integer>> hands, int nextRound) {
    if (randomFirstRound(nextRound))
      return PokerFirstLeadResolver.resolve(profile, hands, hands.keySet().stream()
          .min(Integer::compareTo).orElseThrow(), null, currentRoundSeed);
    PdkAdvancedRules advanced = family.rules().config().advancedRules();
    if (advanced.bankerSelectionCard() != null
        && (nextRound == 1 || advanced.selectBankerEveryRound()))
      return hands.entrySet().stream()
          .filter(entry -> entry.getValue().contains(advanced.bankerSelectionCard()))
          .map(Map.Entry::getKey)
          .findFirst()
          .orElseGet(() -> minimumCardHolder(hands));
    if (advanced.bankerSelectionCard() != null
        && nextRound <= advanced.requiredFirstCardRounds())
      return hands.entrySet().stream()
          .filter(entry -> entry.getValue().stream()
              .anyMatch(card -> card.equals(advanced.bankerSelectionCard())))
          .map(Map.Entry::getKey)
          .findFirst()
          .orElseGet(() -> minimumCardHolder(hands));
    if (previousWinnerSeat != null && hands.containsKey(previousWinnerSeat))
      return previousWinnerSeat;
    if (profile.firstLead() == PokerRuleProfile.FirstLead.REQUIRED_CARD_HOLDER
        || profile.firstLead() == PokerRuleProfile.FirstLead.RANDOM_FIRST_ROUND)
      return minimumCardHolder(hands);
    return PokerFirstLeadResolver.resolve(
        profile, hands, seatOfNullable(ownerId) != null ? seatOf(ownerId)
            : hands.keySet().stream().min(Integer::compareTo).orElseThrow(), previousWinnerSeat, currentRoundSeed);
  }

  private Integer resolveRequiredFirstCard(Map<Integer, List<Integer>> hands, int nextRound) {
    if (randomFirstRound(nextRound)) return null;
    Integer required = family.rules().config().requiredFirstCard();
    if (required == null
        || nextRound > family.rules().config().advancedRules().requiredFirstCardRounds())
      return null;
    List<Integer> bankerHand = hands.get(bankerSeat);
    // If the configured required rank is outside the active deck (for example
    // required 3 while the room uses a 5-A deck), fall back to the globally
    // minimum physical card. Same-rank ties use spade, heart, club, diamond.
    if (!family.profile().deck().contains(required))
      return bankerHand.stream().min(requiredCardOrder()).orElseThrow();
    Optional<Integer> preferred = preferredRequiredFirstCard(bankerHand);
    if (preferred.isPresent()) return preferred.get();
    return bankerHand.stream().min(requiredCardOrder()).orElseThrow();
  }

  private Comparator<Integer> requiredCardOrder() {
    return Comparator.comparingInt((Integer card) -> StandardPokerRuleSet.rank(card))
        .thenComparing(Comparator.comparingInt(PokerCardCodec::suit).reversed())
        .thenComparingInt(Integer::intValue);
  }

  /**
   * The required opening rank is resolved by suit precedence when a player
   * holds more than one physical card of that rank: spade, heart, club,
   * diamond. The selected physical card is then carried in the authoritative
   * marker and validated exactly by PaoDeKuaiRuleSet.
   */
  private Optional<Integer> preferredRequiredFirstCard(List<Integer> hand) {
    Integer configured = family.rules().config().requiredFirstCard();
    if (configured == null) return Optional.empty();
    int requiredRank = StandardPokerRuleSet.rank(configured);
    return hand.stream()
        .filter(card -> StandardPokerRuleSet.rank(card) == requiredRank)
        .max(Comparator.comparingInt(PokerCardCodec::suit));
  }

  private int minimumCardHolder(Map<Integer, List<Integer>> hands) {
    Comparator<Integer> cardOrder = requiredCardOrder();
    return hands.entrySet().stream()
        .min(Comparator.comparing(
            entry -> entry.getValue().stream().min(cardOrder).orElseThrow(), cardOrder))
        .map(Map.Entry::getKey)
        .orElseThrow();
  }

  private void competeDealer(int seat, boolean compete) {
    if (!competeDealerPhase || seat != competeCursor)
      throw new IllegalStateException("not compete-dealer turn");
    PdkAdvancedRules.DealerRule rule = family.rules().config().advancedRules().dealerRule();
    competeRespondedSeats.add(seat);
    LOGGER.log(System.Logger.Level.INFO,
        "[PdkCompeteDealer] action roomId={0} roundNo={1} stateVersion={2} playerId={3} seat={4} compete={5} bankerSeat={6} previousCandidate={7}",
        roomId, roundNo, stateVersion, players.get(seat), seat, compete, bankerSeat,
        competeDealerSeat);
    if (compete) {
      competeDealerSeat = seat;
      activeRequiredFirstCard = null;
      if (!rule.startAfterBanker() || seat == bankerSeat) {
        finishCompeteDealer(seat, true);
        return;
      }
    }
    if (seat == bankerSeat && competeDealerSeat >= 0) {
      finishCompeteDealer(competeDealerSeat, true);
      return;
    }
    if (rule.startAfterBanker()
        && rule.bankerCannotCompeteAfterAllPass()
        && competeDealerSeat < 0
        && nextSeat(competeCursor) == bankerSeat) {
      finishCompeteDealer(bankerSeat, false);
      return;
    }
    if (competeRespondedSeats.containsAll(players.keySet())) {
      finishCompeteDealer(competeDealerSeat >= 0 ? competeDealerSeat : bankerSeat,
          competeDealerSeat >= 0);
      return;
    }
    competeCursor = nextSeat(competeCursor);
  }

  private void finishCompeteDealer(int seat, boolean claimed) {
    competeDealerSeat = claimed ? seat : -1;
    initialLeadSeat = seat;
    competeDealerPhase = false;
    competeCursor = -1;
    state = new PokerTurnState(state.hands(), seat, null, -1, Set.of(), false, -1);
    armPublishedRoundLimit();
    LOGGER.log(System.Logger.Level.INFO,
        "[PdkCompeteDealer] resolved roomId={0} roundNo={1} stateVersion={2} bankerSeat={3} competeDealerSeat={4}",
        roomId, roundNo, stateVersion, bankerSeat, competeDealerSeat);
  }

  private int nextSeat(int seat) {
    List<Integer> ordered = players.keySet().stream().sorted().toList();
    return ordered.get((ordered.indexOf(seat) + 1) % ordered.size());
  }

  private void completeRound() {
    if (roundScored) return;
    SettlementPayload settlement = settlementFor(roundNo);
    PdkAdvancedRules advanced = family.rules().config().advancedRules();
    LOGGER.log(System.Logger.Level.INFO,
        "[PdkSettlement] resolved roomId={0} roundNo={1} stateVersion={2} winnerSeat={3} bankerSeat={4} competeDealerSeat={5} baseScore={6} handScoreTable={7} initialPatternCounts={8} jinHuaWinnerSeat={9} bombs={10} scoreDelta={11}",
        roomId, roundNo, stateVersion, winnerSeat(), bankerSeat, competeDealerSeat,
        advanced.baseScore(), advanced.handScoreTable(), initialPatternCounts,
        jinHuaWinnerSeat, bombs, settlement.scoreDelta());
    settlement
        .scoreDelta()
        .forEach((player, score) -> totalScores.merge(seatOf(player), score, Long::sum));
    int winner = winnerSeat();
    players
        .keySet()
        .forEach(
            seat -> {
              ensureStatistics(seat);
              if (seat == winner) winCounts.merge(seat, 1, Integer::sum);
              else loseCounts.merge(seat, 1, Integer::sum);
            });
    if (family.usesXmlOpening()) scoredAtMillis = time.epochMillis();
    roundScored = true;
    roundLimitAtEpochMillis = 0;
    continuousPopupOfferRound = usesSharedReadiness() && roundNo < roundLimit
        && players.size() == seatLimit && players.values().stream().allMatch(id -> id > 0 && connectedPopupParticipants.contains(id))
        ? roundNo : 0;
  }

  private PaoDeKuaiContext context(GameCommandRequest r) {
    CommandPayload command = commandBody(r);
    List<Integer> seats = state.hands().keySet().stream().sorted().toList();
    int next = seats.get((seats.indexOf(r.seatId()) + 1) % seats.size()), attempts = 0;
    while (state.passed().contains(next) && attempts++ < seats.size())
      next = seats.get((seats.indexOf(next) + 1) % seats.size());
    if (attempts >= seats.size() || state.passed().contains(next))
      throw new IllegalStateException("no active next seat");
    int count = state.hands().get(next).size();
    if (command.containsKey("nextPlayerCardCount")) {
      Object supplied = command.get("nextPlayerCardCount");
      if (!(supplied instanceof Number n) || n.intValue() != count)
        throw new IllegalArgumentException("client card count conflicts with authority");
    }
    boolean first = plays.values().stream().mapToInt(Integer::intValue).sum() == 0;
    return new PaoDeKuaiContext(
        first, count, state.hands().get(r.seatId()), activeRequiredFirstCard, true,
        state.previous() != null || r.seatId() == competeDealerSeat);
  }

  @Override
  public synchronized Map<String, Object> viewFor(long viewer) {
    Integer own = seatOfNullable(viewer);
    Map<Long, Long> roundScores = roundFinished() ? settlementFor(roundNo).scoreDelta() : Map.of();
    Map<Integer, Object> seats = new LinkedHashMap<>();
    players.forEach(
        (seat, id) -> {
          List<Integer> cards = state == null ? List.of() : state.hands().get(seat);
          seats.put(seat, seatView(seat, id, cards, own, roundScores));
        });
    boolean matchFinished = roundFinished() && roundNo >= roundLimit;
    Map<String, Object> o = new LinkedHashMap<>();
    o.put("roomId", roomId);
    if (family.scoreScale() != 1) o.put("scoreScale", family.scoreScale());
    o.put("ownerId", ownerId);
    o.put("playerOwnerId", hasPlayerOwner() && players.containsValue(ownerId) ? ownerId : 0L);
    o.put("family", family.familyCode());
    o.put("playerCount", seatLimit);
    o.put("seatLimit", seatLimit);
    o.put("roundNo", roundNo);
    o.put("roundLimit", roundLimit);
    // Monotonic deal identity across in-place rematches. roundNo intentionally
    // resets to 1 after a completed match and therefore cannot identify stale
    // versus newly dealt projections on its own.
    o.put("shuffleSequence", shuffleSequence);
    o.put("playVersion", family.profile().version());
    o.put("stateVersion", stateVersion);
    o.put("serverEpochMillis", time.epochMillis());
    o.put("capabilities", DEFAULT_UI_CAPABILITIES);
    o.put("ruleOptions", lockedRuleOptions);
    o.put("authoritativeAutomaticPass", !manualPassWhenUnbeatable);
    if (openingPassPolicy) {
      // The visible button consumes the same room choice as the command handler.
      boolean responseTurn = own != null && state != null && !dissolved && !competeDealerPhase
          && !roundFinished() && own == state.currentSeat() && state.previous() != null;
      o.put("manualPassAvailable", responseTurn && (family.allowPassByRoomRule()
          || (manualPassWhenUnbeatable && !hasLegalResponse(own))));
    }
    o.put(
        "phase",
        dissolved
            ? "DISSOLVED"
            : state == null
            ? "WAITING"
            : directWinnerSeat >= 0
                ? "DIRECT_WIN"
                : competeDealerPhase
                    ? "COMPETE_DEALER"
                    : state.finished() ? "FINISHED" : "PLAYING");
    o.put("started", state != null);
    o.put("cardsDealt", state != null && !competeDealerPhase);
    o.put("currentSeat", currentSeat());
    o.put("currentPlayerId", players.getOrDefault(currentSeat(), 0L));
    o.put("finished", roundFinished());
    o.put("matchFinished", matchFinished);
    o.put("canContinue", roundFinished() && !matchFinished);
    o.put("winnerSeat", winnerSeat());
    o.put("bankerSeat", bankerSeat);
    if (activeRequiredFirstCard != null)
      o.put("activeRequiredFirstCard", activeRequiredFirstCard);
    o.put("competeDealerSeat", competeDealerSeat);
    o.put("seats", Map.copyOf(seats));
    // LAST_ONLY restricts seat-by-seat history. Public rank counts still
    // identify the opening turn after reconnection.
    // Derive counts from the persisted round ledger so reconnect and rematch
    // cannot disagree with the authoritative played-card lifecycle.
    List<Integer> publicPlayedRankCounts = new ArrayList<>(Collections.nCopies(16, 0));
    playedCardsBySeat.values().forEach(cards -> cards.forEach(card -> {
      int rank = Math.floorMod(card, 100);
      if (rank < 3 || rank > 15)
        throw new IllegalStateException("invalid PDK played rank: roomId=" + roomId
            + ", roundNo=" + roundNo + ", card=" + card);
      publicPlayedRankCounts.set(rank, publicPlayedRankCounts.get(rank) + 1);
    }));
    o.put("publicPlayedRankCounts", List.copyOf(publicPlayedRankCounts));
    o.put("observers", Map.copyOf(observers));
    if (hasPlayerOwner() && viewer == ownerId)
      o.put("selectedInitialHands", selectedInitialHands.entrySet().stream()
          .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey,
              entry -> List.copyOf(entry.getValue()))));
    PdkAdvancedRules.RoomGovernance governance =
        family.rules().config().advancedRules().governance();
    o.put("settlementPresentation", governance.settlementPresentation().name());
    o.put("distanceWarningEnabled", governance.distanceWarningEnabled());
    o.put("textChatEnabled", governance.textChatEnabled());
    o.put("interactionEnabled", governance.interactionEnabled());
    List<CardCombination> visiblePlays =
        family.rules().config().playedCardVisibility()
                == PaoDeKuaiConfig.PlayedCardVisibility.ALL_IN_ORDER
            ? List.copyOf(playedCards)
            : (playedCards.isEmpty()
                ? List.of()
                : List.of(playedCards.get(playedCards.size() - 1)));
    o.put("playedCards", visiblePlays);
    o.put("playHistory", roundFinished() ? List.copyOf(playHistory) : List.of());
    o.put("stockCount", undealtCards.size());
    // Legacy fields remain wire-compatible projections; tableSnapshot is the only
    // state contract consumed by the rewritten PDK client.
    o.put("lastActions", List.copyOf(lastActions.values()));
    o.put("trickId", trickId);
    o.put("trickReset", state != null && state.previous() == null);
    if (state != null && state.previous() != null)
      o.put(
          "currentTrick",
          Map.of(
              "seat",
              state.previousSeat(),
              "type",
              state.previous().type(),
              "primaryRank",
              state.previous().primaryRank(),
              "cards",
              state.previous().cards()));
    else o.put("currentTrick", Map.of());
    o.put("tableSnapshot", tableSnapshot());
    o.put("operationDeadline", deadline.toMap());
    o.put("nextRoundDeadline", nextRoundDeadline.toMap());
    o.put("serverEpochMillis", time.epochMillis());
    o.put("dissolved", dissolved);
    o.put("dissolveReason", dissolveReason);
    if (dissolveVote != null) o.put("dissolveVote", dissolveVote.toMap());
    return Map.copyOf(o);
  }

  /** Complete, reconnect-safe table projection. Clients must not infer it from ledger order. */
  private Map<String, Object> tableSnapshot() {
    Map<String, Object> comparison = new LinkedHashMap<>();
    if (state != null && state.previous() != null) {
      comparison.put("trickId", trickId);
      comparison.put("seat", state.previousSeat());
      comparison.put("cards", List.copyOf(state.previous().cards()));
      comparison.put("cardType", state.previous().type());
      comparison.put("primaryRank", state.previous().primaryRank());
      String operationId = "";
      int playIndex = 0;
      for (int index = tableOperations.size() - 1; index >= 0; index--) {
        Map<String, Object> action = tableOperations.get(index);
        if (lng(action.getOrDefault("trickId", -1)) == trickId
            && num(action.getOrDefault("seat", -1)) == state.previousSeat()
            && "play".equals(String.valueOf(action.get("action")))) {
          operationId = String.valueOf(action.getOrDefault("operationId", ""));
          playIndex = num(action.getOrDefault("playIndex", 0));
          break;
        }
      }
      comparison.put("operationId", operationId);
      comparison.put("playIndex", playIndex);
    }
    List<Map<String, Object>> currentTrickOperations =
        tableOperations.stream().filter(action -> lng(action.getOrDefault("trickId", -1)) == trickId).toList();
    Map<String, Object> lastOperation = tableOperations.isEmpty()
        ? Map.of() : tableOperations.get(tableOperations.size() - 1);
    Map<String, Object> snapshot = new LinkedHashMap<>();
    snapshot.put("stateVersion", stateVersion);
    snapshot.put("trickId", trickId);
    snapshot.put("turnSeat", currentSeat());
    snapshot.put("phase", tablePhase());
    snapshot.put("passSeats", state == null ? List.of() : state.passed().stream().sorted().toList());
    snapshot.put(
        "displayMode",
        family.rules().config().playedCardVisibility() == PaoDeKuaiConfig.PlayedCardVisibility.ALL_IN_ORDER
            ? "ALL_IN_ORDER" : "LAST_ONLY");
    snapshot.put("comparison", Map.copyOf(comparison));
    snapshot.put("lastOperation", lastOperation);
    snapshot.put("operations", List.copyOf(tableOperations));
    snapshot.put("trickOperations", currentTrickOperations);
    return Map.copyOf(snapshot);
  }

  private String tablePhase() {
    if (dissolved) return "DISSOLVED";
    if (state == null) return "WAITING";
    if (directWinnerSeat >= 0) return "DIRECT_WIN";
    if (competeDealerPhase) return "COMPETE_DEALER";
    return state.finished() ? "FINISHED" : state.previous() == null ? "TRICK_OPEN" : "TRICK_ACTIVE";
  }

  private Map<String, Object> seatView(
      int seat,
      long playerId,
      List<Integer> cards,
      Integer viewerSeat,
      Map<Long, Long> roundScores) {
    Map<String, Object> view = new LinkedHashMap<>();
    view.put("playerId", playerId);
    view.put("name", "玩家" + playerId);
    view.put("headImageUrl", "");
    view.put("ready", readySeats.contains(seat));
    view.put("continued", continueSeats.contains(seat));
    view.put("hosting", hostingSeats.contains(seat));
    view.put("offline", offlineSinceEpochMillis.containsKey(playerId));
    view.put(
        "cards",
        seat == Objects.requireNonNullElse(viewerSeat, -1) || roundFinished()
            ? cards
            : Collections.nCopies(cards.size(), 0));
    view.put("remainingCards", roundFinished() ? List.copyOf(cards) : List.of());
    view.put(
        "playedCards",
        roundFinished()
                || family.rules().config().playedCardVisibility()
                    == PaoDeKuaiConfig.PlayedCardVisibility.ALL_IN_ORDER
            ? List.copyOf(playedCardsBySeat.getOrDefault(seat, List.of()))
            : List.of());
    view.put("initialPatterns", roundFinished()
        ? initialPatternsBySeat.getOrDefault(seat, List.of()) : List.of());
    view.put("cardCount", cards.size());
    view.put("roundScore", roundScores.getOrDefault(playerId, 0L));
    view.put("totalScore", totalScores.getOrDefault(seat, 0L));
    view.put("winCount", winCounts.getOrDefault(seat, 0));
    view.put("loseCount", loseCounts.getOrDefault(seat, 0));
    return Map.copyOf(view);
  }

  public synchronized int settlementScoreScale(){return family.scoreScale();}

  @Override
  public synchronized Map<String, Object> authoritativeState() {
    Map<String, Object> o = new LinkedHashMap<>();
    o.put("roomId", roomId);
    o.put("ownerId", ownerId);
    o.put("seatLimit", seatLimit);
    o.put("roundLimit", roundLimit);
    o.put("seed", seed);
    if (hallLocationAdmission) o.put("hallLocationAdmission", true);
    if (exactOpeningLocation) o.put("exactOpeningLocation", true);
    if (openingPassPolicy) o.put("openingPassPolicy", true);
    if (manualPassWhenUnbeatable) o.put("manualPassWhenUnbeatable", true);
    o.put("currentRoundSeed", currentRoundSeed);
    o.put("shuffleSequence", shuffleSequence);
    o.put("roundNo", roundNo);
    o.put("players", Map.copyOf(players));
    o.put("observers", Map.copyOf(observers));
    o.put("readySeats", List.copyOf(readySeats));
    o.put("continueSeats", List.copyOf(continueSeats));
    o.put("competeRespondedSeats", List.copyOf(competeRespondedSeats));
    o.put("hostingSeats", List.copyOf(hostingSeats));
    o.put("plays", Map.copyOf(plays));
    o.put("bombs", Map.copyOf(bombs));
    o.put("playedCardCounts", Map.copyOf(playedCardCounts));
    o.put(
        "playedCardsBySeat",
        playedCardsBySeat.entrySet().stream()
            .collect(
                java.util.stream.Collectors.toMap(
                    Map.Entry::getKey, e -> List.copyOf(e.getValue()))));
    o.put("initialPatternCounts", Map.copyOf(initialPatternCounts));
    o.put("initialPatternsBySeat", Map.copyOf(initialPatternsBySeat));
    o.put("missedOperations", Map.copyOf(missedOperations));
    o.put("totalScores", Map.copyOf(totalScores));
    o.put("winCounts", Map.copyOf(winCounts));
    o.put("loseCounts", Map.copyOf(loseCounts));
    o.put("offlineSinceEpochMillis", Map.copyOf(offlineSinceEpochMillis));
    o.put("admissions", admissionSnapshot());
    o.put("roundScored", roundScored);
    if (roundScored && scoredAtMillis > 0) o.put("pdkScoredAtMillis", scoredAtMillis);
    o.put("automaticNextRoundCancelled", automaticNextRoundCancelled);
    o.put("ruleVersion", family.profile().version());
    o.put("ruleSnapshotKey", family.ruleSnapshotKey());
    o.put("variantPolicyId", policy.policyId());
    o.put("pdkRuleOptions", lockedRuleOptions);
    o.put("playedCards", List.copyOf(playedCards));
    o.put("selectedInitialHands", selectedInitialHands.entrySet().stream()
        .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, e -> List.copyOf(e.getValue()))));
    o.put("undealtCards", List.copyOf(undealtCards));
    o.put("lastActions", new LinkedHashMap<>(lastActions));
    o.put("tableOperations", List.copyOf(tableOperations));
    o.put("playHistory", List.copyOf(playHistory));
    o.put("trickId", trickId);
    o.put("uiCapabilities", DEFAULT_UI_CAPABILITIES);
    o.put("previousWinnerSeat", previousWinnerSeat == null ? -1 : previousWinnerSeat);
    o.put("initialLeadSeat", initialLeadSeat);
    if (activeRequiredFirstCard != null) o.put("activeRequiredFirstCard", activeRequiredFirstCard);
    o.put("bankerSeat", bankerSeat);
    o.put("directWinnerSeat", directWinnerSeat);
    o.put("jinHuaWinnerSeat", jinHuaWinnerSeat);
    o.put("competeDealerSeat", competeDealerSeat);
    o.put("competeCursor", competeCursor);
    o.put("competeDealerPhase", competeDealerPhase);
    o.put("state", state == null ? "WAITING" : state);
    if (preservedTurnVersion >= 0 && deadline.open())
      o.put("preservedTurnVersion", preservedTurnVersion);
    o.put("operationDeadline", deadline.toMap());
    o.put("nextRoundDeadline", nextRoundDeadline.toMap());
    o.put("nextRoundDeadlineStateVersion", nextRoundDeadlineStateVersion);
    if (publishedRoundLimit && roundLimitAtEpochMillis > 0L)
      o.put(ROUND_LIMIT_AT, roundLimitAtEpochMillis);
    o.put("stateVersion", stateVersion);
    o.put("dissolved", dissolved);
    o.put("dissolveReason", dissolveReason);
    if (dissolveVote != null) o.put("dissolveVote", dissolveVote.toMap());
    return Map.copyOf(o);
  }

  public synchronized List<Object> recordedEvents() {
    return List.copyOf(events);
  }

  public static StatePayload replay(StatePayload base, List<Object> orderedEvents) {
    Map<String, Object> current = new LinkedHashMap<>(base.asMap());
    long version = current.get("stateVersion") instanceof Number n ? n.longValue() : 0;
    for (Object raw : orderedEvents) {
      if (!(raw instanceof Map<?, ?> event))
        throw new IllegalArgumentException("invalid poker replay event");
      long next = lng(event.get("version"));
      if (next != version + 1) throw new IllegalArgumentException("poker replay version gap");
      Object after = event.get("after");
      if (!(after instanceof Map<?, ?> map))
        throw new IllegalArgumentException("invalid poker replay snapshot");
      Map<String, Object> replacement = new LinkedHashMap<>();
      for (Map.Entry<?, ?> entry : map.entrySet())
        replacement.put(String.valueOf(entry.getKey()), entry.getValue());
      current = replacement;
      if (lng(current.get("stateVersion")) != next)
        throw new IllegalArgumentException("poker replay payload version mismatch");
      version = next;
    }
    return StatePayload.copyOf(current);
  }

  public synchronized PokerSettlementCalculator.Detail settlementDetail() {
    if (state == null || !state.finished()) throw new IllegalStateException("round not finished");
    Map<Integer, PokerSettlementCalculator.SeatInput> in = new LinkedHashMap<>();
    players.forEach(
        (seat, id) ->
            in.put(
                seat,
                new PokerSettlementCalculator.SeatInput(
                    id,
                    state.hands().get(seat).size(),
                    plays.getOrDefault(seat, 0),
                    bombs.getOrDefault(seat, 0))));
    PokerRuleProfile p = family.profile();
    return new PokerSettlementCalculator()
        .calculate(
            p.version(),
            state.winnerSeat(),
            bankerSeat >= 0 ? bankerSeat : initialLeadSeat,
            in,
            p.bombUnit(),
            p.multiplierCap());
  }

  @Override
  public synchronized SettlementPayload settlement(int round, String version) {
    if (!family.profile().version().equals(version))
      throw new IllegalArgumentException("settlement version differs from rule snapshot");
    return settlementFor(round);
  }

  private SettlementPayload settlementFor(int round) {
    if (!roundFinished()) throw new IllegalStateException("round not finished");
    return policy
        .scoringPolicy()
        .settle(
            new PdkSettlementContext(
                roomId,
                round,
                family.profile().version(),
                winnerSeat(),
                bankerSeat >= 0 ? bankerSeat : initialLeadSeat,
                players,
                state.hands(),
                plays,
                bombs,
                playedCardCounts,
                initialPatternCounts,
                jinHuaWinnerSeat,
                competeDealerSeat,
                family.profile(),
                family.rules().config(),
                family.scoreScale()));
  }

  @Override
  public synchronized int scoredRoundForPersistence() {
    // Negative trustee placeholders are not durable settlement principals.
    return roundNo > 0 && roundScored && roundFinished() && players.values().stream().allMatch(id -> id > 0)
        ? roundNo : 0;
  }

  private static final com.fasterxml.jackson.databind.ObjectWriter ARCHIVE_JSON =
      new com.fasterxml.jackson.databind.ObjectMapper()
          .writer().with(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

  private static String archiveJson(Object value) {
    try {
      return ARCHIVE_JSON.writeValueAsString(value);
    } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
      throw new IllegalStateException("cannot serialize PDK round facts", e);
    }
  }

  /** Project one scored round. No legacy aliases, private hands of others, or request bodies. */
  @Override public synchronized RoundFacts archiveRound(RoundKey key) {
    var identity = GameIdentityPolicy.currentById(key.gameId()).orElseThrow();
    if (!family.usesXmlOpening() || !PdkBusinessCodes.XML_OPENINGS.contains(identity.gameCode())
        || !identity.playVersion().equals(key.playVersion()) || !family.profile().version().equals(key.playVersion())
        || roomId != key.roomId() || stateVersion != key.stateVersion() || key.roundNo() <= 0
        || scoredRoundForPersistence() != key.roundNo() || key.replaySetId() != roundNo - 1
        || key.shortCode() == null || !key.shortCode().matches("[1-9][0-9]{5,7}")
        || scoredAtMillis <= 0 || roundLimit == Integer.MAX_VALUE || roundNo > roundLimit
        || state == null || players.size() != seatLimit || !players.equals(key.seats())
        || !players.containsKey(bankerSeat) || !players.containsKey(winnerSeat())
        || new HashSet<>(players.values()).size() != seatLimit)
      throw new IllegalStateException("PDK archive binding mismatch");

    var payload = settlementFor(roundNo);
    if (!payload.scoreDelta().keySet().equals(new HashSet<>(players.values())))
      throw new IllegalStateException("PDK settlement participants differ");
    var actions = new ArrayList<Map<String,Object>>();
    for (var op : tableOperations) {
      if (!(op.get("occurredAtEpochMillis") instanceof Number t) || t.longValue() <= 0
          || !(op.get("cards") instanceof List<?> cards)
          || !(op.get("seat") instanceof Integer origin) || !players.containsKey(origin)
          || !("play".equals(op.get("action")) || "pass".equals(op.get("action"))))
        throw new IllegalStateException("incomplete PDK operation");
      actions.add(Map.of("seat",origin, "action",op.get("action"), "cards",List.copyOf(cards),
          "cardType",op.get("cardType"),"trickId",op.get("trickId"),"playIndex",op.get("playIndex"),
          "stateVersion",op.get("stateVersion"),"occurredAtEpochMillis",t.longValue()));
    }
    var scores = new TreeMap<Integer,Long>();
    var own = new LinkedHashMap<Long,String>();
    players.forEach((seat,account) -> {
      scores.put(seat,payload.scoreDelta().get(account));
      own.put(account,archiveJson(Map.of("seat",seat,"roundNo",roundNo,
          "remainingCards",List.copyOf(state.hands().get(seat)), "scoreDelta",scores.get(seat),
          "totalScore",totalScores.get(seat),"operations",actions)));
    });
    return new RoundFacts(archiveJson(Map.of("roomId",roomId,"roundNo",roundNo,"roundLimit",roundLimit,
        "bankerSeat",bankerSeat,"winnerSeat",winnerSeat(),"scoreDelta",scores,
        "scoreScale",family.scoreScale(),"totalScores",totalScores,"scoredAtMillis",scoredAtMillis)),own);
  }

  private boolean usesSharedReadiness() {
    return PUBLISHED_PDK_VERSIONS.contains(family.profile().version());
  }

  @Override public Optional<AutomaticNextRoundAuthority> automaticNextRound() {
    return usesSharedReadiness() ? Optional.of(this) : Optional.empty();
  }

  @Override public Duration settlementDisplayDuration() {
    return usesAutomaticNextRound() ? FLOATING_SETTLEMENT_NEXT_ROUND_DELAY
        : AutomaticNextRoundAuthority.super.settlementDisplayDuration();
  }

  @Override
  public synchronized Optional<SettledRound> settledRoundForAutomaticReadiness(java.time.Instant now) {
    if (continuousPopupOfferRound <= 0 || continuousPopupOfferRound != roundNo
        || scoredRoundForPersistence() != roundNo || roundNo >= roundLimit
        || dissolved || automaticNextRoundCancelled || competeDealerPhase
        || players.size() != seatLimit || !connectedPopupParticipants.containsAll(players.values())
        || dissolveVote != null && dissolveVote.decision(now) == DissolveDecision.WAITING)
      return Optional.empty();
    return Optional.of(new SettledRound(roundNo, players, true));
  }

  @Override
  public synchronized Optional<Advance> advanceAfterAutomaticReadiness(SettledRound verified,
      java.time.Instant now) {
    if (!settledRoundForAutomaticReadiness(now).filter(verified::equals).isPresent()) return Optional.empty();
    previousWinnerSeat = winnerSeat();
    continuousPopupOfferRound = 0;
    state = null;
    readySeats.clear();
    readySeats.addAll(players.keySet());
    start();
    stateVersion = Math.addExact(stateVersion, 1);
    deadline = OperationDeadline.none();
    if (!roundFinished()) openDeadline("popup-automatic-ready", now);
    events.add(Map.of("version", stateVersion, "after", authoritativeState()));
    return Optional.of(new Advance(roundNo, players, scoredRoundForPersistence() == roundNo,
        new ReplayFrame(roundNo - 1, "replay.pdk.lifecycle_resp", ReplayView.CARD_TABLE_PRIVATE)));
  }

  private boolean roundFinished() {
    return state != null && (state.finished() || directWinnerSeat >= 0);
  }

  private int winnerSeat() {
    return state == null ? -1 : directWinnerSeat >= 0 ? directWinnerSeat : state.winnerSeat();
  }

  private int currentSeat() {
    return state == null
        ? -1
        : competeDealerPhase ? competeCursor : roundFinished() ? winnerSeat() : state.currentSeat();
  }

  private void requirePlaying() {
    if (state == null || competeDealerPhase || roundFinished())
      throw new IllegalStateException("round is not accepting card operations");
  }

  private void resetHosting(int seat) {
    if (referenceAutomaticOperation) return;
    missedOperations.put(seat, 0);
    hostingSeats.remove(seat);
  }

  private void openDeadline(String operation) {
    openDeadline(operation, time.now());
  }

  private void openDeadline(String operation, java.time.Instant now) {
    preservedTurnVersion = -1;
    String operationId = roundNo + "-" + stateVersion + "-" + operation;
    int seat = currentSeat();
    PdkAdvancedRules rules = family.rules().config().advancedRules();
    if (!hostingSeats.contains(seat) && (rules.unlimitedOperationTime()
        || family.usesXmlOpening()
            && rules.hostingMissThreshold() < 0)) {
      deadline = OperationDeadline.unlimited(operationId, seat);
      LOGGER.log(System.Logger.Level.INFO,
          "[PdkOperationWindow] opened unlimited roomId={0} roundNo={1} stateVersion={2} operationId={3} seat={4} playerId={5}",
          roomId, roundNo, stateVersion, operationId, seat, players.get(seat));
      return;
    }
    int timeoutSeconds = hostingSeats.contains(seat) ? 1 : rules.operationTimeoutSeconds();
    deadline = new OperationDeadline(operationId, seat, now.plusSeconds(timeoutSeconds));
  }

  private boolean usesAutomaticNextRound() {
    return family.rules().config().advancedRules().governance().settlementPresentation()
        == PdkAdvancedRules.SettlementPresentation.FLOATING;
  }

  private void armAutomaticNextRound() {
    if (usesSharedReadiness() || !usesAutomaticNextRound()
        || automaticNextRoundCancelled
        || dissolved
        || roundNo >= roundLimit) {
      clearAutomaticNextRound();
      return;
    }
    nextRoundDeadline =
        OperationDeadline.open(
            "pdk-next-round-" + roundNo + "-" + stateVersion,
            winnerSeat(),
            FLOATING_SETTLEMENT_NEXT_ROUND_DELAY,
            time);
    nextRoundDeadlineStateVersion = stateVersion;
  }

  private void clearAutomaticNextRound() {
    nextRoundDeadline = OperationDeadline.none();
    nextRoundDeadlineStateVersion = -1;
  }

  private void startAutomaticNextRound(OperationDeadline expected) {
    if (!expected.equals(nextRoundDeadline)
        || stateVersion != nextRoundDeadlineStateVersion
        || !roundFinished()
        || roundNo >= roundLimit
        || dissolved
        || !usesAutomaticNextRound()) return;
    previousWinnerSeat = winnerSeat();
    state = null;
    readySeats.clear();
    readySeats.addAll(players.keySet());
    clearAutomaticNextRound();
    start();
  }

  @Override
  public synchronized OperationDeadline operationDeadline() {
    return deadline;
  }

  @Override
  public OperationDeadlineArbiter deadlineArbiter() {
    return arbiter;
  }

  @Override
  public synchronized List<String> invariantViolations() {
    List<String> e = new ArrayList<>();
    if (roundLimit <= 0 || roundNo < 0 || roundNo > roundLimit) e.add("INVALID_ROUND_LIMIT");
    if (dissolved && (deadline.open() || nextRoundDeadline.open()))
      e.add("DISSOLVED_ROOM_REQUIRES_CLOSED_DEADLINES");
    if (nextRoundDeadline.open()
        && (!roundFinished()
            || roundNo >= roundLimit
            || !usesAutomaticNextRound()
            || automaticNextRoundCancelled
            || dissolved
            || nextRoundDeadlineStateVersion != stateVersion))
      e.add("INVALID_NEXT_ROUND_DEADLINE");
    if (!nextRoundDeadline.open() && nextRoundDeadlineStateVersion != -1)
      e.add("INVALID_NEXT_ROUND_DEADLINE_VERSION");
    if (new HashSet<>(players.values()).size() != players.size()) e.add("DUPLICATE_PLAYER");
    if (!players.keySet().containsAll(hostingSeats)) e.add("INVALID_HOSTING_SEAT");
    if (state != null) {
      try {
        family
            .profile()
            .validatePlayerCount(players.size(), family.rules().config().cardsPerPlayer());
      } catch (RuntimeException bad) {
        e.add("INVALID_PLAYER_PROFILE");
      }
      if (!players.containsKey(initialLeadSeat) || !players.containsKey(bankerSeat))
        e.add("INVALID_INITIAL_LEAD");
      if (competeDealerPhase && !players.containsKey(competeCursor))
        e.add("INVALID_COMPETE_CURSOR");
      if (directWinnerSeat >= 0 && !players.containsKey(directWinnerSeat))
        e.add("INVALID_DIRECT_WINNER");
      if (state.previous() == null && (!state.passed().isEmpty() || state.previousSeat() != -1))
        e.add("INVALID_EMPTY_TRICK");
      if (state.previous() != null && !players.containsKey(state.previousSeat()))
        e.add("INVALID_PREVIOUS_SEAT");
      if (state.finished()
          && (!players.containsKey(state.winnerSeat())
              || state.currentSeat() != state.winnerSeat()
              || (!state.hands().getOrDefault(state.winnerSeat(), List.of(1)).isEmpty()
                  && !isRobberSpringRoundWinner(state.winnerSeat()))))
        e.add("INVALID_WINNER");
      if (!plays.keySet().equals(players.keySet())
          || !bombs.keySet().equals(players.keySet())
          || !playedCardCounts.keySet().equals(players.keySet())
          || !initialPatternCounts.keySet().equals(players.keySet())
          || !initialPatternsBySeat.keySet().equals(players.keySet())
          || !missedOperations.keySet().equals(players.keySet())
          || plays.values().stream().anyMatch(v -> v < 0)
          || bombs.values().stream().anyMatch(v -> v < 0)
          || playedCardCounts.values().stream().anyMatch(v -> v < 0)
          || initialPatternCounts.values().stream().anyMatch(v -> v < 0)
          || missedOperations.values().stream().anyMatch(v -> v < 0)) e.add("INVALID_STATS");
      if (!players.keySet().equals(state.hands().keySet())) e.add("SEAT_HAND_MISMATCH");
      if (activeRequiredFirstCard != null) {
        int committedPlays = plays.values().stream().mapToInt(Integer::intValue).sum();
        if (roundNo > family.rules().config().advancedRules().requiredFirstCardRounds())
          e.add("STALE_REQUIRED_FIRST_CARD_ROUND");
        if (committedPlays != 0 || state.previous() != null)
          e.add("STALE_REQUIRED_FIRST_CARD_AFTER_PLAY");
        if (!state.hands().getOrDefault(bankerSeat, List.of()).contains(activeRequiredFirstCard))
          e.add("REQUIRED_FIRST_CARD_NOT_OWNED_BY_BANKER");
      }
      if (state.hands().values().stream()
          .anyMatch(h -> h.size() > family.profile().maximumHandSize())) e.add("HAND_BUDGET");
      if (!players.keySet().containsAll(state.passed())
          || state.passed().contains(state.currentSeat())
          || state.passed().contains(state.previousSeat())) e.add("INVALID_PASSED");
      Set<Integer> seen = new HashSet<>();
      for (List<Integer> hand : state.hands().values())
        for (int card : hand)
          try {
            PokerCardCodec.validate(card);
            if (!family.profile().deck().contains(card)) e.add("CARD_OUTSIDE_PROFILE");
            if (!seen.add(card)) e.add("CARD_OWNERSHIP");
          } catch (IllegalArgumentException bad) {
            e.add("INVALID_CARD");
          }
      List<Integer> conserved = new ArrayList<>();
      state.hands().values().forEach(conserved::addAll);
      playedCardsBySeat.values().forEach(conserved::addAll);
      conserved.addAll(undealtCards);
      Set<Integer> conservedSet = new HashSet<>(conserved);
      if (conserved.size() != family.profile().deckSize()
          || conservedSet.size() != conserved.size()
          || !conservedSet.equals(new HashSet<>(family.profile().deck())))
        e.add("CARD_CONSERVATION");
      if (playedCardsBySeat.entrySet().stream().anyMatch(entry ->
              playedCardCounts.getOrDefault(entry.getKey(), 0) != entry.getValue().size()))
        e.add("PLAYED_CARD_COUNT_MISMATCH");
    }
    return List.copyOf(e);
  }

  private boolean tickReferenceOperation(java.time.Instant now) {
    int threshold = family.rules().config().advancedRules().hostingMissThreshold();
    int seat = state.currentSeat();
    boolean hosted = hostingSeats.contains(seat);
    if (hosted) {
      // Only a hosted seat can act here. The same selector applies the
      // frozen rules to a legal whole-hand finish or an ordinary turn.
      List<Integer> cards = referenceAutomaticCards(seat);
      if (cards != null) return applyTimedPdkAction(now, seat, "play", cards, true);
      if (state.previous() == null) return false;
      return applyTimedPdkAction(now, seat, "pass", List.of(), true);
    }
    if (state.previous() != null && !hasLegalResponse(seat))
      return applyTimedPdkAction(now, seat, "pass", List.of(), false);
    // The first expiry with a legal choice cannot commit a play. Only a ruleset
    // that explicitly opted into miss-based hosting opens another timed window;
    // activating hosting and executing a player's card are separate transitions.
    return recordPdkMissAndWait(now, threshold);
  }

  private boolean applyTimedPdkAction(java.time.Instant now, int seat, String action, List<Integer> cards, boolean hosted) {
    if (state.currentSeat() != seat) return false;
    OperationDeadline expired = deadline;
    boolean[] committed = {false};
    AuthoritativeTimeSource fixed = new AuthoritativeTimeSource(java.time.Clock.fixed(now, java.time.ZoneOffset.UTC));
    arbiter.resolveTimeout(expired, fixed, () -> {
      referenceAutomaticOperation = hosted;
      try { execute(referenceAutomaticRequest(seat, action, cards)); committed[0] = true; }
      finally { referenceAutomaticOperation = false; }
    });
    return committed[0];
  }

  private boolean recordPdkMissAndWait(java.time.Instant now, int threshold) {
    int seat = deadline.seatId();
    OperationDeadline expired = deadline;
    boolean[] committed = {false};
    AuthoritativeTimeSource fixed = new AuthoritativeTimeSource(java.time.Clock.fixed(now, java.time.ZoneOffset.UTC));
    arbiter.resolveTimeout(expired, fixed, () -> {
      if (threshold > 0) {
        int misses = missedOperations.merge(seat, 1, Integer::sum);
        if (misses >= threshold) hostingSeats.add(seat);
      }
      stateVersion = Math.addExact(stateVersion, 1);
      preservedTurnVersion = -1;
      String next = roundNo + "-" + stateVersion + "-timeout-awaiting-player";
      deadline = threshold <= 0 && !hostingSeats.contains(seat)
          ? OperationDeadline.unlimited(next, seat)
          : new OperationDeadline(next, seat,
              now.plusSeconds(hostingSeats.contains(seat) ? 1 : family.rules().config().advancedRules().operationTimeoutSeconds()));
      events.add(Map.of("version", stateVersion, "after", authoritativeState()));
      committed[0] = true;
    });
    return committed[0];
  }

  private void requireCurrentTurn(GameCommandRequest request) {
    CommandPayload body = commandBody(request);
    if (!deadline.open() || deadline.seatId() != request.seatId()
        || state.currentSeat() != request.seatId()
        || !matchesTurnVersion(body.get("expectedStateVersion"))
        || !matchesTurnNumber(body.get("trickId"), trickId)
        || !deadline.operationId().equals(body.get("operationId"))) {
      throw new IllegalStateException("stale PDK turn");
    }
    if (body.get("automaticPass") != null && !(body.get("automaticPass") instanceof Boolean))
      throw new IllegalArgumentException("invalid automaticPass flag");
  }

  private boolean matchesTurnVersion(Object value) {
    if (matchesTurnNumber(value, stateVersion)) return true;
    if (preservedTurnVersion < 0 || !(value instanceof Long || value instanceof Integer)) return false;
    long version = ((Number)value).longValue();
    return version >= preservedTurnVersion && version < stateVersion;
  }

  private boolean matchesTurnNumber(Object value, long expected) {
    if (value instanceof Long l) return l == expected;
    if (value instanceof Integer i) return i == expected;
    if (family.usesXmlOpening() || !(value instanceof Number n) || !Double.isFinite(n.doubleValue()))
      return false;
    return n.longValue() == expected
        && new java.math.BigDecimal(n.toString()).compareTo(java.math.BigDecimal.valueOf(expected)) == 0;
  }

  /** A missing/unsupported proof fails closed; the hint ranking never decides if PASS is legal. */
  private boolean hasLegalResponse(int seat) {
    if (state.currentSeat() != seat || state.previous() == null) return true;
    if (checkedResponseState != state) {
      checkedResponseContainsLegalPlay = findLegalResponse(seat);
      checkedResponseState = state;
    }
    return checkedResponseContainsLegalPlay;
  }

  private boolean[] responseSizes(List<Integer> hand) {
    var rules = family.rules();
    Map<Integer,Integer> ranks = new HashMap<>();
    for (int card : hand) ranks.merge(PokerCardCodec.rank(card),1,Integer::sum);
    boolean handCouldContainBomb = ranks.entrySet().stream().anyMatch(entry -> entry.getValue() >= 4
        || entry.getValue() >= 3 && rules.config().specialTripleBombRanks().contains(entry.getKey()));
    boolean[] possibleCounts = new boolean[hand.size()+1];
    for (int size=1;size<=hand.size();size++)
      possibleCounts[size] = rules.couldBeatWithCardCount(size,state.previous(),hand.size(),handCouldContainBomb);
    return possibleCounts;
  }

  private boolean findLegalResponse(int seat) {
    List<Integer> hand = state.hands().get(seat);
    if (hand == null || hand.isEmpty() || hand.size() > 18) return true;
    GameCommandRequest probe = referenceAutomaticRequest(seat, "play", List.of());
    PaoDeKuaiContext context = context(probe);
    boolean[] possibleCounts = responseSizes(hand);
    // Exhaust all possible physical subsets at legal sizes, including different
    // suits and all configured bomb families, rather than ranking one suggestion.
    // Enumerate only admissible cardinalities. The 18-card bound keeps every
    // same-popcount successor (including the sentinel) inside a positive int.
    // Every reply to a triple (including bombs and a short final triple)
    // contains at least three cards of one rank. Keep all physical suits.
    int[] triples = null;
    if (state.previous().type().startsWith("TRIPLE")) {
      int[] groups = new int[18];
      for (int i = 0; i < hand.size(); i++) groups[PokerCardCodec.rank(hand.get(i))] |= 1 << i;
      int count = 0;
      for (int group : groups) if (Integer.bitCount(group) >= 3) groups[count++] = group;
      if (count == 0) return false;
      triples = java.util.Arrays.copyOf(groups, count);
    }
    int limit = 1 << hand.size();
    for (int size = 1; size <= hand.size(); size++) {
      if (!possibleCounts[size]) continue;
      for (int mask = (1 << size) - 1; mask < limit; ) {
        int selected = mask;
        int low = Integer.lowestOneBit(mask);
        int carry = mask + low;
        mask = carry | (((carry ^ mask) >>> 2) / low);
        // Neither one nor two cards can form a bomb or a short-wing finish.
        if (size <= 2) {
          int rank = PokerCardCodec.rank(hand.get(Integer.numberOfTrailingZeros(selected)));
          if (rank <= state.previous().primaryRank()) continue;
          if (size == 2 && rank != PokerCardCodec.rank(hand.get(Integer.numberOfTrailingZeros(selected & (selected-1))))) continue;
        }
        if (triples != null) {
          boolean found = false;
          for (int group : triples) if (Integer.bitCount(selected & group) >= 3) { found = true; break; }
          if (!found) continue;
        }
        List<Integer> candidate = new ArrayList<>(size);
        for (int bits = selected; bits != 0; bits &= bits - 1)
          candidate.add(hand.get(Integer.numberOfTrailingZeros(bits)));
        if (legalPlay(policy, state.previous(), context, probe, candidate) != null) return true;
      }
    }
    return false;
  }

  /** Legal-intent planning only; no state, deadline or score is changed here. */
  @Override public synchronized Map<String,Object> developmentAction(long participantId) {
    Integer seat=seatOfNullable(participantId);
    if(seat==null||state==null||roundFinished()||dissolved)return Map.of();
    if(competeDealerPhase){
      if(currentSeat()!=seat)return Map.of();
      return Map.of("messageId","common.room.compete_dealer_req","body",Map.of("compete",false));
    }
    if(state.currentSeat()!=seat)return Map.of();
    // Recovery comparisons must not vary with scheduling or GC pauses.
    List<Integer> selected=referenceAutomaticCards(seat);
    if(selected==null&&state.previous()==null)return Map.of();
    return Map.of("messageId",selected==null?"common.room.pass_req":"common.room.play_req",
      "body",Map.of("cards",selected==null?List.of():selected,"expectedStateVersion",stateVersion,
          "trickId",trickId,"operationId",deadline.operationId()));
  }
  private List<Integer> referenceAutomaticCards(int seat) {
    GameCommandRequest probe = referenceAutomaticRequest(seat, "play", List.of());
    return new PdkHostedDecision(policy, state.previous(), context(probe), probe).choose();
  }

  static CardCombination legalPlay(PdkVariantPolicy policy, CardCombination previous,
      PaoDeKuaiContext turn, GameCommandRequest probe, List<Integer> selected) {
    var rules = policy.family().rules();
    if (rules.turnViolation(selected, turn) != null) return null;
    CardCombination move = rules.recognizeCandidate(selected, turn);
    if (move == null || !policy.patternAllowed(move)) return null;
    policy.cardPatternPolicy().validate(probe, move, turn);
    return rules.canBeat(move, previous, turn) ? move : null;
  }

  private GameCommandRequest referenceAutomaticRequest(int seat,String action,List<Integer> cards){
    return new GameCommandRequest("poker.reference."+action+"_req","reference-timeout-"+roomId+"-"+roundNo+"-"+stateVersion,
        Math.addExact(stateVersion,1),roomId,roundNo,family.profile().version(),Long.toString(players.get(seat)),seat,
        Map.of("cards",cards,"expectedStateVersion",stateVersion,"trickId",trickId,"operationId",deadline.operationId()));
  }

  @Override
  public synchronized boolean tickLifecycle(java.time.Instant now) {
    if (dissolved) return false;
    if (dissolveVote != null) {
      DissolveDecision decision = dissolveVote.decision(now);
      if (decision == DissolveDecision.EXPIRED_APPROVED) {
        markDissolved("VOTE_TIMEOUT_APPROVED");
        recordLifecycleMutation();
        return true;
      }
      if (decision == DissolveDecision.EXPIRED_REJECTED
          && (!publishedRoundLimit || !"VOTE_TIMEOUT_REJECTED".equals(dissolveReason))) {
        dissolveReason = "VOTE_TIMEOUT_REJECTED";
        recordLifecycleMutation();
        return true;
      }
      // At the cap, leave an existing vote to resolve; don't auto-play anymore.
      if (decision == DissolveDecision.WAITING && publishedRoundLimitReached(now)) return false;
    }
    if (publishedRoundLimitReached(now)) {
      // Like an approved dissolve, only previously settled rounds survive.
      // Do not synthesize a poker move, winner, settlement, or fee.
      markDissolved("ROUND_TIME_LIMIT");
      recordLifecycleMutation();
      return true;
    }
    if (nextRoundDeadline.open()) {
      if (now.isBefore(nextRoundDeadline.deadline())) return false;
      OperationDeadline expired = nextRoundDeadline;
      AuthoritativeTimeSource fixed =
          new AuthoritativeTimeSource(java.time.Clock.fixed(now, java.time.ZoneOffset.UTC));
      arbiter.resolveTimeout(expired, fixed, () -> startAutomaticNextRound(expired));
      if (!expired.equals(nextRoundDeadline)) {
        stateVersion = Math.addExact(stateVersion, 1);
        if (state != null && !roundFinished()) openDeadline("auto-next-round");
        events.add(Map.of("version", stateVersion, "after", authoritativeState()));
        return true;
      }
      return false;
    }
    if (!deadline.open() || deadline.unlimited() || now.isBefore(deadline.deadline()) || roundFinished()) return false;
    if (!competeDealerPhase) return tickReferenceOperation(now);
    // A normal player must make their own optional dealer decision, too.
    // Existing genuine trusteeship may decline using its already authorized policy.
    if (!hostingSeats.contains(deadline.seatId()))
      return recordPdkMissAndWait(now, family.rules().config().advancedRules().hostingMissThreshold());
    OperationDeadline expired = deadline;
    AuthoritativeTimeSource fixed =
        new AuthoritativeTimeSource(java.time.Clock.fixed(now, java.time.ZoneOffset.UTC));
    boolean[] committed = {false};
    arbiter.resolveTimeout(expired, fixed, () -> {
      competeDealer(expired.seatId(), false);
      committed[0] = true;
    });
    if (!committed[0]) return false;
    stateVersion = Math.addExact(stateVersion, 1);
    if (roundFinished()) {
      deadline = OperationDeadline.none();
      armAutomaticNextRound();
    } else openDeadline("timeout-awaiting-client");
    events.add(Map.of("version", stateVersion, "after", authoritativeState()));
    return true;
  }

  /**
   * XQP ScLs type119 (500055/500056): once a non-dealer successfully puts down any cards, the
   * dealer has failed to make spring.  The player who made that play is the round winner, even
   * when cards remain in that player's hand.
   */
  private boolean endsRobberSpringRound(int seat) {
    PdkAdvancedRules.DealerRule dealerRule = family.rules().config().advancedRules().dealerRule();
    return dealerRule.enabled()
        && dealerRule.mustSpringToWin()
        && competeDealerSeat >= 0
        && seat != competeDealerSeat;
  }

  private void completeRobberSpringRound(int winnerSeat) {
    state =
        new PokerTurnState(
            state.hands(),
            winnerSeat,
            state.previous(),
            state.previousSeat(),
            state.passed(),
            true,
            winnerSeat);
    completeRound();
  }

  private boolean isRobberSpringRoundWinner(int seat) {
    return endsRobberSpringRound(seat) && plays.getOrDefault(seat, 0) > 0;
  }

  private void recordPlay(int seat, CardCombination combination) {
    playedCards.add(combination);
    playedCardsBySeat
        .computeIfAbsent(seat, ignored -> new ArrayList<>())
        .addAll(combination.cards());
    plays.merge(seat, 1, Integer::sum);
    playHistory.add(
        Map.of(
            "playIndex",
            playHistory.size() + 1,
            "playedAtEpochMillis",
            time.epochMillis(),
            "seat",
            seat,
            "type",
            combination.type(),
            "cards",
            List.copyOf(combination.cards())));
  }

  /**
   * The required-card marker is a one-operation authority constraint, not a round decoration.
   * Consume it only after the opening play has passed validation and committed successfully so
   * reconnect and later error handling cannot mistake an already satisfied constraint for
   * a requirement on a second play.
   */
  private void consumeRequiredFirstCard(
      PaoDeKuaiContext context, int seat, List<Integer> cards) {
    if (!context.firstPlay() || activeRequiredFirstCard == null) return;
    int consumed = activeRequiredFirstCard;
    activeRequiredFirstCard = null;
    LOGGER.log(System.Logger.Level.INFO,
        "[PdkRequiredFirstCard] consumed roomId={0} roundNo={1} stateVersion={2} playerId={3} seat={4} requiredCard={5} cards={6}",
        roomId, roundNo, stateVersion, players.get(seat), seat, consumed, cards);
  }

  @Override
  public synchronized boolean isTerminal() {
    return dissolved;
  }

  @Override
  public synchronized String terminalReason() {
    return dissolveReason.isBlank() ? "ROOM_DISSOLVED" : dissolveReason;
  }

  @Override
  public boolean usesFrozenWaitingRoster() { return family.usesXmlOpening(); }

  @Override
  public synchronized Map<Integer, Long> waitingSeats() {
    if (state != null || roundNo != 0 || dissolved || competeDealerPhase || roundScored
        || !selectedInitialHands.isEmpty() || ownerId <= 0) return Map.of();
    return Map.copyOf(players);
  }

  @Override
  public synchronized void releaseWaitingSeats(Map<Integer, Long> departures) {
    var seats = Map.copyOf(departures);
    if (seats.isEmpty() || !waitingSeats().entrySet().containsAll(seats.entrySet()))
      throw new IllegalStateException("WAITING_MEMBER_CONFLICT");
    long next = Math.addExact(stateVersion, 1L);
    seats.forEach((seat, accountId) -> {
      clearWaitingSeat(seat);
      admissions.remove(accountId);
      offlineSinceEpochMillis.remove(accountId);
      if (connectedPopupParticipants.remove(accountId)) continuousPopupOfferRound = 0;
    });
    stateVersion = next;
  }

  private void clearWaitingSeat(int seat) {
    players.remove(seat);
    readySeats.remove(seat);
    continueSeats.remove(seat);
    hostingSeats.remove(seat);
    plays.remove(seat);
    bombs.remove(seat);
    playedCardCounts.remove(seat);
    initialPatternCounts.remove(seat);
    initialPatternsBySeat.remove(seat);
    missedOperations.remove(seat);
    totalScores.remove(seat);
    winCounts.remove(seat);
    loseCounts.remove(seat);
  }

  private void leave(long player, int seat) {
    if (Long.valueOf(player).equals(observers.get(seat))) {
      observers.remove(seat);
      admissions.remove(player);
      return;
    }
    if (!Long.valueOf(player).equals(players.get(seat)))
      throw new SecurityException("seat not owned");
    boolean mayLeaveBeforeDeal = RoomMembershipLifecycle.canLeave(viewFor(player));
    // Compete-dealer is an internal pre-deal stage: no hand has been presented to players yet.
    // Leaving here cancels that pending round and removes the real member instead of replacing
    // them with a trustee placeholder. Ready state is deliberately irrelevant.
    if (competeDealerPhase) abortUndealtRound();
    if (!mayLeaveBeforeDeal && state != null && !state.finished())
      throw new IllegalStateException("cards already dealt");
    if (state != null) {
      players.put(seat, -Math.addExact(Math.multiplyExact(roomId, 10L), seat + 1L));
      hostingSeats.add(seat);
    } else {
      clearWaitingSeat(seat);
    }
    admissions.remove(player);
    offlineSinceEpochMillis.remove(player);
    if (connectedPopupParticipants.remove(player)) continuousPopupOfferRound = 0;
    // Keep the immutable creation identity for recovery. Leaving never elects a new owner.
    if (players.values().stream().noneMatch(id -> id > 0)) markDissolved("EMPTY_ROOM");
  }

  private void abortUndealtRound() {
    state = null;
    roundLimitAtEpochMillis = 0;
    roundNo = Math.max(0, roundNo - 1);
    roundScored = false;
    competeDealerPhase = false;
    competeDealerSeat = -1;
    competeCursor = -1;
    competeRespondedSeats.clear();
    directWinnerSeat = -1;
    jinHuaWinnerSeat = -1;
    activeRequiredFirstCard = null;
    initialLeadSeat = -1;
    bankerSeat = -1;
    undealtCards.clear();
    readySeats.clear();
    deadline = OperationDeadline.none();
    clearAutomaticNextRound();
  }

  private void requestDissolve(long player) {
    seatOf(player);
    automaticNextRoundCancelled = true;
    clearAutomaticNextRound();
    java.time.Instant now = java.time.Instant.ofEpochMilli(time.epochMillis());
    if (state == null) {
      if (!hasPlayerOwner() || player != ownerId)
        throw new SecurityException("only owner can directly dissolve an unstarted room");
      markDissolved("OWNER_DISSOLVED");
      return;
    }
    if (dissolveVote != null && dissolveVote.decision(now) == DissolveDecision.WAITING)
      throw new IllegalStateException("dissolve vote already active");
    dissolveVote =
        DissolveVoteState.start(
            player, new LinkedHashSet<>(players.values()), now.plus(DISSOLVE_VOTE_TIMEOUT), true);
    int threshold = family.rules().config().advancedRules().governance().offlineDissolveSeconds();
    if (threshold > 0)
      for (long participant : players.values()) {
        Long since = offlineSinceEpochMillis.get(participant);
        if (participant != player
            && since != null
            && now.toEpochMilli() - since >= threshold * 1000L)
          dissolveVote = dissolveVote.vote(participant, true, now);
      }
    if (dissolveVote.decision(now) == DissolveDecision.APPROVED)
      markDissolved("OFFLINE_VOTE_APPROVED");
    else dissolveReason = "VOTE_ACTIVE";
  }

  private void voteDissolve(long player, boolean approve) {
    if (state == null)
      throw new IllegalStateException("unstarted room does not use dissolve voting");
    if (dissolveVote == null) throw new IllegalStateException("dissolve vote is not active");
    java.time.Instant now = java.time.Instant.ofEpochMilli(time.epochMillis());
    dissolveVote = dissolveVote.vote(player, approve, now);
    DissolveDecision decision = dissolveVote.decision(now);
    if (decision == DissolveDecision.APPROVED) markDissolved("VOTE_APPROVED");
    else if (decision == DissolveDecision.REJECTED) dissolveReason = "VOTE_REJECTED";
  }

  private void markDissolved(String reason) {
    dissolved = true;
    dissolveReason = reason;
    roundLimitAtEpochMillis = 0;
    automaticNextRoundCancelled = true;
    deadline = OperationDeadline.none();
    clearAutomaticNextRound();
  }

  @Override
  public synchronized void participantPresence(
      long playerId, boolean online, java.time.Instant observedAt) {
    Objects.requireNonNull(observedAt);
    if (seatOfNullable(playerId) == null && observerSeatOf(playerId) == null)
      throw new IllegalStateException("player is not a room member");
    if (online) {
      offlineSinceEpochMillis.remove(playerId);
      if (usesSharedReadiness() && seatOfNullable(playerId) != null) connectedPopupParticipants.add(playerId);
    } else {
      offlineSinceEpochMillis.putIfAbsent(playerId, observedAt.toEpochMilli());
      if (connectedPopupParticipants.remove(playerId) && seatOfNullable(playerId) != null)
        continuousPopupOfferRound = 0;
    }
  }

  @Override
  public synchronized void admitParticipant(
      long playerId, int seatId, RoomAdmissionAuthority.Admission admission) {
    if (playerId <= 0 || seatId < 0 || seatId >= seatLimit)
      throw new IllegalArgumentException("invalid admission identity");
    RoomAdmissionAuthority.Admission value = Objects.requireNonNull(admission),
        normalized =
            new RoomAdmissionAuthority.Admission(
                value.ipAddress() == null ? null : value.ipAddress().strip(),
                value.latitude(),
                value.longitude());
    PdkAdvancedRules.RoomGovernance rule = family.rules().config().advancedRules().governance();
    if (rule.entryMode() != PdkAdvancedRules.EntryMode.OBSERVER || playerId == ownerId)
      enforceAdmission(playerId, normalized);
    admissions.put(playerId, normalized);
  }

  private void enforceAdmission(long playerId, RoomAdmissionAuthority.Admission value) {
    if (value == null) throw new SecurityException("admission facts required");
    PdkAdvancedRules.RoomGovernance rule = family.rules().config().advancedRules().governance();
    if (seatLimit < 3) return;
    String ip = value.ipAddress() == null ? "" : value.ipAddress().strip();
    if (rule.uniqueIpRequired()) {
      if (ip.isEmpty()) throw new SecurityException("IP address required");
      if (admissions.entrySet().stream()
          .filter(entry -> entry.getKey() != playerId)
          .map(Map.Entry::getValue)
          .map(RoomAdmissionAuthority.Admission::ipAddress)
          .filter(Objects::nonNull)
          .map(String::strip)
          .anyMatch(ip::equals)) throw new SecurityException("duplicate room IP rejected");
    }
    if (rule.gpsAdmissionRequired()) {
      if (rule.gpsMinimumDistanceMeters() <= 0 && !exactOpeningLocation)
        throw new IllegalStateException("GPS safety distance is not published");
      // The internal Hall port emits only a room-local digest after checking
      // the locked distance policy in the serialized seat transaction.
      if (hallLocationAdmission && ip.matches("aoo5000:[0-9a-f]{64}")
          && value.latitude() == null && value.longitude() == null) return;
      validateCoordinates(value);
      for (Map.Entry<Long, RoomAdmissionAuthority.Admission> entry : admissions.entrySet()) {
        if (entry.getKey() == playerId) continue;
        validateCoordinates(entry.getValue());
        var other = entry.getValue();
        boolean same = value.latitude().doubleValue() == other.latitude().doubleValue()
            && (Math.abs(value.latitude()) == 90
                || Math.IEEEremainder(value.longitude() - other.longitude(), 360) == 0);
        if (exactOpeningLocation && same || distanceMeters(value, other) < rule.gpsMinimumDistanceMeters())
          throw new SecurityException("room GPS distance rejected");
      }
    }
  }

  private Map<Long, Object> admissionSnapshot() {
    Map<Long, Object> out = new LinkedHashMap<>();
    admissions.forEach(
        (player, value) ->
            out.put(
                player,
                Map.of(
                    "ipAddress",
                    Objects.requireNonNullElse(value.ipAddress(), ""),
                    "latitude",
                    value.latitude() == null ? "" : value.latitude(),
                    "longitude",
                    value.longitude() == null ? "" : value.longitude())));
    return Map.copyOf(out);
  }

  private static Map<Long, RoomAdmissionAuthority.Admission> admissionMap(Object raw) {
    Map<Long, RoomAdmissionAuthority.Admission> out = new LinkedHashMap<>();
    if (raw instanceof Map<?, ?> values)
      values.forEach(
          (key, value) -> {
            if (!(value instanceof Map<?, ?> item))
              throw new IllegalArgumentException("invalid admission snapshot");
            Object lat = item.get("latitude"),
                lon = item.get("longitude"),
                ip = item.get("ipAddress");
            out.put(
                lng(key),
                new RoomAdmissionAuthority.Admission(
                    ip == null ? null : String.valueOf(ip),
                    lat instanceof Number n ? n.doubleValue() : null,
                    lon instanceof Number n ? n.doubleValue() : null));
          });
    return out;
  }

  private static void validateCoordinates(RoomAdmissionAuthority.Admission value) {
    if (value.latitude() == null
        || value.longitude() == null
        || !Double.isFinite(value.latitude())
        || !Double.isFinite(value.longitude())
        || value.latitude() < -90
        || value.latitude() > 90
        || value.longitude() < -180
        || value.longitude() > 180) throw new SecurityException("valid GPS coordinates required");
  }

  private static double distanceMeters(
      RoomAdmissionAuthority.Admission left, RoomAdmissionAuthority.Admission right) {
    double p = Math.PI / 180,
        a = (right.latitude() - left.latitude()) * p,
        b = (right.longitude() - left.longitude()) * p,
        c =
            Math.sin(a / 2) * Math.sin(a / 2)
                + Math.cos(left.latitude() * p)
                    * Math.cos(right.latitude() * p)
                    * Math.sin(b / 2)
                    * Math.sin(b / 2);
    return 6371008.8 * 2 * Math.atan2(Math.sqrt(c), Math.sqrt(1 - c));
  }

  private void recordLifecycleMutation() {
    stateVersion = Math.addExact(stateVersion, 1);
    events.add(Map.of("version", stateVersion, "after", authoritativeState()));
  }

  private void own(long player, int seat) {
    if (state == null) throw new IllegalStateException("round not started");
    ownRoomSeat(player, seat);
  }

  private void ownRoomSeat(long player, int seat) {
    if (!Long.valueOf(player).equals(players.get(seat)))
      throw new SecurityException("seat not owned");
  }

  private int seatOf(long id) {
    Integer s = seatOfNullable(id);
    if (s == null) throw new IllegalStateException("player not seated");
    return s;
  }

  private Integer seatOfNullable(long id) {
    return players.entrySet().stream()
        .filter(e -> e.getValue() == id)
        .map(Map.Entry::getKey)
        .findFirst()
        .orElse(null);
  }

  private Integer observerSeatOf(long id) {
    return observers.entrySet().stream()
        .filter(e -> e.getValue() == id)
        .map(Map.Entry::getKey)
        .findFirst()
        .orElse(null);
  }

  private static PokerTurnState restoreState(Map<?, ?> m) {
    Map<Integer, List<Integer>> hands = listMap(m.get("hands"));
    CardCombination previous = null;
    if (m.get("previous") instanceof Map<?, ?> p)
      previous =
          new CardCombination(
              String.valueOf(p.get("type")), num(p.get("primaryRank")), numbers(p.get("cards")));
    Set<Integer> passed = new LinkedHashSet<>();
    if (m.get("passed") instanceof Collection<?> c) c.forEach(v -> passed.add(num(v)));
    return new PokerTurnState(
        hands,
        num(m.get("currentSeat")),
        previous,
        num(m.get("previousSeat")),
        passed,
        bool(m.get("finished")),
        num(m.get("winnerSeat")));
  }

  private Map<String, Object> lastAction(
      int seat, String action, List<Integer> cards, String cardType, String operationId) {
    Map<String, Object> value = new LinkedHashMap<>();
    value.put("seat", seat);
    value.put("action", action);
    value.put("cards", List.copyOf(cards));
    value.put("cardType", cardType);
    value.put("operationId", operationId);
    value.put("stateVersion", stateVersion + 1);
    // Preserve the authority timestamp used by playback for passes as well as plays.
    long occurredAt = "play".equals(action) && !playHistory.isEmpty()
        ? lng(playHistory.getLast().get("playedAtEpochMillis")) : time.epochMillis();
    value.put("occurredAtEpochMillis", occurredAt);
    value.put("trickId", trickId);
    // The ordinal shown beside Out_Card must be identical to SmallSettlement:
    // only committed plays count. Pass operations remain in tableOperations,
    // but must never create gaps in the visible play-hand sequence.
    value.put("playIndex", "play".equals(action) ? playHistory.size() : 0);
    return Map.copyOf(value);
  }

  private static List<Map<String, Object>> tableOperations(Object value) {
    if (value == null) return List.of();
    if (!(value instanceof Collection<?> items))
      throw new IllegalArgumentException("invalid table operations");
    List<Map<String, Object>> out = new ArrayList<>();
    int operationIndex = 0;
    for (Object raw : items) {
      if (!(raw instanceof Map<?, ?> map))
        throw new IllegalArgumentException("invalid table operation at index=" + operationIndex);
      Map<String, Object> item = stringMap(map);
      String action = String.valueOf(item.getOrDefault("action", "none"));
      List<Integer> cards = item.get("cards") instanceof Collection<?>
          ? cardList(item.get("cards")) : List.of();
      if ("play".equals(action) && cards.isEmpty())
        throw new IllegalArgumentException("play cards required at table operation index=" + operationIndex);
      if ("pass".equals(action) && !cards.isEmpty())
        throw new IllegalArgumentException("pass cards must be empty at table operation index=" + operationIndex);
      Map<String, Object> operation = new LinkedHashMap<>();
      operation.put("seat", num(item.get("seat")));
      operation.put("action", action);
      operation.put("cards", List.copyOf(cards));
      operation.put("cardType", String.valueOf(item.getOrDefault("cardType", "")));
      operation.put("operationId", String.valueOf(item.getOrDefault("operationId", "restored")));
      operation.put("stateVersion", lng(item.getOrDefault("stateVersion", 0)));
      long occurredAt = lng(item.getOrDefault("occurredAtEpochMillis", 0L));
      if (occurredAt > 0) operation.put("occurredAtEpochMillis", occurredAt);
      operation.put("trickId", lng(item.getOrDefault("trickId", 0)));
      operation.put("playIndex", num(item.getOrDefault("playIndex", out.size() + 1)));
      out.add(Map.copyOf(operation));
      operationIndex++;
    }
    return List.copyOf(out);
  }

  private static Map<Integer, Map<String, Object>> lastActions(Object value) {
    Map<Integer, Map<String, Object>> out = new LinkedHashMap<>();
    if (value == null) return out;
    if (!(value instanceof Map<?, ?> items))
      throw new IllegalArgumentException("invalid last actions");
    items.forEach(
        (key, raw) -> {
          if (!(raw instanceof Map<?, ?> map))
            throw new IllegalArgumentException("invalid last action");
          Map<String, Object> item = stringMap(map);
          int seat = num(item.getOrDefault("seat", key));
          String action = String.valueOf(item.getOrDefault("action", "none"));
          List<Integer> cards =
              item.get("cards") instanceof Collection<?> ? cardList(item.get("cards")) : List.of();
          Map<String, Object> restored = new LinkedHashMap<>();
          restored.put("seat", seat);
          restored.put("action", action);
          restored.put("cards", cards);
          restored.put("cardType", String.valueOf(item.getOrDefault("cardType", "")));
          restored.put("operationId", String.valueOf(item.getOrDefault("operationId", "restored")));
          restored.put("stateVersion", lng(item.getOrDefault("stateVersion", 0)));
          long occurredAt = lng(item.getOrDefault("occurredAtEpochMillis", 0L));
          if (occurredAt > 0) restored.put("occurredAtEpochMillis", occurredAt);
          restored.put("trickId", lng(item.getOrDefault("trickId", 0)));
          restored.put("playIndex", num(item.getOrDefault("playIndex", 0)));
          out.put(seat, Map.copyOf(restored));
        });
    return out;
  }

  private static List<Map<String, Object>> playHistory(Object value) {
    if (value == null) return List.of();
    if (!(value instanceof Collection<?> items))
      throw new IllegalArgumentException("invalid play history");
    List<Map<String, Object>> out = new ArrayList<>();
    for (Object item : items) {
      if (!(item instanceof Map<?, ?> map))
        throw new IllegalArgumentException("invalid play history item");
      Map<String, Object> entry = stringMap(map);
      int index = num(entry.get("playIndex")), seat = num(entry.get("seat"));
      List<Integer> cards = numbers(entry.get("cards"));
      if (index != out.size() + 1 || seat < 0)
        throw new IllegalArgumentException("invalid play history order");
      var restored = new LinkedHashMap<String,Object>(Map.of(
          "playIndex", index,
          "seat", seat,
          "type", String.valueOf(entry.get("type")),
          "cards", List.copyOf(cards)));
      Object timestamp = entry.get("playedAtEpochMillis");
      if (timestamp instanceof Long epochMillis)
        restored.put("playedAtEpochMillis", epochMillis);
      else if (timestamp instanceof Integer epochMillis)
        restored.put("playedAtEpochMillis", epochMillis.longValue());
      out.add(Map.copyOf(restored));
    }
    return List.copyOf(out);
  }

  private static Map<Integer, Long> longMap(Object v) {
    Map<Integer, Long> o = new LinkedHashMap<>();
    if (v instanceof Map<?, ?> m) m.forEach((k, x) -> o.put(num(k), lng(x)));
    return o;
  }

  private static Map<Long, Long> longLongMap(Object v) {
    Map<Long, Long> o = new LinkedHashMap<>();
    if (v instanceof Map<?, ?> m) m.forEach((k, x) -> o.put(lng(k), lng(x)));
    return o;
  }

  private static Map<Integer, Integer> intMap(Object v) {
    Map<Integer, Integer> o = new LinkedHashMap<>();
    if (v instanceof Map<?, ?> m) m.forEach((k, x) -> o.put(num(k), num(x)));
    return o;
  }

  private static Map<Integer, List<Integer>> listMap(Object v) {
    Map<Integer, List<Integer>> o = new LinkedHashMap<>();
    if (v instanceof Map<?, ?> m) m.forEach((k, x) -> o.put(num(k), cardList(x)));
    return o;
  }

  private static List<CardCombination> cardCombinations(Object v) {
    if (!(v instanceof Collection<?> values))
      throw new IllegalStateException("missing played card history");
    List<CardCombination> out = new ArrayList<>();
    for (Object value : values) {
      if (value instanceof CardCombination c) out.add(c);
      else if (value instanceof Map<?, ?> m)
        out.add(
            new CardCombination(
                String.valueOf(m.get("type")), num(m.get("primaryRank")), numbers(m.get("cards"))));
      else throw new IllegalArgumentException("invalid played card history");
    }
    return List.copyOf(out);
  }

  private static Map<String, Object> stringMap(Map<?, ?> m) {
    Map<String, Object> o = new LinkedHashMap<>();
    m.forEach((k, v) -> o.put(String.valueOf(k), v));
    return o;
  }

  private static List<Integer> cardList(Object v) {
    if (!(v instanceof Collection<?> c)) throw new IllegalArgumentException("cards required");
    return c.stream().map(PokerAuthoritativeSession::num).toList();
  }

  private static List<Integer> numbers(Object v) {
    List<Integer> c = cardList(v);
    if (c.isEmpty()) throw new IllegalArgumentException("cards required");
    return c;
  }

  private static int num(Object v) {
    return v instanceof Number n ? n.intValue() : Integer.parseInt(String.valueOf(v));
  }

  private static long lng(Object v) {
    return v instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(v));
  }

  /**
   * Derive a non-overlapping deterministic stream from the server-secret master
   * seed. Recovery reads the persisted round seed; public room identity alone can
   * no longer predict or reproduce a deal.
   */
  private static long deriveRoundSeed(
      long masterSeed, long roomId, int round, long dealSequence) {
    long value = masterSeed
        ^ Long.rotateLeft(roomId, 17)
        ^ Long.rotateLeft((long) round, 37)
        ^ (dealSequence * 0x9E3779B97F4A7C15L);
    value = (value ^ (value >>> 30)) * 0xBF58476D1CE4E5B9L;
    value = (value ^ (value >>> 27)) * 0x94D049BB133111EBL;
    return value ^ (value >>> 31);
  }

  private static boolean bool(Object v) {
    return v instanceof Boolean b ? b : Boolean.parseBoolean(String.valueOf(v));
  }

  private static long player(String v) {
    long x = Long.parseLong(v);
    if (x <= 0) throw new IllegalArgumentException("invalid player");
    return x;
  }

  private static String operation(GameCommandRequest r) {
    if ("common.room.dispatch".equals(r.msgId())) {
      Object action = r.body().get("action");
      if (!(action instanceof String value) || value.isBlank())
        throw new IllegalArgumentException("room action is required");
      return value.trim().toLowerCase(Locale.ROOT);
    }
    return leaf(r.msgId());
  }

  private static CommandPayload commandBody(GameCommandRequest r) {
    return r.body();
  }

  private static String leaf(String id) {
    String v = id.substring(id.lastIndexOf('.') + 1);
    return v.endsWith("_req") ? v.substring(0, v.length() - 4) : v;
  }
}
