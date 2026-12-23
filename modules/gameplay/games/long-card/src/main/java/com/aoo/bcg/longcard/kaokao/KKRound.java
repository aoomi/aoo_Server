package com.aoo.bcg.longcard.kaokao;

import java.util.*;

/** XQP KKRoomHandler 的牌局推进。网络消息转换为按座位过滤的操作与牌面。 */
final class KKRound {
    final KKRoom room;
    boolean finished;
    int winner = -1;
    int winningCard = -1;

    KKRound(KKRule rule, List<Integer> deck, int banker) {
        room = new KKRoom(rule, deck, banker);
    }

    private void requestTouch(String ppk) {
        if (room.touch(ppk, 1) == null) finished = true;
    }

    private void requestOpen() {
        if (!room.mayEatRoles.isEmpty()) return;
        String ppk = room.open();
        if (ppk == null) finished = true;
        else if (room.getRolePpk(ppk).isSmallRole()) requestTouch(ppk);
    }

    // Derived while applying actions (also during snapshot recovery). A ba appends to
    // an existing group, so its original display type survives a later robbing win.
    private final Map<String,List<String>> meldKinds = new HashMap<>();

    List<String> meldKinds(String seat) {
        return List.copyOf(meldKinds.getOrDefault(seat,List.of()));
    }

    int stealType(String seat) {
        var info = prompt(seat);
        if (info == null || finished) return 0;
        if (info.isHasType(KKMayEatCardInfo.EAT_PROMPT_MUSTFINESSE)) return 1;
        return info.isHasType(KKMayEatCardInfo.EAT_PROMPT_MAYFINESSE) ? 2 : 0;
    }

    private void eatCardResultNotice(KKRoom room, String ppk, int type, List<KKCard> list) {
        room.clearLastOperateCardShow();
        KKRole role = room.getRolePpk(ppk);
        if (type != KKMayEatCardInfo.EAT_PROMPT_ZHAO) {
            int previous = role.eatCards.size();
            role.addEatCard(list);
            if (role.eatCards.size() > previous) {
                String kind = type == KKMayEatCardInfo.EAT_PROMPT_MAYFINESSE ? "an" : ACTIONS.get(type);
                meldKinds.computeIfAbsent(ppk, ignored -> new ArrayList<>()).add(kind);
            }
        }
        role.setLastOperateType(type);
    }

    private void noticeEatCardResult(KKRoom room, String ppk, int prompt)
    {
        KKMayEatCardInfo info = room.getEatCardInfoResult(room, ppk, prompt);
        if (info == null)
        {
            return;
        }
        int type = info.getOperateType();
        KKRole kkRole = room.getRolePpk(info.getPpk());
        Set<KKCard> operateData = info.getOperateData();
        // 胡牌
        if (type == KKMayEatCardInfo.EAT_PROMPT_OVER)
        {
            KKCard card = null;
            Set<KKCard> sets = info.getCard(KKMayEatCardInfo.EAT_PROMPT_OVER);
            for (KKCard c : sets)
            {
                card = c;
                break;
            }
            // 自摸
            if ((room.playNum == 0) || ((room.getOperateType() == KKRoom.OPERATETYPE_TOUCHCARD) && (ppk.equals(info.getPpk()))))
            {
                kkRole.removeSelfTouchHand(card.getUid());
            }
            else
            {
                // 抢杠
                if (!room.bgPpk.equals(""))
                {
                    kkRole.removeBaGangCard(card);
                }
            }
            room.overCard(info.getPpk(), card);
            // A replacement draw is removed from the hand and was never exposed.
            winningCard = card.getId();
            finished = true; winner = Integer.parseInt(info.getPpk());
            return;
        }
        room.clearOvers();
        List<KKCard> list = new ArrayList<KKCard>();
        for (KKCard card : operateData)
        {
            // 招、巴
            if (info.getOperateType() == KKMayEatCardInfo.EAT_PROMPT_ZHAO || info.getOperateType() == KKMayEatCardInfo.EAT_PROMPT_MGANG)
            {
                kkRole.removeMayEatCard(KKMayEatCardInfo.EAT_PROMPT_MGANG, card);
            }
            kkRole.removeHand(card.getUid());
            list.add(card);
            if (type == KKMayEatCardInfo.EAT_PROMPT_MUSTFINESSE)
            {
                kkRole.removeMayEatCard(KKMayEatCardInfo.EAT_PROMPT_MUSTFINESSE, card);
            }
        }
        switch (room.getOperateType())
        {
            case KKRoom.OPERATETYPE_PLAYCARD:
            {
                KKCard card = room.getLastOperateCardShow();
                list.add(card);
                eatCardResultNotice(room, info.getPpk(), type, list);
                // 扯后摸一张
                if (info.getOperateType() == KKMayEatCardInfo.EAT_PROMPT_PENG)
                {
                    requestTouch(kkRole.getPpk());
                }
                // 吃后打一张
                else if (info.getOperateType() == KKMayEatCardInfo.EAT_PROMPT_EAT)
                {
                    room.play(kkRole.getPpk());
                }
            }
            break;
            case KKRoom.OPERATETYPE_OPENCARD:
            {
                KKCard card = room.getLastOperateCardShow();
                if (!(type == KKMayEatCardInfo.EAT_PROMPT_MUSTFINESSE || type == KKMayEatCardInfo.EAT_PROMPT_MGANG))
                {
                    list.add(card);
                }
                eatCardResultNotice(room, info.getPpk(), type, list);
                // 扯后摸一张
                if (info.getOperateType() == KKMayEatCardInfo.EAT_PROMPT_PENG)
                {
                    requestTouch(kkRole.getPpk());
                }
                // 吃后打一张
                else if (info.getOperateType() == KKMayEatCardInfo.EAT_PROMPT_EAT)
                {
                    room.play(kkRole.getPpk());
                }
                // 偷牌后摸牌
                else if (info.getOperateType() == KKMayEatCardInfo.EAT_PROMPT_MUSTFINESSE || info.getOperateType() == KKMayEatCardInfo.EAT_PROMPT_MGANG || info.getOperateType() == KKMayEatCardInfo.EAT_PROMPT_MAYFINESSE)
                {
                    requestTouch(kkRole.getPpk());
                }
                // 巴后摸一张
                else if (info.getOperateType() == KKMayEatCardInfo.EAT_PROMPT_MGANG)
                {
                    requestTouch(kkRole.getPpk());
                }
            }
            break;
            case KKRoom.OPERATETYPE_TOUCHCARD:
            {
                // 抢杠
                if (info.getOperateType() == KKMayEatCardInfo.EAT_PROMPT_MGANG)
                {
                    room.checkQiangGang(ppk, list.get(0));
                }
                eatCardResultNotice(room, info.getPpk(), type, list);
                // 偷牌后摸牌
                if (info.getOperateType() == KKMayEatCardInfo.EAT_PROMPT_MUSTFINESSE || info.getOperateType() == KKMayEatCardInfo.EAT_PROMPT_MGANG || info.getOperateType() == KKMayEatCardInfo.EAT_PROMPT_MAYFINESSE)
                {
                    // 抢杠
                    if (info.getOperateType() == KKMayEatCardInfo.EAT_PROMPT_MGANG && !room.bgPpk.equals(""))
                    {

                        return;
                    }
                    requestTouch(kkRole.getPpk());
                }
                // 招
                else if (info.getOperateType() == KKMayEatCardInfo.EAT_PROMPT_ZHAO)
                {
                    room.touchOver(kkRole, null);
                    if (!room.dealMayEatRoles.isEmpty())
                    {
                        return;
                    }
                    // 通知庄家出牌
                    if (room.dealFinesse)
                    {
                        room.dealFinesse = false;
                        room.play(room.getBanker());
                        return;
                    }
                    // 无吃牌、玩家出牌
                    if (room.mayEatRoles.isEmpty())
                    {
                        room.play(ppk);
                    }
                }
            }
            break;
            default:
            {
                eatCardResultNotice(room, info.getPpk(), type, list);
                // 偷牌后摸牌
                requestTouch(kkRole.getPpk());
            }
            break;
        }
    }

    private List<KKMayEatCardInfo> prompts() {
        if (!room.qgList.isEmpty()) return room.qgList;
        if (!room.dealMayEatRoles.isEmpty()) return List.of(room.dealMayEatRoles.getFirst());
        return room.mayEatRoles;
    }

    int currentSeat() {
        if (finished) return -1;
        for (var info : prompts()) if (info.getOperateType() == 0) return Integer.parseInt(info.getPpk());
        return room.getOperateIndex();
    }

    private KKMayEatCardInfo prompt(String seat) {
        return prompts().stream().filter(i -> i.getPpk().equals(seat) && i.getOperateType() == 0).findFirst().orElse(null);
    }

    static List<KKCard> hand(KKRole role) {
        List<KKCard> cards = new ArrayList<>(role.hands.values());
        cards.addAll(role.touchs);
        return cards;
    }

    private static final Map<Integer,String> ACTIONS = Map.of(1,"steal",2,"steal",3,"ba",4,"che",5,"eat",8,"hu");

    Map<String,List<Integer>> choices(String seat) {
        if (finished) return Map.of();
        var info = prompt(seat);
        if (info != null) {
            Map<String,List<Integer>> out = new TreeMap<>();
            ACTIONS.forEach((type, action) -> {
                if (info.isHasType(type) && !(type == 2 && info.isHasType(1))) out.put(action, info.getCard(type).stream().map(KKCard::getId).distinct().sorted().toList());
            });
            if (!info.isHasType(1) && room.bgPpk.isEmpty()) out.put("pass", List.of());
            return out;
        }
        if (!prompts().isEmpty() || !seat.equals(room.getOperatePpk())) return Map.of();
        return switch (room.getOperateType()) {
            case 1 -> Map.of("play",hand(room.getRolePpk(seat)).stream().map(KKCard::getId).toList());
            case 2 -> Map.of("open",List.of());
            case 3 -> Map.of("touch",List.of());
            default -> throw new IllegalStateException("missing kk prompt");
        };
    }

    void act(String seat, String action, int sid) {
        var candidates = choices(seat).get(action);
        if (candidates == null) throw new IllegalArgumentException("action unavailable");
        if (sid == 0 && !candidates.isEmpty() && !action.equals("play")) sid = candidates.getFirst();
        if (!candidates.isEmpty() && !candidates.contains(sid)) throw new IllegalArgumentException("card unavailable");
        final int selected = sid;
        switch (action) {
            case "play" -> {
                int uid = hand(room.getRolePpk(seat)).stream().filter(c -> c.getId() == selected).findFirst().orElseThrow().getUid();
                room.play(seat, uid, false);
                requestOpen();
            }
            case "open" -> { room.open(seat); requestOpen(); }
            case "touch" -> {
                room.touch(seat);
                if (room.mayOverCard(seat) != null || !room.dealMayEatRoles.isEmpty()) return;
                if (room.dealFinesse) {
                    room.dealFinesse = false;
                    room.play(room.getBanker());
                } else if (room.mayEatRoles.isEmpty()) room.play(seat);
            }
            case "pass" -> {
                room.pass(seat, false);
                if (!room.bgPpk.isEmpty()) {
                    if (room.qgList.isEmpty()) requestTouch(room.bgPpk);
                } else if (!room.dealMayEatRoles.isEmpty()) return;
                else if (room.dealFinesse) {
                    room.dealFinesse = false;
                    room.play(room.getBanker());
                } else if (!room.mayEatRoles.isEmpty()) noticeEatCardResult(room, seat, 0);
                else if (room.getOperateType() == 3) room.play(seat);
                else requestOpen();
            }
            default -> {
                var info = prompt(seat);
                int type = ACTIONS.entrySet().stream().filter(e -> e.getValue().equals(action) && info.isHasType(e.getKey()))
                    .mapToInt(Map.Entry::getKey).min().orElseThrow();
                var cards = info.getCard(type).stream().filter(c -> c.getId() == selected).map(KKCard::getUid).sorted().toList();
                int uid = cards.getFirst();
                switch (type) {
                    case 1,3 -> room.finesse(seat,uid,Set.of(),type,false);
                    case 2 -> room.finesse(seat,0,new LinkedHashSet<>(cards),type,false);
                    case 4 -> room.che(seat,uid,cards.get(1));
                    case 5 -> room.eat(seat,uid);
                    case 8 -> room.over(seat,uid);
                    default -> throw new IllegalArgumentException("invalid prompt");
                }
                noticeEatCardResult(room, seat, type);
            }
        }
    }
}
