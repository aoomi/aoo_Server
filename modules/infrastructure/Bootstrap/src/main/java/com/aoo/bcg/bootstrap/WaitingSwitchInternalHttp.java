package com.aoo.bcg.bootstrap;

import com.aoo.bcg.common.authority.JdbcWaitingTableSwitchJournal.Intent;
import com.aoo.bcg.common.authority.WaitingSwitchRollout;
import com.aoo.bcg.gateway.RoomAuthorityBusinessError;
import com.aoo.bcg.common.authority.WaitingTableSwitchCoordinator.Rejected;
import com.aoo.bcg.gamespi.RoomAdmissionAuthority;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** Additive fragment of Gateway's authenticated, loopback internal authority routes. */
final class WaitingSwitchInternalHttp {
    static final String SWITCH="/internal/v1/room-authority/switch-waiting";
    static final String STATUS="/internal/v1/room-authority/switch-waiting-status";
    static final String CANCEL="/internal/v1/room-authority/switch-waiting-cancel";
    static final String CAPABILITY="/internal/v1/room-authority/switch-waiting-capability";
    private final WaitingSwitchGateway gateway;
    private final WaitingSwitchRollout mode;
    private final ObjectMapper mapper;
    private final byte[] secret;
    WaitingSwitchInternalHttp(WaitingSwitchGateway gateway,ObjectMapper mapper,String existingGatewayInternalToken){
        this(gateway,mapper,existingGatewayInternalToken,WaitingSwitchRollout.OFF);
    }
    WaitingSwitchInternalHttp(WaitingSwitchGateway gateway,ObjectMapper mapper,String existingGatewayInternalToken,WaitingSwitchRollout mode){
        this.gateway=gateway;this.mapper=mapper;this.mode=Objects.requireNonNull(mode);
        if(existingGatewayInternalToken==null||existingGatewayInternalToken.length()<32)throw new IllegalArgumentException("missing authority token");
        this.secret=existingGatewayInternalToken.getBytes(StandardCharsets.UTF_8);
    }
    void mount(HttpServer internal){
        if(!internal.getAddress().getAddress().isLoopbackAddress())throw new SecurityException("waiting switch must be internal");
        internal.createContext(SWITCH,this::handle);
        internal.createContext(STATUS,this::handle);
        internal.createContext(CAPABILITY,this::handle);
        internal.createContext(CANCEL,this::handle);
    }
    void handle(HttpExchange exchange)throws IOException{
        int status=200;
        Map<String,Object> envelope;
        try{
            var supplied=Optional.ofNullable(exchange.getRequestHeaders().getFirst("X-Aoo-Internal-Token")).orElse("");
            if(!MessageDigest.isEqual(secret,supplied.getBytes(StandardCharsets.UTF_8)))throw new SecurityException("invalid internal token");
            var uri=exchange.getRequestURI();
            if(!"POST".equals(exchange.getRequestMethod())||uri.getRawQuery()!=null
                       ||!Set.of(SWITCH,STATUS,CAPABILITY,CANCEL).contains(uri.getPath()))throw new IllegalArgumentException("invalid authority request");
            boolean onlyStatus=STATUS.equals(uri.getPath());
            boolean sealing=CANCEL.equals(uri.getPath());
            byte[] bytes=exchange.getRequestBody().readNBytes(4097);
            if(bytes.length>4096)throw new IllegalArgumentException("authority request too large");
            var body=mapper.readTree(bytes);
            if(CAPABILITY.equals(uri.getPath())){
                if(body==null||!body.isObject()||body.size()!=2)throw new IllegalArgumentException("invalid source capability body");
                long actor=id(body.path("accountId")),room=id(body.path("sourceRoomId"));
                var data=new LinkedHashMap<String,Object>();
                data.put("version",1);data.put("enabled",mode.acceptsNew());
                // DRAIN keeps the legacy leave fence even though no new move can start.
                data.put("exitFence",mode.servesReceipts());
                if(mode.servesReceipts()){
                    var s=gateway.currentSource(actor,room);
                    if(s!=null)data.put("source",Map.of("roomId",s.roomId(),"seatNo",s.seatNo(),"clubId",s.clubId(),"role","NON_OWNER","phase","WAITING"));
                }
                envelope=Map.of("code","OK","data",data);
            }else{
            if(!mode.servesReceipts())throw new RoomAuthorityBusinessError(404,"SWITCH_DISABLED","waiting switch unavailable");
            if(body==null||!body.isObject()||body.size()!=(onlyStatus||sealing?5:6)||!body.path("requestId").isTextual()||!body.path("deviceBinding").isTextual())
                throw new IllegalArgumentException("invalid authority request fields");
            var i=new Intent(body.get("requestId").asText(),id(body.path("accountId")),id(body.path("sourceRoomId")),id(body.path("targetRoomId")),body.path("deviceBinding").asText());
            var v=onlyStatus?gateway.status(i):sealing?gateway.cancel(i,mode.servesReceipts()):
                gateway.execute(i,admission(body.path("admission")),mode.acceptsNew());
            var data=new LinkedHashMap<String,Object>();
            data.put("state",v.state().name());
            if(v.targetRoomId()!=null)data.put("targetRoomId",v.targetRoomId());
            if(v.targetSeat()!=null)data.put("targetSeat",v.targetSeat());
            envelope=Map.of("code","OK","data",data);
            }
        }catch(RoomAuthorityBusinessError e){status=e.status();envelope=Map.of("code",e.code());}
        catch(SecurityException|Rejected e){status=403;envelope=Map.of("code","SWITCH_FORBIDDEN");}
        catch(IllegalArgumentException|com.fasterxml.jackson.core.JsonProcessingException e){status=400;envelope=Map.of("code","SWITCH_INVALID");}
        catch(Exception e){status=503;envelope=Map.of("code","SWITCH_OUTCOME_UNKNOWN");}
        byte[] out=mapper.writeValueAsBytes(envelope);
        exchange.getResponseHeaders().set("Content-Type","application/json");
        exchange.sendResponseHeaders(status,out.length);try(var body=exchange.getResponseBody()){body.write(out);}
    }
    private static RoomAdmissionAuthority.Admission admission(JsonNode a){
        if(!a.isObject()||a.size()>3)throw new IllegalArgumentException("invalid trusted admission");
        var fields=a.fieldNames();
        while(fields.hasNext())if(!Set.of("ipAddress","latitude","longitude").contains(fields.next()))
            throw new IllegalArgumentException("unexpected trusted admission");
        var p=a.path("ipAddress");
        if(!p.isMissingNode()&&(!p.isTextual()||p.asText().length()>128))throw new IllegalArgumentException("address");
        return new RoomAdmissionAuthority.Admission(p.isMissingNode()?null:p.asText(),coordinate(a.path("latitude"),90),coordinate(a.path("longitude"),180));
    }
    private static Double coordinate(JsonNode n,int max){
        if(n.isMissingNode())return null;
        if(!n.isNumber()||!Double.isFinite(n.doubleValue())||Math.abs(n.doubleValue())>max)throw new IllegalArgumentException("location");
        return n.doubleValue();
    }
    private static long id(JsonNode n){
        if(!n.isIntegralNumber()||!n.canConvertToLong()||n.longValue()<=0)throw new IllegalArgumentException("room or account");
        return n.longValue();
    }
}
