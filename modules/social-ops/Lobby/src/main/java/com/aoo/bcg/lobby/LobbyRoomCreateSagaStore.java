package com.aoo.bcg.lobby;
import com.aoo.bcg.hall.http.HallError;
import com.fasterxml.jackson.core.type.TypeReference;import com.fasterxml.jackson.databind.ObjectMapper;import javax.sql.DataSource;import java.sql.*;import java.time.Duration;import java.util.*;
public class LobbyRoomCreateSagaStore implements LobbyRoomCreateSaga.Store{
 private final DataSource ds;private final ObjectMapper json;public LobbyRoomCreateSagaStore(DataSource ds,ObjectMapper json){this.ds=Objects.requireNonNull(ds);this.json=Objects.requireNonNull(json);}
 public LobbyRoomCreateSaga.State begin(LobbyRoomCreateSaga.Command c){try(Connection x=ds.getConnection();PreparedStatement s=x.prepareStatement("INSERT INTO aoo_room_create_saga(request_id,request_hash,request_json,account_id,room_id,game_id,play_version,state_version,step,trace_id,created_at,updated_at) VALUES(?,?,?,?,?,?,?,1,'STARTED',?,CURRENT_TIMESTAMP(3),CURRENT_TIMESTAMP(3)) ON DUPLICATE KEY UPDATE request_id=request_id")){s.setString(1,c.requestId());s.setString(2,c.requestHash());s.setString(3,json.writeValueAsString(requestWithReceiptProvenance(c)));s.setLong(4,c.accountId());s.setLong(5,c.roomId());s.setInt(6,c.gameId());s.setString(7,c.playVersion());s.setString(8,c.traceId());
  x.setAutoCommit(false);
  try{
    s.executeUpdate();
    var state=get(x,c.requestId());
    OpeningAdmission.stage(x,c,state);
    x.commit();
    return state;
  }catch(Exception error){x.rollback();throw error;}finally{x.setAutoCommit(true);}
 }catch(Exception e){throw new IllegalStateException("room saga persistence failure",e);}}
 public LobbyRoomCreateSaga.State find(String id){try(Connection x=ds.getConnection()){return get(x,id);}catch(Exception e){throw new IllegalStateException("room saga lookup failure",e);}}
 public LobbyRoomCreateSaga.State advance(String id,long version,LobbyRoomCreateSaga.Step step,Map<String,Object>response){if(step==LobbyRoomCreateSaga.Step.CONFIRMED)return confirmOnce(id,version,response);update(id,version,step,response,null);return find(id);}
 public void fail(String id,long version,LobbyRoomCreateSaga.Step step,LobbyRoomCreateSaga.Step origin,String reason){try(Connection x=ds.getConnection();PreparedStatement s=x.prepareStatement("UPDATE aoo_room_create_saga SET step=?,compensation_origin_step=?,state_version=state_version+1,failure_code=?,attempt_count=attempt_count+1,next_retry_at=CASE WHEN ?='COMPENSATION_PENDING' AND attempt_count<9 THEN DATE_ADD(CURRENT_TIMESTAMP(3),INTERVAL LEAST(60,POW(2,attempt_count)) SECOND) ELSE NULL END,updated_at=CURRENT_TIMESTAMP(3) WHERE request_id=? AND state_version=?")){s.setString(1,step.name());s.setString(2,origin.name());s.setString(3,reason);s.setString(4,step.name());s.setString(5,id);s.setLong(6,version);if(s.executeUpdate()!=1)throw new IllegalStateException("stale room saga stateVersion");}catch(Exception e){throw e instanceof RuntimeException r?r:new IllegalStateException(e);}}
 public boolean acquire(String id,String token,Duration lease){try(Connection x=ds.getConnection();PreparedStatement s=x.prepareStatement("UPDATE aoo_room_create_saga SET processing_token=?,processing_until=DATE_ADD(CURRENT_TIMESTAMP(3),INTERVAL ? SECOND) WHERE request_id=? AND (processing_until IS NULL OR processing_until<CURRENT_TIMESTAMP(3) OR processing_token=?)")){s.setString(1,token);s.setLong(2,Math.max(5,Math.min(120,lease.toSeconds())));s.setString(3,id);s.setString(4,token);return s.executeUpdate()==1;}catch(Exception e){throw new IllegalStateException("room saga lock failure",e);}}
 public void release(String id,String token){try(Connection x=ds.getConnection();PreparedStatement s=x.prepareStatement("UPDATE aoo_room_create_saga SET processing_token=NULL,processing_until=NULL WHERE request_id=? AND processing_token=?")){s.setString(1,id);s.setString(2,token);s.executeUpdate();}catch(Exception e){throw new IllegalStateException("room saga unlock failure",e);}}
 public List<LobbyRoomCreateSaga.Pending>pending(int limit){String sql="SELECT account_id,request_id,request_json FROM aoo_room_create_saga WHERE request_json IS NOT NULL AND step NOT IN ('CONFIRMED','COMPENSATED') AND (processing_until IS NULL OR processing_until<CURRENT_TIMESTAMP(3)) AND ((next_retry_at IS NOT NULL AND next_retry_at<=CURRENT_TIMESTAMP(3)) OR updated_at<DATE_SUB(CURRENT_TIMESTAMP(3),INTERVAL 15 SECOND)) ORDER BY COALESCE(next_retry_at,updated_at),request_id LIMIT ?";try(Connection x=ds.getConnection();PreparedStatement s=x.prepareStatement(sql)){s.setInt(1,limit);List<LobbyRoomCreateSaga.Pending>out=new ArrayList<>();try(ResultSet r=s.executeQuery()){while(r.next())out.add(new LobbyRoomCreateSaga.Pending(r.getLong(1),r.getString(2),publicPendingRequest(r.getString(3))));}return List.copyOf(out);}catch(Exception e){throw new IllegalStateException("room saga recovery scan failure",e);}}
 private void update(String id,long version,LobbyRoomCreateSaga.Step step,Map<String,Object>response,String failure){try(Connection x=ds.getConnection();PreparedStatement s=x.prepareStatement("UPDATE aoo_room_create_saga SET step=?,compensation_origin_step=NULL,state_version=state_version+1,response_json=COALESCE(?,response_json),failure_code=?,next_retry_at=NULL,updated_at=CURRENT_TIMESTAMP(3) WHERE request_id=? AND state_version=?")){s.setString(1,step.name());s.setString(2,response==null?null:json.writeValueAsString(response));s.setString(3,failure);s.setString(4,id);s.setLong(5,version);if(s.executeUpdate()!=1)throw new IllegalStateException("stale room saga stateVersion");}catch(Exception e){throw e instanceof RuntimeException r?r:new IllegalStateException(e);}}
 private static final String RECEIPT_PROVENANCE=RoomCreateConfirmedEvidence.MARKER;
 private Map<String,Object> receiptProvenance(String requestId,String requestHash){return RoomCreateConfirmedEvidence.provenance(requestId,requestHash);}
 private Map<String,Object> requestWithReceiptProvenance(LobbyRoomCreateSaga.Command command){Map<String,Object> out=new LinkedHashMap<>(command.requestBody());out.put(RECEIPT_PROVENANCE,receiptProvenance(command.requestId(),command.requestHash()));return out;}
 private Map<String,Object> publicPendingRequest(String text)throws Exception{Map<String,Object> out=json.readValue(text,new TypeReference<>(){});out.remove(RECEIPT_PROVENANCE);return out;}
 private boolean hasValidReceiptProvenance(Map<String,Object> document,String requestId,String requestHash){
  return RoomCreateConfirmedEvidence.hasProvenance(document,requestId,requestHash);
 }
 private LobbyRoomCreateSaga.State get(Connection x,String id)throws Exception{
  try(PreparedStatement s=x.prepareStatement("SELECT request_hash,step,state_version,response_json,compensation_origin_step,request_json,request_id FROM aoo_room_create_saga WHERE request_id=?")){
   s.setString(1,id);try(ResultSet r=s.executeQuery()){
    if(!r.next())throw new IllegalStateException("room saga missing");String persistedId=r.getString(7),requestHash=r.getString(1);LobbyRoomCreateSaga.Step step=LobbyRoomCreateSaga.Step.valueOf(r.getString(2));
    Map<String,Object> out=r.getString(4)==null?new LinkedHashMap<>():json.readValue(r.getString(4),new TypeReference<>(){});
    Map<String,Object> request=r.getString(6)==null?Map.of():json.readValue(r.getString(6),new TypeReference<>(){});
    boolean requestRequiresReceipt=hasValidReceiptProvenance(request,persistedId,requestHash),responseRequiresReceipt=hasValidReceiptProvenance(out,persistedId,requestHash);
    if(step==LobbyRoomCreateSaga.Step.CONFIRMED){
     if(requestRequiresReceipt&&!responseRequiresReceipt)throw new IllegalStateException("new final room confirmation lost its receipt provenance");
     if(responseRequiresReceipt)requireReceipt(x,persistedId);
    }else if(responseRequiresReceipt)throw new IllegalStateException("receipt provenance exists without final room confirmation");
    out.remove(RECEIPT_PROVENANCE);String origin=r.getString(5);return new LobbyRoomCreateSaga.State(persistedId,requestHash,step,r.getLong(3),out,origin==null?null:LobbyRoomCreateSaga.Step.valueOf(origin));
   }
  }
 }
 /**
  * Server-only source record for a possible follow-up room. Read in the
  * caller's transaction; never return this request or its admission data over HTTP.
  * An older row without confirmed receipt provenance is not a trusted source.
  */
 Optional<LobbyRoomCreateSaga.Command> confirmedRematchSource(Connection c,long sourceRoomId)throws Exception{
  return RoomCreateConfirmedEvidence.read(c,sourceRoomId,json);
 }
 private record TrustedFinalRequest(LobbyRoomCreateSaga.Command command,Map<String,Object> body,boolean serverMarked) {}
 /** Only a validated persisted command may be upgraded from the legacy pending format. */
 private TrustedFinalRequest trustedFinalRequest(Connection x,LobbyRoomCreateSaga.State state)throws Exception{
  try(PreparedStatement q=x.prepareStatement("SELECT account_id,room_id,game_id,play_version,request_hash,request_json FROM aoo_room_create_saga WHERE request_id=?")){
   q.setString(1,state.requestId());try(ResultSet r=q.executeQuery()){
    if(!r.next()||r.getString(6)==null)throw new IllegalStateException("final room request provenance is unavailable");
    Map<String,Object> body=json.readValue(r.getString(6),new TypeReference<>(){});boolean serverMarked=hasValidReceiptProvenance(body,state.requestId(),state.requestHash());body.remove(RECEIPT_PROVENANCE);
    String persistedHash=r.getString(5);
    if(!Objects.equals(persistedHash,state.requestHash()))
        throw new IllegalStateException("final room persisted request identity or hash is damaged");
    var trusted=RoomCreateConfirmedEvidence.validateRequest(json,body,state.requestId(),persistedHash,
        r.getLong(1),r.getLong(2),r.getInt(3),r.getString(4));
    body.put(RECEIPT_PROVENANCE,receiptProvenance(state.requestId(),state.requestHash()));
    return new TrustedFinalRequest(trusted,body,serverMarked);
   }
  }
 }
 @Override public Optional<LobbyRoomCreateSaga.Command> recoverValidatedOpenRoom(LobbyRoomCreateSaga.Pending pending){
  if(!(pending.request().get("rules") instanceof Map<?,?> rules)||!rules.containsKey(RoomBaseScore.REQUEST_KEY))return Optional.empty();
  try(Connection x=ds.getConnection()){
   var state=get(x,pending.requestId());
   if(state.step()!=LobbyRoomCreateSaga.Step.AUTHORITY_CREATED)return Optional.empty();
   var trusted=trustedFinalRequest(x,state);
   var saved=trusted.command();
   if(!trusted.serverMarked()||saved.accountId()!=pending.accountId()||RoomCreateConfirmedEvidence.exactLockedDisplayMinor(saved.rules())==0)
    throw new IllegalStateException("original room confirmation provenance requires review");
   // A final response may be retried only for the original, still occupied room.
   // No new admissions, active-room swaps or compensation originate here.
   try(var q=x.prepareStatement("""
        SELECT h.scope_type,h.club_id,h.club_template_code
          FROM aoo_hall_room h JOIN aoo_hall_room_member m ON h.room_id=m.room_id
         WHERE h.room_id=? AND h.owner_account_id=? AND h.game_id=? AND h.play_version=?
           AND h.state='OPEN'
           AND m.account_id=h.owner_account_id AND m.seat_no=0 AND m.status='JOINED'
        """)){
    q.setLong(1,saved.roomId());q.setLong(2,saved.accountId());q.setInt(3,saved.gameId());q.setString(4,saved.playVersion());
    try(var row=q.executeQuery()){
     if(!row.next()||!saved.scope().type().equals(row.getString(1))
             ||(saved.scope().club()&&(saved.scope().clubId()!=row.getLong(2)
                     ||!saved.scope().templateCode().equals(row.getString(3)))))
        throw new IllegalStateException("original open room or creator seat no longer matches");
     // A divergent final-stage display-score request must never fall back to the
     // old unnormalized path; that could invalidate the original completion.
     return Optional.of(saved);
    }
   }
  }catch(Exception failure){throw new IllegalStateException("cannot verify original open room for confirmation recovery",failure);}
 }
 @Override public Optional<LobbyRoomCreateSaga.Command> recoverVerifiedMahjongContinuation(LobbyRoomCreateSaga.Pending pending){
  if(!MahjongRematchFeature.enabled())throw HallError.conflict("HALL_REMATCH_RECOVERY_PENDING","续开需要权威确认");
  try(Connection x=ds.getConnection()){
   var state=get(x,pending.requestId());
   // An earlier incomplete attempt must recheck current permissions on the
   // authenticated Continue press. Only reconcile an already opened room here.
   if(state.step()!=LobbyRoomCreateSaga.Step.AUTHORITY_CREATED)
    throw HallError.conflict("HALL_REMATCH_RECOVERY_PENDING","请使用原续开请求重试");
   var trusted=trustedFinalRequest(x,state);
   var command=trusted.command();
   if(!trusted.serverMarked()||command.gameId()!=1000||command.accountId()!=pending.accountId())
    throw new IllegalStateException("rematch recovery command mismatch");
   long sourceRoom;
   try(var q=x.prepareStatement("""
      SELECT i.source_room_id FROM aoo_hall_chengdu_rematch_intent i
      JOIN aoo_hall_room h ON h.room_id=i.target_room_id
      JOIN aoo_hall_room_member m ON m.room_id=h.room_id AND m.account_id=i.creator_account_id
      WHERE i.operation_key=? AND i.target_room_id=? AND i.creator_account_id=?
        AND h.state='OPEN' AND h.owner_account_id=i.creator_account_id AND m.status='JOINED' AND m.seat_no=0
      """)){
    q.setString(1,command.requestId());q.setLong(2,command.roomId());q.setLong(3,command.accountId());
    try(var rows=q.executeQuery()){
     if(!rows.next())throw HallError.conflict("HALL_REMATCH_RECOVERY_PENDING","请使用原续开请求重试");
     sourceRoom=rows.getLong(1);
    }
   }
   var source=confirmedRematchSource(x,sourceRoom).orElseThrow();
   if(source.gameId()!=command.gameId()||!source.playVersion().equals(command.playVersion())
       ||!source.scope().equals(command.scope())||!Objects.equals(source.ruleRevision(),command.ruleRevision())
       ||source.creationOrigin()!=command.creationOrigin()||!source.rules().equals(command.rules()))
    throw new IllegalStateException("rematch original rule binding mismatch");
   return Optional.of(command);
  }catch(HallError e){throw e;}catch(Exception failure){throw new IllegalStateException("cannot verify rematch confirmation recovery",failure);}
 }
 /** Final state and its immutable occurrence are one local transaction, after both external confirmations. */
 private LobbyRoomCreateSaga.State confirmOnce(String id,long version,Map<String,Object>response){
  try(Connection x=ds.getConnection()){
   x.setAutoCommit(false);
   try{
    try(PreparedStatement lock=x.prepareStatement("SELECT request_id FROM aoo_room_create_saga WHERE request_id=? FOR UPDATE")){lock.setString(1,id);try(ResultSet r=lock.executeQuery()){if(!r.next())throw new IllegalStateException("room saga missing");}}
    LobbyRoomCreateSaga.State state=get(x,id);
    if(state.step()==LobbyRoomCreateSaga.Step.CONFIRMED){requireReceipt(x,id);x.commit();return state;}
    if(state.step()!=LobbyRoomCreateSaga.Step.AUTHORITY_CREATED||state.version()!=version)throw new IllegalStateException("stale final room saga stateVersion");
    Map<String,Object> trustedRequest=trustedFinalRequest(x,state).body();
    try(PreparedStatement update=x.prepareStatement("UPDATE aoo_room_create_saga SET step='CONFIRMED',compensation_origin_step=NULL,state_version=state_version+1,request_json=?,response_json=?,failure_code=NULL,next_retry_at=NULL,updated_at=CURRENT_TIMESTAMP(3) WHERE request_id=? AND state_version=? AND step='AUTHORITY_CREATED'")){
     Map<String,Object> storedResponse=new LinkedHashMap<>(Objects.requireNonNull(response));storedResponse.put(RECEIPT_PROVENANCE,receiptProvenance(state.requestId(),state.requestHash()));update.setString(1,json.writeValueAsString(trustedRequest));update.setString(2,json.writeValueAsString(storedResponse));update.setString(3,id);update.setLong(4,version);if(update.executeUpdate()!=1)throw new IllegalStateException("stale final room saga stateVersion");
    }
    try(PreparedStatement row=x.prepareStatement("SELECT request_hash,account_id,room_id,game_id,play_version,UTC_TIMESTAMP(3) FROM aoo_room_create_saga WHERE request_id=?")){
     row.setString(1,id);try(ResultSet r=row.executeQuery()){
      if(!r.next())throw new IllegalStateException("room saga missing");
      try(PreparedStatement insert=x.prepareStatement("INSERT INTO aoo_room_create_confirmed_receipt(event_id,source_request_id,request_hash,creator_id,room_id,game_id,play_version,occurred_at,schema_version) VALUES(?,?,?,?,?,?,?,?,1)")){
       insert.setString(1,eventId(state.requestId()));insert.setString(2,state.requestId());insert.setString(3,r.getString(1));insert.setLong(4,r.getLong(2));insert.setLong(5,r.getLong(3));insert.setLong(6,r.getLong(4));insert.setString(7,r.getString(5));insert.setTimestamp(8,r.getTimestamp(6,utcCalendar()),utcCalendar());insert.executeUpdate();
       if(r.getInt(4)==1000 && id.startsWith("mahjong-rematch:") && MahjongRematchFeature.enabled()){
        new MahjongRematchLeaseStore().publishConfirmedTarget(x,id,r.getLong(3),r.getTimestamp(6,utcCalendar()).toInstant());
        MahjongClubTerminalSeat.transferByIntent(x,id,r.getLong(3));
       }
      }
     }
    }
    requireReceipt(x,id);
    try (PreparedStatement seat = x.prepareStatement(
            "SELECT account_id,room_id,CURRENT_TIMESTAMP(3) FROM aoo_room_create_saga WHERE request_id=?")) {
        seat.setString(1,id);
        try (ResultSet room = seat.executeQuery()) {
            if (room.next()) RoomOnboardingStore.recordSeat(x,json,room.getLong(1),room.getLong(2),room.getTimestamp(3).toInstant());
        }
    }
    LobbyRoomCreateSaga.State confirmed=get(x,id);x.commit();return confirmed;
   }catch(Exception failure){try{x.rollback();}catch(SQLException rollbackFailure){failure.addSuppressed(rollbackFailure);}throw failure;}
  }catch(Exception failure){
   // A thrown commit/close does not establish rollback. Reconcile both durable facts on a fresh connection.
   try(Connection check=ds.getConnection()){
    LobbyRoomCreateSaga.State state=get(check,id);
    if(state.step()==LobbyRoomCreateSaga.Step.CONFIRMED){requireReceipt(check,id);return state;}
    try(PreparedStatement receipt=check.prepareStatement("SELECT event_id FROM aoo_room_create_confirmed_receipt WHERE source_request_id=?")){receipt.setString(1,id);try(ResultSet r=receipt.executeQuery()){if(r.next())throw new IllegalStateException("room final receipt exists without final state");}}
   }catch(Exception unknown){failure.addSuppressed(unknown);}
   throw new LobbyRoomCreateSaga.FinalConfirmationRecoveryException("final room confirmation persistence requires same-request recovery",failure);
  }
 }
 private static Calendar utcCalendar(){return Calendar.getInstance(TimeZone.getTimeZone("UTC"));}
 private static String eventId(String id){return RoomCreateConfirmedEvidence.eventId(id);}
 private void requireReceipt(Connection x,String id)throws SQLException{
  String sql="SELECT s.request_hash,s.account_id,s.room_id,s.game_id,s.play_version,r.event_id,r.request_hash,r.creator_id,r.room_id,r.game_id,r.play_version,r.occurred_at,r.schema_version,s.request_id FROM aoo_room_create_saga s JOIN aoo_room_create_confirmed_receipt r ON r.source_request_id=s.request_id WHERE s.request_id=? AND s.step='CONFIRMED'";
  try(PreparedStatement q=x.prepareStatement(sql)){q.setString(1,id);try(ResultSet r=q.executeQuery()){
   if(!r.next()||!Objects.equals(r.getString(1),r.getString(7))||r.getLong(2)!=r.getLong(8)||r.getLong(3)!=r.getLong(9)||r.getLong(4)!=r.getLong(10)||!Objects.equals(r.getString(5),r.getString(11))||!eventId(r.getString(14)).equals(r.getString(6))||r.getTimestamp(12,utcCalendar())==null||r.getInt(13)!=1)throw new IllegalStateException("room final receipt identity mismatch");
  }}
 }

}
