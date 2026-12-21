package pl.genschu.bloomooemulator.tests;

import com.badlogic.gdx.Application;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.audio.Sound;
import com.badlogic.gdx.utils.TimeUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import pl.genschu.bloomooemulator.TestEnvironment;
import pl.genschu.bloomooemulator.builders.MethodHelper;
import pl.genschu.bloomooemulator.engine.Game;
import pl.genschu.bloomooemulator.interpreter.context.Context;
import pl.genschu.bloomooemulator.interpreter.runtime.ExecutionContext;
import pl.genschu.bloomooemulator.interpreter.values.IntValue;
import pl.genschu.bloomooemulator.interpreter.variable.SoundVariable;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * SETFREQ is IDirectSoundBuffer::SetFrequency in PIKLIB8 and BlooMoo, and the
 * engine learns that a sound ended from the buffer itself. The emulator counts
 * the position instead, so it has to follow every rate the sound played at.
 */
class SoundFrequencyTest {
    @BeforeAll static void boot() { TestEnvironment.init(); }

    private MockedStatic<TimeUtils> time;
    private final AtomicLong now = new AtomicLong(1_000_000_000L);
    private Context scene;
    private SoundVariable snd;

    @BeforeEach void setUp() {
        time = mockStatic(TimeUtils.class);
        time.when(TimeUtils::nanoTime).thenAnswer(i -> now.get());
        scene = new Context(new ExecutionContext(), null, new Game(null, null, now::get));
        snd = new SoundVariable("SND");
        snd.state().sound = mock(Sound.class);
        snd.state().duration = 10;
        scene.setVariable(snd.name(), snd);
    }

    @AfterEach void tearDown() { time.close(); }

    private void advance(double seconds) { now.addAndGet(Math.round(seconds * 1_000_000_000d)); }

    private void setFreq(int hz) { MethodHelper.callWithContext(scene, snd, "SETFREQ", new IntValue(hz)); }

    @Test void zeroRestoresTheFileRate() {
        setFreq(44100);
        setFreq(0); // DSBFREQUENCY_ORIGINAL
        assertEquals(22050, snd.state().currentSampleRate);
        MethodHelper.callWithContext(scene, snd, "PLAY");
        advance(9.9);
        assertFalse(snd.pollFinished());
        advance(0.1);
        assertTrue(snd.pollFinished(), "a zero rate must not stop the sound from ever finishing");
    }

    @Test void rateOutsideDirectSoundRangeIsIgnored() {
        MethodHelper.callWithContext(scene, snd, "PLAY");
        for (int hz : new int[] {-22050, 99, 200_001}) {
            setFreq(hz);
            assertEquals(22050, snd.state().currentSampleRate, "SETFREQ(" + hz + ")");
        }
        verify(snd.state().sound, never()).setPitch(anyLong(), floatThat(p -> p != 1f));
        advance(1);
        assertFalse(snd.pollFinished());
    }

    @Test void rateChangedWhilePausedAppliesAfterResume() {
        MethodHelper.callWithContext(scene, snd, "PLAY");
        advance(2);
        MethodHelper.callWithContext(scene, snd, "PAUSE");
        setFreq(44100);
        advance(10);
        MethodHelper.callWithContext(scene, snd, "RESUME");
        advance(3.9); // 2 + 3.9 * 2 = 9.8 s of the recording
        assertFalse(snd.pollFinished());
        advance(0.1);
        assertTrue(snd.pollFinished());
    }

    @Test void androidCountFollowsTheClampedRate() {
        Application headless = Gdx.app;
        Application android = mock(Application.class);
        when(android.getType()).thenReturn(Application.ApplicationType.Android);
        Gdx.app = android;
        try {
            setFreq(5512); // 0.25x, but SoundPool plays at no less than 0.5x
            MethodHelper.callWithContext(scene, snd, "PLAY");
            verify(snd.state().sound).setPitch(anyLong(), eq(0.5f));
            advance(19.9);
            assertFalse(snd.pollFinished());
            advance(0.1);
            assertTrue(snd.pollFinished());
        } finally {
            Gdx.app = headless;
        }
    }
}
