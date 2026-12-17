package com.aoo.bcg.lobby;

import com.aoo.bcg.hall.http.HallError;
import com.sun.net.httpserver.HttpExchange;
import core.replay.RecordReplayQueryService;

import java.io.IOException;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** Current published avatar for a participant in an authenticated viewer's own durable record. */
public final class LobbyHistoryPortraitHttpRoute {
    private static final Pattern PATH = Pattern.compile("/api/v2/hall/history/([1-9][0-9]{0,18})/players/([1-9][0-9]{0,18})/portrait");
    private static final Set<String> IMAGE_TYPES = Set.of("image/jpeg","image/png","image/webp");
    private static final int MAX_BYTES = 5 * 1024 * 1024;

    private static final java.util.concurrent.Semaphore IN_FLIGHT = new java.util.concurrent.Semaphore(8);

    private LobbyHistoryPortraitHttpRoute() {}
    public record Photo(String mime, byte[] bytes) {}
    @FunctionalInterface public interface Media {
        Optional<Photo> read(long owner, long expectedAsset);
    }

    static boolean handle(LobbyRequestAuthenticator auth, RecordReplayQueryService records,
                          Media media, HttpExchange exchange) throws IOException {
        var match = PATH.matcher(exchange.getRequestURI().getRawPath());
        if (!match.matches()) return false;

        var headers = exchange.getResponseHeaders();
        headers.set("Cache-Control","private, no-store");
        headers.set("X-Content-Type-Options","nosniff");
        if (!"GET".equals(exchange.getRequestMethod())) {
            headers.set("Allow","GET");
            return reject(exchange,405);
        }
        if (exchange.getRequestURI().getRawQuery()!=null) return reject(exchange,404);
        if (!IN_FLIGHT.tryAcquire()) return reject(exchange,503);
        try {
            return serve(auth,records,media,exchange,headers,match);
        } finally {
            IN_FLIGHT.release();
        }
    }

    private static boolean serve(LobbyRequestAuthenticator auth, RecordReplayQueryService records,
                 Media media, HttpExchange exchange, com.sun.net.httpserver.Headers headers,
                 java.util.regex.Matcher match) throws IOException {
        String bearer = exchange.getRequestHeaders().getFirst("Authorization");
        Photo photo;
        try {
            long viewer=auth.authenticate(bearer);
            if (media==null) return reject(exchange,404);
            long room=Long.parseLong(match.group(1)), target=Long.parseLong(match.group(2));
            long expected=records.historyPortrait(viewer,room,target).avatarAssetId();
            photo=media.read(target,expected).orElse(null);
            if (photo==null || photo.mime()==null || !IMAGE_TYPES.contains(photo.mime())
                    || photo.bytes()==null || photo.bytes().length==0 || photo.bytes().length>MAX_BYTES)
                return reject(exchange,404);
            // Wait for Media first, then recheck the session, durable match scope and selected asset.
            if (auth.authenticate(bearer)!=viewer
                    || records.historyPortrait(viewer,room,target).avatarAssetId()!=expected)
                return reject(exchange,404);
        } catch (HallError rejected) {
            return reject(exchange,rejected.status()==401 ? 401 : 404);
        } catch (RuntimeException unavailable) {
            return reject(exchange,404);
        }
        headers.set("Content-Type",photo.mime());
        exchange.sendResponseHeaders(200,photo.bytes().length);
        try (var out=exchange.getResponseBody()) { out.write(photo.bytes()); }
        return true;
    }

    private static boolean reject(HttpExchange exchange, int status) throws IOException {
        exchange.sendResponseHeaders(status,-1);
        exchange.close();
        return true;
    }
}
