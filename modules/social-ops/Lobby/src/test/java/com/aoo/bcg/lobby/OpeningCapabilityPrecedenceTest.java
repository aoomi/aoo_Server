package com.aoo.bcg.lobby;
import java.nio.file.*;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
final class OpeningCapabilityPrecedenceTest {
    private static final String SHARED="chessRule_5000_all_game.xml";
    @Test void explicitCapabilityOverridesHistoricalAliasIncludingDisable() throws Exception {
        var book=XmlGameConfigurationRepository.openingPresentationFrom(configurationRoot());
        var game=DocumentBuilderFactory.newInstance().newDocumentBuilder().newDocument().createElement("game");
        game.setAttribute("gameId","2001");
        assertEquals("",book.unavailableReason(50008501,game));
        game.setAttribute("roomSocialRestrictions","false");
        assertFalse(book.unavailableReason(50008501,game).isBlank());
        game.setAttribute("roomSocialRestrictions","");
        assertFalse(book.unavailableReason(50008501,game).isBlank());
        game.setAttribute("roomSocialRestrictions","true");
        assertEquals("",book.unavailableReason(50008501,game));
        game.removeAttribute("roomSocialRestrictions");
        game.setAttribute("gameId","9876");
        assertFalse(book.unavailableReason(50008501,game).isBlank());
    }

    private static Path configurationRoot(){
        for(Path p=Path.of("").toAbsolutePath();p!=null;p=p.getParent()){
            Path root=p.resolve("config/xml");
            if(Files.isRegularFile(root.resolve(SHARED)))return root;
        }
        throw new IllegalStateException("5000 config not found");
    }
}
