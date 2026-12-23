package com.aoo.bcg.longcard.kaokao;

import com.aoo.bcg.common.dissolve.DissolveDecision;
import com.aoo.bcg.common.dissolve.DissolveVoteState;
import com.aoo.bcg.common.room.RoomOwnerBinding;
import com.aoo.bcg.gamespi.*;
import com.aoo.bcg.gamespi.time.*;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.*;
import static com.aoo.bcg.longcard.kaokao.JintangGameProvider.*;

/** Only the recovery snapshot contains the shuffled deck. Commands identify faces, never physical card ownership. */
final class KaoKaoSession implements AuthoritativeGameSession, ScoredRoundAuthority, RoomLifecycleAuthority, RoomOwnerBinding.Bound {
    private final RoomOwnerBinding.Scope owner = new RoomOwnerBinding.Scope();
    private DissolveVoteState vote;
    private boolean dissolved;
    private String dissolveReason = "";

    @Override public RoomOwnerBinding.Scope roomScope() { return owner; }
    @Override public long roomCreator() { return context.ownerId(); }

    private void closeByVote(String reason) {
        dissolved = true;
        dissolveReason = reason;
        deadline = OperationDeadline.none();
    }

    private void handleDissolve(String command,long player) {
        Instant now = time.now();
        if (round != null && round.finished) throw new IllegalStateException("round already settled");
        if ("common.room.dissolve_req".equals(command)) {
            if (round == null) {
                if (!hasPlayerOwner() || player != context.ownerId()) throw new SecurityException("only personal owner");
                closeByVote("OWNER_DISSOLVED");
            } else {
                if (vote != null) throw new IllegalStateException("vote active");
                vote = DissolveVoteState.start(player,Set.copyOf(seats.values()),now.plusSeconds(120),true);
                dissolveReason = "VOTE_ACTIVE";
            }
        } else {
            if (vote == null || vote.votes().containsKey(player)) throw new IllegalStateException("vote unavailable");
            vote = vote.vote(player,"common.room.dissolve_agree_req".equals(command),now);
            if (vote.decision(now) == DissolveDecision.APPROVED) closeByVote("VOTE_APPROVED");
            else if (vote.decision(now) == DissolveDecision.REJECTED) {
                vote = null;
                dissolveReason = "VOTE_REJECTED";
            }
        }
        version++;
    }

    private void writeDissolve(Map<String,Object> out) {
        out.put("dissolved",dissolved);
        out.put("dissolveReason",dissolveReason);
        if (vote != null) out.put("dissolveVote",vote.toMap());
    }

    private static final SecureRandom RANDOM = new SecureRandom();
    private final RoomCreationContext context;
    private final KKRule rules;
    private final int rounds;
    private final Map<Integer,Long> seats = new TreeMap<>();
    private final Set<Integer> ready = new TreeSet<>();
    private final OperationDeadlineArbiter arbiter = new OperationDeadlineArbiter();
    private final List<Map<String,Object>> moves = new ArrayList<>();
    private final List<Map<Long,Long>> scores = new ArrayList<>();
    private List<Integer> deck = List.of();
    private int banker = -1;
    private long version;
    private KKRound round;
    private OperationDeadline deadline = OperationDeadline.none();
    private long roundEnd;
    private final AuthoritativeTimeSource time = AuthoritativeTimeSource.systemUtc();

    KaoKaoSession(RoomCreationContext context) {
        this.context = context;
        rules = new KKRule(context.immutableRules().asMap());
        rules.seconds(52);
        rules.seconds(60);
        rounds = number(context.immutableRules().get("roundCount"));
        if (rounds <= 0) throw new IllegalArgumentException("round count");
        seats.put(0,context.ownerId());
    }

    private static int number(Object v) { return Integer.parseInt(String.valueOf(v)); }
    private static long id(Object v) { return Long.parseLong(String.valueOf(v)); }
    private static Map<String,Object> map(Object raw) {
        Map<String,Object> out = new LinkedHashMap<>();
        ((Map<?,?>)raw).forEach((k,v) -> out.put(k.toString(),v));
        return out;
    }
    private int roundNo() { return round == null ? 0 : scores.size() + (round.finished ? 0 : 1); }
    private void deal(int nextBanker,Instant now) {
        var shuffled = new ArrayList<>(rules.deck);
        Collections.shuffle(shuffled,RANDOM);
        var next = new KKRound(rules,shuffled,nextBanker);
        banker = nextBanker;
        deck = List.copyOf(shuffled);
        moves.clear();
        round = next;
        roundEnd = now.plusSeconds(rules.seconds(60)).toEpochMilli();
        version++;
        schedule(now);
    }

    @Override public synchronized GameCommandResult execute(GameCommandRequest request) {
        if (request.roomId() != context.roomId() || !VERSION.equals(request.playVersion()))
            throw new SecurityException("wrong kaokao room");
        var body = request.body().asMap();
        String action = switch (request.msgId()) {
            case "common.room.dissolve_req","common.room.dissolve_agree_req","common.room.dissolve_refuse_req" -> "vote";
            case "common.room.join_req" -> "join";
            case "common.room.ready_req" -> "ready";
            case "common.room.reconnect_req" -> "state";
            case "game.dispatch" -> {
                if (!"3000".equals(body.get("gameId"))) throw new IllegalArgumentException("wrong game");
                yield String.valueOf(body.get("action"));
            }
            default -> throw new IllegalArgumentException("unknown kaokao command");
        };
        if (request.msgId().equals("game.dispatch") && !action.equals("state")) {
            if ("join".equals(action) || "ready".equals(action) || "vote".equals(action)) throw new SecurityException("room lifecycle command required");
            var expected = map(body.get("payload")).get("expectedStateVersion");
            if (!(expected instanceof Number) || id(expected) != version) throw new IllegalStateException("stale kaokao version");
        }
        int seat = request.seatId();
        long player = id(request.authenticatedUserId());
        if (seat < 0 || seat >= rules.players || player <= 0) throw new SecurityException("invalid seat");
        if (closed() && !"state".equals(action)) throw new IllegalStateException("room closed");
        if ("vote".equals(action)) {
            if (!Objects.equals(seats.get(seat),player)) throw new SecurityException("seat not owned");
            handleDissolve(request.msgId(),player);
            return new GameCommandResult(request.msgId().replace("_req","_resp"),request.requestId(),viewFor(player));
        }
        if ("join".equals(action)) {
            if (!Objects.equals(seats.get(seat),player)) {
                if (round != null || seats.containsValue(player) || seats.containsKey(seat))
                    throw new SecurityException("seat unavailable");
                seats.put(seat,player);
                version++;
            }
        } else {
            if (!Objects.equals(seats.get(seat),player)) throw new SecurityException("seat not owned");
            switch (action) {
                case "state" -> {}
                case "ready","unready" -> {
                    if (round != null) throw new IllegalStateException("game started");
                    if (!(action.equals("ready") ? ready.add(seat) : ready.remove(seat))) throw new IllegalStateException("unchanged readiness");
                    version++;
                }
                case "start" -> {
                    if (round != null || player != context.ownerId() || ready.size() != rules.players)
                        throw new IllegalStateException("start denied");
                    deal(RANDOM.nextInt(rules.players),time.now());
                }
                default -> {
                    if (round == null || round.finished || request.roundNo() != roundNo())
                        throw new IllegalStateException("round unavailable");
                    var payload = map(body.get("payload"));
                    int sid = number(payload.getOrDefault("cardId",0));
                    Instant now = time.now();
                    if (!now.isBefore(deadline.deadline())) throw new IllegalStateException("kaokao action expired");
                    apply(seat,action,sid,now);
                }
            }
        }
        if ("common.room.ready_req".equals(request.msgId()))
            return new GameCommandResult("common.room.ready_resp",request.requestId(),viewFor(player));
        return new GameCommandResult(request.msgId(),request.requestId(),Map.of("payload",viewFor(player),"stateVersion",version));
    }

    private Map<Long,Long> delta() {
        Map<Long,Long> result = new TreeMap<>();
        seats.forEach((seat,player) -> result.put(player,round.room.getRoleIndex(seat).score));
        return Map.copyOf(result);
    }

    @Override public synchronized Map<String,Object> viewFor(long viewer) {
        var view = new LinkedHashMap<String,Object>();
        var visible = new TreeMap<String,Object>();
        var choices = new TreeMap<String,List<Integer>>();
        int stealType = 0;
        boolean done = round != null && round.finished;
        for (var entry : seats.entrySet()) {
            int seat = entry.getKey();
            String key = String.valueOf(seat);
            long player = entry.getValue();
            var role = round == null ? null : round.room.getRoleIndex(seat);
            List<Integer> cards = role == null ? List.of() : KKRound.hand(role).stream().map(KKCard::getId).toList();
            visible.put(key,Map.of("playerId",player,"ready",ready.contains(seat),"cardCount",cards.size(),
                "cards",viewer == player || done ? cards : Collections.nCopies(cards.size(),0),
                "melds",role == null ? List.of() : role.eatCards,
                "meldKinds",role == null ? List.of() : round.meldKinds(key),
                "discards",role == null ? List.of() : role.openCards.stream().map(KKCard::getId).toList(),
                "score",role == null ? 0L : role.score,"totalScore",scores.stream().mapToLong(s -> s.get(player)).sum(),
                "smallRole",role != null && role.isSmallRole()));
            if (player == viewer) {
                if (round != null) {
                    choices.putAll(round.choices(key));
                    if (choices.containsKey("steal")) stealType = round.stealType(key);
                }
                else {
                    choices.put(ready.contains(seat) ? "unready" : "ready",List.of());
                    if (viewer == context.ownerId() && ready.size() == rules.players) choices.put("start",List.of());
                }
            }
        }
        KKCard exposed = round == null ? null : round.room.getLastOperateCardShow();
        writeDissolve(view);
        if (dissolved) choices.clear();
        view.put("roomId",context.roomId());
        view.put("gameCode",CODE);
        view.put("seatCount",rules.players);
        view.put("roomOwnerSeat",0);
        view.put("baseScore",number(context.immutableRules().asMap().getOrDefault("baseScore",100)));
        var ruleValues = new TreeMap<String,List<Integer>>();
        for (int type : List.of(KKRule.RULETYPE_TWOFIVEASMAMMON, KKRule.RULETYPE_HARDPLAY,
                KKRule.RULETYPE_MAXPOINT, KKRule.RULETYPE_GUZHUI, KKRule.RULETYPE_EXTRACENT)) {
            var rule = rules.getSampleType(type);
            if (rule != null) ruleValues.put(String.valueOf(type),Arrays.stream(rule.getArray()).boxed().toList());
        }
        view.put("ruleValues",ruleValues);
        view.put("stealType",dissolved ? 0 : stealType);
        view.put("roundNo",roundNo());
        view.put("roundCount",rounds);
        view.put("operationDeadline",deadline.toMap());
        view.put("roundDeadlineEpochMillis",roundEnd);
        view.put("bankerSeat",banker);
        view.put("currentSeat",round == null ? -1 : round.currentSeat());
        view.put("phase",dissolved ? "DISSOLVED" : round == null ? "WAITING" : done ? "FINISHED" : "PLAYING");
        view.put("finalSettlement",closed());
        view.put("roomTerminal",closed());
        view.put("started",round != null);
        view.put("totalRounds",rounds);
        view.put("winnerSeat",round == null ? -1 : round.winner);
        if (done && !dissolved && round.winner >= 0) view.put("winningCard",round.winningCard);
        view.put("deckCount",round == null ? 0 : round.room.getCardNum());
        view.put("exposedCard",exposed == null ? -1 : exposed.getId());
        view.put("seats",visible);
        // Announce only public operations. Never forward the move payload or a private pass.
        Map<String,Object> last = moves.isEmpty() ? Map.of() : moves.get(moves.size()-1);
        String action = String.valueOf(last.getOrDefault("action",""));
        boolean announce = switch (action) {
            case "play", "open", "touch", "steal", "eat", "che", "ba", "hu" -> true;
            default -> false;
        };
        view.put("lastAction",announce ? action : "");
        view.put("lastActorSeat",announce ? last.get("seat") : -1);
        view.put("actions",List.copyOf(choices.keySet()));
        view.put("actionCards",choices);
        view.put("stateVersion",version);
        view.put("scoreScale",100);
        view.put("scoreCases",done ? round.room.overScoreMap : Map.of());
        return ImmutableValue.freezeStringMap(view);
    }

    @Override public synchronized Map<String,Object> authoritativeState() {
        Map<String,Object> out = new LinkedHashMap<>();
        writeDissolve(out);
        out.put("schemaVersion",1);
        out.put("gameCode",CODE);
        out.put("roomId",context.roomId());
        out.put("ownerId",context.ownerId());
        out.put("players",seats);
        out.put("ready",List.copyOf(ready));
        out.put("rules",context.immutableRules().asMap());
        out.put("stateVersion",version);
        out.put("deck",deck);
        out.put("banker",banker);
        out.put("moves",moves);
        out.put("scores",scores);
        out.put("roundNo",roundNo());
        out.put("roundLimit",rounds);
        out.put("completedRounds",scores.size());
        out.put("roomFinished",scores.size() == rounds);
        out.put("scoreScale",settlementScoreScale());
        out.put("state",Map.of("finished",round != null && round.finished));
        out.put("seatLimit",rules.players);
        out.put("phase",dissolved ? "DISSOLVED" : round == null ? "WAITING" : closed() ? "FINISHED" : round.finished ? "SETTLING" : "PLAYING");
        out.put("roundScored",scoredRoundForPersistence() > 0);
        out.put("roomTerminal",closed());
        out.put("operationDeadline",deadline.toMap());
        out.put("roundDeadlineEpochMillis",roundEnd);
        return ImmutableValue.freezeStringMap(out);
    }

    static KaoKaoSession restore(Map<String,Object> snapshot) {
        if (!CODE.equals(snapshot.get("gameCode")) || number(snapshot.get("schemaVersion")) != 1)
            throw new IllegalArgumentException("unknown kaokao snapshot");
        var session = new KaoKaoSession(new RoomCreationContext(id(snapshot.get("roomId")),id(snapshot.get("ownerId")),map(snapshot.get("rules"))));
        session.seats.clear();
        map(snapshot.get("players")).forEach((k,v) -> session.seats.put(number(k),id(v)));
        ((List<?>)snapshot.get("ready")).forEach(s -> session.ready.add(number(s)));
        session.dissolved = Boolean.TRUE.equals(snapshot.get("dissolved"));
        session.dissolveReason = String.valueOf(snapshot.getOrDefault("dissolveReason",""));
        if (snapshot.get("dissolveVote") instanceof Map<?,?> value) session.vote = DissolveVoteState.from(map(value));
        session.version = id(snapshot.get("stateVersion"));
        session.deadline = OperationDeadline.from(snapshot.get("operationDeadline"));
        session.roundEnd = id(snapshot.get("roundDeadlineEpochMillis"));
        session.banker = number(snapshot.get("banker"));
        session.deck = ((List<?>)snapshot.get("deck")).stream().map(KaoKaoSession::number).toList();
        if (!session.deck.isEmpty()) {
            if (!session.deck.stream().sorted().toList().equals(session.rules.deck.stream().sorted().toList()))
                throw new IllegalArgumentException("deck mismatch");
            session.round = new KKRound(session.rules,session.deck,session.banker);
        }
        for (Object raw : (List<?>)snapshot.get("moves")) {
            var move = map(raw);
            if ("roundExpired".equals(move.get("action"))) session.round.finished = true;
            else session.round.act(move.get("seat").toString(),move.get("action").toString(),number(move.get("cardId")));
            session.moves.add(Map.copyOf(move));
        }
        for (Object raw : (List<?>)snapshot.get("scores")) {
            Map<Long,Long> result = new TreeMap<>();
            map(raw).forEach((k,v) -> result.put(id(k),id(v)));
            session.scores.add(Map.copyOf(result));
        }
        if (session.roundNo() != number(snapshot.get("roundNo")) || !session.invariantViolations().isEmpty())
            throw new IllegalArgumentException("invalid kaokao snapshot");
        return session;
    }

    static StatePayload replay(StatePayload base,List<Object> ordered) {
        var session = restore(base.asMap());
        for (var raw : ordered) {
            var event = map(raw);
            long next = id(event.get("version"));
            if (next != session.version + 1) throw new IllegalArgumentException("kaokao replay gap");
            var after = restore(map(event.get("after")));
            if (after.version != next || after.context.roomId() != session.context.roomId())
                throw new IllegalArgumentException("kaokao replay identity");
            session = after;
        }
        return StatePayload.copyOf(session.authoritativeState());
    }

    @Override public synchronized long stateVersion() { return version; }
    @Override public synchronized OperationDeadline operationDeadline() { return deadline; }
    @Override public synchronized int scoredRoundForPersistence() { return round != null && round.finished ? scores.size() : 0; }
    private boolean closed() { return dissolved || scores.size() == rounds; }
    // Immediate lifecycle removal is reserved for dissolution. The durable final
    // settlement owns its display window and the subsequent normal Hall closure.
    @Override public synchronized boolean isTerminal() { return dissolved; }
    @Override public synchronized String terminalReason() { return dissolved ? dissolveReason : ""; }

    private void schedule(Instant now) {
        if (round.finished) {
            deadline = OperationDeadline.none();
            return;
        }
        int seat = round.currentSeat();
        var options = round.choices(String.valueOf(seat));
        boolean forced = options.containsKey("touch") || options.containsKey("open")
            || (options.containsKey("steal") && !options.containsKey("pass"));
        long due = now.toEpochMilli() + (forced ? 700L : rules.seconds(52)*1000L);
        // The match limit and forced draws are independent of player trusteeship.
        if (!forced && context.immutableRules().get("_timeoutTrusteeV1") instanceof Number flag
                && flag.intValue() < 0) due = roundEnd;
        deadline = new OperationDeadline("kaokao-" + context.roomId() + "-" + version,seat,
            Instant.ofEpochMilli(Math.min(roundEnd,due)));
    }

    private void apply(int seat,String action,int sid,Instant now) {
        if ("roundExpired".equals(action)) {
            if (now.toEpochMilli() < roundEnd) throw new IllegalArgumentException("early round timeout");
            round.finished = true;
        } else round.act(String.valueOf(seat),action,sid);
        moves.add(Map.of("seat",seat,"action",action,"cardId",sid));
        if (round.finished) {
            scores.add(delta());
            vote = null;
            dissolveReason = "";
        }
        version++;
        schedule(now);
    }

    @Override public synchronized boolean tickLifecycle(Instant now) {
        if (closed()) return false;
        if (vote != null && vote.decision(now) == DissolveDecision.EXPIRED_APPROVED) {
            closeByVote("VOTE_TIMEOUT_APPROVED");
            version++;
            return true;
        }
        if (!deadline.open() || now.isBefore(deadline.deadline())) return false;
        int seat = deadline.seatId();
        var options = round.choices(String.valueOf(seat));
        if (now.toEpochMilli() >= roundEnd) apply(seat,"roundExpired",0,now);
        else if (options.containsKey("play")) {
            // XQP prioritises the drawn card. GuZhui may instead require its only legal complement.
            var role = round.room.getRoleIndex(seat);
            var candidates = new LinkedHashSet<Integer>();
            if (!role.touchs.isEmpty()) candidates.add(role.touchs.getFirst().getId());
            candidates.addAll(options.get("play"));
            for (int card : candidates) {
                try { apply(seat,"play",card,now); return true; }
                catch (IllegalArgumentException failure) {
                    if (!"KK_PLAYCARD_ERROR".equals(failure.getMessage())) throw failure;
                }
            }
            throw new IllegalStateException("no legal kaokao timeout discard");
        } else {
            String action = List.of("touch","open","pass","steal","hu").stream().filter(options::containsKey)
                .findFirst().orElseThrow();
            apply(seat,action,0,now);
        }
        return true;
    }
    @Override public OperationDeadlineArbiter deadlineArbiter() { return arbiter; }
    @Override public int settlementScoreScale() { return 100; }
    @Override public synchronized SettlementPayload settlement(int n,String version) {
        if (!VERSION.equals(version) || n < 1 || n > scores.size()) throw new IllegalArgumentException("no kaokao result");
        return new SettlementPayload(context.roomId(),n,version,scores.get(n-1));
    }
    @Override public synchronized List<String> invariantViolations() {
        var errors = new ArrayList<String>();
        if (!Objects.equals(seats.get(0),context.ownerId()) || !seats.keySet().containsAll(ready)
            || seats.keySet().stream().anyMatch(s -> s < 0 || s >= rules.players)
            || new HashSet<>(seats.values()).size() != seats.size()) errors.add("KK_SEATS");
        if (version < 0 || roundNo() < 0 || roundNo() > rounds || (round == null && (banker != -1 || !scores.isEmpty()))
            || round != null && (ready.size() != rules.players || banker < 0 || banker >= rules.players)) errors.add("KK_PHASE");
        if (vote != null && !vote.eligiblePlayerIds().equals(Set.copyOf(seats.values()))) errors.add("KK_VOTE");
        if (deadline.open() != (!dissolved && round != null && !round.finished)
            || deadline.open() && (deadline.seatId() != round.currentSeat() || deadline.deadline().toEpochMilli() > roundEnd))
            errors.add("KK_DEADLINE");
        for (var result : scores) if (!result.keySet().equals(new HashSet<>(seats.values()))
            || result.values().stream().mapToLong(Long::longValue).sum() != 0) errors.add("KK_SCORE");
        if (round != null && round.finished && (scores.isEmpty() || !scores.getLast().equals(delta()))) errors.add("KK_RESULT");
        return List.copyOf(errors);
    }

    @Override public Optional<AutomaticNextRoundAuthority> automaticNextRound() {
        return Optional.of(AutomaticNextRoundAuthority.register(this::offer,this::advance));
    }
    private synchronized Optional<AutomaticNextRoundAuthority.SettledRound> offer(Instant now) {
        if (dissolved || round == null || !round.finished || scores.size() >= rounds) return Optional.empty();
        return Optional.of(new AutomaticNextRoundAuthority.SettledRound(scores.size(),seats,true));
    }
    private synchronized Optional<AutomaticNextRoundAuthority.Advance> advance(AutomaticNextRoundAuthority.SettledRound result,Instant now) {
        if (offer(now).filter(result::equals).isEmpty()) return Optional.empty();
        deal(round.winner >= 0 ? round.winner : round.room.getOperateIndex(),now);
        var replay = new AutomaticNextRoundAuthority.ReplayFrame(roundNo()-1,"replay.kaokao.deal",
            AutomaticNextRoundAuthority.ReplayView.CARD_TABLE_PRIVATE);
        return Optional.of(new AutomaticNextRoundAuthority.Advance(roundNo(),seats,false,replay));
    }
}
