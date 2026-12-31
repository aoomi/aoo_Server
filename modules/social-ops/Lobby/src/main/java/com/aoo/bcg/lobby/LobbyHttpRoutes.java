package com.aoo.bcg.lobby;

import com.aoo.bcg.lobby.JdbcLobbyRepository;
import com.aoo.bcg.lobby.LobbyRoomAuthorityRejected;
import com.aoo.bcg.lobby.LobbyRoomCreateSaga;
import com.aoo.bcg.hall.http.HallError;
import com.aoo.bcg.common.error.ErrorCodeCatalog;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import core.replay.RecordReplayQueryService;
import core.replay.ReplayCodeException;
import core.replay.ReplayCodeService;

/** Canonical /api/v2/hall production HTTP entry; legacy room writes fail closed. */
public final class LobbyHttpRoutes {
    private static java.util.Map<String,Object> localRuntimeHealth(java.util.Map<String,Object> result) {
        var fields = new java.util.LinkedHashMap<String,Object>(result);
        fields.put("role","hall");
        fields.put("clockMs",System.currentTimeMillis());
        fields.put("uptimeMs",java.lang.management.ManagementFactory.getRuntimeMXBean().getUptime());
        fields.put("billingNodeId",Long.parseLong(System.getenv("HALL_BILLING_NODE_ID")));
        fields.put("clubNodeId",Long.parseLong(System.getenv("AOO_LOCAL33_CLUB_NODE_ID")));
        var heap = java.lang.management.ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        fields.put("heapUsedBytes",heap.getUsed());
        fields.put("heapCommittedBytes",heap.getCommitted());
        fields.put("liveThreads",java.lang.management.ManagementFactory.getThreadMXBean().getThreadCount());
        fields.put("jvmStartMs",java.lang.management.ManagementFactory.getRuntimeMXBean().getStartTime());
        fields.put("processId",ProcessHandle.current().pid());
        com.aoo.bcg.club.ClubDailyReport.addTaskHealth(fields);
        return fields;
    }

 private LobbyHttpRoutes(){}
 public static void mount(HttpServer s,JdbcLobbyRepository r,LobbyRequestAuthenticator a,ObjectMapper j,LobbyRoomCreateSaga saga,RecordReplayQueryService records,ReplayCodeService replayCodes,String internalToken){mount(s,r,a,j,saga,records,replayCodes,internalToken,null);}
 public static void mount(HttpServer s,JdbcLobbyRepository r,LobbyRequestAuthenticator a,ObjectMapper j,LobbyRoomCreateSaga saga,RecordReplayQueryService records,ReplayCodeService replayCodes,String internalToken,LobbyHistoryPortraitHttpRoute.Media portraits){Objects.requireNonNull(saga,"roomCreateSaga");Objects.requireNonNull(records,"recordReplayQueryService");Objects.requireNonNull(replayCodes,"replayCodeService");if(internalToken==null||internalToken.length()<32)throw new IllegalArgumentException("hall internal token must contain at least 32 characters");s.createContext("/health/hall",e->reply(e,200,localRuntimeHealth(Map.of("status","UP","persistence","jdbc","roomCreateSaga","UP","recordReplay","UP","loopback",e.getLocalAddress().getAddress().isLoopbackAddress(),"roomAuthorityNode",System.getenv("AOO_LOCAL33_HALL_AUTHORITY_NODE"))),j));s.createContext("/api/v2/hall/replay-codes",e->handleReplayCodes(a,j,replayCodes,e));s.createContext("/api/v2/hall",e->{if(!LobbyHistoryPortraitHttpRoute.handle(a,records,portraits,e))handle(r,a,j,saga,records,e);});s.createContext("/internal/v1/hall/rooms",e->handleInternal(r,j,saga,internalToken,e));}
 private static void handleReplayCodes(LobbyRequestAuthenticator a,ObjectMapper j,ReplayCodeService service,HttpExchange e)throws IOException{String trace=Optional.ofNullable(e.getRequestHeaders().getFirst("X-Trace-Id")).filter(v->!v.isBlank()).orElseGet(()->UUID.randomUUID().toString());try{if(!"GET".equals(e.getRequestMethod()))throw new ReplayCodeException("REPLAY_CODE_FORMAT_INVALID","只支持GET查询");long account=a.authenticate(e.getRequestHeaders().getFirst("Authorization"));Map<String,String>q=query(e.getRequestURI().getRawQuery());String path=e.getRequestURI().getPath();Object out;if(path.endsWith("/resolve"))out=service.resolve(account,ReplayCodeService.LookupType.valueOf(q.getOrDefault("lookupType","")),q.getOrDefault("value",""));else if(path.endsWith("/current"))out=service.current(account,Long.parseLong(q.getOrDefault("roomId","")),Integer.parseInt(q.getOrDefault("setId","")));else throw new ReplayCodeException("REPLAY_CODE_FORMAT_INVALID","回放码接口不存在");reply(e,200,Map.of("code","OK","data",out,"traceId",trace),j);}catch(ReplayCodeException x){int status=switch(x.code()){case "REPLAY_CODE_NOT_FOUND"->404;case "REPLAY_CODE_EXPIRED"->410;case "REPLAY_CODE_CONFLICT_EXHAUSTED"->409;case "REPLAY_CODE_ACCESS_DENIED"->403;default->400;};reply(e,status,Map.of("code",x.code(),"canonicalCode",ErrorCodeCatalog.classify(x.code(),"INVALID_ENVELOPE"),"message",x.getMessage(),"traceId",trace),j);}catch(IllegalArgumentException x){reply(e,400,failurePayload("REPLAY_LOOKUP_TYPE_INVALID",x,trace),j);}catch(SecurityException x){reply(e,403,failurePayload("REPLAY_CODE_ACCESS_DENIED",x,trace),j);}catch(Exception x){reply(e,500,failurePayload("HALL_INTERNAL_ERROR",x,trace),j);}}
 private static void handleInternal(JdbcLobbyRepository r,ObjectMapper j,LobbyRoomCreateSaga saga,String token,HttpExchange e)throws IOException{String trace=Optional.ofNullable(e.getRequestHeaders().getFirst("X-Trace-Id")).filter(v->!v.isBlank()).orElseGet(()->UUID.randomUUID().toString());try{String supplied=Optional.ofNullable(e.getRequestHeaders().getFirst("X-Aoo-Internal-Token")).orElse("");if(!"POST".equals(e.getRequestMethod())||!java.security.MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8),supplied.getBytes(StandardCharsets.UTF_8)))throw new HallError(403,"HALL_INTERNAL_FORBIDDEN","internal hall request rejected");Map<String,Object>b=new HashMap<>(body(e,j,true));String path=e.getRequestURI().getPath(),prefix="/internal/v1/hall/rooms/",suffix="/close";if(path.startsWith(prefix)&&path.endsWith(suffix)){String raw=path.substring(prefix.length(),path.length()-suffix.length());if(raw.isBlank()||!raw.chars().allMatch(Character::isDigit))throw new HallError(400,"HALL_INVALID_ROOM_ID","internal room id is invalid");long room=Long.parseLong(raw);String requestId=String.valueOf(b.remove("requestId")),reason=String.valueOf(b.getOrDefault("reason","AUTHORITY_REMOVED"));reply(e,200,Map.of("code","OK","data",r.closeRoom(room,requestId,reason,trace),"traceId",trace),j);return;}if(path.matches("/internal/v1/hall/rooms/\\d+/members/\\d+/leave")){String[]parts=path.split("/");long room=Long.parseLong(parts[5]),account=Long.parseLong(parts[7]);String requestId=String.valueOf(b.get("requestId"));b.put("requestId",requestId);reply(e,200,Map.of("code","OK","data",r.leave(account,requestId,room,trace,b),"traceId",trace),j);return;}if(!"/internal/v1/hall/rooms".equals(path))throw new HallError(404,"HALL_INTERNAL_ROUTE_NOT_FOUND","internal hall route not found");long account=Long.parseLong(String.valueOf(b.remove("accountId")));String requestId=String.valueOf(b.remove("requestId"));b.remove("roomId");b.remove("stateVersion");b.put("roomId",r.allocateRoomId(account,requestId));b.put("stateVersion",1L);b.put("_traceId",trace);b.putIfAbsent("ruleRevision",r.currentRuleRevision(Long.parseLong(String.valueOf(b.get("gameId"))),String.valueOf(b.get("playVersion")),String.valueOf(b.get("clientVersion"))));reply(e,200,Map.of("code","OK","data",saga.create(account,requestId,b),"traceId",trace),j);}catch(LobbyRoomAuthorityRejected x){reply(e,x.status(),authorityFailure(x,trace),j);}catch(HallError x){reply(e,x.status(),failurePayload(x.code(),x,trace),j);}catch(Exception x){Throwable root=x;while(root.getCause()!=null)root=root.getCause();System.err.println("hall internal request failed path="+e.getRequestURI().getPath()+" trace="+trace+" cause="+root.getClass().getSimpleName()+":"+String.valueOf(root.getMessage()));reply(e,400,failurePayload("HALL_INVALID_INTERNAL_REQUEST",x,trace),j);}}
 private static Object readHistory(RecordReplayQueryService records,long account,Map<String,String> q){
    long start=Long.parseLong(q.getOrDefault("startAt","0")),end=Long.parseLong(q.getOrDefault("endAt","0")),club=Long.parseLong(q.getOrDefault("clubId","0"));
    long cursor=Long.parseLong(q.getOrDefault("beforeRoomId","0"));
    if(!q.containsKey("recent"))return records.history(account,cursor,Integer.parseInt(q.getOrDefault("limit","20")),start,end,club);
    try{
        if(cursor!=0)throw new IllegalArgumentException("recent history has no cursor");
        return records.recentHistory(account,start,end,club,Integer.parseInt(q.get("recent")));
    }catch(IllegalArgumentException invalid){throw HallError.bad("HALL_RECENT_HISTORY_INVALID","仅可筛选今天的最近场次");}
 }
 private static void handle(JdbcLobbyRepository r,LobbyRequestAuthenticator a,ObjectMapper j,LobbyRoomCreateSaga saga,RecordReplayQueryService records,HttpExchange e)throws IOException{if (availability(e, j)) return;String trace=Optional.ofNullable(e.getRequestHeaders().getFirst("X-Trace-Id")).filter(v->!v.isBlank()).orElseGet(()->UUID.randomUUID().toString());try{long account=a.authenticate(e.getRequestHeaders().getFirst("Authorization"));String p=e.getRequestURI().getPath().substring("/api/v2/hall".length());Map<String,String>q=query(e.getRequestURI().getRawQuery());Object out;if("/play-filters".equals(p)&&"GET".equals(e.getRequestMethod()))out=r.playFilters(q.get("clientVersion"));else if("/catalog".equals(p)&&"GET".equals(e.getRequestMethod()))out=r.catalog(q.getOrDefault("regionCode","ALL"),q.get("clientVersion"));else if("/configuration".equals(p)&&"GET".equals(e.getRequestMethod()))out=r.configuration(Long.parseLong(q.getOrDefault("gameId","")),q.get("classificationRegionCode"),q.get("playVersion"),q.get("clientVersion"));else if("/history".equals(p)&&"GET".equals(e.getRequestMethod()))out=readHistory(records,account,q);else if(p.matches("/history/\\d+")&&"GET".equals(e.getRequestMethod()))out=records.detail(account,roomId(p));else if(p.matches("/replays/\\d+/\\d+/chunks")&&"GET".equals(e.getRequestMethod())){String[] parts=p.split("/");out=records.replay(account,Long.parseLong(parts[2]),Integer.parseInt(parts[3]),Long.parseLong(q.getOrDefault("afterSequence","0")),Integer.parseInt(q.getOrDefault("limit","100")));}else if("/rooms/active".equals(p)&&"GET".equals(e.getRequestMethod())){if(activeDiagnosticAllowed(e)){String id=UUID.randomUUID().toString();e.getResponseHeaders().set("X-Aoo-Hall-Diagnostic-Id",id);out=r.activeRoom(account,line->System.err.println("[HallActiveDiagnostic] id="+id+" "+line));}else out=r.activeRoom(account);
     String page=e.getRequestHeaders().getFirst("X-Page-Instance-Id");
     if(JdbcLobbyRepository.returnPage(page) && out instanceof Map<?,?> state && Boolean.FALSE.equals(state.get("active"))){
         String device=e.getRequestHeaders().getFirst("X-Device-Id");
         var actor=a.authenticatePrincipal(e.getRequestHeaders().getFirst("Authorization"),device);
         out=r.offerViewerReturn(actor,device,page);
     }}else if("/rooms".equals(p)&&"POST".equals(e.getRequestMethod())){String requestId=key(e);Map<String,Object>b=new HashMap<>(body(e,j,true));if(b.containsKey("regionCode")||b.containsKey("admission")||b.keySet().stream().anyMatch(key->key.startsWith("_admission")))throw HallError.bad("HALL_AUTHORITATIVE_FIELD_FORBIDDEN","authoritative routing or admission field is forbidden");Map<String,Object>admission=admission(e,b);b.put("_admissionIp",admission.get("ipAddress"));if(admission.containsKey("latitude")){b.put("_admissionLatitude",admission.get("latitude"));b.put("_admissionLongitude",admission.get("longitude"));}b.put("roomId",r.allocateRoomId(account,requestId));b.put("stateVersion",1L);b.put("_traceId",trace);out=saga.create(account,requestId,b); if(LobbyCreateDiagnostic.enabled()) { Map<String,Object> d=LobbyCreateDiagnostic.project(2001,b,out instanceof Map<?,?> m ? castMap(m) : Map.of(),200,e.getRemoteAddress().getAddress().getHostAddress()); System.err.println("[LobbyCreateDiagnostic] "+d); } }else if(p.matches("/rooms/\\d+")&&"GET".equals(e.getRequestMethod()))out=r.room(account,roomId(p));else if(p.matches("/rooms/\\d+/join")&&"POST".equals(e.getRequestMethod())){Map<String,Object>b=body(e,j);out=r.join(account,key(e),roomId(p),trace,admission(e,b));}else if(p.matches("/rooms/\\d+/onboarding/(claim|acknowledge|release)")&&"POST".equals(e.getRequestMethod()))out=handleRoomOnboarding(r,j,e,account,p);else if(p.matches("/rooms/\\d+/(leave|explicit-leave)")&&"POST".equals(e.getRequestMethod())){LobbyRequestAuthenticator.Principal actor=a.authenticatePrincipal(e.getRequestHeaders().getFirst("Authorization"),e.getRequestHeaders().getFirst("X-Device-Id"));Map<String,Object>b=body(e,j);out=r.authenticatedPageExit(actor,key(e),roomId(p),trace,b,p.endsWith("/explicit-leave"),
        e.getRequestHeaders().getFirst("X-Device-Id"),e.getRequestHeaders().getFirst("X-Page-Instance-Id"));}else if(p.matches("/rooms/\\d+/ticket")&&"POST".equals(e.getRequestMethod()))out=issueTicket(r,a,j,e,account,roomId(p));else throw new HallError(404,"HALL_ROUTE_NOT_FOUND","hall route not found");reply(e,200,Map.of("code","OK","data",out,"traceId",trace),j);}catch(SecurityException x){reply(e,403,failurePayload("HALL_RECORD_ACCESS_DENIED",x,trace),j);}catch(LobbyRoomAuthorityRejected x){reply(e,x.status(),authorityFailure(x,trace),j);}catch(HallError x){System.err.println("[HallRequestRejected] method="+e.getRequestMethod()+" path="+e.getRequestURI().getPath()+" status="+x.status()+" code="+x.code()+" operationId="+String.valueOf(key(e))+" traceId="+trace);reply(e,x.status(),failurePayload(x.code(),x,trace),j);}catch(NumberFormatException x){reply(e,400,failurePayload("HALL_INVALID_REQUEST",x,trace),j);}catch(Exception x){Throwable root=x;while(root.getCause()!=null)root=root.getCause();System.err.println("hall request failed path="+e.getRequestURI().getPath()+" trace="+trace+" cause="+root.getClass().getSimpleName()+":"+String.valueOf(root.getMessage()));reply(e,500,failurePayload("HALL_INTERNAL_ERROR",x,trace),j);}}
 private static Map<String,Object> handleRoomOnboarding(JdbcLobbyRepository repository, ObjectMapper json,
          HttpExchange exchange,long account,String path) throws IOException {
     byte[] bytes=exchange.getRequestBody().readNBytes(513);
     if(bytes.length==0||bytes.length>512)
         throw HallError.bad("HALL_INVALID_REQUEST","invalid room onboarding payload size");
     Map<String,Object> fields;
     try { fields=json.readValue(bytes,new TypeReference<>(){}); }
     catch(com.fasterxml.jackson.core.JsonProcessingException invalid) {
         throw HallError.bad("HALL_INVALID_REQUEST","invalid room onboarding payload");
     }
     if(fields==null)throw HallError.bad("HALL_INVALID_REQUEST","invalid room onboarding payload");
     var operation=RoomOnboardingStore.Operation.valueOf(path.substring(path.lastIndexOf('/')+1).toUpperCase(Locale.ROOT));
     return repository.roomOnboarding(account,roomId(path),operation,fields);
 }
 private static boolean activeDiagnosticAllowed(HttpExchange e){return activeDiagnosticAllowed(Boolean.getBoolean("aoo.hall.activeRecoveryDiagnostic.enabled"),e.getRemoteAddress()!=null&&e.getRemoteAddress().getAddress()!=null&&e.getRemoteAddress().getAddress().isLoopbackAddress(),e.getRequestHeaders().getFirst("X-Aoo-Hall-Recovery-Diagnostic"));}
 private static boolean activeDiagnosticAllowed(boolean enabled,boolean loopback,String optIn){return enabled&&loopback&&"1".equals(optIn);}
 private static Map<String,Object> issueTicket(JdbcLobbyRepository hall,LobbyRequestAuthenticator auth,ObjectMapper json,
                                               HttpExchange exchange,long account,long room)throws IOException{
     String device=String.valueOf(body(exchange,json).get("deviceFingerprint"));
     String page=exchange.getRequestHeaders().getFirst("X-Page-Instance-Id");
     if(!JdbcLobbyRepository.returnPage(page) && !hall.requiresMahjongTicketSession(room))return hall.ticket(account,key(exchange),room,device);
     String authorizedDevice=exchange.getRequestHeaders().getFirst("X-Device-Id");
     if(!device.equals(authorizedDevice))throw new HallError(401,"HALL_UNAUTHORIZED","valid account bearer assertion required");
     var principal=auth.authenticatePrincipal(exchange.getRequestHeaders().getFirst("Authorization"),authorizedDevice);
     return hall.ticketForPage(account,key(exchange),room,device,principal,page);
 }
 public static String canonicalFailureCode(Throwable failure){if(failure instanceof HallError x)return x.canonicalCode();if(failure instanceof LobbyRoomAuthorityRejected x)return LobbyHttpRoomAuthorityPort.canonicalCode(x.code(),x.getMessage(),x.status());return ErrorCodeCatalog.classify(failure,"UPSTREAM_UNAVAILABLE");}
 private static Map<String,Object> castMap(Map<?,?> m){Map<String,Object>o=new LinkedHashMap<>();for(var e:m.entrySet())if(e.getKey()!=null)o.put(String.valueOf(e.getKey()),e.getValue());return o;}
 private static Map<String,Object> failurePayload(String rawCode,Throwable failure,String trace){return Map.of("code",rawCode,"canonicalCode",canonicalFailureCode(failure),"message",String.valueOf(failure.getMessage()),"traceId",trace);}
 public static Map<String,Object> authorityFailure(LobbyRoomAuthorityRejected failure,String trace){return failurePayload(failure.code(),failure,trace);}
 private static Map<String,Object> body(HttpExchange e,ObjectMapper j)throws IOException{return body(e,j,false);}
 private static Map<String,Object> body(HttpExchange e,ObjectMapper j,boolean exactBaseScore)throws IOException{
  byte[] b=e.getRequestBody().readAllBytes();
  if(b.length==0)return Map.of();
  if(b.length>1048576)throw HallError.bad("HALL_INVALID_REQUEST","request body too large");
  Map<String,Object> parsed=j.readValue(b,new TypeReference<>(){});
  if(!exactBaseScore||!(parsed.get("rules") instanceof Map<?,?> submitted)
      ||!(submitted.get(RoomBaseScore.REQUEST_KEY) instanceof Number))return parsed;
  Map<String,Object> exact=j.readerFor(new TypeReference<Map<String,Object>>(){})
      .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).readValue(b);
  if(exact.get("rules") instanceof Map<?,?> rulesWithExactNumbers){
   Map<String,Object> patched=castMap(submitted);
   patched.put(RoomBaseScore.REQUEST_KEY,rulesWithExactNumbers.get(RoomBaseScore.REQUEST_KEY));
   parsed.put("rules",patched);
  }
  return parsed;
 }private static Map<String,Object>admission(HttpExchange e,Map<String,Object>body){if(body.containsKey("admission")||body.keySet().stream().anyMatch(key->key.startsWith("_admission")))throw HallError.bad("HALL_AUTHORITATIVE_FIELD_FORBIDDEN","internal admission fields are forbidden");Map<String,Object>out=new LinkedHashMap<>();out.put("ipAddress",e.getRemoteAddress().getAddress().getHostAddress());Object latitude=body.get("latitude"),longitude=body.get("longitude");if(latitude!=null||longitude!=null){if(!(latitude instanceof Number lat)||!(longitude instanceof Number lon))throw HallError.bad("HALL_INVALID_REQUEST","latitude and longitude must both be numeric");out.put("latitude",lat.doubleValue());out.put("longitude",lon.doubleValue());}return Map.copyOf(out);}private static long roomId(String p){return Long.parseLong(p.split("/")[2]);}private static String key(HttpExchange e){String value=e.getRequestHeaders().getFirst("X-Idempotency-Key");return value==null?e.getRequestHeaders().getFirst("Idempotency-Key"):value;}private static Map<String,String>query(String raw){Map<String,String>o=new HashMap<>();if(raw!=null)for(String pair:raw.split("&")){int i=pair.indexOf('=');if(i>0)o.put(URLDecoder.decode(pair.substring(0,i),StandardCharsets.UTF_8),URLDecoder.decode(pair.substring(i+1),StandardCharsets.UTF_8));}return o;}private static Map<String,Object>error(String c,String m){return Map.of("error",Map.of("code",c,"message",m));}private static void reply(HttpExchange e,int status,Object v,ObjectMapper j)throws IOException{LobbyCreateDiagnostic.recordStatus(status);byte[]b=j.writeValueAsBytes(v);e.getResponseHeaders().set("Content-Type","application/json; charset=utf-8");e.getResponseHeaders().set("Cache-Control","no-store");e.sendResponseHeaders(status,b.length);e.getResponseBody().write(b);e.close();}
 /** Mounts the optional process-wide feature with exactly the established Hall IP resolver. */
 public static void mountWaitingSwitch(HttpServer server,JdbcLobbyRepository repository,LobbyRequestAuthenticator auth,ObjectMapper json,
        LobbyHttpRoomAuthorityPort authority,HallSeatCommandGate seatGate,
        com.aoo.bcg.common.authority.WaitingSwitchRollout mode){
    var feature=new WaitingSwitchHall<>(auth,authority,seatGate);
    if(mode.servesReceipts())repository.installWaitingExitFence((actor,room)->feature.requiresExplicitExit(actor,room));
    new WaitingSwitchHallHttp(feature,json,(exchange,body)->{
       // V1 has no client location fields. The existing verified IP resolver is
       // reused; GPS-required target rooms stay closed without valid evidence.
       var value=admission(exchange,Map.of());
       return new com.aoo.bcg.gamespi.RoomAdmissionAuthority.Admission((String)value.get("ipAddress"),null,null);
    },mode).mount(server);
 }
 public static void mountClubTemplates(HttpServer server, JdbcLobbyRepository repository,
            LobbyRequestAuthenticator authenticator, ObjectMapper json, LobbyRoomCreateSaga saga,
            LobbyClubTemplateHttpRoutes.TemplateResolver resolver) {
        LobbyClubTemplateHttpRoutes.mount(server, repository, authenticator, json, saga, resolver);
    }

    /** The public transport signal contains no user data and performs no business lookup. */
    private static boolean availability(HttpExchange request, ObjectMapper json) throws IOException {
        if (!"GET".equals(request.getRequestMethod())
                || !"/api/v2/hall/availability".equals(request.getRequestURI().getRawPath())
                || request.getRequestURI().getRawQuery() != null) {
            return false;
        }
        reply(request, 200, Map.of("service", "hall", "status", "UP"), json);
        return true;
    }
}
