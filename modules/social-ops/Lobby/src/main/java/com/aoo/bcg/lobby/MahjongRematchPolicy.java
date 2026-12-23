package com.aoo.bcg.lobby;

import com.aoo.bcg.gamespi.GameIdentityPolicy;
import com.aoo.bcg.hall.http.HallError;

import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Pure Hall policy. A future endpoint must load authoritative evidence and commit these decisions under a durable lock. */
final class MahjongRematchPolicy {
    static final Duration RESERVATION_WINDOW = Duration.ofSeconds(30);

    record Origin(LobbyRoomCreateSaga.Scope scope, long unionId) {
        Origin {
            Objects.requireNonNull(scope);
            if (unionId < 0 || (!scope.club() && unionId != 0)) throw new IllegalArgumentException("invalid rematch origin");
        }
    }

    record Viewer(long accountId, String accountSessionId) {
        Viewer {
            if (accountId <= 0 || accountSessionId == null || accountSessionId.isBlank())
                throw new IllegalArgumentException("invalid settlement viewer");
        }
    }

    enum TerminalKind { SETTLED_MATCH, AUTHORIZED_DISSOLVE }

    record Source(LobbyRoomCreateSaga.Command confirmedCreate, Origin persistedOrigin,
                  Map<String, Object> fencedSnapshot, int committedRound,
                  Map<Long, Viewer> settlementViewers, long lifecycleEpoch, TerminalKind terminalKind) {
        Source(LobbyRoomCreateSaga.Command create, Origin origin, Map<String, Object> snapshot, int round,
               Map<Long, Viewer> viewers, long epoch) {
            this(create, origin, snapshot, round, viewers, epoch, TerminalKind.SETTLED_MATCH);
        }

        Source withViewers(Map<Long, Viewer> viewers) {
            return new Source(confirmedCreate, persistedOrigin, fencedSnapshot, committedRound,
                    Map.copyOf(viewers), lifecycleEpoch, terminalKind);
        }
    }

    record Plan(long sourceRoomId, long actorAccountId, String actorSessionId, String operationKey, Origin origin,
                LobbyRoomCreateSaga.RuleRevision revision, Map<String, Object> lockedRules,
                LobbyRoomCreateSaga.CreationOrigin creationOrigin, Set<Viewer> reservedFor) {}

    /**
     * The confirmed create, terminal snapshot, confirmed completion evidence and origin must
     * all belong to the same room. No client-supplied rules are accepted.
     */
    static Plan plan(Source source, Viewer actor, Origin currentOrigin,
                     LobbyRoomCreateSaga.RuleRevision currentRevision, boolean createAuthorized) {
        Objects.requireNonNull(source);
        Objects.requireNonNull(actor);
        var command = Objects.requireNonNull(source.confirmedCreate());
        var identity = GameIdentityPolicy.currentByCode("mahjong1000").orElseThrow();
        if (command.gameId() != identity.gameId() || !identity.playVersion().equals(command.playVersion())
                || !command.normalizedRules() || command.roomId() <= 0 || source.lifecycleEpoch() <= 0
                || command.rules().isEmpty() || source.persistedOrigin() == null
                || !command.scope().equals(source.persistedOrigin().scope())
                || command.ruleRevision() == null || command.jointDebugging()) {
            throw HallError.conflict("HALL_REMATCH_SOURCE_UNAVAILABLE", "原房间规则或来源不可复用");
        }
        if (!source.persistedOrigin().equals(currentOrigin) || !command.ruleRevision().equals(currentRevision)) {
            throw HallError.conflict("HALL_REMATCH_SOURCE_CHANGED", "原房间所属亲友圈、联盟或规则已变更");
        }
        if (!createAuthorized) throw new HallError(403, "HALL_REMATCH_CREATE_DENIED", "当前无权按原房间配置再开");
        Set<Long> seats = verifiedTerminalAccounts(source);
        var viewers = Objects.requireNonNull(source.settlementViewers());
        if (!seats.contains(actor.accountId()) || !actor.equals(viewers.get(actor.accountId()))) {
            throw new HallError(403, "HALL_REMATCH_PARTICIPANT_REQUIRED", "当前账号不在原桌结算中");
        }
        Set<Viewer> reservations = new LinkedHashSet<>();
        for (var entry : viewers.entrySet()) {
            Viewer viewer = entry.getValue();
            if (viewer != null && entry.getKey() != null && entry.getKey() == viewer.accountId()
                    && viewer.accountId() != actor.accountId() && seats.contains(viewer.accountId())) reservations.add(viewer);
        }
        // Claim this key BEFORE issuing billing/create; it is independent of
        // actor and client clicks, and names exactly one terminal lifecycle.
        return new Plan(command.roomId(), actor.accountId(), actor.accountSessionId(),
                "mahjong-rematch:" + command.roomId() + ':' + source.lifecycleEpoch(),
                source.persistedOrigin(), command.ruleRevision(), command.rules(), command.creationOrigin(), Set.copyOf(reservations));
    }

    static Set<Long> verifiedTerminalAccounts(Source source) {
        var identity = GameIdentityPolicy.currentByCode("mahjong1000").orElseThrow();
        var command = source.confirmedCreate();
        var snapshot = Objects.requireNonNull(source.fencedSnapshot());
        int round = source.committedRound();
        if (!identity.gameCode().equals(snapshot.get("gameCode"))
                || positive(snapshot.get("gameId")) != identity.gameId()
                || positive(snapshot.get("roomId")) != command.roomId()
                || !sameRoomRules(command.rules(),snapshot.get("createRules"))) throw notTerminal();
        if (source.terminalKind() == TerminalKind.AUTHORIZED_DISSOLVE) {
            if (dissolvedCompletedRounds(command, snapshot) != round || round < 0) throw notTerminal();
        } else if (source.terminalKind() != TerminalKind.SETTLED_MATCH
                || !Boolean.TRUE.equals(snapshot.get("roomFinished"))
                || !Boolean.TRUE.equals(snapshot.get("roundScored"))
                || !"FINISHED".equals(snapshot.get("roomState"))
                || round <= 0 || positive(snapshot.get("roundNo")) != round
                || positive(snapshot.get("completedRounds")) != round || positive(snapshot.get("totalRounds")) != round) {
            throw notTerminal();
        }
        return seatedAccounts(snapshot.get("players"));
    }

    /**
     * The authoritative reference engine persists its dissolve result inside mahjongAuthority.
     * The wrapper still says WAITING, PLAYING, or SETTLING: that is the interrupted round, not a finished match.
     * The caller separately verifies Hall closure and the REMOVED route under the exact snapshot fence.
     */
    static int dissolvedCompletedRounds(LobbyRoomCreateSaga.Command command, Map<String, Object> snapshot) {
        if (!(snapshot.get("mahjongAuthority") instanceof Map<?, ?> nativeState)
                || !Boolean.TRUE.equals(nativeState.get("referenceTerminal"))
                || positive(nativeState.get("roomId")) != command.roomId()
                || !command.playVersion().equals(nativeState.get("playVersion"))
                || positive(nativeState.get("ownerId")) != command.accountId()
                || !Objects.equals(nativeState.get("players"), snapshot.get("players"))
                || !Boolean.FALSE.equals(snapshot.get("roomFinished"))) return -1;
        int round = roundNumber(snapshot.get("roundNo"));
        int completed = roundNumber(snapshot.get("completedRounds"));
        int total = roundNumber(snapshot.get("totalRounds"));
        if (round < 0 || completed < 0 || total <= completed || round > total
                || roundNumber(nativeState.get("roundNo")) != round
                || !(snapshot.get(com.aoo.bcg.gamespi.MahjongIdentity.MATCH_SETTLEMENT) instanceof Map<?, ?> match)
                || roundNumber(match.get("totalRounds")) != total
                || !(match.get("rounds") instanceof Map<?, ?> rounds) || rounds.size() != completed) return -1;
        for (int i = 1; i <= completed; i++) {
            if (!(rounds.get(String.valueOf(i)) instanceof Map<?, ?> recorded)
                    || positive(recorded.get("roomId")) != command.roomId()
                    || roundNumber(recorded.get("roundNo")) != i) return -1;
        }
        return switch (Objects.toString(nativeState.get("referenceTerminalReason"), "")) {
            case "OWNER_DISSOLVED" -> !command.scope().club() && !nativeState.containsKey("playerOwnerId") && round == 0 && completed == 0 && "LOBBY".equals(snapshot.get("phase"))
                    && "WAITING".equals(snapshot.get("roomState")) && "WAITING".equals(nativeState.get("state"))
                    && Boolean.FALSE.equals(snapshot.get("roundScored")) ? 0 : -1;
            case "VOTE_APPROVED", "VOTE_TIMEOUT_APPROVED" -> {
                boolean interrupted = round == completed + 1 && "PLAYING".equals(snapshot.get("phase"))
                        && "PLAYING".equals(snapshot.get("roomState")) && Boolean.FALSE.equals(snapshot.get("roundScored"));
                boolean betweenRounds = completed > 0 && round == completed && "SETTLED".equals(snapshot.get("phase"))
                        && "SETTLING".equals(snapshot.get("roomState")) && Boolean.TRUE.equals(snapshot.get("roundScored"));
                yield interrupted || betweenRounds ? completed : -1;
            }
            default -> -1; // OWNER_LEFT, expiry/compensation, rejection and ordinary leave are not an authorized dissolve.
        };
    }

    private static int roundNumber(Object raw) {
        if (!(raw instanceof Integer || raw instanceof Long)) return -1;
        long value = ((Number) raw).longValue();
        return value < 0 || value > Integer.MAX_VALUE ? -1 : (int) value;
    }

    private static HallError notTerminal() {
        return HallError.conflict("HALL_REMATCH_NOT_SETTLED", "原房间尚无可核实的最终结算或解散结果");
    }

    private static boolean sameRoomRules(Map<String,Object> immutable,Object projection) {
        if(!(projection instanceof Map<?,?> runtime))return false;
        // CatalogMahjongFamilySession.validated adds a provider schema checksum and an absent seed's
        // fixed zero. Neither may change an authority-pinned option or authorize a different rule.
        if (!RoomCreateConfirmedEvidence.sameRuleValues(immutable,runtime)) return false;
        for(var entry:runtime.entrySet()){
            if(immutable.containsKey(entry.getKey()))continue;
            if("configSchemaHash".equals(entry.getKey()) && entry.getValue() instanceof String hash
                    && hash.matches("[0-9a-f]{64}"))continue;
            if("shuffleSeed".equals(entry.getKey()) && (Integer.valueOf(0).equals(entry.getValue())
                    || Long.valueOf(0).equals(entry.getValue())))continue;
            return false;
        }
        return true;
    }

    /** Only call after the new table's saga commits, never at press or charge reservation. */
    static Reservation reserve(Viewer viewer, long sourceRoomId, long targetRoomId, Instant openedAt) {
        if (sourceRoomId <= 0 || targetRoomId <= 0 || targetRoomId == sourceRoomId)
            throw new IllegalArgumentException("invalid rematch room pair");
        return new Reservation(viewer, sourceRoomId, targetRoomId, openedAt.plus(RESERVATION_WINDOW), Status.RESERVED);
    }

    enum Status { RESERVED, JOINING, JOINED, EXPIRED }
    record Reservation(Viewer viewer, long sourceRoomId, long targetRoomId, Instant expiresAt, Status status) {
        Reservation beginJoin(Viewer actor, Instant now) {
            if (!viewer.equals(actor)) throw new HallError(403, "HALL_REMATCH_RESERVATION_DENIED", "不能接受其他玩家的预留座位");
            if (status == Status.JOINING || status == Status.JOINED) return this;
            if (status == Status.EXPIRED || !now.isBefore(expiresAt))
                throw HallError.conflict("HALL_REMATCH_RESERVATION_EXPIRED", "你已退出房间");
            return with(Status.JOINING);
        }

        Reservation resolveJoin(Viewer actor, long authoritativeTargetRoom, boolean admitted, Instant now) {
            if (!viewer.equals(actor) || authoritativeTargetRoom != targetRoomId || status != Status.JOINING)
                throw HallError.conflict("HALL_REMATCH_JOIN_MISMATCH", "续开房间的入席证明不匹配");
            return with(admitted ? Status.JOINED : now.isBefore(expiresAt) ? Status.RESERVED : Status.EXPIRED);
        }

        // A committed or still-uncertain join is never processed as an idle expiry.
        Reservation expire(Instant now) {
            return status == Status.RESERVED && !now.isBefore(expiresAt) ? with(Status.EXPIRED) : this;
        }

        private Reservation with(Status next) { return new Reservation(viewer, sourceRoomId, targetRoomId, expiresAt, next); }
    }

    private static Set<Long> seatedAccounts(Object raw) {
        if (!(raw instanceof Map<?, ?> players) || players.isEmpty() || players.size() > 4) return Set.of();
        Set<String> seats = new HashSet<>();
        Set<Long> accounts = new HashSet<>();
        for (var entry : players.entrySet()) {
            String seat = Objects.toString(entry.getKey(), "");
            long player = positive(entry.getValue());
            if (!seat.matches("[0-3]") || !seats.add(seat) || player <= 0 || !accounts.add(player)) return Set.of();
        }
        return accounts;
    }

    private static long positive(Object raw) {
        if (!(raw instanceof Integer || raw instanceof Long)) return 0;
        return Math.max(((Number) raw).longValue(), 0);
    }
}
