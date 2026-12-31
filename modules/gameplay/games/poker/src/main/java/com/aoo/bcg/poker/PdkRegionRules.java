package com.aoo.bcg.poker;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.*;

/** One immutable catalogue of rules for every PDK opening. Never used as a replacement
 * for a previously locked room's selections or its pricing. */
final class PdkRegionRules {
    private record Region(String gameCode, String providerKey, String defaultDeckMode,
                          int defaultPlayers, int defaultCardsPerPlayer, String variant,
                          Map<String,Object> defaults, Map<String,Set<Object>> allowed, Policy policy) {}
    private record Policy(int maxPlayers, String cutSelection, String timeoutKey, String everyRoundFirst,
                          int threshold, String presentationKey, Map<String,Object> fixed,
                          Map<String,Integer> bombCaps, Integer firstCard, Integer timeout, Integer bombPoints,
                          List<List<Object>> choices, List<List<Object>> direct, Integer patternUnit,
                          List<String> patterns) {}


    private static final Map<String,PdkRegionRules> REGIONS = load();
    private final Region region;

    private static Map<String,PdkRegionRules> load() {
        var reader = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
        try (var input = PdkRegionRules.class.getResourceAsStream("/pdk/regions.json")) {
            if (input == null) throw new IllegalStateException("PDK catalogue missing");
            Map<String,PdkRegionRules> rows = new HashMap<>();
            for (var item : reader.readValue(input, Region[].class)) {
                if (rows.putIfAbsent(item.gameCode(), new PdkRegionRules(item)) != null)
                    throw new IllegalStateException("duplicate PDK region " + item.gameCode());
            }
            if (!rows.keySet().equals(PdkBusinessCodes.ALL))
                throw new IllegalStateException("incomplete PDK catalogue");
            return Map.copyOf(rows);
        } catch (IOException invalid) {
            throw new IllegalStateException("invalid PDK catalogue", invalid);
        }
    }

    private PdkRegionRules(Region region) {
        this.region = region;
        if (xml() != PdkBusinessCodes.XML_OPENINGS.contains(gameCode())
                || region.defaultPlayers() < 2 || region.defaultCardsPerPlayer() < 1
                || !(xml() && "native-pdk".equals(region.providerKey())) && !Objects.equals(region.providerKey(), "native-pdk-" + gameCode())
                || "OPTIONS".equals(region.variant()) != (region.policy() != null)
                || region.policy() != null && region.policy().maxPlayers() < defaultPlayers()
                || !xml() && region.policy() == null && !allowed("playerCount").contains(defaultPlayers()))
            throw new IllegalStateException("invalid PDK region " + gameCode());
    }

    /** Select the decoder by the trusted catalogue, never a client-provided flag. */
    static Map<String,Object> openingFields(com.aoo.bcg.gamespi.RoomCreationContext room,
            String code, PdkRegionRules region) {
        var locked = room.immutableRules().asMap();
        if (region != null && region.xml()) {
            var fields = PdkFrozenOpening.compile(room, code);
            for (var key : List.of("playerCount", "roundCount")) {
                if (fields.get(key) == null || !Objects.equals(locked.get(key), fields.get(key)))
                    throw new IllegalArgumentException("frozen PDK dimensions differ from Hall");
            }
            return fields;
        }
        if (locked.containsKey(PdkFrozenOpening.KEY))
            throw new IllegalArgumentException("unsupported frozen PDK opening provider");
        return PdkPublishedRuleOptions.normalizePublishedRoomFields(locked);
    }

    static PdkRegionRules require(String code) {
        return Objects.requireNonNull(REGIONS.get(code), "unknown PDK region " + code);
    }

    boolean xml() { return "XML".equals(region.variant()); }
    String gameCode() { return region.gameCode(); }
    String providerKey() { return region.providerKey(); }
    String defaultDeckMode() { return region.defaultDeckMode(); }
    int defaultPlayers() { return region.defaultPlayers(); }
    int defaultCardsPerPlayer() { return region.defaultCardsPerPlayer(); }
    PaoDeKuaiConfig defaults() {
        return PdkStandardRules.defaults().withCardsPerPlayer(defaultCardsPerPlayer());
    }

    private static List<Integer> deck(String mode) {
        return switch (mode) {
            case "STANDARD_48" -> PdkStandardRules.standardDeck();
            case "CUT_40" -> PdkStandardRules.cutDeck();
            case "PZ_5_TO_ACE" -> java.util.stream.IntStream.rangeClosed(1, 4)
                    .flatMap(suit -> java.util.stream.IntStream.rangeClosed(5, 14)
                            .map(rank -> suit * 100 + rank)).boxed().toList();
            default -> throw new IllegalArgumentException("invalid PDK deck");
        };
    }

    PokerRuleProfile profile(String version, Map<String,Object> rules, PaoDeKuaiConfig config) {
        if (xml()) return PdkRuleProfiles.flexibleTwoToFourPlayers(version, null);
        Policy policy = region.policy();
        int max = policy != null ? policy.maxPlayers() : allowed("playerCount").contains(4) ? 4 : 3;
        Integer first = policy == null ? null : policy.firstCard();
        var cards = deck(policy != null && policy.cutSelection() != null
                ? String.valueOf(rules.getOrDefault("deckMode","STANDARD_48")) : defaultDeckMode());
        var base = new PokerRuleProfile(version, cards.size(), 2, max,
                first == null ? PokerRuleProfile.FirstLead.MINIMUM_CARD_HOLDER
                        : PokerRuleProfile.FirstLead.REQUIRED_CARD_HOLDER,
                first, 5, 2, false, false, true, true, 1, 16, 2,
                policy == null ? 16 : defaultCardsPerPlayer(), cards);
        return PdkPublishedRuleOptions.profile(version, rules, config, base);
    }

    private Map<String,Object> options(Map<String,Object> published, int players, Policy p) {
        if (players < 2 || players > p.maxPlayers())
            throw new IllegalArgumentException("invalid PDK player count");
        var rules = new LinkedHashMap<>(published);
        if (p.fixed() != null) rules.putAll(p.fixed());
        String mode = defaultDeckMode();
        if (p.cutSelection() != null) {
            var defaults = region.defaults();
            PdkRegionalRuleValidation.integerChoice(published, "roundCount",
                    (int)defaults.get("roundCount"), integers("roundCount"));
            rules.put("operationTimeoutSeconds", PdkRegionalRuleValidation.integerRange(published,
                    p.timeoutKey(), (int)defaults.get(p.timeoutKey()), 1, 3600));
            rules.put("bombScore", PdkRegionalRuleValidation.integerChoice(published, "bombScore",
                    (int)defaults.get("bombScore"), integers("bombScore")));
            String first = PdkRegionalRuleValidation.stringChoice(published, "firstPlayRule",
                    (String)defaults.get("firstPlayRule"), strings(allowed("firstPlayRule")));
            rules.put("selectBankerEveryRound", p.everyRoundFirst().equals(first));
            var selected = PdkRegionalRuleValidation.stringChoices(published, "playRule",
                    strings(defaults.get("playRule")), strings(allowed("playRule")));
            PdkRegionalRuleValidation.stringChoices(published, "roomRestriction",
                    strings(defaults.get("roomRestriction")), strings(allowed("roomRestriction")));
            if (players != 2 || !selected.contains(p.cutSelection())) mode = "STANDARD_48";
        }
        rules.put("cardsPerPlayer", defaultCardsPerPlayer());
        rules.put("deckMode", mode);
        rules.put("deckCards", deck(mode));
        if (p.firstCard() != null) {
            rules.put("bankerSelectionCard", p.firstCard());
            rules.put("requiredFirstCard", p.firstCard());
            rules.put("requiredFirstCardRounds", 1);
            rules.put("selectBankerEveryRound", false);
        }
        if (p.timeout() != null)
            rules.put("operationTimeoutSeconds", integer(rules, "operationTimeoutSeconds", p.timeout()));
        if (p.threshold() > 0) {
            if (rules.containsKey("paymentMode")) normalizePayment(rules);
            int misses = integer(rules, "hostingMissThreshold", p.threshold());
            rules.put("hostingMissThreshold", selected(rules.get("roomRestriction"), "timeout_auto_play")
                    ? misses > 0 ? misses : p.threshold() : PdkAdvancedRules.HOSTING_MISS_THRESHOLD_DISABLED);
            rules.put("settlementPresentation", selected(rules.get(p.presentationKey()), "option_0001")
                    ? "POPUP" : "FLOATING");
        }
        if (Boolean.TRUE.equals(rules.get("competeDealerEnabled")) && p.fixed() != null) {
            Object dealer = rules.get("robDealerRule");
            rules.put("skipCompeteDealerFirstRound", "first_round_no_compete".equals(dealer));
            rules.put("bankerCannotCompeteAfterAllPass", "dealer_cannot_rob_when_idle_pass".equals(dealer));
        }
        if (p.bombCaps() != null) {
            Object score = rules.getOrDefault("bombScore", "no_multiplier");
            String key;
            if (score instanceof Number n && n.doubleValue() == n.intValue()) key = Integer.toString(n.intValue());
            else if (score instanceof String name && !name.matches("[+-]?[0-9]+")) key = name;
            else throw new IllegalArgumentException("invalid " + gameCode() + " bombScore");
            Integer cap = p.bombCaps().get(key);
            if (cap == null || !(score instanceof Number) && "1".equals(key))
                throw new IllegalArgumentException("invalid " + gameCode() + " bombScore");
            rules.put("bombScoreMode", cap == 0 ? "DISABLED" : "MULTIPLIER");
            rules.put("bombScoreCap", cap);
            rules.put("bombFixedPoints", 0);
        }
        if (p.bombPoints() != null) {
            rules.put("bombScoreMode", "FIXED_POINTS");
            rules.put("bombScoreCap", 0);
            rules.put("bombFixedPoints", integer(rules, "bombScore", p.bombPoints()));
        }
        var play = published.get("playRule") instanceof Collection<?> c ? strings(c) : Set.<String>of();
        if (p.choices() != null) for (var choice : p.choices()) {
            Object value = choice.get(play.contains(choice.get(0)) ? 2 : 3);
            rules.put((String)choice.get(1), value instanceof List<?> list ? List.copyOf(list) : value);
        }
        if (p.direct() != null) rules.put("directWinPatterns", p.direct().stream()
                .filter(row -> play.contains(row.get(0))).map(row -> List.copyOf((List<?>)row.get(1))).toList());
        if (p.patterns() != null) {
            rules.put("initialHandPatternScoreUnit", integer(rules, "specialPatternScore", p.patternUnit()));
            rules.put("initialHandPatternLimit", Integer.MAX_VALUE);
            rules.put("initialHandPatterns", p.patterns().stream().filter(play::contains)
                    .map(s -> s.toUpperCase(Locale.ROOT)).toList());
        }
        rules.putIfAbsent("firstLead", p.firstCard() == null ? "MINIMUM_CARD_HOLDER" : "REQUIRED_CARD_HOLDER");
        return Map.copyOf(rules);
    }

    private static boolean selected(Object raw, String value) {
        return raw instanceof Collection<?> c ? c.contains(value) : value.equals(raw);
    }

    private Set<Integer> integers(String key) {
        return allowed(key).stream().map(Integer.class::cast).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    public Map<String,Object> authoritativeRules(Map<String,Object> published, int players) {
        return authoritativeRules(published, players, null);
    }

    Map<String,Object> authoritativeRules(Map<String,Object> published, int players, Integer lockedOfflineSeconds) {
        if (xml()) throw new IllegalArgumentException("missing PDK frozen opening");
        if (region.policy() != null) return options(published, players, region.policy());
        validatePublishedVocabulary(published);
        if (!allowed("playerCount").contains(players))
            throw new IllegalArgumentException(gameCode() + " does not support " + players + " players");
        Map<String,Object> rules = new LinkedHashMap<>(region.defaults());
        rules.putAll(published);
        int cards = integer(rules, "dealCardCount", defaultCardsPerPlayer());
        rules.put("cardsPerPlayer", cards);
        rules.put("deckMode", "STANDARD_48");
        rules.put("deckCards", PdkStandardRules.standardDeck());
        rules.put("operationTimeoutSeconds", unlimited(integer(rules,
                "operationTimeoutSeconds", -1)));
        if (lockedOfflineSeconds == null) {
            rules.put("offlineDissolveSeconds", unlimited(integer(rules,
                    "dissolveTimeoutSeconds", 30)));
        } else {
            rules.remove("dissolveTimeoutSeconds");
            rules.put("offlineDissolveSeconds", lockedOfflineSeconds);
        }
        normalizePayment(rules);
        normalizeRestrictions(rules);
        normalizePlay(rules);
        normalizeBombs(rules);
        normalizeAttachments(rules);
        rules.putIfAbsent("firstLead", PokerRuleProfile.FirstLead.MINIMUM_CARD_HOLDER.name());
        return Map.copyOf(rules);
    }

    private void validatePublishedVocabulary(Map<String,Object> published) {
        for (Map.Entry<String,Set<Object>> entry : region.allowed().entrySet()) {
            Object raw = published.get(entry.getKey());
            if (raw == null) continue;
            if (raw instanceof Collection<?> values) {
                if (!entry.getValue().containsAll(values))
                    throw new IllegalArgumentException("invalid " + gameCode() + " " + entry.getKey());
            } else if (!entry.getValue().contains(raw))
                throw new IllegalArgumentException("invalid " + gameCode() + " " + entry.getKey());
        }
    }

    private void normalizePayment(Map<String,Object> rules) {
        String payment = String.valueOf(rules.getOrDefault("paymentMode", "owner_pays"));
        PdkAdvancedRules.PayerMode payer = switch (payment) {
            case "owner_pays" -> PdkAdvancedRules.PayerMode.OWNER;
            case "split_pays" -> PdkAdvancedRules.PayerMode.SPLIT;
            case "winner_pays" -> PdkAdvancedRules.PayerMode.WINNER_PAYS;
            default -> throw new IllegalArgumentException("invalid " + gameCode() + " paymentMode");
        };
        rules.put("payerMode", payer.name());
    }

    private void normalizeRestrictions(Map<String,Object> rules) {
        Set<String> selected = strings(rules.get("roomRestriction"));
        rules.put("uniqueIpRequired", selected.contains("same_ip_blocked"));
        rules.put("gpsAdmissionRequired", selected.contains("same_location_blocked")
                || selected.contains("within_100m_blocked") || selected.contains("within_200m_blocked"));
        rules.put("gpsMinimumDistanceMeters", selected.contains("within_200m_blocked") ? 200
                : selected.contains("within_100m_blocked") ? 100 : 0);
        rules.put("textChatEnabled", !selected.contains("chat_forbidden"));
        rules.put("interactionEnabled", !selected.contains("items_forbidden"));
        rules.put("distanceWarningEnabled", selected.contains("same_location_blocked")
                || selected.contains("within_100m_blocked") || selected.contains("within_200m_blocked"));
        // 22 个族 A 地区的「其他」里没有 timeout_auto_play 可选项（开房规则表逐表实测），
        // 故此处保留公共归一化的 -1（托管关闭）；具名兜底只在勾选托管却缺字段时生效。
        int threshold = selected.contains("timeout_auto_play")
                ? positive(integer(rules, "hostingMissThreshold",
                        PdkPublishedRuleOptions.DEFAULT_HOSTING_THRESHOLD))
                : PdkAdvancedRules.HOSTING_MISS_THRESHOLD_DISABLED;
        rules.put("hostingMissThreshold", threshold);
    }

    private void normalizePlay(Map<String,Object> rules) {
        Set<String> play = strings(rules.get("playRule"));
        if (play.contains("triple_ace_bomb")) rules.put("specialTripleBombRanks", List.of(14));
        if (play.contains("four_with_three")) rules.put("allowFourWithThree", true);
        String first = firstRule(rules, play);
        if (first != null) {
            boolean every = first.startsWith("every_round_");
            int card = first.contains("heart_three") ? 203 : 103;
            rules.put("bankerSelectionCard", card);
            rules.put("requiredFirstCard", card);
            rules.put("requiredFirstCardRounds", every ? Integer.MAX_VALUE : 1);
            rules.put("selectBankerEveryRound", every);
        }
    }

    private void normalizeBombs(Map<String,Object> rules) {
        Set<String> play = strings(rules.get("playRule"));
        Object settlement = rules.get("bombSettlementMode");
        Object score = rules.get("bombScore");
        if (play.contains("no_bomb") || Integer.valueOf(0).equals(settlement)
                || Integer.valueOf(0).equals(score)) {
            bomb(rules, PdkAdvancedRules.BombMode.DISABLED, 0, 0);
            return;
        }
        int points = score instanceof Number number ? number.intValue() : 1;
        if ("winner_only".equals(settlement)) {
            bomb(rules, PdkAdvancedRules.BombMode.WINNER_ONLY, 0, points);
        } else if (score instanceof Number) {
            // A4 has no settlement selector: every server-observed bomb settles pairwise.
            bomb(rules, PdkAdvancedRules.BombMode.FIXED_POINTS, 0, points);
        } else if ("A5_WITHOUT_BOMB_SCORE".equals(region.variant())) {
            // A5 has a settlement selector but no points field; one published score unit applies.
            bomb(rules, PdkAdvancedRules.BombMode.PAIRWISE, 0, 1);
        } else if ("double".equals(score)) {
            bomb(rules, PdkAdvancedRules.BombMode.MULTIPLIER, 1, 0);
        } else {
            bomb(rules, PdkAdvancedRules.BombMode.PAIRWISE, 0, points);
        }
    }

    private void normalizeAttachments(Map<String,Object> rules) {
        Set<String> four = strings(rules.get("fourWithMode"));
        if (four.contains("four_with_three")) rules.put("allowFourWithThree", true);
        if (four.contains("four_with_two")) rules.put("fourAttachmentMode", "SINGLES");
        else if (four.contains("four_with_one")) rules.put("allowFourBombWithOne", true);
        Set<String> triple = strings(rules.get("threeWithMode"));
        if (triple.contains("triple_with_pair")) rules.put("tripleAttachmentMode", "PAIRS");
        else if (triple.contains("triple_with_two")) rules.put("tripleAttachmentMode", "EITHER");
        else if (triple.contains("triple_with_one")) rules.put("tripleAttachmentMode", "SINGLES");
    }

    private static void bomb(Map<String,Object> rules, PdkAdvancedRules.BombMode mode,
            int cap, int points) {
        rules.put("bombScoreMode", mode.name());
        rules.put("bombScoreCap", cap);
        rules.put("bombFixedPoints", points);
    }

    private Set<Object> allowed(String key) { return region.allowed().getOrDefault(key, Set.of()); }
    private static int unlimited(int value) { return value < 0 ? 0 : value; }
    private static int positive(int value) { return value > 0 ? value : PdkPublishedRuleOptions.DEFAULT_HOSTING_THRESHOLD; }
    private static int integer(Map<String,Object> source, String key, int fallback) {
        Object value = source.get(key);
        return value instanceof Number number ? number.intValue() : fallback;
    }
    private static String firstRule(Map<String,Object> rules, Set<String> play) {
        Object explicit = rules.get("firstPlayRule");
        if (explicit != null) return String.valueOf(explicit);
        explicit = rules.get("firstPlayMode");
        if (explicit != null) return String.valueOf(explicit);
        return play.stream().filter(value -> value.contains("round_")
                && (value.contains("three_first") || value.contains("three_required"))).findFirst().orElse(null);
    }
    private static Set<String> strings(Object raw) {
        LinkedHashSet<String> result = new LinkedHashSet<>();
        if (raw instanceof Collection<?> values) values.forEach(value -> result.add(String.valueOf(value)));
        else if (raw != null) result.add(String.valueOf(raw));
        return Set.copyOf(result);
    }
}
