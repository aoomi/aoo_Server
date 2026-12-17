package core.replay;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class RecordRosterProjectionTest {
    @Test void onlyKnownCoParticipantsOnGrantedRecordsGetPublicRosterMetadata() throws Exception {
        try (Fixture t = new Fixture(true)) {
            var page = t.service.history(10L, 0L, 20);
            assertEquals(1, page.totalCount());
            assertEquals(1, page.bigWinnerCount());
            assertEquals(1, page.items().size());
            var item = page.items().getFirst();
            assertEquals("v1", item.playVersion());
            assertEquals(List.of("10", "11", "12", "13"), item.players().stream().map(RecordReplayQueryService.HistoryPlayer::playerId).toList());
            assertEquals(List.of("青竹", "山岚", "拾光", "轻茶"), item.players().stream().map(RecordReplayQueryService.HistoryPlayer::nickname).toList());
            assertEquals(107L, item.players().get(1).avatarAssetId());
            assertNull(item.players().get(3).avatarAssetId(), "external URLs or storage keys are not exposed");
            assertEquals(t.json.readTree(t.open), item.settlement(), "scores, round and replay body unchanged");
            assertFalse(item.players().stream().anyMatch(player -> player.playerId().equals("99")));
            assertEquals(0, t.service.history(99L, 0L, 20).items().size(), "profile alone grants no records");
            var clubPage = t.service.history(10L, 0L, 20, 0L, 0L, 33L);
            assertEquals(1, clubPage.items().size());
            assertEquals(List.of("10", "14"), clubPage.items().getFirst().players().stream().map(RecordReplayQueryService.HistoryPlayer::playerId).toList());
        }
    }

    @Test void olderSchemaAndMalformedOptionalRosterDoNotPreventAuthorizedHistory() throws Exception {
        try (Fixture t = new Fixture(false)) {
            var page = t.service.history(10L, 0L, 20);
            assertEquals(1, page.items().size());
            assertEquals(1, page.totalCount());
            assertTrue(page.items().getFirst().players().isEmpty());
            assertEquals(t.json.readTree(t.open), page.items().getFirst().settlement());
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final ObjectMapper json = new ObjectMapper();
        private final String open = "{\"roundNo\":1,\"entries\":[{\"playerId\":10,\"scoreDelta\":4},null,{\"playerId\":\"11\",\"name\":\"历史昵称\",\"scoreDelta\":-2},{\"playerId\":12,\"scoreDelta\":-1},{\"playerId\":13,\"scoreDelta\":-1},{\"playerId\":\"bad-value\"}]}";
        private final Connection keeper;
        private final RecordReplayQueryService service;

        Fixture(boolean profiles) throws Exception {
            JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:history-roster-" + UUID.randomUUID() + ";MODE=MySQL");
            keeper = ds.getConnection();
            service = new RecordReplayQueryService(ds, json);
            try (Statement s = keeper.createStatement()) {
                s.execute("CREATE TABLE replay_participant (room_id BIGINT,set_id INT,player_id BIGINT,granted_at TIMESTAMP)");
                s.execute("CREATE TABLE replay_participant_archive (room_id BIGINT,set_id INT,player_id BIGINT,granted_at TIMESTAMP)");
                s.execute("CREATE TABLE aoo_hall_room (room_id BIGINT,club_id BIGINT)");
                s.execute("CREATE TABLE aoo_settlement (room_id BIGINT,round_no INT,settlement_version VARCHAR,result_payload CLOB)");
                s.execute("INSERT INTO aoo_hall_room VALUES(101,0),(102,0),(103,33)");
                s.execute("INSERT INTO replay_participant VALUES(101,0,10,CURRENT_TIMESTAMP),(102,0,88,CURRENT_TIMESTAMP),(103,0,10,CURRENT_TIMESTAMP)");
                s.execute("INSERT INTO aoo_settlement VALUES(101,1,'v1','" + open + "'),"
                    + "(102,1,'v1','{\"entries\":[{\"playerId\":99,\"scoreDelta\":5}]}'),"
                    + "(103,1,'v2','{\"entries\":[{\"playerId\":10,\"scoreDelta\":5},{\"playerId\":14,\"scoreDelta\":-5}]}')");
                if(profiles){
                    s.execute("CREATE TABLE player_profile(player_id BIGINT PRIMARY KEY,nickname VARCHAR(64),avatar_asset_id VARCHAR(255))");
                    s.execute("INSERT INTO player_profile VALUES (10,'青竹',NULL),(11,'山岚','107'),(12,'拾光','111'),(13,'轻茶','https://example.invalid/private'),(14,'冬青',NULL),(99,'外部身份','109')");
                }
            }
        }
        public void close() throws Exception { keeper.close(); }
    }
}
