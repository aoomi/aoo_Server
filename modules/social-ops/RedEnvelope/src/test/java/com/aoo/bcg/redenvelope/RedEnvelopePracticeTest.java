package com.aoo.bcg.redenvelope;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.SplittableRandom;

import static com.aoo.bcg.redenvelope.RedEnvelopePractice.*;
import static org.junit.jupiter.api.Assertions.*;

final class RedEnvelopePracticeTest {
    static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-11T00:00:00Z"), ZoneOffset.UTC);
    static final Principal SENDER = new Principal(1, "练习白鹭", "practice-blue");
    static final Principal RECIPIENT = new Principal(2, "练习月白", "practice-jade");

    @Test void approvedPresetAndIdentityContract() {
        var practice = new RedEnvelopePractice(CLOCK, new SplittableRandom(38));
        var config = practice.config();
        assertEquals(List.of(new Stage("casual", "休闲场"), new Stage("joy", "欢乐场"), new Stage("advanced", "进阶场")),
            config.stages());
        assertEquals(List.of(100, 200, 300, 680, 1000, 1200, 2000, 3000, 5000),
            config.presets().stream().map(Preset::coinAmount).toList());
        assertEquals(new ShareRange(3, 10, 5), config.shareCount());
        assertEquals(List.of(1, 2, 3), config.minePositions());
        var req = new Create("joy-680", 5, 0, 2);
        var sent = practice.create(SENDER, "client:practice:01", req);
        assertEquals("我", sent.senderNickname());
        assertEquals("joy", sent.stageId());
        assertEquals("practice-blue", sent.senderAvatarKey());
        var visible = practice.packs(RECIPIENT, "joy", 20);
        assertEquals("练习白鹭", visible.getFirst().senderNickname());
        assertTrue(practice.packs(RECIPIENT, "advanced", 20).isEmpty());
        assertEquals(sent.id(), practice.create(SENDER, "client:practice:01", req).id());
        assertEquals("IDEMPOTENCY_CONFLICT", assertThrows(Rejected.class,
            () -> practice.create(SENDER, "client:practice:01", new Create("joy-680", 5, 1, 2))).code());
        assertNotEquals(sent.id(), practice.create(RECIPIENT, "client:practice:01", req).id());
    }

    @Test void positiveSplitAndTrueDigitPositions() {
        assertEquals(List.of(1, 1, 1), splitPositive(3, 3, new SplittableRandom(8)));
        var seeded = splitPositive(100, 10, new SplittableRandom(29));
        assertEquals(seeded, splitPositive(100, 10, new SplittableRandom(29)));
        assertEquals(10, seeded.size());
        assertEquals(100, seeded.stream().mapToInt(Integer::intValue).sum());
        assertTrue(seeded.stream().allMatch(n -> n > 0));
        assertTrue(matchesMine(10, 0, 1));
        assertTrue(matchesMine(105, 0, 2));
        assertTrue(matchesMine(105, 1, 3));
        assertFalse(matchesMine(7, 0, 2));
        assertFalse(matchesMine(12, 0, 3));
        assertFalse(matchesMine(99, 0, 3));
        for (int i = 0; i < 64; i++) {
            var split = splitPositive(680, 3 + i % 8, new SplittableRandom(i));
            assertEquals(3 + i % 8, split.size());
            assertEquals(680, split.stream().mapToInt(Integer::intValue).sum());
            assertTrue(split.stream().allMatch(n -> n > 0));
        }
    }

    @Test void allocatedRewardRemainsAPackShareAndPrivateHistory() {
        var pr = new RedEnvelopePractice(CLOCK, new SplittableRandom(29));
        var pack = pr.create(SENDER, "demo:first", new Create("casual-100", 10, 0, 3));
        var counted = new HashMap<Long, Integer>();
        for (long actor = 20; actor < 30; actor++) {
            var who = Principal.account(actor);
            var c = pr.claim(who, pack.id());
            counted.put(actor, c.claim().coinAmount());
            assertFalse(c.claim().mineHit(), "a missing hundreds place is not zero");
            assertTrue(c.pack().claimedByMe());
            assertEquals(29 - actor, c.pack().remainingShares());
            assertEquals(c.claim().coinAmount(), pr.history(who, 10).getFirst().coinAmount());
        }
        assertEquals(100, counted.values().stream().mapToInt(Integer::intValue).sum());
        assertEquals(State.EXHAUSTED, pr.get(SENDER, pack.id()).status());
        assertEquals("ALREADY_CLAIMED", assertThrows(Rejected.class, () -> pr.claim(Principal.account(20), pack.id())).code());
        assertEquals("PACK_EXHAUSTED", assertThrows(Rejected.class, () -> pr.claim(Principal.account(30), pack.id())).code());
        assertTrue(pr.history(SENDER, 20).isEmpty());
    }

    @Test void anActualMineDoesNotChangeTheShareOrAnotherIdentity() {
        var seed = new SplittableRandom(99);
        int first = splitPositive(1000, 3, new SplittableRandom(99)).getFirst();
        var pr = new RedEnvelopePractice(CLOCK, seed);
        var pack = pr.create(SENDER, "demo:mine", new Create("joy-1000", 3, first % 10, 1));
        var mine = pr.claim(RECIPIENT, pack.id());
        assertTrue(mine.claim().mineHit());
        assertEquals(first, mine.claim().coinAmount(), "mine is presentation only");
        assertTrue(pr.history(RECIPIENT, 10).getFirst().mineHit());
        assertTrue(pr.history(SENDER, 20).isEmpty());
    }
}
