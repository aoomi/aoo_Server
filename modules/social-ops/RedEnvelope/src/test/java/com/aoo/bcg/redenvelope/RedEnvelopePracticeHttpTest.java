package com.aoo.bcg.redenvelope;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.SplittableRandom;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;

import static com.aoo.bcg.redenvelope.RedEnvelopePracticeHttp.BASE;
import static com.aoo.bcg.redenvelope.RedEnvelopePracticeTest.CLOCK;
import static org.junit.jupiter.api.Assertions.*;

final class RedEnvelopePracticeHttpTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String COMMAND = """
        {"presetId":"joy-1000","shareCount":5,"mineDigit":7,"minePosition":2}
        """;

    @Test void defaultIsUnregisteredAndPublicBindCannotEnableIt() throws Exception {
        try (var f = new Fixture(false)) {
            assertEquals(404, f.call("GET", "/config", 1, null, null).statusCode());
        }
        var publicBind = HttpServer.create(new InetSocketAddress("0.0.0.0", 0), 0);
        try {
            assertThrows(IllegalArgumentException.class, () -> routes().mount(publicBind, true));
        } finally {
            publicBind.stop(0);
        }
    }

    @Test void actualHttpRoundTripAndValidation() throws Exception {
        try (var f = new Fixture(true)) {
            assertCode(f.call("GET", "/config", 0, null, null), 401, "UNAUTHENTICATED");
            assertCode(f.call("GET", "/config", -1, null, null), 401, "UNAUTHENTICATED");
            assertEquals(9, data(f.call("GET", "/config", 1, null, null)).get("presets").size());
            assertCode(f.call("POST", "/packs", 1, COMMAND, null), 400, "INVALID_IDEMPOTENCY_KEY");
            assertCode(f.call("POST", "/packs", 1, COMMAND.replace("1000", "9999"), "fixture:a"), 400, "INVALID_PRESET");
            assertCode(f.call("POST", "/packs", 1, COMMAND.replace("5", "11"), "fixture:a"), 400, "INVALID_SHARE_COUNT");
            assertCode(f.call("POST", "/packs", 1, COMMAND.replace("\"minePosition\":2", "\"minePosition\":4"), "fixture:a"),
                400, "INVALID_MINE");
            assertCode(f.call("POST", "/packs", 1, COMMAND.replace("\"mineDigit\":7", "\"mineDigit\":7.0"), "fixture:a"),
                400, "INVALID_REQUEST");
            assertCode(f.call("POST", "/packs", 1, COMMAND.replace("\"mineDigit\":7", "\"mineDigit\":7,\"mineDigit\":8"), "fixture:a"),
                400, "INVALID_REQUEST");
            assertCode(f.call("POST", "/packs", 1, COMMAND + "{}", "fixture:a"), 400, "INVALID_REQUEST");
            assertCode(f.call("POST", "/packs", 1, " ".repeat(4097), "fixture:a"), 413, "PAYLOAD_TOO_LARGE");
            assertCode(f.call("GET", "/packs?stageId=other", 1, null, null), 400, "INVALID_STAGE");
            assertCode(f.call("GET", "/packs?limit=101", 1, null, null), 400, "INVALID_LIMIT");

            var pack = data(f.call("POST", "/packs", 1, COMMAND, "fixture:a"));
            var id = pack.get("id").asText();
            assertEquals("我", pack.get("senderNickname").asText());
            assertEquals("joy", pack.get("stageId").asText());
            assertEquals(5, pack.get("remainingShares").asInt());
            assertFalse(pack.has("accountId"));
            assertEquals(id, data(f.call("POST", "/packs", 1, COMMAND, "fixture:a")).get("id").asText());
            assertCode(f.call("POST", "/packs", 1, COMMAND.replace("1000", "1200"), "fixture:a"),
                409, "IDEMPOTENCY_CONFLICT");
            assertCode(f.call("POST", "/packs/" + id + "/claim", 2, "{\"accountId\":1}", null),
                400, "INVALID_REQUEST");
            assertCode(f.call("GET", "/packs/" + id + "/claim", 2, null, null), 405, "METHOD_NOT_ALLOWED");
            assertEquals("练习白鹭", data(f.call("GET", "/packs/" + id, 2, null, null)).get("senderNickname").asText());
            var rr = data(f.call("POST", "/packs/" + id + "/claim", 2, "{}", null));
            assertEquals(4, rr.get("pack").get("remainingShares").asInt());
            assertTrue(rr.get("pack").get("claimedByMe").asBoolean());
            assertTrue(rr.get("claim").get("coinAmount").asInt() > 0);
            assertCode(f.call("POST", "/packs/" + id + "/claim", 2, "{}", null), 409, "ALREADY_CLAIMED");
            assertEquals(1, data(f.call("GET", "/history", 2, null, null)).get("claims").size());
            assertEquals(0, data(f.call("GET", "/history", 1, null, null)).get("claims").size());
            assertEquals(0, data(f.call("GET", "/packs?stageId=advanced", 1, null, null)).get("packs").size());
            assertEquals(1, data(f.call("GET", "/packs?stageId=joy", 1, null, null)).get("packs").size());

            var defaultFive = data(f.call("POST", "/packs", 1, COMMAND.replace("\"shareCount\":5,", ""), "fixture:b"));
            assertEquals(5, defaultFive.get("shareCount").asInt());
        }
    }

    @Test void concurrentCreateRetriesAllocateOnlyOnePack() throws Exception {
        try (var f = new Fixture(true)) {
            var responses = new ArrayList<CompletableFuture<HttpResponse<String>>>();
            for (int i = 0; i < 16; i++) {
                responses.add(f.client.sendAsync(f.request("POST", "/packs", 1, COMMAND, "retry:one"),
                    HttpResponse.BodyHandlers.ofString()));
            }
            CompletableFuture.allOf(responses.toArray(CompletableFuture[]::new)).get();
            var ids = new HashSet<String>();
            for (var response : responses) ids.add(data(response.join()).get("id").asText());
            assertEquals(1, ids.size());
            assertEquals(1, data(f.call("GET", "/packs", 1, null, null)).get("packs").size());
        }
    }

    @Test void concurrentRealRequestsConserveThePackAndAwardNoDuplicate() throws Exception {
        try (var f = new Fixture(true)) {
            var id = data(f.call("POST", "/packs", 1, COMMAND, "race:01")).get("id").asText();
            var endpoint = "/packs/" + id + "/claim";
            var actorIds = new ArrayList<Integer>();
            var pending = new ArrayList<CompletableFuture<HttpResponse<String>>>();
            for (int repeat = 0; repeat < 3; repeat++) {
                for (int actor = 10; actor < 22; actor++) {
                    actorIds.add(actor);
                    pending.add(f.client.sendAsync(f.request("POST", endpoint, actor, "{}", null),
                        HttpResponse.BodyHandlers.ofString()));
                }
            }
            CompletableFuture.allOf(pending.toArray(CompletableFuture[]::new)).get();
            int success = 0;
            int amount = 0;
            var recipients = new HashSet<Integer>();
            for (int i = 0; i < pending.size(); i++) {
                var r = pending.get(i).join();
                if (r.statusCode() == 200) {
                    var share = data(r).get("claim");
                    int n = share.get("coinAmount").asInt();
                    amount += n;
                    success++;
                    assertTrue(recipients.add(actorIds.get(i)), "same identity cannot receive a second share");
                    assertEquals(n >= 10 && (n / 10) % 10 == 7, share.get("mineHit").asBoolean());
                } else {
                    assertEquals(409, r.statusCode());
                    assertTrue(java.util.Set.of("ALREADY_CLAIMED", "PACK_EXHAUSTED").contains(JSON.readTree(r.body()).get("code").asText()));
                }
            }
            assertEquals(5, success);
            assertEquals(1000, amount);
            var end = data(f.call("GET", "/packs/" + id, 1, null, null));
            assertEquals("EXHAUSTED", end.get("status").asText());
            assertEquals(0, end.get("remainingShares").asInt());
            for (int actor : recipients) assertEquals(1, data(f.call("GET", "/history", actor, null, null)).get("claims").size());
            assertCode(f.call("POST", endpoint, 37, "{}", null), 409, "PACK_EXHAUSTED");
        }
    }

    private static RedEnvelopePracticeHttp routes() {
        return new RedEnvelopePracticeHttp(new RedEnvelopePractice(CLOCK, new SplittableRandom(740)), authorization -> {
            // This fixture authenticator does not accept real account credentials; it is not in the runtime artifact.
            if (!authorization.matches("Bearer synthetic-[1-9][0-9]{0,2}")) throw new SecurityException("fixture only");
            int id = Integer.parseInt(authorization.substring("Bearer synthetic-".length()));
            return id == 1 ? RedEnvelopePracticeTest.SENDER : RedEnvelopePractice.Principal.account(id);
        }, JSON);
    }

    private static JsonNode data(HttpResponse<String> r) throws Exception {
        assertCode(r, 200, "OK");
        assertEquals("no-store", r.headers().firstValue("Cache-Control").orElse(""));
        return JSON.readTree(r.body()).get("data");
    }

    private static void assertCode(HttpResponse<String> r, int status, String code) throws Exception {
        assertEquals(status, r.statusCode(), r.body());
        assertEquals(code, JSON.readTree(r.body()).get("code").asText(), r.body());
    }

    private static final class Fixture implements AutoCloseable {
        final HttpServer server;
        final java.util.concurrent.ExecutorService executor;
        final HttpClient client;
        Fixture(boolean enabled) throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 32);
            executor = Executors.newVirtualThreadPerTaskExecutor();
            server.setExecutor(executor);
            assertEquals(enabled, routes().mount(server, enabled));
            server.start();
            client = HttpClient.newHttpClient();
        }
        HttpRequest request(String method, String path, int actor, String body, String op) {
            var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + BASE + path))
                .timeout(java.time.Duration.ofSeconds(10));
            if (actor != 0) b.header("Authorization", "Bearer synthetic-" + actor);
            if (op != null) b.header("Idempotency-Key", op);
            if (body != null) b.header("Content-Type", "application/json");
            return b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build();
        }
        HttpResponse<String> call(String method, String path, int actor, String body, String op) throws Exception {
            return client.send(request(method, path, actor, body, op), HttpResponse.BodyHandlers.ofString());
        }
        public void close() {
            server.stop(0);
            client.close();
            executor.shutdownNow();
        }
    }
}
