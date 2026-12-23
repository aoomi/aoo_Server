package com.aoo.bcg.poker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.aoo.bcg.gamespi.GameCategory;
import com.aoo.bcg.gamespi.GameCommandRequest;
import com.aoo.bcg.gamespi.GameDescriptor;
import com.aoo.bcg.gamespi.GameProvider;
import com.aoo.bcg.gamespi.RegionScope;
import com.aoo.bcg.gamespi.RoomCreationContext;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

final class PdkPublishedRoomRuleCompatibilityTest {
  @Test
  void historicalFieldAliasesRequireExplicitIdentityMigrationAndReturnCanonicalKeys() {
    assertHistoricalFieldAlias("rule_mn201_0001", "rule_mianning2004_0001", 2004,
        "mianning2004-v1.0.0", PdkRegionRules.require(PdkBusinessCodes.MIANNING).defaults());
    assertHistoricalFieldAlias("rule_ay201_0001", "rule_anyue2005_0001", 2005,
        "anyue2005-v1.0.0", PdkRegionRules.require(PdkBusinessCodes.ANYUE).defaults());
    assertHistoricalFieldAlias("rule_pz201_0001", "rule_panzhihua2006_0001", 2006,
        "panzhihua2006-v1.0.0", PdkRegionRules.require(PdkBusinessCodes.PANZHIHUA).defaults());
    org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
        () -> PdkPublishedRuleOptions.normalizePublishedRoomFields(
            Map.of("rule_ls201_0001", List.of("option_0001")), 2004, "mianning2004-v1.0.0"));
    org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
        () -> PdkPublishedRuleOptions.normalizePublishedRoomFields(Map.of(
            "rule_ls201_0001", List.of("option_0001"),
            "rule_liangshan2003_0001", List.of("option_0002")), 2003, "liangshan2003-v1.0.0"));

    assertThrows(IllegalArgumentException.class,
        () -> PdkPublishedRuleOptions.normalizePublishedRoomFields(
            Map.of("rule_ls201_0001", List.of("option_0001"))));
    assertThrows(IllegalArgumentException.class,
        () -> PdkPublishedRuleOptions.normalizePublishedRoomFields(
            Map.of("rule_ls201_0001", List.of("option_0001")), 2003,
            "liangshan2003-v1.0.0"));
    assertThrows(IllegalArgumentException.class,
        () -> PdkPublishedRuleOptions.normalizePublishedRoomFields(
            Map.of("rule_fake201_0001", List.of("option_0001"))));
    assertEquals(List.of("option_0001"),
        PdkPublishedRuleOptions.normalizePublishedRoomFields(
            Map.of("rule_liangshan2003_0001", List.of("option_0001")))
            .get("rule_liangshan2003_0001"));
  }

  @Test
  void currentRoomCreationContextRejectsHistoricalAliasBeforeProviderCreation() {
    GameProvider provider = PokerCatalogRuntimeRegistry.providerFor(new GameDescriptor(
        2003, "liangshan2003", "凉山跑得快", GameCategory.POKER, PaoDeKuaiFamily.CODE,
        RegionScope.CITY, "sichuan", "liangshan", "xqp-equivalent-1")).orElseThrow();
    assertThrows(IllegalArgumentException.class,
        () -> provider.roomFactory().create(new RoomCreationContext(9_100_003L, 10,
            Map.of("playerCount", 2, "rule_ls201_0001", List.of("option_0001")))));
  }

  private static void assertHistoricalFieldAlias(String alias, String canonicalKey, int gameId,
      String playVersion, PaoDeKuaiConfig defaults) {
    Map<String,Object> normalized = PdkPublishedRuleOptions.normalizeHistoricalRoomFields(
        Map.of(alias, List.of("option_0001")),
        new PdkPublishedRuleOptions.IdentityMigration(alias, gameId, playVersion));
    assertEquals(List.of("option_0001"), normalized.get(canonicalKey));
    assertFalse(normalized.containsKey(alias));
    assertEquals("POPUP", PdkPublishedRuleOptions.apply(normalized, defaults)
        .advancedRules().governance().settlementPresentation().name());
  }

  @Test
  void schemaNormalizationDoesNotEraseOtherRegionsAuthoritativeFirstLeadSemantics() {
    assertFirstLead(2005, "anyue2005", "安岳跑得快", "anyue", 105,
        PokerRuleProfile.FirstLead.REQUIRED_CARD_HOLDER);
    assertFirstLead(2006, "panzhihua2006", "攀枝花跑得快", "panzhihua", 105,
        PokerRuleProfile.FirstLead.REQUIRED_CARD_HOLDER);
    assertFirstLead(2004, "mianning2004", "冕宁跑得快", "mianning", null,
        PokerRuleProfile.FirstLead.MINIMUM_CARD_HOLDER);
    assertFirstLead(2002, "neijiang2002", "内江跑得快", "neijiang", null,
        PokerRuleProfile.FirstLead.MINIMUM_CARD_HOLDER);
    assertFirstLead(2007, "wannian2007", "万年跑得快", "wannian",
        PdkPublishedRuleOptions.normalizePublishedRoomFields(Map.of(
            "playerCount", 2,
            "playRule", List.of("first_round_spade_three_first"))),
        null, PokerRuleProfile.FirstLead.MINIMUM_CARD_HOLDER);

    Map<String,Object> normalizedUnchecked =
        PdkPublishedRuleOptions.normalizePublishedRoomFields(new LinkedHashMap<>(Map.of(
            "playerCount", 2, "playRule", List.of(), "requiredFirstCard", 103,
            "requiredFirstCardRounds", 1)));
    assertAll(
        () -> assertFalse(normalizedUnchecked.containsKey("requiredFirstCard")),
        () -> assertFalse(normalizedUnchecked.containsKey("requiredFirstCardRounds")));

    Map<String,Object> checked = Map.of("playerCount", 2,
        "playRule", List.of("require_spade_three"));
    Map<String,Object> normalizedChecked =
        PdkPublishedRuleOptions.normalizePublishedRoomFields(checked);
    assertAll(
        () -> assertEquals(103, normalizedChecked.get("requiredFirstCard")),
        () -> assertEquals(1, normalizedChecked.get("requiredFirstCardRounds")));
  }

  @Test
  void explicitRequiredFirstLeadRejectsMissingCardInsteadOfDowngradingToBaseLead() {
    PaoDeKuaiConfig config = PdkStandardRules.defaults();
    PokerRuleProfile base = PdkStandardRules.profile("required-card-negative", false);

    IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
        () -> PdkPublishedRuleOptions.profile("required-card-negative",
            Map.of("firstLead", PokerRuleProfile.FirstLead.REQUIRED_CARD_HOLDER.name()),
            config, base));

    assertEquals("required lead card missing", failure.getMessage());
  }

  @Test
  void explicitRequiredFirstLeadRejectsCardOutsideAuthoritativeDeck() {
    PaoDeKuaiConfig config = PdkPublishedRuleOptions.apply(
        Map.of("requiredFirstCard", 103), PdkStandardRules.defaults());
    PokerRuleProfile base = PdkStandardRules.profile("required-card-deck-negative", false);

    IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
        () -> PdkPublishedRuleOptions.profile("required-card-deck-negative", Map.of(
            "firstLead", PokerRuleProfile.FirstLead.REQUIRED_CARD_HOLDER.name(),
            "deckCards", PdkStandardRules.cutDeck()), config, base));

    assertEquals("required lead card missing", failure.getMessage());
  }

  private static void assertFirstLead(int id, String code, String name, String city,
      Integer requiredFirstCard, PokerRuleProfile.FirstLead firstLead) {
    assertFirstLead(id, code, name, city,
        PdkPublishedRuleOptions.normalizePublishedRoomFields(
            Map.of("playerCount", 2, "playRule", List.of())),
        requiredFirstCard, firstLead);
  }

  private static void assertFirstLead(int id, String code, String name, String city,
      Map<String,Object> hallPayload, Integer requiredFirstCard,
      PokerRuleProfile.FirstLead firstLead) {
    GameProvider provider = PokerCatalogRuntimeRegistry.providerFor(new GameDescriptor(
        id, code, name, GameCategory.POKER, PaoDeKuaiFamily.CODE,
        RegionScope.CITY, "sichuan", city, "xqp-equivalent-1")).orElseThrow();
    var session = provider.roomFactory().create(new RoomCreationContext(
        9_100_000L + id, 10, hallPayload)).requireAuthoritativeSession();
    Map<?,?> rules = (Map<?,?>) session.authoritativeState().get("pdkRuleOptions");
    assertAll(code,
        () -> assertEquals(firstLead.name(), rules.get("firstLead")),
        () -> assertEquals(requiredFirstCard, rules.get("requiredFirstCard")),
        () -> assertEquals(requiredFirstCard == null ? 0 : 1,
            rules.get("requiredFirstCardRounds")));
    assertEquals(session.authoritativeState(), provider.restoreAuthoritativeSession(
        session.authoritativeState()).orElseThrow().authoritativeState());
  }

  private static String sha256(String value) throws Exception {
    return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
        .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
  }
}
