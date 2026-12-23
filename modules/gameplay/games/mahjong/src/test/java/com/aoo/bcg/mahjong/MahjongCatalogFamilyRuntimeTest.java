package com.aoo.bcg.mahjong;

import com.aoo.bcg.gamespi.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.stream.Collectors;
import static org.junit.jupiter.api.Assertions.*;

class MahjongCatalogFamilyRuntimeTest {
    @Test void chengduReferenceFirstRoundRequiresExplicitSeatedReadyEvenAfterReconnect() {
        var profile=MahjongRegionRuntimeProfiles.find("mahjong1000").orElseThrow();
        var provider=(CatalogMahjongFamilyProvider)MahjongCatalogRuntimeRegistry.providerFor(descriptor(profile)).orElseThrow();
        long roomId=100108L;
        var rows=Map.of(
                "10",Map.of("array",List.of(2,7,520045,2)),
                "8",Map.of("array",List.of(8,3)),
                "7",Map.of("array",List.of(4)),
                "2",Map.of("array",List.of(2)),
                "1",Map.of("array",List.of(1)),
                "52",Map.of("array",List.of(10)));
        var references=Map.of("source",MahjongRuleConfig.SOURCE,"gameId",1000,
                "valuesByType",rows,"definitions",Map.of("520045",
                Map.of("array",java.util.stream.IntStream.range(0,18).boxed().toList())));
        var session=(CatalogMahjongFamilySession)provider.createAuthoritativeSession(new RoomCreationContext(roomId,10,
                RulePayload.copyOf(Map.of("playerNum",2,"setCount",8,"autoReady",true,
                        "mahjongReferenceRules",references)))).orElseThrow();

        session.execute(commandRound(profile,roomId,1,0,0,10,"join",Map.of()));
        session.execute(commandRound(profile,roomId,2,0,1,20,"join",Map.of()));
        var restored=(CatalogMahjongFamilySession)provider.restoreAuthoritativeSession(session.authoritativeState()).orElseThrow();
        for(boolean personal:List.of(false,true)) {
            var copy=(CatalogMahjongFamilySession)provider.restoreAuthoritativeSession(session.authoritativeState()).orElseThrow();
            copy.bindPlayerOwner(10,personal);
            long before=copy.stateVersion();
            assertThrows(IllegalStateException.class,()->copy.releaseWaitingSeats(Map.of(0,20L)));
            copy.releaseWaitingSeats(Map.of(1,20L));
            assertEquals(Map.of(0,10L),copy.waitingSeats());
            assertEquals(before+1,copy.stateVersion());
            assertThrows(IllegalStateException.class,()->copy.releaseWaitingSeats(Map.of(1,20L)));
            copy.releaseWaitingSeats(Map.of(0,10L));
            assertEquals(Map.of(),copy.authoritativeState().get("players"));
            assertEquals(10L,copy.authoritativeState().get("ownerId"));
            assertFalse(copy.isTerminal());
            var empty=provider.restoreAuthoritativeSession(copy.authoritativeState()).orElseThrow();
            assertEquals(Map.of(),empty.authoritativeState().get("players"));
        }
        long waitingVersion=restored.stateVersion();
        restored.execute(new GameCommandRequest("common.room.join_req","reconnect-seat-1",3,
                roomId,0,descriptor(profile).version(),"20",1,Map.of()));
        assertFalse(restored.tickLifecycle(java.time.Instant.parse("2030-01-01T12:00:00Z")));
        assertEquals(waitingVersion,restored.stateVersion());
        restored.bindPlayerOwner(10,true);
        assertEquals(List.of(),restored.viewFor(10).get("readySeats"));
        assertEquals("WAITING",restored.authoritativeState().get("roomState"));
        assertThrows(IllegalArgumentException.class,()->restored.execute(
                commandRound(profile,roomId,4,2,0,10,"ready",Map.of())));
        assertThrows(SecurityException.class,()->restored.execute(
                commandRound(profile,roomId,5,0,1,10,"ready",Map.of())));
        assertThrows(IllegalStateException.class,()->restored.execute(
                commandRound(profile,roomId,6,0,0,10,"start",Map.of())));
        assertEquals(waitingVersion,restored.stateVersion());

        restored.execute(new GameCommandRequest("common.room.ready_req","ready-owner",7,
                roomId,0,descriptor(profile).version(),"10",0,Map.of()));
        assertEquals(waitingVersion+1,restored.stateVersion());
        assertEquals(List.of(0),restored.viewFor(20).get("readySeats"));
        assertThrows(IllegalStateException.class,()->restored.execute(
                commandRound(profile,roomId,8,0,0,10,"start",Map.of())));
        restored.execute(commandRound(profile,roomId,9,0,1,20,"ready",Map.of()));
        assertThrows(SecurityException.class,()->restored.execute(
                commandRound(profile,roomId,10,0,1,10,"start",Map.of())));
        assertThrows(SecurityException.class,()->restored.execute(
                commandRound(profile,roomId,11,0,1,20,"start",Map.of())));
        assertThrows(IllegalArgumentException.class,()->restored.execute(
                commandRound(profile,roomId,12,2,0,10,"start",Map.of())));
        restored.execute(commandRound(profile,roomId,13,0,0,10,"start",Map.of()));
        assertTrue(restored.waitingSeats().isEmpty());
        assertThrows(IllegalStateException.class,()->restored.releaseWaitingSeats(Map.of(0,10L)));
        long startedVersion=restored.stateVersion();
        assertEquals(1,restored.viewFor(10).get("roundNo"));
        assertEquals("PLAYING",restored.authoritativeState().get("roomState"));
        assertThrows(IllegalStateException.class,()->restored.execute(
                commandRound(profile,roomId,14,0,0,10,"ready",Map.of())));
        assertThrows(IllegalStateException.class,()->restored.execute(
                commandRound(profile,roomId,15,1,0,10,"start",Map.of())));
        assertEquals(startedVersion,restored.stateVersion());
    }

    @Test void chengduCompatibilityRoomCannotStartWithOnlySomeConfiguredSeats() {
        var profile=MahjongRegionRuntimeProfiles.find("mahjong1000").orElseThrow();
        var provider=(CatalogMahjongFamilyProvider)MahjongCatalogRuntimeRegistry.providerFor(descriptor(profile)).orElseThrow();
        long roomId=100109L;
        var session=provider.createAuthoritativeSession(new RoomCreationContext(roomId,10,
                RulePayload.copyOf(Map.of("playerNum",3,"setCount",8,"shuffleSeed",31)))).orElseThrow();
        session.execute(command(profile,roomId,1,0,10,"join",Map.of()));
        session.execute(command(profile,roomId,2,1,20,"join",Map.of()));
        session.execute(command(profile,roomId,3,0,10,"ready",Map.of()));
        session.execute(command(profile,roomId,4,1,20,"ready",Map.of()));
        assertThrows(IllegalStateException.class,()->session.execute(
                command(profile,roomId,5,0,10,"start",Map.of())));
        session.execute(command(profile,roomId,6,2,30,"join",Map.of()));
        assertThrows(IllegalStateException.class,()->session.execute(
                command(profile,roomId,7,0,10,"start",Map.of())));
        session.execute(command(profile,roomId,8,2,30,"ready",Map.of()));
        session.execute(command(profile,roomId,9,0,10,"start",Map.of()));
        assertEquals(1,session.viewFor(10).get("roundNo"));
        assertEquals("PLAYING",session.viewFor(10).get("phase"));
    }

    @Test void chengduSharedSocialUsesRealSeatedMembersAndNeverMutatesGameVersion() {
        var profile=MahjongRegionRuntimeProfiles.find("mahjong1000").orElseThrow();
        var provider=MahjongCatalogRuntimeRegistry.providerFor(descriptor(profile)).orElseThrow();
        var roomId=100188L;
        var session=provider.createAuthoritativeSession(new RoomCreationContext(roomId,10,
                RulePayload.copyOf(Map.of("playerNum",3,"setCount",8)))).orElseThrow();
        session.execute(command(profile,roomId,1,0,10,"join",Map.of()));
        session.execute(command(profile,roomId,2,1,20,"join",Map.of()));
        session.execute(command(profile,roomId,3,2,30,"join",Map.of()));
        long before=session.stateVersion();
        var roster=session.roomSocialRoster(session.authoritativeState());
        assertEquals(Map.of(0,10L,1,20L,2,30L),roster.occupied());
        assertTrue(roster.observers().isEmpty());
        var req=new GameCommandRequest("common.room.dispatch","cd-social",4,roomId,0,
                descriptor(profile).version(),"10",0,Map.of("action","magic_expression","targetSeatId",1,"expressionId",1));
        var result=RoomSocialDispatch.accept(RoomSocialDispatch.Action.MAGIC_EXPRESSION,req,roster);
        assertEquals(Set.of(20L),result.roomSocialDelivery().recipients());
        assertEquals(before,session.stateVersion());
    }

    @Test void roomFactoryCarriesExplicitSnapshotMetadataSource() {
        MahjongRegionRuntimeProfile profile=MahjongRegionRuntimeProfiles.all().stream()
                .filter(item->item.gameId()==1000).findFirst().orElseThrow();
        CatalogMahjongFamilyProvider provider=(CatalogMahjongFamilyProvider)MahjongCatalogRuntimeRegistry
                .providerFor(descriptor(profile)).orElseThrow();
        var source=new RoomSnapshotMetadataSource(7L,"a".repeat(64),"b".repeat(64),
                "card-v1","events-v1","protocol-v1","snapshot-v1",11L,"CN-SC","c".repeat(64));
        var room=provider.roomFactory().create(new RoomCreationContext(100190,10,
                RulePayload.copyOf(Map.of("playerNum",2,"setCount",1)),null,source));
        assertSame(source,room.requireRoomSnapshotMetadataSource());
    }

    @Test void configuredMahjongRejectsChiAndStaleGangAtPublicDispatch() {
        MahjongRegionRuntimeProfile profile=MahjongRegionRuntimeProfiles.all().stream()
                .filter(item->item.gameId()==1000).findFirst().orElseThrow();
        CatalogMahjongFamilyProvider provider=(CatalogMahjongFamilyProvider)MahjongCatalogRuntimeRegistry
                .providerFor(descriptor(profile)).orElseThrow();
        AuthoritativeGameSession session=provider.roomFactory().create(new RoomCreationContext(100191,10,
                RulePayload.copyOf(Map.of("playerNum",2,"setCount",1)))).requireAuthoritativeSession();
        long before=session.stateVersion();
        assertThrows(IllegalArgumentException.class,()->session.execute(command(profile,100191,1,0,10,"chi",Map.of())));
        assertEquals(before,session.stateVersion());
        assertThrows(IllegalStateException.class,()->session.execute(command(profile,100191,2,0,10,"gang",
                Map.of("type",4,"mahjongId",11,"stateVersion",before-1))));
        assertEquals(before,session.stateVersion());
        assertEquals(List.of(),session.viewFor(10).get("gangCandidates"));
    }
    @Test void all364ProfilesRouteThroughFiveFamilyEntriesAndTwoMissingSourcesStayBlocked() {
        assertEquals(364,MahjongCatalogRuntimeRegistry.profileCount());
        assertEquals(362,MahjongCatalogRuntimeRegistry.runnableProfileCount());
        assertEquals(Set.of("mahjong:standard","mahjong:lai-zi","mahjong:tui-dao-hu","mahjong:xue-zhan","mahjong:xue-liu"),MahjongCatalogRuntimeRegistry.registeredFamilies());
        int runnable=0,blocked=0;
        for(var profile:MahjongRegionRuntimeProfiles.all()){
            var provider=MahjongCatalogRuntimeRegistry.providerFor(descriptor(profile));
            if(profile.sourceAvailable()){
                runnable++;
                CatalogMahjongFamilyProvider family=assertInstanceOf(CatalogMahjongFamilyProvider.class,provider.orElseThrow());
                assertEquals(profile.family(),family.profile().family());
                assertEquals(profile.configSchemaHash(),family.defaultConfiguration().get("configSchemaHash"));
                assertTrue(family.ruleComponents().size()>=1+profile.ruleComponents().size()+profile.lifecycleComponents().size());
            } else {blocked++;assertTrue(provider.isEmpty());assertTrue(Set.of("caooszmj","dlaoomj").contains(profile.code()));}
        }
        assertEquals(362,runnable);assertEquals(2,blocked);
    }

    @Test void eachOfFiveFamiliesPassesOneSharedNineStageLifecycle() {
        Map<String,MahjongRegionRuntimeProfile> representative=MahjongRegionRuntimeProfiles.all().stream().filter(MahjongRegionRuntimeProfile::sourceAvailable)
                .collect(Collectors.toMap(MahjongRegionRuntimeProfile::family,p->p,(a,b)->a,LinkedHashMap::new));
        assertEquals(5,representative.size());
        long roomSeed=70000;
        for(var profile:representative.values()) runNineStages(profile,++roomSeed);
    }

    @Test void mahjongMatchSettlementSurvivesRestoreAndExposesBootstrapTriggerFields() {
        MahjongRegionRuntimeProfile profile=MahjongRegionRuntimeProfiles.all().stream()
                .filter(item->item.gameId()==1000).findFirst().orElseThrow();
        CatalogMahjongFamilyProvider provider=(CatalogMahjongFamilyProvider)MahjongCatalogRuntimeRegistry
                .providerFor(descriptor(profile)).orElseThrow();
        GameRoomHandle room=provider.roomFactory().create(new RoomCreationContext(100101,10,
                RulePayload.copyOf(Map.of("playerNum",2,"shuffleSeed",7,"setCount",2))));
        Map<String,Object> state=new LinkedHashMap<>(room.requireAuthoritativeSession().authoritativeState());
        assertEquals(false,state.get("roundScored"));
        assertFalse(state.containsKey("roundScoreDelta"));
        MahjongMatchSettlementState match=new MahjongMatchSettlementState(2);
        match.record(100101,1,"finish-round-1",Map.of(10L,4L,20L,-4L));
        state.put("mahjongMatchSettlement",match.snapshot());
        state.put("phase","SETTLED");
        state.put("roundNo",1); state.put("completedRounds",1);
        Map<String,Object> coreState=new LinkedHashMap<>(map(state.get("mahjongAuthority")));
        coreState.put("roundNo",1);
        state.put("mahjongAuthority",coreState);

        AuthoritativeGameSession restored=provider.restoreAuthoritativeSession(state).orElseThrow();
        Map<String,Object> authority=restored.authoritativeState();
        assertEquals(1,authority.get("roundNo"));
        assertEquals(true,authority.get("roundScored"));
        assertEquals(Map.of(10L,4L,20L,-4L),authority.get("roundScoreDelta"));
        assertEquals(false,authority.get("roomFinished"));
        assertEquals(Map.of(10L,4L,20L,-4L),authority.get("totalScore"));
        assertEquals(Map.of(10L,4L,20L,-4L),restored.viewFor(10).get("roundScoreDelta"));
        assertEquals(authority,provider.restoreAuthoritativeSession(authority).orElseThrow().authoritativeState());
        SettlementPayload settlement=provider.settlementProvider().orElseThrow()
                .settle(new GameRoomHandle(100101,profile.gameId(),descriptor(profile).version(),restored),1);
        assertEquals(Map.of(10L,4L,20L,-4L),settlement.scoreDelta());
    }

    @Test void nonMahjongViewerDoesNotExposeMahjongRoundSettlementProjection() {
        MahjongRegionRuntimeProfile profile=MahjongRegionRuntimeProfiles.all().stream()
                .filter(item->item.sourceAvailable()&&item.gameId()!=1000).findFirst().orElseThrow();
        CatalogMahjongFamilyProvider provider=(CatalogMahjongFamilyProvider)MahjongCatalogRuntimeRegistry
                .providerFor(descriptor(profile)).orElseThrow();
        GameRoomHandle room=provider.roomFactory().create(new RoomCreationContext(51701,10,
                RulePayload.copyOf(Map.of("playerNum",2,"shuffleSeed",7))));

        Map<String,Object> view=room.requireAuthoritativeSession().viewFor(10);
        Map<String,Object> authority=room.requireAuthoritativeSession().authoritativeState();
        assertFalse(view.containsKey("roundScoreDelta"));
        assertFalse(authority.containsKey("roundScoreDelta"));
        assertFalse(view.containsKey("roundScored"));
        assertFalse(authority.containsKey("roundScored"));
    }

    @Test void configuredMahjongOnlyMigratesUnfinishedSnapshotsWithoutMatchState() {
        MahjongRegionRuntimeProfile profile=MahjongRegionRuntimeProfiles.all().stream()
                .filter(item->item.gameId()==1000).findFirst().orElseThrow();
        CatalogMahjongFamilyProvider provider=(CatalogMahjongFamilyProvider)MahjongCatalogRuntimeRegistry
                .providerFor(descriptor(profile)).orElseThrow();
        GameRoomHandle room=provider.roomFactory().create(new RoomCreationContext(100102,10,
                RulePayload.copyOf(Map.of("playerNum",2,"setCount",2))));
        Map<String,Object> legacy=new LinkedHashMap<>(room.requireAuthoritativeSession().authoritativeState());
        legacy.remove("mahjongMatchSettlement");
        assertEquals(0,provider.restoreAuthoritativeSession(legacy).orElseThrow().authoritativeState().get("roundNo"));
        Map<String,Object> finishedLegacy=new LinkedHashMap<>(legacy);
        Map<String,Object> authority=new LinkedHashMap<>(map(legacy.get("mahjongAuthority")));
        authority.put("state",Map.of("finished",true));
        finishedLegacy.put("mahjongAuthority",authority);
        assertThrows(IllegalArgumentException.class,
                ()->provider.restoreAuthoritativeSession(finishedLegacy).orElseThrow());
    }

    @Test void configuredMahjongContinueIsIdempotentRestorableAndStartsNextRoundOnlyAfterAllPlayers() throws Exception {
        MahjongRegionRuntimeProfile profile=MahjongRegionRuntimeProfiles.all().stream().filter(item->item.gameId()==1000).findFirst().orElseThrow();
        CatalogMahjongFamilyProvider provider=(CatalogMahjongFamilyProvider)MahjongCatalogRuntimeRegistry.providerFor(descriptor(profile)).orElseThrow();
        long roomId=100103;
        GameRoomHandle room=provider.roomFactory().create(new RoomCreationContext(roomId,10,RulePayload.copyOf(Map.of("playerNum",2,"shuffleSeed",31,"setCount",2))));
        GameCommandHandler handler=provider.commandHandler().orElseThrow();
        handler.handle(room,command(profile,roomId,1,0,10,"join",Map.of()));
        handler.handle(room,command(profile,roomId,2,1,20,"join",Map.of()));
        handler.handle(room,command(profile,roomId,101,0,10,"ready",Map.of()));
        handler.handle(room,command(profile,roomId,102,1,20,"ready",Map.of()));
        handler.handle(room,command(profile,roomId,3,0,10,"start",Map.of()));
        Map<String,Object> settled=finishedState(room.requireAuthoritativeSession().authoritativeState());
        MahjongMatchSettlementState match=new MahjongMatchSettlementState(2);
        match.record(roomId,1,"settled-1",Map.of(10L,4L,20L,-4L));
        settled.put("mahjongMatchSettlement",match.snapshot());
        settled.put("phase","SETTLED");
        settled.put("roundNo",1); settled.put("completedRounds",1);
        var badPhase=new LinkedHashMap<>(settled);
        badPhase.put("phase","PLAYING");
        assertThrows(IllegalArgumentException.class,()->provider.restoreAuthoritativeSession(badPhase));
        badPhase.remove("phase");
        assertEquals("SETTLED",provider.restoreAuthoritativeSession(badPhase).orElseThrow().authoritativeState().get("phase"));
        AuthoritativeGameSession session=provider.restoreAuthoritativeSession(settled).orElseThrow();

        session.execute(command(profile,roomId,4,0,10,"continue",Map.of()));
        assertEquals(List.of(0),session.viewFor(10).get("continueSeats"));
        assertEquals("SETTLED",session.authoritativeState().get("phase"));
        long afterFirst=session.stateVersion();
        var partialMapper=new com.fasterxml.jackson.databind.ObjectMapper();
        @SuppressWarnings("unchecked") Map<String,Object> partialJson=partialMapper.readValue(partialMapper.writeValueAsString(session.authoritativeState()),Map.class);
        AuthoritativeGameSession restored=provider.restoreAuthoritativeSession(partialJson).orElseThrow();
        assertEquals(List.of(0),restored.viewFor(10).get("continueSeats"));
        restored.execute(command(profile,roomId,4,0,10,"continue",Map.of()));
        assertEquals(afterFirst,restored.stateVersion());
        assertEquals(List.of(0),restored.viewFor(10).get("continueSeats"));
        assertThrows(IllegalArgumentException.class,()->restored.execute(command(profile,roomId,4,1,20,"continue",Map.of())));
        assertThrows(IllegalArgumentException.class,()->restored.execute(command(profile,roomId,4,0,20,"continue",Map.of())));
        assertThrows(IllegalArgumentException.class,()->restored.execute(new GameCommandRequest("mahjong."+profile.code()+".dispatch",profile.code()+4,4,roomId,2,descriptor(profile).version(),"10",0,Map.of("action","continue","payload",Map.of()))));
        assertThrows(IllegalArgumentException.class,()->restored.execute(new GameCommandRequest("mahjong."+profile.code()+".dispatch",profile.code()+4,4,roomId+1,1,descriptor(profile).version(),"10",0,Map.of("action","continue","payload",Map.of()))));
        assertThrows(IllegalArgumentException.class,()->restored.execute(new GameCommandRequest("mahjong."+profile.code()+".dispatch",profile.code()+4,4,roomId,1,"wrong-version","10",0,Map.of("action","continue","payload",Map.of()))));
        assertThrows(SecurityException.class,()->restored.execute(command(profile,roomId,40,0,99,"continue",Map.of())));

        restored.execute(command(profile,roomId,5,1,20,"continue",Map.of()));
        Map<String,Object> authority=restored.authoritativeState();
        assertEquals("PLAYING",authority.get("phase"));
        assertEquals(List.of(),restored.viewFor(10).get("continueSeats"));
        assertEquals(2,restored.viewFor(10).get("roundNo"));
        assertEquals(false,restored.viewFor(10).get("roundScored"));
        assertFalse(restored.viewFor(10).containsKey("roundScoreDelta"));
        assertEquals(1,restored.viewFor(10).get("completedRounds"));
        assertEquals(2,map(authority.get("mahjongAuthority")).get("roundNo"));
        assertFalse(((MahjongState)map(authority.get("mahjongAuthority")).get("state")).finished());
        var lost=new LinkedHashMap<>(restored.authoritativeState());
        lost.remove("mahjongMatchSettlement");
        assertThrows(IllegalArgumentException.class,()->provider.restoreAuthoritativeSession(lost));
        lost.put("mahjongMatchSettlement",new MahjongMatchSettlementState(((Number)lost.get("totalRounds")).intValue()).snapshot());
        assertThrows(IllegalArgumentException.class,()->provider.restoreAuthoritativeSession(lost));
        assertTrue(provider.restoreAuthoritativeSession(restored.authoritativeState()).isPresent());
        long afterStart=restored.stateVersion();
        restored.execute(command(profile,roomId,5,1,20,"continue",Map.of()));
        assertEquals(afterStart,restored.stateVersion());

        Map<String,Object> roundTwoSettled=finishedState(restored.authoritativeState());
        MahjongMatchSettlementState twoRounds=MahjongMatchSettlementState.restore(roundTwoSettled.get("mahjongMatchSettlement"));
        twoRounds.record(roomId,2,"settled-2",Map.of(10L,-2L,20L,2L));
        roundTwoSettled.put("mahjongMatchSettlement",twoRounds.snapshot());
        roundTwoSettled.put("phase","SETTLED");
        roundTwoSettled.put("roundNo",2); roundTwoSettled.put("completedRounds",2);
        AuthoritativeGameSession objectRestored=provider.restoreAuthoritativeSession(roundTwoSettled).orElseThrow();
        assertEquals(2,objectRestored.viewFor(10).get("roundNo"));
        assertEquals(true,objectRestored.viewFor(10).get("roundScored"));
        assertEquals(Map.of(10L,-2L,20L,2L),objectRestored.viewFor(10).get("roundScoreDelta"));
        assertEquals(Map.of(10L,2L,20L,-2L),objectRestored.viewFor(10).get("totalScore"));
        assertEquals(2,objectRestored.viewFor(10).get("completedRounds"));
        assertEquals(true,objectRestored.viewFor(10).get("roomFinished"));

        var mapper=new com.fasterxml.jackson.databind.ObjectMapper();
        @SuppressWarnings("unchecked") Map<String,Object> jsonSnapshot=mapper.readValue(mapper.writeValueAsString(roundTwoSettled),Map.class);
        AuthoritativeGameSession jsonRestored=provider.restoreAuthoritativeSession(jsonSnapshot).orElseThrow();
        assertEquals(objectRestored.authoritativeState(),jsonRestored.authoritativeState());
        assertEquals(objectRestored.viewFor(20),jsonRestored.viewFor(20));
    }

    @Test void configuredMahjongV2CatalogCommandsAuthoritativelySettleTwoConsecutiveRounds() throws Exception {
        MahjongRegionRuntimeProfile profile=MahjongRegionRuntimeProfiles.all().stream().filter(item->item.gameId()==1000).findFirst().orElseThrow();
        CatalogMahjongFamilyProvider provider=(CatalogMahjongFamilyProvider)MahjongCatalogRuntimeRegistry.providerFor(descriptor(profile)).orElseThrow();
        long roomId=100106;
        GameRoomHandle room=provider.roomFactory().create(new RoomCreationContext(roomId,10,RulePayload.copyOf(Map.of("playerNum",2,"shuffleSeed",31,"setCount",2))));
        AuthoritativeGameSession session=room.requireAuthoritativeSession();
        session.execute(commandRound(profile,roomId,1,1,0,10,"join",Map.of()));
        session.execute(commandRound(profile,roomId,2,1,1,20,"join",Map.of()));
        session.execute(commandRound(profile,roomId,101,0,0,10,"ready",Map.of()));
        session.execute(commandRound(profile,roomId,102,0,1,20,"ready",Map.of()));
        session.execute(commandRound(profile,roomId,3,1,0,10,"start",Map.of()));

        long sequence=MahjongTableLifecycleTest.playRoundToSettlement(session,profile,roomId,1,4);
        assertEquals("SETTLED",session.authoritativeState().get("phase"));
        assertEquals(1,session.viewFor(10).get("roundNo"));
        assertEquals(true,session.viewFor(10).get("roundScored"));
        @SuppressWarnings("unchecked") Map<Long,Long> firstDelta=(Map<Long,Long>)session.viewFor(10).get("roundScoreDelta");

        session.execute(commandRound(profile,roomId,sequence++,1,0,10,"continue",Map.of()));
        session.execute(commandRound(profile,roomId,sequence++,1,1,20,"continue",Map.of()));
        assertEquals("PLAYING",session.authoritativeState().get("phase"));
        assertEquals(2,session.viewFor(10).get("roundNo"));
        assertEquals(false,session.viewFor(10).get("roundScored"));

        MahjongTableLifecycleTest.playRoundToSettlement(session,profile,roomId,2,sequence);
        Map<String,Object> finalView=session.viewFor(10);
        assertEquals("SETTLED",session.authoritativeState().get("phase"));
        assertEquals(2,finalView.get("roundNo"));
        assertEquals(true,finalView.get("roundScored"));
        assertEquals(2,finalView.get("completedRounds"));
        assertEquals(true,finalView.get("roomFinished"));
        @SuppressWarnings("unchecked") Map<Long,Long> secondDelta=(Map<Long,Long>)finalView.get("roundScoreDelta");
        @SuppressWarnings("unchecked") Map<Long,Long> total=(Map<Long,Long>)finalView.get("totalScore");
        assertEquals(firstDelta.get(10L)+secondDelta.get(10L),total.get(10L));
        assertEquals(firstDelta.get(20L)+secondDelta.get(20L),total.get(20L));

        var mapper=new com.fasterxml.jackson.databind.ObjectMapper();
        @SuppressWarnings("unchecked") Map<String,Object> json=mapper.readValue(mapper.writeValueAsString(session.authoritativeState()),Map.class);
        AuthoritativeGameSession restored=provider.restoreAuthoritativeSession(json).orElseThrow();
        assertEquals(session.authoritativeState(),restored.authoritativeState());
        assertEquals(finalView,restored.viewFor(10));
    }

    @Test void configuredMahjongContinueRejectsFinishedMatchAndOtherMahjongProfilesStayIsolated() {
        MahjongRegionRuntimeProfile configuredMahjong=MahjongRegionRuntimeProfiles.all().stream().filter(item->item.gameId()==1000).findFirst().orElseThrow();
        CatalogMahjongFamilyProvider provider=(CatalogMahjongFamilyProvider)MahjongCatalogRuntimeRegistry.providerFor(descriptor(configuredMahjong)).orElseThrow();
        GameRoomHandle room=provider.roomFactory().create(new RoomCreationContext(100104,10,RulePayload.copyOf(Map.of("playerNum",2,"setCount",1))));
        Map<String,Object> settled=new LinkedHashMap<>(room.requireAuthoritativeSession().authoritativeState());
        MahjongMatchSettlementState finished=new MahjongMatchSettlementState(1);
        finished.record(100104,1,"settled-final",Map.of(10L,1L,20L,-1L));
        settled.put("mahjongMatchSettlement",finished.snapshot());
        var authority=new LinkedHashMap<>(map(settled.get("mahjongAuthority")));
        authority.put("roundNo",1);
        settled.put("mahjongAuthority",authority);
        settled.put("phase","SETTLED");
        settled.put("roundNo",1); settled.put("completedRounds",1);
        AuthoritativeGameSession restored=provider.restoreAuthoritativeSession(settled).orElseThrow();
        assertThrows(IllegalStateException.class,()->restored.execute(command(configuredMahjong,100104,1,0,10,"continue",Map.of())));

        MahjongRegionRuntimeProfile other=MahjongRegionRuntimeProfiles.all().stream().filter(item->item.sourceAvailable()&&item.gameId()!=1000).findFirst().orElseThrow();
        CatalogMahjongFamilyProvider otherProvider=(CatalogMahjongFamilyProvider)MahjongCatalogRuntimeRegistry.providerFor(descriptor(other)).orElseThrow();
        AuthoritativeGameSession otherSession=otherProvider.roomFactory().create(new RoomCreationContext(100105,10,RulePayload.copyOf(Map.of("playerNum",2)))).requireAuthoritativeSession();
        assertThrows(IllegalArgumentException.class,()->otherSession.execute(command(other,100105,1,0,10,"continue",Map.of())));
    }

    @Test void everyCatalogMahjongProfileExposesOneCommonRoomSeatProjection() {
        MahjongRegionRuntimeProfile profile=MahjongRegionRuntimeProfiles.all().stream()
                .filter(item->item.sourceAvailable()&&item.gameId()!=1000).findFirst().orElseThrow();
        CatalogMahjongFamilyProvider provider=(CatalogMahjongFamilyProvider)MahjongCatalogRuntimeRegistry
                .providerFor(descriptor(profile)).orElseThrow();
        long roomId=100106;
        CatalogMahjongFamilySession session=(CatalogMahjongFamilySession)provider.roomFactory()
                .create(new RoomCreationContext(roomId,10,RulePayload.copyOf(Map.of("playerNum",3))))
                .requireAuthoritativeSession();
        session.execute(command(profile,roomId,1,0,10,"join",Map.of()));
        CommonRoomPublicView view=session.commonRoomPublicView(10);
        assertEquals(3,view.seatCount());
        assertEquals(0,view.localSeatId());
        assertTrue(view.seats().get(0).occupied());
        assertFalse(view.seats().get(1).occupied());
        assertNull(view.seats().get(1).playerId());
        assertNull(view.seats().get(1).displayName());
        assertNull(view.seats().get(1).score());
    }

    private static void runNineStages(MahjongRegionRuntimeProfile profile,long roomId){
        CatalogMahjongFamilyProvider provider=(CatalogMahjongFamilyProvider)MahjongCatalogRuntimeRegistry.providerFor(descriptor(profile)).orElseThrow();
        GameRoomHandle room=provider.roomFactory().create(new RoomCreationContext(roomId,10,RulePayload.copyOf(Map.of("playerNum",2,"shuffleSeed",7))));
        GameCommandHandler handler=provider.commandHandler().orElseThrow();
        StatePayload base=StatePayload.copyOf(room.requireAuthoritativeSession().authoritativeState());
        handler.handle(room,command(profile,roomId,1,0,10,"join",Map.of()));
        handler.handle(room,command(profile,roomId,2,1,20,"join",Map.of()));
        handler.handle(room,command(profile,roomId,3,0,10,"ready",Map.of()));
        handler.handle(room,command(profile,roomId,4,1,20,"ready",Map.of()));
        handler.handle(room,command(profile,roomId,5,0,10,"start",Map.of()));
        CatalogMahjongFamilySession session=(CatalogMahjongFamilySession)room.requireAuthoritativeSession();
        MahjongState state=(MahjongState)((Map<?,?>)session.authoritativeState().get("mahjongAuthority")).get("state");
        int seat=state.currentSeat(),tile=state.hands().get(seat).getFirst();
        handler.handle(room,command(profile,roomId,6,seat,seat==0?10:20,"discard",Map.of("tile",tile)));
        assertTrue(session.invariantViolations().isEmpty(),profile.code());
        assertEquals(session.authoritativeState(),provider.eventReplayProvider().orElseThrow().replay(base,session.recordedEvents()).asMap(),profile.code());
        AuthoritativeGameSession restored=provider.restoreAuthoritativeSession(session.authoritativeState()).orElseThrow();
        assertEquals(session.viewFor(20),provider.reconnectViewProvider().orElseThrow().buildFor(20,new GameRoomHandle(roomId,profile.gameId(),descriptor(profile).version(),restored)),profile.code());
        AuthoritativeGameSession finished=provider.restoreAuthoritativeSession(finishedState(session.authoritativeState())).orElseThrow();
        SettlementPayload settlement=provider.settlementProvider().orElseThrow().settle(new GameRoomHandle(roomId,profile.gameId(),descriptor(profile).version(),finished),1);
        assertEquals(0L,settlement.scoreDelta().values().stream().mapToLong(Long::longValue).sum(),profile.code());
    }

    private static Map<String,Object>finishedState(Map<String,Object>state){Map<String,Object>out=new LinkedHashMap<>(state),authority=new LinkedHashMap<>(map(state.get("mahjongAuthority")));MahjongState item=(MahjongState)authority.get("state");Map<String,Object>s=new LinkedHashMap<>();s.put("wall",item.wall());s.put("hands",item.hands());s.put("currentSeat",item.currentSeat());s.put("currentSeatHasDrawn",item.currentSeatHasDrawn());s.put("lastDiscard",item.lastDiscard());s.put("lastDiscardSeat",item.lastDiscardSeat());s.put("window",Map.of("candidates",Map.of()));s.put("finished",true);s.put("winnerSeat",0);authority.put("state",s);out.put("mahjongAuthority",authority);return out;}
    private static GameCommandRequest command(MahjongRegionRuntimeProfile p,long room,long seq,int seat,long user,String action,Map<String,Object>payload){return new GameCommandRequest(p.gameId()==1000?MahjongIdentity.DISPATCH:"mahjong."+p.code()+".dispatch",p.code()+seq,seq,room,1,descriptor(p).version(),String.valueOf(user),seat,Map.of("action",action,"payload",payload));}
    private static GameCommandRequest commandRound(MahjongRegionRuntimeProfile p,long room,long seq,int round,int seat,long user,String action,Map<String,Object>payload){return new GameCommandRequest(p.gameId()==1000?MahjongIdentity.DISPATCH:"mahjong."+p.code()+".dispatch",p.code()+seq,seq,room,round,descriptor(p).version(),String.valueOf(user),seat,Map.of("action",action,"payload",payload));}
    private static GameDescriptor descriptor(MahjongRegionRuntimeProfile p){if(p.gameId()==1000)return new GameDescriptor(1000,p.code(),p.code(),GameCategory.MAHJONG,p.family(),RegionScope.CITY,"SC","CD","mahjong1000-v1.0.0");String[]region=p.region().split("/",2);RegionScope scope=region[0].equals("NATIONAL")?RegionScope.NATIONAL:region[0].equals("CITY")?RegionScope.CITY:RegionScope.PROVINCE;String province=scope==RegionScope.NATIONAL?"":region.length>1?region[1]:"";return new GameDescriptor(p.gameId(),p.code(),p.code(),GameCategory.MAHJONG,p.family().replace(':','-'),scope,province,"","1.0.0");}
    private static Map<String,Object>map(Object value){Map<String,Object>out=new LinkedHashMap<>();((Map<?,?>)value).forEach((k,v)->out.put(String.valueOf(k),v));return out;}
}
