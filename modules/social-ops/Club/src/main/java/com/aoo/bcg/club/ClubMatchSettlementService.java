package com.aoo.bcg.club;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Idempotently projects a completed club match into club score, fee-share and record ledgers. */
public final class ClubMatchSettlementService {
    private static final System.Logger LOG = System.getLogger(ClubMatchSettlementService.class.getName());
    private final DataSource source;
    private final ObjectMapper json;
    private final JdbcClubService clubs;
    private final Clock clock;
    private final ClubTerminalFeeWitness terminalWitness;
    private final boolean terminalFeesEnabled;
    private final TerminalFeeAuthorizedRollout approved;
    private final TerminalFeeAuthorizedRollout reservedDomain;

    public ClubMatchSettlementService(DataSource source, ObjectMapper json, Clock clock) {
        this(source,json,clock,TerminalFeeAuthorizedRollout.editingBaseShare(),TerminalFeeAuthorizedRollout.acceptingNewTerminalFees());
    }

    public ClubMatchSettlementService(DataSource source,ObjectMapper json,Clock clock,
                                      TerminalFeeAuthorizedRollout approved,boolean receiving) {
        this.source = Objects.requireNonNull(source);
        this.approved=approved;
        this.json = Objects.requireNonNull(json);
        this.clock = Objects.requireNonNull(clock);
        this.clubs = new JdbcClubService(source, json, clock);
        this.terminalWitness = new ClubTerminalFeeWitness(source,json,approved,receiving);
        this.terminalFeesEnabled=receiving;
        this.reservedDomain=approved==null?TerminalFeeAuthorizedRollout.approved():approved;
    }

    public boolean terminalFeesEnabled(){return terminalFeesEnabled;}

    /** Called only by Gateway's authenticated, fenced room-commit transaction. */
    public boolean stageTerminalFee(Connection tx,long roomId,com.aoo.bcg.gamespi.RoomRuntimeIdentity identity,
                                    String kind,int rounds,int limit,int scale,Map<Long,Long> authoritativeTotals)throws Exception {
        return stageTerminalFee(tx,roomId,identity,()->new TerminalFeeInput(kind,rounds,limit,scale,authoritativeTotals));
    }

    public record TerminalFeeInput(String kind,int rounds,int limit,int scale,Map<Long,Long> totals) { }

    public boolean stageTerminalFee(Connection tx,long roomId,com.aoo.bcg.gamespi.RoomRuntimeIdentity identity,
                                    java.util.function.Supplier<TerminalFeeInput> input)throws Exception{
        return terminalWitness.stage(tx,roomId,identity,input,clock.instant());
    }

    int recoverTerminalFees(int limit) {
        try {
            int applied=0;
            for(long room:terminalWitness.due(limit,clock.instant())){
                try {
                    var proof=terminalWitness.read(room);
                    if(proof==null)throw new IllegalStateException("terminal policy proof missing");
                    var verified = new java.util.concurrent.atomic.AtomicReference<ClubTerminalFeeWitness.Verified>();
                    String key="club-match:"+proof.club()+':'+proof.room();
                    boolean[] committed={false};
                    clubs.updateVerifiedAndProjected(key,proof.club(),tx->verified.set(terminalWitness.verify(tx,proof)),current->{
                        var read=verified.get();
                        var metadata=terminalMetadata(proof,read);
                        // Hall owns public records; ROUND owns all score posting.
                        var next=apply(current,metadata,read.rawScores(),key,false);
                        committed[0]=true;
                        return next;
                    },(tx,next)->{
                        verifyFeeProjection(tx,next,key);
                        terminalWitness.completeVerified(tx,proof);
                    });
                    if(committed[0]) applied++;
                    else terminalWitness.defer(room,clock.instant().plusSeconds(30)); // Cached receipt + still due is auditable and never retried as a debit.
                } catch(Exception pending) {
                    LOG.log(System.Logger.Level.WARNING,"Terminal club fee deferred for room {0}: {1}",room,pending.getClass().getSimpleName());
                    terminalWitness.defer(room,clock.instant().plusSeconds(30));
                }
            }
            return applied;
        } catch(Exception failure) {
            throw new IllegalStateException("terminal club fee recovery failed",failure);
        }
    }

    private static void verifyFeeProjection(Connection tx,JdbcClubService.State next,String key)throws Exception {
        var expected=new LinkedHashMap<String,JdbcClubService.LedgerState>();
        for(var entry:next.ledger()){
            String ledgerKey=entry.businessKey();
            if(!isTerminalLedgerKey(key,ledgerKey))continue;
            if(expected.put(ledgerKey,entry)!=null)throw new IllegalStateException("duplicate terminal fee ledger key");
        }
        try(var q=tx.prepareStatement("""
                SELECT business_key,player_id,amount,reason FROM aoo_club_ledger
                 WHERE club_id=? AND (business_key LIKE ? OR business_key LIKE ? OR business_key LIKE ?)
                """)){
            q.setLong(1,next.id());q.setString(2,key+":fee:%");q.setString(3,key+":share:%");q.setString(4,key+":guarantee:%");
            try(var rs=q.executeQuery()){while(rs.next()){
                var entry=expected.remove(rs.getString(1));
                if(entry==null||entry.playerId()!=rs.getLong(2)||entry.amount().compareTo(rs.getBigDecimal(3))!=0
                        ||!entry.reason().equals(rs.getString(4)))throw new IllegalStateException("terminal fee ledger content mismatch");
            }}
        }
        if(!expected.isEmpty())throw new IllegalStateException("terminal fee ledger projection incomplete");
    }

    private static final int NATIVE_NN_ID=publishedNativeId("quanguo2998","nn-v1.0.0");
    private static final int NATIVE_ZJH_ID=publishedNativeId("quanguo2997","zjh-v1.0.0");

    private static int publishedNativeId(String code,String expectedVersion){
        return com.aoo.bcg.gamespi.GameIdentityPolicy.currentByCode(code)
                .filter(identity->expectedVersion.equals(identity.playVersion()))
                .map(com.aoo.bcg.gamespi.GameIdentityPolicy.PublishedIdentity::gameId).orElse(0);
    }

    // Only explicitly final snapshots backed by a fenced, marked ROUND.
    private static final String NATIVE_CANDIDATE = """
            FROM aoo_room_snapshot s
            JOIN aoo_hall_room h ON h.room_id=s.room_id AND h.game_id=s.game_id AND h.play_version=s.play_version
            JOIN aoo_hall_room_entry_policy p ON p.room_id=s.room_id AND p.club_id=h.club_id AND p.round_points=TRUE
            JOIN aoo_room_runtime_identity_authority a ON a.room_id=s.room_id
                 AND a.state_version=s.state_version AND a.fencing_token=s.fencing_token
            JOIN aoo_club_round_score_receipt r ON r.room_id=s.room_id AND r.room_instance_id=a.room_instance_id
                 AND r.club_id=p.club_id AND r.union_id=p.union_id AND r.play_version=s.play_version
            JOIN aoo_settlement sr ON sr.room_id=s.room_id AND sr.round_no=r.round_no
                 AND sr.settlement_version=r.play_version AND sr.business_id=CONCAT('round:',s.room_id,':',r.round_no,':',r.play_version)
            LEFT JOIN aoo_club_write_idempotency i ON i.scope_key=CONCAT('club-match:',h.club_id,':',s.room_id)
            WHERE h.scope_type='CLUB' AND h.state IN ('OPEN','PLAYING','FINISHED') AND i.scope_key IS NULL
              AND ((JSON_UNQUOTE(JSON_EXTRACT(s.state_payload,'$.roomFinished'))='true'
                    AND JSON_UNQUOTE(JSON_EXTRACT(s.state_payload,'$.roomState'))='FINISHED'
                    AND JSON_EXTRACT(s.state_payload,'$.completedRounds')=r.round_no
                    AND JSON_EXTRACT(s.state_payload,'$.totalRounds')=r.round_no)
                OR (JSON_UNQUOTE(JSON_EXTRACT(s.state_payload,'$.phase'))='FINISHED'
              AND ((h.game_id=%d AND h.play_version='nn-v1.0.0'
                    AND JSON_EXTRACT(s.state_payload,'$.round')=r.round_no
                    AND JSON_EXTRACT(s.state_payload,'$.lastResultRound')=r.round_no
                    AND JSON_EXTRACT(s.state_payload,'$.rules.rounds')=r.round_no)
                OR (h.game_id=%d AND h.play_version='zjh-v1.0.0'
                    AND JSON_UNQUOTE(JSON_EXTRACT(s.state_payload,'$.state'))='FINISHED'
                    AND JSON_EXTRACT(s.state_payload,'$.roundNo')=r.round_no
                    AND JSON_EXTRACT(s.state_payload,'$.rules.totalRounds')=r.round_no))))
            """.formatted(NATIVE_NN_ID,NATIVE_ZJH_ID);

    public int recoverCompletedMatches(int limit) {
        // A sealed receipt is consumed first. Its failure must never become a legacy debit.
        int batch = Math.max(1, Math.min(limit, 256));
        int completed = approved == null ? 0 : recoverTerminalFees(batch);
        List<Long> rooms = new ArrayList<>();
        String sql = "SELECT s.room_id FROM aoo_room_snapshot s JOIN aoo_hall_room h ON h.room_id=s.room_id "
                + "LEFT JOIN aoo_club_write_idempotency i ON i.scope_key=CONCAT('club-match:',h.club_id,':',s.room_id) "
                + "WHERE h.scope_type='CLUB' AND h.club_id IS NOT NULL AND i.scope_key IS NULL "
                + legacyFeeScope()
                + "AND JSON_EXTRACT(s.state_payload,'$.state.finished')=true "
                + "AND CAST(JSON_UNQUOTE(JSON_EXTRACT(s.state_payload,'$.roundNo')) AS UNSIGNED)>="
                + "CAST(JSON_UNQUOTE(JSON_EXTRACT(s.state_payload,'$.roundLimit')) AS UNSIGNED) "
                + "ORDER BY s.captured_at LIMIT ?";
        try (Connection connection = source.getConnection(); PreparedStatement query = connection.prepareStatement(sql)) {
            query.setInt(bindLegacyScope(query,1), batch);
            try (ResultSet rows = query.executeQuery()) { while (rows.next()) rooms.add(rows.getLong(1)); }
        } catch (Exception failure) { throw new IllegalStateException("club match recovery scan failed", failure); }
        int remaining=batch-rooms.size();
        if(remaining>0){
            try(var connection=source.getConnection();
                var query=connection.prepareStatement("SELECT s.room_id "+NATIVE_CANDIDATE+legacyFeeScope()+" ORDER BY s.captured_at LIMIT ?")){
                query.setInt(bindLegacyScope(query,1),remaining);
                try(var rows=query.executeQuery()){
                    while(rows.next()){
                        long room=rows.getLong(1);
                        if(!rooms.contains(room))rooms.add(room);
                    }
                }
            }catch(Exception failure){throw new IllegalStateException("native club match recovery scan failed",failure);}
        }
        // Both scans and the locked metadata re-read apply the same legacyFeeScope.
        for (long roomId : rooms) if (settle(roomId)) completed++;
        return completed;
    }

    boolean settle(long roomId) {
        Metadata metadata = metadata(roomId);
        boolean nativeMatch=metadata==null;
        if(nativeMatch)metadata=nativeMetadata(roomId);
        if(metadata==null)return false;
        Metadata completed=metadata;
        String businessKey="club-match:"+metadata.clubId()+':'+roomId;
        Map<Long,BigDecimal> scores;
        if(nativeMatch){
            // Each invocation has its own holder. Read scores under the same room and
            // receipt locks, before taking the Club wallet lock; not from another connection.
            var verifiedScores=new java.util.concurrent.atomic.AtomicReference<Map<Long,BigDecimal>>();
            try{
                clubs.updateVerified(businessKey,completed.clubId(),connection->{
                    if(approved!=null)approved.verify(connection);
                    lockNativeEvidence(connection,roomId);
                    if(!completed.equals(nativeMetadata(connection,roomId)))throw new NativeEvidenceChanged();
                    verifiedScores.set(scores(connection,roomId,completed.roundNo(),true));
                    if(verifiedScores.get().isEmpty())throw new NativeEvidenceChanged();
                },current->apply(current,completed,verifiedScores.get(),businessKey,true));
            }catch(NativeEvidenceChanged ignored){return false;}
            scores=verifiedScores.get();
        }else{
            scores=scores(roomId,metadata.roundNo(),metadata.scoreScale()>0);
            if(scores.isEmpty())throw new IllegalStateException("completed club room has no settlement scores: "+roomId);
            if(approved==null)clubs.update(businessKey,metadata.clubId(),current->apply(current,completed,scores,businessKey,true));
            else clubs.updateVerified(businessKey,metadata.clubId(),approved::verify,current->apply(current,completed,scores,businessKey,true));
        }
        LOG.log(System.Logger.Level.INFO,
                "[ClubMatchSettlement] roomId={0} clubId={1} rounds={2} feeType={3} scores={4}",
                roomId, metadata.clubId(), metadata.roundNo(), metadata.feeType(), scores);
        return true;
    }

    private JdbcClubService.State apply(JdbcClubService.State state, Metadata metadata,
                                         Map<Long,BigDecimal> scores, String businessKey, boolean appendLegacyRecord) {
        if(metadata.unionId()>0&&(!(state.settings().get("unionId") instanceof Number currentUnion)
                ||currentUnion.longValue()!=metadata.unionId()))
            throw new IllegalStateException("alliance match club changed alliance before fee completion");
        if (!state.members().keySet().containsAll(scores.keySet()))
            throw new IllegalStateException("club match contains a non-member");
        Map<Long, JdbcClubService.MemberExtraState> extras = new LinkedHashMap<>(state.memberExtras());
        List<JdbcClubService.LedgerState> ledger = new ArrayList<>(state.ledger());
        // Verified per-round raw entries are for the archive; the existing room fee
        // conditions are entered in displayed club points, not provider minor units.
        XqpClubFeeCalculator.Result feeResult = price(metadata.feeType(),metadata.conditions(),metadata.scoreScale(),scores,metadata.roundNo());
        LOG.log(System.Logger.Level.INFO,
                "[ClubMatchSettlement] roomId={0} feeType={1} playerCharges={2} distributableFee={3} guarantee={4}",
                metadata.roomId(), metadata.feeType(), feeResult.playerCharges(),
                feeResult.roomFee(), feeResult.guarantee());
        Map<Long, BigDecimal> fees = new LinkedHashMap<>(feeResult.playerCharges());
        // MATCH_SCORE is exclusively the committed Alliance ROUND writer's job.
        // Do not retrospectively charge an unmarked room or an ordinary Club.
        for (long player : scores.keySet()) {
            BigDecimal fee = fees.getOrDefault(player, BigDecimal.ZERO);
            if (fee.signum() > 0) {
                adjust(state, extras, player, fee.negate());
                append(ledger, businessKey + ":fee:" + player, player, fee.negate(), "ENTRY_FEE");
            }
        }
        BigDecimal collected=fees.values().stream().reduce(BigDecimal.ZERO,BigDecimal::add);
        if(collected.compareTo(feeResult.roomFee().add(feeResult.guarantee()))!=0)
            throw new IllegalStateException("inconsistent room fee pools");
        boolean weighted=metadata.feeType()==XqpClubFeeCalculator.RATIO;
        distributePool(state,extras,ledger,businessKey,scores,fees,weighted,feeResult.roomFee(),SharePool.ROOM);
        BigDecimal guarantee=feeResult.guarantee();
        if(!appendLegacyRecord && approved!=null && approved.matchesClub(state)){
            guarantee=distributePool(state,extras,ledger,businessKey,scores,fees,weighted,guarantee,SharePool.GUARANTEE);
        }
        creditOwner(state, extras, ledger, businessKey, guarantee, "ENTRY_FEE_GUARANTEE");
        List<JdbcClubService.MatchState> records = new ArrayList<>(state.records());
        if(appendLegacyRecord){
            Map<Long,Long> integerScores = new LinkedHashMap<>();
            scores.forEach((player, score) -> integerScores.put(player, score.longValueExact()));
            records.add(new JdbcClubService.MatchState(String.valueOf(metadata.roomId()), Map.copyOf(integerScores), clock.instant()));
        }
        Map<String,Object> settings = new LinkedHashMap<>(state.settings());
        settings.put("matchFee." + metadata.roomId(), Map.copyOf(fees));
        return JdbcClubService.copy(state, state.name(), state.status(), state.members(), state.templates(),
                state.tables(), state.invites(), List.copyOf(records), List.copyOf(ledger), Map.copyOf(settings),
                state.applications(), Map.copyOf(extras), state.groupings(), state.roomBans(), state.viewedRooms());
    }

    private Metadata terminalMetadata(ClubTerminalFeeWitness.Row proof,ClubTerminalFeeWitness.Verified evidence)throws Exception{
        Map<?,?> rules=json.readValue(evidence.rules(),Map.class);
        Map<?,?> rule=rules.get("rule") instanceof Map<?,?> value?value:Map.of();
        int type=feeType(rule,rules);
        return new Metadata(proof.room(),proof.club(),proof.rounds(),type,conditions(rule,rules,type),proof.scale(),proof.union());
    }

    JdbcClubService.State expectedTerminalAccounting(ClubTerminalFeeWitness.Row proof,ClubTerminalFeeWitness.Verified evidence,
                                                    JdbcClubService.State booked,String key)throws Exception{
        var historical=JdbcClubService.copy(booked,booked.name(),booked.status(),booked.members(),booked.templates(),booked.tables(),
                booked.invites(),booked.records(),booked.ledger().stream().filter(e->!isTerminalLedgerKey(key,e.businessKey())).toList(),
                booked.settings(),booked.applications(),booked.memberExtras(),booked.groupings(),booked.roomBans(),booked.viewedRooms());
        return apply(historical,terminalMetadata(proof,evidence),evidence.rawScores(),key,false);
    }

    static boolean isTerminalLedgerKey(String key,String ledgerKey) {
        return ledgerKey.startsWith(key+":fee:")||ledgerKey.startsWith(key+":share:")||ledgerKey.startsWith(key+":guarantee:");
    }

    private static XqpClubFeeCalculator.Result price(int type,List<XqpClubFeeCalculator.Condition> conditions,int scale,
                                                     Map<Long,BigDecimal> scores,int completedRounds){
        Map<Long,BigDecimal> normalized=scores;
        if(scale>0){
            var points=new LinkedHashMap<Long,BigDecimal>();var divisor=BigDecimal.valueOf(scale);
            scores.forEach((player,raw)->points.put(player,raw.divide(divisor)));
            normalized=points;
        }
        return XqpClubFeeCalculator.calculate(type,conditions,normalized,completedRounds);
    }

    private enum SharePool { ROOM, GUARANTEE }

    /** Never give the last seat the rounding tail. Return unallocated guarantee to the owner. */
    private BigDecimal distributePool(JdbcClubService.State state,
                                Map<Long, JdbcClubService.MemberExtraState> extras,
                                List<JdbcClubService.LedgerState> ledger, String businessKey,
                                Map<Long,BigDecimal> scores, Map<Long,BigDecimal> fees, boolean weighted,
                                BigDecimal pool, SharePool kind) {
        if (pool.signum() <= 0) return pool;
        BigDecimal denominator = weighted ? scores.values().stream().map(BigDecimal::abs)
                .reduce(BigDecimal.ZERO, BigDecimal::add) : BigDecimal.valueOf(scores.size());
        BigDecimal remainder = pool;
        for (var entry : scores.entrySet()) {
            long player = entry.getKey();
            BigDecimal score = entry.getValue();
            if (!weighted && kind == SharePool.GUARANTEE && (score.signum() <= 0 || !fees.containsKey(player))) continue;
            BigDecimal weight = weighted ? score.abs() : BigDecimal.ONE;
            if (weight.signum() == 0) continue;
            BigDecimal contribution = pool.multiply(weight).divide(denominator, 2, RoundingMode.DOWN);
            if (contribution.signum() == 0) continue;
            BigDecimal unassigned = distribute(state,extras,ledger,businessKey,player,contribution,kind);
            remainder = remainder.subtract(contribution);
            if (kind == SharePool.GUARANTEE) remainder = remainder.add(unassigned);
        }
        if (kind == SharePool.ROOM && remainder.signum() > 0) {
            long owner = state.members().entrySet().stream().filter(e -> "OWNER".equals(e.getValue()))
                    .map(Map.Entry::getKey).findFirst().orElseThrow();
            adjust(state, extras, owner, remainder);
            append(ledger, businessKey + ":share:remainder:" + owner, owner, remainder, "ENTRY_FEE_OWNER_REMAINDER");
        }
        return remainder;
    }

    private void creditOwner(JdbcClubService.State state,
                             Map<Long, JdbcClubService.MemberExtraState> extras,
                             List<JdbcClubService.LedgerState> ledger, String businessKey,
                             BigDecimal amount, String reason) {
        if (amount.signum() <= 0) return;
        long owner = state.members().entrySet().stream().filter(e -> "OWNER".equals(e.getValue()))
                .map(Map.Entry::getKey).findFirst().orElseThrow();
        adjust(state, extras, owner, amount);
        append(ledger, businessKey + ":guarantee:" + owner, owner, amount, reason);
    }

    private BigDecimal distribute(JdbcClubService.State state,
                            Map<Long, JdbcClubService.MemberExtraState> extras,
                            List<JdbcClubService.LedgerState> ledger, String businessKey,
                            long player, BigDecimal fee, SharePool kind) {
        long owner = state.members().entrySet().stream().filter(e -> "OWNER".equals(e.getValue()))
                .map(Map.Entry::getKey).findFirst().orElseThrow();
        BigDecimal allocated = BigDecimal.ZERO;
        BigDecimal entitlement = BigDecimal.ZERO;
        long current = player;
        int depth = 0;
        while (depth++ < state.members().size()) {
            JdbcClubService.MemberExtraState extra = extras.get(current);
            long parent = extra == null ? 0 : extra.upPlayerId();
            if (parent <= 0 || parent == owner || parent == player) break;
            JdbcClubService.MemberExtraState upstream = extras.get(parent);
            if (upstream == null || !state.members().containsKey(parent)) break;
            if (!upstream.promotionManager()) {
                current = parent;
                continue;
            }
            BigDecimal target = kind==SharePool.GUARANTEE
                    ? PromotionBaseShare.amount(state,parent,fee) : shareAmount(state,parent,fee);
            BigDecimal increment = target.subtract(entitlement).max(BigDecimal.ZERO).min(fee.subtract(allocated))
                    .setScale(2, RoundingMode.DOWN);
            entitlement = entitlement.max(target);
            if (increment.signum() > 0) {
                adjust(state, extras, parent, increment, BalanceBucket.SAFE);
                String suffix=kind==SharePool.GUARANTEE ? ":guarantee:share:" : ":share:";
                String reason=kind==SharePool.GUARANTEE ? PromotionBaseShare.REASON : "PROMOTION_SHARE";
                append(ledger,businessKey+suffix+player+':'+parent,parent,increment,reason);
                allocated = allocated.add(increment);
            }
            current = parent;
        }
        BigDecimal remainder = fee.subtract(allocated);
        if (kind == SharePool.ROOM && remainder.signum() > 0) {
            adjust(state, extras, owner, remainder);
            append(ledger, businessKey + ":share:" + player + ':' + owner, owner, remainder, "ENTRY_FEE_OWNER_REMAINDER");
        }
        return remainder;
    }

    private static BigDecimal shareAmount(JdbcClubService.State state, long captain, BigDecimal fee) {
        int type = number(state.settings().get("promotionShareType." + captain));
        BigDecimal value = decimal(state.settings().get("promotionShareValue." + captain));
        if (type == 1) return value.max(BigDecimal.ZERO).min(fee);
        return fee.multiply(value.max(BigDecimal.ZERO).min(BigDecimal.valueOf(100)))
                .movePointLeft(2);
    }

    private enum BalanceBucket { CARRIED, SAFE }

    private static void adjust(JdbcClubService.State state, Map<Long, JdbcClubService.MemberExtraState> extras, long player, BigDecimal delta) {
        adjust(state, extras, player, delta, BalanceBucket.CARRIED);
    }

    private static void adjust(JdbcClubService.State state, Map<Long, JdbcClubService.MemberExtraState> extras,
                               long player, BigDecimal delta, BalanceBucket bucket) {
        if (bucket == BalanceBucket.CARRIED && ClubDispatchService.derivedAllianceOwner(state, player)) return;
        JdbcClubService.MemberExtraState old = extras.getOrDefault(player,
                new JdbcClubService.MemberExtraState("", false, 0, BigDecimal.ZERO,
                        BigDecimal.ZERO, BigDecimal.ZERO, 0));
        extras.put(player, new JdbcClubService.MemberExtraState(old.remarkName(), old.promotionManager(),
                old.upPlayerId(),
                bucket == BalanceBucket.CARRIED ? old.clubCent().add(delta) : old.clubCent(),
                bucket == BalanceBucket.SAFE ? old.caseClubCent().add(delta) : old.caseClubCent(),
                old.warningPoint(), old.eliminatePoint()));
    }

    private void append(List<JdbcClubService.LedgerState> ledger, String key, long player,
                        BigDecimal amount, String reason) {
        if (amount.signum() != 0) ledger.add(new JdbcClubService.LedgerState(key, player, amount, reason, clock.instant()));
    }

    // Preserve both original readers, including pre-cutoff matches. A disabled writer
    // never transfers a sealed or in-cohort room to ordinary snapshot charging.
    private static String legacyFeeScope(){
        return """
                 AND NOT EXISTS (
                    SELECT 1 FROM aoo_hall_room_entry_policy claim
                    WHERE claim.room_id=h.room_id AND (
                      claim.terminal_fee_proof IS NOT NULL OR claim.terminal_fee_due_at IS NOT NULL
                      OR (h.game_id=? AND h.play_version=? AND h.club_id=? AND h.created_at>=?
                          AND claim.round_points=TRUE AND claim.union_id=?)))
                """;
    }

    private int bindLegacyScope(PreparedStatement q,int index)throws java.sql.SQLException{
        q.setInt(index++,ClubTerminalFeeWitness.GAME);
        q.setString(index++,ClubTerminalFeeWitness.VERSION);
        q.setLong(index++,reservedDomain.club());
        q.setTimestamp(index++,java.sql.Timestamp.from(reservedDomain.cutoff()));
        q.setLong(index++,reservedDomain.union());
        return index;
    }

    private Metadata metadata(long roomId) {
        String sql = "SELECT h.club_id,h.rules_json,JSON_EXTRACT(s.state_payload,'$.roundNo'),COALESCE(p.round_points,FALSE),p.union_id "
                + "FROM aoo_hall_room h JOIN aoo_room_snapshot s ON s.room_id=h.room_id "
                + "LEFT JOIN aoo_hall_room_entry_policy p ON p.room_id=h.room_id WHERE h.room_id=? "
                + "AND h.scope_type='CLUB' "
                + legacyFeeScope()
                + "AND JSON_EXTRACT(s.state_payload,'$.state.finished')=true "
                + "AND CAST(JSON_UNQUOTE(JSON_EXTRACT(s.state_payload,'$.roundNo')) AS UNSIGNED)>="
                + "CAST(JSON_UNQUOTE(JSON_EXTRACT(s.state_payload,'$.roundLimit')) AS UNSIGNED)";
        try (Connection connection = source.getConnection(); PreparedStatement query = connection.prepareStatement(sql)) {
            query.setLong(1, roomId);bindLegacyScope(query,2);
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()) return null;
                Map<?,?> rules = json.readValue(row.getString(2), Map.class);
                Map<?,?> rule = rules.get("rule") instanceof Map<?,?> value ? value : Map.of();
                int feeType = number(rule.get("type"));
                if (feeType == 0) feeType = switch (number(rules.get("roomSportsType"))) {
                    case 0 -> XqpClubFeeCalculator.STAGE;
                    case 1 -> XqpClubFeeCalculator.AA;
                    case 2 -> XqpClubFeeCalculator.RATIO;
                    default -> 0;
                };
                List<XqpClubFeeCalculator.Condition> conditions = conditions(rule, rules, feeType);
                int rounds=row.getInt(3);
                int scale=row.getBoolean(4)?confirmedRoundScale(connection,roomId,rounds):0;
                return new Metadata(roomId, row.getLong(1), rounds, feeType, conditions,scale,scale>0?row.getLong(5):0);
            }
        } catch (Exception failure) { throw new IllegalStateException("club match metadata lookup failed", failure); }
    }

    private Metadata nativeMetadata(long roomId){
        try(var c=source.getConnection()){return nativeMetadata(c,roomId);}
        catch(Exception failure){throw new IllegalStateException("native club match metadata lookup failed",failure);}
    }

    private Metadata nativeMetadata(Connection connection,long roomId)throws Exception{
        String sql="SELECT h.club_id,h.rules_json,r.round_no,p.union_id,s.state_payload,h.game_id,"
                +"r.room_instance_id,r.score_scale,h.play_version "+NATIVE_CANDIDATE+legacyFeeScope()+" AND s.room_id=?";
        try(var q=connection.prepareStatement(sql)){
            q.setLong(bindLegacyScope(q,1),roomId);
            try(var row=q.executeQuery()){
                if(!row.next())return null;
                var authority=json.readTree(row.getString(5));
                int round=row.getInt(3);
                if(!genuineNativeResult(authority,row.getInt(6),round))return null;
                int expectedScale=row.getInt(8);
                // All consecutive receipts must still assert the same frozen owner, instance and provider.
                try(var verify=connection.prepareStatement("""
                      SELECT COUNT(*) FROM aoo_club_round_score_receipt
                       WHERE room_id=? AND room_instance_id=? AND club_id=? AND union_id=? AND play_version=? AND score_scale=?
                      """)){
                    verify.setLong(1,roomId);verify.setString(2,row.getString(7));
                    verify.setLong(3,row.getLong(1));verify.setLong(4,row.getLong(4));verify.setString(5,row.getString(9));
                    verify.setInt(6,expectedScale);
                    try(var verified=verify.executeQuery()){if(!verified.next()||verified.getInt(1)!=round)return null;}
                }
                int scale=confirmedRoundScale(connection,roomId,round);
                if(scale!=expectedScale)return null;
                Map<?,?> rules=json.readValue(row.getString(2),Map.class);
                Map<?,?> rule=rules.get("rule") instanceof Map<?,?> value?value:Map.of();
                int type=feeType(rule,rules);
                return new Metadata(roomId,row.getLong(1),round,type,conditions(rule,rules,type),scale,row.getLong(4));
            }
        }
    }

    private static void lockNativeEvidence(Connection tx,long roomId)throws Exception{
        // Match the authoritative round writer: runtime fence, Hall metadata, then snapshot,
        // policy, and then the room's ordered ROUND receipts. Reuse the room lock while
        // reading the immutable raw score rows; take Club wallet locks only afterwards.
        for(String table:List.of("aoo_room_runtime_identity_authority","aoo_hall_room",
                "aoo_room_snapshot","aoo_hall_room_entry_policy","aoo_club_round_score_receipt")){
            String order=table.equals("aoo_club_round_score_receipt")?" ORDER BY round_no":"";
            try(var q=tx.prepareStatement("SELECT room_id FROM "+table+" WHERE room_id=?"+order+" FOR UPDATE")){
                q.setLong(1,roomId);
                try(var rows=q.executeQuery()){
                    if(!rows.next())throw new NativeEvidenceChanged();
                    while(rows.next()){ /* exhaust result so every receipt is locked */ }
                }
            }
        }
    }

    private static final class NativeEvidenceChanged extends RuntimeException {}

    private static boolean genuineNativeResult(com.fasterxml.jackson.databind.JsonNode actor,int game,int round){
        if(round<=0)return false;
        if(actor.path("roomFinished").asBoolean(false) && actor.path("roomState").asText().equals("FINISHED")
                && actor.path("gameId").asInt(-1)==game && actor.path("completedRounds").asInt(-1)==round
                && actor.path("totalRounds").asInt(-1)==round && actor.path("roundNo").asInt(-1)==round
                && actor.path("roundScored").asBoolean(false)) {
            var delta=actor.path("roundScoreDelta");
            var participants=actor.path("players");
            if(!participants.isObject() || participants.size()<2 || !delta.isObject() || delta.size()!=participants.size())return false;
            for(var seat:participants.properties())if(!delta.path(seat.getValue().asText()).isIntegralNumber())return false;
            return true;
        }
        if(!actor.path("phase").asText().equals("FINISHED"))return false;
        var players=actor.path("players");
        if(!players.isObject()||players.size()<2)return false;
        if(game==NATIVE_NN_ID&&NATIVE_NN_ID>0){
            var delta=actor.path("lastResultDelta");
            if(!delta.isObject()||delta.size()!=players.size())return false;
            for(var seat:players.properties())if(!delta.path(seat.getKey()).isIntegralNumber())return false;
            return actor.path("lastSettledAtEpochMillis").asLong()>0;
        }
        if(game==NATIVE_ZJH_ID&&NATIVE_ZJH_ID>0){
            var seats=actor.path("seats");
            if(!seats.isObject()||seats.size()!=players.size())return false;
            int winner=0;
            for(var position:players.properties()){
                var seat=seats.path(position.getKey());
                if(!seat.isObject()||seat.path("cards").size()!=3
                        ||seat.path("playerId").asLong()!=position.getValue().asLong())return false;
                if(seat.path("active").asBoolean())winner++;
            }
            return winner==1;
        }
        return false;
    }

    private static int feeType(Map<?,?> rule,Map<?,?> rules) {
        int type=number(rule.get("type"));
        if(type>0)return type;
        return switch(number(rules.get("roomSportsType"))){
            case 0 -> XqpClubFeeCalculator.STAGE;
            case 1 -> XqpClubFeeCalculator.AA;
            case 2 -> XqpClubFeeCalculator.RATIO;
            default -> 0;
        };
    }

    private static List<XqpClubFeeCalculator.Condition> conditions(Map<?,?> rule, Map<?,?> rules, int feeType) {
        List<XqpClubFeeCalculator.Condition> result = new ArrayList<>();
        if (rule.get("conditions") instanceof List<?> rows) for (Object value : rows) {
            if (value instanceof Map<?,?> row) result.add(new XqpClubFeeCalculator.Condition(
                    decimal(row.get("minWin")), decimal(row.get("cost")), decimal(row.get("bd"))));
        }
        if (!result.isEmpty()) return List.copyOf(result);
        if (feeType == XqpClubFeeCalculator.AA) result.add(new XqpClubFeeCalculator.Condition(BigDecimal.valueOf(-9_999_999),
                decimal(rules.get("roomSportsEveryoneConsume")), decimal(rules.get("prizePool"))));
        else if (feeType == XqpClubFeeCalculator.RATIO) result.add(new XqpClubFeeCalculator.Condition(BigDecimal.valueOf(-9_999_999),
                decimal(rules.get("percentage")), decimal(rules.get("prizePool"))));
        else if (rules.get("bigWinnerConsumeList") instanceof List<?> rows) for (Object value : rows) {
            if (value instanceof Map<?,?> row) result.add(new XqpClubFeeCalculator.Condition(
                    decimal(row.get("winScore")), decimal(row.get("clubCent")),
                    decimal(row.get("clubCentCost"))));
        }
        return List.copyOf(result);
    }

    private static int confirmedRoundScale(Connection connection,long roomId,int rounds)throws Exception{
        try(var q=connection.prepareStatement("""
                SELECT COUNT(*),MIN(round_no),MAX(round_no),MIN(score_scale),MAX(score_scale)
                  FROM aoo_club_round_score_receipt WHERE room_id=?
                """)){
            q.setLong(1,roomId);
            try(var rows=q.executeQuery()){
                if(!rows.next()||rounds<=0||rows.getInt(1)!=rounds||rows.getInt(2)!=1||rows.getInt(3)!=rounds
                        ||rows.getInt(4)!=rows.getInt(5)||(rows.getInt(4)!=1&&rows.getInt(4)!=100))
                    throw new IllegalStateException("alliance match ROUND receipts incomplete");
                return rows.getInt(4);
            }
        }
    }

    private Map<Long, BigDecimal> scores(long roomId, int roundNo,boolean perRound) {
        try(Connection connection=source.getConnection()){
            return scores(connection,roomId,roundNo,perRound);
        }catch(Exception failure){throw new IllegalStateException("club match scores lookup failed",failure);}
    }

    private Map<Long, BigDecimal> scores(Connection connection,long roomId,int roundNo,boolean perRound)throws Exception{
        Map<Long, BigDecimal> result = new LinkedHashMap<>();
        String sql = "SELECT ss.player_id,SUM(ss.score_delta),COUNT(DISTINCT s.round_no) "
                + "FROM aoo_settlement s JOIN aoo_settlement_score ss ON ss.settlement_id=s.settlement_id "
                + (perRound?"JOIN aoo_club_round_score_receipt r ON r.room_id=s.room_id AND r.round_no=s.round_no AND r.play_version=s.settlement_version ":"")
                + "WHERE s.room_id=? " + (perRound?"AND s.business_id=CONCAT('round:',s.room_id,':',r.round_no,':',r.play_version) ":"") + "GROUP BY ss.player_id";
        try (PreparedStatement query = connection.prepareStatement(sql)) {
            query.setLong(1, roomId);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    if (rows.getInt(3) != roundNo) throw new IllegalStateException("club match settlement rounds incomplete");
                    result.put(rows.getLong(1), rows.getBigDecimal(2));
                }
            }
            return Map.copyOf(result);
        }
    }

    private static int number(Object value) { return value instanceof Number number ? number.intValue() : 0; }
    private static BigDecimal decimal(Object value) {
        if (value instanceof BigDecimal decimal) return decimal;
        if (value instanceof Number number) return new BigDecimal(number.toString());
        if (value == null) return BigDecimal.ZERO;
        try { return new BigDecimal(String.valueOf(value)); } catch (NumberFormatException ignored) { return BigDecimal.ZERO; }
    }
    private record Metadata(long roomId, long clubId, int roundNo, int feeType,
                            List<XqpClubFeeCalculator.Condition> conditions,int scoreScale,long unionId) {}
}
