package com.aoo.bcg.lobby;

import com.aoo.bcg.common.authority.WaitingTableSwitchCoordinator.OutcomeUnknown;
import com.aoo.bcg.common.authority.WaitingSwitchRollout;
import com.aoo.bcg.hall.http.HallError;
import com.aoo.bcg.gamespi.RoomAdmissionAuthority;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.*;
import java.io.IOException;
import java.util.*;

/** Staged Hall adapter. A caller must mount it explicitly with its existing admission resolver. */
public final class WaitingSwitchHallHttp {
    public static final String PATH="/api/v2/hall/rooms/waiting-switch";
    public static final String CANCEL=PATH+"/cancel";
    public static final String CAPABILITY="/api/v2/hall/rooms/waiting-switch-capability";
    @FunctionalInterface public interface AdmissionResolver {
        RoomAdmissionAuthority.Admission resolve(HttpExchange authenticatedOrigin,JsonNode body);
    }
    private final WaitingSwitchHall<Map<String,Object>> hall;
    private final ObjectMapper json;
    private final AdmissionResolver admissions;
    private final WaitingSwitchRollout mode;
    public WaitingSwitchHallHttp(WaitingSwitchHall<Map<String,Object>> hall,ObjectMapper json,AdmissionResolver existing){
        this(hall,json,existing,WaitingSwitchRollout.OFF);
    }
    public WaitingSwitchHallHttp(WaitingSwitchHall<Map<String,Object>> hall,ObjectMapper json,AdmissionResolver existing,WaitingSwitchRollout mode){
        this.hall=hall;this.json=json;this.admissions=existing;this.mode=Objects.requireNonNull(mode);
    }
    public void mount(HttpServer server){
        server.createContext(CAPABILITY,this::handle);
        server.createContext(PATH,this::handle);
        server.createContext(CANCEL,this::handle);
    }
    private void handle(HttpExchange exchange)throws IOException{
        int status=200;Map<String,Object> envelope;
        try{
            var path=exchange.getRequestURI().getPath();
            if(!Set.of(PATH,CAPABILITY,CANCEL).contains(path))throw new HallError(404,"SWITCH_NOT_FOUND","wrong route");
            var h=exchange.getRequestHeaders();var auth=h.getFirst("Authorization");var device=h.getFirst("X-Device-Id");
            Map<String,Object> result;
            if(CAPABILITY.equals(path)){
                if(!"GET".equals(exchange.getRequestMethod()))throw new HallError(405,"HALL_METHOD_NOT_ALLOWED","capability is read only");
                String q=exchange.getRequestURI().getRawQuery();
                if(q==null||!q.matches("sourceRoomId=[1-9][0-9]{0,18}")||exchange.getRequestBody().readNBytes(1).length!=0)
                    throw HallError.bad("HALL_INVALID_REQUEST","exact source room query required");
                result=hall.sourceCapability(auth,device,Long.parseLong(q.substring("sourceRoomId=".length())),mode);
            }else{
            if(!mode.servesReceipts())throw new HallError(404,"SWITCH_DISABLED","waiting switch unavailable");
            var operation=h.getFirst("Idempotency-Key");
            if(operation==null||!operation.matches("[A-Za-z0-9_.:-]{8,128}"))throw HallError.bad("HALL_REQUEST_ID_CONFLICT","stable switch key required");
            if("POST".equals(exchange.getRequestMethod())){
                if(exchange.getRequestURI().getRawQuery()!=null)throw HallError.bad("HALL_INVALID_REQUEST","unexpected switch query");
                var raw=exchange.getRequestBody().readNBytes(4097);
                if(raw.length>4096)throw HallError.bad("HALL_INVALID_REQUEST","switch body too large");
                // Resolve a single unambiguous room pair before binding an operation key.
                JsonNode body=json.readerFor(JsonNode.class)
                        .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                        .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                        .readValue(raw);
                // Only room IDs are accepted as authority data. An existing adapter can
                // separately vet deployment-trusted device GPS, not this public body.
                if(body==null||!body.isObject()||body.size()!=2)throw HallError.bad("HALL_INVALID_REQUEST","unexpected switch fields");
                long a=id(body.path("sourceRoomId")),b=id(body.path("targetRoomId"));
                var intent=hall.publicIntent(auth,device,operation,a,b,!CANCEL.equals(path));
                if(CANCEL.equals(path)){
                    // A persisted client key may have never reached Hall. Seal under
                    // the account lock even in drain, so a delayed POST cannot move it.
                    result=hall.cancel(intent);
                }else if(mode==WaitingSwitchRollout.DRAIN_V1){
                    var settled=hall.status(intent);
                    var state=settled.get("state");
                    if("NOT_FOUND".equals(state))throw new HallError(409,"SWITCH_DISABLED","no existing operation to drain");
                    if("PENDING".equals(state)||"RECONCILING".equals(state))
                        result=hall.change(intent,()->admissions.resolve(exchange,body));
                    else if("READY".equals(state)||"REJECTED".equals(state)||"SUPERSEDED".equals(state)||"CANCELLED".equals(state))result=settled;
                    else throw new OutcomeUnknown("cannot establish the original operation");
                }else result=hall.change(intent,
                        ()->admissions.resolve(exchange,body));
            }else if("GET".equals(exchange.getRequestMethod())&&!CANCEL.equals(path)){
                var fields=new HashMap<String,Long>();
                String query=exchange.getRequestURI().getRawQuery();
                if(query==null||query.length()>90||exchange.getRequestBody().readNBytes(1).length!=0)throw HallError.bad("HALL_INVALID_REQUEST","missing switch room pair");
                for(String pair:query.split("&",-1)){
                    var args=pair.split("=",-1);
                    if(args.length!=2||!Set.of("sourceRoomId","targetRoomId").contains(args[0])||
                       !args[1].matches("[1-9][0-9]{0,18}")||fields.put(args[0],Long.parseLong(args[1]))!=null)
                        throw HallError.bad("HALL_INVALID_REQUEST","invalid switch room pair");
                }
                if(fields.size()!=2)throw HallError.bad("HALL_INVALID_REQUEST","missing switch room pair");
                result=hall.status(hall.publicIntent(auth,device,operation,fields.get("sourceRoomId"),fields.get("targetRoomId"),false));
            }else throw new HallError(405,"HALL_METHOD_NOT_ALLOWED","unsupported switch method");
            }
            envelope=Map.of("code","OK","data",result);
        }catch(HallError e){status=e.status();envelope=Map.of("code",e.code());}
        catch(LobbyRoomAuthorityRejected e){status=e.status();envelope=Map.of("code",e.code());}
        catch(IllegalArgumentException|com.fasterxml.jackson.core.JsonProcessingException e){status=400;envelope=Map.of("code","HALL_INVALID_REQUEST");}
        catch(OutcomeUnknown e){status=503;envelope=Map.of("code","SWITCH_OUTCOME_UNKNOWN");}
        catch(RuntimeException e){status=503;envelope=Map.of("code","SWITCH_OUTCOME_UNKNOWN");}
        var out=json.writeValueAsBytes(envelope);
        exchange.getResponseHeaders().set("Content-Type","application/json");
        exchange.getResponseHeaders().set("Cache-Control","no-store");
        exchange.sendResponseHeaders(status,out.length);
        try(var s=exchange.getResponseBody()){s.write(out);}
    }
    private static long id(JsonNode in){
        if(!in.isIntegralNumber()||!in.canConvertToLong()||in.longValue()<=0)
            throw HallError.bad("HALL_INVALID_REQUEST","invalid room identity");
        return in.longValue();
    }
}
