package com.aoo.bcg.lobby;

import com.aoo.bcg.common.authority.JdbcWaitingTableSwitchJournal;
import com.aoo.bcg.common.authority.JdbcWaitingTableSwitchJournal.Intent;
import com.aoo.bcg.common.authority.WaitingTableSwitchCoordinator.OutcomeUnknown;
import com.aoo.bcg.gamespi.RoomAdmissionAuthority;
import com.aoo.bcg.hall.http.HallError;
import static java.nio.charset.StandardCharsets.UTF_8;
import javax.sql.DataSource;
import java.sql.*;
import java.util.Objects;
import java.util.concurrent.Callable;

/**
 * One authenticated Hall admission port shared by switch, legacy join/leave
 * and create in the isolated wiring. DB guard works across Hall process instances.
 * The guard connection locks only its own row across the bounded Gateway call;
 * the Gateway's state/receipt transaction does not acquire that row.
 */
public final class WaitingSwitchHall<T> {
    public interface Authority<V>{
        V switchWaiting(Intent intent,RoomAdmissionAuthority.Admission admission);
        V status(Intent intent);
        default V cancel(Intent intent){throw new UnsupportedOperationException("waiting switch seal not supported");}
        default java.util.Map<String,Object> sourceCapability(long actor,long room){return java.util.Map.of();}

    }
    private final LobbyRequestAuthenticator auth;
    private final Authority<T> authority;
    private final HallSeatCommandGate commands;
    public WaitingSwitchHall(LobbyRequestAuthenticator auth, Authority<T> authority,DataSource db){
        this(auth,authority,new HallSeatCommandGate(db,db,new com.fasterxml.jackson.databind.ObjectMapper()));
    }
    public WaitingSwitchHall(LobbyRequestAuthenticator auth,Authority<T> authority,HallSeatCommandGate commands){
        this.auth=auth;this.authority=authority;this.commands=commands;
    }
    public T change(String authorization,String device,String operation,long source,long target,
                             RoomAdmissionAuthority.Admission verifiedServerAdmission){
        return change(authorization,device,operation,source,target,()->verifiedServerAdmission);
    }
    public T change(String authorization,String device,String operation,long source,long target,
               java.util.function.Supplier<RoomAdmissionAuthority.Admission> verifiedServerAdmission){
        var actor=auth.authenticatePrincipal(authorization,device);
        var intent=new Intent(operation,actor.accountId(),source,target,deviceBinding(actor,device));
        return change(intent,verifiedServerAdmission);
    }
    T change(Intent intent,java.util.function.Supplier<RoomAdmissionAuthority.Admission> verifiedServerAdmission){
        return commands.runSwitch(intent.actor(),
             com.aoo.bcg.common.authority.WaitingTableSwitchCoordinator.storageKey(intent.actor(),intent.deviceBinding(),intent.key()),()->authority.switchWaiting(intent,Objects.requireNonNull(verifiedServerAdmission.get())));
    }
    public T status(String authorization,String device,String operation,long source,long target){
        var actor=auth.authenticatePrincipal(authorization,device);
        return authority.status(new Intent(operation,actor.accountId(),source,target,deviceBinding(actor,device)));
    }
    public T cancel(String authorization,String device,String operation,long source,long target){
        var actor=auth.authenticatePrincipal(authorization,device);
        var intent=new Intent(operation,actor.accountId(),source,target,deviceBinding(actor,device));
        return cancel(intent);
    }
    T status(Intent intent){return authority.status(intent);}
    T cancel(Intent intent){
        return commands.runSwitch(intent.actor(),
             com.aoo.bcg.common.authority.WaitingTableSwitchCoordinator.storageKey(intent.actor(),intent.deviceBinding(),intent.key()),()->authority.cancel(intent));
    }
    // The public protocol has one kind of key. Its tag is only a correlation
    // check, never an authority. Only authenticated account-session records
    // may supply the internal origin binding. Do not put a session ID, bearer,
    // reusable device digest or server credential in the key.
    private static final com.fasterxml.jackson.databind.ObjectMapper KEY_JSON=new com.fasterxml.jackson.databind.ObjectMapper();
    private static String digest(String... parts){
        try{
            byte[] bytes=KEY_JSON.writeValueAsString(parts).getBytes(UTF_8);
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        }catch(Exception e){throw new IllegalStateException("cannot bind waiting receipt",e);}
    }
    Intent publicIntent(String authorization,String device,String key,long source,long target,boolean move){
        var actor=auth.authenticatePrincipal(authorization,device);
        if(!key.matches("ws1:[0-9a-f]{32}:[0-9a-f]{64}"))
            throw HallError.bad("HALL_REQUEST_ID_CONFLICT","bound switch key required");
        var nonce=key.substring(4,36);
        var tag=key.substring(37);
        java.util.function.Predicate<String> matches=sid->{
            var origin=digest("aoo:waiting-switch:browser:v1",sid,device);
            String expected=digest("aoo:waiting-switch:receipt:v1",origin,device,nonce,
                  Long.toString(actor.accountId()),Long.toString(source),Long.toString(target));
            return java.security.MessageDigest.isEqual(tag.getBytes(UTF_8),expected.getBytes(UTF_8));
        };
        String sid=actor.accountSessionId();
        if(!matches.test(sid)){
            // A move can only be admitted from its original authenticated
            // session. A later refresh may read or explicitly seal the old key.
            sid=move?null:commands.rotatedOrigin(actor,device,matches);
            if(sid==null)throw new HallError(403,"SWITCH_ORIGIN_MISMATCH","original receipt cannot be verified");
        }
        var origin=new LobbyRequestAuthenticator.Principal(actor.accountId(),sid);
        return new Intent(key,actor.accountId(),source,target,deviceBinding(origin,device));
    }
    static String deviceBinding(LobbyRequestAuthenticator.Principal actor,String provedDevice){
        try{
            var digest=java.security.MessageDigest.getInstance("SHA-256");
            var encoding=java.nio.charset.StandardCharsets.UTF_8;
            digest.update("aoo:waiting-switch:v1".getBytes(encoding));
            for(String part:java.util.List.of(Long.toString(actor.accountId()),actor.accountSessionId(),provedDevice)){
                byte[] bytes=part.getBytes(encoding);
                digest.update(java.nio.ByteBuffer.allocate(4).putInt(bytes.length).array());
                digest.update(bytes);
            }
            return java.util.HexFormat.of().formatHex(digest.digest());
        }catch(java.security.NoSuchAlgorithmException unavailable){throw new IllegalStateException("unavailable device binding",unavailable);}
    }
    public java.util.Map<String,Object> sourceCapability(String authorization,String device,long room,
                com.aoo.bcg.common.authority.WaitingSwitchRollout mode){
        var actor=auth.authenticatePrincipal(authorization,device);
        var result=new java.util.LinkedHashMap<String,Object>();
        result.put("version",1);result.put("enabled",false);result.put("source",null);
        if(!mode.acceptsNew())return result;
        final java.util.Map<String,Object> gateway;
        try{gateway=authority.sourceCapability(actor.accountId(),room);}
        catch(LobbyRoomAuthorityRejected unavailable){
            if(unavailable.status()==404||unavailable.status()>=500)return result;
            throw unavailable;
        }
        if(!Integer.valueOf(1).equals(gateway.get("version"))||!Boolean.TRUE.equals(gateway.get("enabled")))return result;
        result.put("enabled",true);
        result.put("source",verifiedWaitingSource(gateway,room));
        return result;
    }
    boolean requiresExplicitExit(long actor,long room){
        var gateway=authority.sourceCapability(actor,room);
        if(!Integer.valueOf(1).equals(gateway.get("version"))||!(gateway.get("enabled") instanceof Boolean))
            throw HallError.conflict("HALL_ROOM_IDENTITY_MISMATCH","cannot establish current room authority");
        if(!Boolean.TRUE.equals(gateway.get("exitFence")))
            throw HallError.conflict("HALL_EXPLICIT_WAITING_EXIT_REQUIRED","请刷新页面，再点击退出等待");
        if(gateway.get("source")==null)return false;
        if(verifiedWaitingSource(gateway,room)==null)
            throw HallError.conflict("HALL_ROOM_IDENTITY_MISMATCH","cannot establish current room authority");
        return true;
    }
    private static java.util.Map<String,Object> verifiedWaitingSource(java.util.Map<String,Object> gateway,long room){
        if(gateway.get("source") instanceof java.util.Map<?,?> seat
           &&seat.get("roomId") instanceof Number r&&r.longValue()==room
           &&seat.get("seatNo") instanceof Number p&&p.longValue()>=0&&p.longValue()<4
           &&seat.get("clubId") instanceof Number c&&c.longValue()>0
           &&"NON_OWNER".equals(seat.get("role"))&&"WAITING".equals(seat.get("phase")))
            return java.util.Map.of("roomId",room,"seatNo",p.intValue(),"clubId",c.longValue(),"role","NON_OWNER","phase","WAITING");
        return null;
    }
    public <V> V ordinaryAdmission(String authorization,String device,String key,long room,java.util.function.LongFunction<V> ordinary){
        var actor=auth.authenticatePrincipal(authorization,device);
        return commands.run(actor.accountId(),key,HallSeatCommandGate.Kind.JOIN,room,
              ()->ordinary.apply(actor.accountId()));
    }
}
