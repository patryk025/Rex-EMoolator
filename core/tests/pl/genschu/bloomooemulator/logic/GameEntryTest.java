package pl.genschu.bloomooemulator.logic;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

public class GameEntryTest {
    @TempDir
    Path tmp;

    @Test
    void deletingPreviousRecordsAndAddingNewOneDoesNotCauseIdCollisions() {
        Path file = tmp.resolve("games.json");

        GameManager manager = new GameManager(file.getParent().toString());
        GameEntry A = new GameEntry(); A.setName("A");
        GameEntry B = new GameEntry(); B.setName("B");
        GameEntry C = new GameEntry(); C.setName("C");
        GameEntry D = new GameEntry(); D.setName("D");

        manager.addGame(A);
        manager.addGame(B);
        manager.addGame(C);
        manager.saveData();

        assertTrue(Files.exists(file));
        assertEquals(3, manager.getGames().size, "Expected 3 games after adding A, B, C");

        manager.removeGame(A);
        manager.addGame(D);
        manager.saveData();

        assertEquals(3, manager.getGames().size, "Expected 3 games after removing A and adding D");

        assertNotEquals(C.getId(), D.getId());
        GameEntry edited = new GameManager(tmp.toString()).getGames().get(2);
        edited.setName("Test");
        manager.updateGame(edited);

        var saved = new GameManager(tmp.toString()).getGames();
        assertEquals(C.getId(), saved.get(1).getId());
        assertEquals("C", saved.get(1).getName());
        assertEquals(D.getId(), saved.get(2).getId());
        assertEquals("Test", saved.get(2).getName());
    }
}
