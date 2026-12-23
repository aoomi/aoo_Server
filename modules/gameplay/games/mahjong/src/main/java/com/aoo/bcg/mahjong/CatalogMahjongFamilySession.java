package com.aoo.bcg.mahjong;

import static com.aoo.bcg.mahjong.MahjongSnapshotFields.map;

import com.aoo.bcg.gamespi.*;
import com.aoo.bcg.gamespi.time.*;
import java.util.*;
import java.util.stream.Collectors;

/** One catalog-routed state machine shared by the five Mahjong gameplay families. */
final class CatalogMahjongFamilySession
    implements WaitingSeatAuthority,
        AuthoritativeGameSession,
        CommonRoomPublicViewProvider,
        RoomAdmissionAuthority,
        RoomLifecycleAuthority,
        ParticipantPresenceAuthority,
        AutomaticNextRoundAuthority,
        com.aoo.bcg.common.room.RoomOwnerBinding.Bound {
  @Override
  public boolean usesFrozenWaitingRoster() {
    return false;
  }

  @Override
  public synchronized Map<Integer, Long> waitingSeats() {
    return usesConfiguredRules()
            && family.reference() != null
            && phase == MahjongSessionPhase.LOBBY
            && configuredMatch.roundNo() == 0
            && !configuredMatch.roomFinished()
        ? core.waitingSeats()
        : Map.of();
  }

  @Override
  public synchronized void releaseWaitingSeats(Map<Integer, Long> departures) {
    var exact = Map.copyOf(departures);
    if (exact.isEmpty() || !waitingSeats().entrySet().containsAll(exact.entrySet()))
      throw new IllegalStateException("WAITING_MEMBER_CONFLICT");
    core.releaseWaitingSeats(exact);
  }

  @Override
  public com.aoo.bcg.common.room.RoomOwnerBinding.Scope roomScope() {
    return core.roomScope();
  }

  @Override
  public long roomCreator() {
    return core.roomCreator();
  }

  @Override
  public synchronized void admitParticipant(
      long player, int seat, RoomAdmissionAuthority.Admission admission) {
    core.admitParticipant(player, seat, admission);
  }

  @Override
  public synchronized void participantPresence(long player, boolean online, java.time.Instant now) {
    core.participantPresence(player, online, now);
  }

  @Override
  public synchronized boolean isTerminal() {
    return core.isTerminal();
  }

  @Override
  public synchronized String terminalReason() {
    return core.terminalReason();
  }

  @Override
  public synchronized RoomSocialDispatch.Roster roomSocialRoster(
      Map<String, Object> authorityState) {
    return core.roomSocialRoster(authorityState);
  }

  private GameCommandResult executeCommonReference(GameCommandRequest request) {
    core.validateCommandContext(request);
    GameCommandRequest forwarded = request;
    String action = "";
    if (request.msgId().equals("common.room.dispatch")) {
      Object raw = request.body().get("action");
      if (!(raw instanceof String text) || text.isBlank())
        throw new IllegalArgumentException("room action required");
      action = text.trim().toLowerCase(java.util.Locale.ROOT);
      if (!Set.of("quick_text", "magic_expression", "voice", "trusteeship").contains(action))
        throw new IllegalArgumentException("unsupported common room action");
      forwarded =
          new GameCommandRequest(
              "common.room." + action + "_req",
              request.requestId(),
              request.sequence(),
              request.roomId(),
              request.roundNo(),
              request.playVersion(),
              request.authenticatedUserId(),
              request.seatId(),
              request.body().asMap());
    }
    GameCommandResult result = core.execute(forwarded);
    boolean social = Set.of("quick_text", "magic_expression", "voice").contains(action);
    if (!social) record("common-room");
    Map<String, Object> body = new LinkedHashMap<>();
    Map<String, Object> clockView =
        social ? Map.of() : viewFor(Long.parseLong(request.authenticatedUserId()));
    body.putAll(clockView);
    body.putAll(result.body().asMap());
    // A core command can have captured its reply before rearming the turn window.
    if (!social)
      for (String key : List.of("operationDeadline", "serverEpochMillis")) {
        if (clockView.containsKey(key)) body.put(key, clockView.get(key));
        else body.remove(key);
      }
    GameCommandResult projected =
        new GameCommandResult(request.msgId().replace("_req", "_resp"), request.requestId(), body);
    return result.roomSocialDelivery() == null
        ? projected
        : projected.withRoomSocialDelivery(result.roomSocialDelivery());
  }

  @Override
  public synchronized boolean tickLifecycle(java.time.Instant now) {
    if (!core.tickLifecycle(now)) return false;
    settleIfFinished(0, core.roundNo(), "timeout-" + core.stateVersion());
    record("reference-timeout");
    return true;
  }

  @Override
  public Optional<AutomaticNextRoundAuthority> automaticNextRound() {
    return usesConfiguredRules() && family.reference() != null
        ? Optional.of(this)
        : Optional.empty();
  }

  private RoundSettlementPresentation settlementPresentation() {
    var locked = family.reference();
    return locked == null ? RoundSettlementPresentation.POPUP : locked.settlementPresentation();
  }

  @Override
  public java.time.Duration settlementDisplayDuration() {
    var presentation = settlementPresentation();
    // Keep the existing 200ms + 1s animation; only postpone the Mahjong auto-deal.
    return presentation == RoundSettlementPresentation.FLOATING
        ? java.time.Duration.ofMillis(2400)
        : presentation.displayDuration();
  }

  @Override
  public synchronized Optional<SettledRound> settledRoundForAutomaticReadiness(
      java.time.Instant now) {
    if (!usesConfiguredRules()
        || phase != MahjongSessionPhase.SETTLED
        || configuredMatch.roomFinished()) return Optional.empty();
    int round = configuredMatch.roundNo();
    return core.automaticReadinessContext(round);
  }

  @Override
  public synchronized Optional<Advance> advanceAfterAutomaticReadiness(
      SettledRound verified, java.time.Instant now) {
    if (!verified.retainedSeatsPresent()
        || settledRoundForAutomaticReadiness(now).filter(verified::equals).isEmpty()
        || !core.applyAutomaticReadiness(verified.number(), verified.originalSeats(), now))
      return Optional.empty();
    phase = MahjongSessionPhase.PLAYING;
    record("automatic-ready");
    return Optional.of(
        new Advance(
            core.roundNo(),
            verified.originalSeats(),
            false,
            new ReplayFrame(
                verified.number(), "replay.mahjong.lifecycle_resp", ReplayView.SEAT_PRIVATE)));
  }

  private final MahjongRegionRuntimeProfile profile;
  private final String version;
  private final Map<String, Object> createRules;
  private final ProfiledMahjongRuleFamily family;
  private final MahjongAuthoritativeSession core;
  private final MahjongSessionJournal journal = new MahjongSessionJournal();
  private final int[] rise;
  private final boolean[] ting;
  private final MahjongMatchSettlementState configuredMatch;
  private final Map<String, String> configuredContinueRequests = new LinkedHashMap<>();
  private MahjongSessionPhase phase = MahjongSessionPhase.LOBBY;

  CatalogMahjongFamilySession(
      long room,
      long owner,
      RulePayload rules,
      MahjongRegionRuntimeProfile profile,
      String version) {
    this.profile = profile;
    this.version = version;
    this.createRules = validated(rules.asMap(), profile);
    this.family = new ProfiledMahjongRuleFamily(profile, createRules);
    int seats = number(createRules, "playerNum", 4);
    long seed =
        usesConfiguredRules() && family.reference() != null
            ? com.aoo.bcg.common.random.SeededGameRandomSource.create().seed()
            : longNumber(createRules, "shuffleSeed", room);
    this.core =
        new MahjongAuthoritativeSession(
            room,
            owner,
            seats,
            seed == 0 ? room : seed,
            family,
            version,
            usesConfiguredRules(),
            createRules);
    this.rise = new int[seats];
    this.ting = new boolean[seats];
    this.configuredMatch =
        usesConfiguredRules()
            ? new MahjongMatchSettlementState(number(createRules, "setCount", 1))
            : null;
  }

  private CatalogMahjongFamilySession(
      MahjongAuthoritativeSession core,
      Map<String, Object> rules,
      MahjongRegionRuntimeProfile profile,
      String version,
      MahjongMatchSettlementState configuredMatch) {
    this.core = core;
    this.createRules = rules;
    this.profile = profile;
    this.version = version;
    this.family = new ProfiledMahjongRuleFamily(profile, rules);
    int seats = number(rules, "playerNum", 4);
    this.rise = new int[seats];
    this.ting = new boolean[seats];
    this.configuredMatch = configuredMatch;
  }

  public synchronized GameCommandResult execute(GameCommandRequest request) {
    if (usesConfiguredRules()
        && family.reference() != null
        && request.msgId().startsWith("common.room.")
        && !request.msgId().equals("common.room.join_req")) {
      return executeCommonReference(request);
    }
    if ("common.room.join_req".equals(request.msgId())) {
      core.validateCommandContext(request);
      long beforeJoin = core.stateVersion();
      core.execute(request);
      if (usesConfiguredRules() && family.reference() != null && core.stateVersion() == beforeJoin)
        return response(request);
      if (usesConfiguredRules()
          && Boolean.TRUE.equals(
              core.viewFor(Long.parseLong(request.authenticatedUserId())).get("started")))
        phase = MahjongSessionPhase.PLAYING;
      record("join");
      return response(request);
    }
    var router = new MahjongCommandRouter(profile, version, core, stateVersion());
    var decoded = router.decode(request);
    String action = decoded.name();
    var payload = decoded.payload();
    if (usesConfiguredRules() && action.equals("continue")) return continueConfigured(request);
    if (isBozhou() && (action.equals("zhangZhuang") || action.equals("CBZMJZhangZhuang"))) {
      chooseDealer(request.seatId(), number(payload, "value", 0));
      record(action);
      return response(request);
    }
    if (profile.code().equals("bzqzmj") && action.equals("baoTing")) {
      if (phase != MahjongSessionPhase.PLAYING)
        throw new IllegalStateException("bao-ting disabled");
      ting[request.seatId()] = true;
      record(action);
      return response(request);
    }
    String op = router.normalize(action);
    phase.requireAction(op);
    core.execute(router.forward(request, op, payload));
    if (op.equals("start")) phase = MahjongSessionPhase.start(isBozhou() && dealerChoiceEnabled());
    boolean settledRound =
        !op.equals("state")
            && settleIfFinished(
                Long.parseLong(request.authenticatedUserId()),
                request.roundNo(),
                request.requestId());
    if (!op.equals("state")) record(op);
    if (settledRound)
      System.out.printf(
          "[mahjongSettlement] roomId=%d playerId=%s operationId=%s stateVersion=%d roundNo=%d"
              + " roomFinished=%s%n",
          request.roomId(),
          request.authenticatedUserId(),
          request.requestId(),
          stateVersion(),
          request.roundNo(),
          configuredMatch.roomFinished());
    return response(request);
  }

  private boolean settleIfFinished(long viewer, int round, String operation) {
    if (!usesConfiguredRules()
        || configuredMatch.roundNo() >= core.roundNo()
        || !Boolean.TRUE.equals(core.viewFor(viewer).get("finished"))) return false;
    var payload = core.settlement(core.roundNo(), version);
    boolean recorded =
        configuredMatch.record(payload.roomId(), round, operation, payload.scoreDelta());
    phase = MahjongSessionPhase.SETTLED;
    return recorded;
  }

  private GameCommandResult continueConfigured(GameCommandRequest request) {
    String identity =
        request.authenticatedUserId() + ":" + request.seatId() + ":" + request.roundNo();
    String prior = configuredContinueRequests.get(request.requestId());
    if (prior != null) {
      if (!prior.equals(identity))
        throw new IllegalArgumentException("mahjong continue requestId conflict");
      return response(request);
    }
    if (phase != MahjongSessionPhase.SETTLED
        || configuredMatch.roomFinished()
        || request.roundNo() != configuredMatch.roundNo())
      throw new IllegalStateException("mahjong continue unavailable");
    long player = Long.parseLong(request.authenticatedUserId());
    MahjongAuthoritativeSession.ContinueRoundResult result =
        core.continueRound(player, request.seatId());
    if (result.changed()) {
      configuredContinueRequests.put(request.requestId(), identity);
      if (result.roundStarted()) phase = MahjongSessionPhase.PLAYING;
      record("continue");
      System.out.printf(
          "[mahjongContinue] roomId=%d playerId=%d operationId=%s stateVersion=%d"
              + " settledRound=%d confirmedSeats=%s roundStarted=%s%n",
          request.roomId(),
          player,
          request.requestId(),
          stateVersion(),
          request.roundNo(),
          core.continueSeats(),
          result.roundStarted());
    }
    return response(request);
  }

  private boolean isBozhou() {
    return profile.code().equals("bzmj") || profile.code().equals("bzqzmj");
  }

  private boolean dealerChoiceEnabled() {
    Object z = createRules.get("zhangzhuang");
    if (z instanceof Number n && n.intValue() >= 0) return true;
    Object options = createRules.get("kexuanwanfa");
    return options instanceof Collection<?> c
        && c.stream().anyMatch(v -> Set.of("0", "ZhangZhuang").contains(String.valueOf(v)));
  }

  private void chooseDealer(int seat, int value) {
    if (phase != MahjongSessionPhase.WAITING_EX || seat != 0)
      throw new IllegalStateException("dealer-only zhang-zhuang choice");
    int fixed = number(createRules, "zhangzhuang", 0), limit = fixed == 0 ? rise[0] + 1 : fixed;
    if ((value != 0 && value != rise[0] + 1) || value > limit)
      throw new IllegalArgumentException("invalid zhang-zhuang value");
    if (value > 0) rise[0] = value;
    phase = MahjongSessionPhase.PLAYING;
  }

  private void record(String op) {
    journal.append(
        op, usesConfiguredRules() && family.reference() != null, this::authoritativeState);
  }

  private GameCommandResult response(GameCommandRequest request) {
    return new GameCommandResult(
        "mahjong." + profile.code() + ".response",
        request.requestId(),
        viewFor(Long.parseLong(request.authenticatedUserId())));
  }

  public synchronized Map<String, Object> viewFor(long viewer) {
    Map<String, Object> out = new LinkedHashMap<>(core.viewFor(viewer));
    out.put("gameCode", profile.code());
    out.put("gameId", profile.gameId());
    out.put("gameplayFamily", profile.family());
    out.put("runtimeArchetype", profile.archetype());
    out.put("regionConfig", profile.region());
    out.put("ruleComponents", profile.orderedRuleComponents());
    out.put("lifecycleComponents", profile.orderedLifecycleComponents());
    out.put("createRules", createRules);
    out.put("phase", phase.name());
    out.put("stateVersion", stateVersion());
    if (usesConfiguredRules()) {
      addConfiguredMatchView(out);
      out.put("settlementPresentation", settlementPresentation().name());
    }
    if (isBozhou()) {
      out.put("zhangZhuang", Arrays.stream(rise).boxed().toList());
      out.put("wallReserve", 14);
      out.put("wildcard", 47);
    }
    if (profile.code().equals("bzqzmj")) {
      List<Boolean> x = new ArrayList<>();
      for (boolean b : ting) x.add(b);
      out.put("baoTing", List.copyOf(x));
    }
    return Map.copyOf(out);
  }

  /** The CommonRoom shell receives one game-neutral seat projection for every Mahjong profile. */
  @Override
  public synchronized CommonRoomPublicView commonRoomPublicView(long viewerPlayerId) {
    Map<String, Object> view = core.viewFor(viewerPlayerId);
    Object rawSeats = view.get("seats");
    int seatCount =
        number(createRules, "playerNum", rawSeats instanceof Map<?, ?> seats ? seats.size() : 4);
    if (seatCount < 2 || seatCount > 4)
      throw new IllegalStateException("Mahjong seat count must be 2..4");
    int localSeat = -1;
    List<CommonRoomPublicSeat> seats = new ArrayList<>(seatCount);
    Map<?, ?> source = rawSeats instanceof Map<?, ?> map ? map : Map.of();
    for (int seat = 0; seat < seatCount; seat++) {
      Object raw = source.get(seat);
      if (!(raw instanceof Map<?, ?> item)) {
        seats.add(new CommonRoomPublicSeat(seat, false, null, null, null, null));
        continue;
      }
      Object rawPlayer = item.get("playerId");
      if (!(rawPlayer instanceof Number player) || player.longValue() <= 0) {
        seats.add(new CommonRoomPublicSeat(seat, false, null, null, null, null));
        continue;
      }
      long playerId = player.longValue();
      if (playerId == viewerPlayerId) localSeat = seat;
      seats.add(new CommonRoomPublicSeat(seat, true, playerId, null, null, null));
    }
    return new CommonRoomPublicView(seatCount, localSeat, seats);
  }

  public synchronized Map<String, Object> authoritativeState() {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("schemaVersion", 1);
    out.put("gameCode", profile.code());
    out.put("gameId", profile.gameId());
    out.put("gameplayFamily", profile.family());
    out.put("runtimeArchetype", profile.archetype());
    out.put("regionConfig", profile.region());
    out.put("ruleComponents", profile.orderedRuleComponents());
    out.put("lifecycleComponents", profile.orderedLifecycleComponents());
    out.put("createRules", createRules);
    out.put("phase", phase.name());
    if (usesConfiguredRules()) {
      addConfiguredMatchView(out);
      out.put(com.aoo.bcg.gamespi.MahjongIdentity.MATCH_SETTLEMENT, configuredMatch.snapshot());
      out.put(com.aoo.bcg.gamespi.MahjongIdentity.CONTINUE_REQUESTS, Map.copyOf(configuredContinueRequests));
    }
    if (isBozhou()) {
      out.put("zhangZhuang", Arrays.stream(rise).boxed().toList());
      List<Boolean> x = new ArrayList<>();
      for (boolean b : ting) x.add(b);
      out.put("baoTing", List.copyOf(x));
    }
    out.put("wrapperVersion", journal.wrapperVersion());
    out.put("stateVersion", stateVersion());
    Map<String, Object> authority = core.authoritativeState();
    out.put("mahjongAuthority", authority);
    if (usesConfiguredRules() && family.reference() != null) {
      out.put("roomId", authority.get("roomId"));
      out.put("ownerId", authority.get("ownerId"));
      out.put("players", authority.get("players"));
      out.put("roomState", phase.roomState(configuredMatch.roomFinished()));
    }
    return Map.copyOf(out);
  }

  @Override
  public synchronized int settlementScoreScale() {
    return core.settlementScoreScale();
  }

  public long stateVersion() {
    return core.stateVersion() + journal.wrapperVersion();
  }

  List<Object> recordedEvents() {
    return journal.frames();
  }

  public OperationDeadline operationDeadline() {
    return core.operationDeadline();
  }

  public OperationDeadlineArbiter deadlineArbiter() {
    return core.deadlineArbiter();
  }

  public List<String> invariantViolations() {
    return core.invariantViolations();
  }

  public SettlementPayload settlement(int round, String requestedVersion) {
    if (usesConfiguredRules()) {
      if (!version.equals(requestedVersion))
        throw new IllegalArgumentException("settlement playVersion mismatch");
      return new SettlementPayload(
          ((Number) core.authoritativeState().get("roomId")).longValue(),
          round,
          requestedVersion,
          configuredMatch.roundScoreDelta(round));
    }
    SettlementPayload base = core.settlement(round, requestedVersion);
    long unit =
        Math.min(
            MahjongRegionRulePolicies.baseUnit(createRules),
            MahjongRegionRulePolicies.scoreCap(createRules));
    Map<Long, Long> scaled = new LinkedHashMap<>();
    base.scoreDelta()
        .forEach((player, delta) -> scaled.put(player, Math.multiplyExact(delta, unit)));
    return new SettlementPayload(base.roomId(), base.roundNo(), base.playVersion(), scaled);
  }

  private boolean usesConfiguredRules() {
    return profile.usesTableSettlement();
  }

  private void addConfiguredMatchView(Map<String, Object> out) {
    int currentRound = core.roundNo();
    boolean currentRoundScored =
        phase == MahjongSessionPhase.SETTLED
            && currentRound > 0
            && currentRound == configuredMatch.roundNo()
            && configuredMatch.roundScored();
    out.put("roundNo", currentRound);
    out.put("roundScored", currentRoundScored);
    if (currentRoundScored)
      out.put("roundScoreDelta", configuredMatch.roundScoreDelta(currentRound));
    out.put("completedRounds", configuredMatch.roundNo());
    out.put("totalRounds", configuredMatch.totalRounds());
    out.put("roomFinished", configuredMatch.roomFinished());
    out.put("totalScore", configuredMatch.totalScore());
    out.put("continueSeats", core.continueSeats().stream().sorted().toList());
  }

  static StatePayload replay(StatePayload base, List<Object> ordered) {
    return MahjongSessionJournal.replay(base, ordered);
  }

  static CatalogMahjongFamilySession restore(
      Map<String, Object> state, MahjongRegionRuntimeProfile profile, String version) {
    if (!profile.code().equals(String.valueOf(state.get("gameCode"))))
      throw new IllegalArgumentException("profile/state mismatch");
    Object savedGameId = state.get("gameId");
    if (savedGameId instanceof Number number && number.intValue() != profile.gameId())
      throw new IllegalArgumentException("profile/gameId mismatch");
    boolean configured = profile.usesTableSettlement();
    if (configured
        && (!(savedGameId instanceof Number number) || number.doubleValue() != profile.gameId()))
      throw new IllegalArgumentException("Mahjong gameId required");
    if (configured && !version.equals(map(state.get("mahjongAuthority")).get("playVersion")))
      throw new IllegalArgumentException("Mahjong authoritative playVersion mismatch");
    Map<String, Object> rules = Map.copyOf(map(state.get("createRules")));
    ProfiledMahjongRuleFamily family = new ProfiledMahjongRuleFamily(profile, rules);
    MahjongMatchSettlementState match =
        MahjongMatchSettlementState.restoreConfiguredMatch(state, rules, configured);
    CatalogMahjongFamilySession out =
        new CatalogMahjongFamilySession(
            MahjongAuthoritativeSession.restore(
                restorable(map(state.get("mahjongAuthority"))), family, configured, rules),
            rules,
            profile,
            version,
            match);
    // Before the phase field was stored, the validated ledger and hand establish the phase.
    out.phase =
        state.containsKey("phase")
            ? MahjongSessionPhase.valueOf(String.valueOf(state.get("phase")))
            : !configured || out.core.roundNo() == 0
                ? MahjongSessionPhase.LOBBY
                : match.roundNo() == out.core.roundNo()
                    ? MahjongSessionPhase.SETTLED
                    : MahjongSessionPhase.PLAYING;
    if (state.get("zhangZhuang") instanceof List<?> r)
      for (int i = 0; i < r.size(); i++) out.rise[i] = ((Number) r.get(i)).intValue();
    if (state.get("baoTing") instanceof List<?> t)
      for (int i = 0; i < t.size(); i++) out.ting[i] = Boolean.TRUE.equals(t.get(i));
    Object requests = state.get(com.aoo.bcg.gamespi.MahjongIdentity.CONTINUE_REQUESTS);
    if (requests instanceof Map<?, ?> values)
      values.forEach(
          (id, identity) ->
              out.configuredContinueRequests.put(String.valueOf(id), String.valueOf(identity)));
    out.journal.restore(((Number) state.getOrDefault("wrapperVersion", 0)).longValue());
    return out;
  }

  private static Map<String, Object> validated(
      Map<String, Object> raw, MahjongRegionRuntimeProfile profile) {
    Map<String, Object> out = new LinkedHashMap<>(raw);
    int seats = number(out, "playerNum", 4);
    if (seats < 2 || seats > 4) throw new IllegalArgumentException("playerNum must be 2..4");
    out.putIfAbsent("playerNum", seats);
    out.putIfAbsent("shuffleSeed", 0L);
    out.put("configSchemaHash", profile.configSchemaHash());
    return Map.copyOf(out);
  }

  private static int number(Map<String, Object> map, String key, int fallback) {
    return map.get(key) instanceof Number n ? n.intValue() : fallback;
  }

  private static long longNumber(Map<String, Object> map, String key, long fallback) {
    return map.get(key) instanceof Number n ? n.longValue() : fallback;
  }

  private static Map<String, Object> restorable(Map<String, Object> saved) {
    Map<String, Object> out = new LinkedHashMap<>(saved);
    if (saved.get("openingReplacements") instanceof List<?> items)
      out.put(
          "openingReplacements",
          items.stream()
              .map(
                  item ->
                      item instanceof MahjongRegionalRules.ReplacementEvent event
                          ? Map.of(
                              "seat",
                              event.seat(),
                              "flowerTile",
                              event.flowerTile(),
                              "replacementTile",
                              event.replacementTile())
                          : item)
              .toList());
    if (saved.get("state") instanceof MahjongState state) {
      Map<String, Object> s = new LinkedHashMap<>();
      s.put("wall", state.wall());
      s.put("hands", state.hands());
      s.put("currentSeat", state.currentSeat());
      s.put("currentSeatHasDrawn", state.currentSeatHasDrawn());
      s.put("lastDiscard", state.lastDiscard());
      s.put("lastDiscardSeat", state.lastDiscardSeat());
      s.put(
          "window",
          Map.of(
              "candidates",
              state.window().candidates().entrySet().stream()
                  .collect(
                      Collectors.toMap(
                          Map.Entry::getKey,
                          e -> e.getValue().stream().map(Enum::name).toList()))));
      s.put("finished", state.finished());
      s.put("winnerSeat", state.winnerSeat());
      s.put("melds", state.melds());
      s.put("winners", state.winners().stream().sorted().toList());
      s.put("lastDrawnTile", state.lastDrawnTile());
      s.put("openingSelections", state.openingSelections().snapshot());
      out.put("state", s);
    }
    return out;
  }
}
