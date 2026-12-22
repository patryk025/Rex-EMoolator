package pl.genschu.bloomooemulator.tests;

import com.badlogic.gdx.Gdx;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import pl.genschu.bloomooemulator.TestEnvironment;
import pl.genschu.bloomooemulator.interpreter.values.*;
import pl.genschu.bloomooemulator.interpreter.variable.MultiArrayVariable;
import pl.genschu.bloomooemulator.loader.MultiArrayLoader;
import pl.genschu.bloomooemulator.saver.MultiArraySaver;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MultiArrayTest {
    private MultiArrayVariable multiArrayVar;

    @BeforeAll
    static void boot() {
        TestEnvironment.init();
    }

    @BeforeEach
    void setUp() {
        multiArrayVar = new MultiArrayVariable("TEST_MULTIARRAY");
    }

    @Test
    void testIndexCalculation() {
        // Check index calculation
        multiArrayVar.setDimensions(new int[]{4, 3});

        multiArrayVar.callMethod("SET", List.of(
                new IntValue(2), new IntValue(3), new IntValue(999)));

        // Check if it's under the correct flat index
        Value[] data = multiArrayVar.getData();
        int expectedFlatIndex = 2 * 4 + 3; // = 11
        assertNotNull(data[expectedFlatIndex]);
        assertEquals(999, ((IntValue) data[expectedFlatIndex]).value());
    }

    @Test
    void testLoadFromFile() throws IOException {
        String filename = "test.mar";
        String absPath = Gdx.files.internal("../assets/test-assets/" + filename).file().getAbsolutePath();
        try (java.io.InputStream is = new java.io.FileInputStream(absPath)) {
            MultiArrayLoader.loadMultiArray(multiArrayVar, is);
        }

        Value result1 = multiArrayVar.callMethod("GET", List.of(
                new IntValue(0), new IntValue(0))).getReturnValue();
        assertEquals(0, ((IntValue) result1).value());

        Value result2 = multiArrayVar.callMethod("GET", List.of(
                new IntValue(0), new IntValue(1))).getReturnValue();
        assertEquals(1, ((IntValue) result2).value());

        Value result3 = multiArrayVar.callMethod("GET", List.of(
                new IntValue(0), new IntValue(2))).getReturnValue();
        assertEquals(2, ((IntValue) result3).value());

        Value result4 = multiArrayVar.callMethod("GET", List.of(
                new IntValue(1), new IntValue(0))).getReturnValue();
        assertEquals(3, ((IntValue) result4).value());

        Value result5 = multiArrayVar.callMethod("GET", List.of(
                new IntValue(1), new IntValue(1))).getReturnValue();
        assertEquals(4, ((IntValue) result5).value());

        Value result6 = multiArrayVar.callMethod("GET", List.of(
                new IntValue(1), new IntValue(2))).getReturnValue();
        assertEquals(5, ((IntValue) result6).value());

        Value result7 = multiArrayVar.callMethod("GET", List.of(
                new IntValue(2), new IntValue(0))).getReturnValue();
        assertEquals(6, ((IntValue) result7).value());

        Value result8 = multiArrayVar.callMethod("GET", List.of(
                new IntValue(2), new IntValue(1))).getReturnValue();
        assertEquals(7, ((IntValue) result8).value());

        Value result9 = multiArrayVar.callMethod("GET", List.of(
                new IntValue(2), new IntValue(2))).getReturnValue();
        assertEquals(8, ((IntValue) result9).value());
    }

    @Test
    void testSaveToFile() throws IOException {
        String filename = "test.mar";
        String absPath = Gdx.files.internal("../assets/test-assets/" + filename).file().getAbsolutePath();
        try (java.io.InputStream is = new java.io.FileInputStream(absPath)) {
            MultiArrayLoader.loadMultiArray(multiArrayVar, is);
        }

        String saveFilename = "test_save.mar";
        String saveAbsPath = Gdx.files.internal("../assets/test-assets/" + saveFilename).file().getAbsolutePath();
        try (java.io.OutputStream os = new java.io.FileOutputStream(saveAbsPath)) {
            MultiArraySaver.saveMultiArray(multiArrayVar, os);
        }

        // compare two files if binary match
        try {
            byte[] original = Files.readAllBytes(Paths.get(absPath));
            Path savedPath = Paths.get(saveAbsPath);
            byte[] saved = Files.readAllBytes(savedPath);
            assertArrayEquals(original, saved);
            Files.deleteIfExists(savedPath);
        } catch (IOException e) {
            fail(e);
        }
    }
}
