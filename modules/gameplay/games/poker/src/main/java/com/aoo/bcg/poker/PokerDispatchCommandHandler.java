package com.aoo.bcg.poker;

import com.aoo.bcg.gamespi.AuthoritativeSessionCommandHandler;
import com.aoo.bcg.gamespi.CommandPayload;
import com.aoo.bcg.gamespi.GameCommandHandler;
import com.aoo.bcg.gamespi.GameCommandRequest;
import com.aoo.bcg.gamespi.GameCommandResult;
import com.aoo.bcg.gamespi.GameRoomHandle;
import com.aoo.bcg.gamespi.RoomLifecycleAuthority;
import com.aoo.bcg.gamespi.RoomMembershipLifecycle;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Production v2 poker dispatch adapter. Legacy action spellings are accepted only inside the
 * authenticated canonical poker envelope and are translated to the single authoritative session. */
public final class PokerDispatchCommandHandler implements GameCommandHandler {
    private final AuthoritativeSessionCommandHandler authority = new AuthoritativeSessionCommandHandler();

    @Override public GameCommandResult handle(GameRoomHandle room, GameCommandRequest request) {
        // Canonical common.room commands are intentionally accepted alongside the regional
        // envelope.  They must still carry the lifecycle completion marker; otherwise the
        // Gateway persists the vote but never invokes its terminal room-close chain.
        if (!request.msgId().startsWith("poker.")) {
            if ("common.room.dispatch".equals(request.msgId())
                    && room.requireAuthoritativeSession() instanceof PokerAuthoritativeSession session
                    && session.usesFrozenWaitingRoster()) {
                // Gameplay uses the authenticated typed routes. Only public chat uses this envelope.
                Object action = request.body().get("action");
                if (!request.isEphemeralRoomChat() && !"voice".equals(action))
                    throw new IllegalArgumentException("unsupported common room dispatch action");
            }
            logDissolve("received", room, request, request.msgId());
            GameCommandResult result = decorateTerminal(room, authority.handle(room, request));
            logDissolve("completed", room, request, result.msgId());
            return result;
        }
        String code = requireBusinessCode(room, request.msgId());
        String action = request.body().requireString("action");
        Map<String,Object> payload = payload(request.body().get("payload"));
        String operation = code != null && PdkBusinessCodes.XML_OPENINGS.contains(code)
                ? openingAction(action) : operation(action, payload);
        logDissolve("received", room, request, operation);
        GameCommandRequest normalized = new GameCommandRequest("poker." + operation + "_req",
                request.requestId(), request.sequence(), request.roomId(), request.roundNo(),
                request.playVersion(), request.authenticatedUserId(), request.seatId(), payload);
        GameCommandResult result = authority.handle(room, normalized);
        Map<String,Object> response = new LinkedHashMap<>();
        response.put("payload", result.body());
        response.put("stateVersion", room.requireAuthoritativeSession().stateVersion());
        response.put("action", action);
        if ("leave".equals(operation)) {
            response.put(RoomMembershipLifecycle.MEMBER_LEFT_FIELD, true);
            response.put(RoomMembershipLifecycle.MEMBER_LEFT_ACCOUNT_ID_FIELD,
                    Long.parseLong(request.authenticatedUserId()));
        }
        GameCommandResult decorated = decorateTerminal(room, new GameCommandResult(
                request.msgId().replace("dispatch", "dispatch_resp"), request.requestId(), response));
        logDissolve("completed", room, request, operation);
        return decorated;
    }

    private static void logDissolve(String stage, GameRoomHandle room,
            GameCommandRequest request, String operation) {
        if (!operation.toLowerCase().contains("dissolve")) return;
        boolean terminal = room.requireAuthoritativeSession() instanceof RoomLifecycleAuthority lifecycle
                && lifecycle.isTerminal();
        System.out.println("[RoomDissolveAuthority] stage=" + stage
                + " roomId=" + request.roomId()
                + " playerId=" + request.authenticatedUserId()
                + " seatId=" + request.seatId()
                + " requestId=" + request.requestId()
                + " sequence=" + request.sequence()
                + " operation=" + operation
                + " stateVersion=" + room.requireAuthoritativeSession().stateVersion()
                + " terminal=" + terminal);
    }

    private static GameCommandResult decorateTerminal(GameRoomHandle room, GameCommandResult result) {
        if (!(room.requireAuthoritativeSession() instanceof RoomLifecycleAuthority lifecycle)
                || !lifecycle.isTerminal()) return result;
        Map<String,Object> response = new LinkedHashMap<>(result.body().asMap());
        response.put(RoomLifecycleAuthority.TERMINAL_FIELD, true);
        response.put(RoomLifecycleAuthority.TERMINAL_REASON_FIELD, lifecycle.terminalReason());
        return new GameCommandResult(result.msgId(), result.requestId(), CommandPayload.copyOf(response),
                result.serverTimeEpochMillis(), result.operationDeadline());
    }

    private static String requireBusinessCode(GameRoomHandle room, String msgId) {
        String expected = switch (room.gameId()) {
            case 2001 -> PdkBusinessCodes.CHENGDU;
            case 2002 -> PdkBusinessCodes.NEIJIANG;
            case 2003 -> PdkBusinessCodes.LIANGSHAN;
            case 2004 -> PdkBusinessCodes.MIANNING;
            case 2005 -> PdkBusinessCodes.ANYUE;
            case 2006 -> PdkBusinessCodes.PANZHIHUA;
            case 2007 -> PdkBusinessCodes.WANNIAN;
            case 2008 -> PdkBusinessCodes.LEPING;
            case 2009 -> PdkBusinessCodes.BOZHOU;
            case 2010 -> PdkBusinessCodes.YUGAN;
            case 2011 -> PdkBusinessCodes.JIAN;
            case 2012 -> PdkBusinessCodes.GUSHI;
            case 2013 -> PdkBusinessCodes.XIAOGAN;
            case 2014 -> PdkBusinessCodes.NINGDU;
            case 2015 -> PdkBusinessCodes.HUAIHUA;
            case 2016 -> PdkBusinessCodes.XINXIAN;
            case 2017 -> PdkBusinessCodes.JINGDEZHEN;
            case 2018 -> PdkBusinessCodes.JIANGSU;
            case 2019 -> PdkBusinessCodes.HENAN;
            case 2020 -> PdkBusinessCodes.TAIZHOU;
            case 2021 -> PdkBusinessCodes.HUAIBIN;
            case 2022 -> PdkBusinessCodes.HUANGCHUAN;
            case 2023 -> PdkBusinessCodes.POYANG;
            case 2024 -> PdkBusinessCodes.JINTAN;
            case 2025 -> PdkBusinessCodes.GAOAN;
            case 2026 -> PdkBusinessCodes.YIXING;
            case 2027 -> PdkBusinessCodes.XUANCHENG;
            case 2028 -> PdkBusinessCodes.FUZHOU;
            case 2031 -> PdkBusinessCodes.CHENGDU_TWO;
            default -> null;
        };
        if (expected == null) return null;
        // Dedicated game ID, same deployed Chengdu wire envelope. The authenticated
        // room ID and playVersion are still checked by the authority.
        String wire = PdkBusinessCodes.CHENGDU_TWO.equals(expected) ? PdkBusinessCodes.CHENGDU : expected;
        String prefix = "poker." + wire + ".";
        if (PdkBusinessCodes.XML_OPENINGS.contains(expected)
                ? msgId.equals(prefix + "dispatch") : msgId.startsWith(prefix)) return expected;
        throw new SecurityException("poker business code does not match room gameId");
    }

    private static String openingAction(String action) {
        return switch (action) {
            case "robDealer" -> "rob_dealer";
            case "selectCards" -> "select_cards";
            default -> throw new IllegalArgumentException("unsupported PDK dispatch action");
        };
    }

    private static String operation(String action, Map<String,Object> payload) {
        String key = action.replaceAll("[^A-Za-z]", "").toLowerCase();
        // Stable clients send the canonical common.room.*_req action inside the
        // region-specific poker envelope. Strip that namespace/suffix before
        // applying the same operation map used by inherited XQP spellings.
        if (key.startsWith("commonroom")) key = key.substring("commonroom".length());
        if (key.endsWith("req")) key = key.substring(0, key.length() - "req".length());
        if (key.endsWith("getroominfo") || key.endsWith("reconnect") || key.endsWith("state")) return "state";
        if (key.endsWith("readyroom") || key.equals("ready")) return "ready";
        if (key.endsWith("unreadyroom") || key.equals("unready")) return "unready";
        if (key.endsWith("startgame") || key.equals("start")) return "start";
        if (key.endsWith("trusteeship")) return "trusteeship";
        if (key.endsWith("selectcards") || key.endsWith("cardselection")) return "select_cards";
        if (key.endsWith("rematch")) return "rematch";
        if (key.endsWith("continuegame") || key.endsWith("continue")) return "continue";
        if (key.endsWith("dissolveroomagree") || key.equals("dissolveagree")) return "dissolve_agree";
        if (key.endsWith("dissolveroomrefuse") || key.equals("dissolverefuse")) return "dissolve_refuse";
        if (key.endsWith("dissolveroom") || key.equals("dissolve")) return "dissolve";
        if (key.endsWith("exitroom") || key.endsWith("leave")) return "leave";
        if (key.endsWith("competedealer") || key.endsWith("robdealer")) return "rob_dealer";
        if (key.endsWith("pass")) return "pass";
        if (key.endsWith("play")) {
            Object cards = payload.getOrDefault("cards", payload.get("cardList"));
            if (!(cards instanceof List<?> list) || list.isEmpty()) throw new IllegalArgumentException("poker play cards required");
            payload.put("cards", cards);
            return "play";
        }
        if (key.endsWith("opcard")) {
            Object cards = payload.getOrDefault("cards", payload.get("cardList"));
            if (!(cards instanceof List<?> list) || list.isEmpty()) return "pass";
            payload.put("cards", cards);
            return "play";
        }
        if (key.endsWith("join") || key.endsWith("enterroom")) return "join";
        throw new IllegalArgumentException("unsupported poker dispatch action: " + action);
    }

    private static Map<String,Object> payload(Object value) {
        if (!(value instanceof Map<?,?> input)) throw new IllegalArgumentException("poker dispatch payload required");
        Map<String,Object> output = new LinkedHashMap<>();
        input.forEach((key, item) -> output.put(String.valueOf(key), item));
        return output;
    }
}
