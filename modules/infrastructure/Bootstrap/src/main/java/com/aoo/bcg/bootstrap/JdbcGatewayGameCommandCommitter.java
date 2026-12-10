package com.aoo.bcg.bootstrap;

import com.aoo.bcg.common.idempotency.IdempotencyKey;
import com.aoo.bcg.config.RoomRuntimeIdentityStore;
import com.aoo.bcg.common.idempotency.JdbcIdempotencyStore;
import com.aoo.bcg.common.recovery.CanonicalRoomSnapshotMetadataProducer;
import com.aoo.bcg.common.recovery.CanonicalRoomSnapshotMetadataSource;
import com.aoo.bcg.common.recovery.JdbcRoomSnapshotStore;
import com.aoo.bcg.common.recovery.RoomSnapshot;
import com.aoo.bcg.common.recovery.RoomSnapshotMetadata;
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
    private final ClubMatchSettlementService clubMatches;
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
        this.clubMatches = new ClubMatchSettlementService(dataSource, json, clock);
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
        Objects.requireNonNull(room);
        Objects.requireNonNull(request);
        Objects.requireNonNull(result);
        requireMatchingRoom(room, request);
        IdempotencyKey key = key(request);
        var authority = room.requireAuthoritativeSession();
        long stateVersion = authority.stateVersion();
        Map<String, Object> state = authority.authoritativeState();
        SettlementResult pendingSettlement = pendingSettlement(room, state);
        boolean replayMutation = replayMutation(request) && !request.isEphemeralRoomChat();
        // Settlement roundNo is one-based while replay setId is zero-based. A reconnect or
        // recovery command carries the current authoritative round number, so deriving setId
        // from request.roundNo incorrectly rejects a valid completed round (for example 1 != 0).
        int completedReplaySetId = pendingSettlement == null
                ? Math.max(0, request.roundNo())
                : pendingSettlement.roundNo() - 1;
        GameCommandResult durableResult = result;
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                var billingBound = billingLifecycle.requireRoom(connection,room.roomId());
                var carryBatch=carryPort.stage(connection,room,request);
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
                upsertSnapshot(connection, room, metadata, stateVersion, state);
                billingLifecycle.requireCommitted(connection,billingBound,room.runtimeIdentity());
                recordReplay(connection, room, request, result, metadata, stateVersion, state);
                if (pendingSettlement != null) enqueueSettlement(connection, pendingSettlement);
                if (pendingSettlement != null && replayMutation) {
                    // The replay manifest and code mapping share this transaction. Therefore a
                    // FINISHED response can never become visible without its exact round code.
                    var mapping = new core.replay.ReplayCodeService(
                            new TransactionReplayCodeRepository(connection))
                            .allocate(pendingSettlement.roomId(), completedReplaySetId);
                    durableResult = withReplayCode(result, mapping, pendingSettlement.roundNo());
                }
                var identity = metadata.runtimeIdentity();
                durableResult = durableResult.withCommittedBinding(new com.aoo.bcg.gamespi.CommittedCommandBinding(
                        2,key.userId(),key.operation(),key.roomId(),key.roundNo(),key.requestId(),
                        identity.roomInstanceId(),identity.lifecycleEpoch(),identity.fencingToken(),identity.stateVersion()));
                completeResult(connection, key, durableResult);
                carryPort.finalizeStored(connection,room,carryBatch,null);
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
        if (pendingSettlement != null) settlementWakeup.run();
        return durableResult;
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

    void saveSnapshot(GameRoomHandle room,long fencingToken){saveSnapshot(room,fencingToken,false,null,0,null);}
    void saveCreateSnapshot(GameRoomHandle room,long fencingToken,String sourceRequestId,long creatorId){saveSnapshot(room,fencingToken,true,sourceRequestId,creatorId,null);}
    void saveCarrySnapshot(GameRoomHandle room,RoomRuntimeIdentity expected){saveSnapshot(room,room.runtimeIdentity().fencingToken(),false,null,0,expected);}
    private void saveSnapshot(GameRoomHandle room, long fencingToken,boolean createReceipt,String sourceRequestId,long creatorId,RoomRuntimeIdentity expectedIdentity) {
        var authority = room.requireAuthoritativeSession();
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
                upsertSnapshot(connection, room, metadata, authority.stateVersion(), state);
                if(createReceipt)billingLifecycle.snapshotCommitted(connection,billingBound,room.runtimeIdentity());
                else {
                    billingLifecycle.requireCommitted(connection,billingBound,room.runtimeIdentity());
                    recordPokerLifecycleReplay(connection, room, metadata, authority.stateVersion(), state);
                }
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

    static int completedRound(GameRoomHandle room,Map<String,Object> state) {
        Object round=state.get("roundNo");
        Object authorityState=state.get("state");
        boolean finished=(room.gameId()==1001||room.gameId()==2001)
                ? Boolean.TRUE.equals(room.requireAuthoritativeSession().viewFor(0).get("finished"))
                : authorityState instanceof Map<?,?> values&&Boolean.TRUE.equals(values.get("finished"));
        return finished&&Boolean.TRUE.equals(state.get("roundScored"))&&round instanceof Number n&&n.intValue()>0?n.intValue():0;
    }

    static int replaySetId(GameRoomHandle room,Map<String,Object> state,GameCommandRequest request) {
        if(room.gameId()==1001||room.gameId()==2001||isPdkReplayState(state)){
            Object round=state.get("roundNo");
            return Math.max(0,(round instanceof Number n?n.intValue():request.roundNo())-1);
        }
        return Math.max(0,request.roundNo());
    }

    private void enqueueSettlement(Connection connection, SettlementResult result) throws Exception {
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
        Map<Integer,Long> players = replayParticipants(state.get("players"));
        Map<String,Object> publicPayload = new LinkedHashMap<>();
        publicPayload.put("msgId",request.msgId());publicPayload.put("seatId",request.seatId());
        publicPayload.put("action",replayAction(request));
        boolean pdk = isPdkReplayState(state);
        Object cards = pdk ? publicPdkPlayedCards(state, request.requestId()) : replayCards(request);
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
        if (!isPdkReplayState(state) || sequence <= 0 || !(rawRound instanceof Number round) || round.intValue() <= 0) return;
        int setId = round.intValue() - 1;
        // Lifecycle save can also follow an already recorded command. Do not
        // overwrite that immutable event or its original time with a later read.
        try (var q = connection.prepareStatement("SELECT 1 FROM perspective_replay_event WHERE room_id=? AND set_id=? AND event_sequence=? AND visibility='PLAYER_PRIVATE' LIMIT 1")){
            q.setLong(1, room.roomId()); q.setInt(2, setId); q.setLong(3, sequence);
            try (var rows = q.executeQuery()){ if (rows.next()) return; }
        }
        var players = replayParticipants(state.get("players"));
        if (players.isEmpty()) return;
        persistReplayPerspectives(connection, room, metadata, setId, sequence, "replay.pdk.lifecycle_resp", players, true);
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
