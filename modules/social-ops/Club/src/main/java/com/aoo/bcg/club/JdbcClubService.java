package com.aoo.bcg.club;

import com.aoo.bcg.gamespi.PublishedPdkDisplayBaseScore;
import com.aoo.bcg.gamespi.RoomBaseScoreValue;
import com.aoo.bcg.gamespi.RoomBaseScoreEntryValue;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import javax.sql.DataSource;
import java.sql.*;
import java.time.Clock;
import java.time.Instant;
import java.util.*;
import java.math.BigDecimal;

/** Authoritative Club service. Every command, snapshot and idempotency result commits atomically. */
public final class JdbcClubService {
    public record TemplateState(String id,String name,String game,String rules,int index) {}
    public record TableState(String id,String templateId,String displayName,String status,Instant createdAt) {}
    public record InviteState(String token,long playerId,Instant expiresAt,boolean accepted) {}
    public record MatchState(String roomId,Map<Long,Long> scores,Instant finishedAt) {}
    public record LedgerState(String businessKey,long playerId,BigDecimal amount,String reason,Instant createdAt) {}
    public record ApplicationState(long playerId,String type,String status,Instant createdAt) {}
    // Persisted club snapshots outlive individual runtime releases. Older snapshots
    // may contain retired member fields, so nested member state must be as tolerant
    // as the top-level State record while current writes remain canonical.
    @JsonIgnoreProperties(ignoreUnknown=true)
    public record MemberExtraState(String remarkName,boolean promotionManager,long upPlayerId,BigDecimal clubCent,BigDecimal caseClubCent,BigDecimal warningPoint,int eliminatePoint) {}
    public record GroupingState(long id,List<Long> playerIds) {
        public GroupingState { playerIds=List.copyOf(playerIds==null?List.of():playerIds); }
    }
    public record BanRoomState(boolean all,Set<Long> configIds) {
        public BanRoomState { configIds=Set.copyOf(configIds==null?Set.of():configIds); }
    }
    @JsonIgnoreProperties(ignoreUnknown=true)
    public record State(long id,String name,String status,Map<Long,String> members,List<TemplateState> templates,List<TableState> tables,List<InviteState> invites,List<MatchState> records,List<LedgerState> ledger,Map<String,Object> settings,List<ApplicationState> applications,Map<Long,MemberExtraState> memberExtras,List<GroupingState> groupings,Map<Long,BanRoomState> roomBans,Set<String> viewedRooms) {
        public State {
            members=Map.copyOf(members==null?Map.of():members);
            templates=List.copyOf(templates==null?List.of():templates);
            tables=List.copyOf(tables==null?List.of():tables);
            invites=List.copyOf(invites==null?List.of():invites);
            records=List.copyOf(records==null?List.of():records);
            ledger=List.copyOf(ledger==null?List.of():ledger);
            settings=Map.copyOf(settings==null?Map.of():settings);
            applications=List.copyOf(applications==null?List.of():applications);
            memberExtras=Map.copyOf(memberExtras==null?Map.of():memberExtras);
            groupings=List.copyOf(groupings==null?List.of():groupings);
            roomBans=Map.copyOf(roomBans==null?Map.of():roomBans);
            viewedRooms=Set.copyOf(viewedRooms==null?Set.of():viewedRooms);
        }
    }
    private final DataSource source; private final ObjectMapper json; private final Clock clock;
    public JdbcClubService(DataSource source,ObjectMapper json,Clock clock){this.source=Objects.requireNonNull(source);this.json=Objects.requireNonNull(json);this.clock=Objects.requireNonNull(clock);}

    public State create(String key,long id,long owner,String name){return create(key,id,owner,name,null);}
    public State create(String key,long id,long owner,String name,TransactionStep beforeCommit){return transactionWithConnection(key,id,(connection,c)->{if(c!=null)throw new IllegalStateException("club exists");if(id<=0||owner<=0||name==null||name.isBlank())throw new IllegalArgumentException("invalid club");if(beforeCommit!=null)beforeCommit.apply(connection);return new State(id,name.strip(),"ACTIVE",Map.of(owner,"OWNER"),List.of(),List.of(),List.of(),List.of(),List.of(),Map.of("showOnlinePlayerNum",1),List.of(),Map.of(),List.of(),Map.of(),Set.of());});}
    public record CreationPayment(long roomCard, int policyVersion, String policyHash) { }
    public record CreationResult(State state, CreationPayment payment) { }
    public record CreationReceipt(String fingerprint, CreationResult result) { }
    @FunctionalInterface public interface CreationCharge { CreationPayment apply(Connection connection) throws Exception; }

    /** A unique uncommitted claim serializes replay before policy and balance evaluation. */
    public CreationResult createOnce(String key, String fingerprint, long owner, String name,
            java.util.function.LongSupplier circleIds, CreationCharge charge) {
        required(key); required(fingerprint); required(name);
        if (owner <= 0) throw new IllegalArgumentException("invalid club owner");
        Objects.requireNonNull(circleIds); Objects.requireNonNull(charge);
        for (int attempt = 0; attempt < 16; attempt++) {
            try (Connection connection = source.getConnection()) {
                connection.setAutoCommit(false);
                try {
                    String cached = idempotency(connection, key, false);
                    if (cached != null) { var replay = creationReplay(cached, fingerprint); connection.commit(); return replay; }
                    try (PreparedStatement claim = connection.prepareStatement(
                            "INSERT INTO aoo_club_write_idempotency(scope_key,response_json,created_at) VALUES(?,?,?)")) {
                        claim.setString(1, key); claim.setString(2, "{}");
                        claim.setTimestamp(3, Timestamp.from(clock.instant()));
                        try { claim.executeUpdate(); }
                        catch (SQLException conflict) {
                            connection.rollback();
                            if (!constraintConflict(conflict)) throw conflict;
                            String winner = idempotency(connection, key, false);
                            if (winner == null) throw conflict;
                            var replay = creationReplay(winner, fingerprint); connection.commit(); return replay;
                        }
                    }
                    long id = circleIds.getAsLong();
                    if (id < 100000 || id > 999999) throw new IllegalArgumentException("invalid club identity");
                    CreationPayment payment = Objects.requireNonNull(charge.apply(connection));
                    State state = new State(id, name.strip(), "ACTIVE", Map.of(owner, "OWNER"), List.of(),
                            List.of(), List.of(), List.of(), List.of(), Map.of("showOnlinePlayerNum", 1),
                            List.of(), Map.of(), List.of(), Map.of(), Set.of());
                    String stateJson = json.writeValueAsString(state);
                    try (PreparedStatement insert = connection.prepareStatement(
                            "INSERT INTO aoo_club_state(club_id,state_json,row_version,updated_at) VALUES(?,?,1,?)")) {
                        insert.setLong(1, id); insert.setString(2, stateJson);
                        insert.setTimestamp(3, Timestamp.from(clock.instant()));
                        try { insert.executeUpdate(); }
                        catch (SQLException conflict) {
                            if (!constraintConflict(conflict)) throw conflict;
                            connection.rollback();
                            continue; // Only a circle identity insert collision is retried; no UPDATE of another circle.
                        }
                    }
                    syncMemberProjection(connection, state); syncLedgerProjection(connection, state);
                    CreationResult result = new CreationResult(state, payment);
                    String receipt = json.writeValueAsString(new CreationReceipt(fingerprint, result));
                    try (PreparedStatement update = connection.prepareStatement(
                            "UPDATE aoo_club_write_idempotency SET response_json=? WHERE scope_key=?")) {
                        update.setString(1, receipt); update.setString(2, key);
                        if (update.executeUpdate() != 1) throw new IllegalStateException("club creation claim lost");
                    }
                    connection.commit(); return result;
                } catch (Exception failure) {
                    connection.rollback();
                    if (failure instanceof RuntimeException runtime) throw runtime;
                    throw new IllegalStateException("club creation transaction failed", failure);
                } finally { connection.setAutoCommit(true); }
            } catch (SQLException failure) { throw new IllegalStateException("club creation transaction failed", failure); }
        }
        throw new IllegalStateException("club identity allocation exhausted");
    }

    private CreationResult creationReplay(String cached, String fingerprint) throws Exception {
        CreationReceipt receipt = json.readValue(cached, CreationReceipt.class);
        if (!fingerprint.equals(receipt.fingerprint())) throw new IllegalArgumentException("club creation request parameters changed");
        if (receipt.result() == null || receipt.result().state() == null || receipt.result().payment() == null)
            throw new IllegalStateException("club creation receipt is invalid");
        return receipt.result();
    }
    private static boolean constraintConflict(SQLException failure) {
        return "23505".equals(failure.getSQLState())
                || ("23000".equals(failure.getSQLState()) && failure.getErrorCode() == 1062);
    }

    public State saveTemplate(String key,long id,long actor,String templateId,String name,String game,String rules) {
        return saveTemplate(key,id,actor,templateId,name,game,rules,null);
    }

    /** A removed/stale edit may never turn into a new template. */
    State editTemplate(String key,long id,long actor,TemplateState expected,String name,String game,String rules) {
        Objects.requireNonNull(expected);
        if (expected.index() <= 0) throw new IllegalArgumentException("invalid edit template index");
        return saveTemplate(key,id,actor,expected.id(),name,game,rules,expected);
    }

    private State saveTemplate(String key,long id,long actor,String templateId,String name,String game,String rules,TemplateState expected) {
        return transaction(key,id,c->{
            requireManager(c,actor);
            List<TemplateState> templates=new ArrayList<>(c.templates());
            int at=-1;
            for(int i=0;i<templates.size();i++) if(templates.get(i).id().equals(templateId)) { at=i; break; }
            if (expected != null && (at < 0 || !templates.get(at).equals(expected)))
                throw new IllegalStateException("房间配置已变化，请刷新后再编辑");
            int index=at<0 ? nextTemplateIndex(c) : templates.get(at).index();
            TemplateState value=new TemplateState(required(templateId),Objects.requireNonNullElse(name,"").strip(),
                    required(game),validatedTemplateRules(game,Objects.requireNonNullElse(rules,"{}")),index);
            Map<String,Object> settings=new LinkedHashMap<>(c.settings());
            if(at<0) {
                templates.add(value);
                settings.put("templateLastIndex",index);
                settings.put("templateStatus."+index,0);
            } else templates.set(at,value); // Editing must keep the manager's existing status.
            return copy(c,c.name(),c.status(),c.members(),templates,c.tables(),c.invites(),c.records(),c.ledger(),
                    settings,c.applications(),c.memberExtras(),c.groupings(),c.roomBans(),c.viewedRooms());
        });
    }

    @SuppressWarnings("unchecked")
    private String validatedTemplateRules(String game,String rules){
        boolean usesBaseScoreAlias="1000".equals(game) || "2001".equals(game)
                || "mahjong1000".equalsIgnoreCase(game) || "chengdu2001".equalsIgnoreCase(game);
        boolean ordinaryPdk=PublishedPdkDisplayBaseScore.ordinaryCurrent(game);
        if (!usesBaseScoreAlias && !ordinaryPdk) return rules;
        try {
            Map<String,Object> values=json.readerFor(LinkedHashMap.class)
                    .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).readValue(rules);
            if(values==null||!values.containsKey("baseScoreDisplay"))return rules;
            if(ordinaryPdk && !PublishedPdkDisplayBaseScore.configured())
                throw new IllegalArgumentException("该玩法尚未开放可编辑底分");
            if(values.containsKey("scoreScale") || (ordinaryPdk && values.containsKey("baseScore")))
                throw new IllegalArgumentException("模板不能同时指定显示底分和游戏计分字段");
            BigDecimal display=RoomBaseScoreValue.decimal(RoomBaseScoreEntryValue.minorUnits(values.get("baseScoreDisplay")));
            values.put("baseScoreDisplay",display);
            if(usesBaseScoreAlias) values.put("baseScore",display); // Only Chengdu legacy display alias; never trusted.
            return json.writeValueAsString(values);
        } catch(com.fasterxml.jackson.core.JsonProcessingException invalid){
            throw new IllegalArgumentException("无效的房间模板规则",invalid);
        }
    }

    private static int nextTemplateIndex(State club) {
        int last=club.templates().stream().mapToInt(TemplateState::index).max().orElse(0);
        last=Math.max(last,storedTemplateIndex(club.settings().get("templateLastIndex")));
        last=Math.max(last,storedTemplateIndex(club.settings().get("unionTemplateStartIndex")));
        // Legacy deletions could leave per-index status and scope behind. These
        // indices are reserved even when the corresponding template is gone.
        for(String key:club.settings().keySet()) {
            if(key.startsWith("templateStatus.")||key.startsWith("templateScope.")) {
                last=Math.max(last,storedTemplateIndex(key.substring(key.indexOf('.')+1)));
            }
        }
        return Math.incrementExact(last);
    }

    private static int storedTemplateIndex(Object value) {
        try { return value==null ? 0 : Integer.parseInt(value.toString()); }
        catch(NumberFormatException ignored) { return 0; }
    }
    public State createTable(String key,long id,long actor,String tableId,String templateId){return transaction(key,id,c->{requireManager(c,actor);TemplateState template=c.templates().stream().filter(t->t.id().equals(templateId)).findFirst().orElseThrow(()->new IllegalStateException("template missing"));if(c.tables().stream().anyMatch(t->t.id().equals(tableId)))throw new IllegalStateException("table exists");List<TableState> tables=new ArrayList<>(c.tables());tables.add(new TableState(required(tableId),templateId,template.index()+". "+template.name(),"OPEN",clock.instant()));return copy(c,c.status(),c.members(),c.templates(),List.copyOf(tables),c.invites(),c.records(),c.ledger());});}
    public State dissolve(String key,long id,long actor){return transaction(key,id,c->{requireOwner(c,actor);if(c.tables().stream().anyMatch(t->t.status().equals("PLAYING")))throw new IllegalStateException("active game");return copy(c,"DISSOLVED",c.members(),c.templates(),c.tables(),c.invites(),c.records(),c.ledger());});}
    public InviteState invite(String key,long id,long actor,long player,long ttl){State result=transaction(key,id,c->{requireManager(c,actor);if(c.members().containsKey(player)||ttl<1||ttl>604800)throw new IllegalArgumentException("invalid invite");InviteState value=new InviteState(UUID.randomUUID().toString(),player,clock.instant().plusSeconds(ttl),false);List<InviteState> invites=new ArrayList<>(c.invites());invites.add(value);return copy(c,c.status(),c.members(),c.templates(),c.tables(),List.copyOf(invites),c.records(),c.ledger());});return result.invites().stream().filter(i->i.playerId()==player).reduce((a,b)->b).orElseThrow();}
    public State addInvitedMember(String key,long id,long actor,long player){return updateMembership(key,id,ClubMemberLifecycle.Kind.JOIN_INVITED,player,actor,c->{requireManager(c,actor);return addInvitedMember(c,actor,player);});}
    public State addPromotionInvitedMember(String key,long id,long actor,long player){return updateMembership(key,id,ClubMemberLifecycle.Kind.JOIN_INVITED,player,actor,c->{requirePromotionInvitePermission(c,actor);return addInvitedMember(c,actor,player);});}
    public State acceptInvite(String key,long id,long player,String token){return updateMembership(key,id,ClubMemberLifecycle.Kind.JOIN_ACCEPTED,player,player,c->{InviteState found=c.invites().stream().filter(i->i.token().equals(token)&&i.playerId()==player&&!i.accepted()&&i.expiresAt().isAfter(clock.instant())).findFirst().orElseThrow(()->new IllegalStateException("invalid invite"));Map<Long,String> members=new LinkedHashMap<>(c.members());members.putIfAbsent(player,"MEMBER");List<InviteState> invites=c.invites().stream().map(i->i==found?new InviteState(i.token(),i.playerId(),i.expiresAt(),true):i).toList();return copy(c,c.status(),Map.copyOf(members),c.templates(),c.tables(),invites,c.records(),c.ledger());});}
    public record RoleWrite(State state, boolean changed) {}
    public State setRole(String key,long id,long actor,long player,String role) {
        return setRoleWithChange(key,id,actor,player,role).state();
    }
    public RoleWrite setRoleWithChange(String key,long id,long actor,long player,String role) {
        // The transaction skips the mutation on an idempotent replay.
        boolean[] changed = {false};
        State state = transaction(key,id,c->{
            requireOwner(c,actor);
            if(player==actor||"OWNER".equals(role)||(!"ADMIN".equals(role)&&!"MEMBER".equals(role))||!c.members().containsKey(player))
                throw new IllegalArgumentException("invalid role");
            Map<Long,String> members=new LinkedHashMap<>(c.members());
            changed[0] = !Objects.equals(members.put(player,role),role);
            return copy(c,c.status(),Map.copyOf(members),c.templates(),c.tables(),c.invites(),c.records(),c.ledger());
        });
        return new RoleWrite(state,changed[0]);
    }
    ClubKickTransfer previewKick(long id,long actor,long player,long waitingRoom) {
        try(var tx=source.getConnection()){
            State club=load(tx,id,false);
            requireManager(club,actor);
            return ClubKickTransfer.prepare(tx,club,actor,player,false,waitingRoom);
        } catch(SQLException e){throw new IllegalStateException("暂时无法确认成员结算状态",e);}
    }

    public State kick(String key,long id,long actor,long player){
        return kick(key,id,actor,player,Map.of());
    }

    State kick(String request,long id,long actor,long player,Map<String,Object> confirmation) {
        String identity=id+":"+actor+":"+player+":"+required(request);
        String key="member-kick:"+UUID.nameUUIDFromBytes(identity.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        ClubKickTransfer[] transfer=new ClubKickTransfer[1];
        return transactionWithConnection(key,id,tx->requireManager(load(tx,id,true),actor),(tx,club)->{
            if(!club.members().containsKey(player))return club;
            var plan=ClubKickTransfer.prepare(tx,club,actor,player,true,0);
            plan.confirm(confirmation);
            transfer[0]=plan;
            Instant now=clock.instant();
            return ClubMemberLifecycle.record(club,plan.remove(club,key,now),
                    ClubMemberLifecycle.Kind.REMOVED,player,actor,now);
        },(tx,next)->{
            if(transfer[0]!=null)transfer[0].verify(tx,id,key);
        },null);
    }

    public State kickAfterRoomAuthority(String key,long id,long actor,long player){
        return kick(key,id,actor,player);
    }
    public State transition(String key,long id,long actor,String roomId,String next){return transaction(key,id,c->{requireManager(c,actor);List<TableState> tables=new ArrayList<>(c.tables());int at=-1;for(int i=0;i<tables.size();i++)if(tables.get(i).id().equals(roomId)){at=i;break;}if(at<0)throw new IllegalStateException("room missing");TableState old=tables.get(at);boolean valid=(old.status().equals("OPEN")&&(next.equals("PLAYING")||next.equals("DISSOLVED")))||(old.status().equals("PLAYING")&&(next.equals("FINISHED")||next.equals("DISSOLVED")));if(!valid)throw new IllegalStateException("invalid room transition");tables.set(at,new TableState(old.id(),old.templateId(),old.displayName(),next,old.createdAt()));return copy(c,c.status(),c.members(),c.templates(),List.copyOf(tables),c.invites(),c.records(),c.ledger());});}
    public State finishMatch(String key,long id,long actor,String roomId,Map<Long,Integer> scores){return transaction(key,id,c->{requireManager(c,actor);if(scores==null||scores.isEmpty()||!c.members().keySet().containsAll(scores.keySet())||scores.values().stream().mapToLong(Integer::longValue).sum()!=0)throw new IllegalArgumentException("scores must balance");List<TableState> tables=new ArrayList<>(c.tables());int at=-1;for(int i=0;i<tables.size();i++)if(tables.get(i).id().equals(roomId)){at=i;break;}if(at<0||!tables.get(at).status().equals("PLAYING"))throw new IllegalStateException("room not playing");TableState old=tables.get(at);tables.set(at,new TableState(old.id(),old.templateId(),old.displayName(),"FINISHED",old.createdAt()));List<MatchState> records=new ArrayList<>(c.records());Map<Long,Long> widened=new LinkedHashMap<>();scores.forEach((player,score)->widened.put(player,score.longValue()));records.add(new MatchState(roomId,Map.copyOf(widened),clock.instant()));return copy(c,c.status(),c.members(),c.templates(),List.copyOf(tables),c.invites(),List.copyOf(records),c.ledger());});}
    public State postLedger(String key,long id,long actor,long player,BigDecimal amount,String reason){return transaction(key,id,c->{requireManager(c,actor);if(!c.members().containsKey(player)||amount==null||amount.signum()==0)throw new IllegalArgumentException("invalid ledger");List<LedgerState> ledger=new ArrayList<>(c.ledger());ledger.add(new LedgerState(key,player,amount,required(reason),clock.instant()));return copy(c,c.status(),c.members(),c.templates(),c.tables(),c.invites(),c.records(),List.copyOf(ledger));});}
    Optional<State> findById(long id) {
        try (Connection connection = source.getConnection()) {
            return Optional.ofNullable(load(connection, id, false));
        } catch (SQLException failure) {
            throw new IllegalStateException("club read failed", failure);
        }
    }
    public State get(long id){try(Connection c=source.getConnection()){State state=load(c,id,false);if(state==null)throw new IllegalStateException("club unavailable");return state;}catch(SQLException e){throw new IllegalStateException("club read failed",e);}}
    public State update(String key,long id,StateEditor editor){return transaction(key,id,c->{active(c);State next=Objects.requireNonNull(editor.apply(c),"club state editor returned null");if(next.id()!=c.id())throw new IllegalArgumentException("club identity cannot change");return next;});}
    State updateMembership(String key,long id,ClubMemberLifecycle.Kind kind,long target,long operator,StateEditor editor){
        return update(key,id,current->ClubMemberLifecycle.record(current,editor.apply(current),kind,target,operator,clock.instant()));
    }
    record UnionJoinAuditUpdate(State ownerClub, State applicantClub) {}

    @FunctionalInterface
    interface UnionJoinEditor {
        UnionJoinAuditUpdate apply(Connection tx,State owner,State applicant) throws Exception;
    }

    /** Invitations and approvals lock both clubs and commit their receipt and notification together. */
    State updateUnionJoinAudit(String key, long ownerClubId, long applicantClubId,
                              java.util.function.Consumer<State> authorize,
                              UnionJoinEditor edit) {
        return updateUnionPair(key,ownerClubId,applicantClubId,authorize,edit,(tx,next)->{});
    }

    State updateUnionPair(String key,long ownerClubId,long applicantClubId,
                          java.util.function.Consumer<State> authorize,UnionJoinEditor edit,
                          ClubProjectionVerification projected) {
        return transactionWithConnection(key, ownerClubId, tx -> {
            State owner = load(tx, ownerClubId, true);
            active(owner);
            // Even a cached request must still hold the current union authorization.
            authorize.accept(owner);
        }, (tx, owner) -> {
            State applicant = load(tx, applicantClubId, true);
            UnionJoinAuditUpdate result = edit.apply(tx, owner, applicant);
            if (applicant == null || result.ownerClub().id() != ownerClubId
                    || result.applicantClub().id() != applicantClubId) {
                throw new IllegalArgumentException("club identity cannot change");
            }
            if (result.applicantClub() != applicant) {
                State updated = ClubMessageChanges.capture(applicant,result.applicantClub(),clock.instant());
                save(tx, updated, json.writeValueAsString(updated));
            }
            return result.ownerClub();
        },projected,null);
    }

    public List<State> list(){try(Connection c=source.getConnection();PreparedStatement q=c.prepareStatement("SELECT state_json FROM aoo_club_state ORDER BY updated_at DESC,club_id DESC")){List<State> out=new ArrayList<>();try(ResultSet rows=q.executeQuery()){while(rows.next())out.add(json.readValue(rows.getString(1),State.class));}return List.copyOf(out);}catch(Exception e){throw new IllegalStateException("club list failed",e);}}

    /** Apply one already-verified same-club round in the room transaction. */
    public void applyVerifiedRound(Connection tx,long clubId,long unionId,String businessKey,
                                   Map<Long,BigDecimal> scores) throws Exception {
        State state=load(tx,clubId,true);
        if(state==null||!"ACTIVE".equals(state.status())
                ||!(state.settings().get("unionId") instanceof Number currentUnion)
                ||currentUnion.longValue()!=unionId||!state.members().keySet().containsAll(scores.keySet()))
            throw new IllegalStateException("alliance round club membership changed");
        Map<Long,MemberExtraState> extras=new LinkedHashMap<>(state.memberExtras());
        List<LedgerState> ledger=new ArrayList<>(state.ledger());
        List<LedgerState> newEntries=new ArrayList<>();
        Instant at=clock.instant();
        for(var score:scores.entrySet()){
            BigDecimal amount=score.getValue();
            if(amount.signum()==0)continue;
            long player=score.getKey();
            MemberExtraState old=extras.getOrDefault(player,new MemberExtraState("",false,0,
                    BigDecimal.ZERO,BigDecimal.ZERO,BigDecimal.ZERO,0));
            // The owner's balance moves with everyone else's allocations, not a shadow wallet.
            if (!ClubDispatchService.derivedAllianceOwner(state, player))
                extras.put(player,new MemberExtraState(old.remarkName(),old.promotionManager(),old.upPlayerId(),
                        old.clubCent().add(amount),old.caseClubCent(),old.warningPoint(),old.eliminatePoint()));
            var entry=new LedgerState(businessKey+":"+player,player,amount,"MATCH_SCORE",at);
            newEntries.add(entry);ledger.add(entry);
        }
        if(newEntries.isEmpty())return;
        State next=copy(state,state.name(),state.status(),state.members(),state.templates(),state.tables(),state.invites(),
                state.records(),List.copyOf(ledger),state.settings(),state.applications(),Map.copyOf(extras),
                state.groupings(),state.roomBans(),state.viewedRooms());
        try(var q=tx.prepareStatement("UPDATE aoo_club_state SET state_json=?,row_version=row_version+1,updated_at=? WHERE club_id=?")){
            q.setString(1,json.writeValueAsString(next));q.setTimestamp(2,Timestamp.from(at));q.setLong(3,clubId);
            if(q.executeUpdate()!=1)throw new IllegalStateException("alliance round club state was lost");
        }
        try(var q=tx.prepareStatement("INSERT INTO aoo_club_ledger(club_id,business_key,player_id,amount,reason,created_at) VALUES(?,?,?,?,?,?)")){
            for(var entry:newEntries){
                q.setLong(1,clubId);q.setString(2,entry.businessKey());q.setLong(3,entry.playerId());
                q.setBigDecimal(4,entry.amount());q.setString(5,entry.reason());q.setTimestamp(6,Timestamp.from(at));q.addBatch();
            }
            q.executeBatch();
        }
    }

    @FunctionalInterface
    interface ClubUpdateVerification { void verify(Connection tx) throws Exception; }

    /** Verify fenced external evidence before locking and changing its Club wallet state. */
    State updateVerified(String key,long clubId,ClubUpdateVerification verification,StateEditor editor){
        return transactionWithConnection(key,clubId,verification,(tx,current)->{
            active(current);
            State next=Objects.requireNonNull(editor.apply(current));
            if(next.id()!=current.id())throw new IllegalArgumentException("club identity cannot change");
            return next;
        });
    }

    @FunctionalInterface
    interface ClubProjectionVerification { void verify(Connection tx,State next) throws Exception; }

    /** Terminal fee requires the durable ledger projection in the wallet transaction. */
    State updateVerifiedAndProjected(String key,long clubId,ClubUpdateVerification verification,
                                     StateEditor editor,ClubProjectionVerification projected){
        return transactionWithConnection(key,clubId,verification,(tx,current)->{
            active(current);
            State next=Objects.requireNonNull(editor.apply(current));
            if(next.id()!=current.id())throw new IllegalArgumentException("club identity cannot change");
            return next;
        },projected,ClubTerminalFeeWitness.PENDING);
    }

    private State transaction(String key,long clubId,Mutation mutation){return transactionWithConnection(key,clubId,(connection,state)->mutation.apply(state));}
    private State transactionWithConnection(String key,long clubId,ConnectionMutation mutation){
        return transactionWithConnection(key,clubId,tx->{},mutation);
    }
    private State transactionWithConnection(String key,long clubId,ClubUpdateVerification verification,ConnectionMutation mutation){
        return transactionWithConnection(key,clubId,verification,mutation,(tx,next)->{},null);
    }
    private State transactionWithConnection(String key,long clubId,ClubUpdateVerification verification,
                                             ConnectionMutation mutation,ClubProjectionVerification projected,
                                             String reservation) {
        if (key==null || key.isBlank()) throw new IllegalArgumentException("idempotency key required");
        try (Connection connection=source.getConnection()) {
            connection.setAutoCommit(false);
            try {
                verification.verify(connection);
                String cached=idempotency(connection,key,true);
                if (cached!=null && !cached.equals(reservation)) {
                    State result=json.readValue(cached,State.class);
                    connection.commit();
                    return result;
                }
                if (reservation!=null && cached==null) throw new IllegalStateException("terminal reservation missing");
                State current=load(connection,clubId,true);
                State next=ClubMessageChanges.capture(current,mutation.apply(connection,current),clock.instant());
                String payload=json.writeValueAsString(next);
                save(connection,next,payload);
                projected.verify(connection,next);
                String sql=reservation==null
                        ? "INSERT INTO aoo_club_write_idempotency(response_json,created_at,scope_key) VALUES(?,?,?)"
                        : "UPDATE aoo_club_write_idempotency SET response_json=?,created_at=? WHERE scope_key=? AND response_json=?";
                try (var q=connection.prepareStatement(sql)) {
                    q.setString(1,payload);
                    q.setTimestamp(2,Timestamp.from(clock.instant()));
                    q.setString(3,key);
                    if (reservation!=null) q.setString(4,reservation);
                    if (q.executeUpdate()!=1) throw new IllegalStateException("idempotency commit failed");
                }
                connection.commit();
                return next;
            } catch (Exception e) {
                connection.rollback();
                if(e instanceof RuntimeException r) throw r;
                throw new IllegalStateException("club transaction failed",e);
            } finally {
                connection.setAutoCommit(true);
            }
        } catch(SQLException e) {throw new IllegalStateException("club transaction failed",e);}
    }
    State lockClub(Connection tx,long id) throws SQLException {
        State state=load(tx,id,true);
        active(state);
        return state;
    }
    // Cursor writes must not create ledger projections, idempotency snapshots or reorder clubs.
    boolean acknowledge(State observed,long actor,String token) {
        try (var tx=source.getConnection()) {
            tx.setAutoCommit(false);
            try {
                State current=load(tx,observed.id(),true);
                if (!observed.equals(current) || !current.members().containsKey(actor)) {
                    tx.rollback();
                    return false;
                }
                var settings=new LinkedHashMap<>(current.settings());
                settings.put("memberLifecycle.read."+actor,token);
                var next=copy(current,current.name(),current.status(),current.members(),current.templates(),
                        current.tables(),current.invites(),current.records(),current.ledger(),settings,current.applications(),
                        current.memberExtras(),current.groupings(),current.roomBans(),current.viewedRooms());
                try (var q=tx.prepareStatement("UPDATE aoo_club_state SET state_json=?,row_version=row_version+1 WHERE club_id=?")) {
                    q.setString(1,json.writeValueAsString(next));
                    q.setLong(2,current.id());
                    if (q.executeUpdate()!=1) throw new SQLException("club read cursor not stored");
                }
                tx.commit();
                return true;
            } catch(Exception failed) {
                tx.rollback();
                throw failed;
            }
        } catch(Exception failed) { throw new IllegalStateException("消息已读保存失败",failed); }
    }

    private State load(Connection c,long id,boolean lock)throws SQLException{String sql="SELECT state_json FROM aoo_club_state WHERE club_id=?"+(lock?" FOR UPDATE":"");try(PreparedStatement q=c.prepareStatement(sql)){q.setLong(1,id);try(ResultSet rows=q.executeQuery()){if(!rows.next())return null;try{return json.readValue(rows.getString(1),State.class);}catch(Exception e){throw new SQLException("invalid club state",e);}}}}
    private String idempotency(Connection c,String key,boolean lock)throws SQLException{String sql="SELECT response_json FROM aoo_club_write_idempotency WHERE scope_key=?"+(lock?" FOR UPDATE":"");try(PreparedStatement q=c.prepareStatement(sql)){q.setString(1,key);try(ResultSet rows=q.executeQuery()){return rows.next()?rows.getString(1):null;}}}
    private void save(Connection c,State state,String payload)throws SQLException{try(PreparedStatement update=c.prepareStatement("UPDATE aoo_club_state SET state_json=?,row_version=row_version+1,updated_at=? WHERE club_id=?")){update.setString(1,payload);update.setTimestamp(2,Timestamp.from(clock.instant()));update.setLong(3,state.id());if(update.executeUpdate()==1){syncMemberProjection(c,state);syncLedgerProjection(c,state);return;}}try(PreparedStatement insert=c.prepareStatement("INSERT INTO aoo_club_state(club_id,state_json,row_version,updated_at) VALUES(?,?,1,?)")){insert.setLong(1,state.id());insert.setString(2,payload);insert.setTimestamp(3,Timestamp.from(clock.instant()));insert.executeUpdate();}syncMemberProjection(c,state);syncLedgerProjection(c,state);}
    private void syncLedgerProjection(Connection c,State state)throws SQLException{try(PreparedStatement insert=c.prepareStatement("INSERT IGNORE INTO aoo_club_ledger(club_id,business_key,player_id,amount,reason,created_at) VALUES(?,?,?,?,?,?)")){for(LedgerState entry:state.ledger()){if(entry.amount()==null||entry.amount().signum()==0)continue;insert.setLong(1,state.id());insert.setString(2,entry.businessKey());insert.setLong(3,entry.playerId());insert.setBigDecimal(4,entry.amount());insert.setString(5,entry.reason());insert.setTimestamp(6,Timestamp.from(entry.createdAt()));insert.addBatch();}insert.executeBatch();}}
    private void syncMemberProjection(Connection c,State state)throws SQLException{if(!memberProjectionAvailable(c))return;Timestamp now=Timestamp.from(clock.instant());String status="ACTIVE".equals(state.status())?"ACTIVE":"SUSPENDED";Set<Long> active=new LinkedHashSet<>();for(Map.Entry<Long,String> entry:state.members().entrySet()){long player=entry.getKey();if(player<=0)continue;active.add(player);try(PreparedStatement update=c.prepareStatement("UPDATE aoo_club_member SET member_status=?,member_role=?,profile_payload=?,updated_at=? WHERE club_id=? AND player_id=?")){update.setString(1,status);update.setString(2,projectRole(entry.getValue()));update.setString(3,"{}");update.setTimestamp(4,now);update.setLong(5,state.id());update.setLong(6,player);if(update.executeUpdate()>0)continue;}try(PreparedStatement insert=c.prepareStatement("INSERT INTO aoo_club_member(club_id,player_id,member_status,member_role,online,profile_payload,joined_at,updated_at) VALUES(?,?,?,?,0,?,?,?)")){insert.setLong(1,state.id());insert.setLong(2,player);insert.setString(3,status);insert.setString(4,projectRole(entry.getValue()));insert.setString(5,"{}");insert.setTimestamp(6,now);insert.setTimestamp(7,now);insert.executeUpdate();}}if(active.isEmpty()){try(PreparedStatement update=c.prepareStatement("UPDATE aoo_club_member SET member_status='LEFT',online=0,updated_at=? WHERE club_id=?")){update.setTimestamp(1,now);update.setLong(2,state.id());update.executeUpdate();}return;}String placeholders=String.join(",",Collections.nCopies(active.size(),"?"));try(PreparedStatement update=c.prepareStatement("UPDATE aoo_club_member SET member_status='LEFT',online=0,updated_at=? WHERE club_id=? AND player_id NOT IN ("+placeholders+")")){update.setTimestamp(1,now);update.setLong(2,state.id());int i=3;for(Long player:active)update.setLong(i++,player);update.executeUpdate();}}
    private boolean memberProjectionAvailable(Connection c)throws SQLException{try(PreparedStatement probe=c.prepareStatement("SELECT club_id FROM aoo_club_member WHERE 1=0")){probe.executeQuery();return true;}catch(SQLException e){if(missingTable(e))return false;throw e;}}
    private static boolean missingTable(SQLException e){String state=e.getSQLState();return "42S02".equals(state)||"42102".equals(state)||"42P01".equals(state)||String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT).contains("aoo_club_member");}
    private static String projectRole(String role){return "OWNER".equals(role)?"OWNER":"ADMIN".equals(role)||"MANAGER".equals(role)?"MANAGER":"MEMBER";}
    private static void requireManager(State c,long actor){active(c);String r=c.members().get(actor);if(!"OWNER".equals(r)&&!"ADMIN".equals(r))throw new SecurityException("manager required");}
    private static void requirePromotionInvitePermission(State c,long actor){active(c);String role=c.members().get(actor);MemberExtraState extra=c.memberExtras().get(actor);if(!"OWNER".equals(role)&&!"ADMIN".equals(role)&&!"MANAGER".equals(role)&&(extra==null||!extra.promotionManager()))throw new SecurityException("promotion invite permission required");}
    private static State addInvitedMember(State c,long actor,long player){if(player<=0||c.members().containsKey(player))throw new IllegalArgumentException("invalid invited member");Map<Long,String> members=new LinkedHashMap<>(c.members());members.put(player,"MEMBER");Map<Long,MemberExtraState> extras=new LinkedHashMap<>(c.memberExtras());MemberExtraState old=extras.getOrDefault(player,new MemberExtraState("",false,0,BigDecimal.ZERO,BigDecimal.ZERO,BigDecimal.ZERO,0));extras.put(player,new MemberExtraState(old.remarkName(),old.promotionManager(),actor,old.clubCent(),old.caseClubCent(),old.warningPoint(),old.eliminatePoint()));List<ApplicationState> applications=c.applications().stream().filter(app->app.playerId()!=player||!"JOIN".equals(app.type())||!"PENDING".equals(app.status())).toList();return copy(c,c.name(),c.status(),Map.copyOf(members),c.templates(),c.tables(),c.invites(),c.records(),c.ledger(),c.settings(),applications,Map.copyOf(extras),c.groupings(),c.roomBans(),c.viewedRooms());}
    private static void requireOwner(State c,long actor){active(c);if(!"OWNER".equals(c.members().get(actor)))throw new SecurityException("owner required");}
    private static void active(State c){if(c==null||!"ACTIVE".equals(c.status()))throw new IllegalStateException("club unavailable");}
    private static String required(String value){if(value==null||value.isBlank())throw new IllegalArgumentException("required value");return value.strip();}
    public static State copy(State c,String status,Map<Long,String> members,List<TemplateState> templates,List<TableState> tables,List<InviteState> invites,List<MatchState> records,List<LedgerState> ledger){return new State(c.id(),c.name(),status,members,templates,tables,invites,records,ledger,c.settings(),c.applications(),c.memberExtras(),c.groupings(),c.roomBans(),c.viewedRooms());}
    public static State copy(State c,String name,String status,Map<Long,String> members,List<TemplateState> templates,List<TableState> tables,List<InviteState> invites,List<MatchState> records,List<LedgerState> ledger,Map<String,Object> settings,List<ApplicationState> applications,Map<Long,MemberExtraState> memberExtras,List<GroupingState> groupings,Map<Long,BanRoomState> roomBans,Set<String> viewedRooms){return new State(c.id(),name,status,members,templates,tables,invites,records,ledger,settings,applications,memberExtras,groupings,roomBans,viewedRooms);}
    @FunctionalInterface public interface StateEditor{State apply(State state)throws Exception;}
    @FunctionalInterface public interface TransactionStep{void apply(Connection connection)throws Exception;}
    @FunctionalInterface private interface Mutation{State apply(State state)throws Exception;}
    @FunctionalInterface private interface ConnectionMutation{State apply(Connection connection,State state)throws Exception;}
}
