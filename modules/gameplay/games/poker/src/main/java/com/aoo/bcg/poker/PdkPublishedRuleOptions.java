package com.aoo.bcg.poker;

import com.aoo.bcg.gamespi.RoomBaseScoreValue;
import java.math.BigDecimal;
import java.util.OptionalInt;
import java.util.Locale;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.ArrayList;
import java.util.List;
import java.util.Map.Entry;

/**
 * Converts a Hall-validated immutable rule map into the common PDK policy model.
 * Display labels never enter this boundary; only versioned field keys and values are accepted.
 */
public final class PdkPublishedRuleOptions {
    private record HistoricalFieldAlias(int gameId, String playVersion, String canonicalKey) {}
    private static final Map<String,HistoricalFieldAlias> HISTORICAL_FIELD_KEY_ALIASES = Map.of(
            "rule_mn201_0001", new HistoricalFieldAlias(2004,"mianning2004-v1.0.0","rule_mianning2004_0001"),
            "rule_ay201_0001", new HistoricalFieldAlias(2005,"anyue2005-v1.0.0","rule_anyue2005_0001"),
            "rule_pz201_0001", new HistoricalFieldAlias(2006,"panzhihua2006-v1.0.0","rule_panzhihua2006_0001"));

    /**
     * Proof that a caller is deliberately migrating one declared historical field alias.
     * The record is intentionally bound to the exact alias and current identity tuple; a
     * bare game id/play version on the ordinary room-create path is not migration authority.
     */
    public record IdentityMigration(String historicalAlias, int gameId, String playVersion) {
        public IdentityMigration {
            if (historicalAlias == null || historicalAlias.isBlank())
                throw new IllegalArgumentException("historical alias is required");
            if (playVersion == null || playVersion.isBlank())
                throw new IllegalArgumentException("historical alias play version is required");
            HistoricalFieldAlias expected = HISTORICAL_FIELD_KEY_ALIASES.get(historicalAlias);
            if (expected == null)
                throw new IllegalArgumentException("historical room rule alias is not declared: "
                        + historicalAlias);
            if (expected.gameId() != gameId || !expected.playVersion().equals(playVersion))
                throw new IllegalArgumentException(
                        "historical room rule alias does not match the pinned migration identity: "
                                + historicalAlias);
        }
    }
    private static final String SMALL_SETTLEMENT_POPUP_OPTION = "option_0001";
    private static final Set<String> PRESENTATION_ONLY_PLAY_RULE_OPTIONS = Set.of(
            SMALL_SETTLEMENT_POPUP_OPTION);
    static final int DEFAULT_HOSTING_THRESHOLD = 5;
    private PdkPublishedRuleOptions() { }

    /** Only a Hall-locked, internally consistent tuple opts ordinary PDK into hundredths. */
    static OptionalInt publishedMinorBaseScore(Map<?,?> rules) {
        if (!rules.containsKey("baseScoreDisplay") && !rules.containsKey("scoreScale")) return OptionalInt.empty();
        int minor = RoomBaseScoreValue.minorUnits(rules.get("baseScoreDisplay"));
        if (!exactInteger(rules.get("baseScore"), minor)
                || !exactInteger(rules.get("scoreScale"), RoomBaseScoreValue.SCALE))
            throw new IllegalArgumentException("PDK display base score does not match the locked score units");
        return OptionalInt.of(minor);
    }

    private static boolean exactInteger(Object value, int expected) {
        if (!(value instanceof Number number)) return false;
        try { return new BigDecimal(number.toString()).intValueExact() == expected; }
        catch (ArithmeticException | NumberFormatException invalid) { return false; }
    }

    static Map<String,Object> snapshot(PaoDeKuaiFamily family) {
        Map<String,Object> locked = snapshotValues(family.rules().config(), family.profile());
        locked.put("allowPassByRoomRule", family.allowPassByRoomRule());
        if (!family.hasPublishedHundredthsBase()) return Map.copyOf(locked);
        locked.put("baseScoreDisplay", RoomBaseScoreValue.decimal(family.rules().config().advancedRules().baseScore()));
        locked.put("scoreScale", RoomBaseScoreValue.SCALE);
        return Map.copyOf(locked);
    }

    /** Resolves mutually exclusive, stable public rule keys into the shared attachment model. */
    static PaoDeKuaiConfig.AttachmentMode tripleAttachmentMode(
            Collection<String> selectedPlayRules) {
        return tripleAttachmentMode(selectedPlayRules, 1);
    }

    static PaoDeKuaiConfig.AttachmentMode tripleAttachmentMode(
            Collection<String> selectedPlayRules, int workbookOne) {
        int selected = (selectedPlayRules.contains("triple_with_one") ? 1 : 0)
                + (selectedPlayRules.contains("triple_with_one_or_pair") ? 1 : 0)
                + (selectedPlayRules.contains("triple_with_pair") ? 1 : 0);
        if (selected > 1)
            throw new IllegalArgumentException("conflicting triple attachment rules");
        if (selectedPlayRules.contains("triple_with_one_or_pair"))
            return tripleAttachmentFrom5200(0);
        if (selectedPlayRules.contains("triple_with_one"))
            return tripleAttachmentFrom5200(workbookOne);
        if (selectedPlayRules.contains("triple_with_pair"))
            return tripleAttachmentFrom5200(2);
        return tripleAttachmentFrom5200(null);
    }

    /** 5200 group 3300 / type 153; the workbook spelling is not runtime policy. */
    static PaoDeKuaiConfig.AttachmentMode tripleAttachmentFrom5200(Integer value) {
        if (value == null) return PaoDeKuaiConfig.AttachmentMode.DISABLED;
        return switch (value) {
            case 0 -> PaoDeKuaiConfig.AttachmentMode.SINGLE_OR_PAIR;
            case 1 -> PaoDeKuaiConfig.AttachmentMode.SINGLES;
            case 2 -> PaoDeKuaiConfig.AttachmentMode.PAIRS;
            default -> throw new IllegalArgumentException("invalid 5200 triple attachment mode");
        };
    }

    /** 5200 group 4000: 1 is rule 52004002 (two cards, not two pairs). */
    static PaoDeKuaiConfig.AttachmentMode fourAttachmentFrom5200(Integer value) {
        if (value == null) return PaoDeKuaiConfig.AttachmentMode.DISABLED;
        return switch (value) {
            case 0 -> PaoDeKuaiConfig.AttachmentMode.EITHER;
            case 1 -> PaoDeKuaiConfig.AttachmentMode.SINGLES;
            case 2 -> PaoDeKuaiConfig.AttachmentMode.PAIRS;
            default -> throw new IllegalArgumentException("invalid 5200 four attachment mode");
        };
    }

    /** Resolves the independently published four-with-two-cards and four-with-two-pairs rules. */
    static PaoDeKuaiConfig.AttachmentMode fourAttachmentMode(
            Collection<String> selectedPlayRules) {
        if (selectedPlayRules.contains("four_with_two_or_pairs")) {
            if (selectedPlayRules.contains("four_with_two")
                    || selectedPlayRules.contains("four_with_two_pairs"))
                throw new IllegalArgumentException("conflicting four attachment rules");
            return fourAttachmentFrom5200(0);
        }
        boolean singles = selectedPlayRules.contains("four_with_two");
        boolean pairs = selectedPlayRules.contains("four_with_two_pairs");
        if (singles && pairs) return fourAttachmentFrom5200(0);
        if (singles) return fourAttachmentFrom5200(1);
        if (pairs) return fourAttachmentFrom5200(2);
        return fourAttachmentFrom5200(null);
    }

    public static PaoDeKuaiConfig apply(Map<String,Object> rules, PaoDeKuaiConfig base) {
        Objects.requireNonNull(rules);
        Objects.requireNonNull(base);
        rules = normalizeAuthoritativeRoomFields(rules);
        int straight = integer(rules, "minimumStraightLength", base.minimumStraightLength());
        int pairs = integer(rules, "minimumPairRunLength", base.minimumPairRunLength());
        PaoDeKuaiConfig.AttachmentMode triple = attachment(rules, "tripleAttachmentMode",
                base.tripleAttachmentMode());
        PaoDeKuaiConfig.AttachmentMode airplane = attachment(rules, "airplaneAttachmentMode",
                base.airplaneAttachmentMode());
        PaoDeKuaiConfig.AttachmentMode four = attachment(rules, "fourAttachmentMode",
                base.fourAttachmentMode());
        PaoDeKuaiConfig.PlayTiming tripleTiming = timing(rules, "tripleWithoutAttachmentTiming",
                base.tripleWithoutAttachmentTiming());
        PaoDeKuaiConfig.PlayTiming airplaneTiming = timing(rules,
                "airplaneWithoutAttachmentTiming", base.airplaneWithoutAttachmentTiming());
        Integer requiredFirstCard = nullableInteger(rules, "requiredFirstCard",
                base.requiredFirstCard());
        Set<Integer> specialBombRanks = integers(rules, "specialTripleBombRanks",
                base.specialTripleBombRanks());
        Integer compatibilityBombRank = specialBombRanks.size() == 1
                ? specialBombRanks.iterator().next() : null;
        return new PaoDeKuaiConfig(straight, allowsPairs(triple),
                four != PaoDeKuaiConfig.AttachmentMode.DISABLED,
                bool(rules, "allowFourWithThree", base.allowFourWithThree()),
                requiredFirstCard, bool(rules, "forceHighestSingleAgainstReportedSingle",
                        base.forceHighestSingleAgainstReportedSingle()),
                compatibilityBombRank, bool(rules, "allowSpecialTripleBombWithOne",
                        base.allowSpecialTripleBombWithOne()),
                bool(rules, "allowFourBombWithOne", base.allowFourBombWithOne()),
                base.standardBombTier(), base.specialBombTier(), base.fourBombWithOneTier(),
                bool(rules, "allowTerminalAttachmentShortage",
                        base.allowTerminalAttachmentShortage()), pairs, triple,
                airplane, four, tripleTiming, airplaneTiming,
                bool(rules, "allowAirplaneWithTwo", base.allowAirplaneWithTwo()),
                bool(rules, "compareTripleAttachments", base.compareTripleAttachments()),
                bool(rules, "forceHighestPairAgainstReportedPair",
                        base.forceHighestPairAgainstReportedPair()),
                bool(rules, "allowSingle", base.allowSingle()),
                bool(rules, "allowPair", base.allowPair()),
                integer(rules, "cardsPerPlayer", base.cardsPerPlayer()),
                bool(rules, "allowConsecutiveBomb", base.allowConsecutiveBomb()),
                specialBombRanks,
                enumeration(rules, "playedCardVisibility", base.playedCardVisibility(),
                        PaoDeKuaiConfig.PlayedCardVisibility.class),
                advanced(rules, base.advancedRules()),
                bool(rules, "allowTerminalAirplaneFewerWings", base.allowTerminalAirplaneFewerWings()));
    }

    /**
     * Expands compact Hall fields and removes schema-generated presentation values before
     * regional validation consumes a room payload. Rule capabilities retain their published
     * stable values throughout.
     */
    public static Map<String,Object> normalizePublishedRoomFields(Map<String,Object> source) {
        return normalizeRoomFields(source, true, null);
    }

    /**
     * Current room creation may carry the identity tuple for validation, but that tuple is
     * not compatibility authority. Historical aliases require an explicit
     * {@link IdentityMigration} entry.
     */
    public static Map<String,Object> normalizePublishedRoomFields(
            Map<String,Object> source, int gameId, String playVersion) {
        return normalizePublishedRoomFields(source);
    }

    /** Normalizes one explicitly authorized historical field migration. */
    public static Map<String,Object> normalizeHistoricalRoomFields(
            Map<String,Object> source, IdentityMigration migration) {
        Objects.requireNonNull(migration);
        return normalizeRoomFields(source, true, migration);
    }

    private static Map<String,Object> normalizeAuthoritativeRoomFields(
            Map<String,Object> source) {
        // An authoritative room payload that includes the current play
        // selection is a complete replacement. Do not let a base/published
        // snapshot keep an old required-first-card rule after the checkbox is
        // removed. Legacy payloads that omit both selectors still preserve
        // their already-normalized value for compatibility.
        return normalizeRoomFields(source,
                source.containsKey("playRule") || source.containsKey("firstPlayRule"), null);
    }

    private static Map<String,Object> normalizeRoomFields(
            Map<String,Object> source, boolean clearUncheckedRequiredFirstCard,
            IdentityMigration migration) {
        Map<String,Object> rules = new LinkedHashMap<>(source);
        normalizeHistoricalFieldKeys(rules, migration);
        normalizeSettlementPresentation(rules, rules);
        normalizePresentationOnlyPlayOptions(rules);
        if (source.containsKey("bombScore") && !source.containsKey("bombFixedPoints")) {
            rules.put("bombScoreMode", PdkAdvancedRules.BombMode.FIXED_POINTS.name());
            rules.put("bombFixedPoints", source.get("bombScore"));
        }
        if (source.containsKey("firstPlayRule")) {
            if ("spade_three_first".equals(String.valueOf(source.get("firstPlayRule"))))
                rules.put("bankerSelectionCard", 103);
            else if ("winner_first".equals(String.valueOf(source.get("firstPlayRule")))) {
                rules.remove("bankerSelectionCard");
                rules.remove("requiredFirstCard");
                rules.remove("requiredFirstCardRounds");
            } else if (!source.containsKey("requiredFirstCard")) {
                // Region adapters may deliberately replace the generic first-play
                // selector with a different required card (for example the 5 of
                // spades in Anyue/Panzhihua). Do not erase that authoritative
                // value merely because the workbook selector uses a region-specific
                // protocol value that this generic normalizer does not interpret.
                rules.remove("bankerSelectionCard");
                rules.remove("requiredFirstCard");
                rules.remove("requiredFirstCardRounds");
            }
        }
        if (source.containsKey("playRule")) {
            Set<String> selected = strings(source.get("playRule"));
            boolean anytime = selected.contains("three_no_attachment");
            rules.putIfAbsent("tripleWithoutAttachmentTiming", (anytime
                    ? PaoDeKuaiConfig.PlayTiming.ANYTIME
                    : PaoDeKuaiConfig.PlayTiming.FINAL_ONLY).name());
            rules.putIfAbsent("airplaneWithoutAttachmentTiming", (anytime
                    ? PaoDeKuaiConfig.PlayTiming.ANYTIME
                    : PaoDeKuaiConfig.PlayTiming.FINAL_ONLY).name());
            rules.putIfAbsent("fourAttachmentMode", fourAttachmentMode(selected).name());
            // playRule is the authoritative room-opening selection. This field is derived
            // from that selection, so a stale value from a base/published snapshot must not
            // override the rule chosen for the current room.
            rules.put("specialTripleBombRanks",
                    selected.contains("triple_ace_bomb") ? List.of(14) : List.of());
            // playRule is authoritative for this checkbox just as it is for the
            // triple-A bomb. Clear stale published/base fields when the option is
            // unchecked so an older room template cannot silently keep forcing
            // spade three after the user removes the selection.
            if (selected.contains("require_spade_three")) {
                rules.put("requiredFirstCard", 103);
                rules.put("requiredFirstCardRounds", 1);
            } else if (clearUncheckedRequiredFirstCard
                    && !isAuthoritativeRequiredLead(source)) {
                rules.remove("requiredFirstCard");
                rules.remove("requiredFirstCardRounds");
            }
            rules.putIfAbsent("directWinPatterns", selected.contains("four_threes_direct_win")
                    ? List.of(List.of(103, 203, 303, 403)) : List.of());
            rules.putIfAbsent("compareTripleAttachments",
                    selected.contains("compare_attachments"));
        }
        if (source.containsKey("attachmentComparison"))
            rules.put("compareTripleAttachments",
                    "compare".equals(String.valueOf(source.get("attachmentComparison"))));
        if (source.containsKey("roomRestriction")) {
            Set<String> selected = strings(source.get("roomRestriction"));
            rules.putIfAbsent("uniqueIpRequired", selected.contains("ip_limit"));
            rules.putIfAbsent("gpsAdmissionRequired", selected.contains("gps_limit"));
            if (selected.contains("timeout_auto_play")) {
                int configuredThreshold = integer(rules, "hostingMissThreshold", DEFAULT_HOSTING_THRESHOLD);
                rules.put("hostingMissThreshold", configuredThreshold > 0 ? configuredThreshold : DEFAULT_HOSTING_THRESHOLD);
            } else {
                rules.put("hostingMissThreshold", -1);
            }
            rules.putIfAbsent("distanceWarningEnabled", selected.contains("distance_warning"));
            rules.putIfAbsent("interactionEnabled", !selected.contains("interaction_forbidden"));
            rules.putIfAbsent("textChatEnabled", !selected.contains("chat_muted"));
        }
        if (source.get("_timeoutTrusteeV1") instanceof Number setting) {
            rules.put("hostingMissThreshold", setting.intValue());
        }
        return Map.copyOf(rules);
    }

    private static boolean isAuthoritativeRequiredLead(Map<String,Object> source) {
        return source.containsKey("requiredFirstCard")
                && PokerRuleProfile.FirstLead.REQUIRED_CARD_HOLDER.name().equals(
                        String.valueOf(source.get("firstLead")));
    }

    private static void normalizeHistoricalFieldKeys(
            Map<String,Object> rules, IdentityMigration migration) {
        rejectUndeclaredHistoricalAliases(rules);
        for (Entry<String,HistoricalFieldAlias> alias : HISTORICAL_FIELD_KEY_ALIASES.entrySet()) {
            if (!rules.containsKey(alias.getKey())) continue;
            HistoricalFieldAlias identity = alias.getValue();
            if (migration == null)
                throw new IllegalArgumentException(
                        "historical room rule alias requires explicit IdentityMigration: "
                                + alias.getKey());
            if (!migration.historicalAlias().equals(alias.getKey())
                    || migration.gameId() != identity.gameId()
                    || !identity.playVersion().equals(migration.playVersion()))
                throw new IllegalArgumentException(
                        "historical room rule alias does not match the pinned migration identity: "
                                + alias.getKey());
            Object oldValue = rules.remove(alias.getKey());
            if (rules.containsKey(identity.canonicalKey()) && !Objects.equals(rules.get(identity.canonicalKey()), oldValue))
                throw new IllegalArgumentException("conflicting historical and canonical room rule field: " + identity.canonicalKey());
            rules.putIfAbsent(identity.canonicalKey(), oldValue);
        }
    }

    private static final java.util.regex.Pattern HISTORICAL_KEY =
            java.util.regex.Pattern.compile("rule_[a-z0-9]+201_[0-9]+");

    private static void rejectUndeclaredHistoricalAliases(Map<String,Object> rules) {
        for (String key : rules.keySet()) {
            if (key == null) continue;
            String normalized = key.toLowerCase(Locale.ROOT);
            if (!normalized.startsWith("rule_") || !HISTORICAL_KEY.matcher(normalized).matches()) continue;
            if (!HISTORICAL_FIELD_KEY_ALIASES.containsKey(key))
                throw new IllegalArgumentException("historical room rule alias is not declared: " + key);
        }
    }

    private static void normalizePresentationOnlyPlayOptions(Map<String,Object> rules) {
        if (!rules.containsKey("playRule")) return;
        LinkedHashSet<String> selected = new LinkedHashSet<>(strings(rules.get("playRule")));
        selected.removeAll(PRESENTATION_ONLY_PLAY_RULE_OPTIONS);
        rules.put("playRule", List.copyOf(selected));
    }

    /**
     * The workbook's one-option checkbox is the source of truth for small-settlement
     * presentation.  The Hall keeps its generated field ids so the mapping lives once at
     * the immutable PDK boundary; downstream rules only receive the stable enum contract.
     */
    private static void normalizeSettlementPresentation(
            Map<String,Object> source, Map<String,Object> rules) {
        if (source.containsKey("settlementPresentation")) return;
        for (String field : PdkBusinessCodes.SMALL_SETTLEMENT_FIELDS)
            if (source.containsKey(field)) {
                rules.put(
                        "settlementPresentation",
                        strings(source.get(field)).contains(SMALL_SETTLEMENT_POPUP_OPTION)
                                ? PdkAdvancedRules.SettlementPresentation.POPUP.name()
                                : PdkAdvancedRules.SettlementPresentation.FLOATING.name());
                return;
            }
    }

    private static Set<String> strings(Object raw) {
        LinkedHashSet<String> values = new LinkedHashSet<>();
        if (raw instanceof Collection<?> collection)
            collection.forEach(value -> values.add(String.valueOf(value)));
        else if (raw != null) values.add(String.valueOf(raw));
        return Collections.unmodifiableSet(values);
    }

    public static Map<String,Object> snapshot(PaoDeKuaiConfig config) {
        return Map.copyOf(snapshotValues(config));
    }

    private static Map<String,Object> snapshotValues(PaoDeKuaiConfig config) {
        Map<String,Object> values = new LinkedHashMap<>(128);
        values.put("minimumStraightLength", config.minimumStraightLength());
        values.put("minimumPairRunLength", config.minimumPairRunLength());
        values.put("tripleAttachmentMode", config.tripleAttachmentMode().name());
        values.put("airplaneAttachmentMode", config.airplaneAttachmentMode().name());
        values.put("fourAttachmentMode", config.fourAttachmentMode().name());
        values.put("tripleWithoutAttachmentTiming", config.tripleWithoutAttachmentTiming().name());
        values.put("airplaneWithoutAttachmentTiming", config.airplaneWithoutAttachmentTiming().name());
        values.put("allowAirplaneWithTwo", config.allowAirplaneWithTwo());
        values.put("compareTripleAttachments", config.compareTripleAttachments());
        values.put("forceHighestPairAgainstReportedPair",
                config.forceHighestPairAgainstReportedPair());
        values.put("forceHighestSingleAgainstReportedSingle",
                config.forceHighestSingleAgainstReportedSingle());
        if (config.requiredFirstCard() != null)
            values.put("requiredFirstCard", config.requiredFirstCard());
        values.put("allowFourWithThree", config.allowFourWithThree());
        values.put("allowSpecialTripleBombWithOne", config.allowSpecialTripleBombWithOne());
        values.put("allowFourBombWithOne", config.allowFourBombWithOne());
        values.put("allowTerminalAttachmentShortage", config.allowTerminalAttachmentShortage());
        if (config.allowTerminalAirplaneFewerWings()) values.put("allowTerminalAirplaneFewerWings", true);
        values.put("allowSingle", config.allowSingle());
        values.put("allowPair", config.allowPair());
        values.put("cardsPerPlayer", config.cardsPerPlayer());
        values.put("allowConsecutiveBomb", config.allowConsecutiveBomb());
        values.put("specialTripleBombRanks", config.specialTripleBombRanks().stream().sorted().toList());
        values.put("playedCardVisibility", config.playedCardVisibility().name());
        snapshotAdvanced(values, config.advancedRules());
        return values;
    }

    public static PokerRuleProfile profile(String playVersion, Map<String,Object> rules,
            PaoDeKuaiConfig config, PokerRuleProfile base) {
        Object rawDeck = rules.get("deckCards");
        List<Integer> deck = base.deck();
        if (rawDeck != null) {
            if (!(rawDeck instanceof Collection<?> values))
                throw new IllegalArgumentException("deckCards must be an array");
            ArrayList<Integer> parsed = new ArrayList<>();
            for (Object value : values) {
                if (!(value instanceof Number number))
                    throw new IllegalArgumentException("deckCards must contain numbers");
                parsed.add(number.intValue());
            }
            deck = List.copyOf(parsed);
        }
        Integer requiredFirstCard = config.requiredFirstCard() != null
                && deck.contains(config.requiredFirstCard()) ? config.requiredFirstCard() : null;
        PokerRuleProfile.FirstLead firstLead = rules.containsKey("firstLead")
                ? enumeration(rules, "firstLead", base.firstLead(),
                        PokerRuleProfile.FirstLead.class)
                : requiredFirstCard == null ? base.firstLead()
                        : PokerRuleProfile.FirstLead.REQUIRED_CARD_HOLDER;
        if (firstLead == PokerRuleProfile.FirstLead.REQUIRED_CARD_HOLDER
                && requiredFirstCard == null)
            throw new IllegalArgumentException("required lead card missing");
        return new PokerRuleProfile(playVersion, deck.size(), base.minimumPlayers(),
                base.maximumPlayers(), firstLead, requiredFirstCard,
                config.minimumStraightLength(), config.minimumPairRunLength(),
                base.allowTwoInRuns(), base.allowJokersInRuns(),
                bool(rules, "mustBeatWhenPossible", base.mustBeatWhenPossible()),
                config.forceHighestSingleAgainstReportedSingle(), base.bombUnit(),
                base.multiplierCap(), base.minimumPlaneLength(), base.maximumHandSize(), deck);
    }

    public static Map<String,Object> snapshot(PaoDeKuaiConfig config, PokerRuleProfile profile) {
        return Map.copyOf(snapshotValues(config, profile));
    }

    private static Map<String,Object> snapshotValues(PaoDeKuaiConfig config, PokerRuleProfile profile) {
        Map<String,Object> values = snapshotValues(config);
        values.put("deckCards", profile.deck());
        values.put("mustBeatWhenPossible", profile.mustBeatWhenPossible());
        values.put("allowTwoInRuns", profile.allowTwoInRuns());
        values.put("allowJokersInRuns", profile.allowJokersInRuns());
        values.put("firstLead", profile.firstLead().name());
        return values;
    }

    public static Map<String,Object> snapshot(PaoDeKuaiConfig config, PokerRuleProfile profile,
            boolean allowPassByRoomRule) {
        Map<String,Object> values = snapshotValues(config, profile);
        values.put("allowPassByRoomRule", allowPassByRoomRule);
        return Map.copyOf(values);
    }

    /**
     * Converts a legacy key only after the old record-based hash can be recomputed from the
     * persisted profile/config semantics. Unknown or semantically different keys stay rejected.
     */
    public static Map<String,Object> migrateVerifiedLegacySnapshotIdentity(
            Map<String,Object> state, PaoDeKuaiFamily family) {
        Objects.requireNonNull(state);
        Objects.requireNonNull(family);
        String persisted = String.valueOf(state.get("ruleSnapshotKey"));
        if (family.ruleSnapshotKey().equals(persisted)) return state;
        if (!family.profile().version().equals(String.valueOf(state.get("ruleVersion")))
                || !family.matchesLegacyRuleSnapshotKey(persisted))
            return state;
        Map<String,Object> migrated = new LinkedHashMap<>(state);
        migrated.put("ruleSnapshotKey", family.ruleSnapshotKey());
        return Map.copyOf(migrated);
    }

    private static boolean allowsPairs(PaoDeKuaiConfig.AttachmentMode mode) {
        return mode.allowsPairs();
    }

    private static PdkAdvancedRules advanced(Map<String,Object> rules,
            PdkAdvancedRules base) {
        PdkAdvancedRules.ScoreRule spring = scoreRule(rules, "spring", base.spring());
        PdkAdvancedRules.ScoreRule reverse = scoreRule(rules, "reverseSpring",
                base.reverseSpring());
        PdkAdvancedRules.BombMode bombMode = enumeration(rules, "bombScoreMode",
                base.bombScore().mode(), PdkAdvancedRules.BombMode.class);
        int bombCap = integer(rules, "bombScoreCap", base.bombScore().cap());
        int bombPoints = integer(rules, "bombFixedPoints", base.bombScore().points());
        if (bombMode == PdkAdvancedRules.BombMode.MULTIPLIER && bombCap == 0)
            bombCap = 1;
        if (bombMode == PdkAdvancedRules.BombMode.FIXED_POINTS && bombPoints == 0)
            throw new IllegalArgumentException("bombFixedPoints required for fixed bomb scoring");

        PdkAdvancedRules.DealerRule dealer = new PdkAdvancedRules.DealerRule(
                bool(rules, "competeDealerEnabled", base.dealerRule().enabled()),
                bool(rules, "competeDealerStartAfterBanker",
                        base.dealerRule().startAfterBanker()),
                bool(rules, "bankerCannotCompeteAfterAllPass",
                        base.dealerRule().bankerCannotCompeteAfterAllPass()),
                bool(rules, "skipCompeteDealerFirstRound",
                        base.dealerRule().skipFirstRound()),
                bool(rules, "competeDealerMustSpringToWin",
                        base.dealerRule().mustSpringToWin()));
        return new PdkAdvancedRules(
                integer(rules, "baseScore", base.baseScore()),
                integer(rules, "requiredFirstCardRounds", base.requiredFirstCardRounds()),
                nullableInteger(rules, "bankerSelectionCard", base.bankerSelectionCard()),
                bool(rules, "selectBankerEveryRound", base.selectBankerEveryRound()),
                spring, reverse, handScoreTable(rules, base.handScoreTable()),
                new PdkAdvancedRules.BombScore(bombMode, bombCap, bombPoints), dealer,
                enumerations(rules, "initialHandPatterns", base.initialPatterns(),
                        PdkAdvancedRules.InitialPattern.class),
                integers(rules, "fourOfKindPatternRanks", base.fourOfKindPatternRanks()),
                integer(rules, "initialHandPatternLimit", base.initialPatternLimit()),
                integer(rules, "initialHandPatternScoreUnit",
                        base.initialPatternScoreUnit()),
                integer(rules, "jinHuaScoreUnit", base.jinHuaScoreUnit()),
                cardPatterns(rules, "directWinPatterns", base.directWinPatterns()),
                integer(rules, "operationTimeoutSeconds", base.operationTimeoutSeconds()),
                integer(rules, "hostingMissThreshold", base.hostingMissThreshold()),
                governance(rules, base.governance()));
    }

    private static PdkAdvancedRules.RoomGovernance governance(Map<String,Object> rules,
            PdkAdvancedRules.RoomGovernance base) {
        return new PdkAdvancedRules.RoomGovernance(
                enumeration(rules, "payerMode", base.payerMode(),
                        PdkAdvancedRules.PayerMode.class),
                integer(rules, "offlineDissolveSeconds", base.offlineDissolveSeconds()),
                bool(rules, "autoReady", base.autoReady()),
                integer(rules, "declaredRoundTimeoutSeconds",
                        base.declaredRoundTimeoutSeconds()),
                bool(rules, "gpsAdmissionRequired", base.gpsAdmissionRequired()),
                integer(rules, "gpsMinimumDistanceMeters",
                        base.gpsMinimumDistanceMeters()),
                bool(rules, "uniqueIpRequired", base.uniqueIpRequired()),
                bool(rules, "textChatEnabled", base.textChatEnabled()),
                enumeration(rules, "settlementPresentation", base.settlementPresentation(),
                        PdkAdvancedRules.SettlementPresentation.class),
                enumeration(rules, "entryMode", base.entryMode(),
                        PdkAdvancedRules.EntryMode.class),
                new ArrayList<>(integers(rules, "carryInMultipliers",
                        new LinkedHashSet<>(base.carryInMultipliers()))),
                bool(rules, "distanceWarningEnabled", base.distanceWarningEnabled()),
                bool(rules, "interactionEnabled", base.interactionEnabled()));
    }

    private static PdkAdvancedRules.ScoreRule scoreRule(Map<String,Object> rules,
            String prefix, PdkAdvancedRules.ScoreRule base) {
        PdkAdvancedRules.ScoreMode mode = enumeration(rules, prefix + "Mode", base.mode(),
                PdkAdvancedRules.ScoreMode.class);
        int value = integer(rules, prefix + "Value", base.value());
        if (mode == PdkAdvancedRules.ScoreMode.DISABLED) value = 0;
        return new PdkAdvancedRules.ScoreRule(mode, value,
                integer(rules, prefix + "MaxPlayedCards", base.maxPlayedCards()),
                bool(rules, prefix + "AppliesToAllLosers", base.appliesToAllLosers()));
    }

    private static List<PdkAdvancedRules.HandScoreBand> handScoreTable(
            Map<String,Object> rules, List<PdkAdvancedRules.HandScoreBand> fallback) {
        Object raw = rules.get("handScoreTable");
        if (raw == null) return fallback;
        if (!(raw instanceof Collection<?> values) || values.size() % 2 != 0)
            throw new IllegalArgumentException("handScoreTable must contain threshold/score pairs");
        ArrayList<Integer> flat = new ArrayList<>();
        for (Object value : values) {
            if (!(value instanceof Number number))
                throw new IllegalArgumentException("handScoreTable must contain numbers");
            flat.add(number.intValue());
        }
        ArrayList<PdkAdvancedRules.HandScoreBand> bands = new ArrayList<>();
        for (int index = 0; index < flat.size(); index += 2)
            bands.add(new PdkAdvancedRules.HandScoreBand(flat.get(index), flat.get(index + 1)));
        return List.copyOf(bands);
    }

    private static List<Set<Integer>> cardPatterns(Map<String,Object> rules, String key,
            List<Set<Integer>> fallback) {
        Object raw = rules.get(key);
        if (raw == null) return fallback;
        if (!(raw instanceof Collection<?> patterns))
            throw new IllegalArgumentException(key + " must be an array of arrays");
        ArrayList<Set<Integer>> result = new ArrayList<>();
        for (Object pattern : patterns) {
            if (!(pattern instanceof Collection<?> cards))
                throw new IllegalArgumentException(key + " must be an array of arrays");
            LinkedHashSet<Integer> parsed = new LinkedHashSet<>();
            for (Object card : cards) {
                if (!(card instanceof Number number))
                    throw new IllegalArgumentException(key + " must contain numeric cards");
                if (!parsed.add(number.intValue()))
                    throw new IllegalArgumentException(key + " contains duplicate cards");
            }
            result.add(Set.copyOf(parsed));
        }
        return List.copyOf(result);
    }

    private static <T extends Enum<T>> Set<T> enumerations(Map<String,Object> rules, String key,
            Set<T> fallback, Class<T> type) {
        Object raw = rules.get(key);
        if (raw == null) return fallback;
        if (!(raw instanceof Collection<?> values))
            throw new IllegalArgumentException(key + " must be an array");
        LinkedHashSet<T> result = new LinkedHashSet<>();
        for (Object value : values) {
            T parsed;
            try {
                parsed = Enum.valueOf(type, String.valueOf(value).trim()
                        .toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException badValue) {
                throw new IllegalArgumentException("invalid " + key, badValue);
            }
            if (!result.add(parsed)) throw new IllegalArgumentException(key + " has duplicates");
        }
        return Set.copyOf(result);
    }

    private static void snapshotAdvanced(Map<String,Object> values, PdkAdvancedRules advanced) {
        values.put("baseScore", advanced.baseScore());
        values.put("requiredFirstCardRounds", advanced.requiredFirstCardRounds());
        if (advanced.bankerSelectionCard() != null)
            values.put("bankerSelectionCard", advanced.bankerSelectionCard());
        values.put("selectBankerEveryRound", advanced.selectBankerEveryRound());
        snapshotScore(values, "spring", advanced.spring());
        snapshotScore(values, "reverseSpring", advanced.reverseSpring());
        ArrayList<Integer> table = new ArrayList<>();
        advanced.handScoreTable().forEach(band -> {
            table.add(band.minimumCards());
            table.add(band.score());
        });
        values.put("handScoreTable", List.copyOf(table));
        values.put("bombScoreMode", advanced.bombScore().mode().name());
        values.put("bombScoreCap", advanced.bombScore().cap());
        values.put("bombFixedPoints", advanced.bombScore().points());
        values.put("competeDealerEnabled", advanced.dealerRule().enabled());
        values.put("competeDealerStartAfterBanker", advanced.dealerRule().startAfterBanker());
        values.put("bankerCannotCompeteAfterAllPass",
                advanced.dealerRule().bankerCannotCompeteAfterAllPass());
        values.put("skipCompeteDealerFirstRound", advanced.dealerRule().skipFirstRound());
        values.put("competeDealerMustSpringToWin", advanced.dealerRule().mustSpringToWin());
        values.put("initialHandPatterns", advanced.initialPatterns().stream()
                .map(Enum::name).sorted().toList());
        values.put("fourOfKindPatternRanks", advanced.fourOfKindPatternRanks().stream()
                .sorted().toList());
        values.put("initialHandPatternLimit", advanced.initialPatternLimit());
        values.put("initialHandPatternScoreUnit", advanced.initialPatternScoreUnit());
        values.put("jinHuaScoreUnit", advanced.jinHuaScoreUnit());
        values.put("directWinPatterns", advanced.directWinPatterns().stream()
                .map(pattern -> pattern.stream().sorted().toList()).toList());
        values.put("operationTimeoutSeconds", advanced.operationTimeoutSeconds());
        values.put("hostingMissThreshold", advanced.hostingMissThreshold());
        PdkAdvancedRules.RoomGovernance governance = advanced.governance();
        values.put("payerMode", governance.payerMode().name());
        values.put("offlineDissolveSeconds", governance.offlineDissolveSeconds());
        values.put("autoReady", governance.autoReady());
        values.put("declaredRoundTimeoutSeconds", governance.declaredRoundTimeoutSeconds());
        values.put("gpsAdmissionRequired", governance.gpsAdmissionRequired());
        values.put("gpsMinimumDistanceMeters", governance.gpsMinimumDistanceMeters());
        values.put("uniqueIpRequired", governance.uniqueIpRequired());
        values.put("textChatEnabled", governance.textChatEnabled());
        values.put("settlementPresentation", governance.settlementPresentation().name());
        values.put("entryMode", governance.entryMode().name());
        values.put("carryInMultipliers", governance.carryInMultipliers());
        values.put("distanceWarningEnabled", governance.distanceWarningEnabled());
        values.put("interactionEnabled", governance.interactionEnabled());
    }

    private static void snapshotScore(Map<String,Object> values, String prefix,
            PdkAdvancedRules.ScoreRule score) {
        values.put(prefix + "Mode", score.mode().name());
        values.put(prefix + "Value", score.value());
        values.put(prefix + "MaxPlayedCards", score.maxPlayedCards());
        values.put(prefix + "AppliesToAllLosers", score.appliesToAllLosers());
    }

    private static int integer(Map<String,Object> rules, String key, int fallback) {
        Object value = rules.get(key);
        if (value == null) return fallback;
        if (!(value instanceof Number number))
            throw new IllegalArgumentException(key + " must be numeric");
        return number.intValue();
    }

    private static Integer nullableInteger(Map<String,Object> rules, String key,
            Integer fallback) {
        if (!rules.containsKey(key)) return fallback;
        Object value = rules.get(key);
        if (value == null) return null;
        if (!(value instanceof Number number))
            throw new IllegalArgumentException(key + " must be numeric or null");
        return number.intValue();
    }

    private static boolean bool(Map<String,Object> rules, String key, boolean fallback) {
        Object value = rules.get(key);
        if (value == null) return fallback;
        if (!(value instanceof Boolean result))
            throw new IllegalArgumentException(key + " must be boolean");
        return result;
    }

    private static Set<Integer> integers(Map<String,Object> rules, String key, Set<Integer> fallback) {
        Object value = rules.get(key);
        if (value == null) return fallback;
        if (!(value instanceof Collection<?> values))
            throw new IllegalArgumentException(key + " must be an array");
        LinkedHashSet<Integer> result = new LinkedHashSet<>();
        for (Object item : values) {
            if (!(item instanceof Number number))
                throw new IllegalArgumentException(key + " must contain numbers");
            if (!result.add(number.intValue()))
                throw new IllegalArgumentException(key + " contains duplicate values");
        }
        return Set.copyOf(result);
    }

    private static PaoDeKuaiConfig.AttachmentMode attachment(Map<String,Object> rules,
            String key, PaoDeKuaiConfig.AttachmentMode fallback) {
        return enumeration(rules, key, fallback, PaoDeKuaiConfig.AttachmentMode.class);
    }

    private static PaoDeKuaiConfig.PlayTiming timing(Map<String,Object> rules, String key,
            PaoDeKuaiConfig.PlayTiming fallback) {
        return enumeration(rules, key, fallback, PaoDeKuaiConfig.PlayTiming.class);
    }

    private static <T extends Enum<T>> T enumeration(Map<String,Object> rules, String key,
            T fallback, Class<T> type) {
        Object value = rules.get(key);
        if (value == null) return fallback;
        try {
            return Enum.valueOf(type, String.valueOf(value).trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException badValue) {
            throw new IllegalArgumentException("invalid " + key, badValue);
        }
    }
}
