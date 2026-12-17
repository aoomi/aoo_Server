package com.aoo.bcg.mahjong;
import com.aoo.bcg.gamespi.GameCommandRequest;import java.util.List;import java.util.Map;import org.junit.jupiter.api.Test;import static org.junit.jupiter.api.Assertions.*;
final class MahjongAuthoritativeSessionTest{
 @Test void routesCommandsAndHidesOtherHands(){var s=new MahjongAuthoritativeSession(1,10,4,7,new StandardMahjongFamily(StandardMahjongConfig.defaults()));s.bindPlayerOwner(10,true);s.execute(req("common.room.join_req","j1",1,"10",0));s.execute(req("common.room.join_req","j2",2,"11",1));s.execute(req("mahjong.standard.start_req","s",3,"10",0));@SuppressWarnings("unchecked")var seats=(Map<Integer,Object>)s.viewFor(10).get("seats");@SuppressWarnings("unchecked")var own=(Map<String,Object>)seats.get(0);@SuppressWarnings("unchecked")var other=(Map<String,Object>)seats.get(1);assertTrue(((List<?>)own.get("cards")).stream().anyMatch(v->((Number)v).intValue()!=0));assertTrue(((List<?>)other.get("cards")).stream().allMatch(v->((Number)v).intValue()==0));assertThrows(SecurityException.class,()->s.execute(req("mahjong.standard.draw_req","d",4,"11",0)));}
 @Test void startUsesSharedDealerAndDealInvariants(){var s=new MahjongAuthoritativeSession(2,20,4,9,new StandardMahjongFamily(StandardMahjongConfig.defaults()),"rules-v");s.bindPlayerOwner(20,true);s.execute(reqForVersion(2,"rules-v","common.room.join_req","j1",1,"20",0));s.execute(reqForVersion(2,"rules-v","common.room.join_req","j2",2,"21",1));s.execute(reqForVersion(2,"rules-v","mahjong.standard.start_req","s",3,"20",0));MahjongState state=(MahjongState)s.authoritativeState().get("state");assertEquals(0,state.currentSeat());assertTrue(state.currentSeatHasDrawn());assertEquals(14,state.hands().get(0).size());assertEquals(13,state.hands().get(1).size());assertEquals(136,state.wall().size()+state.hands().values().stream().mapToInt(List::size).sum());int tile=state.hands().get(0).get(0);s.execute(new GameCommandRequest("mahjong.standard.discard_req","x",4,2,1,"rules-v","20",0,Map.of("tile",tile)));}
 @Test void flowerDealIsReconnectSafeAndReplacementViewIsPrivate()throws Exception{var standard=new StandardMahjongFamily(StandardMahjongConfig.defaults());MahjongRuleFamily flowers=new MahjongRuleFamily(){public String familyCode(){return "flowers";}public MahjongRuleSet<MahjongState>ruleSet(){return standard.ruleSet();}public MahjongTileSet tileSet(String version){return MahjongTileSet.standardWithFlowers(version);}};var s=new MahjongAuthoritativeSession(4,40,4,3,flowers,"flower-v");s.bindPlayerOwner(40,true);s.execute(reqForVersion(4,"flower-v","common.room.join_req","j1",1,"40",0));s.execute(reqForVersion(4,"flower-v","common.room.join_req","j2",2,"41",1));s.execute(reqForVersion(4,"flower-v","mahjong.standard.start_req","s",3,"40",0));var authority=s.authoritativeState();MahjongState state=(MahjongState)authority.get("state");@SuppressWarnings("unchecked")List<Integer>revealed=(List<Integer>)authority.get("openingFlowers");assertFalse(revealed.isEmpty());assertTrue(state.hands().values().stream().flatMap(List::stream).noneMatch(flowers.tileSet("flower-v")::isFlower));assertEquals(144,state.wall().size()+revealed.size()+state.hands().values().stream().mapToInt(List::size).sum());assertEquals(revealed.size(),((List<?>)authority.get("openingReplacements")).size());assertTrue(s.invariantViolations().isEmpty());var mapper=new com.fasterxml.jackson.databind.ObjectMapper();@SuppressWarnings("unchecked")Map<String,Object>json=mapper.readValue(mapper.writeValueAsString(authority),Map.class);var restored=MahjongAuthoritativeSession.restore(json,flowers);assertEquals(authority,restored.authoritativeState());@SuppressWarnings("unchecked")List<MahjongRegionalRules.ReplacementEvent>events=(List<MahjongRegionalRules.ReplacementEvent>)restored.authoritativeState().get("openingReplacements");for(int index=0;index<events.size();index++){var event=events.get(index);long owner=event.seat()==0?40:41,other=event.seat()==0?41:40;@SuppressWarnings("unchecked")List<Map<String,Object>>ownView=(List<Map<String,Object>>)restored.viewFor(owner).get("openingReplacements");@SuppressWarnings("unchecked")List<Map<String,Object>>otherView=(List<Map<String,Object>>)restored.viewFor(other).get("openingReplacements");assertEquals(event.replacementTile(),ownView.get(index).get("replacementTile"));assertEquals(0,otherView.get(index).get("replacementTile"));assertEquals(event.flowerTile(),otherView.get(index).get("flowerTile"));}}
 @Test void rejectsCommandForAnotherRoomOrPlayVersion(){var s=new MahjongAuthoritativeSession(5,50,4,1,new StandardMahjongFamily(StandardMahjongConfig.defaults()),"frozen");assertThrows(IllegalArgumentException.class,()->s.execute(reqForVersion(6,"frozen","common.room.join_req","x",1,"50",0)));assertThrows(IllegalArgumentException.class,()->s.execute(reqForVersion(5,"other","common.room.join_req","x",1,"50",0)));}
 @Test void restoresDatabaseShapedAuthority()throws Exception{var family=new StandardMahjongFamily(StandardMahjongConfig.defaults());var original=new MahjongAuthoritativeSession(3,30,4,17,family);original.bindPlayerOwner(30,true);original.execute(reqFor(3,"common.room.join_req","j1",1,"30",0));original.execute(reqFor(3,"common.room.join_req","j2",2,"31",1));original.execute(reqFor(3,"mahjong.standard.start_req","s",3,"30",0));var mapper=new com.fasterxml.jackson.databind.ObjectMapper();@SuppressWarnings("unchecked")Map<String,Object>saved=mapper.readValue(mapper.writeValueAsString(original.authoritativeState()),Map.class);var restored=MahjongAuthoritativeSession.restore(saved,family);assertEquals(original.authoritativeState(),restored.authoritativeState());assertEquals(original.viewFor(30),restored.viewFor(30));}
 @Test void settlementUsesFrozenVersionAndDetailSurvivesJsonRestore()throws Exception{Map<String,Object>state=Map.of("wall",List.of(),"hands",Map.of(0,List.of(),1,List.of()),"currentSeat",0,"currentSeatHasDrawn",false,"lastDiscard",-1,"lastDiscardSeat",-1,"window",Map.of("candidates",Map.of()),"finished",true,"winnerSeat",0);Map<String,Object>saved=Map.of("roomId",8,"ownerId",80,"seatLimit",2,"seed",1,"playVersion","frozen-v","players",Map.of(0,80,1,81),"state",state,"operationDeadline",com.aoo.bcg.gamespi.time.OperationDeadline.none().toMap());var family=new StandardMahjongFamily(StandardMahjongConfig.defaults());var session=MahjongAuthoritativeSession.restore(saved,family);assertThrows(IllegalArgumentException.class,()->session.settlement(1,"other-v"));session.settlement(1,"frozen-v");var detail=(MahjongRegionalRules.SettlementDetail)session.authoritativeState().get("settlementDetail");assertEquals(Map.of(0,1L,1,-1L),detail.totals());assertEquals("AUTHORITATIVE_ROUND",detail.lines().get(0).source());var mapper=new com.fasterxml.jackson.databind.ObjectMapper();@SuppressWarnings("unchecked")Map<String,Object>json=mapper.readValue(mapper.writeValueAsString(session.authoritativeState()),Map.class);assertEquals(session.authoritativeState(),MahjongAuthoritativeSession.restore(json,family).authoritativeState());}
 @Test void readyIsSeatAuthorizedAndSurvivesAuthorityRestore()throws Exception{var family=new StandardMahjongFamily(StandardMahjongConfig.defaults());var session=new MahjongAuthoritativeSession(9,90,4,1,family);session.execute(reqFor(9,"common.room.join_req","j",1,"90",0));assertThrows(SecurityException.class,()->session.execute(reqFor(9,"common.room.ready_req","bad",2,"91",0)));session.execute(reqFor(9,"common.room.ready_req","ready",3,"90",0));assertEquals(List.of(0),session.authoritativeState().get("readySeats"));var mapper=new com.fasterxml.jackson.databind.ObjectMapper();@SuppressWarnings("unchecked")Map<String,Object>json=mapper.readValue(mapper.writeValueAsString(session.authoritativeState()),Map.class);assertEquals(List.of(0),MahjongAuthoritativeSession.restore(json,family).authoritativeState().get("readySeats"));}
 @Test void settledPlayersContinueIndividuallyAndRestoreBeforeDeterministicNextRound(){var family=new StandardMahjongFamily(StandardMahjongConfig.defaults());Map<String,Object>finished=Map.of("wall",List.of(),"hands",Map.of(0,List.of(),1,List.of()),"currentSeat",0,"currentSeatHasDrawn",false,"lastDiscard",-1,"lastDiscardSeat",-1,"window",Map.of("candidates",Map.of()),"finished",true,"winnerSeat",0);Map<String,Object>saved=new java.util.LinkedHashMap<>();saved.put("roomId",10);saved.put("ownerId",100);saved.put("seatLimit",2);saved.put("seed",41);saved.put("playVersion","v1");saved.put("players",Map.of(0,100,1,101));saved.put("roundNo",1);saved.put("state",finished);saved.put("operationDeadline",com.aoo.bcg.gamespi.time.OperationDeadline.none().toMap());var session=MahjongAuthoritativeSession.restore(saved,family);var first=session.continueRound(100,0);assertTrue(first.changed());assertFalse(first.roundStarted());assertEquals(java.util.Set.of(0),session.continueSeats());var restored=MahjongAuthoritativeSession.restore(session.authoritativeState(),family);assertEquals(java.util.Set.of(0),restored.continueSeats());var second=restored.continueRound(101,1);assertTrue(second.roundStarted());assertEquals(2,restored.roundNo());assertTrue(restored.continueSeats().isEmpty());assertFalse(((MahjongState)restored.authoritativeState().get("state")).finished());var same=MahjongAuthoritativeSession.restore(session.authoritativeState(),family);same.continueRound(101,1);assertEquals(restored.authoritativeState().get("state"),same.authoritativeState().get("state"));assertThrows(SecurityException.class,()->session.continueRound(999,0));}
 @Test void chengdu1001GangCandidatesStayPrivateRestoreAndRejectStaleOrOtherTiles() {
     var family=new StandardMahjongFamily(new StandardMahjongConfig(false,true,true));
     List<Integer> deck=new java.util.ArrayList<>(family.tileSet("v1").createWall());
     List<Integer> own=new java.util.ArrayList<>();for(int i=0;i<4;i++){deck.remove(Integer.valueOf(11));own.add(11);}
     while(own.size()<14)own.add(deck.removeFirst());
     List<Integer> other=new java.util.ArrayList<>();while(other.size()<13)other.add(deck.removeFirst());
     MahjongState round=new MahjongState(deck,Map.of(0,own,1,other),0,true,-1,-1,MahjongOperationWindow.empty(),false,-1,Map.of(),java.util.Set.of(),11,MahjongRegionalRules.OpeningSelections.empty());
     Map<String,Object> saved=new java.util.LinkedHashMap<>();saved.put("roomId",21);saved.put("ownerId",210);saved.put("seatLimit",2);saved.put("seed",1);saved.put("playVersion","v1");saved.put("players",Map.of(0,210,1,211));saved.put("roundNo",1);saved.put("state",round);saved.put("stateVersion",8);saved.put("operationDeadline",com.aoo.bcg.gamespi.time.OperationDeadline.none().toMap());
     var session=MahjongAuthoritativeSession.restore(saved,family,true);
     assertTrue(((List<?>)session.viewFor(210).get("gangCandidates")).contains(Map.of("type",4,"mahjongId",11)));
     assertEquals(List.of(),session.viewFor(211).get("gangCandidates"));
     var restored=MahjongAuthoritativeSession.restore(session.authoritativeState(),family,true);
     assertEquals(session.viewFor(210).get("gangCandidates"),restored.viewFor(210).get("gangCandidates"));
     assertThrows(IllegalStateException.class,()->restored.execute(new GameCommandRequest("mahjong.standard.gang_req","stale",9,21,1,"v1","210",0,Map.of("type",4,"mahjongId",11,"stateVersion",7))));
     assertThrows(IllegalStateException.class,()->restored.execute(new GameCommandRequest("mahjong.standard.gang_req","wrong",10,21,1,"v1","210",0,Map.of("type",4,"mahjongId",19,"stateVersion",8))));
     assertThrows(IllegalArgumentException.class,()->restored.execute(new GameCommandRequest("mahjong.standard.chi_req","chi",11,21,1,"v1","210",0,Map.of())));
     restored.execute(new GameCommandRequest("mahjong.standard.gang_req","valid",12,21,1,"v1","210",0,Map.of("type",4,"mahjongId",11,"stateVersion",8)));
     assertTrue(restored.invariantViolations().isEmpty());
     assertFalse(((List<?>)restored.viewFor(210).get("gangCandidates")).contains(Map.of("type",4,"mahjongId",11)));
 }
 @Test void chengdu1001OpeningProgressExposesOnlySeatBooleansAndPersistsPrivateChoices() {
     var family=new StandardMahjongFamily(new StandardMahjongConfig(false,true,true,false,true));
     var session=new MahjongAuthoritativeSession(22,220,2,7,family,"v1",true);
     session.execute(reqFor(22,"common.room.join_req","j1",1,"220",0));
     session.execute(reqFor(22,"common.room.join_req","j2",2,"221",1));
     session.execute(reqFor(22,"mahjong.standard.ready_req","r1",101,"220",0));
     session.execute(reqFor(22,"mahjong.standard.ready_req","r2",102,"221",1));
     session.execute(reqFor(22,"mahjong.standard.start_req","start",3,"220",0));
     MahjongState state=(MahjongState)session.authoritativeState().get("state");
     List<Integer> first=threeOfOneSuit(state.hands().get(0));
     List<Integer> second=threeOfOneSuit(state.hands().get(1));
     session.execute(new GameCommandRequest("mahjong.standard.exchange_req","e1",4,22,1,"v1","220",0,Map.of("tiles",first)));
     @SuppressWarnings("unchecked")Map<String,Object> publicFirst=(Map<String,Object>)session.viewFor(220).get("openingSelections");
     @SuppressWarnings("unchecked")Map<Integer,Boolean> progress=(Map<Integer,Boolean>)publicFirst.get("exchanges");
     assertEquals(Map.of(0,true,1,false),progress);
     assertEquals(publicFirst,session.viewFor(221).get("openingSelections"));
     assertTrue(progress.values().stream().allMatch(Boolean.class::isInstance));
     assertEquals(first,((MahjongState)session.authoritativeState().get("state")).openingSelections().exchanges().get(0));
     var restored=MahjongAuthoritativeSession.restore(session.authoritativeState(),family,true);
     assertEquals(publicFirst,restored.viewFor(221).get("openingSelections"));
     restored.execute(new GameCommandRequest("mahjong.standard.exchange_req","e2",5,22,1,"v1","221",1,Map.of("tiles",second)));
     assertEquals(Map.of(0,true,1,true),((Map<?,?>)restored.viewFor(220).get("openingSelections")).get("exchanges"));
     restored.execute(new GameCommandRequest("mahjong.standard.dingque_req","q1",6,22,1,"v1","220",0,Map.of("suit","WAN")));
     @SuppressWarnings("unchecked")Map<String,Object> publicMissing=(Map<String,Object>)restored.viewFor(221).get("openingSelections");
     assertEquals(Map.of(0,true,1,false),publicMissing.get("missingSuits"));
     assertEquals(MahjongSuit.WAN,((MahjongState)restored.authoritativeState().get("state")).openingSelections().missingSuits().get(0));
 }
 @Test void aTableRevealsMissingSuitsTogetherOnlyToItsSeatedPlayers() throws Exception {
     var identity=com.aoo.bcg.gamespi.ChengduMahjongIdentity.NUMBERED;
     var profile=MahjongRegionRuntimeProfiles.find(identity.gameCode()).orElseThrow();
     var selected=List.of("WAN","TIAO","TONG");
     for(int seats:List.of(2,3,4)){
         var values=Map.of("10",Map.of("array",List.of(seats,13,51009001,3)),
             "8",Map.of("array",List.of(8)),"7",Map.of("array",List.of(4)),
             "2",Map.of("array",List.of(2)),"1",Map.of("array",List.of(2)),"52",Map.of("array",List.of(15)));
         var table=Map.<String,Object>of("chengduReferenceRules",Map.of(
             "source",MahjongRuleConfig.SOURCE,"gameId",identity.gameId(),"valuesByType",values,
             "definitions",Map.of("51009001",Map.of("array",java.util.stream.IntStream.range(0,27).boxed().toList()))));
         int room=77, owner=179;
         var rules=new ProfiledMahjongRuleFamily(profile,table);
         var state=new MahjongAuthoritativeSession(room,owner,seats,231,rules,identity.playVersion(),true,table);
         int sequence=0;
         for(int seat=0;seat<seats;seat++){
             var player=Integer.toString(owner+seat);
             state.execute(reqForVersion(room,identity.playVersion(),"common.room.join_req","join-"+seat,++sequence,player,seat));
             state.execute(reqForVersion(room,identity.playVersion(),"mahjong.standard.ready_req","ready-"+seat,++sequence,player,seat));
         }
         state.execute(reqForVersion(room,identity.playVersion(),"mahjong.standard.start_req","start",++sequence,Integer.toString(owner),0));
         Map<Integer,String> expected=new java.util.LinkedHashMap<>();
         for(int seat=0;seat<seats;seat++){
             for(int viewer=0;viewer<seats;viewer++){
                 var before=state.viewFor(owner+viewer);
                 assertEquals("DINGQUE",before.get("openingPhase"));
                 assertFalse(before.containsKey("revealedMissingSuits"));
                 var publicProgress=(Map<?,?>)((Map<?,?>)before.get("openingSelections")).get("missingSuits");
                 assertEquals(seats,publicProgress.size());
                 assertTrue(publicProgress.values().stream().allMatch(Boolean.class::isInstance));
                 assertEquals(seat,publicProgress.values().stream().filter(Boolean.TRUE::equals).count());
             }
             String suit=selected.get(seat%selected.size());
             state.execute(new GameCommandRequest("mahjong.standard.dingque_req","que-"+seat,++sequence,
                  room,1,identity.playVersion(),Integer.toString(owner+seat),seat,Map.of("suit",suit)));
             expected.put(seat,suit);
         }
         for(int viewer=0;viewer<seats;viewer++){
             var reveal=state.viewFor(owner+viewer);
             assertEquals("PLAYING",reveal.get("openingPhase"));
             assertEquals(expected,reveal.get("revealedMissingSuits"));
         }
         assertFalse(state.viewFor(0).containsKey("revealedMissingSuits"));
         var mapper=new com.fasterxml.jackson.databind.ObjectMapper();
         @SuppressWarnings("unchecked") Map<String,Object> saved=mapper.readValue(mapper.writeValueAsBytes(state.authoritativeState()),Map.class);
         assertEquals(expected,MahjongAuthoritativeSession.restore(saved,rules,true,table)
             .viewFor(owner).get("revealedMissingSuits"));
     }
 }
 private static List<Integer> threeOfOneSuit(List<Integer> hand){
     for(int suit=1;suit<=3;suit++){
         final int chosen=suit;
         List<Integer> tiles=hand.stream().filter(tile->tile/10==chosen).limit(3).toList();
         if(tiles.size()==3)return tiles;
     }
     throw new AssertionError("no three suited tiles in dealt hand");
 }
 private static GameCommandRequest req(String id,String request,long seq,String player,int seat){return new GameCommandRequest(id,request,seq,1,1,"v1",player,seat,Map.of());}
 private static GameCommandRequest reqFor(long room,String id,String request,long seq,String player,int seat){return new GameCommandRequest(id,request,seq,room,1,"v1",player,seat,Map.of());}
 private static GameCommandRequest reqForVersion(long room,String version,String id,String request,long seq,String player,int seat){return new GameCommandRequest(id,request,seq,room,1,version,player,seat,Map.of());}
}
