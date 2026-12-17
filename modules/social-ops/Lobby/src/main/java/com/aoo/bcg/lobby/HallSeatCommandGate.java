package com.aoo.bcg.lobby;

import com.aoo.bcg.common.authority.WaitingTableSwitchCoordinator.OutcomeUnknown;
import com.aoo.bcg.hall.http.HallError;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.*;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import javax.sql.DataSource;

/** One durable account-wide guard across admitted Hall legacy and paired writes. */
public final class HallSeatCommandGate {
    public enum Kind {JOIN,LEAVE,CREATE,SWITCH}
    private final DataSource guards;
    private final DataSource admissions;
    private final ObjectMapper json;
    public HallSeatCommandGate(DataSource guards,DataSource admissions,ObjectMapper json){
        this.guards=Objects.requireNonNull(guards);
        this.admissions=Objects.requireNonNull(admissions);
        this.json=Objects.requireNonNull(json);
    }
    // Current account identity comes from authenticatePrincipal, not from a client
    // field. Only a verified refresh lineage may resolve an older receipt. A
    // new login (including same physical device) must not inherit it.
    String rotatedOrigin(LobbyRequestAuthenticator.Principal current,String device,
                         java.util.function.Predicate<String> matches){
        try(var c=admissions.getConnection();var q=c.prepareStatement("""
            SELECT old.session_id,old.device_id,live.device_id,old.token_family,live.token_family
              FROM aoo_account_session live
              JOIN aoo_account a ON a.account_id=live.account_id
              JOIN aoo_account_session old ON old.account_id=live.account_id
               AND old.device_id=live.device_id AND old.token_family=live.token_family
               AND old.auth_generation=live.auth_generation
             WHERE live.session_id=? AND live.account_id=? AND live.device_id=?
               AND live.auth_generation=a.auth_generation AND live.revoked_at IS NULL
               AND live.access_expires_at>CURRENT_TIMESTAMP(3)
               AND (a.banned_until IS NULL OR a.banned_until<=CURRENT_TIMESTAMP(3))
               AND old.revoked_at IS NOT NULL AND old.revoke_reason='REFRESH_ROTATED'
               AND old.session_id<>live.session_id
             ORDER BY old.revoked_at DESC LIMIT 4096
            """)){
            q.setString(1,current.accountSessionId());q.setLong(2,current.accountId());q.setString(3,device);
            q.setQueryTimeout(3);
            try(var r=q.executeQuery()){
                while(r.next()){
                    if(device.equals(r.getString(2))&&device.equals(r.getString(3))
                       &&r.getString(4)!=null&&!r.getString(4).isBlank()&&r.getString(4).equals(r.getString(5))
                       &&matches.test(r.getString(1)))return r.getString(1);
                }
            }
            return null;
        }catch(SQLException e){throw new OutcomeUnknown("cannot verify original receipt scope",e);}
    }
    public <T> T run(long account,String request,Kind kind,Callable<T> work){
        if(kind==Kind.JOIN||kind==Kind.LEAVE)throw new IllegalArgumentException("original room required");
        return run(account,request,kind,0,work);
    }
    <T> T runSwitch(long account,String storageKey,Callable<T> work){
        if(storageKey==null||!storageKey.matches("[0-9a-f]{64}"))throw new IllegalArgumentException("invalid switch key scope");
        return run(account,storageKey,Kind.SWITCH,0,work);
    }
    <T> T runLegacyHttp(long account,String request,Kind kind,long room,Callable<T> work){
        try{return run(account,request,kind,room,work);}
        catch(OutcomeUnknown pending){
            throw new HallError(503,"HALL_SEAT_OUTCOME_UNKNOWN","the original seat action must be confirmed before starting another");
        }
    }
    public <T> T run(long account,String request,Kind kind,long room,Callable<T> work){
        if(account<=0||request==null||request.isBlank())throw HallError.bad("HALL_INVALID_REQUEST","seat command identity required");
        boolean legacy=kind==Kind.JOIN||kind==Kind.LEAVE;
        if(legacy&&room<=0)throw HallError.bad("HALL_INVALID_REQUEST","seat command room required");
        try(var c=guards.getConnection()){
            c.setAutoCommit(false);
            try{
                try(var q=c.prepareStatement("""
                    INSERT INTO aoo_seat_command_lock(account_id) VALUES(?) ON DUPLICATE KEY UPDATE account_id=account_id
                    """)){
                    q.setLong(1,account);q.setQueryTimeout(5);q.executeUpdate();
                }
                try(var q=c.prepareStatement("SELECT account_id FROM aoo_seat_command_lock WHERE account_id=? FOR UPDATE")){
                    q.setLong(1,account);q.setQueryTimeout(5);
                    try(var r=q.executeQuery()){if(!r.next())throw new IllegalStateException("seat guard lost");}
                }
                // Use a fresh read of committed actions from *other* transactions,
                // never a snapshot before acquiring the durable account lock.
                preflight(account,request,kind);
                boolean recovered=legacyIntent(account,request,kind,room,legacy);
                T out;
                try{out=work.call();}
                catch(HallError explicit){
                    // A new validation/authority denial is a known result. After
                    // a crash/timeout, a rejection alone cannot prove the previous
                    // attempt did not commit. Only an original success can clear it.
                    if(legacy&&!recovered&&explicit.status()<500)finishLegacy(account,request,kind,room);
                    throw explicit;
                }
                if(legacy)finishLegacy(account,request,kind,room);
                c.commit();return out;
            }catch(Exception e){
                try{c.rollback();}catch(SQLException x){e.addSuppressed(x);}
                if(e instanceof RuntimeException r)throw r;
                throw new OutcomeUnknown("cannot confirm seat command",e);
            }
        }catch(SQLException e){throw new OutcomeUnknown("seat operation is busy or unavailable; state not confirmed",e);}
    }
    private boolean legacyIntent(long actor,String key,Kind kind,long room,boolean admitted)throws SQLException{
        try(var c=admissions.getConnection()){
            try(var q=c.prepareStatement("""
                SELECT request_id,command_kind,room_id FROM aoo_legacy_seat_intent WHERE account_id=?
                """)){
                q.setLong(1,actor);
                try(var r=q.executeQuery()){
                    if(r.next()){
                        if(!admitted||!key.equals(r.getString(1))||!kind.name().equals(r.getString(2))||room!=r.getLong(3))
                            throw new OutcomeUnknown("resolve the original admission or departure first");
                        return true;
                    }
                }
            }
            if(admitted)try(var q=c.prepareStatement("""
                INSERT INTO aoo_legacy_seat_intent(account_id,request_id,command_kind,room_id) VALUES(?,?,?,?)
                """)){
                q.setLong(1,actor);q.setString(2,key);q.setString(3,kind.name());q.setLong(4,room);
                if(q.executeUpdate()!=1)throw new IllegalStateException("legacy seat intent missing");
            }
            return false;
        }
    }
    private void finishLegacy(long actor,String key,Kind kind,long room)throws SQLException{
        try(var c=admissions.getConnection();var q=c.prepareStatement("""
            DELETE FROM aoo_legacy_seat_intent WHERE account_id=? AND request_id=? AND command_kind=? AND room_id=?
            """)){
            q.setLong(1,actor);q.setString(2,key);q.setString(3,kind.name());q.setLong(4,room);
            if(q.executeUpdate()!=1)throw new OutcomeUnknown("seat command receipt must be read again");
        }
    }
    private void preflight(long actor,String key,Kind kind)throws SQLException{
        try(var c=admissions.getConnection()){
            c.setReadOnly(true);
            try(var q=c.prepareStatement("SELECT operation_key FROM aoo_waiting_table_switch WHERE account_id=? AND phase='PENDING'")){
                q.setLong(1,actor);
                try(var r=q.executeQuery()){
                    while(r.next())if(kind!=Kind.SWITCH||!key.equals(r.getString(1)))
                        throw new OutcomeUnknown("resolve the original waiting move first");
                }
            }
            // The existing Saga lease is per *request*, not across all room
            // admission commands. Keep it unchanged; preserve it as the one
            // recovery owner for its own original key after Hall restart.
            try(var q=c.prepareStatement("""
                SELECT request_id FROM aoo_room_create_saga
                 WHERE account_id=? AND step NOT IN('CONFIRMED','COMPENSATED')
                """)){
                q.setLong(1,actor);
                try(var r=q.executeQuery()){
                    while(r.next())if(kind!=Kind.CREATE||!key.equals(r.getString(1)))
                        throw new OutcomeUnknown("resolve the original room-creation command first");
                }
            }
            if(kind==Kind.CREATE)denyFreshCreateWithAnotherActiveGrant(c,actor,key);
        }
    }
    private void denyFreshCreateWithAnotherActiveGrant(Connection c,long actor,String original)throws SQLException {
        // Do not modify or re-freeze the old Saga on a legitimate replay. It owns
        // original parameter validation, rollback, receipt and authorization.
        try(var q=c.prepareStatement("SELECT 1 FROM aoo_room_create_saga WHERE account_id=? AND request_id=?")){
            q.setLong(1,actor);q.setString(2,original);
            try(var r=q.executeQuery()){if(r.next())return;}
        }
        // Prevent an avoidable room-card hold BEFORE invoking any create Saga.
        // No cleaning historical grants, no fee inference and no refund.
        try(var q=c.prepareStatement("""
              SELECT h.state,route.lifecycle_state,snap.state_payload
                FROM aoo_hall_room_member m JOIN aoo_hall_room h ON h.room_id=m.room_id
                LEFT JOIN aoo_room_authority_route route ON route.room_id=h.room_id
                LEFT JOIN aoo_room_snapshot snap ON snap.room_id=h.room_id
               WHERE m.account_id=? AND m.left_at IS NULL AND m.status='JOINED'
                 AND h.state IN('OPEN','PLAYING') AND route.lifecycle_state='ACTIVE'

              """)){
            q.setLong(1,actor);
            try(var r=q.executeQuery()){
                while(r.next()){
                    String snapshot=r.getString(3);
                    Map<String,Object> state;
                    try{
                        state=snapshot==null?Map.of():json.readValue(snapshot,new TypeReference<>(){});
                    }catch(com.fasterxml.jackson.core.JsonProcessingException invalid){
                        throw new OutcomeUnknown("current room could not be confirmed before room creation",invalid);
                    }
                    if(LobbyActiveRoomRecoveryPolicy.isRecoverable(r.getString(1),r.getString(2),state))
                        throw HallError.conflict("HALL_ALREADY_IN_ANOTHER_ROOM","use the existing room or approved waiting switch");
                }

            }
        }
    }
}
