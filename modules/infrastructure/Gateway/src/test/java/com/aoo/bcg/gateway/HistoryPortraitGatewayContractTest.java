package com.aoo.bcg.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.netty.buffer.ByteBufUtil;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.*;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

final class HistoryPortraitGatewayContractTest {
    @Test void carriesViewerBearerAndRawPrivateImageThroughExistingHallProxy() throws Exception {
        String path="/api/v2/hall/history/101/players/11/portrait";
        byte[] image={1,2,3};
        var bearer=new AtomicReference<String>();
        var version=new AtomicReference<String>();
        HttpServer upstream=HttpServer.create(new InetSocketAddress("127.0.0.1",0),8);
        upstream.createContext(path,e->{
            bearer.set(e.getRequestHeaders().getFirst("Authorization"));
            version.set(e.getRequestHeaders().getFirst("X-Aoo-Api-Version"));
            e.getResponseHeaders().set("Content-Type","image/png");
            e.sendResponseHeaders(200,image.length);
            try(var output=e.getResponseBody()){output.write(image);}
        });
        upstream.start();
        var workers=new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(8));
        try(var http=HttpClient.newHttpClient()){
            var base=URI.create("http://127.0.0.1:"+upstream.getAddress().getPort());
            var ingress=new GatewayApplication.Ingress(null,new ObjectMapper(),Set.of("http://127.0.0.1:7456"),
                    workers,()->null,http,base,base,base,base,true);
            var channel=new EmbeddedChannel(ingress);
            try {
                var request=new DefaultFullHttpRequest(HttpVersion.HTTP_1_1,HttpMethod.GET,path);
                request.headers().set(HttpHeaderNames.ORIGIN,"http://127.0.0.1:7456").set(HttpHeaderNames.HOST,"127.0.0.1")
                        .set("X-Aoo-Api-Version","1").set(HttpHeaderNames.AUTHORIZATION,"Bearer synthetic-viewer");
                channel.writeInbound(request);
                FullHttpResponse response=null;
                long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
                while(response==null && System.nanoTime()<deadline){
                    channel.runPendingTasks();
                    response=channel.readOutbound();
                    if(response==null)Thread.sleep(10);
                }
                assertNotNull(response);
                try {
                    assertEquals(HttpResponseStatus.OK,response.status());
                    assertEquals("Bearer synthetic-viewer",bearer.get());
                    assertEquals("1",version.get());
                    assertEquals("image/png",response.headers().get(HttpHeaderNames.CONTENT_TYPE));
                    assertEquals("private, no-store",response.headers().get(HttpHeaderNames.CACHE_CONTROL));
                    assertEquals("nosniff",response.headers().get("X-Content-Type-Options"));
                    assertArrayEquals(image,ByteBufUtil.getBytes(response.content()));
                } finally {response.release();}
            } finally {channel.finishAndReleaseAll();}
        } finally {workers.shutdownNow();upstream.stop(0);}
    }
}
