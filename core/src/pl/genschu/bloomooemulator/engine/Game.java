package pl.genschu.bloomooemulator.engine;

import com.badlogic.gdx.Application;
import com.badlogic.gdx.audio.Music;
import com.badlogic.gdx.files.FileHandle;
import com.badlogic.gdx.graphics.Pixmap;
import com.badlogic.gdx.utils.GdxRuntimeException;
import pl.genschu.bloomooemulator.BlooMooEngine;
import pl.genschu.bloomooemulator.engine.context.EngineVariable;
import pl.genschu.bloomooemulator.engine.context.GameContext;
import pl.genschu.bloomooemulator.engine.compatibility.Compatibility;
import pl.genschu.bloomooemulator.engine.compatibility.CompatibilityProfile;
import pl.genschu.bloomooemulator.engine.filesystem.AudioFileResolver;
import pl.genschu.bloomooemulator.engine.filesystem.IFileSystem;
import pl.genschu.bloomooemulator.engine.input.InputManager;
import pl.genschu.bloomooemulator.engine.render.PastedGraphic;
import pl.genschu.bloomooemulator.engine.time.LegacyClock;
import pl.genschu.bloomooemulator.engine.time.LegacyClockProfile;
import pl.genschu.bloomooemulator.engine.time.QuantizedLegacyClock;
import pl.genschu.bloomooemulator.engine.trace.TraceRecorder;
import pl.genschu.bloomooemulator.engine.update.ScenePlaybackController;
import pl.genschu.bloomooemulator.interpreter.context.Context;
import pl.genschu.bloomooemulator.interpreter.runtime.ExecutionContext;
import pl.genschu.bloomooemulator.interpreter.runtime.ASTInterpreter;
import pl.genschu.bloomooemulator.interpreter.variable.*;
import pl.genschu.bloomooemulator.interpreter.values.StringValue;
import pl.genschu.bloomooemulator.loader.CNVParser;
import pl.genschu.bloomooemulator.loader.ImageLoader;
import pl.genschu.bloomooemulator.logic.AppPaths;
import pl.genschu.bloomooemulator.logic.GameEntry;
import pl.genschu.bloomooemulator.logic.GameIniResolver;
import pl.genschu.bloomooemulator.patch.PatchManager;
import pl.genschu.bloomooemulator.patch.PatchRegistry;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.*;

import com.badlogic.gdx.Gdx;
import pl.genschu.bloomooemulator.engine.filesystem.LocalFileSystem;
import pl.genschu.bloomooemulator.engine.filesystem.SndArchiveFileSystem;
import pl.genschu.bloomooemulator.engine.filesystem.VFS;
import pl.genschu.bloomooemulator.engine.ini.INIManager;
import pl.genschu.bloomooemulator.objects.Image;
import pl.genschu.bloomooemulator.geometry.spartial.QuadTree;
import pl.genschu.bloomooemulator.geometry.coordinates.CanvasCoordinateSystem;
import pl.genschu.bloomooemulator.geometry.coordinates.CanvasRect;
import pl.genschu.bloomooemulator.utils.FileUtils;

public class Game {
    private static final String DANE_ROOT = "DANE";

    private final VFS vfs = new VFS();
    private Context definitionContext;
    private GameEntry game;
    private CompatibilityProfile compatibilityProfile = CompatibilityProfile.unknown();
    private String currentEpisode = "";
    private String currentScene = "";
    private String currentApplicationFile = null; // VFS-relative path to .cnv
    private String currentEpisodeFile = null;     // VFS-relative directory
    private String currentSceneFile = null;       // VFS-relative directory
    private String currentResourceDirectory = DANE_ROOT;

    /*
     * Script-requested transitions. BlooMoo/PIKLIB GOTO, BACK, NEXT and PREV only
     * store the target (CMC_Scene +0xfc in BlooMoo). CMC_Scene::domodal performs the
     * switch after the frame's managers have run, so the script that asked for it,
     * and every handler around it, finishes in the old scene. One slot per level:
     * the application holds a pending episode, the episode a pending scene.
     */
    private EpisodeVariable pendingEpisode;
    private SceneVariable pendingScene;
    /** every entered scene is appended, BACK pops one. Kept per episode object. */
    private final Map<String, List<SceneVariable>> sceneHistory = new HashMap<>();
    /** name of the scene this episode unloaded last. */
    private final Map<String, String> latestScene = new HashMap<>();

    private InputManager inputManager;

    private INIManager gameINI = null;
    private String relativeIniPath = null;

    private final QuadTree quadTree;
    private final Set<EngineVariable> collisionMonitoredVariables = new HashSet<>();
    private final Set<EngineVariable> dirtyCollisionObjects = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<EngineVariable, Set<EngineVariable>> collisionMap = new IdentityHashMap<>();

    private SceneVariable currentSceneVariable;

    private ApplicationVariable applicationVariable;
    private EpisodeVariable currentEpisodeVariable;

    private final CNVParser cnvParser = new CNVParser();

    // Resolved VFS-relative directories for definition variables (Application, Episode, Scene)
    private final Map<String, String> variablePaths = new HashMap<>();

    private String currentLanguage = "POL"; // Default language (Polish)
    private Context currentApplicationContext;
    private Context currentEpisodeContext;
    private Context currentSceneContext;

    private List<EngineVariable> playingAudios = new ArrayList<>();

    // GetTickCount-compatible clock used by legacy schedulers. Its granularity
    // is selected independently from render cadence.
    private final LegacyClock legacyClock;
    private final ScenePlaybackController scenePlayback = new ScenePlaybackController(this);

    private Map<String, Music> musicCache;
    private Music currentSceneMusic = null;
    private long sceneMusicRequests = 0;

    // Background image for current scene (loaded on scene change)
    private ImageVariable currentBackgroundImage = null;
    /** Source/viewport position controlled by CANVAS_OBSERVER, independent of IMG metadata. */
    private int backgroundPositionX = 0;
    private int backgroundPositionY = 0;

    // Snapshots pasted onto the background by CANVAS_OBSERVER.PASTE - rendered between bkg and scene.
    private final List<PastedGraphic> pastedGraphics = new ArrayList<>();

    private final BlooMooEngine emulator;
    private TraceRecorder traceRecorder;

    public TraceRecorder getTraceRecorder() { return traceRecorder; }

    public Context getTraceContext() {
        return currentSceneContext != null ? currentSceneContext : definitionContext;
    }

    public Map<String, Object> getTraceState() {
        long time = getEngineTimeMs();
        return Map.of("scene", currentScene, "episode", currentEpisode,
                "engineTimeMs", time, "timerTimeMs", scenePlayback.timerTime(time),
                "scenePaused", scenePlayback.isPaused(), "timersEnabled", scenePlayback.areTimersEnabled(),
                "enginePaused", emulator != null && emulator.getConfig().isPaused());
    }

    public void traceBoundary(String kind) {
        if (traceRecorder != null && traceRecorder.isActive())
            traceRecorder.boundary(kind, currentSceneContext != null ? currentSceneContext : definitionContext, getEngineTimeMs());
    }

    public Game(GameEntry game, BlooMooEngine emulator) {
        this(game, emulator, createLegacyClock(emulator));
    }

    public Game(GameEntry game, BlooMooEngine emulator, LegacyClock legacyClock) {
        this.definitionContext = new Context(new ExecutionContext());
        this.game = game;
        this.quadTree = new QuadTree(0, CanvasCoordinateSystem.BOUNDS);
        this.emulator = emulator;
        this.legacyClock = Objects.requireNonNull(legacyClock, "legacyClock");

        musicCache = Collections.synchronizedMap(new HashMap<>());

        refreshCompatibilityProfile();
        definitionContext.setGame(this);
        if (emulator != null && emulator.getConfig().isTraceEnabled()) {
            var config = emulator.getConfig();
            try {
                traceRecorder = new TraceRecorder(
                        new File(config.getTracePath()), config.getTraceMaxBytes(),
                        Map.of("game", game == null ? "" : game.getName(),
                                "clock", config.getLegacyClockProfile().name(),
                                "pulseHz", config.getLegacyPulseHz()));
            } catch (IOException | RuntimeException error) {
                System.err.println("Cannot start trace recording: " + error);
            }
        }
    }

    private static LegacyClock createLegacyClock(BlooMooEngine emulator) {
        LegacyClockProfile profile = LegacyClockProfile.defaultProfile();
        if (emulator != null && emulator.getConfig() != null) {
            profile = emulator.getConfig().getLegacyClockProfile();
        }
        return new QuantizedLegacyClock(profile);
    }

    public void loadGame() {
        if (game != null) {
            scanGameDirectory();
        }
    }

    /**
     * Stacks any active patches for this game on top of the freshly-mounted
     * game assets. VFS gives the last-mounted source the highest priority, so a
     * patch's {@code files/} tree overrides the originals. No-op when the engine
     * DLL hash is unknown — there's nothing to match a patch against.
     */
    private void mountPatches() {
        game.ensureDllHash();
        String gameHash = game.getDllHash();
        if (gameHash == null || gameHash.isBlank()) {
            return;
        }
        String gameFamily = game.resolveFamily();
        File patchesRoot = resolvePatchesRoot();
        PatchManager patchManager = new PatchManager(
                patchesRoot,
                new PatchRegistry(AppPaths.patchesIndexFileIn(patchesRoot)));
        patchManager.mountActiveFor(vfs, gameHash, gameFamily);
    }

    /**
     * Picks the patches root, mirroring {@link #resolveStorageDir()}: on Android it is
     * libGDX's local app directory ({@code getFilesDir()/patches}) — the same place the
     * native patch UI installs into — so a patch enabled in the UI is found here at
     * launch. Desktop keeps patches in the shared user data directory.
     */
    private File resolvePatchesRoot() {
        try {
            if (Gdx.app != null
                    && Gdx.app.getType() == com.badlogic.gdx.Application.ApplicationType.Android
                    && Gdx.files != null) {
                return Gdx.files.local("patches").file();
            }
        } catch (Exception ignored) {
            // fallthrough to user data dir
        }
        return AppPaths.patchesRootDir();
    }

    private void scanGameDirectory() {
        try {
            IFileSystem fs = this.game.openAssets();
            // Sound archives the installer would have unpacked (wavs/wav.snd in
            // Reksio i Kapitan Nemo). Mounted first so real files on the source win.
            for (SndArchiveFileSystem archive : SndArchiveFileSystem.discover(fs)) {
                vfs.mountAssets(archive);
            }
            vfs.mountAssets(fs);
            // Writable storage is always a separate per-game directory — even for
            // folder games, where it used to be the game folder itself. Keeping the
            // folder read-only lets mounted patches override it: the VFS read order
            // becomes storage (saves) > patches > original assets.
            vfs.setStorage(new LocalFileSystem(resolveStorageDir()));
        } catch (IOException e) {
            showErrorWrongMedia();
            return;
        }

        mountPatches();

        if (!vfs.isDirectory(DANE_ROOT)) {
            Gdx.app.error("Game loader", "Folder dane not found");
            return;
        }

        // find application.def in DANE/ (case-insensitive resolve handles disk casing)
        String applicationDefPath = DANE_ROOT + "/application.def";
        if (!vfs.exists(applicationDefPath)) {
            Gdx.app.error("Game loader", "Application.def not found");
            return;
        }
        try (InputStream is = vfs.openRead(applicationDefPath)) {
            cnvParser.parse(is, "application.def", definitionContext);
        } catch (IOException e) {
            Gdx.app.error("Game loader", e.getMessage());
            return;
        }

        // find APPLICATION variable
        Map<String, Variable> variables = definitionContext.getVariables();
        for (Map.Entry<String, Variable> entry : variables.entrySet()) {
            Variable variable = entry.getValue();
            if (variable instanceof ApplicationVariable app) {
                applicationVariable = app;
                break;
            }
        }

        if (applicationVariable == null) {
            Gdx.app.error("Game loader", "APPLICATION variable not found");
            return;
        }

        relativeIniPath = findGameINI();
        if (relativeIniPath == null) {
            gameINI = null;
        } else {
            gameINI = new INIManager();
            try (InputStream is = vfs.openRead(relativeIniPath)) {
                gameINI.load(is);
            } catch (IOException e) {
                Gdx.app.error("Game loader", "Failed to load INI via VFS: " + e.getMessage());
            }
        }

        // Resolve VFS path for ApplicationVariable
        String appPath = definitionContext.getAttribute(applicationVariable.name(), "PATH");
        if (appPath != null) {
            variablePaths.put(applicationVariable.name(), composeUnderDane(appPath));
        }

        // Sync language from ApplicationVariable to Game
        this.setLanguage(applicationVariable.language());

        // Resolve episode paths and scene paths
        for (String episodeName : applicationVariable.episodeNames()) {
            Variable epVar = definitionContext.getVariable(episodeName);
            if (epVar instanceof EpisodeVariable episode) {
                String epPath = definitionContext.getAttribute(episodeName, "PATH");
                if (epPath != null) {
                    variablePaths.put(episodeName, composeUnderDane(epPath));
                }

                for (String sceneName : episode.sceneNames()) {
                    String scenePath = definitionContext.getAttribute(sceneName, "PATH");
                    if (scenePath != null) {
                        variablePaths.put(sceneName, composeUnderDane(scenePath));
                    }
                }
            }
        }

        Gdx.app.log("Game loader", "Application.def loaded");

        Gdx.app.log("Game loader", "Loading application variables...");

        try {
            currentApplicationContext = new Context(new ExecutionContext(), definitionContext);
            currentApplicationContext.setGame(this);
            currentApplicationContext.setIniSection(applicationVariable.name().toUpperCase());

            String appDir = variablePaths.get(applicationVariable.name());
            currentApplicationFile = appDir + "/" + applicationVariable.name() + ".cnv";
            currentResourceDirectory = appDir;

            try (InputStream is = vfs.openRead(currentApplicationFile)) {
                cnvParser.parse(is, applicationVariable.name() + ".cnv", currentApplicationContext);
            }

            Gdx.app.log("Game loader", "Application variables loaded");

            runInit(currentApplicationContext);

            // Navigate: first episode → first scene
            String firstEpisodeName;
            if (!applicationVariable.startWith().isEmpty()) {
                if (!applicationVariable.episodeNames().contains(applicationVariable.startWith())) {
                    Gdx.app.error("Game", "APPLICATION.STARTWITH references unknown episode: '"
                            + applicationVariable.startWith() + "'. Available episodes: " + applicationVariable.episodeNames());
                    firstEpisodeName = null;
                } else {
                    firstEpisodeName = applicationVariable.startWith();
                }
            } else {
                firstEpisodeName = applicationVariable.episodeNames().isEmpty() ? null : applicationVariable.episodeNames().get(0);
            }

            EpisodeVariable firstEpisode = null;
            if (firstEpisodeName != null
                    && definitionContext.getVariable(firstEpisodeName) instanceof EpisodeVariable episode
                    && resolveStartScene(episode) != null) {
                firstEpisode = episode;
            }

            if (firstEpisode != null) {
                // Entered directly, like CMC_Application::initialize. A GOTO made by
                // the application's or the start scene's __INIT__ stays pending
                // and is taken at the end of the first pulse.
                enterEpisode(firstEpisode);
            } else {
                showErrorInApplicationDef();
            }
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /** Joins a DANE-relative segment with the DANE root, normalizing separators. */
    private static String composeUnderDane(String relPath) {
        return DANE_ROOT + "/" + relPath.replace('\\', '/').replaceFirst("^/+", "");
    }

    /**
     * Locates the game's INI file. Returns a path relative to the VFS root
     * (suitable for {@code vfs.openRead}), or {@code null} if none is found.
     *
     * Uses the path cached on {@link GameEntry} (resolved once at registration
     * and persisted to games.json) when it still points at an existing file;
     * otherwise resolves live and caches the result on the entry for the rest
     * of the session.
     */
    public String findGameINI() {
        if (game != null) {
            String cached = game.getIniPath();
            if (cached != null && vfs.exists(cached)) {
                return cached;
            }
        }

        // boundedReader skips oversized entries (bundled video demos) that would OOM.
        String resolved = GameIniResolver.resolve(vfs::exists, vfs.list(""),
                GameIniResolver.boundedReader(vfs::length, vfs::openRead));
        if (resolved == null) {
            Gdx.app.error("findGameINI", "No .ini file found in the parent folder");
        } else if (game != null) {
            game.setIniPath(resolved);
        }
        return resolved;
    }

    /**
     * Picks a directory for per-game writable storage.
     *
     * Desktop keeps overlays next to games.json in the user data directory.
     * Android keeps using libGDX's local app directory. The per-game key is
     * a UUID stored on GameEntry, not the source file name.
     */
    private File resolveStorageDir() {
        try {
            if (Gdx.app != null
                    && Gdx.app.getType() == com.badlogic.gdx.Application.ApplicationType.Android
                    && Gdx.files != null) {
                return Gdx.files.local("storage/" + this.game.getStorageId()).file();
            }
        } catch (Exception ignored) {
            // fallthrough to user.home
        }
        return AppPaths.storageDirFor(this.game);
    }

    /**
     * EPISODE^GOTO / APPLICATION^GOTO: records the target, nothing is unloaded yet.
     * The switch happens in {@link #applyPendingTransitions()}. The emulator accepts
     * an episode or a scene of any episode whichever object is called. The original
     * does not: CMC_Scene::find searches only the callee's own sub-scenes.
     */
    public void goTo(String name) {
        Variable variable = definitionContext.getVariable(name);
        if (variable instanceof EpisodeVariable episode) {
            pendingEpisode = episode;
        } else if (variable instanceof SceneVariable scene) {
            pendingScene = scene;
        } else {
            // The original stores the failed lookup (null), dropping an earlier request.
            pendingScene = null;
            Gdx.app.error("Game", "GOTO target '" + name + "' is not a known Episode or Scene");
        }
    }

    /** EPISODE^BACK: the second-to-last history entry becomes pending, the last is dropped. */
    public void goBack() {
        List<SceneVariable> history = currentHistory();
        if (history.size() > 1) {
            pendingScene = history.get(history.size() - 2);
            history.remove(history.size() - 1);
        }
    }

    /** EPISODE^NEXT / ^PREV: the neighbor of the current scene in the SCENES list, if any. */
    public void goToNeighbourScene(int step) {
        if (currentEpisodeVariable == null || currentSceneVariable == null) {
            return;
        }
        List<String> scenes = currentEpisodeVariable.sceneNames();
        int target = scenes.indexOf(currentSceneVariable.name()) + step;
        if (scenes.contains(currentSceneVariable.name()) && target >= 0 && target < scenes.size()
                && definitionContext.getVariable(scenes.get(target)) instanceof SceneVariable scene) {
            pendingScene = scene;
        }
    }

    /**
     * Debug scene picker: switches right away, even while paused. Safe because it
     * runs from host input, with no script on the stack.
     */
    public void goToNow(String name) {
        goTo(name);
        applyPendingTransitions();
    }

    /**
     * Performs a requested switch. Called once per pulse, after input and the
     * managers, where CWindow::domodal calls the application's domodal.
     * The order is that of CMC_Scene::domodal on each level: the application
     * first switches episode, then the (new) episode switches scene.
     */
    public void applyPendingTransitions() {
        if (pendingEpisode != null) {
            EpisodeVariable episode = pendingEpisode;
            pendingEpisode = null;
            // Whatever the old episode had pending leaves with it. The new start
            // scene's __INIT__ may request a scene again, and that request is kept.
            pendingScene = null;
            persistGameINI();
            enterEpisode(episode);
        }
        if (pendingScene != null) {
            SceneVariable scene = pendingScene;
            persistGameINI();
            switchToScene(scene);
            // Cleared after the switch, as in CMC_Scene::domodal: a GOTO from the
            // new scene's __INIT__ or ONINIT is dropped.
            pendingScene = null;
        }
    }

    public boolean hasPendingTransition() {
        return pendingEpisode != null || pendingScene != null;
    }

    /** Loads the episode and enters its start scene directly. */
    private void enterEpisode(EpisodeVariable episode) {
        String startScene = resolveStartScene(episode);
        if (startScene == null
                || !(definitionContext.getVariable(startScene) instanceof SceneVariable scene)) {
            Gdx.app.error("Game", "Episode '" + episode.name() + "' has no valid starting scene");
            return;
        }
        leaveCurrentScene();
        loadEpisode(episode);
        enterScene(scene);
    }

    private void switchToScene(SceneVariable scene) {
        EpisodeVariable owner = findEpisodeForScene(scene.name());
        if (owner == null) {
            Gdx.app.error("Game", "Scene '" + scene.name() + "' not found in any episode's SCENES list");
        }
        leaveCurrentScene();
        if (owner != null && !owner.name().equals(currentEpisode)) {
            loadEpisode(owner);
        }
        enterScene(scene);
    }

    /** Remembers the scene being left as the episode's latest scene. */
    private void leaveCurrentScene() {
        if (currentSceneVariable != null) {
            latestScene.put(currentEpisode, currentSceneVariable.name());
        }
    }

    private void enterScene(SceneVariable scene) {
        currentHistory().add(scene);
        loadScene(scene);
    }

    private List<SceneVariable> currentHistory() {
        return sceneHistory.computeIfAbsent(currentEpisode, ignored -> new ArrayList<>());
    }

    private EpisodeVariable findEpisodeForScene(String sceneName) {
        for (String episodeName : applicationVariable.episodeNames()) {
            Variable epVar = definitionContext.getVariable(episodeName);
            if (epVar instanceof EpisodeVariable episode && episode.sceneNames().contains(sceneName)) {
                return episode;
            }
        }
        return null;
    }

    private String resolveStartScene(EpisodeVariable episode) {
        if (!episode.startWith().isEmpty()) {
            if (!episode.sceneNames().contains(episode.startWith())) {
                Gdx.app.error("Game", "EPISODE '" + episode.name() + "' STARTWITH references unknown scene: '"
                        + episode.startWith() + "'. Available scenes: " + episode.sceneNames());
                return null;
            }
            return episode.startWith();
        }
        return episode.sceneNames().isEmpty() ? null : episode.sceneNames().get(0);
    }

    private void showErrorInApplicationDef() {
        showStartupError("Cannot determine starting scene. Check Application.def for invalid STARTWITH values.", "Invalid startup parameters. Check Application.def or press F9 to change scene.");
    }

    private void showErrorWrongMedia() {
        showStartupError("Wrong media type used.", "Invalid startup parameters. The input data format is invalid. Currently, only directories and ISO images are supported. Please select a different source.");
    }

    private void showStartupError(String logMessage, String title) {
        Gdx.app.error("Game", logMessage);

        SceneVariable errorScene = new SceneVariable("__ERROR__");
        currentSceneVariable = errorScene;
        currentScene = errorScene.name();

        currentEpisodeVariable = new EpisodeVariable("__ERROR_EPISODE__", List.of(errorScene.name()), "", Map.of());
        currentEpisode = currentEpisodeVariable.name();

        currentEpisodeContext = new Context(new ExecutionContext(), currentApplicationContext != null ? currentApplicationContext : definitionContext);
        currentEpisodeContext.setGame(this);

        setCurrentSceneContext(new Context(new ExecutionContext(), currentEpisodeContext));
        currentSceneContext.setGame(this);

        TextVariable errorText = new TextVariable("__STARTUP_ERROR__");
        errorText.state().text = title;
        errorText.state().visible = true;
        errorText.state().toCanvas = true;
        errorText.state().priority = Integer.MAX_VALUE;
        errorText.state().rect = new CanvasRect(100, 50, 700, 150);
        errorText.state().hJustify = "CENTER";
        errorText.state().vJustify = "CENTER";
        currentSceneContext.setVariable("__STARTUP_ERROR__", errorText);
    }

    private void loadEpisode(EpisodeVariable episode) {
        if (!Objects.equals(currentEpisode, episode.name())) {
            String epPath = variablePaths.get(episode.name());
            if(epPath == null) {
                currentEpisodeContext = new Context(new ExecutionContext(), currentApplicationContext);
                currentEpisodeContext.setGame(this);
                currentEpisodeVariable = episode;
                currentResourceDirectory = currentApplicationContext != null ? directoryOf(currentApplicationFile) : DANE_ROOT;
                Gdx.app.log("Game", "Episode " + episode.name() + " doesn't have PATH attribute. Skipping...");
                return;
            }
            Gdx.app.log("Game", "Loading episode " + episode.name());
            try {
                currentEpisode = episode.name();
                currentEpisodeVariable = episode;
                currentEpisodeContext = new Context(new ExecutionContext(), currentApplicationContext);
                currentEpisodeContext.setGame(this);
                currentEpisodeContext.setIniSection(episode.name().toUpperCase());
                currentEpisodeFile = epPath;
                currentResourceDirectory = epPath;
                String episodeFile = epPath + "/" + episode.name() + ".cnv";

                if(vfs.exists(episodeFile)) {
                    try (InputStream is = vfs.openRead(episodeFile)) {
                        cnvParser.parse(is, episode.name() + ".cnv", currentEpisodeContext);
                    } catch (NullPointerException e) {
                        Gdx.app.error("Game", "Error while loading episode " + episode.name() + ":\n" + e.getMessage());
                    }
                }
                else {
                    Gdx.app.error("Game", "Episode " + episode.name() + " doesn't have preload scripts. Continue without it.");
                }

                // Get first scene name
                String resolved = resolveStartScene(episode);
                if (resolved == null) {
                    Gdx.app.error("Game", "Episode '" + episode.name() + "' has no valid starting scene. Aborting episode load.");
                    return;
                }
                currentScene = resolved;

                runInit(currentEpisodeContext);

            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }
    }

    private void loadScene(SceneVariable scene) {
        long musicRequestsBeforeLoad = sceneMusicRequests;
        stopAllSounds();
        quadTree.clear();
        collisionMonitoredVariables.clear();
        dirtyCollisionObjects.clear();
        collisionMap.clear();
        clearPastedGraphics();
        if(inputManager != null) {
            inputManager.setActiveButton(null);
        }
        Gdx.app.log("Game", "Loading scene " + scene.name());
        try {
            setCurrentSceneContext(new Context(new ExecutionContext(), currentEpisodeContext));
            currentSceneContext.setGame(this);
            currentSceneContext.setIniSection(scene.name().toUpperCase());

            String scenePath = variablePaths.get(scene.name());
            String sceneFile = scenePath == null ? null : scenePath + "/" + scene.name() + ".cnv";
            currentSceneFile = scenePath;
            currentResourceDirectory = scenePath != null ? scenePath : (currentEpisodeFile != null ? currentEpisodeFile : DANE_ROOT);
            currentScene = scene.name();

            currentSceneVariable = scene;

            if(sceneFile != null && vfs.exists(sceneFile)) {
                try (InputStream is = vfs.openRead(sceneFile)) {
                    cnvParser.parse(is, scene.name() + ".cnv", currentSceneContext);
                } catch (NullPointerException e) {
                    Gdx.app.error("Game", "Error while loading scene " + scene.name() + ":\n" + e.getMessage());
                }
            }
            else {
                Gdx.app.error("Game", "Scene " + scene.name() + " doesn't have preload scripts. Continue without it.");
            }

            // Load and play scene music
            try {
                if (!scene.music().isEmpty()) {
                    startSceneMusic(scene.music(), scene.musicVolume());
                }
            } catch (GdxRuntimeException e) {
                Gdx.app.error("Game", "Error while loading music for scene " + scene.name() + ". Continue without it.");
            }

            // Load background image
            loadBackgroundImage(scene);

            populateQuadTree(currentSceneContext);

            runInit(currentSceneContext);

            // ARCADE selects its track in __INIT__ with STARTMUSIC. Keep the
            // previous track until the new scene has had a chance to request it;
            // startSceneMusic handles both reuse and replacement of actual audio.
            if (sceneMusicRequests == musicRequestsBeforeLoad && currentSceneMusic != null) {
                currentSceneMusic.stop();
                currentSceneMusic = null;
            }
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private Music loadMusic(String musicFile) {
        return musicCache.computeIfAbsent(musicFile, key -> {
            try {
                String vfsPath = FileUtils.resolveVfsPath(this, musicFile);
                Music music = Gdx.audio.newMusic(getAudioFileHandle(vfsPath));
                if (music != null) {
                    music.setLooping(true);
                }
                return music;
            } catch (Exception e) {
                Gdx.app.error("Game", "Error loading music via VFS: " + musicFile, e);
                return null;
            }
        });
    }

    public void startSceneMusic(String musicFile, int volume) {
        if (musicFile == null || musicFile.isEmpty()) {
            return;
        }

        String path = musicFile.startsWith("$") ? musicFile : "$\\" + musicFile;
        Music nextMusic = loadMusic(path);
        if (nextMusic == null) {
            return;
        }

        sceneMusicRequests++;

        if (currentSceneMusic != null && currentSceneMusic != nextMusic && currentSceneMusic.isPlaying()) {
            currentSceneMusic.stop();
        }

        nextMusic.setLooping(true);
        nextMusic.setVolume(volume / 1000.0f);
        if (!nextMusic.isPlaying()) {
            nextMusic.play();
        }
        currentSceneMusic = nextMusic;
    }

    private void loadBackgroundImage(SceneVariable scene) {
        if (scene.background().isEmpty()) {
            setCurrentBackgroundImage(null);
            return;
        }
        try {
            String bgFile = scene.background();
            ImageVariable backgroundImage = new ImageVariable("__BACKGROUND__", bgFile);
            String vfsPath = FileUtils.resolveVfsPath(this, bgFile);
            try (InputStream is = vfs.openRead(vfsPath)) {
                ImageLoader.loadImage(backgroundImage, is);
            }
            backgroundImage.state().updateRect();
            setCurrentBackgroundImage(backgroundImage);
        } catch (Exception e) {
            Gdx.app.error("Game", "Error loading background for scene " + scene.name() + " via VFS", e);
            setCurrentBackgroundImage(null);
        }
    }

    private void populateQuadTree(Context context) {
        for(Variable variable : context.getGraphicsVariables().values()) {
            if(variable instanceof ImageVariable img) {
                if (img.state().monitorCollision) {
                    addCollisionMonitor(variable);
                }
            } else if(variable instanceof AnimoVariable animo) {
                if (animo.isMonitorCollision()) {
                    addCollisionMonitor(variable);
                }
            }
        }
        Gdx.app.log("Game", "QuadTree populated, " + collisionMonitoredVariables.size() + " variables monitored");
    }

    private void runInit(Context context) {
        // CNVParser already runs ONINIT signals during parseFile().
        // Some data sets also define a __INIT__ behaviour, so run it explicitly when present.
        Variable initVar = context.getVariable("__INIT__");
        if (initVar == null) {
            return;
        }

        if (initVar instanceof BehaviourVariable initBehaviour) {
            try {
                ASTInterpreter interpreter = new ASTInterpreter(context);
                interpreter.runBehaviour("__INIT__", initBehaviour, initBehaviour, List.of());
            } catch (Exception e) {
                Gdx.app.error("Game", "Error while running __INIT__ BEHAVIOUR: " + e.getMessage(), e);
            }
        }
    }

    /**
     * Parses and runs an ad-hoc BlooMoo script string in the current scene
     * context, using the same machinery as scene behaviours. Used by the debug
     * scene loader (ARCADE / CUTSCENE) and future custom-script tooling.
     *
     * <p>Must be called on the render thread — the script may trigger a scene
     * transition (GOTO), which touches GL.
     *
     * @return {@code true} if the script ran without throwing.
     */
    public boolean runScript(String code) {
        if (code == null || code.trim().isEmpty()) {
            return false;
        }
        try {
            BehaviourVariable behaviour = BehaviourVariable.fromScript("__SCRIPT__", code, Map.of());
            ASTInterpreter interpreter = new ASTInterpreter(currentSceneContext);
            interpreter.runBehaviour("__SCRIPT__", behaviour, behaviour, List.of());
            return true;
        } catch (Exception e) {
            Gdx.app.error("Game", "Error while running script: " + e.getMessage(), e);
            return false;
        }
    }

    private static String directoryOf(String vfsPath) {
        if (vfsPath == null || vfsPath.isEmpty()) return DANE_ROOT;
        int slash = vfsPath.replace('\\', '/').lastIndexOf('/');
        return slash >= 0 ? vfsPath.substring(0, slash) : DANE_ROOT;
    }

    private void persistGameINI() {
        if (gameINI == null || relativeIniPath == null) return;
        try (OutputStream os = vfs.openWrite(relativeIniPath)) {
            gameINI.store(os);
        } catch (IOException e) {
            Gdx.app.error("Game", "Failed to save INI via VFS: " + e.getMessage());
        }
    }

    // method for release data from memory
    public void dispose() {
        if (traceRecorder != null) traceRecorder.close();
        persistGameINI();

        // Dispose background image
        if (currentBackgroundImage != null) {
            currentBackgroundImage.state().dispose();
        }

        clearPastedGraphics();

        // Dispose music
        for (Music music : musicCache.values()) {
            if (music != null) {
                music.dispose();
            }
        }
        musicCache.clear();

        // Dispose graphics variables
        for(String key : definitionContext.getVariables().keySet()) {
            Variable variable = definitionContext.getVariable(key);
            if(variable instanceof ImageVariable img) {
                img.state().dispose();
            } else if(variable instanceof AnimoVariable animo) {
                for(Image image : animo.getImages()) {
                    if(image.isLoaded() && image.getImageTexture() != null) {
                        image.getImageTexture().dispose();
                    }
                }
            }
        }
    }

    /** Attribute under which {@code CNVParser} records the declaring object's INI section. */
    public static final String INI_SECTION_ATTRIBUTE = "__INI_SECTION__";

    /**
     * INI section of a variable: the name of the APPLICATION/EPISODE/SCENE whose
     * script declared it (original: {@code getName(owner)}), recorded at parse time.
     * Falls back to the legacy lookup for variables created outside a parsed file.
     */
    public String iniSectionFor(Context context, String variableName) {
        if (context != null) {
            String declared = context.getAttributeInHierarchy(variableName, INI_SECTION_ATTRIBUTE);
            if (declared != null) return declared;
        }
        return findINISectionForVariable(variableName.toUpperCase());
    }

    public String findINISectionForVariable(String variableName) {
        if (gameINI == null) {
            return currentScene.toUpperCase();
        }

        // Section hierarchy
        String[] sectionsToCheck = new String[] {
                currentScene.toUpperCase(),
                currentEpisode.toUpperCase(),
                applicationVariable.name().toUpperCase()
        };

        String existingSection = gameINI.findSectionForKey(sectionsToCheck, variableName);

        if(existingSection != null)
            return existingSection;

        return currentScene.toUpperCase();
    }

    /**
     * Returns an independent snapshot of the fixed 800x600 logical canvas.
     * The caller owns the returned pixmap and must dispose it.
     */
    public Pixmap captureCanvas() {
        if (emulator == null || emulator.getRenderManager() == null) {
            return null;
        }
        return emulator.getRenderManager().captureLogicalCanvas();
    }

    /**
     * Composes the logical canvas now, so a later {@link #captureCanvas()} in
     * the same script sees visibility changes made before this call.
     */
    public void redrawCanvas() {
        if (emulator == null || emulator.getRenderManager() == null) {
            return;
        }
        emulator.getRenderManager().redrawLogicalCanvas();
    }

    // ========================================
    // COLLISION TRACKING
    // ========================================

    public boolean isColliding(EngineVariable a, EngineVariable b) {
        Set<EngineVariable> set = collisionMap.get(a);
        return set != null && set.contains(b);
    }

    public void setColliding(EngineVariable a, EngineVariable b) {
        if (isColliding(a, b)) {
            return;
        }
        collisionMap.computeIfAbsent(a, k -> Collections.newSetFromMap(new IdentityHashMap<>())).add(b);
        emitCollisionSignal(a, "ONCOLLISION", b.getName());
    }

    public void releaseColliding(EngineVariable a, EngineVariable b) {
        if (!isColliding(a, b)) {
            return;
        }
        Set<EngineVariable> set = collisionMap.get(a);
        if (set != null) {
            set.remove(b);
            if (set.isEmpty()) {
                collisionMap.remove(a);
            }
        }

        emitCollisionSignal(a, "ONCOLLISIONFINISHED", b.getName());
    }

    public void markCollisionDirty(EngineVariable variable) {
        if (collisionMonitoredVariables.contains(variable)) {
            dirtyCollisionObjects.add(variable);
        }
    }

    public Set<EngineVariable> getDirtyCollisionObjects() {
        return dirtyCollisionObjects;
    }

    public void addCollisionMonitor(EngineVariable variable) {
        if (!collisionMonitoredVariables.add(variable)) {
            return;
        }
        quadTree.insert(variable);
    }

    public void removeCollisionMonitor(EngineVariable variable) {
        for (EngineVariable other : getCollidingWith(variable)) {
            releaseColliding(variable, other);
        }
        collisionMonitoredVariables.remove(variable);
        quadTree.remove(variable);
    }

    public void rebuildCollisionQuadTree() {
        quadTree.clear();
        for (EngineVariable variable : collisionMonitoredVariables) {
            quadTree.insert(variable);
        }
    }

    public Set<EngineVariable> getCollidingWith(EngineVariable variable) {
        Set<EngineVariable> set = collisionMap.get(variable);
        if (set == null || set.isEmpty()) {
            return Set.of();
        }
        Set<EngineVariable> snapshot = Collections.newSetFromMap(new IdentityHashMap<>());
        snapshot.addAll(set);
        return snapshot;
    }

    private void emitCollisionSignal(EngineVariable variable, String signalName, String otherName) {
        String normalizedName = otherName.toUpperCase(Locale.ROOT);
        if (variable instanceof Variable v2Var) {
            v2Var.emitSignal(signalName, new StringValue(normalizedName),
                new StringValue(v2Var.name()), new StringValue(normalizedName));
        }
    }

    // ========================================
    // GETTERS AND SETTERS
    // ========================================

    public SceneVariable getCurrentSceneVariable() {
        // SCENE is immutable: script setters replace its record in the context.
        // Input must read that canonical record, not the scene-load snapshot.
        if (currentSceneVariable != null && currentSceneContext != null
                && currentSceneContext.getVariable(currentSceneVariable.name()) instanceof SceneVariable scene) {
            return scene;
        }
        return currentSceneVariable;
    }

    public void setCurrentSceneVariable(SceneVariable currentSceneVariable) {
        this.currentSceneVariable = currentSceneVariable;
    }

    public ImageVariable getCurrentBackgroundImage() {
        return currentBackgroundImage;
    }

    public void setCurrentBackgroundImage(ImageVariable backgroundImage) {
        this.currentBackgroundImage = backgroundImage;
        backgroundPositionX = 0;
        backgroundPositionY = 0;
    }

    public int getBackgroundPositionX() {
        return backgroundPositionX;
    }

    public int getBackgroundPositionY() {
        return backgroundPositionY;
    }

    public void setBackgroundPosition(int x, int y) {
        backgroundPositionX = x;
        backgroundPositionY = y;
    }

    public void moveBackground(int deltaX, int deltaY) {
        backgroundPositionX += deltaX;
        backgroundPositionY += deltaY;
    }

    public List<PastedGraphic> getPastedGraphics() {
        return pastedGraphics;
    }

    public void addPastedGraphic(PastedGraphic graphic) {
        pastedGraphics.add(graphic);
    }

    public void clearPastedGraphics() {
        for (PastedGraphic p : pastedGraphics) p.dispose();
        pastedGraphics.clear();
    }

    public Music getCurrentSceneMusic() {
        return currentSceneMusic;
    }

    public GameContext getDefinitionContext() {
        return definitionContext;
    }

    public GameEntry getGame() {
        return game;
    }

    public CompatibilityProfile getCompatibilityProfile() {
        return compatibilityProfile;
    }

    public void setGamePath(GameEntry game) {
        this.game = game;
        refreshCompatibilityProfile();
    }

    /**
     * Resolves the profile once per game and publishes it as the ambient one.
     * Resolving involves parsing the DLL version and hashing lookups, so it must
     * not happen per value conversion — the interpreter reads the profile on
     * every arithmetic node.
     */
    private void refreshCompatibilityProfile() {
        compatibilityProfile = CompatibilityProfile.from(game);
        Compatibility.install(compatibilityProfile);
    }

    public void setDefinitionContext(GameContext definitionContext) {
        this.definitionContext = (Context) definitionContext;
    }

    public String getCurrentScene() {
        return currentScene;
    }

    public void setCurrentScene(String currentScene) {
        this.currentScene = currentScene;
    }

    public GameContext getCurrentSceneContext() {
        return currentSceneContext;
    }

    public void setCurrentSceneContext(GameContext currentSceneContext) {
        if (this.currentSceneContext != currentSceneContext) scenePlayback.sceneChanged();
        this.currentSceneContext = (Context) currentSceneContext;
    }

    /**
     * Gets the current language code (e.g., "POL", "HUN", "CZE").
     *
     * @return Current language code
     */
    public String getLanguage() {
        return currentLanguage;
    }

    /**
     * Sets the current language code.
     * Also updates ApplicationVariable if present.
     *
     * @param language Language code (e.g., "POL", "HUN", "CZE")
     */
    public void setLanguage(String language) {
        this.currentLanguage = language;
        vfs.setLanguage(language);

        // Sync with ApplicationVariable — create updated record if needed
        if (applicationVariable != null && currentApplicationContext != null) {
            ApplicationVariable updated = applicationVariable.withLanguage(language);
            currentApplicationContext.setVariable(applicationVariable.name(), updated);
            applicationVariable = updated;
        }

        Gdx.app.log("Game", "Language set to: " + language);
    }

    public GameContext getCurrentApplicationContext() {
        return currentApplicationContext;
    }

    public GameContext getCurrentEpisodeContext() {
        return currentEpisodeContext;
    }

    public String getCurrentResourceDirectory() {
        if (currentResourceDirectory != null && !currentResourceDirectory.isEmpty()) {
            return currentResourceDirectory;
        }
        if (currentSceneFile != null && !currentSceneFile.isEmpty()) {
            return currentSceneFile;
        }
        if (currentEpisodeFile != null && !currentEpisodeFile.isEmpty()) {
            return currentEpisodeFile;
        }
        if (currentApplicationFile != null && !currentApplicationFile.isEmpty()) {
            return directoryOf(currentApplicationFile);
        }
        return DANE_ROOT;
    }

    /** EPISODE^GETLATESTSCENE: the scene the given episode unloaded last, or "" when none. */
    public String getLatestScene(String episodeName) {
        return latestScene.getOrDefault(episodeName, "");
    }

    public Map<String, Music> getMusicCache() {
        return musicCache;
    }

    public void setMusicCache(Map<String, Music> musicCache) {
        this.musicCache = musicCache;
    }

    public VFS getVfs() {
        return vfs;
    }

    /**
     * Returns a FileHandle for an audio asset that any libGDX backend can
     * load. On Android this materializes VFS bytes into a per-game cache;
     * elsewhere it returns a VFS handle directly. See {@link AudioFileResolver}.
     */
    public FileHandle getAudioFileHandle(String vfsPath) {
        if (Gdx.app == null || Gdx.app.getType() != Application.ApplicationType.Android) {
            return vfs.getFileHandle(vfsPath);
        }
        return AudioFileResolver.resolveForPlayback(vfs, game.getStorageId(), vfsPath);
    }

    public INIManager getGameINI() {
        return gameINI;
    }

    public void setGameINI(INIManager gameINI) {
        this.gameINI = gameINI;
    }

    public ApplicationVariable getApplicationVariable() {
        return applicationVariable;
    }

    public long getEngineTimeMs() {
        return legacyClock.nowMillis();
    }

    public LegacyClock getLegacyClock() {
        return legacyClock;
    }

    public ScenePlaybackController getScenePlayback() {
        return scenePlayback;
    }

    public long getTimerTimeMs() {
        return scenePlayback.timerTime(getEngineTimeMs());
    }

    public List<EngineVariable> getPlayingAudios() {
        return playingAudios;
    }

    /** Registers a sound for ONFINISHED polling, at most once. */
    public void registerPlayingAudio(EngineVariable audio) {
        if (!playingAudios.contains(audio)) {
            playingAudios.add(audio);
        }
    }

    public void setPlayingAudios(List<EngineVariable> playingAudios) {
        this.playingAudios = playingAudios;
    }

    public void stopAllSounds() {
        stopAllSounds(true);
    }

    public void stopAllSounds(boolean stopBackground) {
        for(EngineVariable ev : new ArrayList<>(playingAudios)) {
            if (ev instanceof SoundVariable sound) {
                if(stopBackground || sound.state().sound != currentSceneMusic) {
                    sound.stop(false);
                }
            }
        }
        playingAudios.clear();
        stopAnimoSfx();
    }

    /**
     * Stops SFX audio playing on AnimoVariables across all active contexts.
     * AnimoVariable SFX are played directly (not via playingAudios), so they
     * need separate cleanup to prevent leaking into the next scene.
     */
    private void stopAnimoSfx() {
        Context[] contexts = { currentSceneContext, currentEpisodeContext, currentApplicationContext };
        for (Context ctx : contexts) {
            if (ctx == null) continue;
            for (Variable var : ctx.getVariables(false).values()) {
                if (var instanceof AnimoVariable animo) {
                    animo.stopSfx();
                }
            }
        }
    }

    public EpisodeVariable getCurrentEpisodeVariable() {
        return currentEpisodeVariable;
    }

    public String getCurrentEpisode() {
        return currentEpisode;
    }

    public QuadTree getQuadTree() {
        return quadTree;
    }

    public Set<EngineVariable> getCollisionMonitoredVariables() {
        return collisionMonitoredVariables;
    }

    public BlooMooEngine getEmulator() {
        return emulator;
    }

    public void setInputManager(InputManager inputManager) {
        this.inputManager = inputManager;
    }

    public InputManager getInputManager() {
        return inputManager;
    }
}
