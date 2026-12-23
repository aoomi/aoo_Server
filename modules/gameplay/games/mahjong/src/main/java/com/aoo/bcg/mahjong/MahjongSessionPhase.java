package com.aoo.bcg.mahjong;

import com.aoo.bcg.gamespi.*;
import java.util.*;

enum MahjongSessionPhase {
  LOBBY,
  WAITING_EX,
  PLAYING,
  SETTLED;

  static MahjongSessionPhase start(boolean requiresChoice) {
    return requiresChoice ? WAITING_EX : PLAYING;
  }

  void requireAction(String op) {
    if (this == WAITING_EX && !op.equals("state"))
      throw new IllegalStateException("WaitingEx dealer choice required");
  }

  String roomState(boolean finished) {
    return switch (this) {
      case LOBBY -> "WAITING";
      case SETTLED -> finished ? "FINISHED" : "SETTLING";
      default -> name();
    };
  }
}
