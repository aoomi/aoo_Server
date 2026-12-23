package com.aoo.bcg.bootstrap;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ClubTemplateEntryOwnershipTest {
    @Test void clickingMemberOwnsTheNewEntityRoomWithoutPreSeatingTheClubOwner() throws Exception {
        var lobby=Path.of("../../social-ops/Lobby/src/main/java/com/aoo/bcg/lobby");
        String entry=Files.readString(lobby.resolve("LobbyClubTemplateHttpRoutes.java"));
        assertTrue(entry.contains("saga.createClubTemplate(actor, requestId, create)"));
        assertFalse(entry.contains("template.get(\"ownerId\")"));
        String saga=Files.readString(lobby.resolve("LobbyRoomCreateSaga.java"));
        assertTrue(saga.contains("Command.parse(account,requestId,request,CreationOrigin.CLUB_TEMPLATE"));
        String repo=Files.readString(lobby.resolve("JdbcLobbyRepository.java"));
        int start=repo.indexOf("INSERT INTO aoo_hall_room(");
        String marker="s.setLong(2,command.accountId());s.executeUpdate();";
        int end=repo.indexOf(marker,start);
        assertTrue(start>=0 && end>start);
        String create=repo.substring(start,end+marker.length());
        assertTrue(create.contains("index_generation,owner_account_id,scope_type"));
        assertTrue(create.contains("index.generation());s.setLong(i++,command.accountId());s.setString(i++,command.scope().type())"));
        assertTrue(create.contains("account_id,seat_no,status,joined_at) VALUES(?,?,0,'JOINED'"));
        assertTrue(create.contains("s.setLong(1,room);s.setLong(2,command.accountId());s.executeUpdate();"));
        assertFalse(create.contains("ownerId"));
    }
}
