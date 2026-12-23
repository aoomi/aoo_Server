package com.aoo.bcg.lobby;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import core.replay.RecordReplayQueryService;
import core.replay.ReplayCodeRepository;
import core.replay.ReplayCodeService;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

final class LobbyAvailabilityRouteTest {
    private static <T> T unused(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (obj, method, argv) -> { throw new AssertionError("unexpected business call " + method.getName()); }));
    }

    @Test void probeUsesExactGetWithoutAnonymousBusinessAccess() throws Exception {
        var json = new ObjectMapper();
        var db = unused(DataSource.class);
        var auth = new LobbyRequestAuthenticator(db, Clock.systemUTC());
        var saga = new LobbyRoomCreateSaga(unused(LobbyRoomCreateSaga.Store.class),
                unused(LobbyRoomCreateSaga.BillingPort.class), unused(LobbyRoomCreateSaga.RoomPort.class),
                command -> command, unused(LobbyRoomCreateSaga.AuthorityPort.class));
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 4);
        try (var http = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
                .connectTimeout(Duration.ofSeconds(2)).build()) {
            LobbyHttpRoutes.mount(server, null, auth, json, saga, new RecordReplayQueryService(db, json),
                    new ReplayCodeService(unused(ReplayCodeRepository.class)), "t".repeat(32));
            server.start();
            String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v2/hall/";
            for (var path : List.of("availability", "availability/", "availability?clientVersion=3.8.8",
                    "play-filters", "play-filters?clientVersion=3.8.8", "rooms/active", "configuration")) {
                var request = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(3));
                var response = http.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
                if (path.equals("availability")) {
                    assertEquals(200, response.statusCode());
                    assertEquals(Map.of("service", "hall", "status", "UP"), json.readValue(response.body(), Map.class));
                    assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
                    response = http.send(request.POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
                }
                assertEquals(401, response.statusCode(), path);
                assertEquals("HALL_UNAUTHORIZED", json.readTree(response.body()).get("code").asText());
            }
        } finally {
            server.stop(0);
        }
    }
}
