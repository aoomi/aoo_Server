package com.aoo.bcg.redenvelope;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.random.RandomGenerator;

/**
 * Temporary practice rounds only. A share belongs to one pack, not to an account
 * currency balance. There is intentionally no transfer, deduction, wallet, or payment port.
 */
public final class RedEnvelopePractice {
    private static final int MAX_PACKS = 1000;
    private static final List<String> AVATARS = List.of("practice-amber", "practice-blue", "practice-jade");
    private static final List<Stage> STAGES = List.of(
        new Stage("casual", "休闲场"), new Stage("joy", "欢乐场"), new Stage("advanced", "进阶场"));
    private static final List<Preset> PRESETS = List.of(
        preset("casual", 100), preset("casual", 200), preset("casual", 300),
        preset("joy", 680), preset("joy", 1000), preset("joy", 1200),
        preset("advanced", 2000), preset("advanced", 3000), preset("advanced", 5000));
    private static final ShareRange SHARES = new ShareRange(3, 10, 5);
    private static final List<Integer> POSITIONS = List.of(1, 2, 3);
    private static final Config CONFIG = new Config(STAGES, PRESETS, SHARES, POSITIONS);

    private final Clock clock;
    private final RandomGenerator random;
    private final Map<String, MutablePack> packs = new LinkedHashMap<>();
    private final Map<Operation, Created> creates = new HashMap<>();
    private long nextPack;
    private long nextClaim;

    public record Stage(String id, String label) {}
    public record Preset(String id, String stageId, int coinAmount) {}
    public record ShareRange(int min, int max, int defaultValue) {}
    public record Config(List<Stage> stages, List<Preset> presets, ShareRange shareCount, List<Integer> minePositions) {}
    /** Internal authentication result. Never deserialized from a request or sent in an HTTP response. */
    public record Principal(long accountId, String practiceNickname, String practiceAvatarKey) {
        public Principal {
            if (accountId <= 0) throw new IllegalArgumentException("authenticated account id required");
            practiceNickname = practiceNickname == null ? "" : practiceNickname.strip();
            if (practiceNickname.isEmpty() || practiceNickname.codePointCount(0, practiceNickname.length()) > 12
                || practiceNickname.codePoints().anyMatch(Character::isISOControl)) practiceNickname = "练习玩家";
            if (!AVATARS.contains(practiceAvatarKey == null ? "" : practiceAvatarKey)) practiceAvatarKey = AVATARS.getFirst();
        }
        public static Principal account(long accountId) { return new Principal(accountId, null, null); }
    }
    public record Create(String presetId, int shareCount, int mineDigit, int minePosition) {}
    public enum State { OPEN, EXHAUSTED }
    public record Pack(String id, String presetId, String stageId, int coinAmount, int shareCount,
        int remainingShares, int mineDigit, int minePosition, State status, String createdAt,
        String senderNickname, String senderAvatarKey, boolean claimedByMe) {}
    public record Claim(int coinAmount, boolean mineHit) {}
    public record Claimed(Pack pack, Claim claim) {}
    public record HistoryEntry(String packId, int coinAmount, boolean mineHit, String claimedAt) {}

    public static final class Rejected extends RuntimeException {
        private final int status;
        private final String code;
        Rejected(int status, String code, String message) { super(message); this.status = status; this.code = code; }
        public int status() { return status; }
        public String code() { return code; }
    }

    public RedEnvelopePractice(Clock clock, RandomGenerator random) {
        this.clock = Objects.requireNonNull(clock);
        this.random = Objects.requireNonNull(random);
    }

    public Config config() { return CONFIG; }

    public synchronized Pack create(Principal principal, String operationKey, Create request) {
        Objects.requireNonNull(principal);
        if (operationKey == null || !operationKey.matches("[A-Za-z0-9_:.~-]{1,128}")) {
            throw reject(400, "INVALID_IDEMPOTENCY_KEY", "发练习红包需要有效的操作编号");
        }
        Objects.requireNonNull(request);
        Preset preset = PRESETS.stream().filter(p -> p.id().equals(request.presetId())).findFirst()
            .orElseThrow(() -> reject(400, "INVALID_PRESET", "请选择符合该场次的红包金额"));
        if (request.shareCount() < SHARES.min() || request.shareCount() > SHARES.max()) {
            throw reject(400, "INVALID_SHARE_COUNT", "练习红包份数必须是 3 到 10");
        }
        if (request.mineDigit() < 0 || request.mineDigit() > 9 || !POSITIONS.contains(request.minePosition())) {
            throw reject(400, "INVALID_MINE", "雷号须为 0 到 9，位置须为从右第 1 到 3 位");
        }
        var operation = new Operation(principal.accountId(), operationKey);
        var known = creates.get(operation);
        if (known != null) {
            if (!request.equals(known.request())) throw reject(409, "IDEMPOTENCY_CONFLICT", "该操作编号已用于不同红包");
            return view(known.pack(), principal);
        }
        if (packs.size() >= MAX_PACKS) throw reject(503, "PRACTICE_CAPACITY", "本次练习已达到红包数量上限");

        var pack = new MutablePack("practice-re-" + (++nextPack), principal, preset, request, clock.instant().toString(),
            splitPositive(preset.coinAmount(), request.shareCount(), random));
        packs.put(pack.id, pack);
        creates.put(operation, new Created(request, pack));
        return view(pack, principal);
    }

    public synchronized List<Pack> packs(Principal viewer, String stageId, int limit) {
        Objects.requireNonNull(viewer);
        checkLimit(limit);
        if (stageId != null && STAGES.stream().noneMatch(s -> s.id().equals(stageId))) {
            throw reject(400, "INVALID_STAGE", "练习场次不存在");
        }
        return packs.values().stream().filter(p -> stageId == null || p.preset.stageId().equals(stageId)).toList()
            .reversed().stream().limit(limit).map(p -> view(p, viewer)).toList();
    }

    public synchronized Pack get(Principal viewer, String packId) {
        return view(requirePack(packId), Objects.requireNonNull(viewer));
    }

    public synchronized Claimed claim(Principal principal, String packId) {
        Objects.requireNonNull(principal);
        MutablePack pack = requirePack(packId);
        if (pack.claims.containsKey(principal.accountId())) {
            throw reject(409, "ALREADY_CLAIMED", "这封练习红包你已经领取过");
        }
        if (pack.claims.size() == pack.shares.size()) {
            throw reject(409, "PACK_EXHAUSTED", "这封练习红包已领完");
        }
        // This single lock protects the existence check, claim ownership, and consumption together.
        int share = pack.shares.get(pack.claims.size());
        boolean hit = matchesMine(share, pack.request.mineDigit(), pack.request.minePosition());
        String claimedAt = clock.instant().toString();
        pack.claims.put(principal.accountId(), new ClaimRow(++nextClaim, new HistoryEntry(pack.id, share, hit, claimedAt)));
        return new Claimed(view(pack, principal), new Claim(share, hit));
    }

    public synchronized List<HistoryEntry> history(Principal viewer, int limit) {
        Objects.requireNonNull(viewer);
        checkLimit(limit);
        return packs.values().stream().map(p -> p.claims.get(viewer.accountId())).filter(Objects::nonNull)
            .sorted(Comparator.comparingLong(ClaimRow::sequence).reversed()).limit(limit).map(ClaimRow::entry).toList();
    }

    /** Every k-1 distinct cut in [1, total-1] maps to exactly one positive integer composition. */
    static List<Integer> splitPositive(int total, int count, RandomGenerator random) {
        if (count < 1 || total < count) throw new IllegalArgumentException("invalid share composition");
        Set<Integer> cuts = new HashSet<>();
        for (int end = total - count + 1; end < total; end++) {
            int point = random.nextInt(1, end + 1);
            if (!cuts.add(point)) cuts.add(end);
        }
        var ordered = new ArrayList<>(cuts);
        Collections.sort(ordered);
        var shares = new ArrayList<Integer>(count);
        int previous = 0;
        for (int point : ordered) {
            shares.add(point - previous);
            previous = point;
        }
        shares.add(total - previous);
        return List.copyOf(shares);
    }

    static boolean matchesMine(int share, int digit, int position) {
        if (share <= 0 || digit < 0 || digit > 9 || !POSITIONS.contains(position)) return false;
        int divisor = switch (position) { case 1 -> 1; case 2 -> 10; case 3 -> 100; default -> throw new AssertionError(); };
        return share >= divisor && (share / divisor) % 10 == digit;
    }

    private MutablePack requirePack(String id) {
        var pack = packs.get(id);
        if (pack == null) throw reject(404, "PACK_NOT_FOUND", "这封练习红包不存在");
        return pack;
    }

    private static Pack view(MutablePack p, Principal viewer) {
        int remaining = p.request.shareCount() - p.claims.size();
        boolean isSender = viewer.accountId() == p.sender.accountId();
        return new Pack(p.id, p.preset.id(), p.preset.stageId(), p.preset.coinAmount(), p.request.shareCount(), remaining,
            p.request.mineDigit(), p.request.minePosition(), remaining == 0 ? State.EXHAUSTED : State.OPEN, p.createdAt,
            isSender ? "我" : p.sender.practiceNickname(), p.sender.practiceAvatarKey(), p.claims.containsKey(viewer.accountId()));
    }

    private static void checkLimit(int limit) {
        if (limit < 1 || limit > 100) throw reject(400, "INVALID_LIMIT", "读取条数必须是 1 到 100");
    }

    private static Preset preset(String stage, int amount) { return new Preset(stage + "-" + amount, stage, amount); }
    static Rejected reject(int status, String code, String message) { return new Rejected(status, code, message); }

    private record Operation(long accountId, String key) {}
    private record Created(Create request, MutablePack pack) {}
    private record ClaimRow(long sequence, HistoryEntry entry) {}

    private static final class MutablePack {
        final String id;
        final Principal sender;
        final Preset preset;
        final Create request;
        final String createdAt;
        final List<Integer> shares;
        final Map<Long, ClaimRow> claims = new HashMap<>();
        MutablePack(String id, Principal sender, Preset preset, Create request, String createdAt, List<Integer> shares) {
            this.id = id;
            this.sender = sender;
            this.preset = preset;
            this.request = request;
            this.createdAt = createdAt;
            this.shares = shares;
        }
    }
}
