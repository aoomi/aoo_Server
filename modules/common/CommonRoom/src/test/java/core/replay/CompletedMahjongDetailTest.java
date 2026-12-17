package core.replay;
import com.aoo.bcg.gamespi.ChengduMahjongIdentity;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CompletedMahjongDetailTest {
    static final ObjectMapper JSON=new ObjectMapper();
    static final ChengduMahjongIdentity GAME=ChengduMahjongIdentity.HISTORICAL;
    // Redacted early-dissolved room fixture: genuine-verified shape 1/8,
    // three seats [7,4,10], nested PENG/GANG, and raw hundredths score.
    // Tile values here are declared synthetic; no archive from another viewer is copied.
    static final String FRAME="""
        {"gameId":1001,"gameCode":"chengdu1001","playVersion":"chengdu1001-v1.0.0",
         "roomId":917594,"roundNo":1,"totalRounds":8,"stateVersion":163,
         "started":true,"finished":true,"roundScored":true,"phase":"SETTLED","scoreScale":100,
         "seats":{"0":{"playerId":101,"cardCount":7,"cards":[11,12,13,14,15,16,17],"privateVoice":"omit-me"},
                  "1":{"playerId":102,"cardCount":4,"cards":[28,29,31,32],"clubWallet":777777},
                  "2":{"playerId":103,"cardCount":10,"cards":[11,12,13,14,15,16,17,18,19,21]}},
         "melds":{"0":[{"operation":"PENG","tiles":[22,22,22],"sourceSeat":2},{"operation":"PENG","tiles":[23,23,23],"sourceSeat":2}],
                  "1":[{"operation":"GANG","tiles":[24,24,24,24],"sourceSeat":1},{"operation":"PENG","tiles":[25,25,25],"sourceSeat":0},
                       {"operation":"PENG","tiles":[26,26,26],"sourceSeat":2}],"2":[{"operation":"PENG","tiles":[27,27,27],"sourceSeat":1}]},
         "winningOrder":[],"futureDrawWall":[11,12],"internal":true}
        """;
    private static final String SCORES="{\"entries\":[{\"playerId\":101,\"scoreDelta\":100},{\"playerId\":102,\"scoreDelta\":-200},{\"playerId\":103,\"scoreDelta\":100}]}";
    private ObjectNode frame()throws Exception{return (ObjectNode)JSON.readTree(FRAME);}
    private CompletedMahjongDetail.Cards shape(ObjectNode frame,long viewer,int round)throws Exception{
        return CompletedMahjongDetail.project(frame,viewer,917594,round,GAME,JSON.readTree(SCORES));
    }
    @Test void exactAllowedSettlementShapeAndNoPrivateFrameFields()throws Exception{
        var cards=shape(frame(),102,1);
        assertEquals(8,cards.totalRounds());
        assertEquals(100,cards.scoreScale());
        assertEquals(java.util.List.of(7,4,10),cards.seats().stream().map(seat->seat.handTiles().size()).toList());
        assertTrue(cards.seats().get(1).melds().getFirst().concealed());
        assertEquals(java.util.List.of(24,24,24,24),cards.seats().get(1).melds().getFirst().tiles());
        var out=JSON.writeValueAsString(cards);
        for(String hidden:new String[]{"privateVoice","clubWallet","futureDrawWall","internal","events","lastDraw"})assertFalse(out.contains(hidden),hidden);
    }
    @Test void spectatorAndUnscoredInterruptedSetGetNoCards()throws Exception{
        assertNull(shape(frame(),999,1));
        assertNull(shape(frame(),102,2));
        var f=frame();f.put("roundNo",2);f.put("roundScored",false);f.put("dissolved",true);
        assertNull(shape(f,102,2));
    }
    @Test void masksRemainMaskedAndOtherTerminalCardsRemainUsable()throws Exception{
        var f=frame();
        var masked=(ObjectNode)f.path("seats").path("0");
        masked.putArray("cards").add(0).add(0).add(0).add(0).add(0).add(0).add(0);
        var gang=(ObjectNode)f.path("melds").path("1").get(0);
        gang.putArray("tiles").add(0).add(0).add(0).add(0);
        var cards=shape(f,102,1);
        assertNull(cards.seats().getFirst().handTiles());
        assertEquals(2,cards.seats().get(1).melds().size());
        assertEquals(10,cards.seats().getLast().handTiles().size());
    }
    @Test void identityAndRosterMustMatch()throws Exception{
        var f=frame();f.put("roomId",917595);assertNull(shape(f,102,1));
        f=frame();((ObjectNode)f.path("seats").path("2")).put("playerId",102);assertNull(shape(f,102,1));
        f=frame();f.put("scoreScale",10);assertNull(shape(f,102,1).scoreScale());
        f=frame();f.put("gameCode","future-tag");assertNull(shape(f,102,1));
    }
}
