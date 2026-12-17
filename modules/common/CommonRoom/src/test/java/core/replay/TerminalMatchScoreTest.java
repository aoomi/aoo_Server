package core.replay;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TerminalMatchScoreTest {
    private final DissolvedChengduReplayHands.Proof proof=new DissolvedChengduReplayHands.Proof(
            917594,1,1001,"chengdu1001","chengdu1001-v1.0.0",181L,1,"codec","interpreter","protocol",
            "VOTE_APPROVED","perspective_replay_event",Map.of(0,11L,1,22L,2,33L,3,44L));

    private com.fasterxml.jackson.databind.node.ObjectNode frame() throws Exception {
        return (com.fasterxml.jackson.databind.node.ObjectNode)new ObjectMapper().readTree("""
                {"roomId":917594,"gameId":1001,"gameCode":"chengdu1001","roundNo":2,"stateVersion":181,
                 "phase":"PLAYING","started":true,"finished":false,"roundScored":false,"dissolved":true,"roomTerminal":true,
                 "dissolveReason":"VOTE_APPROVED","roomTerminalReason":"VOTE_APPROVED","completedRounds":1,
                 "seats":{"0":{"playerId":11},"1":{"playerId":22},"2":{"playerId":33},"3":{"playerId":44}},
                 "totalScore":{"11":-200,"22":100,"33":100,"44":0}}
                 """);
    }
    @Test void terminalProjectionHonorsIdentityAndScoreScale() throws Exception {
        var frame=frame();
        var actual=DissolvedChengduReplayHands.terminalScore(frame,proof,100);
        assertNotNull(actual);assertEquals(-2,actual.points().get(11L).intValueExact());
        assertEquals(1,actual.completedRounds());assertEquals(Set.of(22L,33L),actual.winners());
        assertNull(DissolvedChengduReplayHands.terminalScore(frame,proof,10));
        var stolen=frame.deepCopy();stolen.put("roomId",999);
        assertNull(DissolvedChengduReplayHands.terminalScore(stolen,proof,100));
        var active=frame.deepCopy();active.put("roomTerminal",false);
        assertNull(DissolvedChengduReplayHands.terminalScore(active,proof,100));
        frame.withObject("/totalScore").remove("44");
        assertNull(DissolvedChengduReplayHands.terminalScore(frame,proof,100));
    }
    @Test void readsOnlyOwnExactTerminalRowAndRejectsTampering() throws Exception {
        var ds=new org.h2.jdbcx.JdbcDataSource();
        ds.setURL("jdbc:h2:mem:terminal_score;MODE=MySQL");
        var mapper=new ObjectMapper();
        try(var c=ds.getConnection();var ddl=c.createStatement()){
            ddl.execute("CREATE TABLE perspective_replay_event(room_id BIGINT,set_id INT,event_sequence BIGINT,visibility VARCHAR,owner_player_id BIGINT,schema_version INT,play_version VARCHAR,release_id BIGINT,card_codec_version VARCHAR,event_interpreter_version VARCHAR,protocol_version VARCHAR,payload BLOB,content_hash VARCHAR,message_id VARCHAR)");
            byte[] payload=mapper.writeValueAsBytes(frame());
            String hash=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(payload));
            try(var q=c.prepareStatement("INSERT INTO perspective_replay_event VALUES(917594,1,181,'PLAYER_PRIVATE',?,1,'chengdu1001-v1.0.0',1,'codec','interpreter','protocol',?,?,?)")){
                q.setLong(1,11L);q.setBytes(2,payload);q.setString(3,hash);q.setString(4,"common.room.dissolve_agree_resp");q.executeUpdate();
                q.setLong(1,22L);q.setString(4,"common.room.state_resp");q.executeUpdate();
                q.setLong(1,99L);q.setString(4,"common.room.dissolve_agree_resp");q.executeUpdate();
            }
            assertEquals(-2,DissolvedChengduReplayHands.terminalScore(c,mapper,proof,11L,100).points().get(11L).intValueExact());
            assertNull(DissolvedChengduReplayHands.terminalScore(c,mapper,proof,99L,100));
            assertNull(DissolvedChengduReplayHands.terminalScore(c,mapper,proof,22L,100));
            ddl.execute("UPDATE perspective_replay_event SET content_hash='invalid' WHERE owner_player_id=11");
            assertNull(DissolvedChengduReplayHands.terminalScore(c,mapper,proof,11L,100));
        }
    }

    @Test void tiesRequirePositiveMaximum() {
        assertEquals(Set.of(),TerminalMatchScore.fromRaw(1,1,Map.of(11L,0L,22L,0L)).winners());
        assertEquals(Set.of(),TerminalMatchScore.fromRaw(1,1,Map.of(11L,-1L,22L,-2L)).winners());
        assertEquals(Set.of(11L,22L),TerminalMatchScore.fromRaw(1,100,
                Map.of(11L,200L,22L,200L,33L,100L,44L,-500L)).winners());
    }
}
