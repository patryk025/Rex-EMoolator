package pl.genschu.bloomooemulator.tests;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import pl.genschu.bloomooemulator.BlooMooEngine;
import pl.genschu.bloomooemulator.engine.time.LegacyClockProfile;
import pl.genschu.bloomooemulator.logic.AppPaths;
import pl.genschu.bloomooemulator.logic.GameEntry;
import pl.genschu.bloomooemulator.logic.GameManager;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class GameStorageTest {

    @Test
    void gameEntryCreatesStableUuid() {
        GameEntry entry = new GameEntry("test", "missing.iso", "Dotykowo", false, false, true);
        String id = entry.getId();

        assertDoesNotThrow(() -> UUID.fromString(id));
        assertEquals(id, entry.getId());
    }

    @Test
    void gameManagerMigratesEntriesWithoutStorageId(@TempDir Path tempDir) throws Exception {
        Path gamesJson = tempDir.resolve("games.json");
        Files.writeString(gamesJson, "[{\"id\":0,\"name\":\"Legacy\",\"path\":\"game.iso\"}]");

        GameManager manager = new GameManager(tempDir.toString());
        GameEntry entry = manager.getGames().first();

        assertDoesNotThrow(() -> UUID.fromString(entry.getId()));
        assertEquals(LegacyClockProfile.defaultProfile(), entry.getLegacyClockProfileEnum());
        assertFalse(entry.isTraceExecution());
        assertEquals(256, entry.getTraceMaxMiB());
        assertEquals(entry.getId(), new GameManager(tempDir.toString()).getGames().first().getId());
    }

    @Test
    void migrationPreservesStorageDirectoriesDespiteDuplicateNumericIds(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("games.json");
        String first = UUID.randomUUID().toString();
        String second = UUID.randomUUID().toString();
        String current = UUID.randomUUID().toString();
        Files.writeString(file, "[{id:2,storageId:" + first + ",name:A},"
                + "{id:2,storageId:" + second + ",name:B},"
                + "{id:" + current + ",name:C},"
                + "{storageId:invalid,name:D},{name:E}]");

        var games = new GameManager(tempDir.toString()).getGames();
        assertEquals(5, games.size);
        assertEquals(first, AppPaths.storageDirFor(games.get(0)).getName());
        assertEquals(second, AppPaths.storageDirFor(games.get(1)).getName());
        assertEquals(current, games.get(2).getId());
        assertNotEquals(games.get(3).getId(), games.get(4).getId());
        assertFalse(Files.readString(file).contains("storageId"));

        var reloaded = new GameManager(tempDir.toString()).getGames();
        for (int i = 0; i < games.size; i++) {
            String id = games.get(i).getId();
            assertDoesNotThrow(() -> UUID.fromString(id));
            assertEquals(id, reloaded.get(i).getId());
        }
    }

    @Test
    void selectedLegacyClockProfileRoundTripsThroughGameManager(@TempDir Path tempDir) {
        GameManager manager = new GameManager(tempDir.toString());
        GameEntry entry = new GameEntry("test", "missing.iso", "TOUCH", false, false, true);
        entry.setLegacyClockProfile(LegacyClockProfile.WINDOWS_100_HZ);
        manager.addGame(entry);

        GameManager reloaded = new GameManager(tempDir.toString());

        assertEquals(LegacyClockProfile.WINDOWS_100_HZ,
                reloaded.getGames().first().getLegacyClockProfileEnum());
    }

    @Test
    void traceSettingsRoundTripAndReachEngineWithoutIntegerOverflow(@TempDir Path tempDir) {
        GameManager manager = new GameManager(tempDir.toString());
        GameEntry entry = new GameEntry("test", "missing.iso", "TOUCH", false, false, true);
        entry.setTraceExecution(true);
        entry.setTraceMaxMiB(4096);
        manager.addGame(entry);

        GameEntry restored = new GameManager(tempDir.toString()).getGames().first();
        var config = new BlooMooEngine(restored).getConfig();

        assertEquals(4096, restored.getTraceMaxMiB());
        assertTrue(config.isTraceEnabled());
        assertEquals(4_294_967_296L, config.getTraceMaxBytes());

        restored.setTraceExecution(false);
        manager.updateGame(restored);
        GameEntry disabled = new GameManager(tempDir.toString()).getGames().first();
        assertFalse(new BlooMooEngine(disabled).getConfig().isTraceEnabled());
        assertEquals(4096, disabled.getTraceMaxMiB());
    }

    @Test
    void invalidSavedTraceLimitFallsBackToDefault(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("games.json"),
                "[{\"id\":0,\"name\":\"Invalid limit\",\"path\":\"game.iso\",\"traceExecution\":true,\"traceMaxMiB\":-1}]");
        GameEntry entry = new GameManager(tempDir.toString()).getGames().first();

        assertEquals(256L * 1024 * 1024, new BlooMooEngine(entry).getConfig().getTraceMaxBytes());
    }

    @Test
    void storageDirectoryUsesGameEntryId() {
        GameEntry entry = new GameEntry("test", "same-name.iso", "Dotykowo", false, false, true);

        assertEquals(entry.getId(), AppPaths.storageDirFor(entry).getName());
        assertEquals("storage", AppPaths.storageDirFor(entry).getParentFile().getName());
    }
}
