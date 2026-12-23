package com.aoo.bcg.mahjong;

import java.util.*;

final class MahjongSnapshotFields {
  private MahjongSnapshotFields() {}

  static Map<String, Object> mapOrEmpty(Object value) {
    return value instanceof Map<?, ?> ? map(value) : Map.of();
  }

  static Map<String, Object> map(Object value) {
    if (!(value instanceof Map<?, ?> source)) throw new IllegalArgumentException("map required");
    Map<String, Object> out = new LinkedHashMap<>();
    source.forEach((k, v) -> out.put(String.valueOf(k), v));
    return out;
  }
}
