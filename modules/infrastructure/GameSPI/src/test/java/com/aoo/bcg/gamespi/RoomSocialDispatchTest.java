package com.aoo.bcg.gamespi;

import com.aoo.bcg.gamespi.time.OperationDeadline;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class RoomSocialDispatchTest {
    private static final Map<Integer,Long> SEATS = Map.of(0,11L,1,22L,2,33L);
    private static final List<Long> OBSERVERS = List.of(44L);

    @Test void ownAvatarReachesOnlyOtherSeatsAndKeepsDeliveryOffTheWire() {
        var result=magic(req("11",0,Map.of("audience","ROOM","targetSeatId",0,"expressionId",7)))
                .withTiming(1,OperationDeadline.none()).withAuthorityMetadata(12,3);
        var delivery=result.roomSocialDelivery();
        assertEquals(RoomSocialDispatch.Audience.ROOM,delivery.audience());
        assertEquals(Set.of(22L,33L),delivery.recipients());
        assertEquals(9001,delivery.roomId());
        assertEquals("known-v1",delivery.playVersion());
        assertEquals("ROOM",result.body().get("audience"));
        assertEquals(0,result.body().get("targetSeatId"));
        var json = new ObjectMapper().valueToTree(result);
        assertFalse(json.has("roomSocialDelivery"));
        assertFalse(result.body().containsKey("recipients"));
    }

    @Test void ownAvatarWithNoOtherSeatDoesNotEmitAMagicEvent() {
        var onlyOwner = new RoomSocialDispatch.Roster(Map.of(0,11L), OBSERVERS, true, true);
        var request = req("11",0,Map.of("audience","ROOM","targetSeatId",0,"expressionId",7));
        var error = assertThrows(IllegalArgumentException.class,
                () -> RoomSocialDispatch.accept(RoomSocialDispatch.Action.MAGIC_EXPRESSION,request,onlyOwner));
        assertEquals("房间暂无其他玩家",error.getMessage());
    }

    @Test void otherAvatarBecomesOnlyThatAccountEvenWithSpoofedIdentityFields() {
        var result=magic(req("11",0,Map.of("targetSeatId",1,"expressionId",7,"targetPlayerId",33,"senderPid",99)));
        assertEquals(Set.of(22L),result.roomSocialDelivery().recipients());
        assertEquals(RoomSocialDispatch.Audience.PLAYER,result.roomSocialDelivery().audience());
        assertEquals(11L,result.body().get("senderPid"));
        assertFalse(result.body().containsKey("targetPlayerId"));
    }

    @Test void aQueuedPrivateGestureNeverRetargetsANewSeatOccupant() {
        var selected=req("11",0,Map.of("audience","PLAYER","targetSeatId",1,"expressionId",7,
                "expectedTargetPlayerId",22L));
        var accepted=magic(selected);
        assertEquals(Set.of(22L),accepted.roomSocialDelivery().recipients());
        assertFalse(accepted.body().containsKey("expectedTargetPlayerId"));
        assertThrows(IllegalArgumentException.class,()->RoomSocialDispatch.accept(
                RoomSocialDispatch.Action.MAGIC_EXPRESSION,selected,
                new RoomSocialDispatch.Roster(Map.of(0,11L,1,77L,2,33L),OBSERVERS,true,true)));
        assertThrows(IllegalArgumentException.class,()->magic(req("11",0,Map.of(
                "targetSeatId",1,"expressionId",7,"expectedTargetPlayerId","22"))));
        assertThrows(IllegalArgumentException.class,()->magic(req("11",0,Map.of(
                "targetSeatId",1,"expressionId",7,"expectedTargetPlayerId",33L,
                "payload",Map.of("expectedTargetPlayerId",22L)))));
    }

    @Test void wrongSeatVacantTargetAndConflictingScopesReject() {
        assertThrows(SecurityException.class,()->magic(req("44",0,Map.of("targetSeatId",1,"expressionId",7))));
        assertThrows(SecurityException.class,()->magic(req("11",1,Map.of("targetSeatId",0,"expressionId",7))));
        assertThrows(IllegalArgumentException.class,()->magic(req("11",0,Map.of("targetSeatId",3,"expressionId",7))));
        assertThrows(IllegalArgumentException.class,()->magic(req("11",0,Map.of("audience","ROOM","targetSeatId",1,"expressionId",7))));
        assertThrows(IllegalArgumentException.class,()->magic(req("11",0,Map.of("audience","PLAYER","targetSeatId",0,"expressionId",7))));
        assertThrows(IllegalArgumentException.class,()->magic(req("11",0,Map.of("targetSeatId",1.5,"expressionId",7))));
        assertThrows(IllegalArgumentException.class,()->magic(req("11",0,Map.of("targetSeatId",1,"expressionId",10_000))));
    }

    @Test void canonicalNestedPayloadAndDeployedFlatFormatAreSupportedButConflictingCopiesAreNot() {
        var context=Map.of("audience","PLAYER","targetSeatId",1,"expressionId",7);
        assertEquals(Set.of(22L),magic(req("11",0,Map.of("payload",context)))
                .roomSocialDelivery().recipients());
        assertThrows(IllegalArgumentException.class,()->magic(req("11",0,Map.of("targetSeatId",2,"payload",context))));
    }

    @Test void transientCommandAndReceiptHaveNoStateAdvanceOrStoredAudience() {
        var request=req("11",0,Map.of("targetSeatId",1,"expressionId",7));
        assertTrue(request.isEphemeralRoomChat());
        assertEquals(19,request.expectedResultStateVersion(19));
        assertFalse(GameCommandRequest.isEphemeralRoomChat("common.room.dispatch",Map.of("action","play")));
        assertFalse(GameCommandRequest.isEphemeralRoomChat("common.room.dispatch",Map.of("action","voice")));
        var receipt=new GameCommandResult("common.room.dispatch",request.requestId(),Map.of("accepted",true,"messageId",request.requestId()));
        assertNull(receipt.roomSocialDelivery());
    }

    @Test void sharedQuickTextAndChatEmojiUseSameRosterAndTextRestriction() {
        var request = new GameCommandRequest("common.room.dispatch","quick",3,9001,1,"known-v1","11",0,
                Map.of("action","quick_text","quickId",107,"content"," ", "audience","PLAYER","targetSeatId",1));
        var result = RoomSocialDispatch.accept(RoomSocialDispatch.Action.QUICK_TEXT,request,
                new RoomSocialDispatch.Roster(SEATS,OBSERVERS,true,false));
        assertEquals(RoomSocialDispatch.Action.QUICK_TEXT,result.roomSocialDelivery().action());
        assertEquals(RoomSocialDispatch.Audience.ROOM,result.roomSocialDelivery().audience());
        assertEquals(Set.of(11L,22L,33L,44L),result.roomSocialDelivery().recipients());
        assertEquals(107,result.body().get("quickId"));
        assertEquals("",result.body().get("content"));
        assertFalse(result.body().containsKey("targetSeatId"));
        assertTrue(request.isEphemeralRoomChat());
        assertThrows(IllegalArgumentException.class, () -> RoomSocialDispatch.accept(
                RoomSocialDispatch.Action.QUICK_TEXT,request,new RoomSocialDispatch.Roster(SEATS,OBSERVERS,false,true)));
        assertThrows(IllegalArgumentException.class, () -> RoomSocialDispatch.accept(
                RoomSocialDispatch.Action.MAGIC_EXPRESSION,req("11",0,Map.of("targetSeatId",1,"expressionId",7)),
                new RoomSocialDispatch.Roster(SEATS,OBSERVERS,true,false)));
    }

    @Test void defaultRosterAcceptsBothCanonicalSnapshotShapesWithoutInventingObservers() {
        assertEquals(SEATS,RoomSocialDispatch.Roster.seatedOnly(Map.of("players",SEATS,"observers",OBSERVERS)).occupied());
        var zjh=RoomSocialDispatch.Roster.seatedOnly(Map.of("seats",Map.of(
                "0",Map.of("playerId",11L,"cards",List.of(999)), 1,Map.of("playerId",22L))));
        assertEquals(Map.of(0,11L,1,22L),zjh.occupied());
        assertTrue(zjh.observers().isEmpty());
        assertTrue(zjh.textChatEnabled());
        assertTrue(zjh.magicEnabled());
        assertThrows(IllegalStateException.class,() -> RoomSocialDispatch.Roster.seatedOnly(Map.of("observers",OBSERVERS)));
        assertThrows(IllegalArgumentException.class,() -> RoomSocialDispatch.Roster.seatedOnly(Map.of("players",Map.of(0,11L,1,11L))));
        assertThrows(IllegalStateException.class,() -> RoomSocialDispatch.Roster.seatedOnly(Map.of("players",Map.of(0,11L,"0",22L))));
    }

    @Test void socialBindsCurrentRealSeatButNeverHallOnlyObserverOrClaimedSeat() {
        var roster=new RoomSocialDispatch.Roster(SEATS,OBSERVERS,true,true);
        assertEquals(0,RoomSocialDispatch.bindCurrentSeat(req("11",-1,Map.of("seatId",0)),roster).seatId());
        assertThrows(SecurityException.class,()->RoomSocialDispatch.bindCurrentSeat(req("44",0,Map.of("seatId",0)),roster));
        assertThrows(IllegalArgumentException.class,()->RoomSocialDispatch.bindCurrentSeat(req("11",0,Map.of("seatId",2)),roster));
    }

    private static GameCommandResult magic(GameCommandRequest request) {
        return RoomSocialDispatch.accept(RoomSocialDispatch.Action.MAGIC_EXPRESSION,request,
                new RoomSocialDispatch.Roster(SEATS,OBSERVERS,true,true));
    }

    private static GameCommandRequest req(String user,int seat,Map<String,Object> payload) {
        var command=new java.util.LinkedHashMap<>(payload);
        command.put("action","magic_expression");
        return new GameCommandRequest("common.room.dispatch","magic-test",3,9001,1,"known-v1",user,seat,command);
    }
}
