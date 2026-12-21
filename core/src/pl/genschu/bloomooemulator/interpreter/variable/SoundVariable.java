package pl.genschu.bloomooemulator.interpreter.variable;

import com.badlogic.gdx.Application;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.audio.Sound;
import com.badlogic.gdx.math.MathUtils;
import com.badlogic.gdx.utils.TimeUtils;
import pl.genschu.bloomooemulator.annotations.InternalMutable;
import pl.genschu.bloomooemulator.interpreter.context.Context;
import pl.genschu.bloomooemulator.interpreter.helpers.ArgumentHelper;
import pl.genschu.bloomooemulator.interpreter.values.*;
import pl.genschu.bloomooemulator.interpreter.variable.capabilities.Initializable;
import pl.genschu.bloomooemulator.loader.SoundLoader;
import pl.genschu.bloomooemulator.utils.FileUtils;

import java.util.*;

/**
 * SoundVariable represents a sound effect in the game.
 * Uses mutable SoundState for playback state and loaded Sound handle.
 */
public record SoundVariable(
    String name,
    @InternalMutable SoundState state,
    Map<String, SignalHandler> signals
) implements Variable, Initializable {

    /**
     * Mutable state for sound playback.
     */
    public static final class SoundState {
        public Sound sound;
        public boolean playing = false;
        public boolean paused = false;
        public double pausedAt;
        public long soundId = -1;
        public int sampleRate = 22050;
        public int currentSampleRate = 22050;
        public int channels = 1;
        public int bitsPerSample = 16;
        public float duration = 0f;
        /** Monotonic time (s) at which the current playback segment began: PLAY, RESUME or SETFREQ. */
        public double segmentStartTime = 0;
        /** Seconds of the recording played before {@link #segmentStartTime}. */
        public double playedSeconds = 0;
        public String filename = "";

        // Playback observers
        public List<PlaybackObserver> observers = new ArrayList<>();

        public SoundState() {}

        public SoundState copy() {
            SoundState copy = new SoundState();
            copy.sound = this.sound;
            copy.playing = false;  // clones start stopped
            copy.soundId = -1;
            copy.sampleRate = this.sampleRate;
            copy.currentSampleRate = this.currentSampleRate;
            copy.channels = this.channels;
            copy.bitsPerSample = this.bitsPerSample;
            copy.duration = this.duration;
            copy.filename = this.filename;
            return copy;
        }

        public void dispose() {
            if (sound != null) {
                sound.stop();
                sound.dispose();
                sound = null;
            }
            playing = false;
            paused = false;
        }
    }

    public SoundVariable {
        if (name == null || name.isEmpty()) {
            throw new IllegalArgumentException("Variable name cannot be null or empty");
        }
        if (state == null) {
            state = new SoundState();
        }
        if (signals == null) {
            signals = Map.of();
        } else {
            signals = Map.copyOf(signals);
        }
    }

    public SoundVariable(String name) {
        this(name, new SoundState(), Map.of());
    }

    public SoundVariable(String name, String filename) {
        this(name);
        state.filename = filename != null ? filename : "";
    }

    // ========================================
    // INTERFACE IMPLEMENTATION
    // ========================================

    @Override
    public Value value() {
        return NullValue.INSTANCE;
    }

    @Override
    public VariableType type() {
        return VariableType.SOUND;
    }

    @Override
    public Variable withValue(Value newValue) {
        return this;
    }

    @Override
    public Map<String, MethodSpec> methods() {
        return METHODS;
    }

    @Override
    public Variable withSignal(String signalName, SignalHandler handler) {
        Map<String, SignalHandler> newSignals = new HashMap<>(signals);
        if (handler != null) {
            newSignals.put(signalName, handler);
        } else {
            newSignals.remove(signalName);
        }
        return new SoundVariable(name, state, newSignals);
    }

    @Override
    public Variable copyAs(String newName) {
        return new SoundVariable(newName, state.copy(), new HashMap<>(signals));
    }

    // ========================================
    // INITIALIZABLE
    // ========================================

    @Override
    public void init(Context context) {
        String filename = context.attributes().get(name, "FILENAME");
        if (filename != null) {
            state.filename = filename;
        }

        if (!state.filename.isEmpty()) {
            loadSound(context);
        }
    }

    private void loadSound(Context context) {
        try {
            String filename = state.filename;
            pl.genschu.bloomooemulator.interpreter.variable.Variable ref = context.getVariable(filename);
            if (ref != null) {
                filename = ref.value().toDisplayString();
            }
            if (!filename.startsWith("$")) {
                filename = "$WAVS\\" + filename;
            }
            String vfsPath = FileUtils.resolveVfsPath(context.getGame(), filename);
            SoundLoader.loadSound(this, context.getGame().getAudioFileHandle(vfsPath));
        } catch (Exception e) {
            Gdx.app.error("SoundVariable", "Error loading SOUND: " + state.filename, e);
        }
    }

    // ========================================
    // PLAYBACK METHODS (for managers)
    // ========================================

    /** DSBFREQUENCY_MIN / DSBFREQUENCY_MAX: SetFrequency refuses rates outside this range. */
    private static final int MIN_FREQUENCY = 100;
    private static final int MAX_FREQUENCY = 200_000;

    public void play() {
        state.paused = false;
        if (state.sound == null) {
            // Play returns silently when the buffer failed to load — it never registers
            // with the sound manager and never fires a finish notification.
            // Emitting ONFINISHED here instead let an ONFINISHED handler that
            // re-plays the sound recurse synchronously into StackOverflowError.
            state.playing = false;
            return;
        }
        try {
            state.sound.stop();
            state.soundId = state.sound.play();
            state.playing = true;
            state.sound.setVolume(state.soundId, 1.0f);
            state.sound.setPitch(state.soundId, playbackPitch());
            state.sound.setLooping(state.soundId, false);
            state.playedSeconds = 0;
            state.segmentStartTime = now();
            emitSignal("ONSTARTED");
            notifyObserversStarted();
        } catch (Exception e) {
            Gdx.app.log("SoundVariable", "Error on playing sound: " + e.getMessage(), e);
            emitSignal("ONFINISHED");
            notifyObserversFinished();
        }
    }

    public void pause() {
        if (!state.playing) return;
        if (state.sound != null) {
            state.sound.pause(state.soundId);
        }
        state.pausedAt = now();
        closeSegment(state.pausedAt);
        state.paused = true;
        state.playing = false;
    }

    public void resume() {
        if (!state.paused) return;
        if (state.sound != null) {
            state.sound.resume(state.soundId);
        }
        state.segmentStartTime = now();
        state.paused = false;
        state.playing = true;
    }

    /**
     * SETFREQ. The engine passes the value straight to
     * {@code IDirectSoundBuffer::SetFrequency} and does no timing of its own:
     * 0 means DSBFREQUENCY_ORIGINAL (the file's own rate), and a rate outside
     * the DirectSound range fails there and leaves the buffer as it was.
     * The rest of the recording plays at the new rate from where it is now.
     */
    public void setFrequency(int hz) {
        int rate = hz == 0 ? state.sampleRate : hz;
        if (rate < MIN_FREQUENCY || rate > MAX_FREQUENCY) return;
        if (state.playing) {
            closeSegment(now());
        }
        state.currentSampleRate = rate;
        if (state.sound != null && state.soundId != -1) {
            state.sound.setPitch(state.soundId, playbackPitch());
        }
    }

    public void stop(boolean emitSignal) {
        state.paused = false;
        try {
            if (state.sound != null) state.sound.stop();
        } catch (Exception ignored) {}
        state.playing = false;
        if (emitSignal) {
            emitSignal("ONFINISHED");
            notifyObserversFinished();
        }
    }

    /**
     * Checks for the end of playback and, if it ended, fires ONFINISHED.
     * Returns true if this sound should be removed from playingAudios.
     * <p>
     * The poll loop must not use this: an ONFINISHED handler that re-plays the
     * same sound would be unregistered right after it registered again. It calls
     * {@link #pollFinished()}, unregisters, then {@link #dispatchFinished()}.
     */
    public boolean update() {
        if (pollFinished()) {
            dispatchFinished();
            return true;
        }
        return false;
    }

    /**
     * Marks the sound as stopped once the whole recording has been played. Fires nothing.
     * <p>
     * The engine asks the DirectSound buffer whether it is still playing; libGDX
     * cannot tell us that, so the position is counted from the time played at
     * each rate.
     *
     * @return true if playback has just finished
     */
    public boolean pollFinished() {
        if (state.playing && state.segmentStartTime > 0) {
            if (playedSecondsAt(now()) >= state.duration) {
                state.playing = false;
                return true;
            }
        }
        return false;
    }

    private static double now() {
        return TimeUtils.nanoTime() / 1_000_000_000d;
    }

    /** Seconds of the recording played by {@code now}, while playing. */
    private double playedSecondsAt(double now) {
        return state.playedSeconds + (now - state.segmentStartTime) * playbackPitch();
    }

    /** Counts the current segment as played; the next one starts at {@code now}. */
    private void closeSegment(double now) {
        state.playedSeconds = playedSecondsAt(now);
        state.segmentStartTime = now;
    }

    /** The speed the audio backend really plays at, so the count follows what is heard. */
    private float playbackPitch() {
        if (state.sampleRate <= 0) return 1f;
        float pitch = (float) state.currentSampleRate / state.sampleRate;
        if (Gdx.app != null && Gdx.app.getType() == Application.ApplicationType.Android) {
            // SoundPool.setRate clamps the rate to this range.
            pitch = MathUtils.clamp(pitch, 0.5f, 2f);
        }
        return pitch;
    }

    /** Fires ONFINISHED and notifies playback observers. */
    public void dispatchFinished() {
        emitSignal("ONFINISHED");
        notifyObserversFinished();
    }

    // ========================================
    // CONVENIENT ACCESSORS
    // ========================================

    public Sound getSound() { return state.sound; }
    public boolean isPlaying() { return state.playing; }

    // ========================================
    // PLAYBACK OBSERVERS
    // ========================================

    public void addObserver(PlaybackObserver observer) {
        if (!state.observers.contains(observer)) {
            state.observers.add(observer);
        }
    }

    public void removeObserver(PlaybackObserver observer) {
        state.observers.remove(observer);
    }

    private void notifyObserversFinished() {
        for (int i = state.observers.size() - 1; i >= 0; i--) {
            state.observers.get(i).onPlaybackFinished(this, name);
        }
    }

    private void notifyObserversStarted() {
        for (int i = state.observers.size() - 1; i >= 0; i--) {
            state.observers.get(i).onPlaybackStarted(this, name);
        }
    }

    // ========================================
    // METHODS DEFINITION
    // ========================================

    private static final Map<String, MethodSpec> METHODS = Map.ofEntries(
        Map.entry("ISPLAYING", MethodSpec.of((self, args, ctx) ->
            MethodResult.returns(BoolValue.of(((SoundVariable) self).state.playing))
        )),

        Map.entry("LOAD", MethodSpec.of((self, args, ctx) -> {
            SoundVariable snd = (SoundVariable) self;
            if (snd.state.sound != null) {
                snd.state.sound.stop();
                snd.state.sound.dispose();
                snd.state.sound = null;
            }
            snd.state.playing = false;
            String path = ArgumentHelper.getString(args.get(0));
            snd.state.filename = path;
            if (!path.startsWith("$")) {
                path = "$WAVS\\" + path;
            }
            String vfsPath = FileUtils.resolveVfsPath(ctx.getGame(), path);
            SoundLoader.loadSound(snd, ctx.getGame().getAudioFileHandle(vfsPath));
            return MethodResult.noReturn();
        })),

        Map.entry("PAUSE", MethodSpec.of((self, args, ctx) -> {
            ((SoundVariable) self).pause();
            return MethodResult.noReturn();
        })),

        Map.entry("PLAY", MethodSpec.of((self, args, ctx) -> {
            SoundVariable snd = (SoundVariable) self;
            snd.play();
            // Register in playingAudios so UpdateManager can poll for ONFINISHED.
            // Only when playback actually started: a failed/null sound never plays
            // so it must not linger in the poll list with no way to ever be removed.
            if (snd.isPlaying() && ctx != null && ctx.getGame() != null) {
                ctx.getGame().registerPlayingAudio(snd);
            }
            return MethodResult.noReturn();
        })),

        Map.entry("RESUME", MethodSpec.of((self, args, ctx) -> {
            ((SoundVariable) self).resume();
            return MethodResult.noReturn();
        })),

        Map.entry("SETFREQ", MethodSpec.of((self, args, ctx) -> {
            ((SoundVariable) self).setFrequency(ArgumentHelper.getInt(args.get(0)));
            return MethodResult.noReturn();
        })),

        Map.entry("STOP", MethodSpec.of((self, args, ctx) -> {
            SoundVariable snd = (SoundVariable) self;
            boolean emit = !args.isEmpty() && ArgumentHelper.getBoolean(args.get(0));
            if (ctx != null && ctx.getGame() != null) {
                ctx.getGame().getPlayingAudios().remove(snd);
            }
            snd.stop(emit);
            return MethodResult.noReturn();
        }))
    );

    @Override
    public String toString() {
        return "SoundVariable[" + name + ", file=" + state.filename + ", playing=" + state.playing + "]";
    }
}
