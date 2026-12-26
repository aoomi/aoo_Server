package com.aoo.bcg.bootstrap;

import com.aoo.bcg.club.ClubMatchSettlementService;
import com.aoo.bcg.common.idempotency.IdempotencyKey;
import com.aoo.bcg.config.RoomRuntimeIdentityStore;
import com.aoo.bcg.common.idempotency.JdbcIdempotencyStore;
import com.aoo.bcg.common.recovery.CanonicalRoomSnapshotMetadataProducer;
import com.aoo.bcg.common.recovery.CanonicalRoomSnapshotMetadataSource;
import com.aoo.bcg.common.recovery.JdbcRoomSnapshotStore;
import com.aoo.bcg.common.recovery.RoomSnapshot;
import com.aoo.bcg.common.recovery.RoomSnapshotMetadata;
import com.aoo.bcg.gamespi.MahjongIdentity;
import com.aoo.bcg.gamespi.GameCommandCommitter;
import com.aoo.bcg.gamespi.GameCommandRequest;
import com.aoo.bcg.gamespi.GameCommandResult;
import com.aoo.bcg.gamespi.GameRoomHandle;
import com.aoo.bcg.gamespi.RoomRuntimeIdentity;
import com.aoo.bcg.gamespi.RoomSnapshotMetadataSource;
import com.aoo.bcg.common.settlement.SettlementResult;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.LinkedHashMap;
import java.util.List;

/** Atomically persists the authoritative room snapshot and the command result. */
final class JdbcGatewayGameCommandCommitter implements GameCommandCommitter {
    private final DataSource dataSource;
    private final JdbcRoomBillingLifecyclePort billingLifecycle;
    private final JdbcCarryParticipationPort carryPort;
    private final ObjectMapper json;
    private final Clock clock;
    private final Duration retention;
    private final JdbcIdempotencyStore<GameCommandResult> results;
    private final JdbcRoomSnapshotStore snapshots;
    private final DurableGameSettlementService settlements;
    private final NextRoundReadinessStore nextRoundReadiness;
    private final ClubMatchSettlementService clubMatches;
    private final AllianceRoundScore allianceRoundScore;
    private final core.replay.ReplayCodeRepository replayCodeRepository;
    private final CanonicalRoomSnapshotMetadataProducer metadataProducer =
            new CanonicalRoomSnapshotMetadataProducer();
    private volatile Runnable settlementWakeup = () -> { };

    JdbcGatewayGameCommandCommitter(DataSource dataSource, ObjectMapper json, Clock clock,
                                    Duration retention, DurableGameSettlementService settlements) {
        this.dataSource = Objects.requireNonNull(dataSource);
        this.billingLifecycle = new JdbcRoomBillingLifecyclePort(dataSource,()->{throw new IllegalStateException("snapshot cannot allocate billing IDs");},clock);
        this.json = Objects.requireNonNull(json);
        this.carryPort = new JdbcCarryParticipationPort(dataSource,json,clock);
        this.clock = Objects.requireNonNull(clock);
        this.retention = Objects.requireNonNull(retention);
        this.settlements = Objects.requireNonNull(settlements);
        this.nextRoundReadiness = new NextRoundReadinessStore(json);
        this.clubMatches = new ClubMatchSettlementService(dataSource, json, clock);
        this.allianceRoundScore=new AllianceRoundScore(settlements,new com.aoo.bcg.club.JdbcClubService(dataSource,json,clock));
        this.replayCodeRepository = new core.replay.JdbcReplayCodeRepository(dataSource);
        if (retention.isZero() || retention.isNegative()) {
            throw new IllegalArgumentException("command retention must be positive");
        }
        this.results = new JdbcIdempotencyStore<>(dataSource, json, GameCommandResult.class, clock);
        this.snapshots = new JdbcRoomSnapshotStore(dataSource, json);
    }

    JdbcCarryParticipationPort carryPort(){return carryPort;}

    @Override
    public void commit(GameRoomHandle room, GameCommandRequest request, GameCommandResult result) {
        commitResult(room, request, result);
    }

    @Override
    public GameCommandResult commitResult(GameRoomHandle room, GameCommandRequest request,
                                          GameCommandResult result) {
        return commitResult(room, request, result, null);
    }

    /** The exact expected identity is advanced with the snapshot and response in one transaction. */
    GameCommandResult commitResult(GameRoomHandle room, GameCommandRequest request,
                                   GameCommandResult result, RoomRuntimeIdentity expectedIdentity) {
        return commitResult(room,request,result,expectedIdentity,null);
    }

    GameCommandResult commitResult(GameRoomHandle room,GameCommandRequest request,
            GameCommandResult result,RoomRuntimeIdentity expectedIdentity,Long nativeSeatActor) {
        Objects.requireNonNull(room);
        Objects.requireNonNull(request);
        Objects.requireNonNull(result);
        requireMatchingRoom(room, request);
        IdempotencyKey key = key(request);
        var authority = room.requireAuthoritativeSession();
        long stateVersion = authority.stateVersion();
        Map<String, Object> state = authority.authoritativeState();
        boolean ordinaryPdk = publishedPdk(room);
        int ordinaryScoredRound = ordinaryPdk ? completedRound(room,state) : 0;
        SettlementResult previousContractSettlement = ordinaryPdk ? null : pendingSettlement(room,state);
        boolean replayMutation = replayMutation(request) && !request.isEphemeralRoomChat();
        GameCommandResult durableResult = result;
        boolean settlementQueued = false;
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                var billingBound = billingLifecycle.requireRoom(connection,room.roomId());
                if(nativeSeatActor!=null) {
                    try { com.aoo.bcg.lobby.AllianceRoomEntryScore.requireNativeSeat(connection,room.roomId(),nativeSeatActor); }
                    catch(com.aoo.bcg.hall.http.HallError denied) {
                        throw new com.aoo.bcg.gateway.RoomAuthorityBusinessError(denied.status(),denied.code(),denied.getMessage());
                    }
                }
                if (room.gameId() == 2999 && billingBound.intent().operation().context()
                        == com.aoo.bcg.billing.RoomChargeOperation.Context.CLUB) {
                    new com.aoo.bcg.club.CxCarryApprovals(dataSource,json,clock)
                            .consume(connection,billingBound.subject().sourceClubId(),request);
                }
                var carryBatch=carryPort.stage(connection,room,request,billingBound);
                state=authority.authoritativeState();
                if (expectedIdentity != null) {
                    if (stateVersion != Math.addExact(expectedIdentity.stateVersion(), 1L)
                            || room.runtimeIdentity() == null
                            || room.runtimeIdentity().stateVersion() != stateVersion) {
                        throw new IllegalStateException("ROOM_RUNTIME_STATE_VERSION_CONFLICT");
                    }
                    new RoomRuntimeIdentityStore(dataSource).compareAndSet(
                            connection, room.roomId(), expectedIdentity, room.runtimeIdentity());
                }
                Metadata metadata = metadata(connection, room, true, stateVersion);
                lockProcessingResult(connection, key);
                markFirstRoundStarted(connection,room.roomId(),state);
                markBusinessActivity(connection,room.roomId(),request);
                // In ordinary regions read the prior committed hand first. A repeated save
                // can come from a leaving player; do not recompute scores from a changed roster.
                SettlementResult pendingSettlement = ordinaryScoredRound>0
                        && isNewOrdinaryPdkRound(connection,room,expectedIdentity,ordinaryScoredRound)
                        ? settlements.prepare(room,ordinaryScoredRound) : previousContractSettlement;
                upsertSnapshot(connection, room, metadata, stateVersion, withAutomaticReadiness(
                        connection, room, expectedIdentity, state,pendingSettlement==null?0:pendingSettlement.roundNo()));
                billingLifecycle.requireCommitted(connection,billingBound,room.runtimeIdentity());
                CxCycleHistory.append(connection,json,state);
                recordReplay(connection, room, request, result, metadata, stateVersion, state);
                if (pendingSettlement != null) {
                    enqueueSettlement(connection,room,pendingSettlement,isUnionBilling(billingBound));
                    settlementQueued = true;
                } else if(isUnionBilling(billingBound)) allianceRoundScore.persistNativeIfEnabled(connection,room);
                if (pendingSettlement != null && replayMutation) {
                    // The replay manifest and code mapping share this transaction. Therefore a
                    // FINISHED response can never become visible without its exact round code.
                    var mapping = new core.replay.ReplayCodeService(
                            new TransactionReplayCodeRepository(connection))
                            .allocate(pendingSettlement.roomId(), pendingSettlement.roundNo()-1);
                    durableResult = withReplayCode(result, mapping, pendingSettlement.roundNo());
                }
                var identity = metadata.runtimeIdentity();
                if(expectedIdentity!=null&&stageTerminalClubFee(connection,room,state,isUnionBilling(billingBound)))
                    settlementQueued=true;
                durableResult = durableResult.withCommittedBinding(new com.aoo.bcg.gamespi.CommittedCommandBinding(
                        2,key.userId(),key.operation(),key.roomId(),key.roundNo(),key.requestId(),
                        identity.roomInstanceId(),identity.lifecycleEpoch(),identity.fencingToken(),identity.stateVersion()));
                completeResult(connection, key, durableResult);
                carryPort.finalizeStored(connection,room,carryBatch,null);
                com.aoo.bcg.lobby.RoomOnboardingStore.committedNativeSeat(connection,json,request,state,clock.instant());
                connection.commit();
            } catch (Exception failure) {
                connection.rollback();
                throw failure;
            }
        } catch (Exception failure) {
            if (failure instanceof RuntimeException runtime) throw runtime;
            throw new IllegalStateException("cannot atomically commit room command", failure);
        }
        // The durable outbox row is part of the room transaction. Settlement projection and
        // club aggregation are deliberately awakened after commit and outside the play response
        // path; recovery remains authoritative if this process stops before the worker runs.
        if (settlementQueued) settlementWakeup.run();
        return durableResult;
    }

    record TerminalClubFee(String kind,int completed,int planned,Map<Long,Long> totals) { }

    // Input is the server-owned match state, never client/replay payloads. RoomLifecycleAuthority
    // marks real dissolutions; normal completion is the final fully-scored match round.
    static TerminalClubFee terminalClubFee(Map<String,Object> state,String terminalReason) {
        boolean dissolved=java.util.Set.of("VOTE_APPROVED","VOTE_TIMEOUT_APPROVED","OWNER_DISSOLVED").contains(terminalReason);
        boolean finished=Boolean.TRUE.equals(state.get("roomFinished"))&&Boolean.TRUE.equals(state.get("roundScored"));
        if(!dissolved&&!finished)return null;
        if(!(state.get("completedRounds") instanceof Number count))
            throw new IllegalStateException("terminal club completed rounds missing");

        if(!(state.get("totalRounds") instanceof Number limit)
                ||!(state.get("totalScore") instanceof Map<?,?> raw))throw new IllegalStateException("terminal club score proof missing");
        if(count.intValue()<0||count.intValue()>limit.intValue()
                ||(!dissolved&&finished&&count.intValue()!=limit.intValue()))
            throw new IllegalStateException("terminal club rounds conflict");
        var totals=new java.util.TreeMap<Long,Long>();
        for(var entry:raw.entrySet()) {
            long player=Long.parseLong(String.valueOf(entry.getKey()));
            if (!(entry.getValue() instanceof Number n)
                    ||totals.put(player,new java.math.BigDecimal(n.toString()).longValueExact())!=null)
                throw new IllegalStateException("terminal club score proof malformed");
        }
        return new TerminalClubFee(dissolved?"DISSOLVED":"FINISHED",count.intValue(),limit.intValue(),Map.copyOf(totals));
    }

    private boolean stageTerminalClubFee(Connection tx,GameRoomHandle room,Map<String,Object> state,boolean alliance)throws Exception {
        if(!clubMatches.terminalFeesEnabled()||!alliance||room.gameId()!=1000||!"mahjong1000-v1.0.0".equals(room.playVersion())
                ||!configuredMahjongRoom(room,state)) return false;
        var session=room.requireAuthoritativeSession();
        String reason=session instanceof com.aoo.bcg.gamespi.RoomLifecycleAuthority lifecycle&&lifecycle.isTerminal()
                ?lifecycle.terminalReason():"";
        if(!Boolean.TRUE.equals(state.get("roomFinished"))
                &&!java.util.Set.of("VOTE_APPROVED","VOTE_TIMEOUT_APPROVED","OWNER_DISSOLVED").contains(reason))return false;
        return clubMatches.stageTerminalFee(tx,room.roomId(),room.runtimeIdentity(),()->{
            var fee=terminalClubFee(state,reason);
            if(fee==null)return null;
            return new ClubMatchSettlementService.TerminalFeeInput(fee.kind(),fee.completed(),fee.planned(),
                    session.settlementScoreScale(),fee.totals());
        });
    }

    private static void requireMatchingRoom(GameRoomHandle room, GameCommandRequest request) {
        if (request.roomId() != room.roomId())
            throw new IllegalArgumentException("COMMAND_ROOM_SCOPE_CONFLICT");
    }

    void onSettlementQueued(Runnable wakeup) {
        settlementWakeup = Objects.requireNonNull(wakeup);
    }

    Map<String,Object> decorateReplayCode(Map<String,Object> perspective) {
        Object rawRound = perspective.get("roundNo");
        String phase = String.valueOf(perspective.getOrDefault("phase", ""));
        if (!(rawRound instanceof Number number) || number.intValue() <= 0
                || !java.util.Set.of("FINISHED","ROUND_SETTLEMENT","INTER_ROUND","SETTLED","DIRECT_WIN").contains(phase)) {
            return perspective;
        }
        int setId = number.intValue() - 1;
        long roomId = ((Number) perspective.get("roomId")).longValue();
        var mapping = replayCodeRepository.findByTarget(roomId,setId).orElse(null);
        if (mapping == null) return perspective;
        Map<String,Object> decorated = new LinkedHashMap<>(perspective);
        decorated.put("replayCode",mapping.code());
        decorated.put("replaySetId",mapping.setId());
        return Map.copyOf(decorated);
    }

    private static GameCommandResult withReplayCode(GameCommandResult result,
                                                     core.replay.ReplayCodeRepository.Mapping mapping,
                                                     int roundNo) {
        Map<String,Object> root = new LinkedHashMap<>(result.body().asMap());
        Object nested = root.get("payload");
        Map<String,Object> authority;
        if (nested instanceof com.aoo.bcg.gamespi.CommandPayload payload) {
            authority = new LinkedHashMap<>(payload.asMap());
            root.put("payload", authority);
        } else if (nested instanceof Map<?,?> map) {
            authority = new LinkedHashMap<>();
            map.forEach((key,value) -> authority.put(String.valueOf(key),value));
            root.put("payload", authority);
        } else {
            authority = root;
        }
        authority.put("replayCode", mapping.code());
        authority.put("replaySetId", mapping.setId());
        authority.put("roundNo", roundNo);
        return new GameCommandResult(result.msgId(), result.requestId(),
                com.aoo.bcg.gamespi.CommandPayload.copyOf(root), result.serverTimeEpochMillis(),
                result.operationDeadline(), result.committedBinding());
    }

    private void markFirstRoundStarted(Connection connection,long roomId,Map<String,Object> state)throws Exception{
        if(!firstRoundStarted(state))return;
        // Admission/seat changes are valid waiting-room activity and refresh
        // last_business_activity_at.  Using created_at here made every room older
        // than five minutes impossible to start even when players had just joined,
        // producing an endless ready/reconnect loop after the first deal.
        try(PreparedStatement statement=connection.prepareStatement("UPDATE aoo_room_authority_route SET first_round_started_at=COALESCE(first_round_started_at,CURRENT_TIMESTAMP(3)),updated_at=CURRENT_TIMESTAMP(3) WHERE room_id=? AND lifecycle_state='ACTIVE' AND (first_round_started_at IS NOT NULL OR last_business_activity_at>DATE_SUB(CURRENT_TIMESTAMP(3),INTERVAL 2 HOUR))")){
            statement.setLong(1,roomId);
            if(statement.executeUpdate()!=1)throw new SecurityException("房间已到期，首局开始未获得权威状态");
        }
    }

    private static boolean firstRoundStarted(Map<String,Object> state){
        for(String key:List.of("roundNo","setID","setId")){Object value=state.get(key);if(value instanceof Number number&&number.longValue()>0)return true;}
        if(Boolean.TRUE.equals(state.get("started")))return true;
        String phase=String.valueOf(state.getOrDefault("phase","")).strip().toUpperCase(java.util.Locale.ROOT);
        return List.of("PLAYING","IN_GAME","ROUND_PLAYING","DEALING").contains(phase);
    }

    private void markBusinessActivity(Connection connection,long roomId,GameCommandRequest request)throws Exception{
        if(!replayMutation(request))return;
        try(PreparedStatement statement=connection.prepareStatement("UPDATE aoo_room_authority_route SET last_business_activity_at=CURRENT_TIMESTAMP(3),updated_at=CURRENT_TIMESTAMP(3) WHERE room_id=? AND lifecycle_state='ACTIVE'")){
            statement.setLong(1,roomId);
            if(statement.executeUpdate()!=1)throw new SecurityException("房间业务活动时间更新失去权威状态");
        }
    }

    int recoverPendingSettlements(int limit) {
        int completed = 0;
        for (int index = 0; index < Math.max(1, Math.min(limit, 256)); index++) {
            try (Connection connection = dataSource.getConnection()) {
                connection.setAutoCommit(false);
                try (PreparedStatement select = connection.prepareStatement("SELECT business_id,result_payload FROM aoo_settlement_outbox WHERE status='PENDING' AND next_attempt_at<=CURRENT_TIMESTAMP(3) ORDER BY created_at LIMIT 1 FOR UPDATE SKIP LOCKED")) {
                    try (ResultSet row = select.executeQuery()) {
                        if (!row.next()) { connection.rollback(); break; }
                        String businessId = row.getString(1);
                        SettlementResult settlement = json.readValue(row.getString(2), SettlementResult.class);
                        try {
                            settlements.persist(settlement);
                            try (PreparedStatement delete = connection.prepareStatement("DELETE FROM aoo_settlement_outbox WHERE business_id=?")) {
                                delete.setString(1, businessId);delete.executeUpdate();
                            }
                            connection.commit();completed++;
                        } catch (RuntimeException failure) {
                            try (PreparedStatement update = connection.prepareStatement("UPDATE aoo_settlement_outbox SET attempts=attempts+1,last_error=?,next_attempt_at=DATE_ADD(CURRENT_TIMESTAMP(3),INTERVAL LEAST(60,POW(2,LEAST(attempts,5))) SECOND),updated_at=CURRENT_TIMESTAMP(3) WHERE business_id=?")) {
                                update.setString(1, safeError(failure));update.setString(2, businessId);update.executeUpdate();
                            }
                            connection.commit();
                        }
                    }
                } catch (Exception failure) { connection.rollback(); throw failure; }
            } catch (Exception failure) { throw new IllegalStateException("cannot recover settlement outbox", failure); }
        }
        return completed;
    }

    int recoverCompletedClubMatches(int limit) { return clubMatches.recoverCompletedMatches(limit); }

    @Override
    public Optional<GameCommandResult> findCommitted(GameRoomHandle room, GameCommandRequest request) {
        return results.find(key(request));
    }

    @Override
    public boolean persistsCommandResult() { return true; }

    /**
     * Stage one side of a waiting-table transfer on the caller's shared connection.
     * The caller holds both room locks in numeric order and the per-account operation
     * lock, validates Hall membership/policy, and commits both sides and the receipt.
     * This method must not publish a runtime handle or commit the caller's connection.
     */
    void stageWaitingTransferSnapshot(Connection connection, GameRoomHandle staged,
                                      RoomRuntimeIdentity prior) throws Exception {
        var next = staged.runtimeIdentity();
        var session = staged.requireAuthoritativeSession();
        if (connection.getAutoCommit() || prior == null || next == null || !next.sameGeneration(prior)
                || next.stateVersion() != Math.addExact(prior.stateVersion(), 1)
                || session.stateVersion() != next.stateVersion())
            throw new IllegalStateException("waiting transfer checkpoint conflict");
        var guardedRoom = billingLifecycle.requireRoom(connection, staged.roomId());
        new RoomRuntimeIdentityStore(dataSource).compareAndSet(connection, staged.roomId(), prior, next);
        var source = metadata(connection, staged, true, next.stateVersion());
        upsertSnapshot(connection, staged, source, next.stateVersion(),
                withAutomaticReadiness(connection, staged, prior, session.authoritativeState(), 0));
        billingLifecycle.requireCommitted(connection, guardedRoom, next);
    }

    // Lock the same create source that fences ordinary writes. Never mint another
    // receipt or replay gameplay, settlement, carry or automatic-ready side effects.
    String lockRecoverySource(Connection c, long roomId, String requestId, long ownerId,
                              int gameId, String version, RoomSnapshotMetadataSource source,
                              RoomRuntimeIdentity prior) throws SQLException {
        var bound = billingLifecycle.requireRoom(c, roomId);
        billingLifecycle.requireCreateSource(bound, requestId, ownerId, gameId, version);
        var pinned = bound.authority();
        if (bound.intent().operation().roomId() != roomId || pinned.releaseId() != source.releaseId()
                || pinned.indexGeneration() != source.indexGeneration()
                || !pinned.runtimeSourceHash().equals(source.sourceHash())
                || !pinned.classificationRegionCode().equals(source.regionCode())) {
            throw new SecurityException("ROOM_RECOVERY_CREATE_SOURCE_CONFLICT");
        }
        return billingLifecycle.nextRecoveryProof(c, bound, prior);
    }

    GameRoomHandle restoreGeneration(Connection c, long roomId, long ownerId,
            com.aoo.bcg.gamespi.GameProvider provider, RoomSnapshotMetadataSource source,
            RoomRuntimeIdentity prior, String nextProof, boolean startup) throws Exception {
        int game = provider.descriptor().gameId();
        String version = provider.descriptor().version();
        long fence = Math.addExact(prior.fencingToken(), 1);
        RoomRuntimeIdentity next = new RoomRuntimeIdentity(prior.roomInstanceId(),
                prior.lifecycleEpoch(), fence, prior.stateVersion());
        Map<String,Object> state;
        try (var q = c.prepareStatement("""
                SELECT s.state_payload, h.state
                FROM aoo_room_snapshot s
                JOIN aoo_hall_room h ON h.room_id=s.room_id AND h.game_id=s.game_id
                    AND h.play_version=s.play_version AND h.release_id=s.release_id
                WHERE s.room_id=? AND s.game_id=? AND s.play_version=? AND s.component_version=?
                  AND s.fencing_token=? AND s.state_version=? AND s.last_event_sequence=s.state_version
                  AND s.rule_content_hash=? AND s.component_content_hash=? AND s.card_codec_version=?
                  AND s.event_interpreter_version=? AND s.protocol_version=?
                  AND h.owner_account_id=? AND h.release_id=? AND h.index_generation=?
                FOR UPDATE
                """)) {
            q.setLong(1,roomId);q.setInt(2,game);q.setString(3,version);q.setString(4,version);
            q.setLong(5,prior.fencingToken());q.setLong(6,prior.stateVersion());
            q.setString(7,source.ruleContentHash());q.setString(8,source.componentContentHash());
            q.setString(9,source.cardCodecVersion());q.setString(10,source.eventInterpreterVersion());
            q.setString(11,source.protocolVersion());q.setLong(12,ownerId);
            q.setLong(13,source.releaseId());q.setLong(14,source.indexGeneration());
            try (var row = q.executeQuery()) {
                if (!row.next() || !("OPEN".equals(row.getString(2)) || "PLAYING".equals(row.getString(2))
                        || (!startup && "CREATING".equals(row.getString(2)))))
                    throw new SecurityException("ROOM_RECOVERY_SNAPSHOT_CONFLICT");
                state = new com.aoo.bcg.common.serialization.DomainJsonDecoder(json).decode(row.getString(1),
                        new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>() {},
                        com.aoo.bcg.common.serialization.DomainJsonDecoder::requireDocument);
            }
        }
        if (!Long.toString(prior.stateVersion()).equals(String.valueOf(state.get("stateVersion")))
                || !(state.get("stateVersion") instanceof Number)
                || state.containsKey("roomId") && !Long.toString(roomId).equals(String.valueOf(state.get("roomId")))
                || state.containsKey("ownerId") && !Long.toString(ownerId).equals(String.valueOf(state.get("ownerId")))
                || state.containsKey("gameId") && !Integer.toString(game).equals(String.valueOf(state.get("gameId")))
                || state.containsKey("playVersion") && !version.equals(state.get("playVersion")))
            throw new SecurityException("ROOM_RECOVERY_PAYLOAD_CONFLICT");
        var players = json.readTree(json.writeValueAsBytes(state.get("players")));
        var restored = provider.restoreAuthoritativeSession(state)
                .orElseThrow(() -> new IllegalStateException("ROOM_RECOVERY_PROVIDER_UNAVAILABLE"));
        HallRoomOwnership.bind(c,roomId,game,version,restored);
        if (restored.stateVersion() != next.stateVersion()
                || !players.equals(json.readTree(json.writeValueAsBytes(restored.authoritativeState().get("players")))))
            throw new SecurityException("ROOM_RECOVERY_RESTORE_CONFLICT");
        var room = new GameRoomHandle(roomId,game,version,restored,null,source,next);
        try (var cas = c.prepareStatement("""
                UPDATE aoo_room_runtime_identity_authority
                SET fencing_token=?,recovery_commit_proof=?,updated_at=CURRENT_TIMESTAMP(3)
                WHERE room_id=? AND room_instance_id=? AND lifecycle_epoch=? AND fencing_token=?
                  AND state_version=? AND lifecycle_state='ACTIVE'
                """)) {
            cas.setLong(1,fence);cas.setString(2,nextProof);cas.setLong(3,roomId);
            cas.setString(4,prior.roomInstanceId());cas.setLong(5,prior.lifecycleEpoch());
            cas.setLong(6,prior.fencingToken());cas.setLong(7,prior.stateVersion());
            if (cas.executeUpdate()!=1) throw new SecurityException("ROOM_RECOVERY_IDENTITY_CONFLICT");
        }
        try (var cas = c.prepareStatement("""
                UPDATE aoo_room_snapshot SET fencing_token=?
                WHERE room_id=? AND fencing_token=? AND state_version=? AND last_event_sequence=?
                """)) {
            cas.setLong(1,fence);cas.setLong(2,roomId);cas.setLong(3,prior.fencingToken());
            cas.setLong(4,prior.stateVersion());cas.setLong(5,prior.stateVersion());
            if (cas.executeUpdate()!=1) throw new SecurityException("ROOM_RECOVERY_SNAPSHOT_CAS_CONFLICT");
        }
        metadata(c, room, false, next.stateVersion()); // same frozen Hall + rule lock + runtime checks as gameplay
        return room;
    }

    Optional<RoomSnapshot> latest(long roomId) {
        return snapshots.latest(roomId);
    }

    String hallState(long roomId) {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT state FROM aoo_hall_room WHERE room_id=?")) {
            statement.setLong(1, roomId);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) throw new IllegalArgumentException("hall room missing");
                return result.getString(1);
            }
        } catch (Exception failure) {
            if (failure instanceof RuntimeException runtime) throw runtime;
            throw new IllegalStateException("cannot load hall room state", failure);
        }
    }

    void saveSnapshot(GameRoomHandle room,long fencingToken){saveSnapshot(room,fencingToken,false,null,0,null,false);}
    void saveCreateSnapshot(GameRoomHandle room,long fencingToken,String sourceRequestId,long creatorId){saveSnapshot(room,fencingToken,true,sourceRequestId,creatorId,null,false);}
    void saveCarrySnapshot(GameRoomHandle room,RoomRuntimeIdentity expected){saveSnapshot(room,room.runtimeIdentity().fencingToken(),false,null,0,expected,false);}

    // No-score transition: proof, UUID/fence-aware version advance, snapshot and private result in one transaction.
    void persistDepartedFirstReady(GameRoomHandle staged, RoomRuntimeIdentity prior,long account,int seat,
                                    DepartedFirstReady.Evidence evidence) {
        persistDepartedWaitingSeat(staged,prior,account,seat,account,seat,evidence,false);
    }

    void persistDepartedWaitingSeat(GameRoomHandle staged,RoomRuntimeIdentity prior,long account,int oldSeat,
                                    long claimant,int newSeat,DepartedFirstReady.Evidence evidence,boolean releasing) {
        var id=staged.runtimeIdentity();
        if(id==null||!id.sameGeneration(prior)||id.stateVersion()!=Math.addExact(prior.stateVersion(),1))
            throw new IllegalStateException("fresh seat version conflict");
        var key=new IdempotencyKey(Long.toString(account),releasing?DepartedFirstReady.RELEASE:DepartedFirstReady.OP,staged.roomId(),0,evidence.leaveRequest());
        try(var connection=dataSource.getConnection()){
            connection.setAutoCommit(false);
            try{
                var b=billingLifecycle.requireRoom(connection,staged.roomId());
                var recheck=DepartedFirstReady.find(connection,json,prior,staged.roomId(),account,oldSeat,claimant,newSeat,releasing);
                if(!evidence.equals(recheck))throw new IllegalStateException("fresh seat proof expired");
                try(var insert=connection.prepareStatement("""
                     INSERT INTO aoo_business_idempotency(request_id,request_hash,user_id,operation,room_id,round_no,
                          client_request_id,status,response_payload,created_at,expires_at)
                     VALUES(?,SHA2(?,256),?,?,?,?,?,'PROCESSING','{}',?,?)
                     """)){
                    insert.setString(1,key.storageKey());insert.setString(2,key.storageKey());insert.setString(3,key.userId());
                    insert.setString(4,key.operation());insert.setLong(5,key.roomId());insert.setInt(6,key.roundNo());
                    insert.setString(7,key.requestId());insert.setTimestamp(8,java.sql.Timestamp.from(clock.instant()));
                    insert.setTimestamp(9,java.sql.Timestamp.from(clock.instant().plus(retention)));insert.executeUpdate();
                }
                lockProcessingResult(connection,key);
                new RoomRuntimeIdentityStore(dataSource).compareAndSet(connection,staged.roomId(),prior,id);
                var m=metadata(connection,staged,true,id.stateVersion());
                upsertSnapshot(connection,staged,m,id.stateVersion(),withAutomaticReadiness(connection,staged,prior,
                        staged.requireAuthoritativeSession().authoritativeState(),0));
                billingLifecycle.requireCommitted(connection,b,id);
                var done=new GameCommandResult(key.operation(),key.requestId(),Map.of("accepted",true))
                    .withCommittedBinding(new com.aoo.bcg.gamespi.CommittedCommandBinding(2,key.userId(),key.operation(),
                      key.roomId(),key.roundNo(),key.requestId(),id.roomInstanceId(),id.lifecycleEpoch(),id.fencingToken(),id.stateVersion()));
                completeResult(connection,key,done);
                connection.commit();
            } catch(Exception failure){connection.rollback();throw failure;}
        } catch(Exception failure){throw new IllegalStateException("cannot commit fresh waiting seat",failure);}
    }

    void saveMahjongLifecycleSnapshot(GameRoomHandle room,RoomRuntimeIdentity expected) {
        RoomRuntimeIdentity next = room.runtimeIdentity();
        if (!configuredMahjongRoom(room,room.requireAuthoritativeSession().authoritativeState()) || next == null || expected == null || !next.sameGeneration(expected)
                || next.stateVersion() != Math.addExact(expected.stateVersion(), 1L)) {
            throw new IllegalStateException("CHENGDU_LIFECYCLE_SETTLEMENT_IDENTITY_CONFLICT");
        }
        saveSnapshot(room,next.fencingToken(),false,null,0,expected,true);
    }

    private void saveSnapshot(GameRoomHandle room, long fencingToken,boolean createReceipt,String sourceRequestId,
                              long creatorId,RoomRuntimeIdentity expectedIdentity,boolean mahjongLifecycle) {
        var authority = room.requireAuthoritativeSession();
        boolean settlementQueued = false;
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                var billingBound = billingLifecycle.requireRoom(connection,room.roomId());
                if(createReceipt)billingLifecycle.requireCreateSource(billingBound,sourceRequestId,creatorId,room.gameId(),room.playVersion());
                var carryBatch=carryPort.stage(connection,room,null);
                if(expectedIdentity!=null&&!expectedIdentity.equals(room.runtimeIdentity()))
                    new RoomRuntimeIdentityStore(dataSource).compareAndSet(connection,room.roomId(),expectedIdentity,room.runtimeIdentity());
                Metadata metadata = metadata(connection, room, false, authority.stateVersion());
                if (metadata.fencingToken() != fencingToken) {
                    throw new SecurityException("snapshot fencing token is stale");
                }
                Map<String,Object> state = authority.authoritativeState();
                int timeoutRound = mahjongLifecycle
                        ? newMahjongLifecycleRound(connection, room, expectedIdentity, state) : 0;
                if(expectedIdentity!=null&&authority instanceof com.aoo.bcg.poker.cx.CxSession cx
                    &&authority.stateVersion()>expectedIdentity.stateVersion()){
                    markFirstRoundStarted(connection,room.roomId(),state);
                    timeoutRound=cx.scoredRoundForPersistence();
                }
                if (!mahjongLifecycle && expectedIdentity != null && (publishedPdk(room)
                        || com.aoo.bcg.longcard.kaokao.JintangGameProvider.owns(room))) {
                    int scored = completedRound(room, state);
                    if (scored > 0 && isNewOrdinaryPdkRound(connection, room, expectedIdentity, scored))
                        timeoutRound = scored;
                }
                // A same-generation restore can rewrite the native snapshot without its server-only sidecar.
                RoomRuntimeIdentity readinessPrior = expectedIdentity == null && createReceipt
                        ? room.runtimeIdentity() : expectedIdentity;
                upsertSnapshot(connection, room, metadata, authority.stateVersion(), withAutomaticReadiness(
                        connection, room, readinessPrior, state,timeoutRound));
                if(createReceipt)billingLifecycle.snapshotCommitted(connection,billingBound,room.runtimeIdentity());
                else {
                    billingLifecycle.requireCommitted(connection,billingBound,room.runtimeIdentity());
                    CxCycleHistory.append(connection,json,state);
                    recordPokerLifecycleReplay(connection, room, metadata, authority.stateVersion(), state);
                }
                if (timeoutRound != 0) {
                    enqueueSettlement(connection,room,settlements.prepare(room, timeoutRound),isUnionBilling(billingBound));
                    if (mahjongLifecycle) {
                        recordMahjongLifecycleSettlement(connection, room, metadata, authority.stateVersion(), timeoutRound, state);
                    } else {
                        // The same fenced lifecycle save has already written private replay and manifest.
                        new core.replay.ReplayCodeService(new TransactionReplayCodeRepository(connection))
                                .allocate(room.roomId(), timeoutRound - 1);
                    }
                    settlementQueued = true;
                } else if(!createReceipt&&isUnionBilling(billingBound)) allianceRoundScore.persistNativeIfEnabled(connection,room);
                if(!createReceipt&&mahjongLifecycle&&expectedIdentity!=null
                        &&stageTerminalClubFee(connection,room,state,isUnionBilling(billingBound)))
                    settlementQueued=true;
                carryPort.finalizeStored(connection,room,carryBatch,"carry-system-"+room.roomId()+"-"+room.runtimeIdentity().stateVersion());
                connection.commit();
            } catch (Exception failure) {
                connection.rollback();
                throw failure;
            }
        } catch (Exception failure) {
            if (failure instanceof RuntimeException runtime) throw runtime;
            throw new IllegalStateException("cannot save authority snapshot", failure);
        }
        if (settlementQueued) settlementWakeup.run();
    }

    static Optional<com.aoo.bcg.gamespi.AutomaticNextRoundAuthority> automaticReadiness(GameRoomHandle room) {
        var session = room.requireAuthoritativeSession();
        if (session instanceof com.aoo.bcg.gamespi.RoomLifecycleAuthority lifecycle && lifecycle.isTerminal())
            return Optional.empty();
        return session.automaticNextRound().filter(capability -> capability.nativeSnapshotSettlement()
                || (session instanceof com.aoo.bcg.gamespi.RoomLifecycleAuthority
                    && !(session instanceof com.aoo.bcg.gamespi.CarryBillingEffectSource)));
    }

    private Map<String,Object> withAutomaticReadiness(Connection db, GameRoomHandle room,
            RoomRuntimeIdentity prior, Map<String,Object> state, int queuedRound) throws Exception {
        var clean = NextRoundReadinessStore.stripProviderMarkers(state);
        var runtime = automaticReadiness(room);
        Instant now = clock.instant();
        var offer = runtime.flatMap(value -> value.settledRoundForAutomaticReadiness(now));
        if (offer.isEmpty()) return clean;
        boolean nativeSnapshot = runtime.orElseThrow().nativeSnapshotSettlement();
        var settled = offer.orElseThrow();
        if (nativeSnapshot && runtime.orElseThrow().nativeSettledRound() != settled.number()) return clean;
        return nextRoundReadiness.preserveOrCapture(db, room, prior, clean, settled, queuedRound,
                nativeSnapshot, snapshot -> settlements.restoreBeforeSettlementForReadiness(room, snapshot)
                        .map(previous -> nativeSnapshot
                                ? previous.automaticNextRound().filter(value -> value.nativeSnapshotSettlement())
                                        .map(value -> value.nativeSettledRound() < settled.number()).orElse(false)
                                : completedRound(new GameRoomHandle(room.roomId(), room.gameId(),
                                        room.playVersion(), previous), snapshot) < settled.number())
                        .orElse(false));
    }

    record AutomaticReadinessResult(Optional<GameRoomHandle> advanced, Instant nextUsefulRead) {
        static AutomaticReadinessResult unchanged() {
            return new AutomaticReadinessResult(Optional.empty(), null);
        }
    }

    /** Sole post-settlement transaction: verify, advance, save private replay, then let the Gateway publish. */
    AutomaticReadinessResult commitAutomaticNextRound(GameRoomHandle room, int round, Instant now) {
        return commitAutomaticNextRound(room, round, now, ignored -> Map.of());
    }

    AutomaticReadinessResult commitAutomaticNextRound(GameRoomHandle room, int round, Instant now,
            java.util.function.Function<Map<Integer,Long>,Map<Integer,String>> liveConnections) {
        var capability = automaticReadiness(room);
        if (capability.isEmpty() || room.runtimeIdentity() == null) return AutomaticReadinessResult.unchanged();
        var runtime = capability.orElseThrow();
        var offer = runtime.settledRoundForAutomaticReadiness(now).filter(value -> value.number() == round);
        if (offer.isEmpty()) return AutomaticReadinessResult.unchanged();
        var settled = offer.orElseThrow();
        var prior = room.runtimeIdentity();
        boolean queued = false;
        GameRoomHandle advanced;
        try (var connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                var bound = billingLifecycle.requireRoom(connection, room.roomId());
                var locked = metadata(connection, room, true, prior.stateVersion());
                billingLifecycle.requireCommitted(connection, bound, prior);
                boolean nativeSnapshot = runtime.nativeSnapshotSettlement();
                Map<Integer,String> connected = nativeSnapshot ? liveConnections.apply(settled.originalSeats()) : Map.of();
                var decision = nextRoundReadiness.inspect(connection, room, settled, now, nativeSnapshot, connected,
                        runtime.settlementDisplayDuration());
                if (decision.armed()) {
                    connection.commit(); // Only the durable deadline; no native mutation.
                    return new AutomaticReadinessResult(Optional.empty(), decision.nextUsefulRead());
                }
                if (!decision.ready()) {
                    connection.rollback();
                    return new AutomaticReadinessResult(Optional.empty(), decision.nextUsefulRead());
                }
                if (nativeSnapshot && !connected.equals(liveConnections.apply(settled.originalSeats()))) {
                    connection.rollback();
                    return AutomaticReadinessResult.unchanged();
                }
                var session = room.requireAuthoritativeSession();
                if (session.stateVersion() != prior.stateVersion())
                    throw new IllegalStateException("AUTO_READY_UNEXPECTED_PREVIOUS_REVISION");
                var result = runtime.advanceAfterAutomaticReadiness(settled, now);
                if (result.isEmpty()) {
                    if (session.stateVersion() != prior.stateVersion())
                        throw new IllegalStateException("AUTO_READY_UNACKNOWLEDGED_MUTATION");
                    connection.rollback();
                    return AutomaticReadinessResult.unchanged();
                }
                var deal = result.orElseThrow();
                if (session.stateVersion() != Math.addExact(prior.stateVersion(), 1L)
                        || deal.nextRound() != Math.addExact(round, 1)
                        || !deal.seats().equals(settled.originalSeats()))
                    throw new IllegalStateException("AUTO_READY_IDENTITY_CONFLICT");
                var next = new RoomRuntimeIdentity(prior.roomInstanceId(), prior.lifecycleEpoch(),
                        prior.fencingToken(), session.stateVersion());
                advanced = new GameRoomHandle(room.roomId(), room.gameId(), room.playVersion(), session,
                        room.compatibilityOrigin(), room.snapshotMetadataSource(), next);
                new RoomRuntimeIdentityStore(dataSource).compareAndSet(connection, room.roomId(), prior, next);
                var nextMetadata = new Metadata(locked.fencingToken(), locked.releaseId(), locked.snapshotMetadata(), next);
                var carryBatch = carryPort.stage(connection, advanced, null);
                var state = session.authoritativeState();
                int newlyScored = completedRound(advanced, state);
                if (deal.replay().setId() != deal.nextRound() - 1
                        || newlyScored != (deal.scoredOnDeal() ? deal.nextRound() : 0))
                    throw new IllegalStateException("AUTO_READY_DIRECT_SCORE_CONFLICT");
                upsertSnapshot(connection, advanced, nextMetadata, next.stateVersion(),
                        withAutomaticReadiness(connection, advanced, prior, state, newlyScored));
                var replay = deal.replay();
                persistReplayPerspectives(connection, advanced, nextMetadata, replay.setId(),
                        next.stateVersion(), replay.messageId(), deal.seats(),
                        replay.view() == com.aoo.bcg.gamespi.AutomaticNextRoundAuthority.ReplayView.CARD_TABLE_PRIVATE);
                if (newlyScored != 0) {
                    upsertReplayManifest(connection, advanced, replay.setId());
                    enqueueSettlement(connection,advanced,settlements.prepare(advanced, newlyScored),isUnionBilling(bound));
                    new core.replay.ReplayCodeService(new TransactionReplayCodeRepository(connection))
                            .allocate(advanced.roomId(), replay.setId());
                    queued = true;
                } else if(isUnionBilling(bound)) allianceRoundScore.persistNativeIfEnabled(connection,advanced);
                carryPort.finalizeStored(connection, advanced, carryBatch, "carry-auto-ready-" + room.roomId() + '-' + deal.nextRound());
                connection.commit();
            } catch (Exception failure) {
                connection.rollback();
                throw failure;
            }
        } catch (Exception failure) {
            if (failure instanceof RuntimeException runtimeFailure) throw runtimeFailure;
            throw new IllegalStateException("cannot atomically commit automatic next round", failure);
        }
        if (queued) settlementWakeup.run();
        return new AutomaticReadinessResult(Optional.of(advanced), null);
    }

    private int newMahjongLifecycleRound(Connection connection, GameRoomHandle room,
                                         RoomRuntimeIdentity expected, Map<String,Object> state) throws Exception {
        int round = completedRound(room,state);
        if (round == 0) return 0; // Never treat waiting, play, or a dissolve vote as freshly scored.
        if (!(state.get("completedRounds") instanceof Number count) || count.longValue() != round) {
            throw new IllegalStateException("CHENGDU_LIFECYCLE_SETTLEMENT_ROUND_CONFLICT");
        }
        try (var query = connection.prepareStatement(
                "SELECT fencing_token,state_version,state_payload FROM aoo_room_snapshot WHERE room_id=? FOR UPDATE")) {
            query.setLong(1,room.roomId());
            try (var row = query.executeQuery()) {
                if (!row.next() || row.getLong(1) != expected.fencingToken() || row.getLong(2) != expected.stateVersion()) {
                    throw new IllegalStateException("CHENGDU_LIFECYCLE_SETTLEMENT_SNAPSHOT_CONFLICT");
                }
                var prior = json.readTree(row.getString(3));
                var completed = prior.path("completedRounds");
                if (!completed.isIntegralNumber() || !completed.canConvertToInt()) {
                    throw new IllegalStateException("CHENGDU_LIFECYCLE_SETTLEMENT_ROUND_CONFLICT");
                }
                if (completed.asInt() == round && prior.path("roundScored").asBoolean(false)) return 0;
                if (completed.asInt() != round - 1) {
                    throw new IllegalStateException("CHENGDU_LIFECYCLE_SETTLEMENT_ROUND_CONFLICT");
                }
                return round;
            }
        }
    }

    private void recordMahjongLifecycleSettlement(Connection connection, GameRoomHandle room, Metadata metadata,
                                                    long sequence, int round, Map<String,Object> state) throws Exception {
        var players = replayParticipants(state.get(cxTable(state)?"handPlayers":"players"));
        if (players.isEmpty()) throw new IllegalStateException("CHENGDU_LIFECYCLE_SETTLEMENT_PARTICIPANTS_REQUIRED");
        int setId = round - 1;
        persistReplayPerspectives(connection,room,metadata,setId,sequence,"replay.mahjong.lifecycle_resp",players,false);
        upsertReplayManifest(connection,room,setId);
        new core.replay.ReplayCodeService(new TransactionReplayCodeRepository(connection)).allocate(room.roomId(),setId);
    }

    GameRoomHandle reconcileWaitingMembers(GameRoomHandle room, com.aoo.bcg.gamespi.GameProvider provider,
                                          RoomRuntimeIdentity acknowledged, String node) {
        try (var c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try {
                var result = reconcileWaitingMembers(c,room,provider,acknowledged,node);
                c.commit();
                return result;
            } catch (Exception failure) {
                c.rollback();
                throw failure;
            }
        } catch (Exception failure) {
            throw new IllegalStateException("WAITING_RELEASE_FAILED", failure);
        }
    }

    // A cold mount advances the fence in this same transaction. Failure retains the
    // original generation, so retry never needs to accept an older departure stamp.
    GameRoomHandle reconcileWaitingMembers(Connection c, GameRoomHandle room,
            com.aoo.bcg.gamespi.GameProvider provider, RoomRuntimeIdentity acknowledged, String node) throws Exception {
        if (c.getAutoCommit()) throw new IllegalStateException("WAITING_RELEASE_TRANSACTION_REQUIRED");
        var session = room.requireAuthoritativeSession();
        if (!(session instanceof com.aoo.bcg.gamespi.WaitingSeatAuthority w)) return room;
        var seats = w.waitingSeats();
        var prior = room.runtimeIdentity();
        if (seats.isEmpty() || session.stateVersion() != prior.stateVersion()) return room;
        var source = session.authoritativeState();
        long owner = ((Number) source.get("ownerId")).longValue();
        boolean recovering = prior.fencingToken()!=acknowledged.fencingToken();
        var bound = billingLifecycle.requireRoom(c, room.roomId());
        var locked = metadata(c, room, !recovering, prior.stateVersion());
        billingLifecycle.requireCommitted(c, bound, prior);
        var departures = new java.util.TreeMap<Integer, Long>();
        for (var entry : new java.util.TreeMap<>(seats).entrySet()) {
            if (entry.getValue() > 0 && WaitingDeparture.confirmed(c, json, room, owner,
                    entry.getValue(), entry.getKey(), acknowledged))
                departures.put(entry.getKey(), entry.getValue());
        }
        if (departures.isEmpty()) return room;
        var detached = provider.restoreAuthoritativeSession(source).orElseThrow();
        com.aoo.bcg.common.room.RoomOwnerBinding.copyVerified(session,detached);
        if (detached == session) throw new IllegalStateException("WAITING_COPY_REQUIRED");
        ((com.aoo.bcg.gamespi.WaitingSeatAuthority) detached).releaseWaitingSeats(departures);
        var state = detached.authoritativeState();
        var expected = new java.util.HashMap<>((Map<?,?>) source.get("players"));
        if (!expected.entrySet().removeAll(departures.entrySet()) || !expected.equals(state.get("players"))
                || !Long.valueOf(owner).equals(state.get("ownerId"))
                || detached.stateVersion() != Math.addExact(prior.stateVersion(), 1L))
            throw new IllegalStateException("WAITING_RELEASE_CONFLICT");
        var next = new RoomRuntimeIdentity(prior.roomInstanceId(), prior.lifecycleEpoch(),
                prior.fencingToken(), detached.stateVersion());
        var advanced = new GameRoomHandle(room.roomId(), room.gameId(), room.playVersion(), detached,
                room.compatibilityOrigin(), room.snapshotMetadataSource(), next);
        boolean vacant = VacatedWaitingRoom.empty(state);
        if (vacant && !VacatedWaitingRoom.unreserved(c,room.roomId())) return room;
        new RoomRuntimeIdentityStore(dataSource).compareAndSet(c, room.roomId(), prior, next);
        var meta = new Metadata(locked.fencingToken(), locked.releaseId(), locked.snapshotMetadata(), next);
        upsertSnapshot(c, advanced, meta, next.stateVersion(),
                withAutomaticReadiness(c, advanced, prior, state, 0));
        if (vacant) VacatedWaitingRoom.claim(c,node,room.roomId(),next,recovering);
        return advanced;
    }

    private Metadata metadata(Connection connection, GameRoomHandle room, boolean requireActive,
                              long stateVersion) throws Exception {
        RoomRuntimeIdentity requestedIdentity = room.runtimeIdentity();
        if (requestedIdentity == null) {
            throw new IllegalStateException("ROOM_RUNTIME_IDENTITY_REQUIRED");
        }
        RoomSnapshotMetadataSource requestedSource = room.requireRoomSnapshotMetadataSource();
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT a.fencing_token,a.lifecycle_state,
                       h.game_id,h.play_version,h.classification_region_code,h.release_id,
                       l.game_id,l.play_version,l.region_code,l.release_id,l.index_generation,
                       l.rule_hash,l.component_hash,l.card_codec_version,
                       l.event_interpreter_version,l.protocol_version,l.source_hash,
                       l.snapshot_schema_version,
                       i.room_instance_id,i.lifecycle_epoch,i.fencing_token,i.state_version,i.lifecycle_state
                FROM aoo_room_authority_route a
                JOIN aoo_hall_room h ON h.room_id=a.room_id
                JOIN aoo_room_rule_lock l ON l.room_id=a.room_id
                JOIN aoo_room_runtime_identity_authority i ON i.room_id=a.room_id
                WHERE a.room_id=? FOR UPDATE
                """)) {
            statement.setLong(1, room.roomId());
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) throw new IllegalArgumentException("room authority metadata missing");
                String lifecycle = result.getString(2);
                if (requireActive && !"ACTIVE".equals(lifecycle)) {
                    throw new SecurityException("room authority is not active");
                }
                if (!requireActive && !("CREATING".equals(lifecycle) || "RECOVERING".equals(lifecycle)
                        || "ACTIVE".equals(lifecycle))) {
                    throw new SecurityException("room authority cannot persist a snapshot");
                }
                if (result.getInt(3) != room.gameId()
                        || !room.playVersion().equals(result.getString(4))) {
                    throw new SecurityException("ROOM_SNAPSHOT_STATIC_IDENTITY_CONFLICT");
                }
                String regionCode = result.getString(5);
                long hallReleaseId = result.getLong(6);
                int lockGameId = result.getInt(7);
                String lockPlayVersion = result.getString(8);
                String lockRegionCode = result.getString(9);
                long lockReleaseId = result.getLong(10);
                if (result.wasNull() || hallReleaseId <= 0 || lockReleaseId <= 0
                        || hallReleaseId != lockReleaseId || lockGameId != room.gameId()
                        || !room.playVersion().equals(lockPlayVersion)
                        || regionCode == null || !regionCode.equals(lockRegionCode)) {
                    throw new SecurityException("ROOM_SNAPSHOT_ROOM_LOCK_IDENTITY_CONFLICT");
                }
                RoomRuntimeIdentity storedIdentity = new RoomRuntimeIdentity(
                        result.getString(19), result.getLong(20), result.getLong(21), result.getLong(22));
                if (!"ACTIVE".equals(result.getString(23))
                        || !storedIdentity.equals(requestedIdentity)
                        || storedIdentity.fencingToken() != result.getLong(1)
                        || storedIdentity.stateVersion() != stateVersion) {
                    throw new SecurityException("ROOM_SNAPSHOT_RUNTIME_IDENTITY_CONFLICT");
                }
                CanonicalRoomSnapshotMetadataSource lockSource =
                        new CanonicalRoomSnapshotMetadataSource(
                                lockReleaseId, result.getString(12), result.getString(13),
                                result.getString(14), result.getString(15), result.getString(16),
                                result.getString(18), result.getLong(11), lockRegionCode,
                                result.getString(17));
                RoomSnapshotMetadataSource lockedSource = new RoomSnapshotMetadataSource(
                        lockSource.releaseId(), lockSource.ruleContentHash(),
                        lockSource.componentContentHash(), lockSource.cardCodecVersion(),
                        lockSource.eventInterpreterVersion(), lockSource.protocolVersion(),
                        lockSource.snapshotSchemaVersion(), lockSource.indexGeneration(),
                        lockSource.regionCode(), lockSource.sourceHash());
                if (!lockedSource.equals(requestedSource)) {
                    throw new SecurityException("ROOM_SNAPSHOT_METADATA_SOURCE_CONFLICT");
                }
                RoomSnapshotMetadata snapshotMetadata = metadataProducer.produce(lockSource);
                return new Metadata(storedIdentity.fencingToken(), lockReleaseId,
                        snapshotMetadata, storedIdentity);
            }
        }
    }

    private void lockProcessingResult(Connection connection, IdempotencyKey key) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT user_id,operation,room_id,round_no,client_request_id,status
                FROM aoo_business_idempotency WHERE request_id=? FOR UPDATE
                """)) {
            statement.setString(1, key.storageKey());
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) throw new IllegalStateException("command idempotency lease missing");
                if (!key.userId().equals(result.getString(1))
                        || !key.operation().equals(result.getString(2))
                        || key.roomId() != result.getLong(3)
                        || key.roundNo() != result.getInt(4)
                        || !key.requestId().equals(result.getString(5))) {
                    throw new SecurityException("command idempotency scope conflict");
                }
                if (!"PROCESSING".equals(result.getString(6))) {
                    throw new IllegalStateException("command result was already committed");
                }
            }
        }
    }

    private void upsertSnapshot(Connection connection, GameRoomHandle room, Metadata metadata,
                                long stateVersion, Map<String, Object> state) throws Exception {
        if (stateVersion < 0) throw new IllegalStateException("negative authority stateVersion");
        try (PreparedStatement current = connection.prepareStatement("""
                SELECT fencing_token,state_version FROM aoo_room_snapshot WHERE room_id=? FOR UPDATE
                """)) {
            current.setLong(1, room.roomId());
            try (ResultSet result = current.executeQuery()) {
                if (result.next() && (metadata.fencingToken() < result.getLong(1)
                        || (metadata.fencingToken() == result.getLong(1)
                        && stateVersion < result.getLong(2)))) {
                    throw new SecurityException("room snapshot would regress");
                }
            }
        }
        try (PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO aoo_room_snapshot(
                  room_id,game_id,play_version,release_id,component_version,
                  rule_content_hash,component_content_hash,card_codec_version,
                  event_interpreter_version,protocol_version,fencing_token,
                  state_version,last_event_sequence,captured_at,state_payload)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                ON DUPLICATE KEY UPDATE game_id=VALUES(game_id),play_version=VALUES(play_version),
                  release_id=VALUES(release_id),component_version=VALUES(component_version),
                  rule_content_hash=VALUES(rule_content_hash),component_content_hash=VALUES(component_content_hash),
                  card_codec_version=VALUES(card_codec_version),event_interpreter_version=VALUES(event_interpreter_version),
                  protocol_version=VALUES(protocol_version),
                  fencing_token=VALUES(fencing_token),state_version=VALUES(state_version),
                  last_event_sequence=VALUES(last_event_sequence),captured_at=VALUES(captured_at),
                  state_payload=VALUES(state_payload)
                """)) {
            int index = 1;
            RoomSnapshotMetadata snapshotMetadata = metadata.snapshotMetadata();
            snapshotMetadata.requireComplete();
            statement.setLong(index++, room.roomId());
            statement.setInt(index++, room.gameId());
            statement.setString(index++, room.playVersion());
            statement.setLong(index++, metadata.releaseId());
            statement.setString(index++, room.playVersion());
            statement.setString(index++, snapshotMetadata.ruleContentHash());
            statement.setString(index++, snapshotMetadata.componentContentHash());
            statement.setString(index++, snapshotMetadata.cardCodecVersion());
            statement.setString(index++, snapshotMetadata.eventInterpreterVersion());
            statement.setString(index++, snapshotMetadata.protocolVersion());
            statement.setLong(index++, metadata.fencingToken());
            statement.setLong(index++, stateVersion);
            statement.setLong(index++, stateVersion);
            statement.setTimestamp(index++, Timestamp.from(clock.instant()));
            statement.setString(index, json.writeValueAsString(state));
            statement.executeUpdate();
        }
    }

    private void completeResult(Connection connection, IdempotencyKey key,
                                GameCommandResult result) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement("""
                UPDATE aoo_business_idempotency
                SET status='COMPLETED',response_code=0,response_version='v2',
                    response_schema_version=2,response_payload=?,expires_at=?
                WHERE request_id=? AND status='PROCESSING'
                """)) {
            statement.setString(1, json.writeValueAsString(result));
            statement.setTimestamp(2, Timestamp.from(clock.instant().plus(retention)));
            statement.setString(3, key.storageKey());
            if (statement.executeUpdate() != 1) {
                throw new IllegalStateException("command idempotency completion lost");
            }
        }
    }

    private SettlementResult pendingSettlement(GameRoomHandle room, Map<String,Object> state) {
        int round = completedRound(room,state);
        return round == 0 ? null : settlements.prepare(room,round);
    }

    static boolean publishedPdk(GameRoomHandle room) {
        return com.aoo.bcg.gamespi.GameIdentityPolicy.currentById(room.gameId())
                .filter(identity -> "poker:pao-de-kuai".equals(identity.family()))
                .filter(identity -> identity.playVersion().equals(room.playVersion())).isPresent();
    }

    static int completedRound(GameRoomHandle room,Map<String,Object> state) {
        var session = room.requireAuthoritativeSession();
        // Preserve the existing mahjong finished projection;
        // all other native providers may expose the generic scored-round contract.
        boolean legacyFinishedProjection = configuredMahjongRoom(room,state);
        if (!legacyFinishedProjection && session instanceof com.aoo.bcg.gamespi.ScoredRoundAuthority scored)
            return Math.max(0, scored.scoredRoundForPersistence());
        if(!Boolean.TRUE.equals(state.get("roundScored"))
                ||!(state.get("roundNo") instanceof Number candidate)||candidate.intValue()<=0)return 0;
        int round=candidate.intValue();
        if (publishedPdk(room)) return 0; // This signed family requires native scored-round proof.
        Object authorityState=state.get("state");
        boolean finished=legacyFinishedProjection
                ? Boolean.TRUE.equals(session.viewFor(0).get("finished"))
                : authorityState instanceof Map<?,?> values&&Boolean.TRUE.equals(values.get("finished"));
        return finished?round:0;
    }

    private boolean isNewOrdinaryPdkRound(Connection db,GameRoomHandle room,
                                           RoomRuntimeIdentity previous,int round) throws Exception {
        if(previous==null||room.runtimeIdentity()==null||!previous.sameGeneration(room.runtimeIdentity()))
            throw new IllegalStateException("PDK_SETTLEMENT_PREVIOUS_IDENTITY_REQUIRED");
        try(var query=db.prepareStatement("""
                SELECT state_payload FROM aoo_room_snapshot
                WHERE room_id=? AND game_id=? AND play_version=? AND fencing_token=? AND state_version=? FOR UPDATE
                """)){
            query.setLong(1,room.roomId());query.setInt(2,room.gameId());query.setString(3,room.playVersion());
            query.setLong(4,previous.fencingToken());query.setLong(5,previous.stateVersion());
            try(var rows=query.executeQuery()){
                if(!rows.next())throw new IllegalStateException("PDK_SETTLEMENT_PREVIOUS_SNAPSHOT_REQUIRED");
                var saved=json.readTree(rows.getString(1));
                int priorRound=saved.path("roundNo").asInt(-1);
                if(priorRound==round && saved.path("roundScored").asBoolean(false))return false;
                // The first explicit Ready or a confirmed next hand can itself
                // yield a direct win; otherwise the playing hand is the same round.
                if(priorRound!=round&&priorRound!=round-1)throw new IllegalStateException("PDK_SETTLEMENT_ROUND_CONFLICT");
                return true;
            }
        }
    }

    static boolean configuredMahjongRoom(GameRoomHandle room, Map<String,Object> state) {
        return MahjongIdentity.find(room.gameId(), state.get("gameCode"), room.playVersion()).isPresent();
    }

    static int replaySetId(GameRoomHandle room,Map<String,Object> state,GameCommandRequest request) {
        if(configuredMahjongRoom(room,state)||isPdkReplayState(state)||cxTable(state)
                ||com.aoo.bcg.longcard.kaokao.JintangGameProvider.owns(room)){
            Object round=state.get("roundNo");
            return Math.max(0,(round instanceof Number n?n.intValue():request.roundNo())-1);
        }
        return Math.max(0,request.roundNo());
    }

    private static boolean isUnionBilling(com.aoo.bcg.billing.RoomBillingSourceBinding.BoundIntent binding){
        return binding.intent().operation().context()==com.aoo.bcg.billing.RoomChargeOperation.Context.UNION;
    }

    private void enqueueSettlement(Connection connection,GameRoomHandle room,SettlementResult result,boolean unionBilling) throws Exception {
        if(unionBilling&&allianceRoundScore.persistIfEnabled(connection,room,result))return;
        String businessId = "round:" + result.roomId() + ':' + result.roundNo() + ':' + result.playVersion();
        try (PreparedStatement statement = connection.prepareStatement("INSERT INTO aoo_settlement_outbox(business_id,room_id,round_no,play_version,result_payload,status,attempts,next_attempt_at,created_at,updated_at) VALUES(?,?,?,?,?,'PENDING',0,CURRENT_TIMESTAMP(3),CURRENT_TIMESTAMP(3),CURRENT_TIMESTAMP(3)) ON DUPLICATE KEY UPDATE business_id=business_id")) {
            statement.setString(1,businessId);statement.setLong(2,result.roomId());statement.setInt(3,result.roundNo());statement.setString(4,result.playVersion());statement.setString(5,json.writeValueAsString(result));statement.executeUpdate();
        }
    }

    private void recordReplay(Connection connection, GameRoomHandle room, GameCommandRequest request,
                              GameCommandResult result, Metadata metadata, long stateVersion,
                              Map<String,Object> state) throws Exception {
        if (stateVersion <= 0 || !shouldRecordReplay(state, request)) return;
        int setId = replaySetId(room,state,request);
        Map<Integer,Long> players = replayParticipants(state.get(cxTable(state)?"handPlayers":"players"));
        Map<String,Object> publicPayload = new LinkedHashMap<>();
        publicPayload.put("msgId",request.msgId());publicPayload.put("seatId",request.seatId());
        publicPayload.put("action",replayAction(request));
        boolean pdk = isPdkReplayState(state);
        Object cards = cxTable(state)?null:pdk ? publicPdkPlayedCards(state, request.requestId()) : replayCards(request);
        if(cards != null) publicPayload.put("cards",cards);
        insertReplay(connection,room,setId,stateVersion,"PUBLIC",0,request.msgId(),publicPayload,metadata);
        persistReplayPerspectives(connection, room, metadata, setId, stateVersion, result.msgId(), players, pdk);
        System.getLogger(JdbcGatewayGameCommandCommitter.class.getName()).log(
                System.Logger.Level.INFO,
                "[ReplayPersist] roomId={0} roundNo={1} setId={2} operationId={3} stateVersion={4} perspectiveCount={5}",
                room.roomId(), request.roundNo(), setId, request.requestId(), stateVersion, players.size());
        if (Boolean.TRUE.equals(state.get("roundScored"))) upsertReplayManifest(connection,room,setId);
    }

    // Only PDK currently exposes this authority ledger. Use the actual round
    // at commit so automatic/continue deals do not land under the preceding set.
    private static boolean cxTable(Map<String,Object> state) {
        return "chengdu2999".equals(state.get("gameCode")) && state.containsKey("cxTable");
    }

    private static boolean isPdkReplayState(Map<String,Object> state){
        return state.containsKey("tableOperations") && state.containsKey("pdkRuleOptions");
    }

    private static Object publicPdkPlayedCards(Map<String,Object> state, String requestId){
        if (!(state.get("tableOperations") instanceof List<?> operations) || operations.isEmpty()) return null;
        if (!(operations.getLast() instanceof Map<?,?> action)
                || !"play".equals(action.get("action")) || !requestId.equals(action.get("operationId"))) return null;
        return action.get("cards");
    }

    private void recordPokerLifecycleReplay(Connection connection, GameRoomHandle room, Metadata metadata,
                                            long sequence, Map<String,Object> state) throws Exception{
        Object rawRound = state.get("roundNo");
        boolean kaoKao = com.aoo.bcg.longcard.kaokao.JintangGameProvider.owns(room);
        if ((!kaoKao && !isPdkReplayState(state) && !cxTable(state)) || sequence <= 0 || !(rawRound instanceof Number round) || round.intValue() <= 0) return;
        int setId = round.intValue() - 1;
        // Lifecycle save can also follow an already recorded command. Do not
        // overwrite that immutable event or its original time with a later read.
        try (var q = connection.prepareStatement("SELECT 1 FROM perspective_replay_event WHERE room_id=? AND set_id=? AND event_sequence=? AND visibility='PLAYER_PRIVATE' LIMIT 1")){
            q.setLong(1, room.roomId()); q.setInt(2, setId); q.setLong(3, sequence);
            try (var rows = q.executeQuery()){ if (rows.next()) return; }
        }
        var players = replayParticipants(state.get(cxTable(state)?"handPlayers":"players"));
        if (players.isEmpty()) return;
        persistReplayPerspectives(connection, room, metadata, setId, sequence,
                cxTable(state)?"replay.cx.lifecycle_resp":kaoKao ? "replay.kaokao.lifecycle_resp" : "replay.pdk.lifecycle_resp", players, true);
        if (Boolean.TRUE.equals(state.get("roundScored"))) upsertReplayManifest(connection, room, setId);
    }

    private void persistReplayPerspectives(Connection connection, GameRoomHandle room, Metadata metadata,
                                           int setId, long sequence, String messageId, Map<Integer,Long> players,
                                           boolean pdk) throws Exception{
        try (PreparedStatement participant = connection.prepareStatement("INSERT IGNORE INTO replay_participant(room_id,set_id,player_id,seat_id,granted_at) VALUES(?,?,?,?,CURRENT_TIMESTAMP(3))")) {
            for (var entry : players.entrySet()) { participant.setLong(1,room.roomId());participant.setInt(2,setId);participant.setLong(3,entry.getValue());participant.setInt(4,entry.getKey());participant.addBatch(); }
            participant.executeBatch();
        }
        Map<Long,String> names = pdk ? replayNicknames(connection, players) : Map.of();
        var authority = room.requireAuthoritativeSession();
        for (long playerId : players.values()) {
            Map<String,Object> view = authority.viewFor(playerId);
            if (!pdk && MahjongIdentity.find(room.gameId(),view.get("gameCode"),room.playVersion()).isPresent())
                view = preservePrivateMahjongReplayMelds(view);
            if (pdk) {
                // Persist only presentation fields which are needed to replay a
                // hand. No owner-only card selection or observer identities.
                view = new LinkedHashMap<>(view);
                view.remove("selectedInitialHands");
                view.remove("observers");
                if (!names.isEmpty() && view.get("seats") instanceof Map<?,?> seats) {
                    Map<String,Object> namedSeats = new LinkedHashMap<>();
                    for (var entry : seats.entrySet()) {
                        String seat = String.valueOf(entry.getKey());
                        if (entry.getValue() instanceof Map<?,?> participant
                                && participant.get("playerId") instanceof Number pid
                                && names.containsKey(pid.longValue())) {
                            Map<String,Object> named = new LinkedHashMap<>();
                            participant.forEach((key,value) -> named.put(String.valueOf(key), value));
                            named.put("displayName", names.get(pid.longValue()));
                            namedSeats.put(seat, named);
                        } else namedSeats.put(seat, entry.getValue());
                    }
                    view.put("seats", namedSeats);
                }
            }
            insertReplay(connection,room,setId,sequence,"PLAYER_PRIVATE",playerId,messageId,view,metadata);
        }
    }

    /** The live cap is not a new archived/share-code disclosure grant. Keep the prior
     * Chengdu replay projection for non-own, unfinished concealed kongs. */
    static Map<String,Object> preservePrivateMahjongReplayMelds(Map<String,Object> view) {
        if (Boolean.TRUE.equals(view.get("finished")) || !(view.get("melds") instanceof Map<?,?> groups))
            return view;
        Map<Object,Object> projected = null;
        for (var seat : groups.entrySet()) {
            if (!(seat.getKey() instanceof Integer owner) || !(seat.getValue() instanceof List<?> melds)) continue;
            List<Object> copied = null;
            for (int index=0; index<melds.size(); index++) {
                if (!(melds.get(index) instanceof Map<?,?> meld) || !"GANG".equals(meld.get("operation"))
                        || !owner.equals(meld.get("sourceSeat")) || !(meld.get("tiles") instanceof List<?> tiles)
                        || tiles.size()!=4 || !(tiles.getLast() instanceof Integer top) || top<=0
                        || !tiles.subList(0,3).equals(List.of(0,0,0))) continue;
                Map<Object,Object> masked = new LinkedHashMap<>(meld);
                masked.put("tiles",List.of(0,0,0,0));
                if (copied == null) copied = new java.util.ArrayList<>(melds);
                copied.set(index,Map.copyOf(masked));
            }
            if (copied != null) {
                if (projected == null) projected = new LinkedHashMap<>(groups);
                projected.put(owner,List.copyOf(copied));
            }
        }
        if (projected == null) return view;
        Map<String,Object> archived = new LinkedHashMap<>(view);
        archived.put("melds",Map.copyOf(projected));
        return Map.copyOf(archived);
    }

    private static Map<Long,String> replayNicknames(Connection connection, Map<Integer,Long> players) throws SQLException{
        if (players.isEmpty()) return Map.of();
        Map<Long,String> out = new LinkedHashMap<>();
        String placeholders = String.join(",", java.util.Collections.nCopies(players.size(), "?"));
        try (var q = connection.prepareStatement("SELECT player_id,nickname FROM player_profile WHERE player_id IN ("+placeholders+")")){
            int i = 1;
            for (long player : players.values()) q.setLong(i++, player);
            try (var profiles = q.executeQuery()){
                while (profiles.next()) {
                    String nickname = profiles.getString("nickname");
                    if (nickname != null && !nickname.isBlank()) out.put(profiles.getLong("player_id"), nickname);
                }
            }
        }
        return out;
    }

    private void insertReplay(Connection connection,GameRoomHandle room,int setId,long sequence,
                              String visibility,long owner,String messageId,Object payload,Metadata metadata)throws Exception{
        RoomSnapshotMetadata snapshotMetadata = metadata.snapshotMetadata();
        snapshotMetadata.requireComplete();
        try(PreparedStatement statement=connection.prepareStatement("INSERT INTO perspective_replay_event(room_id,set_id,event_sequence,visibility,owner_player_id,message_id,schema_version,play_version,release_id,card_codec_version,event_interpreter_version,protocol_version,payload) VALUES(?,?,?,?,?,?,1,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE message_id=VALUES(message_id),payload=VALUES(payload),release_id=VALUES(release_id),card_codec_version=VALUES(card_codec_version),event_interpreter_version=VALUES(event_interpreter_version),protocol_version=VALUES(protocol_version)")){
            statement.setLong(1,room.roomId());statement.setInt(2,setId);statement.setLong(3,sequence);statement.setString(4,visibility);statement.setLong(5,owner);statement.setString(6,messageId);statement.setString(7,room.playVersion());statement.setLong(8,metadata.releaseId());statement.setString(9,snapshotMetadata.cardCodecVersion());statement.setString(10,snapshotMetadata.eventInterpreterVersion());statement.setString(11,snapshotMetadata.protocolVersion());statement.setBytes(12,json.writeValueAsBytes(payload));statement.executeUpdate();
        }
    }

    private void upsertReplayManifest(Connection connection,GameRoomHandle room,int setId)throws Exception{
        var digest=java.security.MessageDigest.getInstance("SHA-256");long count=0;
        try(PreparedStatement query=connection.prepareStatement("SELECT content_hash FROM perspective_replay_event WHERE room_id=? AND set_id=? ORDER BY event_sequence,visibility,owner_player_id")){
            query.setLong(1,room.roomId());query.setInt(2,setId);try(ResultSet rows=query.executeQuery()){while(rows.next()){digest.update(rows.getString(1).getBytes(java.nio.charset.StandardCharsets.US_ASCII));count++;}}
        }
        String hash=java.util.HexFormat.of().formatHex(digest.digest());
        try(PreparedStatement statement=connection.prepareStatement("INSERT INTO replay_set_manifest(room_id,set_id,play_version,schema_version,event_count,content_hash,closed_at,archive_after,delete_after,legal_hold) VALUES(?,?,?,1,?,?,CURRENT_TIMESTAMP(3),DATE_ADD(CURRENT_TIMESTAMP(3),INTERVAL 180 DAY),DATE_ADD(CURRENT_TIMESTAMP(3),INTERVAL 730 DAY),FALSE) ON DUPLICATE KEY UPDATE event_count=VALUES(event_count),content_hash=VALUES(content_hash),closed_at=VALUES(closed_at),archive_after=VALUES(archive_after),delete_after=VALUES(delete_after)")){
            statement.setLong(1,room.roomId());statement.setInt(2,setId);statement.setString(3,room.playVersion());statement.setLong(4,count);statement.setString(5,hash);statement.executeUpdate();
        }
    }

    /**
     * Replay ownership is granted only to durable player identities. A running room may replace
     * a departed seat with a negative trustee placeholder so the hand can finish, but that value
     * is neither an account nor a replay viewer and must never enter identity-indexed storage.
     */
    static Map<Integer,Long> replayParticipants(Object raw){
        Map<Integer,Long> result=new LinkedHashMap<>();
        if(raw instanceof Map<?,?> map)for(var entry:map.entrySet()){
            int seat=Integer.parseInt(String.valueOf(entry.getKey()));
            long playerId=Long.parseLong(String.valueOf(entry.getValue()));
            if(playerId>0)result.put(seat,playerId);
        }
        return Map.copyOf(result);
    }
    private static boolean replayMutation(GameCommandRequest request){
        String action=replayAction(request).strip().toLowerCase(java.util.Locale.ROOT);
        String msgId=request.msgId().strip().toLowerCase(java.util.Locale.ROOT);
        if(List.of("state","reconnect").contains(action))return false;
        return !(msgId.endsWith(".state_req")||msgId.endsWith(".reconnect_req"));
    }
    static boolean shouldRecordReplay(Map<String,Object> state,GameCommandRequest request){
        return firstRoundStarted(state)&&replayMutation(request)&&!request.isEphemeralRoomChat();
    }
    private static String replayAction(GameCommandRequest request){Object action=request.body().get("action");return action==null?request.msgId():String.valueOf(action);}
    private static Object replayCards(GameCommandRequest request){Object payload=request.body().get("payload");if(payload instanceof Map<?,?> map){Object cards=map.get("cards");if(cards==null)cards=map.get("cardList");return cards;}Object cards=request.body().get("cards");return cards==null?request.body().get("cardList"):cards;}
    private static String safeError(Throwable failure){String value=failure.getClass().getSimpleName()+":"+String.valueOf(failure.getMessage());return value.length()>1000?value.substring(0,1000):value;}

    /** Replay-code repository bound to the command transaction; it never closes the connection. */
    private static final class TransactionReplayCodeRepository implements core.replay.ReplayCodeRepository {
        private final Connection connection;
        private TransactionReplayCodeRepository(Connection connection) { this.connection = connection; }

        @Override public Optional<Mapping> findShortCode(String code) {
            try (PreparedStatement q=connection.prepareStatement("SELECT short_code,room_id,set_id,status,expires_at FROM replay_short_code WHERE short_code=?")) {
                q.setString(1,code);try(ResultSet r=q.executeQuery()){return r.next()?Optional.of(mapping(r)):Optional.empty();}
            } catch(Exception e){throw failure("find transactional replay code",e);}
        }
        @Override public Optional<Mapping> findByTarget(long roomId,int setId) {
            try (PreparedStatement q=connection.prepareStatement("SELECT short_code,room_id,set_id,status,expires_at FROM replay_short_code WHERE room_id=? AND set_id=?")) {
                q.setLong(1,roomId);q.setInt(2,setId);try(ResultSet r=q.executeQuery()){return r.next()?Optional.of(mapping(r)):Optional.empty();}
            } catch(Exception e){throw failure("find transactional replay target",e);}
        }
        @Override public boolean replayReady(long roomId,int setId) {
            try (PreparedStatement q=connection.prepareStatement("SELECT 1 FROM replay_set_manifest WHERE room_id=? AND set_id=? LIMIT 1")) {
                q.setLong(1,roomId);q.setInt(2,setId);try(ResultSet r=q.executeQuery()){return r.next();}
            } catch(Exception e){throw failure("check transactional replay readiness",e);}
        }
        @Override public long allocatedCount(int length) {
            try (PreparedStatement q=connection.prepareStatement("SELECT COUNT(*) FROM replay_short_code WHERE code_length=?")) {
                q.setInt(1,length);try(ResultSet r=q.executeQuery()){r.next();return r.getLong(1);}
            } catch(Exception e){throw failure("count transactional replay codes",e);}
        }
        @Override public InsertResult insert(String code,long roomId,int setId) {
            try (PreparedStatement q=connection.prepareStatement("INSERT INTO replay_short_code(short_code,code_length,room_id,set_id,status,created_at) VALUES(?,?,?,?,'ACTIVE',CURRENT_TIMESTAMP(3))")) {
                q.setString(1,code);q.setInt(2,code.length());q.setLong(3,roomId);q.setInt(4,setId);q.executeUpdate();return InsertResult.INSERTED;
            } catch(SQLException e){
                if(!"23000".equals(e.getSQLState()))throw failure("insert transactional replay code",e);
                return findByTarget(roomId,setId).isPresent()?InsertResult.TARGET_EXISTS:InsertResult.CODE_COLLISION;
            } catch(Exception e){throw failure("insert transactional replay code",e);}
        }
        @Override public Optional<LegacyTarget> findLegacyCode(String code){throw new UnsupportedOperationException();}
        @Override public boolean mayView(long playerId,long roomId,int setId){throw new UnsupportedOperationException();}
        @Override public void grantCodeAccess(String code,long playerId){throw new UnsupportedOperationException();}
        private static Mapping mapping(ResultSet r)throws SQLException{
            Timestamp expiry=r.getTimestamp(5);
            return new Mapping(r.getString(1),r.getLong(2),r.getInt(3),r.getString(4),expiry==null?null:expiry.toInstant());
        }
        private static IllegalStateException failure(String action,Exception error){return new IllegalStateException("cannot "+action,error);}
    }

    private static IdempotencyKey key(GameCommandRequest request) {
        return new IdempotencyKey(request.authenticatedUserId(), request.msgId(), request.roomId(),
                request.roundNo(), request.requestId());
    }

    private record Metadata(long fencingToken, long releaseId,
                            RoomSnapshotMetadata snapshotMetadata,
                            RoomRuntimeIdentity runtimeIdentity) { }
}
