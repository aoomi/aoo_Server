package com.aoo.bcg.gateway;

import com.aoo.bcg.gamespi.GameCommandResult;
import com.aoo.bcg.gamespi.MahjongIdentity;
import com.aoo.bcg.gamespi.protocol.GeneratedProtocolIds;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.DefaultChannelId;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class MahjongWireTest {
    private static final String VERSION = "mahjong1000-v1.0.0";

    @Test void retiredDefinitionsCannotEnterTheRouter() {
        for (String suffix : List.of("dispatch", "state_push", "response")) {
            String id = "mahjong.chengdu1001." + suffix;
            if (!suffix.equals("response")) assertTrue(GeneratedProtocolIds.DEFINITIONS.containsKey(id));
            for (String version : List.of(VERSION, "chengdu1001-v1.0.0")) {
                assertThrows(IllegalArgumentException.class, () ->
                        new WebSocketFrame(id, "old", 1, "9001", 1, version, 1234L, Map.of()));
            }
        }
    }

    @Test void dispatchBroadcastsOnlyTheRecipientsViewOnCurrentChannel() throws Exception {
        var json = new ObjectMapper();
        var hub = new GatewayRoomBroadcastHub((room, player) ->
                new GatewayRoomBroadcastHub.Perspective(VERSION, Map.of("viewer", player)), json, Clock.systemUTC());
        var channel = new EmbeddedChannel(DefaultChannelId.newInstance(), true, false, new ChannelInboundHandlerAdapter());
        try {
            var session = new ConnectionSession("11", "9001", 0, VERSION, 0);
            hub.connected(channel.pipeline().firstContext(),
                    new ConnectionIdentity(11, "device-11", "https://game.example", "page-11"), session);
            var frame = new WebSocketFrame(MahjongIdentity.DISPATCH, "play", 1, "9001", 1, VERSION,
                    1234L, Map.of("action", "state", "payload", Map.of()));
            assertEquals("mahjong.mahjong1000.dispatch", frame.msgId());
            hub.publish(session, frame, new GameCommandResult("mahjong.mahjong1000.response", "play", Map.of("private", "omit")));
            TextWebSocketFrame push = channel.readOutbound();
            assertNotNull(push);
            try {
                var event = json.readTree(push.text());
                assertEquals("mahjong.mahjong1000.state_push", event.path("msgId").asText());
                assertEquals(11L, event.path("body").path("viewer").asLong());
                assertFalse(event.path("body").has("private"));
            } finally {
                push.release();
            }
        } finally {
            channel.finishAndReleaseAll();
        }
    }
}
