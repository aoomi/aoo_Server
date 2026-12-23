package com.aoo.bcg.mahjong;

import com.aoo.bcg.gamespi.*;
import java.util.*;

final class MahjongSessionJournal {
  private final List<Object> frames = new ArrayList<>();
  private long wrapperVersion;

  void restore(long saved) {
    wrapperVersion = saved;
  }

  long wrapperVersion() {
    return wrapperVersion;
  }

  List<Object> frames() {
    return List.copyOf(frames);
  }

  void append(
      String op,
      boolean coreVersionOnly,
      java.util.function.Supplier<Map<String, Object>> snapshot) {
    if (!coreVersionOnly) wrapperVersion++;
    var after = snapshot.get();
    frames.add(Map.of("version", after.get("stateVersion"), "op", op, "after", after));
  }

  static StatePayload replay(StatePayload base, List<Object> ordered) {
    Map<String, Object> current = new LinkedHashMap<>(base.asMap());
    long prior = ((Number) current.get("stateVersion")).longValue();
    for (Object raw : ordered) {
      Map<String, Object> after =
          MahjongSnapshotFields.map(MahjongSnapshotFields.map(raw).get("after"));
      long next = ((Number) after.get("stateVersion")).longValue();
      if (next <= prior) throw new IllegalArgumentException("Mahjong family replay order/gap");
      current = new LinkedHashMap<>(after);
      prior = next;
    }
    return StatePayload.copyOf(current);
  }
}
