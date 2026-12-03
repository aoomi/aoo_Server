package com.aoo.bcg.gateway;

import com.aoo.bcg.gamespi.time.AuthoritativeTimeSource;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;
import java.net.InetSocketAddress;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;

class HttpGatewayContractTest {
    private static final Set<String> FIXED_PREVIEW_ORIGINS = Set.of(
            "http://127.0.0.1:7458",
            "http://127.0.0.1:7459",
            "http://127.0.0.1:5188",
            "http://127.0.0.1:7461");

    @Test void enforcesApiPrefixTlsAndNormalizedPaths() {
        assertEquals("/api/v2/room/create", HttpRoutePolicy.requireApiV1("/api/v2/room/create"));
        assertThrows(IllegalArgumentException.class, () -> HttpRoutePolicy.requireApiV1("/room/create"));
        assertThrows(IllegalArgumentException.class, () -> HttpRoutePolicy.requireApiV1("/api/v10/room"));
        assertThrows(IllegalArgumentException.class, () -> HttpRoutePolicy.requireApiV1("/api/v2//room"));
        assertThrows(SecurityException.class, () -> HttpRoutePolicy.requireHttps(false));
        assertDoesNotThrow(() -> HttpRoutePolicy.requireVersion("1"));
        assertThrows(HttpRoutePolicy.UnsupportedApiVersionException.class, () -> HttpRoutePolicy.requireVersion(null));
        assertTrue(HttpRoutePolicy.isRetiredEntry("/v1/history"));
        assertTrue(HttpRoutePolicy.isRetiredEntry("/api/v1/account/dispatch"));
        assertTrue(HttpRoutePolicy.isRetiredEntry("/ClientPack"));
        assertTrue(HttpRoutePolicy.isRetiredEntry("/JavaServerPack"));
        assertTrue(HttpRoutePolicy.isRetiredEntry("/login.php"));
        assertTrue(HttpRoutePolicy.isRetiredEntry("/WEBSOCKET"));
        assertFalse(HttpRoutePolicy.isRetiredEntry("/api/v2/history"));
        assertTrue(HttpRoutePolicy.isProductionRoute("/api/v2/gateway/ws"));
        assertTrue(HttpRoutePolicy.isProductionRoute("/api/v2/gateway/ws_ticket"));
        assertTrue(HttpRoutePolicy.isProductionRoute("/api/v2/version/check"));
        assertTrue(HttpRoutePolicy.isProductionRoute("/api/v2/account/guest/login"));
        assertTrue(HttpRoutePolicy.isProductionRoute("/api/v2/player-profile/me"));
        assertTrue(HttpRoutePolicy.isProductionRoute("/api/v2/hall/rooms"));
        assertTrue(HttpRoutePolicy.isProductionRoute("/api/v2/social"));
        assertTrue(HttpRoutePolicy.isProductionRoute("/api/v2/notifications"));
        assertTrue(HttpRoutePolicy.isProductionRoute("/api/v2/mail"));
        assertTrue(HttpRoutePolicy.isProductionRoute("/api/v2/notices"));
        assertTrue(HttpRoutePolicy.isProductionRoute("/api/v2/red-dots"));
        assertTrue(HttpRoutePolicy.isProductionRoute("/api/v2/gifts"));
        assertTrue(HttpRoutePolicy.isProductionRoute("/api/v2/gifts/inbox"));
        assertFalse(HttpRoutePolicy.isProductionRoute("/api/v2/gateway/ws/duplicate"));
        assertFalse(HttpRoutePolicy.isProductionRoute("/api/v2/history"));
    }

    @Test void responseAlwaysCarriesTraceTimestampAndNonNullData() {
        AuthoritativeTimeSource time = new AuthoritativeTimeSource(Clock.fixed(Instant.ofEpochMilli(1234L), ZoneOffset.UTC));
        HttpResult<Map<String, Object>> result = HttpResult.success(Map.of(), "trace-1", time);
        assertEquals(0, result.code());
        assertEquals(1234L, result.timestamp());
        assertNotNull(result.data());
        assertThrows(NullPointerException.class, () -> HttpResult.success(null, "trace-1", time));
    }

    @Test void gatewayErrorCodesAreUniqueAndStayInTheirDeclaredDomain() {
        var codes = new java.util.HashSet<Integer>();
        for (GatewayErrorCode code : GatewayErrorCode.values()) {
            assertTrue(codes.add(code.code()), () -> "duplicate gateway error code: " + code.code());
            assertTrue((code.code() >= 1000 && code.code() <= 1999)
                    || (code.code() >= 3000 && code.code() <= 3999));
        }
    }

    @Test void browserCorsAndProxyPreserveTheCompletePlayerIdentityHeaders() {
        assertTrue(GatewayApplication.CORS_ALLOW_HEADERS.contains("X-Player-Id"));
        assertTrue(GatewayApplication.CORS_ALLOW_HEADERS.contains("X-Aoo-Api-Version"));
        assertTrue(GatewayApplication.CORS_ALLOW_HEADERS.contains("Idempotency-Key"));
        assertTrue(GatewayApplication.PROXY_IDENTITY_HEADERS.contains("X-Player-Id"));
        assertTrue(GatewayApplication.PROXY_IDENTITY_HEADERS.contains("Authorization"));
        assertTrue(GatewayApplication.PROXY_IDENTITY_HEADERS.contains("Idempotency-Key"));
    }

    @Test void clientIpTrustsForwardingOnlyFromTheLocalEdgeAndSupportsIpv6() throws Exception {
        assertEquals("198.51.100.9",GatewayApplication.Ingress.resolveClientIp(
                new InetSocketAddress("198.51.100.9",443),"203.0.113.77"),
                "a direct client cannot spoof X-Forwarded-For");
        assertEquals("203.0.113.27",GatewayApplication.Ingress.resolveClientIp(
                new InetSocketAddress("127.0.0.1",12345),"198.51.100.200, 203.0.113.27"),
                "the trusted local edge contributes the right-most client hop");
        assertEquals("2001:db8:0:0:0:0:0:42",GatewayApplication.Ingress.resolveClientIp(
                new InetSocketAddress("127.0.0.1",12345),"[2001:db8::42]"));
        assertThrows(IllegalArgumentException.class,()->GatewayApplication.Ingress.resolveClientIp(
                new InetSocketAddress("127.0.0.1",12345),"not-an-ip"));
        assertEquals("203.0.113.27",GatewayApplication.Ingress.resolveClientIp(
                new InetSocketAddress(mapped(127,0,0,1),12345),"203.0.113.27"));
        assertEquals("0:0:0:0:0:ffff:cb00:7109",GatewayApplication.Ingress.resolveClientIp(
                new InetSocketAddress(mapped(203,0,113,9),12345),"198.51.100.77"));
    }
    private static java.net.Inet6Address mapped(int a,int b,int c,int d)throws Exception{byte[] raw=new byte[16];raw[10]=(byte)0xff;raw[11]=(byte)0xff;raw[12]=(byte)a;raw[13]=(byte)b;raw[14]=(byte)c;raw[15]=(byte)d;return java.net.Inet6Address.getByAddress(null,raw,-1);}

    @Test void versionCheckPreflightAllowsOnlyTheConfiguredFixedPreviewOrigins() {
        for (String origin : FIXED_PREVIEW_ORIGINS) {
            FullHttpResponse response = preflight(origin);
            assertEquals(HttpResponseStatus.NO_CONTENT, response.status());
            assertEquals(origin, response.headers().get(HttpHeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN));
            assertEquals("Origin", response.headers().get(HttpHeaderNames.VARY));
            assertTrue(response.headers().get(HttpHeaderNames.ACCESS_CONTROL_ALLOW_METHODS).contains("POST"));
            response.release();
        }

        FullHttpResponse rejected = preflight("http://127.0.0.1:9999");
        assertEquals(HttpResponseStatus.FORBIDDEN, rejected.status());
        assertNull(rejected.headers().get(HttpHeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN));
        rejected.release();
    }

    private static FullHttpResponse preflight(String origin) {
        GatewayApplication.Ingress ingress = new GatewayApplication.Ingress(
                null,
                new ObjectMapper(),
                FIXED_PREVIEW_ORIGINS,
                Runnable::run,
                identity -> null);
        EmbeddedChannel channel = new EmbeddedChannel(ingress);
        DefaultFullHttpRequest request = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1,
                HttpMethod.OPTIONS,
                "/api/v2/version/check");
        request.headers()
                .set(HttpHeaderNames.ORIGIN, origin)
                .set(HttpHeaderNames.ACCESS_CONTROL_REQUEST_METHOD, "POST")
                .set(HttpHeaderNames.HOST, "127.0.0.1:8080");
        channel.writeInbound(request);
        channel.runPendingTasks();
        FullHttpResponse response = channel.readOutbound();
        assertNotNull(response);
        channel.finishAndReleaseAll();
        return response;
    }

}
