package com.aoo.bcg.mahjong;

import com.aoo.bcg.gamespi.*;
import java.util.*;

record MahjongCommandRouter(
    MahjongRegionRuntimeProfile profile,
    String version,
    MahjongAuthoritativeSession core,
    long stateVersion) {
  record Action(String name, Map<String, Object> payload) {}

  Action decode(GameCommandRequest request) {
    String dispatch = CatalogMahjongFamilyProvider.dispatch(profile, version);
    if (!dispatch.equals(request.msgId()))
      throw new IllegalArgumentException("Mahjong catalog dispatch required");
    core.validateCommandContext(request);
    Map<String, Object> body = request.body().asMap(),
        payload = MahjongSnapshotFields.mapOrEmpty(body.get("payload"));
    String action = String.valueOf(body.getOrDefault("action", "state"));
    return new Action(action, payload);
  }

  GameCommandRequest forward(GameCommandRequest request, String op, Map<String, Object> payload) {
    Map<String, Object> authorityBody = checkedAuthorityBody(op, payload);
    return new GameCommandRequest(
        "mahjong." + profile.code() + "." + op + "_req",
        request.requestId(),
        request.sequence(),
        request.roomId(),
        request.roundNo(),
        request.playVersion(),
        request.authenticatedUserId(),
        request.seatId(),
        authorityBody);
  }

  private Map<String, Object> checkedAuthorityBody(String op, Map<String, Object> payload) {
    Map<String, Object> out = new LinkedHashMap<>(payload);
    boolean gang = op.equals("gang");
    boolean selfPass = op.equals("pass") && payload.containsKey("selfOption");
    if (profile.usesTableSettlement() && (gang || selfPass)) {
      if (!MahjongVersion.matches(payload.get("stateVersion"), stateVersion))
        throw new IllegalStateException(gang ? "stale gang candidate" : "stale self pass");
      out.put("stateVersion", core.stateVersion());
    }
    return out;
  }

  String normalize(String action) {
    if (profile.usesTableSettlement() && action.equals("chi"))
      throw new IllegalArgumentException("mahjong does not allow chi");
    if (profile.code().equals("bzmj"))
      return switch (action) {
        case "state", "reconnect", "CBZMJGetRoomInfo" -> "state";
        case "join", "CBZMJEnterRoom" -> "join";
        case "ready", "CBZMJReadyRoom" -> "ready";
        case "start", "CBZMJStartGame" -> "start";
        case "discard", "CBZMJOutCard" -> "discard";
        case "draw", "chi", "peng", "gang", "hu", "pass" -> action;
        default -> throw new IllegalArgumentException("unsupported bzmj action: " + action);
      };
    String op = action.equals("reconnect") ? "state" : action;
    if (!Set.of(
            "state",
            "join",
            "ready",
            "start",
            "exchange",
            "dingque",
            "draw",
            "discard",
            "chi",
            "peng",
            "gang",
            "hu",
            "pass")
        .contains(op))
      throw new IllegalArgumentException("unsupported " + profile.code() + " action: " + action);
    return op;
  }
}
