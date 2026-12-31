package com.aoo.bcg.bootstrap;

import com.aoo.bcg.billing.*;
import com.aoo.bcg.billing.RoomBillingSourceBinding.*;
import com.aoo.bcg.config.RoomRuntimeIdentityStore;
import com.aoo.bcg.gamespi.GameIdentityPolicy;
import com.aoo.bcg.gamespi.RoomRuntimeIdentity;
import com.aoo.bcg.lobby.*;
import com.aoo.bcg.poker.cx.CxRules;
import com.fasterxml.jackson.databind.ObjectMapper;
import javax.sql.DataSource;
import java.sql.*;
import java.time.Clock;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.function.LongSupplier;
import static com.aoo.bcg.billing.RoomBillingBusinessOutcome.EventType.*;

/** Authenticated durable create source; no caller-supplied payer or independent ledger path. */
final class JdbcRoomBillingLifecyclePort implements LobbyRoomCreateSaga.BillingPort, JdbcLobbyRepository.DissolutionBilling {
    private final DataSource source;
    private final Clock clock;
    private final ObjectMapper json=new ObjectMapper().findAndRegisterModules();
    private final XmlGameConfigurationRepository xmlConfiguration;
    private final JdbcRoomBillingSourceBindingRepository bindings=new JdbcRoomBillingSourceBindingRepository(new JdbcRoomBillingIntentJournal());
    private final JdbcRoomBillingBusinessOutcomeRepository outcomes=new JdbcRoomBillingBusinessOutcomeRepository(bindings);
    private final JdbcRoomBillingPayerResolver payer=new JdbcRoomBillingPayerResolver(json);
    private final JdbcRoomChargeCoordinator charges;
    JdbcRoomBillingLifecyclePort(DataSource source,LongSupplier ids,Clock clock){
        this(source,ids,clock,XmlGameConfigurationRepository.configured(new ObjectMapper().findAndRegisterModules()));
    }
    JdbcRoomBillingLifecyclePort(DataSource source,LongSupplier ids,Clock clock,XmlGameConfigurationRepository xml){
        this.xmlConfiguration=xml;
        this.source=Objects.requireNonNull(source);this.clock=Objects.requireNonNull(clock);
        charges=payer.createCoordinator(source,new JdbcBillingService(source,ids,clock),new JdbcRoomCostPolicyRepository(source,false,this::xmlPrice),clock);
    }
    private JdbcRoomCostPolicyRepository.XmlPolicy xmlPrice(RoomChargeOperation operation){
        if(operation.gameId()==2999)return new CxXmlPricing(xmlConfiguration,clock).load(operation);
        if(xmlConfiguration==null||!xmlConfiguration.selects(operation.gameId(),operation.playVersion()))return null;
        var game=xmlConfiguration.require(operation.gameId(),operation.regionCode(),operation.playVersion(),"999999.0.0");
        if(!game.configuration().containsKey("xmlGroupData"))return null;
        if(operation.kind()!=RoomChargeOperation.Kind.FIXED||!"ROUND_COUNT".equals(operation.measureKind()))throw new IllegalArgumentException("XML room-card measure is unsupported");
        var ui=(Map<?,?>)game.configuration().get("ui");var costs=(Map<?,?>)ui.get("roomCardCosts");
        int key=Math.addExact(Math.multiplyExact(operation.playerCount(),100),operation.measureValue());
        if(!(costs.get(Integer.toString(key)) instanceof Number n))throw new IllegalArgumentException("missing XML room-card price: "+key);
        long amount=n.longValue();String hash;
        try{hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest((game.sourceHash()+"|"+key+"|"+amount).getBytes(StandardCharsets.UTF_8)));}catch(Exception failure){throw new IllegalStateException(failure);}
        return new JdbcRoomCostPolicyRepository.XmlPolicy(new JdbcRoomCostPolicyRepository.PolicySnapshot(((Number)game.configuration().get("releaseId")).longValue(),((Number)game.configuration().get("indexGeneration")).longValue(),hash,amount,amount,"ROOM_CARD",amount==0?"XML_ROOM_CARD_FREE_V1":null,"XML_ROOM_CARD_BUSINESS_FAILED_REFUND_V1",0),game.sourceHash());
    }
    private interface Work<T>{T apply(Connection c)throws Exception;}
    private <T>T transaction(Work<T> work){try(Connection c=source.getConnection()){
        c.setAutoCommit(false);try{T result=work.apply(c);c.commit();return result;}catch(Exception e){c.rollback();throw e;}
    }catch(Exception e){if(e instanceof RuntimeException x)throw x;throw new IllegalStateException("room billing lifecycle persistence failed",e);}}
    private static SourceKey key(LobbyRoomCreateSaga.Command c){return new SourceKey("HALL_CREATE",c.requestId(),c.requestHash(),c.accountId());}
    @Override public void reserve(LobbyRoomCreateSaga.Command command){
        BoundIntent bound=transaction(c->{
            var key=key(command);var old=bindings.find(c,key,true);
            if(old.isPresent())return old.get();
            if(!command.normalizedRules()||command.ruleRevision()==null)throw new IllegalArgumentException("canonical create rules required");
            JdbcLobbyRepository.authorizeCreateScope(c,command);
            String trustedCode=null;
            if(command.scope().club()&&xmlConfiguration!=null&&xmlConfiguration.selects(command.gameId(),command.playVersion())){
                var xml=xmlConfiguration.require(command.gameId(),command.ruleRevision().classificationRegionCode(),
                        command.playVersion(),command.clientVersion());
                trustedCode=String.valueOf(xml.catalog().get("gameCode"));
            }
            com.aoo.bcg.lobby.AllianceRoomEntryScore.requireNewCreate(c,command,trustedCode);
            var revision=command.ruleRevision();var authority=new AuthorityReference(revision.releaseId(),revision.indexGeneration(),revision.sourceHash(),revision.classificationRegionCode());
            Map<String,Object> schema=publishedSchema(c,command,authority);
            var limits=dimensions(command,schema);
            var subject=new JdbcRoomChargeCoordinator.Subject(command.accountId(),command.accountId(),command.scope().club()?command.scope().clubId():0);
            var charge=payer.resolveCreate(c,new JdbcRoomBillingPayerResolver.Subject(
                    subject.initiatingActorId(),subject.creatorId(),subject.sourceClubId()),command.scope().templateCode(),
                    command.creationOrigin()==LobbyRoomCreateSaga.CreationOrigin.CLUB_TEMPLATE_ENTRY);
            var operation=new RoomChargeOperation(command.roomId(),attempt(command.roomId(),command.requestId()),"CREATE",
                    subject.initiatingActorId(),charge.accountId(),command.gameId(),command.playVersion(),authority.classificationRegionCode(),
                    RoomChargeOperation.Kind.FIXED,charge.context(),charge.mode(),limits.measure(),limits.value(),limits.players(),0);
            return bindings.bind(c,key,new RoomBillingIntent(operation,clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MILLIS)),subject,authority);
        });
        charges.reserve(bound);
    }
    static String attempt(long room,String request){try{var hash=MessageDigest.getInstance("SHA-256");
        for(String part:List.of("CREATE_V1",Long.toString(room),request)){byte[] b=part.getBytes(StandardCharsets.UTF_8);hash.update((b.length+":").getBytes(StandardCharsets.US_ASCII));hash.update(b);}
        return Base64.getUrlEncoder().withoutPadding().encodeToString(hash.digest());
    }catch(Exception e){throw new IllegalStateException(e);}}
    private Map<String,Object> publishedSchema(Connection c,LobbyRoomCreateSaga.Command command,AuthorityReference a)throws Exception{
        if(XmlGameConfigurationRepository.xmlOpening(xmlConfiguration,command.gameId(),command.playVersion())){
            var game=xmlConfiguration.require(command.gameId(),a.classificationRegionCode(),command.playVersion(),command.clientVersion());
            var config=game.configuration();
            if(((Number)config.get("releaseId")).longValue()!=a.releaseId()||((Number)config.get("indexGeneration")).longValue()!=a.indexGeneration()
                    ||!game.sourceHash().equals(a.runtimeSourceHash()))throw new IllegalArgumentException("XML billing configuration revision mismatch");
            return (Map<String,Object>)config.get("rules");
        }

        String sql="SELECT i.rule_validator FROM aoo_compiled_index_active p JOIN aoo_compiled_room_create_index i ON i.game_id=p.game_id AND i.play_version=p.play_version AND i.region_code=p.region_code AND i.release_id=p.release_id AND i.index_generation=p.index_generation JOIN aoo_game_release r ON r.release_id=p.release_id AND r.game_id=p.game_id AND r.play_version=p.play_version WHERE p.game_id=? AND p.play_version=? AND p.region_code=? AND p.release_id=? AND p.index_generation=? AND r.source_hash=? AND r.status='ACTIVE' AND i.lifecycle_state='ACTIVE'";
        try(var q=c.prepareStatement(sql)){q.setInt(1,command.gameId());q.setString(2,command.playVersion());q.setString(3,a.classificationRegionCode());q.setLong(4,a.releaseId());q.setLong(5,a.indexGeneration());q.setString(6,a.runtimeSourceHash());try(var rows=q.executeQuery()){
            if(!rows.next())throw new IllegalArgumentException("current published rule authority missing");
            Map<String,Object> result=json.readValue(rows.getString(1),Map.class);if(rows.next())throw new IllegalArgumentException("published rule authority ambiguous");return result;
        }}
    }
    private record Dimensions(String measure,int value,int players) {}

    private static Dimensions dimensions(LobbyRoomCreateSaga.Command command,Map<String,Object> schema){
        var rules=command.rules();
        if(GameIdentityPolicy.currentByCode(CxRules.GAME_CODE).filter(identity ->
                identity.gameId()==command.gameId() && identity.playVersion().equals(command.playVersion())).isPresent()){
            // 扯旋 uses the validated round-or-duration selection and its fixed
            // seat capacity, not the minimum number of players needed to begin.
            var room=CxRules.from(rules);
            String measure=switch(room.endMode()){
                case PLAYER_TIME,DURATION_MINUTES -> "DURATION_MINUTES";
                default -> "ROUND_COUNT";
            };
            return new Dimensions(measure,room.endValue(),room.maxPlayers());
        }
        var defaults=defaults(schema);
        String measure=Objects.toString(schema.get("roomMeasureKind"),"");
        if(measure.isEmpty()){
            boolean duration=defaults.containsKey("roomDurationMinutes"),rounds=has(defaults,"roundCount","rounds","totalRounds","setCount");
            if(duration==rounds)throw new IllegalArgumentException("unambiguous published create measure required");
            measure=duration?"DURATION_MINUTES":"ROUND_COUNT";
        }
        if(!Set.of("ROUND_COUNT","DURATION_MINUTES").contains(measure))throw new IllegalArgumentException("unsupported create billing time");
        int value=measure.equals("ROUND_COUNT")?positive(rules,defaults,"roundCount","rounds","totalRounds","setCount"):positive(rules,defaults,"roomDurationMinutes");
        int players=positive(rules,defaults,"playerCount","maxPlayers","seatLimit","playerNum");
        return new Dimensions(measure,value,players);
    }
    private static Map<String,Object> defaults(Map<String,Object> schema){if(!(schema.get("fields") instanceof List<?> fields))throw new IllegalArgumentException("published rule fields required");Map<String,Object> result=new HashMap<>();for(Object v:fields)if(v instanceof Map<?,?> m&&m.get("key") instanceof String k&&m.containsKey("defaultValue"))result.put(k,m.get("defaultValue"));return result;}
    private static boolean has(Map<String,?> m,String...keys){for(String k:keys)if(m.containsKey(k))return true;return false;}
    private static int positive(Map<String,Object> rules,Map<String,Object> defaults,String...keys){Object chosen=null;for(String k:keys){Object v=rules.containsKey(k)?rules.get(k):defaults.get(k);if(v!=null){if(chosen!=null&&!chosen.toString().equals(v.toString()))throw new IllegalArgumentException("conflicting billing dimensions");chosen=v;}}try{int n=new java.math.BigDecimal(Objects.toString(chosen,"")).intValueExact();if(n<=0)throw new ArithmeticException();return n;}catch(RuntimeException e){throw new IllegalArgumentException("positive integral billing dimension required");}}
    BoundIntent requireRoom(Connection c,long roomId)throws SQLException{return requireRoom(c,roomId,false);}
    private BoundIntent requireRoom(Connection c,long roomId,boolean ownedAbortCleanup)throws SQLException{
        SourceKey key;
        try(var q=c.prepareStatement("SELECT request_id,request_hash,account_id FROM aoo_room_create_saga WHERE room_id=? FOR UPDATE")){q.setLong(1,roomId);try(var rows=q.executeQuery()){
            if(!rows.next())throw new IllegalStateException("room billing source unknown");key=new SourceKey("HALL_CREATE",rows.getString(1),rows.getString(2),rows.getLong(3));if(rows.next())throw new IllegalStateException("room billing source ambiguous");
        }}
        var bound=bindings.find(c,key,true).orElseThrow(()->new IllegalStateException("room billing binding missing"));
        if(!ownedAbortCleanup&&outcomes.find(c,key,CREATE_ABORTED_BEFORE_COMMIT).isPresent())throw new IllegalStateException("room create producer aborted");return bound;
    }
    void requireCreateSource(BoundIntent bound,String requestId,long creatorId,long gameId,String playVersion) {
        var operation=bound.intent().operation();
        if(!bound.key().requestId().equals(requestId)||creatorId!=bound.key().authenticatedActor()
                ||creatorId!=bound.subject().creatorId()||operation.gameId()!=gameId||!operation.playVersion().equals(playVersion))
            throw new SecurityException("create command does not match durable billing source");
    }
    void requireCommitted(Connection c,BoundIntent bound,RoomRuntimeIdentity identity)throws SQLException {
        verifiedCreation(c,bound,identity);
    }

    // Creation receipts stay byte-for-byte immutable. Only the exact CURRENT identity
    // can refer back to its creation generation, via the proof committed at handover.
    private RoomBillingBusinessOutcome verifiedCreation(Connection c,BoundIntent bound,
                                                        RoomRuntimeIdentity id)throws SQLException {
        var original=outcomes.find(c,bound.key(),CREATE_COMMITTED)
                .orElseThrow(()->new IllegalStateException("create commit receipt unknown"));
        if(id.fencingToken()<original.fencingToken())throw new SecurityException("stale recovery identity");
        sameIdentity(original,creationIdentity(original,id));
        String proof = id.fencingToken()==original.fencingToken() ? null : recoveryProof(original,bound,id.fencingToken());
        try(var q=c.prepareStatement("""
                SELECT i.recovery_commit_proof
                FROM aoo_room_runtime_identity_authority i
                JOIN aoo_room_authority_route a ON a.room_id=i.room_id AND a.fencing_token=i.fencing_token
                WHERE i.room_id=? AND i.room_instance_id=? AND i.lifecycle_epoch=?
                  AND i.fencing_token=? AND i.state_version=? AND i.lifecycle_state='ACTIVE'
                  AND a.last_request_id=? AND a.game_id=? AND a.play_version=?
                  AND a.lifecycle_state IN ('ACTIVE','RECOVERING','FAILED','CREATING')
                FOR UPDATE
                """)) {
            q.setLong(1,original.roomId());q.setString(2,id.roomInstanceId());
            q.setLong(3,id.lifecycleEpoch());q.setLong(4,id.fencingToken());q.setLong(5,id.stateVersion());
            q.setString(6,bound.key().requestId());q.setLong(7,original.gameId());q.setString(8,original.playVersion());
            try(var row=q.executeQuery()) {
                if(!row.next()||!java.util.Objects.equals(proof,row.getString(1)))
                    throw new SecurityException("unproven recovery identity");
            }
        }
        return original;
    }

    private static RoomRuntimeIdentity creationIdentity(RoomBillingBusinessOutcome original,RoomRuntimeIdentity id) {
        return new RoomRuntimeIdentity(id.roomInstanceId(),id.lifecycleEpoch(),original.fencingToken(),id.stateVersion());
    }

    private static String recoveryProof(RoomBillingBusinessOutcome original,BoundIntent bound,long fence) {
        try {
            String value="ROOM_RECOVERY_V1:"+original.hash()+":"+bound.bindingHash()+":"+fence;
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch(java.security.NoSuchAlgorithmException e) {throw new IllegalStateException(e);}
    }

    String nextRecoveryProof(Connection c,BoundIntent bound,RoomRuntimeIdentity current)throws SQLException {
        var original=verifiedCreation(c,bound,current);
        if(outcomes.find(c,bound.key(),CREATE_DESTROYED).isPresent())
            throw new SecurityException("recovery of destroyed creation");
        return recoveryProof(original,bound,Math.addExact(current.fencingToken(),1));
    }

    void snapshotCommitted(Connection c,BoundIntent bound,RoomRuntimeIdentity identity)throws SQLException{
        var old=outcomes.find(c,bound.key(),CREATE_COMMITTED);
        if(old.isPresent()){verifiedCreation(c,bound,identity);return;}
        outcomes.recordCommit(c,bound,outcome(bound,CREATE_COMMITTED,identity));
    }
    private RoomBillingBusinessOutcome outcome(BoundIntent b,RoomBillingBusinessOutcome.EventType type,RoomRuntimeIdentity id){var op=b.intent().operation();return new RoomBillingBusinessOutcome(type,op.roomId(),b.subject().creatorId(),id.roomInstanceId(),id.lifecycleEpoch(),id.fencingToken(),id.stateVersion(),op.gameId(),op.playVersion(),clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MILLIS));}
    private static void sameIdentity(RoomBillingBusinessOutcome o,RoomRuntimeIdentity id){if(!o.roomInstanceId().equals(id.roomInstanceId())||o.lifecycleEpoch()!=id.lifecycleEpoch()||o.fencingToken()!=id.fencingToken()||id.stateVersion()<o.stateVersion())throw new SecurityException("billing committed identity mismatch");}
    void destroy(Connection c,RoomRuntimeIdentityStore identities,long roomId,RoomRuntimeIdentity id,RoomRuntimeIdentityStore.AuditContext audit)throws SQLException{
        var b=requireRoom(c,roomId);var committed=verifiedCreation(c,b,id);
        identities.destroy(c,roomId,id,audit);outcomes.recordDestroy(c,b,outcome(b,CREATE_DESTROYED,creationIdentity(committed,id)));
    }
    void cleanupOwnedCreate(Connection c,RoomRuntimeIdentityStore identities,long roomId,RoomRuntimeIdentity id,String ownedRequestId,RoomRuntimeIdentityStore.AuditContext audit)throws SQLException {
        var bound=requireRoom(c,roomId,true);
        if(!bound.key().requestId().equals(ownedRequestId))throw new SecurityException("owned create source mismatch");
        var committed=outcomes.find(c,bound.key(),CREATE_COMMITTED);
        if(committed.isPresent()){verifiedCreation(c,bound,id);identities.destroy(c,roomId,id,audit);outcomes.recordDestroy(c,bound,outcome(bound,CREATE_DESTROYED,creationIdentity(committed.get(),id)));return;}
        if(outcomes.find(c,bound.key(),CREATE_ABORTED_BEFORE_COMMIT).isEmpty())throw new IllegalStateException("owned cleanup outcome unknown");
        identities.destroy(c,roomId,id,audit);
    }
    @Override public boolean deferWaitingClosure(Connection c,long room,Map<String,Object> receipt) throws Exception {
        if(!(receipt.get("_authorityDeparture") instanceof Map<?,?> stamp))return false;
        // The leave acknowledgement alone cannot authorize a refund. A native waiting
        // roster will consume it after commit and close only if the room remains vacant.
        if(!VacatedWaitingRoom.unreserved(c,room))return true;
        try(var q=c.prepareStatement("""
                SELECT s.state_payload,a.node_id,h.game_id FROM aoo_hall_room h
                JOIN aoo_room_authority_route a ON a.room_id=h.room_id AND a.game_id=h.game_id
                    AND a.play_version=h.play_version AND a.lifecycle_state='ACTIVE'
                    AND a.first_round_started_at IS NULL AND a.lease_expires_at>CURRENT_TIMESTAMP(3)
                JOIN aoo_room_runtime_identity_authority i ON i.room_id=h.room_id
                    AND i.lifecycle_state='ACTIVE' AND i.fencing_token=a.fencing_token
                JOIN aoo_room_snapshot s ON s.room_id=h.room_id AND s.game_id=h.game_id
                    AND s.play_version=h.play_version AND s.release_id=h.release_id
                    AND s.fencing_token=i.fencing_token AND s.state_version=i.state_version
                    AND s.last_event_sequence=s.state_version
                WHERE h.room_id=? AND h.state='OPEN' AND h.scope_type='CLUB' AND h.club_id>0
                    AND i.room_instance_id=? AND i.lifecycle_epoch=? AND i.fencing_token=? AND i.state_version=?
                FOR UPDATE
                """)){
            var id=new RoomRuntimeIdentity(String.valueOf(stamp.get("instance")),
                    Long.parseLong(String.valueOf(stamp.get("epoch"))),Long.parseLong(String.valueOf(stamp.get("fence"))),
                    Long.parseLong(String.valueOf(stamp.get("version"))));
            q.setLong(1,room);q.setString(2,id.roomInstanceId());q.setLong(3,id.lifecycleEpoch());
            q.setLong(4,id.fencingToken());q.setLong(5,id.stateVersion());
            try(var r=q.executeQuery()){
                if(!r.next())throw new IllegalStateException("waiting exit generation changed");
                var state=json.readTree(r.getString(1));
                if(state.path("roomId").asLong(-1)!=room || state.path("stateVersion").asLong(-1)!=id.stateVersion()
                        || !String.valueOf(receipt.get("accountId")).equals(state.path("players").path(String.valueOf(stamp.get("seat"))).asText()))
                    throw new SecurityException("waiting exit seat mismatch");
                if(state.has("mahjongAuthority") || state.has("pdkRuleOptions"))return true;
                // Providers without a mutable waiting roster still need an irreversible
                // route fence. Hall closes the projection in this transaction. Gateway
                // owns completion and billing even if the process stops before its callback.
                if(!FirstSettlementEvidence.unscored(state))return false;
                VacatedWaitingRoom.claimClosedClub(c,r.getString(2),room,id);
                return false;
            }
        }
    }

    // Called under the closing route, identity, rule and snapshot locks.
    // The ordinary personal-table path needs its own complete departure proof.
    static boolean joinedPersonalExit(Connection c,long room,RoomRuntimeIdentity id,long sourceClub,
            String request,boolean started,String historicalBinding,com.fasterxml.jackson.databind.JsonNode state)
            throws SQLException {
        return sourceClub==0 && !started && historicalBinding==null && !c.getAutoCommit()
                && VacatedWaitingRoom.request(room,id.stateVersion()).equals(request)
                && state.path("roomId").asLong(-1)==room
                && state.path("stateVersion").asLong(-1)==id.stateVersion()
                && FirstSettlementEvidence.joinedBeforeDeal(state)
                && VacatedWaitingRoom.departedRoster(c,room,id,state);
    }

    @Override public void onDissolution(Connection c,long room) throws Exception {
        refundBeforeSettlement(c,room,null);
    }

    // A pre-deal roster is additional evidence only for the fenced final club exit.
    // Expiration, historical reconciliation and unrelated callbacks cannot opt into it.
    static boolean joinedClubExit(long room, long version, long club, String request, boolean started,
                                  String historicalBinding) {
        return club>0 && !started && historicalBinding==null
                && VacatedWaitingRoom.closedClubRequest(room,version).equals(request);
    }

    // Only the offline reconciliation caller supplies a pinned historical opening fingerprint.
    JdbcRoomChargeCoordinator.Refund refundBeforeSettlement(Connection c,long room,String expectedBinding) throws Exception {
        if(c.getAutoCommit())throw new IllegalStateException("dissolution transaction required");
        var bound=requireRoom(c,room);
        if(expectedBinding!=null&&!expectedBinding.equals(bound.bindingHash()))
            throw new SecurityException("historical opening binding mismatch");
        var op=bound.intent().operation();
        if(op.roomId()!=room || expectedBinding!=null && op.context()!=RoomChargeOperation.Context.HALL)
            throw new SecurityException("opening billing context mismatch");
        var created=outcomes.find(c,bound.key(),CREATE_COMMITTED).orElseThrow();
        if(outcomes.find(c,bound.key(),CREATE_DESTROYED).isPresent())
            throw new SecurityException("destroy compensation owns this request");
        try(var q=c.prepareStatement("""
                SELECT i.room_instance_id,i.lifecycle_epoch,i.fencing_token,i.state_version,
                       i.recovery_commit_proof,s.state_payload,a.last_request_id,a.first_round_started_at
                FROM aoo_hall_room h JOIN aoo_room_create_saga g ON g.room_id=h.room_id
                    AND g.request_id=? AND g.step='CONFIRMED'
                JOIN aoo_room_authority_route a ON a.room_id=h.room_id AND a.game_id=h.game_id
                    AND a.play_version=h.play_version AND a.lifecycle_state=?
                JOIN aoo_room_runtime_identity_authority i ON i.room_id=h.room_id
                    AND i.lifecycle_state='ACTIVE' AND i.fencing_token=a.fencing_token
                JOIN aoo_room_snapshot s ON s.room_id=h.room_id AND s.game_id=h.game_id
                    AND s.play_version=h.play_version AND s.release_id=h.release_id
                    AND s.fencing_token=i.fencing_token AND s.state_version=i.state_version
                    AND s.last_event_sequence=i.state_version
                JOIN aoo_room_rule_lock l ON l.room_id=h.room_id AND l.game_id=h.game_id
                    AND l.play_version=h.play_version AND l.release_id=h.release_id
                    AND l.index_generation=h.index_generation AND l.region_code=h.classification_region_code
                    AND l.source_hash=? AND l.rule_hash=s.rule_content_hash
                    AND l.component_hash=s.component_content_hash
                WHERE h.room_id=? AND h.state='DISSOLVED'
                    AND h.owner_account_id=? AND h.game_id=? AND h.play_version=?
                    AND h.release_id=? AND h.index_generation=? AND h.classification_region_code=?
                    AND ((?=0 AND h.scope_type='PERSONAL' AND h.club_id IS NULL AND h.club_template_code IS NULL)
                      OR (?>0 AND h.scope_type='CLUB' AND h.club_id=?))
                FOR UPDATE
                """)){
            q.setString(1,bound.key().requestId());q.setString(2,expectedBinding==null?"REMOVING":"REMOVED");
            q.setString(3,bound.authority().runtimeSourceHash());q.setLong(4,room);
            q.setLong(5,created.creatorId());q.setLong(6,op.gameId());q.setString(7,op.playVersion());
            q.setLong(8,bound.authority().releaseId());q.setLong(9,bound.authority().indexGeneration());
            q.setString(10,bound.authority().classificationRegionCode());
            long sourceClub=bound.subject().sourceClubId();
            q.setLong(11,sourceClub);q.setLong(12,sourceClub);q.setLong(13,sourceClub);
            try(var r=q.executeQuery()){
                if(!r.next())throw new SecurityException("unproven room closure");
                var id=new RoomRuntimeIdentity(r.getString(1),r.getLong(2),r.getLong(3),r.getLong(4));
                sameIdentity(created,creationIdentity(created,id));
                String proof=id.fencingToken()==created.fencingToken()?null:recoveryProof(created,bound,id.fencingToken());
                if(id.fencingToken()<created.fencingToken() || !Objects.equals(proof,r.getString(5)))
                    throw new SecurityException("unproven closing generation");
                var state=json.readTree(r.getString(6));
                if(state.path("roomId").asLong(-1)!=room || state.path("ownerId").asLong(-1)!=created.creatorId()
                        || state.path("stateVersion").asLong(-1)!=id.stateVersion()
                        || state.has("gameId") && state.path("gameId").asLong()!=op.gameId()
                        || state.has("playVersion") && !op.playVersion().equals(state.path("playVersion").asText()))
                    throw new SecurityException("closing snapshot mismatch");
                if(expectedBinding!=null && (!VacatedWaitingRoom.request(room,id.stateVersion()).equals(r.getString(7))
                        || r.getTimestamp(8)!=null || !VacatedWaitingRoom.empty(json.readValue(r.getString(6),
                        new com.fasterxml.jackson.core.type.TypeReference<Map<String,Object>>(){}))))
                    throw new SecurityException("historical waiting exit not proven");
                if(FirstSettlementEvidence.joinedBeforeDeal(state)
                        && !joinedClubExit(room,id.stateVersion(),sourceClub,r.getString(7),r.getTimestamp(8)!=null,expectedBinding)
                        && !joinedPersonalExit(c,room,id,sourceClub,r.getString(7),r.getTimestamp(8)!=null,expectedBinding,state)) {
                    if (sourceClub==0 && VacatedWaitingRoom.request(room,id.stateVersion()).equals(r.getString(7)))
                        throw new IllegalStateException("unproven personal waiting exit");
                    return null;
                }
                if(!FirstSettlementEvidence.beforeFirst(c,room,op.playVersion(),state))return null;
                if(sourceClub>0 && !FirstSettlementEvidence.noClubRound(c,room,sourceClub))return null;
            }
        }
        return charges.refundOpening(c,bound,created);
    }

    @Override public void confirm(LobbyRoomCreateSaga.Command command){var proof=transaction(c->{var b=bindings.find(c,key(command),true).orElseThrow();var receipt=outcomes.find(c,b.key(),CREATE_COMMITTED).orElseThrow(()->new IllegalStateException("create outcome unknown"));return Map.entry(b,receipt);});
        charges.confirm(proof.getKey().intent().operation().requestId(),"create:"+attempt(command.roomId(),command.requestId()),new JdbcRoomChargeCoordinator.OutcomeEvidence("create:"+attempt(command.roomId(),command.requestId()),proof.getValue().hash()));
    }
    @Override public void release(LobbyRoomCreateSaga.Command command){var proof=transaction(c->{var b=bindings.find(c,key(command),true);if(b.isEmpty())return null;
        var committed=outcomes.find(c,b.get().key(),CREATE_COMMITTED);
        var receipt=committed.isEmpty()?outcomes.abortBeforeCommit(c,b.get().key()):outcomes.find(c,b.get().key(),CREATE_DESTROYED).orElseThrow(()->new IllegalStateException("committed room destroy outcome unknown"));return Map.entry(b.get(),receipt);});
        if(proof==null)return;
        if(charges.find(proof.getKey().intent().operation().requestId()).isEmpty())return;
        charges.refund(proof.getKey().intent().operation().requestId(),"failed:"+attempt(command.roomId(),command.requestId()),new JdbcRoomChargeCoordinator.RefundEvidence(JdbcRoomChargeCoordinator.RefundCause.BUSINESS_FAILED,"failed:"+attempt(command.roomId(),command.requestId()),proof.getValue().hash()));
    }
}
