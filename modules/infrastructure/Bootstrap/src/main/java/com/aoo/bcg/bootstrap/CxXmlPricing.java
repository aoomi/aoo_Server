package com.aoo.bcg.bootstrap;

import com.aoo.bcg.billing.*;
import com.aoo.bcg.lobby.XmlGameConfigurationRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;

/** 7999 prices a confirmed carry in whole score units. A spectator or a new room owes nothing. */
record CxXmlPricing(XmlGameConfigurationRepository xml,Clock clock) implements JdbcRoomCostPolicyRepository.XmlPolicySource {
    @Override public JdbcRoomCostPolicyRepository.XmlPolicy load(RoomChargeOperation op){
        if(op.gameId()!=2999 || !XmlGameConfigurationRepository.xmlOpening(xml,op.gameId(),op.playVersion()))
            throw new IllegalArgumentException("CX XML only");
        var game=xml.require(op.gameId(),op.regionCode(),op.playVersion(),"999999.0.0");
        var config=game.configuration();
        var row=(Map<?,?>)config.get("carryPolicy");
        long step=Long.parseLong(row.get("scorePerStep").toString());
        long cards=Long.parseLong(row.get("roomCardNum").toString());
        long amount=switch(op.kind()){
            case FIXED -> 0;
            case CARRY -> cost(row,op.carryMinor(),clock.instant());
            default -> throw new IllegalArgumentException("CX does not charge per cycle");
        };
        String facts=game.sourceHash()+"|7999|"+op.kind()+"|"+op.carryMinor()+"|"+amount;
        String digest;
        try{digest=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(facts.getBytes(StandardCharsets.UTF_8)));}
        catch(java.security.NoSuchAlgorithmException failure){throw new IllegalStateException(failure);}
        var policy=new JdbcRoomCostPolicyRepository.PolicySnapshot(((Number)config.get("releaseId")).longValue(),
                ((Number)config.get("indexGeneration")).longValue(),digest,cards,amount,"ROOM_CARD",
                amount==0?"CX_XML_7999_FREE":null,"XML_ROOM_CARD_BUSINESS_FAILED_REFUND_V1",step);
        return new JdbcRoomCostPolicyRepository.XmlPolicy(policy,game.sourceHash());
    }

    // The requesting player pays, independently of the owner/club carry payer.
    // Use the snapshot transaction, so a rejected write cannot consume a card.
    static void debitSplitDelay(java.sql.Connection c, JdbcBillingService billing,
                                com.aoo.bcg.gamespi.RoomRuntimeIdentity room,
                                com.aoo.bcg.gamespi.GameCommandRequest command, int cards) throws java.sql.SQLException {
        if(c.getAutoCommit() || room==null || billing==null || cards<=0)
            throw new IllegalStateException("CX split billing requires the room transaction");
        long actor=Long.parseLong(command.authenticatedUserId());
        String key=room.roomInstanceId()+"|"+room.lifecycleEpoch()+"|"+command.roomId()+"|"+actor+"|"+command.requestId();
        try {
            String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8)));
            billing.debit(c,"cx-delay:"+hash,actor,"ROOM_CARD",cards,"CX_SPLIT_DELAY");
        } catch(java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        } catch(IllegalStateException e) {
            if(!"insufficient balance".equals(e.getMessage())) throw e;
            throw new com.aoo.bcg.gateway.RoomAuthorityBusinessError(409,"CX_ROOM_CARD_INSUFFICIENT","房卡不足，无法延时");
        }
    }

    static long cost(Map<?,?> row,long score,Instant now){
        long step=Long.parseLong(row.get("scorePerStep").toString());
        long cards=Long.parseLong(row.get("roomCardNum").toString());
        if(!"carryScore".equals(row.get("costMode"))||!"ceil".equals(row.get("rounding"))
                ||score<0||step<=0||cards<0)throw new IllegalArgumentException("invalid 7999 carry policy");
        if("1".equals(row.get("freePeriodExempt"))&&row.containsKey("freeStart")){
            var from=Instant.parse(row.get("freeStart").toString());
            var until=Instant.parse(row.get("freeEnd").toString());
            if(!now.isBefore(from)&&now.isBefore(until))return 0;
        }
        return score==0?0:Math.multiplyExact(1+(score-1)/step,cards);
    }

    static RoomCarryReceipt.Original original(RoomCarryReceipt.Attempt a,RoomBillingSourceBinding.BoundIntent room){
        var create=room.intent().operation();
        if(create.gameId()!=2999 || create.roomId()!=a.roomId() || create.kind()!=RoomChargeOperation.Kind.FIXED
                || a.amount()<=0)throw new IllegalArgumentException("invalid CX carry source");
        var subject=new JdbcRoomChargeCoordinator.Subject(a.nativeActorId(),room.subject().creatorId(),room.subject().sourceClubId());
        String unit="cx-"+Base64.getUrlEncoder().withoutPadding().encodeToString(HexFormat.of().parseHex(a.attemptId()));
        var op=new RoomChargeOperation(a.roomId(),create.roomAttempt(),unit,
                create.context()==RoomChargeOperation.Context.HALL?subject.creatorId():a.nativeActorId(),
                create.payerId(),create.gameId(),create.playVersion(),create.regionCode(),
                RoomChargeOperation.Kind.CARRY,create.context(),create.payerMode(),"CARRY_MINOR_PER_TIER",1,
                create.playerCount(),a.amount());
        return new RoomCarryReceipt.Original(op,subject);
    }
}
