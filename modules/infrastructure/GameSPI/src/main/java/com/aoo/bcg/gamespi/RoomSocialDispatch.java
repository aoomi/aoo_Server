package com.aoo.bcg.gamespi;

import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Shared authority for non-persistent table chat, chat emoji and magic expressions. */
public final class RoomSocialDispatch {
    public enum Action {
        QUICK_TEXT("room.quick_text"), MAGIC_EXPRESSION("room.magic_expression");
        private final String event;
        Action(String event) { this.event = event; }
        public String event() { return event; }
        public static Action fromDispatch(String msgId, Map<String,Object> body) {
            if (!"common.room.dispatch".equals(msgId)) return null;
            if ("quick_text".equals(body.get("action"))) return QUICK_TEXT;
            if ("magic_expression".equals(body.get("action"))) return MAGIC_EXPRESSION;
            return null;
        }
    }
    public enum Audience { ROOM, PLAYER }

    /** Authoritative internal membership and genuine room restrictions, never client data. */
    public record Roster(Map<Integer,Long> occupied, Collection<Long> observers,
                         boolean textChatEnabled, boolean magicEnabled) {
        public Roster {
            occupied = Map.copyOf(occupied);
            observers = Set.copyOf(observers);
            if (occupied.entrySet().stream().anyMatch(e -> e.getKey() < 0 || e.getValue() <= 0)
                    || new HashSet<>(occupied.values()).size() != occupied.size()
                    || observers.stream().anyMatch(id -> id <= 0)) {
                throw new IllegalArgumentException("invalid authoritative room social roster");
            }
        }

        public static Roster seatedOnly(Map<String,Object> authorityState) {
            return fromState(authorityState, true, true);
        }

        public static Roster fromState(Map<String,Object> authorityState, boolean chat, boolean magic) {
            Object raw = authorityState.containsKey("players") ? authorityState.get("players") : authorityState.get("seats");
            if (!(raw instanceof Map<?,?> seats)) throw new IllegalStateException("ROOM_SOCIAL_ROSTER_UNAVAILABLE");
            Map<Integer,Long> occupied = new LinkedHashMap<>();
            seats.forEach((key, value) -> {
                int seat = Math.toIntExact(snapshotId(key));
                Object account = value instanceof Map<?,?> view ? view.get("playerId") : value;
                if (occupied.putIfAbsent(seat, snapshotId(account)) != null) {
                    throw new IllegalStateException("ROOM_SOCIAL_ROSTER_CONFLICT");
                }
            });
            return new Roster(occupied, Set.of(), chat, magic);
        }
    }

    /** Transport-only audience. Never serialize roster or recipient IDs to the client. */
    public record Delivery(long roomId, String playVersion, long senderAccountId, Action action,
                           Audience audience, Set<Long> recipients) {
        public Delivery {
            recipients = Set.copyOf(recipients);
            if (roomId <= 0 || playVersion == null || playVersion.isBlank() || senderAccountId <= 0
                    || action == null || audience == null || recipients.isEmpty()
                    || recipients.stream().anyMatch(id -> id <= 0)
                    || (audience == Audience.ROOM
                            && (action == Action.QUICK_TEXT ? !recipients.contains(senderAccountId)
                            : recipients.contains(senderAccountId)))
                    || (audience == Audience.PLAYER && (action != Action.MAGIC_EXPRESSION
                            || recipients.size() != 1 || recipients.contains(senderAccountId)))) {
                throw new IllegalArgumentException("invalid room social delivery");
            }
        }
    }

    private RoomSocialDispatch() {}

    /**
     * Bootstrap may bind before an authorized account takes a physical seat.
     * Resolve the actor's current seat from the locked authority, never the body.
     */
    public static GameCommandRequest bindCurrentSeat(GameCommandRequest request, Roster roster) {
        long account = account(request);
        int seat = roster.occupied().entrySet().stream().filter(entry -> entry.getValue() == account)
                .mapToInt(Map.Entry::getKey).findFirst()
                .orElseThrow(() -> new SecurityException("room social requires authenticated occupied seat"));
        var bodySeat = request.body().get("seatId");
        if (bodySeat != null && integer(bodySeat, "seatId") != seat) {
            throw new IllegalArgumentException("座位已变化，请重新打开聊天面板");
        }
        return request.seatId() == seat ? request : new GameCommandRequest(request.msgId(), request.requestId(),
                request.sequence(), request.roomId(), request.roundNo(), request.playVersion(),
                request.authenticatedUserId(), seat, request.body());
    }

    public static GameCommandResult accept(Action action, GameCommandRequest request, Roster roster) {
        Objects.requireNonNull(action, "room social action");
        long sender = account(request);
        int sourceSeat = request.seatId();
        if (sender <= 0 || sourceSeat < 0 || !Long.valueOf(sender).equals(roster.occupied().get(sourceSeat))) {
            throw new SecurityException("room social requires authenticated occupied seat");
        }
        Map<String,Object> body = request.body().asMap();
        Map<String,Object> wire = new LinkedHashMap<>(Map.of(
                "messageId", request.requestId(), "requestId", request.requestId(), "serverSeq", request.sequence(),
                "seatId", sourceSeat, "sourceSeatId", sourceSeat, "senderPid", sender));
        Audience audience = Audience.ROOM;
        Set<Long> recipients;
        if (action == Action.MAGIC_EXPRESSION) {
            if (!roster.magicEnabled()) throw new IllegalArgumentException("本房间已禁止互动");
            int expression = integer(field(body, "expressionId"), "expressionId");
            int targetSeat = integer(field(body, "targetSeatId"), "targetSeatId");
            Long target = roster.occupied().get(targetSeat);
            if (expression < 1 || expression > 9999 || target == null) {
                throw new IllegalArgumentException("invalid expression or target seat");
            }
            // New panels bind the exact occupant they displayed. A seat
            // may be reassigned while the optional handshake/request waits.
            // Do not persist or rebroadcast this expected account identity.
            Object expectedTarget = field(body, "expectedTargetPlayerId");
            if (expectedTarget != null && (!(expectedTarget instanceof Integer || expectedTarget instanceof Long
                    || expectedTarget instanceof Short || expectedTarget instanceof Byte)
                    || ((Number) expectedTarget).longValue() != target)) {
                throw new IllegalArgumentException("目标玩家已变动，请重新点选");
            }
            if (targetSeat != sourceSeat) audience = Audience.PLAYER;
            Object requestedAudience = field(body, "audience");
            if (requestedAudience != null && !audience.name().equals(requestedAudience)) {
                throw new IllegalArgumentException("magic expression audience does not match target seat");
            }
            wire.put("targetSeatId", targetSeat);
            wire.put("expressionId", expression);
            wire.put("audience", audience.name());
            if (audience == Audience.PLAYER) {
                recipients = Set.of(target);
            } else {
                // Magic addressed to one's own avatar is for the other seated
                // players only. Ordinary text/emoji still use roomRecipients.
                recipients = new HashSet<>(roster.occupied().values());
                recipients.remove(sender);
                if (recipients.isEmpty()) throw new IllegalArgumentException("房间暂无其他玩家");
            }
        } else {
            if (!roster.textChatEnabled()) throw new IllegalArgumentException("本房间已禁止文字互动");
            Object rawId = field(body, "quickId");
            int id = rawId == null ? 0 : integer(rawId, "quickId");
            Object rawContent = field(body, "content");
            if (rawContent != null && !(rawContent instanceof String)) throw new IllegalArgumentException("invalid chat content");
            String content = rawContent == null ? "" : ((String) rawContent).trim();
            if (id < 0 || id > 9999 || content.length() > 80) throw new IllegalArgumentException("invalid quick text");
            wire.put("quickId", id);
            wire.put("content", content);
            recipients = roomRecipients(roster);
        }
        return new GameCommandResult(request.msgId().replace("_req", "_resp"), request.requestId(), wire)
                .withRoomSocialDelivery(new Delivery(request.roomId(), request.playVersion(), sender, action, audience, recipients));
    }

    private static long account(GameCommandRequest request) {
        try { return Long.parseLong(request.authenticatedUserId()); }
        catch (NumberFormatException invalid) { throw new SecurityException("invalid room social sender", invalid); }
    }

    private static Set<Long> roomRecipients(Roster roster) {
        var recipients = new HashSet<>(roster.occupied().values());
        recipients.addAll(roster.observers());
        return recipients;
    }

    private static long snapshotId(Object raw) {
        if (raw instanceof Integer || raw instanceof Long || raw instanceof Short || raw instanceof Byte) {
            return ((Number) raw).longValue();
        }
        if (raw instanceof String text) {
            try { return Long.parseLong(text); }
            catch (NumberFormatException ignored) { /* fail closed below */ }
        }
        throw new IllegalStateException("ROOM_SOCIAL_ROSTER_INVALID");
    }

    /** Accept the deployed flat dispatch or canonical nested payload, never conflicting duplicates. */
    private static Object field(Map<String,Object> body, String key) {
        Object flat = body.get(key);
        if (!(body.get("payload") instanceof Map<?,?> inner) || !inner.containsKey(key)) return flat;
        Object nested = inner.get(key);
        if (body.containsKey(key) && !Objects.equals(flat, nested)) {
            throw new IllegalArgumentException("conflicting room social field: " + key);
        }
        return nested;
    }

    private static int integer(Object raw, String field) {
        if (!(raw instanceof Integer || raw instanceof Long || raw instanceof Short || raw instanceof Byte)) {
            throw new IllegalArgumentException("invalid room social " + field);
        }
        try { return Math.toIntExact(((Number) raw).longValue()); }
        catch (ArithmeticException invalid) { throw new IllegalArgumentException("invalid room social " + field, invalid); }
    }
}
