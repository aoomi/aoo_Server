package com.aoo.bcg.mahjong;

import java.math.BigDecimal;

final class MahjongVersion {
  private MahjongVersion() {}

  static boolean matches(Object raw, long expected) {
    if (!(raw instanceof Number n)) return false;
    try {
      return new BigDecimal(n.toString()).longValueExact() == expected;
    } catch (NumberFormatException | ArithmeticException invalid) {
      return false;
    }
  }
}
