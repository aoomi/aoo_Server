package com.aoo.bcg.bootstrap;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.*;

final class RoomPortraitMediaClient {
    private final URI internalRead;
    private final String internalToken;
    private final ObjectMapper json;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    RoomPortraitMediaClient(URI mediaBase,String token,ObjectMapper json) {
        if(!java.util.Set.of("http","https").contains(mediaBase.getScheme()) || mediaBase.getHost()==null
                || mediaBase.getUserInfo()!=null || mediaBase.getPath()!=null&&!mediaBase.getPath().matches("/?"))
            throw new IllegalArgumentException("invalid internal Media endpoint");
        this.internalRead=mediaBase.resolve("/internal/media/room-portrait");
        this.internalToken=Objects.requireNonNull(token);
        if(token.length()<32)throw new IllegalArgumentException("internal Media bearer too short");
        this.json=Objects.requireNonNull(json);
    }

    Optional<RoomPortraitRead.Photo> read(long owner) {
        return read(owner,null);
    }

    Optional<RoomPortraitRead.Photo> read(long owner,Long expectedAsset) {
        try {
            var work=expectedAsset==null ? Map.of("trustedOwner",owner)
                    : Map.of("trustedOwner",owner,"expectedAsset",expectedAsset);
            var call=HttpRequest.newBuilder(internalRead).timeout(Duration.ofSeconds(4))
                    .header("Authorization","Bearer "+internalToken).header("Content-Type","application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(work))).build();
            if(expectedAsset!=null)return readBounded(call);
            var result=http.send(call,HttpResponse.BodyHandlers.ofInputStream());
            try(var stream=result.body()){
                if(result.statusCode()!=200)return Optional.empty();
                long size=result.headers().firstValueAsLong("content-length").orElse(-1);
                if(size<1||size>RoomPortraitRead.MAX_BYTES)return Optional.empty();
                byte[] bytes=stream.readNBytes(RoomPortraitRead.MAX_BYTES+1);
                if(bytes.length!=size)return Optional.empty();
                return Optional.of(new RoomPortraitRead.Photo(result.headers().firstValue("content-type").orElse(""),bytes));
            }
        }catch(java.io.IOException|IllegalArgumentException unavailable){
            System.getLogger(RoomPortraitMediaClient.class.getName()).log(System.Logger.Level.DEBUG, "Optional room portrait unavailable: {0}", unavailable.getClass().getSimpleName());
            return Optional.empty();
        }
         catch(InterruptedException canceled){
            Thread.currentThread().interrupt();
            // Cancellation intentionally ends this optional photo read without blocking the room.
            return Optional.empty();
        }
    }

    /** A public record read must release its Hall permit even if Media stalls after headers. */
    private Optional<RoomPortraitRead.Photo> readBounded(HttpRequest call) {
        var future=http.sendAsync(call, meta -> {
            long size=meta.headers().firstValueAsLong("content-length").orElse(-1);
            if(meta.statusCode()!=200 || size<1 || size>RoomPortraitRead.MAX_BYTES)
                return HttpResponse.BodySubscribers.limiting(HttpResponse.BodySubscribers.replacing(new byte[0]),4096);
            return HttpResponse.BodySubscribers.limiting(HttpResponse.BodySubscribers.ofByteArray(),size);
        });
        try {
            var result=future.get(4,TimeUnit.SECONDS);
            long size=result.headers().firstValueAsLong("content-length").orElse(-1);
            if(result.statusCode()!=200 || size<1 || size>RoomPortraitRead.MAX_BYTES || result.body().length!=size)
                return Optional.empty();
            return Optional.of(new RoomPortraitRead.Photo(result.headers().firstValue("content-type").orElse(""),result.body()));
        } catch (ExecutionException|TimeoutException unavailable) {
            System.getLogger(RoomPortraitMediaClient.class.getName()).log(System.Logger.Level.DEBUG, "Optional room portrait read did not complete: {0}", unavailable.getClass().getSimpleName());
            return Optional.empty();
        } catch (InterruptedException canceled) {
            Thread.currentThread().interrupt();
            // Cancellation intentionally ends this optional photo read without blocking the room.
            return Optional.empty();
        } finally {
            if(!future.isDone())future.cancel(true);
        }
    }
}
