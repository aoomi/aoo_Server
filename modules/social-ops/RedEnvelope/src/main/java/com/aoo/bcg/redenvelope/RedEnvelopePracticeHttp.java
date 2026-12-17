package com.aoo.bcg.redenvelope;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static com.aoo.bcg.redenvelope.RedEnvelopePractice.reject;

/**
 * Explicit local rehearsal adapter. Not mounted by the real Gateway or Bootstrap.
 * The host must supply a trusted authenticator; identity is never taken from JSON/query.
 */
public final class RedEnvelopePracticeHttp {
    public static final String BASE = "/api/v2/practice/red-envelopes";
    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_JSON = 4096;
    private static final Set<String> CREATE_FIELDS = Set.of("presetId", "shareCount", "mineDigit", "minePosition");

    @FunctionalInterface
    public interface Authenticator {
        RedEnvelopePractice.Principal authenticate(String authorization);
    }

    private final RedEnvelopePractice practice;
    private final Authenticator auth;
    private final ObjectMapper json;

    public RedEnvelopePracticeHttp(RedEnvelopePractice practice, Authenticator auth, ObjectMapper json) {
        this.practice = Objects.requireNonNull(practice);
        this.auth = Objects.requireNonNull(auth);
        this.json = Objects.requireNonNull(json);
    }

    /** Disabled unless explicitly requested and listening on a loopback interface. */
    public boolean mount(HttpServer server, boolean enabled) {
        if (!enabled) return false;
        var bind = Objects.requireNonNull(server).getAddress();
        if (bind == null || bind.getAddress() == null || !bind.getAddress().isLoopbackAddress()) {
            throw new IllegalArgumentException("practice service requires a loopback bind");
        }
        server.createContext(BASE + "/", this::handle);
        return true;
    }

    private void handle(HttpExchange http) throws IOException {
        try (http) {
            try {
                if (!http.getRemoteAddress().getAddress().isLoopbackAddress()) {
                    throw reject(403, "PRACTICE_LOCAL_ONLY", "练习服务仅在本机开放");
                }
                var principal = principal(http);
                var path = http.getRequestURI().getRawPath().substring(BASE.length());
                var method = http.getRequestMethod();
                Object data;
                switch (path) {
                    case "/config" -> {
                        requireMethod(http, "GET");
                        query(http, Set.of());
                        data = practice.config();
                    }
                    case "/packs" -> {
                        if (method.equals("GET")) {
                            var q = query(http, Set.of("stageId", "limit"));
                            data = Map.of("packs", practice.packs(principal, q.get("stageId"), limit(q)));
                        } else {
                            requireMethod(http, "POST", "GET, POST");
                            query(http, Set.of());
                            var body = body(http, CREATE_FIELDS, false);
                            data = practice.create(principal, http.getRequestHeaders().getFirst("Idempotency-Key"),
                                new RedEnvelopePractice.Create(text(body, "presetId"),
                                    body.has("shareCount") ? integer(body, "shareCount") : practice.config().shareCount().defaultValue(),
                                    integer(body, "mineDigit"), integer(body, "minePosition")));
                        }
                    }
                    case "/history" -> {
                        requireMethod(http, "GET");
                        data = Map.of("claims", practice.history(principal, limit(query(http, Set.of("limit")))));
                    }
                    default -> {
                        if (!path.matches("/packs/practice-re-[1-9][0-9]{0,11}(/claim)?")) {
                            throw reject(404, "NOT_FOUND", "练习入口不存在");
                        }
                        query(http, Set.of());
                        var id = path.substring("/packs/".length());
                        if (id.endsWith("/claim")) {
                            requireMethod(http, "POST");
                            body(http, Set.of(), true);
                            data = practice.claim(principal, id.substring(0, id.length() - "/claim".length()));
                        } else {
                            requireMethod(http, "GET");
                            data = practice.get(principal, id);
                        }
                    }
                }
                send(http, 200, Map.of("code", "OK", "data", data));
            } catch (RedEnvelopePractice.Rejected rejected) {
                send(http, rejected.status(), Map.of("code", rejected.code(), "message", rejected.getMessage()));
            } catch (RuntimeException unexpected) {
                send(http, 500, Map.of("code", "PRACTICE_UNAVAILABLE", "message", "练习服务暂不可用"));
            }
        }
    }

    private RedEnvelopePractice.Principal principal(HttpExchange http) {
        String authorization = http.getRequestHeaders().getFirst("Authorization");
        if (authorization == null || !authorization.startsWith("Bearer ") || authorization.length() > 4096) {
            throw reject(401, "UNAUTHENTICATED", "请使用已验证的练习身份");
        }
        try {
            var viewer = auth.authenticate(authorization);
            if (viewer != null) return viewer;
        } catch (SecurityException denied) {
            // Map every issuer rejection to the same unauthenticated sentinel below; never expose token or details.
        }
        throw reject(401, "UNAUTHENTICATED", "练习身份无效");
    }

    private static void requireMethod(HttpExchange http, String method) { requireMethod(http, method, method); }
    private static void requireMethod(HttpExchange http, String method, String allow) {
        if (method.equals(http.getRequestMethod())) return;
        http.getResponseHeaders().set("Allow", allow);
        throw reject(405, "METHOD_NOT_ALLOWED", "此练习入口不支持该操作");
    }

    private JsonNode body(HttpExchange http, Set<String> allowed, boolean allowEmpty) throws IOException {
        byte[] raw = http.getRequestBody().readNBytes(MAX_JSON + 1);
        if (raw.length > MAX_JSON) throw reject(413, "PAYLOAD_TOO_LARGE", "练习请求过大");
        if (allowEmpty && raw.length == 0) return json.createObjectNode();
        String type = http.getRequestHeaders().getFirst("Content-Type");
        if (type == null || !"application/json".equalsIgnoreCase(type.split(";", 2)[0].strip())) {
            throw reject(415, "INVALID_CONTENT_TYPE", "请发送 JSON 请求");
        }
        try {
            var body = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .with(JsonParser.Feature.STRICT_DUPLICATE_DETECTION).readTree(raw);
            if (body == null || !body.isObject() || body.properties().stream().anyMatch(p -> !allowed.contains(p.getKey()))) {
                throw invalidRequest();
            }
            return body;
        } catch (JsonProcessingException malformed) {
            throw invalidRequest();
        }
    }

    private static Map<String, String> query(HttpExchange http, Set<String> allowed) {
        var raw = http.getRequestURI().getRawQuery();
        if (raw == null || raw.isEmpty()) return Map.of();
        if (raw.length() > 2048) throw invalidRequest();
        var out = new HashMap<String, String>();
        try {
            for (String field : raw.split("&", -1)) {
                String[] parts = field.split("=", 2);
                if (parts.length != 2 || !allowed.contains(parts[0])) throw invalidRequest();
                String value = URLDecoder.decode(parts[1], StandardCharsets.UTF_8);
                if (value.isBlank() || out.putIfAbsent(parts[0], value) != null) throw invalidRequest();
            }
        } catch (IllegalArgumentException malformed) {
            throw invalidRequest();
        }
        return out;
    }

    private static int limit(Map<String, String> q) {
        var value = q.get("limit");
        if (value == null) return DEFAULT_LIMIT;
        if (!value.matches("[1-9][0-9]{0,2}")) return -1;
        return Integer.parseInt(value);
    }

    private static String text(JsonNode n, String key) {
        var value = n.get(key);
        if (value == null || !value.isTextual()) throw invalidRequest();
        return value.textValue();
    }

    private static int integer(JsonNode n, String key) {
        var value = n.get(key);
        if (value == null || !value.isIntegralNumber() || !value.canConvertToInt()) throw invalidRequest();
        return value.intValue();
    }

    private static RedEnvelopePractice.Rejected invalidRequest() {
        return reject(400, "INVALID_REQUEST", "练习红包参数无效");
    }

    private void send(HttpExchange http, int status, Object value) throws IOException {
        var data = json.writeValueAsBytes(value);
        http.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        http.getResponseHeaders().set("Cache-Control", "no-store");
        http.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        http.sendResponseHeaders(status, data.length);
        http.getResponseBody().write(data);
    }
}
