package pl.genschu.bloomooemulator.logic;

import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.utils.Array;
import com.badlogic.gdx.utils.Json;
import com.badlogic.gdx.utils.JsonReader;
import com.badlogic.gdx.utils.JsonValue;

import java.io.*;
import java.nio.charset.StandardCharsets;

public class GameManager {
    private Array<GameEntry> games;
    private final String filePath;

    public GameManager(String filePath) {
        games = new Array<>();
        this.filePath = filePath + "/games.json";

        try {
            File file = new File(this.filePath);

            // to, tylko żeby IntelliJ nie narzekał na nieużywaną wartość zwracaną
            //noinspection ResultOfMethodCallIgnored
            file.getParentFile().mkdirs();
            if (file.exists()) {
                JsonValue json = new JsonReader().parse(loadFile(file));
                boolean migrated = migrateStorageIds(json);
                GameEntry[] entries = new Json().readValue(GameEntry[].class, json);
                games = new Array<>(entries);
                migrated |= migrateEntries();
                if (migrated) {
                    saveData();
                }
            }
        } catch(Exception e) {
            System.err.println("GameManager: Error loading games.json");
            e.printStackTrace(System.err);
        }
    }

    private static boolean migrateStorageIds(JsonValue entries) {
        boolean migrated = false;
        for (JsonValue entry : entries) {
            JsonValue storageId = entry.remove("storageId");
            if (storageId == null) continue;

            // The old numeric id was a list index. Keep the UUID naming the storage directory.
            if (!GameEntry.isValidId(entry.getString("id", null)) && storageId.isString()) {
                entry.remove("id");
                entry.addChild("id", new JsonValue(storageId.asString()));
            }
            migrated = true;
        }
        return migrated;
    }

    private boolean migrateEntries() {
        boolean migrated = false;
        for (GameEntry game : games) {
            migrated |= game.ensureId();
            migrated |= game.ensureDllHash();
            migrated |= game.ensureGameIdentity();
            migrated |= game.normalizeMouseMode();
        }
        return migrated;
    }

    private String loadFile(File file) {
        StringBuilder content = new StringBuilder();
        try (InputStreamReader reader = new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8)) {
            int data;
            while ((data = reader.read()) != -1) {
                content.append((char) data);
            }
        } catch (IOException e) {
            System.err.println("GameManager: Error reading file: " + file.getAbsolutePath());
            e.printStackTrace(System.err);
        } catch (Exception e) {
            System.err.println("GameManager: Unexpected error");
            e.printStackTrace(System.err);
        }
        return content.toString();
    }

    private void saveFile(File file, String data) {
        try (OutputStreamWriter writer = new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8)) {
            writer.write(data);
        } catch (IOException e) {
            System.err.println("GameManager: Error writing file: " + file.getAbsolutePath());
            e.printStackTrace(System.err);
        } catch (Exception e) {
            System.err.println("GameManager: Unexpected error");
            e.printStackTrace(System.err);
        }
    }

    public Array<GameEntry> getGames() {
        return games;
    }

    public void addGame(GameEntry game) {
        game.ensureId();
        games.add(game);
        saveData();
    }

    public void removeGame(GameEntry game) {
        games.removeValue(game, true);
        saveData();
    }

    public void updateGame(GameEntry game) {
        for (int i = 0; i < games.size; i++) {
            if (game.getId().equals(games.get(i).getId())) {
                games.set(i, game);
                saveData();
                return;
            }
        }

        throw new IllegalArgumentException("Game entry not found");
    }

    public void runGame(GameEntry game) {
        // Run game
    }

    public void saveData() {
        Json json = new Json();
        String jsonStr = json.toJson(games);
        saveFile(new File(filePath), jsonStr);
    }
}
