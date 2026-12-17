package com.aoo.bcg.lobby;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class ChengduRematchIntentStoreTest {
    private static final long SOURCE = 105026L;

    private static ChengduRematchPolicy.Plan attempt(long actor, long epoch) {
        var scope = new LobbyRoomCreateSaga.Scope("PERSONAL", 0, "");
        return new ChengduRematchPolicy.Plan(SOURCE, actor, "session-"+actor, "chengdu-rematch:" + SOURCE + ':' + epoch,
                new ChengduRematchPolicy.Origin(scope, 0), new LobbyRoomCreateSaga.RuleRevision("CN-51-01", 2, 3, "a".repeat(64)),
                Map.of("playerNum", 2), LobbyRoomCreateSaga.CreationOrigin.PUBLIC, Set.of());
    }

    private static JdbcDataSource database() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=5000");
        try (var c = ds.getConnection(); var s = c.createStatement()) {
            s.execute("CREATE TABLE aoo_hall_room(room_id BIGINT PRIMARY KEY)");
            s.execute("INSERT INTO aoo_hall_room VALUES(105026)");
            s.execute("""
                    CREATE TABLE aoo_hall_chengdu_rematch_intent(
                      source_room_id BIGINT PRIMARY KEY REFERENCES aoo_hall_room(room_id),
                      creator_account_id BIGINT NOT NULL,
                      creator_session_id VARCHAR(128) NOT NULL,
                      operation_key VARCHAR(128) NOT NULL UNIQUE)
                    """);
        }
        return ds;
    }

    @Test void racingParticipantsOnlyCommitOneCreatorAndBothReadTheSameSagaIdentityAfterward() throws Exception {
        var ds = database();
        var store = new ChengduRematchIntentStore();
        var start = new CountDownLatch(1);
        try (var io = Executors.newFixedThreadPool(2)) {
            var first = io.submit(() -> claim(ds, store, 100, 27, start));
            // A subsequent worker may have gotten a refreshed authority epoch,
            // but it may not reuse that new key to create a second billed room.
            var second = io.submit(() -> claim(ds, store, 101, 28, start));
            start.countDown();
            var result1 = first.get(8, TimeUnit.SECONDS);
            var result2 = second.get(8, TimeUnit.SECONDS);
            assertNotEquals(result1.won(), result2.won());
            assertEquals(result1.intent(), result2.intent());
            var reopenedWorker = claim(ds, new ChengduRematchIntentStore(), 101, 29, start);
            assertFalse(reopenedWorker.won());
            assertEquals(result1.intent(), reopenedWorker.intent());
        }
        try (var c = ds.getConnection(); var s = c.createStatement();
             var rows = s.executeQuery("SELECT COUNT(*) FROM aoo_hall_chengdu_rematch_intent")) {
            assertTrue(rows.next());
            assertEquals(1, rows.getInt(1));
        }
    }

    @Test void rolledBackClaimIsNotABillingGrantAndCannotBlockTheNextAttempt() throws Exception {
        var ds = database();
        var store = new ChengduRematchIntentStore();
        try (var c = ds.getConnection()) {
            assertThrows(IllegalArgumentException.class, () -> store.claim(c, attempt(100, 27)));
            c.setAutoCommit(false);
            assertTrue(store.claim(c, attempt(100, 27)).won());
            c.rollback(); // downstream saga may be invoked only after the claim transaction committed
        }
        var retried = claim(ds, store, 101, 28, new CountDownLatch(0));
        assertTrue(retried.won());
        assertEquals(101, retried.intent().creatorAccountId());
    }

    private static ChengduRematchIntentStore.Claim claim(JdbcDataSource ds, ChengduRematchIntentStore store,
            long actor, long epoch, CountDownLatch start) throws Exception {
        assertTrue(start.await(4, TimeUnit.SECONDS));
        try (var c = ds.getConnection()) {
            c.setAutoCommit(false);
            var result = store.claim(c, attempt(actor, epoch));
            c.commit();
            return result;
        }
    }
}
