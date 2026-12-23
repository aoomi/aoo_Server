package com.aoo.bcg.mahjong;

import com.aoo.bcg.common.random.SeededGameRandomSource;
import com.aoo.bcg.gamespi.AuthoritativeGameSession;
import com.aoo.bcg.gamespi.GameCommandRequest;
import com.aoo.bcg.gamespi.GameCommandResult;
import com.aoo.bcg.gamespi.RoomSocialDispatch;
import com.aoo.bcg.gamespi.SettlementPayload;
import com.aoo.bcg.gamespi.time.AuthoritativeTimeSource;
import com.aoo.bcg.gamespi.time.OperationDeadline;
import com.aoo.bcg.gamespi.time.OperationDeadlineArbiter;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Unified Gateway authority for Mahjong providers during legacy-runtime migration. */
public final class MahjongAuthoritativeSession
    implements com.aoo.bcg.common.room.RoomOwnerBinding.Bound,
        AuthoritativeGameSession,
        com.aoo.bcg.gamespi.RoomAdmissionAuthority,
        com.aoo.bcg.gamespi.RoomLifecycleAuthority,
        com.aoo.bcg.gamespi.ParticipantPresenceAuthority {
  // ownerId is the durable create/restore identity. An unowned table never grants it player
  // privileges.
  private final com.aoo.bcg.common.room.RoomOwnerBinding.Scope scopeBinding =
      new com.aoo.bcg.common.room.RoomOwnerBinding.Scope();

  @Override
  public com.aoo.bcg.common.room.RoomOwnerBinding.Scope roomScope() {
    return scopeBinding;
  }

  @Override
  public long roomCreator() {
    return ownerId;
  }

  private final long roomId, ownerId;
  private final int seatLimit;
  private final MahjongRuleFamily family;
  private final long seed;
  private final String playVersion;
  private final MahjongTileSet tileSet;
  private final boolean configured;
  private final Map<String, Object> roomRules;
  private final MahjongRuleConfig referenceConfiguration;
  private final Map<Integer, Long> players = new LinkedHashMap<>();
  private final java.util.Set<Integer> readySeats = new java.util.LinkedHashSet<>();
  private final java.util.Set<Integer> continueSeats = new java.util.LinkedHashSet<>();
  private MahjongState state;
  private MahjongRegionalRules.SettlementDetail lastSettlementDetail;
  private OpeningDice openingDice;
  private OpeningDice openingDiceDisplay;
  private Integer roundDealerSeat;
  private List<Integer> openingFlowers = List.of();
  private List<MahjongRegionalRules.ReplacementEvent> openingReplacements = List.of();
  private long stateVersion;
  private int roundNo;
  private MahjongRoundLedger referenceLedger = new MahjongRoundLedger();
  // Valid only while this exact immutable turn state remains active, not for a later draw of the
  // same face.
  private MahjongState declinedSelfOptions;
  private MahjongState pendingAddedGang;
  private int pendingAddedGangTile;
  private boolean robbedGangGroup;
  private final Map<Integer, List<Integer>> referenceDiscards = new LinkedHashMap<>();
  private final Map<Long, com.aoo.bcg.gamespi.RoomAdmissionAuthority.Admission> admissions =
      new LinkedHashMap<>();
  private boolean referenceTerminal;
  private String referenceTerminalReason = "";
  private com.aoo.bcg.common.dissolve.DissolveVoteState referenceVote;
  private final Map<Long, Long> referenceOfflineSince = new LinkedHashMap<>();
  // Positive room transports are process-local: a restored snapshot never proves a player is
  // online.
  private final Set<Long> referencePresentAccounts = new LinkedHashSet<>();
  private final Map<Integer, Integer> referenceMissedOperations = new LinkedHashMap<>();
  private final java.util.Set<Integer> referenceHostingSeats = new java.util.LinkedHashSet<>();

  private void referenceMiss(int seat) {
    int threshold = referenceRules().valueOr(71, -1);
    if (threshold > 0 && referenceMissedOperations.merge(seat, 1, Integer::sum) >= threshold)
      referenceHostingSeats.add(seat);
  }

  private void referenceOpeningTimeout(Set<Integer> alreadyHosted) {
    var selections = state.openingSelections();
    List<Integer> seats = players.keySet().stream().sorted().toList();
    Map<Integer, List<Integer>> hands = state.hands();
    if (openingPhase().equals("EXCHANGE")) {
      for (int seat : seats)
        if (!selections.exchanges().containsKey(seat)) {
          if (alreadyHosted.contains(seat))
            selections = selections.timeoutExchange(seat, hands.get(seat), referenceRules().allowMixedExchange());
          else referenceMiss(seat);
        }
      if (selections.exchanges().keySet().equals(players.keySet()))
        hands = selections.applyExchange(seats, hands, 1);
    } else {
      for (int seat : seats)
        if (!selections.missingSuits().containsKey(seat)) {
          if (alreadyHosted.contains(seat))
            selections = selections.timeoutMissingSuit(seat, hands.get(seat));
          else referenceMiss(seat);
        }
    }
    state =
        state.replaceAll(
            state.wall(),
            hands,
            state.currentSeat(),
            state.currentSeatHasDrawn(),
            state.lastDiscard(),
            state.lastDiscardSeat(),
            state.window(),
            false,
            state.winnerSeat(),
            state.melds(),
            state.winners(),
            state.lastDrawnTile(),
            selections);
  }

  @Override
  public synchronized boolean isTerminal() {
    return referenceTerminal;
  }

  @Override
  public synchronized String terminalReason() {
    return referenceTerminalReason;
  }

  @Override
  public synchronized void participantPresence(long player, boolean online, java.time.Instant now) {
    if (referenceRules() == null) return;
    if (seatOf(player) == null) throw new IllegalStateException("room member required");
    if (online) {
      referenceOfflineSince.remove(player);
      referencePresentAccounts.add(player);
    } else {
      referenceOfflineSince.putIfAbsent(player, now.toEpochMilli());
      referencePresentAccounts.remove(player);
    }
  }

  private void referenceDissolve(long player, Boolean approve) {
    MahjongRuleConfig rules = referenceRules();
    if (rules == null) throw new IllegalStateException("reference lifecycle unavailable");
    if (seatOf(player) == null) throw new SecurityException("room member required");
    java.time.Instant now = time.now();
    boolean unanimous = rules.unanimousDissolve();
    if (state == null && (!unanimous || players.size() <= 1)) {
      if (!hasPlayerOwner() || player != ownerId) throw new SecurityException("owner only");
      if (unanimous && approve != null) throw new IllegalStateException("dissolve vote required");
      referenceTerminal = true;
      referenceTerminalReason = "OWNER_DISSOLVED";
      return;
    }
    if (state == null && approve == null && (!hasPlayerOwner() || player != ownerId))
      throw new SecurityException("owner only");
    if (approve == null) {
      if (referenceVote != null
          && referenceVote.decision(now) == com.aoo.bcg.common.dissolve.DissolveDecision.WAITING)
        throw new IllegalStateException("dissolve vote already active");
      referenceVote =
          com.aoo.bcg.common.dissolve.DissolveVoteState.start(
              player, new java.util.LinkedHashSet<>(players.values()), now.plusSeconds(120), !unanimous);
      if (!unanimous) {
        int seconds = rules.valueOr(51, 60);
        for (var offline : referenceOfflineSince.entrySet())
          if (offline.getKey() != player
              && now.toEpochMilli() - offline.getValue() >= seconds * 1000L)
            referenceVote = referenceVote.vote(offline.getKey(), true, now);
      }
    } else {
      if (referenceVote == null) throw new IllegalStateException("dissolve vote required");
      referenceVote = referenceVote.vote(player, approve, now);
    }
    var decision = referenceVote.decision(now);
    if (decision == com.aoo.bcg.common.dissolve.DissolveDecision.APPROVED) {
      referenceTerminal = true;
      referenceTerminalReason = state == null ? "OWNER_DISSOLVED" : "VOTE_APPROVED";
    } else if (decision == com.aoo.bcg.common.dissolve.DissolveDecision.REJECTED)
      referenceVote = null;
    if (referenceTerminal) operationDeadline = OperationDeadline.none();
  }

  @Override
  public synchronized boolean tickLifecycle(java.time.Instant now) {
    MahjongRuleConfig rules = referenceRules();
    if (rules == null || referenceTerminal) return false;
    if (referenceVote != null) {
      var decision = referenceVote.decision(now);
      if (decision == com.aoo.bcg.common.dissolve.DissolveDecision.EXPIRED_APPROVED) {
        referenceTerminal = true;
        referenceTerminalReason = "VOTE_TIMEOUT_APPROVED";
        operationDeadline = OperationDeadline.none();
        stateVersion++;
        return true;
      }
      if (decision == com.aoo.bcg.common.dissolve.DissolveDecision.EXPIRED_REJECTED) {
        referenceVote = null;
        stateVersion++;
        return true;
      }
    }
    if (state == null
        || state.finished()
        || rules.valueOr(71, -1) < 0
        || !operationDeadline.open()
        || operationDeadline.unlimited()
        || now.isBefore(operationDeadline.deadline())) return false;
    // A miss may activate a room's configured trustee, but not also choose
    // this player's discard/win/opening choice on that same timer expiry.
    Set<Integer> alreadyHosted = Set.copyOf(referenceHostingSeats);
    if (openingPending()) referenceOpeningTimeout(alreadyHosted);
    else if (!state.window().isEmpty()) {
      List<Integer> outstanding = state.window().candidates().keySet().stream().sorted().toList();
      for (int seat : outstanding) if (!alreadyHosted.contains(seat)) referenceMiss(seat);
      while (!state.finished() && !state.window().isEmpty()) {
        int seat =
            state.window().candidates().entrySet().stream()
                .filter(e -> e.getValue().contains(MahjongOperation.HU))
                .map(Map.Entry::getKey)
                .min(Integer::compareTo)
                .orElseGet(
                    () ->
                        state.window().candidates().keySet().stream()
                            .min(Integer::compareTo)
                            .orElseThrow());
        if (!alreadyHosted.contains(seat)) break;
        MahjongOperation op =
            state.window().allows(seat, MahjongOperation.HU)
                ? MahjongOperation.HU
                : MahjongOperation.PASS;
        state = executeReference(new MahjongCommand(seat, op, 0, List.of(), 0));
      }
    } else {
      int seat = state.currentSeat();
      if (!state.currentSeatHasDrawn()) {
        // Wall draw is mandatory and does not select a player's move.
        state = executeReference(new MahjongCommand(seat, MahjongOperation.DRAW, 0, List.of(), 0));
      } else if (!alreadyHosted.contains(seat)) referenceMiss(seat);
      else if (legalActions(seat).contains("HU"))
        state = executeReference(new MahjongCommand(seat, MahjongOperation.HU, 0, List.of(), 0));
      else {
        MahjongSuit missing = state.openingSelections().missingSuits().get(seat);
        List<Integer> hand = state.hands().get(seat);
        int tile =
            hand.stream()
                .filter(t -> missing != null && missing.contains(t))
                .min(Integer::compareTo)
                .orElseGet(() -> hand.stream().min(Integer::compareTo).orElseThrow());
        state =
            executeReference(
                new MahjongCommand(seat, MahjongOperation.DISCARD, tile, List.of(), 0));
      }
    }
    stateVersion++;
    operationDeadline =
        state.finished()
            ? OperationDeadline.none()
            : new OperationDeadline(
                "reference-timeout-" + stateVersion,
                state.currentSeat(),
                now.plus(activeTimeout()));
    return true;
  }

  private Duration activeTimeout() {
    if (referenceRules() != null
        && state != null
        && state.window().isEmpty()
        && !openingPending()
        && referenceHostingSeats.contains(state.currentSeat())) return Duration.ofSeconds(1);
    return operationTimeout;
  }

  @Override
  public synchronized void admitParticipant(
      long player, int seat, com.aoo.bcg.gamespi.RoomAdmissionAuthority.Admission admission) {
    MahjongRuleConfig rules = referenceRules();
    if (rules == null) return;
    if (player <= 0 || seat < 0 || seat >= seatLimit || admission == null)
      throw new IllegalArgumentException("invalid reference admission");
    if (seatLimit > 2) {
      String ip = admission.ipAddress() == null ? "" : admission.ipAddress().strip();
      if (rules.has(62)
          && (ip.isBlank()
              || admissions.entrySet().stream()
                  .anyMatch(e -> e.getKey() != player && ip.equals(e.getValue().ipAddress()))))
        throw new SecurityException("room IP restriction");
      if (rules.has(61)) {
        int minimum = number(roomRules, "gpsMinimumDistanceMeters", 300);
        // Only the internal Hall port can provide a room-local network digest
        // for an already evaluated, server-locked distance requirement.
        if (roomRules.get("_openingRestrictionV1") instanceof Map<?,?> policy
            && Integer.valueOf(minimum).equals(policy.get("meters"))
            && policy.get("ids") instanceof List<?> ids && ids.contains(50008301)
            && ip.matches("aoo5000:[0-9a-f]{64}")
            && admission.latitude() == null && admission.longitude() == null) {
          admissions.put(player, admission);
          return;
        }
        coordinates(admission);
        for (var e : admissions.entrySet())
          if (e.getKey() != player) {
            coordinates(e.getValue());
            if (distance(admission, e.getValue()) < minimum)
              throw new SecurityException("room GPS restriction");
          }
      }
    }
    admissions.put(player, admission);
  }

  private static void coordinates(com.aoo.bcg.gamespi.RoomAdmissionAuthority.Admission a) {
    if (a.latitude() == null
        || a.longitude() == null
        || !Double.isFinite(a.latitude())
        || !Double.isFinite(a.longitude())
        || Math.abs(a.latitude()) > 90
        || Math.abs(a.longitude()) > 180
        || a.latitude() == 0
        || a.longitude() == 0) throw new SecurityException("valid GPS coordinates required");
  }

  private static double distance(
      com.aoo.bcg.gamespi.RoomAdmissionAuthority.Admission a,
      com.aoo.bcg.gamespi.RoomAdmissionAuthority.Admission b) {
    double latitude = Math.toRadians(b.latitude() - a.latitude()),
        longitude = Math.toRadians(b.longitude() - a.longitude());
    double value =
        Math.pow(Math.sin(latitude / 2), 2)
            + Math.cos(Math.toRadians(a.latitude()))
                * Math.cos(Math.toRadians(b.latitude()))
                * Math.pow(Math.sin(longitude / 2), 2);
    return 6371000 * 2 * Math.asin(Math.min(1, Math.sqrt(value)));
  }

  private Map<Long, Object> admissionSnapshot() {
    Map<Long, Object> out = new LinkedHashMap<>();
    admissions.forEach(
        (player, a) ->
            out.put(
                player,
                Map.of(
                    "ip",
                    a.ipAddress() == null ? "" : a.ipAddress(),
                    "latitude",
                    a.latitude() == null ? "" : a.latitude(),
                    "longitude",
                    a.longitude() == null ? "" : a.longitude())));
    return out;
  }

  @Override
  public synchronized RoomSocialDispatch.Roster roomSocialRoster(
      Map<String, Object> authorityState) {
    MahjongRuleConfig rules = referenceRules();
    return new RoomSocialDispatch.Roster(
        players, List.of(), rules == null || !rules.has(63), rules == null || !rules.has(75));
  }

  private Map<String, Object> referenceVoice(long player, GameCommandRequest request) {
    requireSeat(player, request.seatId());
    MahjongRuleConfig rules = referenceRules();
    if (rules == null) throw new IllegalArgumentException("reference social unavailable");
    if (rules.has(75)) throw new SecurityException("social action disabled by room rule");
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("messageId", request.requestId());
    out.put("requestId", request.requestId());
    out.put("serverSeq", request.sequence());
    out.put("seatId", request.seatId());
    out.put("sourceSeatId", request.seatId());
    out.put("senderPid", player);
    var command = request.body();
    long asset = longValue(command.getOrDefault("assetId", 0)),
        duration = longValue(command.getOrDefault("durationMs", 0));
    String mime = String.valueOf(command.getOrDefault("mimeType", "")).trim();
    if (asset <= 0 || duration <= 0 || duration > 10000 || mime.isEmpty() || mime.length() > 80)
      throw new IllegalArgumentException("invalid authoritative voice asset");
    out.put("assetId", asset);
    out.put("durationMs", duration);
    out.put("mimeType", mime);
    out.put("state", "READY");
    return Map.copyOf(out);
  }

  private Map<Integer, Object> referenceMeldView(Integer viewer) {
    Map<Integer, Object> out = new LinkedHashMap<>();
    if (state != null)
      state
          .melds()
          .forEach(
              (seat, melds) ->
                  out.put(
                      seat,
                      melds.stream()
                          .map(
                              m ->
                                  Map.of(
                                      "operation",
                                      m.operation().name(),
                                      "sourceSeat",
                                      m.sourceSeat(),
                                      "tiles",
                                      referenceMeldTiles(seat, viewer, m)))
                          .toList()));
    return out;
  }

  private List<Integer> referenceMeldTiles(Integer seat, Integer viewer, MahjongState.Meld meld) {
    if (meld.operation() != MahjongOperation.GANG
        || meld.sourceSeat() != seat
        || state.finished()
        || seat.equals(viewer)) return meld.tiles();
    // Only an actual seated viewer in a live hand sees the authoritative cap.
    // The three bottom positions, observers and other kinds of games keep their old visibility.
    List<Integer> tiles = meld.tiles();
    if (configured && viewer != null && !referenceTerminal && tiles.size() == 4) {
      int top = tiles.getLast();
      if (top > 0 && tiles.stream().allMatch(tile -> tile == top)) return List.of(0, 0, 0, top);
    }
    return Collections.nCopies(4, 0);
  }

  private final AuthoritativeTimeSource time = AuthoritativeTimeSource.systemUtc();
  private Duration operationTimeout = Duration.ofSeconds(20);
  private OperationDeadline operationDeadline = OperationDeadline.none();
  private final OperationDeadlineArbiter deadlineArbiter = new OperationDeadlineArbiter();

  private MahjongRuleConfig referenceRules() {
    return referenceConfiguration;
  }

  private boolean needsExchange() {
    MahjongRuleConfig r = referenceRules();
    return r == null ? family.ruleSet().requireOpeningSelections() : r.exchangeRequired();
  }

  private boolean needsMissingSuit() {
    MahjongRuleConfig r = referenceRules();
    return r == null
        ? family.ruleSet().requireOpeningSelections()
        : r.missingSuitSelectionRequired();
  }

  private String openingPhase() {
    return state == null
        ? "WAITING"
        : needsExchange() && state.openingSelections().exchanges().size() < players.size()
            ? "EXCHANGE"
            : needsMissingSuit() && state.openingSelections().missingSuits().size() < players.size()
                ? "DINGQUE"
                : "PLAYING";
  }

  private MahjongState executeReference(MahjongCommand command) {
    MahjongRuleConfig rules = referenceRules();
    MahjongState before = state;
    long base = number(roomRules, "baseScore", 100);
    if (command.operation() == MahjongOperation.HU
        && declinedSelfOptions == before
        && isOwnActionWindow(command.seatId()))
      throw new IllegalStateException("self win already declined");
    if (command.operation() == MahjongOperation.GANG && command.gangType() == 3) {
      Map<Integer, java.util.Set<MahjongOperation>> candidates = new LinkedHashMap<>();
      MahjongState offer =
          before.replaceAll(
              before.wall(),
              before.hands(),
              command.seatId(),
              false,
              command.tile(),
              command.seatId(),
              MahjongOperationWindow.empty(),
              false,
              before.winnerSeat(),
              before.melds(),
              before.winners(),
              0,
              before.openingSelections());
      for (int seat : players.keySet())
        if (seat != command.seatId()
            && !before.winners().contains(seat)
            && !referenceLedger.blocked(seat, command.tile(), offer, rules)
            && family.ruleSet().canWin(seat, before.hands().get(seat), command.tile(), offer)
            && (!rules.has(55)
                || referenceLedger.winFan(offer, seat, true, rules) >= rules.at(55, 0)))
          candidates.put(seat, java.util.Set.of(MahjongOperation.HU, MahjongOperation.PASS));
      if (!candidates.isEmpty()) {
        pendingAddedGang = before;
        pendingAddedGangTile = command.tile();
        robbedGangGroup = false;
        return offer.replaceAll(
            offer.wall(),
            offer.hands(),
            offer.currentSeat(),
            false,
            offer.lastDiscard(),
            offer.lastDiscardSeat(),
            new MahjongOperationWindow(candidates),
            false,
            offer.winnerSeat(),
            offer.melds(),
            offer.winners(),
            0,
            offer.openingSelections());
      }
    }
    if (command.operation() == MahjongOperation.HU
        && referenceLedger.blocked(
            command.seatId(),
            before.currentSeatHasDrawn() ? before.lastDrawnTile() : before.lastDiscard(),
            before,
            rules)) throw new IllegalStateException("passed win remains blocked until own draw");
    if (command.operation() == MahjongOperation.HU
        && !(before.currentSeat() == command.seatId() && before.currentSeatHasDrawn())
        && rules.has(55)
        && referenceLedger.winFan(
                before, command.seatId(), pendingAddedGang != null || robbedGangGroup, rules)
            < rules.at(55, 0)) throw new IllegalStateException("minimum winning fan not reached");
    if (command.operation() == MahjongOperation.PENG
        && rules.passedPongEnabled()
        && referenceLedger.pongBlocked(command.seatId(), before.lastDiscard()))
      throw new IllegalStateException("passed pong remains blocked until own draw or pong");
    MahjongState next = new MahjongCoreEngine().execute(before, command, family.ruleSet());
    switch (command.operation()) {
      case PASS -> referenceLedger.onPass(command.seatId(), before, rules);
      case DRAW -> referenceLedger.onDraw(command.seatId());
      case DISCARD -> {
        referenceLedger.onDiscard(command.seatId());
        referenceDiscards
            .computeIfAbsent(command.seatId(), s -> new ArrayList<>())
            .add(command.tile());
      }
      case PENG -> {
        referenceLedger.clearPassedPong(command.seatId());
        removeClaimedDiscard(before);
        referenceLedger.onMeld();
      }
      case GANG -> {
        if (next.wall().size() < before.wall().size())
          referenceLedger.clearPassedPong(command.seatId()); // an actual replacement draw
        if (command.gangType() == 2) removeClaimedDiscard(before);
        referenceLedger.onGang(
            before, command.seatId(), command.tile(), command.gangType(), rules, base);
      }
      case HU -> {
        referenceLedger.onWin(
            before, command.seatId(), pendingAddedGang != null || robbedGangGroup, rules, base);
        if (pendingAddedGang != null) {
          robbedGangGroup = true;
          // Added kong was only proposed; remove its offered tile while leaving the peng intact.
          Map<Integer, List<Integer>> hands = new LinkedHashMap<>(next.hands());
          List<Integer> hand = new ArrayList<>(hands.get(before.lastDiscardSeat()));
          hand.remove(Integer.valueOf(pendingAddedGangTile));
          hands.put(before.lastDiscardSeat(), hand);
          next =
              next.replaceAll(
                  next.wall(),
                  hands,
                  next.currentSeat(),
                  next.currentSeatHasDrawn(),
                  next.lastDiscard(),
                  next.lastDiscardSeat(),
                  next.window(),
                  next.finished(),
                  next.winnerSeat(),
                  next.melds(),
                  next.winners(),
                  next.lastDrawnTile(),
                  next.openingSelections());
          pendingAddedGang = null;
        }
      }
      default -> {}
    }
    if (pendingAddedGang != null && next.window().isEmpty()) {
      MahjongState original = pendingAddedGang;
      MahjongCommand gang =
          new MahjongCommand(
              original.currentSeat(), MahjongOperation.GANG, pendingAddedGangTile, List.of(), 3);
      next = new MahjongCoreEngine().execute(original, gang, family.ruleSet());
      if (next.wall().size() < original.wall().size())
        referenceLedger.clearPassedPong(gang.seatId());
      referenceLedger.onGang(
          original, original.currentSeat(), pendingAddedGangTile, 3, rules, base);
      pendingAddedGang = null;
    }
    if (next.window().isEmpty()
        && (command.operation() == MahjongOperation.HU
            || command.operation() == MahjongOperation.PASS)) {
      referenceLedger.finishWinGroup(robbedGangGroup, rules);
      robbedGangGroup = false;
    }
    if (!next.window().isEmpty()) {
      Map<Integer, java.util.Set<MahjongOperation>> allowed = new LinkedHashMap<>();
      MahjongState offered = next;
      next.window()
          .candidates()
          .forEach(
              (seat, ops) -> {
                java.util.Set<MahjongOperation> remaining = new java.util.LinkedHashSet<>(ops);
                if (rules.passedPongEnabled() && referenceLedger.pongBlocked(seat, offered.lastDiscard()))
                  remaining.remove(MahjongOperation.PENG);
                if (referenceLedger.blocked(seat, offered.lastDiscard(), offered, rules)
                    || rules.has(55)
                        && referenceLedger.winFan(
                                offered, seat, pendingAddedGang != null || robbedGangGroup, rules)
                            < rules.at(55, 0)) remaining.remove(MahjongOperation.HU);
                if (remaining.size() > 1) allowed.put(seat, java.util.Set.copyOf(remaining));
              });
      int current = next.currentSeat();
      if (allowed.isEmpty()) {
        List<Integer> seats = players.keySet().stream().sorted().toList();
        int from = seats.indexOf(next.lastDiscardSeat());
        for (int i = 1; i <= seats.size(); i++) {
          int candidate = seats.get((from + i) % seats.size());
          if (!next.winners().contains(candidate)) {
            current = candidate;
            break;
          }
        }
      }
      next =
          next.replaceAll(
              next.wall(),
              next.hands(),
              current,
              next.currentSeatHasDrawn(),
              next.lastDiscard(),
              next.lastDiscardSeat(),
              new MahjongOperationWindow(allowed),
              next.finished(),
              next.winnerSeat(),
              next.melds(),
              next.winners(),
              next.lastDrawnTile(),
              next.openingSelections());
    }
    return next;
  }

  private void removeClaimedDiscard(MahjongState before) {
    List<Integer> tiles = referenceDiscards.get(before.lastDiscardSeat());
    if (tiles != null && !tiles.isEmpty()) tiles.remove(tiles.size() - 1);
  }

  private Map<Integer, List<Integer>> referenceDiscardSnapshot() {
    Map<Integer, List<Integer>> out = new LinkedHashMap<>();
    referenceDiscards.forEach((seat, tiles) -> out.put(seat, List.copyOf(tiles)));
    return Map.copyOf(out);
  }

  public MahjongAuthoritativeSession(
      long roomId, long ownerId, int seatLimit, long seed, MahjongRuleFamily family) {
    this(roomId, ownerId, seatLimit, seed, family, "v1");
  }

  public MahjongAuthoritativeSession(
      long roomId,
      long ownerId,
      int seatLimit,
      long seed,
      MahjongRuleFamily family,
      String playVersion) {
    this(roomId, ownerId, seatLimit, seed, family, playVersion, false);
  }

  MahjongAuthoritativeSession(
      long roomId,
      long ownerId,
      int seatLimit,
      long seed,
      MahjongRuleFamily family,
      String playVersion,
      boolean configured) {
    this(roomId, ownerId, seatLimit, seed, family, playVersion, configured, Map.of());
  }

  MahjongAuthoritativeSession(
      long roomId,
      long ownerId,
      int seatLimit,
      long seed,
      MahjongRuleFamily family,
      String playVersion,
      boolean configured,
      Map<String, Object> roomRules) {
    if (roomId <= 0
        || ownerId <= 0
        || seatLimit < 2
        || seatLimit > 4
        || playVersion == null
        || playVersion.isBlank()) throw new IllegalArgumentException("invalid mahjong session");
    this.roomId = roomId;
    this.ownerId = ownerId;
    this.seatLimit = seatLimit;
    this.seed = seed;
    this.family = java.util.Objects.requireNonNull(family);
    this.playVersion = playVersion;
    this.tileSet = family.tileSet(playVersion);
    this.configured = configured;
    this.roomRules = roomRules == null ? Map.of() : Map.copyOf(roomRules);
    this.referenceConfiguration =
        configured && family.ruleSet() instanceof ConfiguredMahjongRuleSet table
            ? table.configuration()
            : null;
    MahjongRuleConfig reference = referenceRules();
    if (reference != null) {
      if (reference.players() != seatLimit)
        throw new IllegalArgumentException("reference seat count mismatch");
      operationTimeout = Duration.ofSeconds(reference.operationSeconds());
    }
  }

  public static MahjongAuthoritativeSession restore(
      Map<String, Object> saved, MahjongRuleFamily family) {
    return restore(
        saved,
        family,
        false,
        saved.get("roomRules") instanceof Map<?, ?> rules ? stringMap(rules) : Map.of());
  }

  static MahjongAuthoritativeSession restore(
      Map<String, Object> saved, MahjongRuleFamily family, boolean configured) {
    long room = longValue(saved.get("roomId"));
    long owner = longValue(saved.get("ownerId"));
    long seed = longValue(saved.get("seed"));
    Map<Integer, Long> restoredPlayers = longMap(saved.get("players"));
    int limit = Math.max(2, number(saved, "seatLimit", Math.max(2, restoredPlayers.size())));
    String version = String.valueOf(saved.getOrDefault("playVersion", "v1"));
    MahjongAuthoritativeSession session =
        new MahjongAuthoritativeSession(
            room,
            owner,
            limit,
            seed,
            family,
            version,
            configured,
            saved.get("roomRules") instanceof Map<?, ?> rules ? stringMap(rules) : Map.of());
    if (saved.containsKey("playerOwnerId")) {
      if (!"0".equals(String.valueOf(saved.get("playerOwnerId"))))
        throw new IllegalArgumentException("invalid player owner");
      session.bindPlayerOwner(owner, false);
    }
    session.players.putAll(restoredPlayers);
    session.readySeats.addAll(numbers(saved.get("readySeats")));
    session.continueSeats.addAll(numbers(saved.get("continueSeats")));
    Object raw = saved.get("state");
    if (raw instanceof MahjongState mahjongState) session.state = mahjongState;
    else if (raw instanceof Map<?, ?> map) session.state = restoreState(map);
    session.roundNo = number(saved, "roundNo", session.state == null ? 0 : 1);
    session.restoreOpeningDice(saved.get("openingDice"));
    session.restoreRoundDealer(saved.get("roundDealerSeat"));
    session.restoreOpeningDiceDisplay(saved.get("openingDiceDisplay"));
    session.stateVersion = saved.get("stateVersion") instanceof Number n ? n.longValue() : 0;
    session.openingFlowers = numbers(saved.get("openingFlowers"));
    session.openingReplacements = restoreReplacements(saved.get("openingReplacements"));
    session.operationDeadline = OperationDeadline.from(saved.get("operationDeadline"));
    Object detail = saved.get("settlementDetail");
    if (detail instanceof MahjongRegionalRules.SettlementDetail settlementDetail)
      session.lastSettlementDetail = settlementDetail;
    else if (detail instanceof Map<?, ?> map)
      session.lastSettlementDetail = restoreSettlementDetail(map);
    if (session.referenceRules() != null) {
      if (saved.get("referenceMissedOperations") instanceof Map<?, ?> misses)
        misses.forEach(
            (seat, count) ->
                session.referenceMissedOperations.put(intValue(seat), intValue(count)));
      session.referenceHostingSeats.addAll(numbers(saved.get("referenceHostingSeats")));
      session.referenceTerminal = Boolean.TRUE.equals(saved.get("referenceTerminal"));
      session.referenceTerminalReason =
          String.valueOf(saved.getOrDefault("referenceTerminalReason", ""));
      if (saved.get("referenceVote") instanceof Map<?, ?> vote)
        session.referenceVote = com.aoo.bcg.common.dissolve.DissolveVoteState.from(stringMap(vote));
      if (saved.get("referenceOfflineSince") instanceof Map<?, ?> offline)
        offline.forEach(
            (id, since) -> session.referenceOfflineSince.put(longValue(id), longValue(since)));
    }
    if (session.referenceRules() != null) {
      session.referenceLedger = MahjongRoundLedger.restore(saved.get("referenceLedger"));
      intListMap(saved.get("referenceDiscards"))
          .forEach((seat, tiles) -> session.referenceDiscards.put(seat, new ArrayList<>(tiles)));
      if (saved.get("referenceAdmissions") instanceof Map<?, ?> facts)
        facts.forEach(
            (id, value) -> {
              Map<?, ?> fact = (Map<?, ?>) value;
              Object lat = fact.get("latitude"), lon = fact.get("longitude");
              session.admissions.put(
                  longValue(id),
                  new com.aoo.bcg.gamespi.RoomAdmissionAuthority.Admission(
                      String.valueOf(fact.get("ip")),
                      lat instanceof Number n ? n.doubleValue() : null,
                      lon instanceof Number n ? n.doubleValue() : null));
            });
      session.robbedGangGroup = Boolean.TRUE.equals(saved.get("robbedGangGroup"));
      Object pending = saved.get("pendingAddedGang");
      if (pending instanceof MahjongState value) session.pendingAddedGang = value;
      else if (pending instanceof Map<?, ?> value) session.pendingAddedGang = restoreState(value);
      session.pendingAddedGangTile = number(saved, "pendingAddedGangTile", 0);
    }
    session.restoreDeclinedSelfOptions(saved.get("declinedSelfOptions"));
    return com.aoo.bcg.gamespi.fsm.RestoredAuthorityValidator.requireConsistent(session);
  }

  static MahjongAuthoritativeSession restore(
      Map<String, Object> saved,
      MahjongRuleFamily family,
      boolean configured,
      Map<String, Object> roomRules) {
    Map<String, Object> copy = new LinkedHashMap<>(saved);
    copy.put("roomRules", roomRules == null ? Map.of() : roomRules);
    MahjongAuthoritativeSession restored = restore(copy, family, configured);
    return new MahjongAuthoritativeSession(
            restored.roomId,
            restored.ownerId,
            restored.seatLimit,
            restored.seed,
            family,
            restored.playVersion,
            configured,
            roomRules)
        .copyRuntimeFrom(restored);
  }

  private MahjongAuthoritativeSession copyRuntimeFrom(MahjongAuthoritativeSession source) {
    com.aoo.bcg.common.room.RoomOwnerBinding.copyVerified(source, this);
    players.putAll(source.players);
    readySeats.addAll(source.readySeats);
    continueSeats.addAll(source.continueSeats);
    state = source.state;
    declinedSelfOptions = source.declinedSelfOptions;
    roundNo = source.roundNo;
    stateVersion = source.stateVersion;
    openingDice = source.openingDice;
    openingDiceDisplay = source.openingDiceDisplay;
    roundDealerSeat = source.roundDealerSeat;
    openingFlowers = source.openingFlowers;
    openingReplacements = source.openingReplacements;
    operationDeadline = source.operationDeadline;
    lastSettlementDetail = source.lastSettlementDetail;
    referenceLedger = source.referenceLedger;
    referenceTerminal = source.referenceTerminal;
    referenceTerminalReason = source.referenceTerminalReason;
    referenceVote = source.referenceVote;
    referenceOfflineSince.putAll(source.referenceOfflineSince);
    referenceMissedOperations.putAll(source.referenceMissedOperations);
    referenceHostingSeats.addAll(source.referenceHostingSeats);
    admissions.putAll(source.admissions);
    source.referenceDiscards.forEach(
        (seat, tiles) -> referenceDiscards.put(seat, new ArrayList<>(tiles)));
    pendingAddedGang = source.pendingAddedGang;
    pendingAddedGangTile = source.pendingAddedGangTile;
    robbedGangGroup = source.robbedGangGroup;
    return com.aoo.bcg.gamespi.fsm.RestoredAuthorityValidator.requireConsistent(this);
  }

  private Map<String, Object> leaveWaitingRoom(GameCommandRequest r, long player) {
    if (referenceRules() == null) throw new IllegalArgumentException("unsupported Mahjong action");
    requireSeat(player, r.seatId());
    if (state != null) throw new IllegalStateException("dealt room requires dissolution");
    clearWaitingSeat(r.seatId(), player);
    if (hasPlayerOwner() && (player == ownerId || players.isEmpty())) {
      referenceTerminal = true;
      referenceTerminalReason = "OWNER_LEFT";
    }
    Map<String, Object> left = new LinkedHashMap<>(viewFor(player));
    left.put("roomMemberLeft", true);
    left.put("roomMemberLeftAccountId", player);
    return Map.copyOf(left);
  }

  private Map<String, Object> exchangeOpeningTiles(GameCommandRequest r, long player) {
    requireSeat(player, r.seatId());
    requireOpeningPhase(false);
    MahjongRegionalRules.OpeningSelections selections =
        state
            .openingSelections()
            .submitExchange(
                r.seatId(), state.hands().get(r.seatId()), numbers(r.body().get("tiles")),
                referenceRules()!=null && referenceRules().allowMixedExchange());
    Map<Integer, List<Integer>> hands = state.hands();
    if (selections.exchanges().keySet().equals(players.keySet()))
      hands = selections.applyExchange(players.keySet().stream().sorted().toList(), hands, 1);
    state =
        state.replaceAll(
            state.wall(),
            hands,
            state.currentSeat(),
            state.currentSeatHasDrawn(),
            state.lastDiscard(),
            state.lastDiscardSeat(),
            state.window(),
            false,
            -1,
            state.melds(),
            state.winners(),
            state.lastDrawnTile(),
            selections);
    return viewFor(player);
  }

  private Map<String, Object> selectMissingSuit(GameCommandRequest r, long player) {
    requireSeat(player, r.seatId());
    requireOpeningPhase(true);
    MahjongSuit suit =
        com.aoo.bcg.gamespi.StrictEnumDecoder.byName(
            MahjongSuit.class,
            String.valueOf(r.body().get("suit")).toUpperCase(java.util.Locale.ROOT));
    MahjongRegionalRules.OpeningSelections selections =
        state.openingSelections().submitMissingSuit(r.seatId(), suit);
    state =
        state.replaceAll(
            state.wall(),
            state.hands(),
            state.currentSeat(),
            state.currentSeatHasDrawn(),
            state.lastDiscard(),
            state.lastDiscardSeat(),
            state.window(),
            false,
            -1,
            state.melds(),
            state.winners(),
            state.lastDrawnTile(),
            selections);
    return viewFor(player);
  }

  private Map<String, Object> executeHandAction(GameCommandRequest r, long player, String op) {
    requireSeat(player, r.seatId());
    if (state == null) throw new IllegalStateException("round not started");
    MahjongOperation operation =
        com.aoo.bcg.gamespi.StrictEnumDecoder.byName(
            MahjongOperation.class, op.toUpperCase(java.util.Locale.ROOT));
    if (configured && operation == MahjongOperation.CHI)
      throw new IllegalArgumentException("mahjong does not allow chi");
    if (openingPending()) {
      if (referenceRules() != null) throw new IllegalStateException("opening selection required");
      completeOpeningByTimeout();
    }
    int tile = number(r.body(), "tile", 0);
    int gangType = 0;
    if (configured && operation == MahjongOperation.GANG) {
      if (!MahjongVersion.matches(r.body().get("stateVersion"), stateVersion))
        throw new IllegalStateException("stale gang candidate");
      gangType = number(r.body(), "type", 0);
      tile = number(r.body(), "mahjongId", 0);
      if (!gangCandidates(r.seatId()).contains(new GangCandidate(gangType, tile)))
        throw new IllegalStateException("gang candidate is not available");
    }
    List<Integer> consumed =
        configured && gangType == 2
            ? List.of(tile, tile, tile)
            : numbers(r.body().get("consumedTiles"));
    if (operation == MahjongOperation.DISCARD
        && family.ruleSet() instanceof ConfiguredMahjongRuleSet reference)
      reference.validateDiscard(r.seatId(), tile, state);
    MahjongCommand command = new MahjongCommand(r.seatId(), operation, tile, consumed, gangType);
    state =
        referenceRules() == null
            ? new MahjongCoreEngine().execute(state, command, family.ruleSet())
            : executeReference(command);
    return viewFor(player);
  }

  @Override
  public synchronized GameCommandResult execute(GameCommandRequest r) {
    validateCommandContext(r);
    long player = player(r.authenticatedUserId());
    Map<String, Object> body;
    String op = leaf(r.msgId());
    String priorOpeningPhase = openingPhase();
    MahjongState priorState = state;
    OperationDeadline priorDeadline = operationDeadline;
    if (referenceTerminal && !op.equals("state"))
      throw new IllegalStateException("room is terminal");
    if (op.equals("pass") && r.body().containsKey("selfOption"))
      return declineSelfOptions(r, player);
    // Hall retries membership confirmation, including after a socket reconnect.
    if (referenceRules() != null
        && op.equals("join")
        && java.util.Objects.equals(players.get(r.seatId()), player))
      return new GameCommandResult(
          r.msgId().replace("_req", "_resp"), r.requestId(), viewFor(player));
    if (configured && (op.equals("ready") || op.equals("start"))) requireFirstRound(r);
    switch (op) {
      case "join" -> {
        if (state != null) throw new IllegalStateException("round started");
        if (r.seatId() >= seatLimit
            || players.containsKey(r.seatId())
            || players.containsValue(player))
          throw new IllegalStateException("seat/player occupied");
        players.put(r.seatId(), player);
        cancelStrictWaitingDissolve();
        body = viewFor(player);
      }
      case "ready" -> {
        requireSeat(player, r.seatId());
        if (state != null) throw new IllegalStateException("round started");
        readySeats.add(r.seatId());
        body = viewFor(player);
      }
      case "start" -> {
        if (hasPlayerOwner()) {
          if (player != ownerId) throw new SecurityException("owner only");
        } else {
          requireSeat(player, r.seatId());
          if (players.size() != seatLimit || !readySeats.containsAll(players.keySet()))
            throw new IllegalStateException("all seats must be occupied and ready");
        }
        start(player, r.seatId());
        body = viewFor(player);
      }
      case "state" -> body = viewFor(player);
      case "leave" -> body = leaveWaitingRoom(r, player);
      case "dissolve" -> {
        referenceDissolve(player, null);
        body = viewFor(player);
      }
      case "dissolve_agree" -> {
        referenceDissolve(player, true);
        body = viewFor(player);
      }
      case "dissolve_refuse" -> {
        referenceDissolve(player, false);
        body = viewFor(player);
      }
      case "trusteeship" -> {
        requireSeat(player, r.seatId());
        if (referenceRules() == null)
          throw new IllegalArgumentException("unsupported Mahjong action");
        Object enabled = r.body().get("trusteeship");
        if (!(enabled instanceof Boolean))
          throw new IllegalArgumentException("trusteeship must be boolean");
        if (Boolean.TRUE.equals(enabled)) {
          if (referenceRules().valueOr(71, -1) < 0)
            throw new IllegalStateException("automatic flow disabled");
          referenceHostingSeats.add(r.seatId());
        } else {
          referenceHostingSeats.remove(r.seatId());
          referenceMissedOperations.remove(r.seatId());
        }
        body = viewFor(player);
      }
      case "quick_text", "magic_expression" -> {
        var action =
            op.equals("quick_text")
                ? RoomSocialDispatch.Action.QUICK_TEXT
                : RoomSocialDispatch.Action.MAGIC_EXPRESSION;
        return RoomSocialDispatch.accept(action, r, roomSocialRoster(Map.of()));
      }
      case "voice" -> {
        return new GameCommandResult(
            r.msgId().replace("_req", "_resp"), r.requestId(), referenceVoice(player, r));
      }
      case "text_chat", "preset_interaction", "voice_interaction" -> {
        requireSeat(player, r.seatId());
        MahjongRuleConfig reference = referenceRules();
        if (reference == null) throw new IllegalArgumentException("unsupported Mahjong action");
        if (op.equals("text_chat") ? reference.has(63) : reference.has(75))
          throw new SecurityException("interaction disabled by room rule");
        body = Map.of("accepted", true);
      }
      case "exchange" -> body = exchangeOpeningTiles(r, player);
      case "dingque" -> body = selectMissingSuit(r, player);
      default -> body = executeHandAction(r, player, op);
    }
    if (referenceRules() != null
        && !op.equals("state")
        && !op.equals("hint")
        && !op.equals("trusteeship")) {
      referenceMissedOperations.remove(r.seatId());
      referenceHostingSeats.remove(r.seatId());
    }
    if (!op.equals("state") && !op.equals("hint")) stateVersion = Math.addExact(stateVersion, 1);
    if (state != null && !state.finished() && !op.equals("state") && !op.equals("hint"))
      operationDeadline = OperationDeadline.open(op, state.currentSeat(), activeTimeout(), time);
    if (referenceRules() != null
        && state != null
        && !state.finished()
        && ((op.equals("exchange") || op.equals("dingque"))
                && priorOpeningPhase.equals(openingPhase())
            || priorState != null
                && !priorState.window().isEmpty()
                && !state.window().isEmpty()
                && priorState.lastDiscard() == state.lastDiscard()
                && priorState.lastDiscardSeat() == state.lastDiscardSeat()))
      operationDeadline = priorDeadline;
    if (state != null && state.finished()) operationDeadline = OperationDeadline.none();
    return new GameCommandResult(r.msgId().replace("_req", "_resp"), r.requestId(), body);
  }

  synchronized Map<Integer, Long> waitingSeats() {
    return state == null
            && roundNo == 0
            && !referenceTerminal
            && referenceRules() != null
            && (referenceVote == null || referenceRules().unanimousDissolve())
        ? Map.copyOf(players)
        : Map.of();
  }

  synchronized void releaseWaitingSeats(Map<Integer, Long> departures) {
    if (departures.isEmpty() || !waitingSeats().entrySet().containsAll(departures.entrySet()))
      throw new IllegalStateException("WAITING_MEMBER_CONFLICT");
    long next = Math.incrementExact(stateVersion);
    departures.forEach(this::clearWaitingSeat);
    stateVersion = next;
  }

  private void cancelStrictWaitingDissolve() {
    if (state == null && referenceVote != null && referenceRules().unanimousDissolve())
      referenceVote = null;
  }

  private void clearWaitingSeat(int seat, long player) {
    cancelStrictWaitingDissolve();
    players.remove(seat);
    readySeats.remove(seat);
    continueSeats.remove(seat);
    admissions.remove(player);
    referenceOfflineSince.remove(player);
    referencePresentAccounts.remove(player);
    referenceHostingSeats.remove(seat);
    referenceMissedOperations.remove(seat);
  }

  @Override
  public synchronized long stateVersion() {
    return stateVersion;
  }

  private void requireFirstRound(GameCommandRequest request) {
    // A waiting room publishes round 0; legacy callers address its prospective round 1.
    // Neither framing can turn a subsequent-round command into first-round readiness.
    if (request.roundNo() > 1) throw new IllegalArgumentException("first round required");
    if (roundNo != 0 || state != null) throw new IllegalStateException("round already started");
  }

  private void start(long player, int seat) {
    if (state != null || players.size() < 2) throw new IllegalStateException("cannot start");
    if (configured) {
      requireSeat(player, seat);
      if (players.size() != seatLimit || !readySeats.containsAll(players.keySet()))
        throw new IllegalStateException("all configured seats must be occupied and ready");
    }
    if (referenceVote != null && referenceRules().unanimousDissolve()) {
      if (referenceVote.decision(time.now()) == com.aoo.bcg.common.dissolve.DissolveDecision.WAITING)
        throw new IllegalStateException("dissolve vote already active");
      referenceVote = null;
    }
    startRound(1);
  }

  synchronized boolean eligibleForAutomaticReadiness(int settledRound) {
    return referenceRules() != null
        && settledRound > 0
        && roundNo == settledRound
        && state != null
        && state.finished()
        && !referenceTerminal
        && referenceVote == null
        && players.size() == seatLimit;
  }

  synchronized Optional<com.aoo.bcg.gamespi.AutomaticNextRoundAuthority.SettledRound>
      automaticReadinessContext(int round) {
    if (!eligibleForAutomaticReadiness(round) || players.values().stream().anyMatch(id -> id <= 0))
      return Optional.empty();
    boolean present =
        referencePresentAccounts.containsAll(players.values())
            && players.values().stream().noneMatch(referenceOfflineSince::containsKey);
    return Optional.of(
        new com.aoo.bcg.gamespi.AutomaticNextRoundAuthority.SettledRound(round, players, present));
  }

  synchronized boolean applyAutomaticReadiness(
      int settledRound, Map<Integer, Long> verifiedSeats, java.time.Instant now) {
    if (!eligibleForAutomaticReadiness(settledRound)
        || !players.equals(verifiedSeats)
        || !referencePresentAccounts.containsAll(players.values())
        || players.values().stream().anyMatch(referenceOfflineSince::containsKey)) return false;
    startRound(Math.addExact(roundNo, 1));
    operationDeadline =
        new OperationDeadline("start", state.currentSeat(), now.plus(operationTimeout));
    stateVersion = Math.addExact(stateVersion, 1);
    return true;
  }

  synchronized ContinueRoundResult continueRound(long player, int seat) {
    requireSeat(player, seat);
    if (state == null || !state.finished()) throw new IllegalStateException("round not settled");
    if (!continueSeats.add(seat)) return new ContinueRoundResult(false, false);
    boolean allConfirmed = continueSeats.containsAll(players.keySet());
    if (allConfirmed) startRound(Math.addExact(roundNo, 1));
    stateVersion = Math.addExact(stateVersion, 1);
    return new ContinueRoundResult(true, allConfirmed);
  }

  private void startRound(int nextRound) {
    List<Integer> wall = new ArrayList<>(tileSet.createWall());
    long roundSeed = Math.addExact(seed, nextRound - 1L);
    new SeededGameRandomSource(roundSeed).shuffle(wall);
    List<Integer> seats = players.keySet().stream().sorted().toList();
    MahjongRegionalRules.DealerPolicy dealerPolicy =
        new MahjongRegionalRules.DealerPolicy(true, true);
    int dealer =
        referenceRules() != null && nextRound > 1
            ? referenceLedger.nextDealer(0)
            : dealerPolicy.initialDealer(seats, 0);
    referenceLedger = new MahjongRoundLedger();
    pendingAddedGang = null;
    robbedGangGroup = false;
    referenceDiscards.clear();
    MahjongRegionalRules.DealResult dealt =
        MahjongRegionalRules.deal(
            tileSet,
            wall,
            seats,
            dealer,
            referenceRules() == null ? 13 : referenceRules().cardsPerPlayer(),
            !tileSet.flowerTiles().isEmpty());
    openingFlowers = dealt.flowers();
    openingReplacements = dealt.replacements();
    lastSettlementDetail = null;
    continueSeats.clear();
    roundNo = nextRound;
    state =
        new MahjongState(
            dealt.wall(),
            dealt.hands(),
            dealer,
            true,
            -1,
            -1,
            MahjongOperationWindow.empty(),
            false,
            -1);
    if (referenceRules() != null)
      state =
          state.replaceAll(
              state.wall(),
              state.hands(),
              dealer,
              true,
              -1,
              -1,
              state.window(),
              false,
              -1,
              state.melds(),
              state.winners(),
              dealt.hands().get(dealer).getLast(),
              state.openingSelections());
    operationDeadline = OperationDeadline.open("start", dealer, operationTimeout, time);
    roundDealerSeat = configured ? dealer : null;
    openingDice = supportsOpeningDice() ? OpeningDice.roll(dealer) : null;
    // Every Mahjong round has one real public pair. Reuse physical dice if
    // present; never advance the wall's RNG or apply display pips to rules.
    openingDiceDisplay = openingDice == null ? OpeningDice.roll(dealer) : null;
  }

  /** Only the current four-seat Sichuan renderer with a complete three-suit wall. */
  private boolean supportsOpeningDice() {
    return configured
        && seatLimit == 4
        && tileSet.size() == 108
        && tileSet.flowerTiles().isEmpty()
        && players.keySet().equals(Set.of(0, 1, 2, 3));
  }

  private void restoreOpeningDiceDisplay(Object saved) {
    if (state == null || roundNo <= 0 || openingDice != null) return;
    OpeningDice display = OpeningDice.read(saved);
    if (display != null
        && players.containsKey(display.dealerSeat())
        && (roundDealerSeat == null || display.dealerSeat() == roundDealerSeat))
      openingDiceDisplay = display;
  }

  private void projectOpeningDiceDisplay(Map<String, Object> out) {
    OpeningDice result = openingDice == null ? openingDiceDisplay : openingDice;
    if (result != null) out.put("openingDiceDisplay", result.snapshot());
  }

  private void restoreOpeningDice(Object saved) {
    // Old or incompatible checkpoints remain playable without fabricating a visual roll.
    if (state != null && roundNo > 0 && supportsOpeningDice())
      openingDice = OpeningDice.read(saved);
  }

  private void restoreRoundDealer(Object saved) {
    if (!configured || state == null || roundNo <= 0) return;
    int seat =
        saved == null && openingDice != null
            ? openingDice.dealerSeat()
            : OpeningDice.integer(saved, 0, seatLimit - 1);
    if (players.containsKey(seat) && (openingDice == null || openingDice.dealerSeat() == seat))
      roundDealerSeat = seat;
  }

  private record OpeningDice(int first, int second, int dealerSeat) {
    // An independent stream: published dice never disclose or advance the wall shuffle seed.
    private static final SecureRandom RANDOM = new SecureRandom();

    static OpeningDice roll(int dealerSeat) {
      return new OpeningDice(1 + RANDOM.nextInt(6), 1 + RANDOM.nextInt(6), dealerSeat);
    }

    static OpeningDice read(Object raw) {
      if (!(raw instanceof Map<?, ?> values)) return null;
      int first = integer(values.get("first"), 1, 6);
      int second = integer(values.get("second"), 1, 6);
      int dealerSeat = integer(values.get("dealerSeat"), 0, 3);
      return first < 0 || second < 0 || dealerSeat < 0
          ? null
          : new OpeningDice(first, second, dealerSeat);
    }

    private static int integer(Object raw, int min, int max) {
      if (!(raw instanceof Number n)) return -1;
      double value = n.doubleValue();
      int integer = n.intValue();
      return value == integer && integer >= min && integer <= max ? integer : -1;
    }

    Map<String, Object> snapshot() {
      return Map.of("first", first, "second", second, "dealerSeat", dealerSeat);
    }
  }

  private boolean openingPending() {
    return state != null && !openingPhase().equals("PLAYING");
  }

  private void completeOpeningByTimeout() {
    MahjongRegionalRules.OpeningSelections selections = state.openingSelections();
    List<Integer> seats = players.keySet().stream().sorted().toList();
    Map<Integer, List<Integer>> hands = state.hands();
    if (referenceRules() == null) {
      for (int seat : seats) selections = selections.timeoutExchange(seat, hands.get(seat));
      hands = selections.applyExchange(seats, hands, 1);
      for (int seat : seats) selections = selections.timeoutMissingSuit(seat, hands.get(seat));
      state =
          state.replaceAll(
              state.wall(),
              hands,
              state.currentSeat(),
              state.currentSeatHasDrawn(),
              state.lastDiscard(),
              state.lastDiscardSeat(),
              state.window(),
              false,
              -1,
              state.melds(),
              state.winners(),
              state.lastDrawnTile(),
              selections);
      return;
    }
    if (needsExchange() && selections.exchanges().size() < players.size()) {
      for (int seat : seats) selections = selections.timeoutExchange(seat, hands.get(seat), referenceRules().allowMixedExchange());
      hands = selections.applyExchange(seats, hands, 1);
    }
    if (needsMissingSuit())
      for (int seat : seats) selections = selections.timeoutMissingSuit(seat, hands.get(seat));
    state =
        state.replaceAll(
            state.wall(),
            hands,
            state.currentSeat(),
            state.currentSeatHasDrawn(),
            state.lastDiscard(),
            state.lastDiscardSeat(),
            state.window(),
            false,
            -1,
            state.melds(),
            state.winners(),
            state.lastDrawnTile(),
            selections);
  }

  private void requireOpeningPhase(boolean missingSuit) {
    if (referenceRules() == null) {
      if (state == null || !family.ruleSet().requireOpeningSelections())
        throw new IllegalStateException("opening selection is unavailable");
      boolean exchangesDone =
          state.openingSelections().exchanges().keySet().equals(players.keySet());
      if (missingSuit != exchangesDone) throw new IllegalStateException("opening phase mismatch");
      return;
    }
    if (!openingPhase().equals(missingSuit ? "DINGQUE" : "EXCHANGE"))
      throw new IllegalStateException("opening selection is unavailable in this phase");
  }

  synchronized java.util.Set<Integer> continueSeats() {
    return java.util.Set.copyOf(continueSeats);
  }

  synchronized int roundNo() {
    return roundNo;
  }

  record ContinueRoundResult(boolean changed, boolean roundStarted) {}

  synchronized void validateCommandContext(GameCommandRequest request) {
    if (request.roomId() != roomId || !playVersion.equals(request.playVersion()))
      throw new IllegalArgumentException("command roomId/playVersion mismatch");
  }

  /**
   * View-only timing of the existing locked operation window. Not a timeout or gameplay command.
   */
  private void projectOperationClock(Map<String, Object> view) {
    if (referenceRules() == null
        || referenceTerminal
        || state == null
        || state.finished()
        || !operationDeadline.open()
        || operationDeadline.unlimited()) return;
    view.put("operationDeadline", operationDeadline.toMap());
    view.put("serverEpochMillis", time.epochMillis());
  }

  // Gameplay authority stays unmodified: only the viewer gets other than
  // card counts until this individual round is finished.
  private Map<Integer, Object> projectSeatHands(Integer viewerSeat, boolean roundFinished) {
    Map<Integer, Object> seats = new LinkedHashMap<>();
    for (var seat : players.entrySet()) {
      int id = seat.getKey();
      List<Integer> cards = state == null ? List.of() : state.hands().getOrDefault(id, List.of());
      if (referenceRules() != null && state != null && state.winners().contains(id)) {
        var winning = referenceLedger.winningHand(id);
        if (!winning.isEmpty()) cards = winning;
      }
      int count = cards.size();
      seats.put(
          id,
          Map.of(
              "playerId",
              seat.getValue(),
              "cardCount",
              count,
              "cards",
              seat.getKey().equals(viewerSeat) || roundFinished
                  ? cards
                  : Collections.nCopies(count, 0)));
    }
    return Map.copyOf(seats);
  }

  @Override
  public synchronized Map<String, Object> viewFor(long viewer) {
    Integer own = seatOf(viewer);
    Map<Integer, Object> seats = projectSeatHands(own, state != null && state.finished());
    List<Map<String, Object>> replacementView =
        openingReplacements.stream()
            .map(
                event ->
                    Map.<String, Object>of(
                        "seat",
                        event.seat(),
                        "flowerTile",
                        event.flowerTile(),
                        "replacementTile",
                        event.seat() == (own == null ? -1 : own)
                                || state != null && state.finished()
                            ? event.replacementTile()
                            : 0))
            .toList();
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("roomId", roomId);
    if (referenceRules() != null) {
      out.put("scoreScale", 100);
      out.put("roomTerminal", referenceTerminal);
      out.put("roomTerminalReason", referenceTerminalReason);
      out.put("dissolved", referenceTerminal);
      out.put("dissolveReason", referenceTerminalReason);
      out.put("cardsDealt", state != null);
      if (referenceVote != null) out.put("dissolveVote", referenceVote.toMap());
      out.put("wallRemaining", state == null ? tileSet.size() : state.wall().size());
      out.put(
          "lastDrawnTile",
          state != null && own != null && state.currentSeat() == own ? state.lastDrawnTile() : 0);
      out.put("lastDiscardSeat", state == null ? -1 : state.lastDiscardSeat());
      out.put("melds", referenceMeldView(own));
      out.put("discardedTiles", referenceDiscardSnapshot());
      out.put("winningOrder", referenceLedger.winningOrder());
      if (state != null && state.finished() && !referenceLedger.winningDetails().isEmpty())
        out.put("roundWinningDetails", referenceLedger.winningDetails());
      out.put("hostingSeats", List.copyOf(referenceHostingSeats));
    }
    out.put("family", family.familyCode());
    out.put("started", state != null);
    out.put("readySeats", readySeats.stream().sorted().toList());
    out.put("currentSeat", state == null ? -1 : state.currentSeat());
    out.put("currentSeatHasDrawn", state != null && state.currentSeatHasDrawn());
    out.put("lastDiscard", state == null ? -1 : state.lastDiscard());
    out.put("legalActions", legalActions(own));
    if (configured)
      out.put(
          "gangCandidates",
          own == null
              ? List.of()
              : gangCandidates(own).stream()
                  .map(c -> Map.of("type", c.type(), "mahjongId", c.mahjongId()))
                  .toList());
    out.put("finished", state != null && state.finished());
    out.put("winnerSeat", state == null ? -1 : state.winnerSeat());
    out.put("winners", state == null ? List.of() : state.winners().stream().sorted().toList());
    out.put("openingPhase", openingPhase());
    if (openingDice != null) out.put("openingDice", openingDice.snapshot());
    projectOpeningDiceDisplay(out);
    if (own != null && roundDealerSeat != null && players.containsKey(roundDealerSeat))
      out.put("roundDealerSeat", roundDealerSeat);
    out.put(
        "openingSelections",
        state == null
            ? Map.of()
            : configured ? publicOpeningSelections() : state.openingSelections().snapshot());
    out.put("openingFlowers", openingFlowers);
    out.put("openingReplacements", replacementView);
    out.put("seats", seats);
    projectOperationClock(out);
    projectPublicDingqueReveal(out, own);
    projectDiscardConstraint(out, own);
    projectTing(out, own);
    return Map.copyOf(out);
  }

  /** Publish the complete public reveal atomically, never another player's in-progress choice. */
  private void projectPublicDingqueReveal(Map<String, Object> out, Integer own) {
    if (own == null
        || state == null
        || referenceRules() == null
        || referenceTerminal
        || !needsMissingSuit()
        || !"PLAYING".equals(openingPhase())) return;
    var selections = state.openingSelections().missingSuits();
    if (players.size() < 2 || !selections.keySet().equals(players.keySet())) return;
    Map<Integer, String> reveal = new LinkedHashMap<>();
    selections.forEach((seat, suit) -> reveal.put(seat, suit.name()));
    out.put("revealedMissingSuits", Map.copyOf(reveal));
  }

  private void projectDiscardConstraint(Map<String, Object> out, Integer own) {
    if (own == null
        || state == null
        || state.finished()
        || state.winners().contains(own)
        || !(family.ruleSet() instanceof ConfiguredMahjongRuleSet reference)) return;
    // Keep other seats' selections private; derive the viewer's current
    // restriction from the very same authoritative hand as validateDiscard.
    var constraint = reference.discardConstraint(own, state);
    if (constraint != null)
      out.put(
          "discardConstraint",
          Map.of(
              "seatId", own, "suit", constraint.suit().name(), "hasTiles", constraint.hasTiles()));
  }

  private MahjongState tingState;
  private final Map<Integer, Map<String, Object>> tingViews = new LinkedHashMap<>();

  private void projectTing(Map<String, Object> out, Integer own) {
    if (own == null
        || state == null
        || state.finished()
        || openingPending()
        || referenceRules() == null
        || !referenceRules().huHintsEnabled()
        || !(family.ruleSet() instanceof ConfiguredMahjongRuleSet reference)) return;
    if (state != tingState) {
      tingState = state;
      tingViews.clear();
    }
    var hints =
        tingViews.computeIfAbsent(
            own,
            seat ->
                MahjongTingProjection.forSeat(
                    seat, state, reference, tileSet, referenceDiscardSnapshot()));
    if (!hints.isEmpty()) {
      var bound = new LinkedHashMap<>(hints);
      bound.put("stateVersion", stateVersion);
      out.put("ting", Map.copyOf(bound));
    }
  }

  private boolean isOwnActionWindow(int seat) {
    return state != null
        && !state.finished()
        && !openingPending()
        && state.window().isEmpty()
        && state.currentSeat() == seat
        && state.currentSeatHasDrawn()
        && state.hands().containsKey(seat)
        && !state.winners().contains(seat);
  }

  private boolean selfHuAvailable(int seat) {
    return isOwnActionWindow(seat)
        && declinedSelfOptions != state
        && family.ruleSet().canWin(seat, state.hands().get(seat), state.lastDrawnTile(), state)
        && (referenceRules() == null
            || !referenceLedger.blocked(seat, state.lastDrawnTile(), state, referenceRules()));
  }

  private boolean optionalSelfPass(int seat, boolean canHu, boolean canGang) {
    MahjongRuleConfig rules = referenceRules();
    if (!configured
        || rules == null
        || referenceTerminal
        || !isOwnActionWindow(seat)
        || declinedSelfOptions == state
        || (!canHu && !canGang)) return false;
    // Last-N forced-win rules may suppress PASS, never add a path to decline a mandatory win.
    int forcedWinTail = rules.valueOr(23, 0);
    return !canHu || forcedWinTail <= 0 || state.wall().size() > forcedWinTail;
  }

  private void restoreDeclinedSelfOptions(Object saved) {
    if (Boolean.TRUE.equals(saved) && state != null) {
      int seat = state.currentSeat();
      if (optionalSelfPass(seat, selfHuAvailable(seat), !gangCandidates(seat).isEmpty()))
        declinedSelfOptions = state;
    }
  }

  private GameCommandResult declineSelfOptions(GameCommandRequest request, long player) {
    int seat = request.seatId();
    requireSeat(player, seat);
    Object version = request.body().get("stateVersion");
    if (!Boolean.TRUE.equals(request.body().get("selfOption"))
        || !MahjongVersion.matches(version, stateVersion)
        || request.roundNo() != roundNo) throw new IllegalStateException("stale self pass");
    if (!optionalSelfPass(seat, selfHuAvailable(seat), !gangCandidates(seat).isEmpty()))
      throw new IllegalStateException("self pass is not available");
    // Only the choice changes: no draw/discard/settlement, turn change, or clock restart.
    stateVersion = Math.addExact(stateVersion, 1);
    declinedSelfOptions = state;
    referenceMissedOperations.remove(seat);
    referenceHostingSeats.remove(seat);
    return new GameCommandResult(
        request.msgId().replace("_req", "_resp"), request.requestId(), viewFor(player));
  }

  private List<String> legalActions(Integer own) {
    if (own == null || state == null || state.finished() || openingPending()) return List.of();
    if (!state.window().isEmpty())
      return state.window().candidates().getOrDefault(own, java.util.Set.of()).stream()
          .filter(op -> !configured || op != MahjongOperation.CHI)
          .map(Enum::name)
          .sorted()
          .toList();
    if (state.currentSeat() != own) return List.of();
    if (!state.currentSeatHasDrawn()) return List.of("DRAW");
    List<String> actions = new ArrayList<>();
    actions.add("DISCARD");
    boolean canGang = configured && !gangCandidates(own).isEmpty(), canHu = selfHuAvailable(own);
    if (canGang) actions.add("GANG");
    if (canHu) actions.add("HU");
    if (optionalSelfPass(own, canHu, canGang)) actions.add("PASS");
    return List.copyOf(actions);
  }

  private record GangCandidate(int type, int mahjongId) {}

  private Map<String, Object> publicOpeningSelections() {
    Map<Integer, Boolean> exchanges = new java.util.TreeMap<>();
    Map<Integer, Boolean> missingSuits = new java.util.TreeMap<>();
    for (int seat : players.keySet()) {
      exchanges.put(seat, state.openingSelections().exchanges().containsKey(seat));
      missingSuits.put(seat, state.openingSelections().missingSuits().containsKey(seat));
    }
    return Map.of("exchanges", Map.copyOf(exchanges), "missingSuits", Map.copyOf(missingSuits));
  }

  private List<GangCandidate> gangCandidates(int seat) {
    if (!configured
        || state == null
        || state.finished()
        || openingPending()
        || !state.hands().containsKey(seat)
        || referenceRules() != null && state.wall().isEmpty()) return List.of();
    List<Integer> hand = state.hands().get(seat);
    if (!state.window().isEmpty()) {
      int tile = state.lastDiscard();
      return state.window().allows(seat, MahjongOperation.GANG)
              && Collections.frequency(hand, tile) >= 3
          ? List.of(new GangCandidate(2, tile))
          : List.of();
    }
    // PENG grants the right to discard without drawing; only an actual draw unlocks self-kong.
    if (!isOwnActionWindow(seat) || state.lastDrawnTile() <= 0 || declinedSelfOptions == state)
      return List.of();
    List<GangCandidate> result = new ArrayList<>();
    state.melds().getOrDefault(seat, List.of()).stream()
        .filter(m -> m.operation() == MahjongOperation.PENG)
        .map(m -> m.tiles().get(0))
        .distinct()
        .sorted()
        .filter(hand::contains)
        .filter(
            tile ->
                !(family.ruleSet() instanceof ConfiguredMahjongRuleSet reference)
                    || reference.mayGang(seat, tile, state))
        .forEach(tile -> result.add(new GangCandidate(3, tile)));
    hand.stream()
        .distinct()
        .sorted()
        .filter(tile -> Collections.frequency(hand, tile) >= 4)
        .filter(
            tile ->
                !(family.ruleSet() instanceof ConfiguredMahjongRuleSet reference)
                    || reference.mayGang(seat, tile, state))
        .forEach(tile -> result.add(new GangCandidate(4, tile)));
    return List.copyOf(result);
  }

  @Override
  public synchronized Map<String, Object> authoritativeState() {
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("roomId", roomId);
    out.put("ownerId", ownerId);
    if (scopeBinding.club()) out.put("playerOwnerId", 0);
    out.put("seatLimit", seatLimit);
    out.put("seed", seed);
    out.put("playVersion", playVersion);
    out.put("tileSetSize", tileSet.size());
    out.put("roomRules", roomRules);
    out.put("players", Map.copyOf(players));
    out.put("readySeats", List.copyOf(readySeats));
    out.put("continueSeats", List.copyOf(continueSeats));
    out.put("roundNo", roundNo);
    out.put("state", state == null ? "WAITING" : state);
    if (openingDice != null) out.put("openingDice", openingDice.snapshot());
    projectOpeningDiceDisplay(out);
    if (roundDealerSeat != null && players.containsKey(roundDealerSeat))
      out.put("roundDealerSeat", roundDealerSeat);
    out.put("openingFlowers", openingFlowers);
    out.put("openingReplacements", openingReplacements);
    out.put("operationDeadline", operationDeadline.toMap());
    out.put("stateVersion", stateVersion);
    if (referenceRules() != null) {
      out.put("referenceLedger", referenceLedger.snapshot());
      if (state != null && declinedSelfOptions == state) out.put("declinedSelfOptions", true);
      out.put("referenceDiscards", referenceDiscardSnapshot());
      out.put("referenceAdmissions", admissionSnapshot());
      out.put("referenceTerminal", referenceTerminal);
      out.put("referenceTerminalReason", referenceTerminalReason);
      out.put("referenceOfflineSince", Map.copyOf(referenceOfflineSince));
      out.put("referenceMissedOperations", Map.copyOf(referenceMissedOperations));
      out.put("referenceHostingSeats", List.copyOf(referenceHostingSeats));
      if (referenceVote != null) out.put("referenceVote", referenceVote.toMap());
      out.put("robbedGangGroup", robbedGangGroup);
      if (pendingAddedGang != null) {
        out.put("pendingAddedGang", pendingAddedGang);
        out.put("pendingAddedGangTile", pendingAddedGangTile);
      }
    }
    if (lastSettlementDetail != null) out.put("settlementDetail", lastSettlementDetail);
    return Map.copyOf(out);
  }

  @Override
  public synchronized OperationDeadline operationDeadline() {
    return operationDeadline;
  }

  @Override
  public OperationDeadlineArbiter deadlineArbiter() {
    return deadlineArbiter;
  }

  @Override
  public synchronized List<String> invariantViolations() {
    List<String> errors = new ArrayList<>();
    if (new java.util.HashSet<>(players.values()).size() != players.size())
      errors.add("DUPLICATE_PLAYER");
    if (state != null) {
      if (!players.keySet().equals(state.hands().keySet())) errors.add("SEAT_HAND_MISMATCH");
      if (!state.hands().containsKey(state.currentSeat())) errors.add("CURRENT_SEAT_MISSING");
      List<Integer> allTiles =
          java.util.stream.Stream.of(
                  state.wall().stream(),
                  state.hands().values().stream().flatMap(List::stream),
                  state.melds().values().stream()
                      .flatMap(List::stream)
                      .flatMap(m -> m.tiles().stream()),
                  openingFlowers.stream())
              .flatMap(s -> s)
              .toList();
      errors.addAll(tileSet.inventoryViolations(allTiles));
      if (state.hands().values().stream().flatMap(List::stream).anyMatch(tileSet::isFlower))
        errors.add("FLOWER_IN_HAND");
    }
    return List.copyOf(errors);
  }

  @Override
  public synchronized int settlementScoreScale() {
    return referenceRules() != null ? 100 : 1;
  }

  @Override
  public synchronized SettlementPayload settlement(int roundNo, String requestedPlayVersion) {
    if (!playVersion.equals(requestedPlayVersion))
      throw new IllegalArgumentException("settlement playVersion mismatch");
    if (state == null || !state.finished()) throw new IllegalStateException("round not finished");
    List<MahjongRegionalRules.SettlementLine> lines = new ArrayList<>();
    if (referenceRules() != null) {
      lines.addAll(
          referenceLedger.settlement(state, referenceRules(), number(roomRules, "baseScore", 100)));
    } else if (configured) {
      int fengDing = roomRules.get("fengDing") instanceof Number n ? n.intValue() : 3;
      int baseUnit = MahjongRegionRulePolicies.baseUnit(roomRules);
      int addBase = roomRules.get("addBase") instanceof Number n ? n.intValue() : 0;
      lines.addAll(MahjongFanScoring.settleConfigured(state, fengDing, baseUnit, addBase));
    } else
      for (int winner : state.winners())
        for (int seat : players.keySet())
          if (!state.winners().contains(seat))
            lines.add(
                new MahjongRegionalRules.SettlementLine(
                    seat, winner, 1, "WIN", "AUTHORITATIVE_ROUND"));
    lastSettlementDetail = MahjongRegionalRules.settle(new ArrayList<>(players.keySet()), lines);
    Map<Long, Long> deltas = new LinkedHashMap<>();
    lastSettlementDetail.totals().forEach((seat, delta) -> deltas.put(players.get(seat), delta));
    return new SettlementPayload(roomId, roundNo, playVersion, deltas);
  }

  private void requireSeat(long player, int seat) {
    if (!Long.valueOf(player).equals(players.get(seat)))
      throw new SecurityException("seat not owned");
  }

  private Integer seatOf(long player) {
    return players.entrySet().stream()
        .filter(e -> e.getValue() == player)
        .map(Map.Entry::getKey)
        .findFirst()
        .orElse(null);
  }

  private static long player(String s) {
    try {
      long v = Long.parseLong(s);
      if (v <= 0) throw new NumberFormatException();
      return v;
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("invalid player id");
    }
  }

  private static String leaf(String id) {
    String value = id.substring(id.lastIndexOf('.') + 1);
    return value.endsWith("_req") ? value.substring(0, value.length() - 4) : value;
  }

  private static int number(Map<String, Object> b, String k, int fallback) {
    Object v = b.get(k);
    return v instanceof Number n ? n.intValue() : fallback;
  }

  private static List<Integer> numbers(Object value) {
    if (!(value instanceof List<?> list)) return List.of();
    return list.stream()
        .map(
            v -> {
              if (!(v instanceof Number n))
                throw new IllegalArgumentException("numeric cards required");
              return n.intValue();
            })
        .toList();
  }

  private static MahjongState restoreState(Map<?, ?> m) {
    List<Integer> wall = numbers(m.get("wall"));
    Map<Integer, List<Integer>> hands = intListMap(m.get("hands"));
    int current = intValue(m.get("currentSeat"));
    Map<Integer, java.util.Set<MahjongOperation>> candidates = new LinkedHashMap<>();
    Object rawWindow = m.get("window");
    if (rawWindow instanceof Map<?, ?> w) {
      Object rawCandidates = w.get("candidates");
      if (rawCandidates instanceof Map<?, ?> cm)
        cm.forEach(
            (k, v) -> {
              java.util.Set<MahjongOperation> ops = new java.util.LinkedHashSet<>();
              if (v instanceof List<?> l)
                l.forEach(
                    x ->
                        ops.add(
                            com.aoo.bcg.gamespi.StrictEnumDecoder.byName(
                                MahjongOperation.class, String.valueOf(x))));
              candidates.put(intValue(k), ops);
            });
    }
    Map<Integer, List<MahjongState.Meld>> melds = restoreMelds(m.get("melds"));
    java.util.Set<Integer> winners = new java.util.LinkedHashSet<>(numbers(m.get("winners")));
    int winner = intValue(m.get("winnerSeat"));
    if (winners.isEmpty() && winner >= 0) winners.add(winner);
    MahjongRegionalRules.OpeningSelections selections =
        m.get("openingSelections") instanceof Map<?, ?> raw
            ? MahjongRegionalRules.OpeningSelections.restore(stringMap(raw))
            : MahjongRegionalRules.OpeningSelections.empty();
    return new MahjongState(
        wall,
        hands,
        current,
        booleanValue(m.get("currentSeatHasDrawn")),
        intValue(m.get("lastDiscard")),
        intValue(m.get("lastDiscardSeat")),
        new MahjongOperationWindow(candidates),
        booleanValue(m.get("finished")),
        winner,
        melds,
        winners,
        numberMap(m, "lastDrawnTile", 0),
        selections);
  }

  private static Map<Integer, List<MahjongState.Meld>> restoreMelds(Object raw) {
    Map<Integer, List<MahjongState.Meld>> out = new LinkedHashMap<>();
    if (raw instanceof Map<?, ?> map)
      map.forEach(
          (key, value) -> {
            List<MahjongState.Meld> items = new ArrayList<>();
            if (value instanceof List<?> list)
              for (Object item : list) {
                if (item instanceof MahjongState.Meld meld) items.add(meld);
                else if (item instanceof Map<?, ?> m)
                  items.add(
                      new MahjongState.Meld(
                          com.aoo.bcg.gamespi.StrictEnumDecoder.byName(
                              MahjongOperation.class, String.valueOf(m.get("operation"))),
                          numbers(m.get("tiles")),
                          intValue(m.get("sourceSeat"))));
              }
            out.put(intValue(key), List.copyOf(items));
          });
    return out;
  }

  private static Map<String, Object> stringMap(Map<?, ?> raw) {
    Map<String, Object> out = new LinkedHashMap<>();
    raw.forEach((k, v) -> out.put(String.valueOf(k), v));
    return out;
  }

  private static int numberMap(Map<?, ?> map, String key, int fallback) {
    Object value = map.get(key);
    return value == null ? fallback : intValue(value);
  }

  private static Map<Integer, Long> longMap(Object value) {
    Map<Integer, Long> out = new LinkedHashMap<>();
    if (value instanceof Map<?, ?> m) m.forEach((k, v) -> out.put(intValue(k), longValue(v)));
    return out;
  }

  private static Map<Integer, List<Integer>> intListMap(Object value) {
    Map<Integer, List<Integer>> out = new LinkedHashMap<>();
    if (value instanceof Map<?, ?> m) m.forEach((k, v) -> out.put(intValue(k), numbers(v)));
    return out;
  }

  private static int intValue(Object v) {
    return v instanceof Number n ? n.intValue() : Integer.parseInt(String.valueOf(v));
  }

  private static long longValue(Object v) {
    return v instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(v));
  }

  private static boolean booleanValue(Object v) {
    return v instanceof Boolean b ? b : Boolean.parseBoolean(String.valueOf(v));
  }

  private static MahjongRegionalRules.SettlementDetail restoreSettlementDetail(Map<?, ?> map) {
    ArrayList<MahjongRegionalRules.SettlementLine> lines = new ArrayList<>();
    Object rawLines = map.get("lines");
    if (rawLines instanceof List<?> list)
      for (Object raw : list) {
        if (!(raw instanceof Map<?, ?> line))
          throw new IllegalArgumentException("invalid settlement detail");
        lines.add(
            new MahjongRegionalRules.SettlementLine(
                intValue(line.get("payer")),
                intValue(line.get("receiver")),
                longValue(line.get("points")),
                String.valueOf(line.get("category")),
                String.valueOf(line.get("source"))));
      }
    Map<Integer, Long> expected = longMap(map.get("totals"));
    MahjongRegionalRules.SettlementDetail detail =
        MahjongRegionalRules.settle(new ArrayList<>(expected.keySet()), lines);
    if (!detail.totals().equals(expected))
      throw new IllegalArgumentException("settlement totals mismatch");
    return detail;
  }

  private static List<MahjongRegionalRules.ReplacementEvent> restoreReplacements(Object raw) {
    if (!(raw instanceof List<?> list)) return List.of();
    return list.stream()
        .map(
            value -> {
              Map<?, ?> m = (Map<?, ?>) value;
              return new MahjongRegionalRules.ReplacementEvent(
                  intValue(m.get("seat")),
                  intValue(m.get("flowerTile")),
                  intValue(m.get("replacementTile")));
            })
        .toList();
  }
}
