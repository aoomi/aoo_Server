package com.aoo.bcg.lobby;

import com.aoo.bcg.hall.http.HallError;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/** Separate capability: it can never change the actor of Hall's own history or replay handlers. */
public final class LobbyClubMemberHistoryHttpRoutes {
    static final String PATH="/api/v2/hall/club-member-history";
    private static final Set<String> INPUTS=Set.of("clubId","targetAccountId","startAt","endAt","beforeRoomId","limit");
    private static final ZoneId CLUB_DAY=ZoneId.of("Asia/Shanghai");
    private static final long MAX_WINDOW=Duration.ofDays(90).toMillis();
    private static final System.Logger LOG=System.getLogger(LobbyClubMemberHistoryHttpRoutes.class.getName());
    private LobbyClubMemberHistoryHttpRoutes(){}

    @FunctionalInterface
    public interface HistoryQuery<T> {
        T read(long actor,long clubId,long target,long start,long end,long before,int limit) throws SQLException;
    }

    public static void mount(HttpServer server,HistoryQuery<?> history,LobbyRequestAuthenticator auth,ObjectMapper json,Clock clock) {
        Objects.requireNonNull(history);Objects.requireNonNull(auth);Objects.requireNonNull(json);Objects.requireNonNull(clock);
        server.createContext(PATH, exchange -> handle(exchange,history,auth,json,clock));
    }

    private static void handle(HttpExchange exchange,HistoryQuery<?> history,
            LobbyRequestAuthenticator auth,ObjectMapper json,Clock clock) throws IOException {
        String trace=UUID.randomUUID().toString();
        int status;
        Map<String,?> payload;
        try {
            if(!PATH.equals(exchange.getRequestURI().getPath()))throw HallError.notFound("not found");
            if(!"GET".equals(exchange.getRequestMethod())) {
                exchange.getResponseHeaders().set("Allow","GET");
                throw new HallError(405,"HALL_METHOD_NOT_ALLOWED","only GET is supported");
            }
            long actor=auth.authenticate(exchange.getRequestHeaders().getFirst("Authorization"));
            var request=parse(exchange.getRequestURI().getRawQuery(),clock);
            var page=history.read(actor,request.clubId(),request.targetAccountId(),request.startAt(),
                    request.endAt(),request.beforeRoomId(),request.limit());
            payload=Map.of("code","OK","data",page,"traceId",trace);status=200;
        } catch(HallError error) {
            payload=error(error.code(),error.getMessage(),trace);status=error.status();
        } catch(SecurityException denied) {
            payload=error("HALL_CLUB_MEMBER_HISTORY_FORBIDDEN","无权查看该成员在本圈的战绩",trace);status=403;
        } catch(SQLException|RuntimeException failure) {
            // No account IDs, profile fields, query data, credentials, or history payload in logs.
            LOG.log(System.Logger.Level.WARNING,"Club member history unavailable: trace={0}, type={1}",trace,failure.getClass().getSimpleName());
            payload=error("HALL_CLUB_MEMBER_HISTORY_UNAVAILABLE","暂时无法读取本圈成员战绩",trace);status=503;
        }
        byte[] bytes=json.writeValueAsBytes(payload);
        exchange.getResponseHeaders().set("Content-Type","application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control","no-store");
        exchange.sendResponseHeaders(status,bytes.length);
        try(var body=exchange.getResponseBody()){body.write(bytes);}
    }

    static Request parse(String rawQuery,Clock clock) {
        if(rawQuery==null||rawQuery.isBlank()||rawQuery.length()>512)throw invalid();
        Map<String,String> values=new HashMap<>();
        for(String pair:rawQuery.split("&",-1)) {
            String[] parts=pair.split("=",2);
            if(parts.length!=2)throw invalid();
            String key=decode(parts[0]);
            if(!INPUTS.contains(key)||values.putIfAbsent(key,decode(parts[1]))!=null)throw invalid();
        }
        long club=number(values,"clubId",false),target=number(values,"targetAccountId",false);
        long start=number(values,"startAt",false),end=number(values,"endAt",false);
        long before=values.containsKey("beforeRoomId")?number(values,"beforeRoomId",true):0;
        long limit=values.containsKey("limit")?number(values,"limit",false):20;
        LocalDate today=clock.instant().atZone(CLUB_DAY).toLocalDate();
        long oldest=today.minusDays(90).atStartOfDay(CLUB_DAY).toInstant().toEpochMilli();
        long tomorrow=today.plusDays(1).atStartOfDay(CLUB_DAY).toInstant().toEpochMilli();
        if(limit>50||start<oldest||end>tomorrow||end<=start||end-start>MAX_WINDOW)throw invalid();
        return new Request(club,target,start,end,before,(int)limit);
    }
    private static long number(Map<String,String> values,String key,boolean zero) {
        String text=values.get(key);
        if(text==null||!text.matches(zero?"0|[1-9][0-9]{0,18}":"[1-9][0-9]{0,18}"))throw invalid();
        try { return Long.parseLong(text); } catch(NumberFormatException invalid) { throw invalid(); }
    }
    private static String decode(String text) {
        try { return URLDecoder.decode(text,StandardCharsets.UTF_8); } catch(IllegalArgumentException invalid) { throw invalid(); }
    }
    private static HallError invalid(){return HallError.bad("HALL_CLUB_MEMBER_HISTORY_INVALID","请检查亲友圈、成员、查询日期或分页参数");}
    private static Map<String,String> error(String code,String message,String trace){return Map.of("code",code,"message",message,"traceId",trace);}
    record Request(long clubId,long targetAccountId,long startAt,long endAt,long beforeRoomId,int limit){}
}
