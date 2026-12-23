package core.replay;

import com.aoo.bcg.gamespi.MahjongIdentity;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.sql.DriverManager;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ArchivedMahjongReplayTest {
    private static final String VERSION = "chengdu1001-v1.0.0";

    @Test void historicalIdentityIsReadOnlyAndMatchesTheExactArchivedGame() throws Exception {
        var lookup = RecordReplayQueryService.class.getDeclaredMethod("replayIdentity", String.class);
        lookup.setAccessible(true);
        var old = (MahjongIdentity) lookup.invoke(null, VERSION);
        assertEquals(new MahjongIdentity(1001, "chengdu1001", VERSION), old);
        assertTrue(MahjongIdentity.find(1001, "chengdu1001", VERSION).isEmpty());
        assertEquals(MahjongIdentity.NUMBERED, lookup.invoke(null, MahjongIdentity.NUMBERED.playVersion()));
        assertNull(lookup.invoke(null, "jianyang1001-v1.0.0"));
        var json = new ObjectMapper();
        var frame = json.readTree(CompletedMahjongDetailTest.FRAME);
        assertFalse(RecordReplayQueryService.isMahjongReplayFrame(frame, 917594, 1, old));
        var historical = json.readTree(CompletedMahjongDetailTest.FRAME
                .replace("mahjong1000", "chengdu1001").replace("\"gameId\":1000", "\"gameId\":1001"));
        assertTrue(RecordReplayQueryService.isMahjongReplayFrame(historical, 917594, 1, old));
        assertFalse(RecordReplayQueryService.isMahjongReplayFrame(historical, 917594, 1, MahjongIdentity.NUMBERED));
    }

    @Test void dissolvedAnchorStillRequiresTheOriginalPlayerRoundAndUnsettledTail() throws Exception {
        var anchor = DissolvedMahjongReplayHands.class.getDeclaredMethod("anchor",
                Connection.class, ObjectMapper.class, long.class, long.class, int.class);
        anchor.setAccessible(true);
        var json = new ObjectMapper();
        try (var c = DriverManager.getConnection("jdbc:h2:mem:;MODE=MySQL"); var q = c.createStatement()) {
            String id = "SELECT 91 room_id,1001 game_id,'" + VERSION + "' play_version,17 release_id,1 index_generation";
            String rules = ", 'codec' card_codec_version,'inter' event_interpreter_version,'proto' protocol_version";
            q.execute("CREATE TABLE aoo_hall_room AS " + id + ",'r' classification_region_code,'DISSOLVED' state");
            q.execute("CREATE TABLE aoo_room_rule_lock AS " + id + rules + ",'r' region_code,'a' rule_hash,'b' component_hash");
            String state = """
                {"roomId":91,"gameId":1001,"gameCode":"chengdu1001","roundNo":2,"stateVersion":13,
                 "players":{"0":11,"1":22},"phase":"PLAYING","roomState":"PLAYING","roundScored":false,"roomFinished":false,
                 "mahjongAuthority":{"roomId":91,"playVersion":"chengdu1001-v1.0.0","roundNo":2,"referenceTerminal":true,
                 "referenceTerminalReason":"VOTE_APPROVED","players":{"0":11,"1":22}}}
                """;
            q.execute("CREATE TABLE aoo_room_snapshot AS " + id + rules
                    + ",'a' rule_content_hash,'b' component_content_hash,1 fencing_token,13 state_version,"
                    + "13 last_event_sequence,'" + state + "' state_payload");
            q.execute("CREATE TABLE aoo_room_authority_route AS " + id + ",1 fencing_token,'REMOVED' lifecycle_state");
            q.execute("CREATE TABLE aoo_hall_room_member(room_id bigint,status varchar)");
            q.execute("CREATE TABLE aoo_settlement(room_id bigint, round_no int)");
            assertNotNull(anchor.invoke(null, c, json, 11L, 91L, 1));
            assertNull(anchor.invoke(null, c, json, 88L, 91L, 1));
            assertNull(anchor.invoke(null, c, json, 11L, 91L, 0));
            q.execute("INSERT INTO aoo_settlement VALUES(91,2)");
            assertNull(anchor.invoke(null, c, json, 11L, 91L, 1));
        }
    }
}
