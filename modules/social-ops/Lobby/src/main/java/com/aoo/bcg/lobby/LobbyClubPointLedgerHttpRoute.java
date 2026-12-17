package com.aoo.bcg.lobby;

import com.aoo.bcg.hall.http.HallError;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Read-only concrete-Club capability; no legacy or general dispatch surface. */
public final class LobbyClubPointLedgerHttpRoute {
    static final String PATH="/api/v2/hall/club-point-ledger";
    private static final Set<String> INPUTS=Set.of("clubId","targetAccountId","ledgerCategory","getType","pageNum");
    private LobbyClubPointLedgerHttpRoute(){}
    @FunctionalInterface public interface Reader {
        Map<String,Object> read(long actor,long club,long target,String category,int date,int page);
    }
    public static void mount(HttpServer server, Reader reader, LobbyRequestAuthenticator auth,ObjectMapper json) {
        server.createContext(PATH, exchange -> handle(exchange,reader,auth,json));
    }

    private static void handle(HttpExchange e,Reader reader,LobbyRequestAuthenticator auth,ObjectMapper json)throws IOException {
        String trace=UUID.randomUUID().toString();
        Map<String,?> body;
        int status;
        try {
            if(!PATH.equals(e.getRequestURI().getPath()))throw HallError.notFound("not found");
            if(!"GET".equals(e.getRequestMethod())){
                e.getResponseHeaders().set("Allow","GET");
                throw new HallError(405,"HALL_METHOD_NOT_ALLOWED","only GET is supported");
            }
            long actor=auth.authenticate(e.getRequestHeaders().getFirst("Authorization"));
            var q=parse(e.getRequestURI().getRawQuery());
            body=Map.of("code","OK","traceId",trace,"data",reader.read(actor,q.club,q.target,q.category,q.date,q.page));
            status=200;
        }catch(HallError failure){status=failure.status();body=error(failure.code(),trace);}
        catch(SecurityException failure){status=403;body=error("HALL_CLUB_POINT_LEDGER_FORBIDDEN",trace);}
        catch(IllegalArgumentException failure){status=400;body=error("HALL_CLUB_POINT_LEDGER_INVALID",trace);}
        catch(RuntimeException failure){status=503;body=error("HALL_CLUB_POINT_LEDGER_UNAVAILABLE",trace);}
        byte[] response=json.writeValueAsBytes(body);
        e.getResponseHeaders().set("Content-Type","application/json; charset=utf-8");
        e.getResponseHeaders().set("Cache-Control","no-store");
        e.sendResponseHeaders(status,response.length);
        try(var output=e.getResponseBody()){output.write(response);}
    }
    private static Map<String,String> error(String code,String trace){return Map.of("code",code,"traceId",trace);}
    static Query parse(String raw){
        if(raw==null||raw.isBlank()||raw.length()>512)throw new IllegalArgumentException();
        var args = new HashMap<String,String>();
        for(String fragment:raw.split("&",-1)){
            var kv=fragment.split("=",2);
            if(kv.length!=2)throw new IllegalArgumentException();
            String key=URLDecoder.decode(kv[0],StandardCharsets.UTF_8);
            if(!INPUTS.contains(key)||args.putIfAbsent(key,URLDecoder.decode(kv[1],StandardCharsets.UTF_8))!=null)
                throw new IllegalArgumentException();
        }
        String category=args.get("ledgerCategory"), date=args.get("getType");
        if(category==null||!category.matches("[A-Z_]{2,32}")||date==null||!date.matches("[0-3]"))
            throw new IllegalArgumentException();
        long club=id(args.get("clubId")), target=args.containsKey("targetAccountId")?id(args.get("targetAccountId")):0;
        long page=args.containsKey("pageNum")?id(args.get("pageNum")):1;
        if(page>Integer.MAX_VALUE)throw new IllegalArgumentException();
        return new Query(club,target,category,Integer.parseInt(date),(int)page);
    }
    private static long id(String s){
        if(s==null||!s.matches("[1-9][0-9]{0,18}"))throw new IllegalArgumentException();
        return Long.parseLong(s);
    }
    record Query(long club,long target,String category,int date,int page){}
}
