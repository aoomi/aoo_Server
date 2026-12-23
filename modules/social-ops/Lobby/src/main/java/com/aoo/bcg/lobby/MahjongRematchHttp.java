package com.aoo.bcg.lobby;

import com.aoo.bcg.hall.http.HallError;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/** Opt-in wiring; no Booth/Bootstrap uses this until all live authority ports are available. */
final class MahjongRematchHttp {
    private static final String PATH="/api/v2/hall/mahjong-rematch/";
    private static final Pattern ROUTE=Pattern.compile("/([1-9][0-9]{5})/(present|continue|status|leave)");
    @FunctionalInterface interface Auth { LobbyRequestAuthenticator.Principal resolve(HttpExchange exchange); }
    @FunctionalInterface interface NetworkContext { Map<String,Object> admission(HttpExchange exchange); }

    static boolean mountIfEnabled(HttpServer server,LobbyRequestAuthenticator auth,MahjongRematchWorkflow workflow,
                                  ObjectMapper json,NetworkContext admission) {
        if(!MahjongRematchFeature.configured())return false;
        mount(server,exchange->auth.authenticatePrincipal(exchange.getRequestHeaders().getFirst("Authorization"),
                exchange.getRequestHeaders().getFirst("X-Device-Id")),workflow,json,admission);
        MahjongRematchFeature.installed();
        return true;
    }

    static void mount(HttpServer server,Auth auth,MahjongRematchWorkflow workflow,ObjectMapper json,NetworkContext admission){
        Objects.requireNonNull(server);Objects.requireNonNull(auth);Objects.requireNonNull(workflow);
        Objects.requireNonNull(json);Objects.requireNonNull(admission);
        server.createContext(PATH,exchange->{
            try{
                var route=ROUTE.matcher(exchange.getRequestURI().getPath().substring(PATH.length()-1));
                if(!route.matches())throw HallError.notFound("续开入口不存在");
                long source=Long.parseLong(route.group(1));String action=route.group(2);
                boolean status="status".equals(action);
                if(!(status?"GET":"POST").equals(exchange.getRequestMethod()))
                    throw new HallError(405,"HALL_METHOD_NOT_ALLOWED","不支持此操作");
                var player=auth.resolve(exchange);
                var viewer=new MahjongRematchPolicy.Viewer(player.accountId(),player.accountSessionId());
                // No client chooses the original rules, scope, accounts or successor ids.
                if(exchange.getRequestBody().readNBytes(1).length!=0)
                    throw HallError.bad("HALL_INVALID_REQUEST","续开不接受客户端规则或成员");
                if("present".equals(action)){workflow.present(source,viewer);reply(exchange,json,200,Map.of("code","OK"));return;}
                if("leave".equals(action)){
                    boolean released=workflow.leaveTerminalSeat(source,viewer);
                    reply(exchange,json,200,Map.of("code","OK","data",Map.of("released",released)));return;
                }
                var result=status?workflow.status(source,viewer):workflow.continueFrom(source,viewer,Map.copyOf(admission.admission(exchange)));
                var payload=new LinkedHashMap<String,Object>();
                payload.put("status",result.status());
                if(result.targetRoom()>0)payload.put("roomId",result.targetRoom());
                if(result.expiresAt()!=null)payload.put("expiresAtMs",result.expiresAt().toEpochMilli());
                if(!result.message().isBlank())payload.put("message",result.message());
                if(result.readyRequestId()!=null)payload.put("readyRequestId",result.readyRequestId());
                reply(exchange,json,200,Map.of("code","OK","data",payload));
            }catch(HallError e){reply(exchange,json,e.status(),Map.of("code",e.code(),"message",e.getMessage()));}
            catch(Exception e){reply(exchange,json,503,Map.of("code","HALL_REMATCH_RETRY","message","续开处理中，请稍后重试"));}
        });
    }

    private static void reply(HttpExchange exchange,ObjectMapper json,int status,Map<String,?> payload)throws IOException{
        byte[] bytes=json.writeValueAsBytes(payload);
        exchange.getResponseHeaders().set("Content-Type","application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control","no-store");
        exchange.sendResponseHeaders(status,bytes.length);
        try(var body=exchange.getResponseBody()){body.write(bytes);}
        finally{exchange.close();}
    }
}
