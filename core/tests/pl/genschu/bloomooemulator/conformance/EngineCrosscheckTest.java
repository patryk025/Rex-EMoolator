package pl.genschu.bloomooemulator.conformance;

import com.badlogic.gdx.Application;
import com.badlogic.gdx.ApplicationLogger;
import com.badlogic.gdx.Gdx;
import com.badlogic.gdx.graphics.OrthographicCamera;
import com.badlogic.gdx.Graphics;
import com.badlogic.gdx.Input;
import com.badlogic.gdx.InputProcessor;
import com.badlogic.gdx.utils.JsonReader;
import com.badlogic.gdx.utils.JsonValue;
import com.badlogic.gdx.utils.JsonWriter;
import com.badlogic.gdx.utils.TimeUtils;
import com.badlogic.gdx.utils.viewport.StretchViewport;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestFactory;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import pl.genschu.bloomooemulator.TestEnvironment;
import pl.genschu.bloomooemulator.engine.Game;
import pl.genschu.bloomooemulator.engine.compatibility.Compatibility;
import pl.genschu.bloomooemulator.engine.compatibility.CompatibilityProfile;
import pl.genschu.bloomooemulator.engine.compatibility.EngineVariant;
import pl.genschu.bloomooemulator.engine.config.EngineConfig;
import pl.genschu.bloomooemulator.engine.filesystem.LocalFileSystem;
import pl.genschu.bloomooemulator.engine.input.InputManager;
import pl.genschu.bloomooemulator.engine.time.LegacyClock;
import pl.genschu.bloomooemulator.engine.trace.TraceRecorder;
import pl.genschu.bloomooemulator.engine.update.UpdateManager;
import pl.genschu.bloomooemulator.interpreter.ast.ASTNode;
import pl.genschu.bloomooemulator.interpreter.ast.ArithmeticNode;
import pl.genschu.bloomooemulator.interpreter.ast.BlockNode;
import pl.genschu.bloomooemulator.interpreter.ast.ComparisonNode;
import pl.genschu.bloomooemulator.interpreter.ast.ConvNode;
import pl.genschu.bloomooemulator.interpreter.ast.LogicalNode;
import pl.genschu.bloomooemulator.interpreter.ast.MethodCallNode;
import pl.genschu.bloomooemulator.interpreter.ast.PointerDerefNode;
import pl.genschu.bloomooemulator.interpreter.ast.VarDefNode;
import pl.genschu.bloomooemulator.interpreter.context.Context;
import pl.genschu.bloomooemulator.interpreter.parser.CodeParser;
import pl.genschu.bloomooemulator.interpreter.runtime.ASTInterpreter;
import pl.genschu.bloomooemulator.interpreter.runtime.ExecutionContext;
import pl.genschu.bloomooemulator.interpreter.values.NullValue;
import pl.genschu.bloomooemulator.interpreter.values.Value;
import pl.genschu.bloomooemulator.interpreter.variable.ArrayVariable;
import pl.genschu.bloomooemulator.interpreter.variable.SceneVariable;
import pl.genschu.bloomooemulator.interpreter.variable.TimerVariable;
import pl.genschu.bloomooemulator.interpreter.variable.Variable;
import pl.genschu.bloomooemulator.interpreter.variable.capabilities.HasInstanceContext;
import pl.genschu.bloomooemulator.loader.CNVParser;
import pl.genschu.bloomooemulator.logic.GameFamilies;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.InflaterInputStream;

import static org.junit.jupiter.api.Assertions.fail;

/**
 * Replays the cases recorded by {@code tools/crosscheck} on the original engine DLLs
 * through the emulator's interpreter and compares every step.
 *
 * <p>Each dynamic test covers one case on a group of engines that recorded identical
 * results and share a compatibility profile. The outcome is PASS (every check matched),
 * PARTIAL, FAIL (nothing matched) or SKIPPED (the engine left nothing to compare).
 * A summary of all outcomes is written to {@code build/reports/crosscheck/}, along with
 * {@code steps.json}: which script API every step exercised and how that step compared.</p>
 *
 * <p>Run with {@code gradlew :core:crosscheck}; the regular {@code test} task excludes it.</p>
 */
@Tag("crosscheck")
class EngineCrosscheckTest {

    enum Outcome { PASS, PARTIAL, FAIL, SKIPPED }

    /** One case on one group of engines. */
    record Verdict(String caseId, List<String> engines, String variant, String gameFamily, Outcome outcome,
                   int stateMatched, int stateChecks, int resultMatched, int resultChecks,
                   List<String> mismatches, List<String> notes, List<StepVerdict> steps) {
        int matched() { return stateMatched + resultMatched; }
        int checks() { return stateChecks + resultChecks; }
    }

    /**
     * How one step compared. Only a step that started from the engine's own state says
     * something about the API it ran, so every later one is {@code tainted}.
     */
    enum StepOutcome {
        /** Same state and same result. */ MATCH,
        /** Same state; the emulator returns a value where the engine returns nothing. */ EXTRA_RETURN,
        /** Same state, any other difference in the result. */ RETURN_DIFFERS,
        /** A watched object changed differently. */ STATE_DIFFERS,
        /** The emulator threw. */ EMULATOR_FAILED,
        /** The engine (or pikhost) crashed, hung or gave up here; nothing to compare. */ ENGINE_FAILED,
        /** An earlier step already diverged or failed. */ TAINTED
    }

    /** {@code api}: what the emulator ran, see {@link #apiOf}. */
    record StepVerdict(int index, StepOutcome outcome, List<String> api) {
    }

    /** What one run produced: the call result, the watched objects and the API used at every step. */
    private record Observation(Map<String, String[]> initial, List<String[]> results, List<Map<String, String[]>> states,
                               List<List<String>> api, String error, int failedStep) {
    }

    private static final Charset ENGINE_CHARSET = Charset.forName("windows-1250");
    private static final List<Verdict> VERDICTS = Collections.synchronizedList(new ArrayList<>());
    private static final Map<String, JsonValue> ENGINES = new LinkedHashMap<>();
    /** Script methods called since the current step began, as TYPE.METHOD. */
    private static final Set<String> CALLED = Collections.synchronizedSet(new LinkedHashSet<>());

    @BeforeAll
    static void boot() {
        TestEnvironment.init();
        previousLogger = Gdx.app.getApplicationLogger();
        Gdx.app.setApplicationLogger(new CallListener());
        Gdx.app.setLogLevel(Application.LOG_DEBUG);
    }

    private static ApplicationLogger previousLogger;

    /**
     * Variable.callMethod announces every call before it looks the method up, so this also
     * sees methods the emulator lacks, and calls made by behaviours and signal handlers.
     */
    private static final class CallListener implements ApplicationLogger {
        private static final Pattern CALL = Pattern.compile("Calling method: (\\S+) for .*", Pattern.DOTALL);

        @Override public void debug(String tag, String message) {
            Matcher call = CALL.matcher(message);
            if (call.matches()) CALLED.add(tag + "." + call.group(1).toUpperCase(Locale.ROOT));
        }

        @Override public void debug(String tag, String message, Throwable exception) { }
        @Override public void log(String tag, String message) { }
        @Override public void log(String tag, String message, Throwable exception) { }
        @Override public void error(String tag, String message) { }
        @Override public void error(String tag, String message, Throwable exception) { }
    }

    @TestFactory
    Stream<DynamicTest> engineCases() throws IOException {
        Path manifestPath = Path.of(System.getProperty("crosscheck.manifest", "../tools/crosscheck/engine-results.json"));
        JsonValue manifest = new JsonReader().parse(Files.readString(manifestPath, StandardCharsets.UTF_8));
        JsonValue engines = manifest.get("engines");
        for (JsonValue engine : engines) ENGINES.put(engine.name(), engine);

        List<DynamicTest> tests = new ArrayList<>();
        for (JsonValue testCase : manifest.get("cases")) {
            for (Map.Entry<String, List<String>> group : groupEngines(testCase, engines).entrySet()) {
                List<String> ids = group.getValue();
                JsonValue engine = engines.get(ids.get(0));
                String name = testCase.getString("id") + " @ " + String.join(", ", ids);
                // A family is only worth naming when it is what sets the group apart.
                String family = ids.stream().map(id -> profileFor(engines.get(id)).gameFamily())
                        .distinct().count() == 1 ? profileFor(engine).gameFamily() : null;
                tests.add(DynamicTest.dynamicTest(name, () -> check(testCase, ids, engine, family)));
            }
        }
        return tests.stream();
    }

    /**
     * Engines that the emulator treats alike (same resolved behaviour) and that recorded
     * the same steps form one group, so a difference shared by many builds is one test.
     */
    private static Map<String, List<String>> groupEngines(JsonValue testCase, JsonValue engines) {
        Map<String, List<String>> groups = new LinkedHashMap<>();
        for (JsonValue result : testCase.get("results")) {
            for (String id : result.get("engines").asStringArray()) {
                JsonValue engine = engines.get(id);
                String key = profileFor(engine).behaviour() + "|" + engine.getString("variant")
                        + "|" + result.getString("status") + "|" + result.get("steps").toJson(JsonWriter.OutputType.json);
                groups.computeIfAbsent(key, k -> new ArrayList<>()).add(id);
            }
        }
        return groups;
    }

    /** The recorded result an engine belongs to. */
    private static JsonValue resultOf(JsonValue testCase, String engineId) {
        for (JsonValue result : testCase.get("results")) {
            if (List.of(result.get("engines").asStringArray()).contains(engineId)) {
                return result;
            }
        }
        throw new IllegalArgumentException("no result for " + engineId);
    }

    /** The profile the emulator would pick for a game shipping this DLL. */
    private static CompatibilityProfile profileFor(JsonValue engine) {
        return new CompatibilityProfile(EngineVariant.valueOf(engine.getString("variant")),
                GameFamilies.familyFor(engine.getString("sha1")));
    }

    private static void check(JsonValue testCase, List<String> engineIds, JsonValue engine, String family) {
        CompatibilityProfile profile = profileFor(engine);
        EngineVariant variant = profile.engine();
        JsonValue recorded = resultOf(testCase, engineIds.get(0));
        List<String> read = List.of(testCase.get("read").asStringArray());
        List<String> steps = List.of(testCase.get("steps").asStringArray());

        List<String> mismatches = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        // Object state and call results are counted apart: a method that returns a value
        // where the engine returns nothing only matters once the call is nested.
        int stateMatched = 0, stateChecks = 0;
        int resultMatched = 0, resultChecks = 0;

        JsonValue recordedSteps = recorded.get("steps");
        String status = recorded.getString("status");
        if (!status.equals("ok")) {
            notes.add("engine " + status + " in " + recorded.getString("stage", "step " + recordedSteps.size()));
        }

        Observation observed = runOnEmulator(testCase, steps, read, profile);
        if (observed.error() != null) {
            notes.add("emulator failed at " + (observed.failedStep() < 0 ? "load" : "step " + observed.failedStep()) + ": " + observed.error());
        }

        for (int i = 0; i < recordedSteps.size(); i++) {
            JsonValue step = recordedSteps.get(i);
            String line = steps.get(i);
            boolean ran = i < observed.results().size();

            resultChecks++;
            String[] expected = pair(step.get("result"));
            String[] actual = ran ? observed.results().get(i) : null;
            if (ran && Objects.equals(describe(expected), describe(actual))) {
                resultMatched++;
            } else {
                mismatches.add(line + " returned " + (ran ? describe(actual) : "<not run>") + ", engine " + describe(expected));
            }

            for (String name : read) {
                if (!isCompared(recorded, name)) continue;
                stateChecks++;
                String[] expectedState = pair(step.get("state").get(name));
                String[] actualState = ran ? observed.states().get(i).get(name) : null;
                if (ran && sameValue(name, expectedState, actualState)) {
                    stateMatched++;
                } else {
                    mismatches.add("after " + line + ": " + name + " = " + (ran ? describe(actualState) : "<not run>")
                            + ", engine " + describe(expectedState));
                }
            }
        }

        int matched = stateMatched + resultMatched;
        int checks = stateChecks + resultChecks;
        Outcome outcome = checks == 0 ? Outcome.SKIPPED
                : matched == checks ? Outcome.PASS
                : matched == 0 ? Outcome.FAIL
                : Outcome.PARTIAL;
        VERDICTS.add(new Verdict(testCase.getString("id"), engineIds, variant.name(), family, outcome,
                stateMatched, stateChecks, resultMatched, resultChecks, mismatches, notes,
                compareSteps(recorded, observed, steps, read)));

        if (Boolean.getBoolean("crosscheck.strict") && (outcome == Outcome.PARTIAL || outcome == Outcome.FAIL)) {
            StringBuilder message = new StringBuilder(outcome + ": state " + stateMatched + "/" + stateChecks
                    + ", results " + resultMatched + "/" + resultChecks);
            notes.forEach(note -> message.append("\n  note: ").append(note));
            mismatches.forEach(mismatch -> message.append("\n  ").append(mismatch));
            fail(message.toString());
        }
    }

    private static List<StepVerdict> compareSteps(JsonValue recorded, Observation observed, List<String> steps, List<String> read) {
        List<StepVerdict> verdicts = new ArrayList<>();
        JsonValue recordedSteps = recorded.get("steps");
        read = read.stream().filter(name -> isCompared(recorded, name)).toList();
        boolean tainted = observed.failedStep() < 0 && observed.error() != null
                || !sameState(recorded.get("initial"), observed.initial(), read);
        for (int i = 0; i < steps.size(); i++) {
            List<String> api = i < observed.api().size() ? observed.api().get(i) : List.of();
            JsonValue step = i < recordedSteps.size() ? recordedSteps.get(i) : null;
            StepOutcome outcome;
            if (step == null || missingState(step, read)) {
                outcome = tainted ? StepOutcome.TAINTED : StepOutcome.ENGINE_FAILED;
                tainted = true;
            } else if (tainted) {
                outcome = StepOutcome.TAINTED;
            } else if (i >= observed.results().size()) {
                outcome = StepOutcome.EMULATOR_FAILED;
                tainted = true;
            } else if (!sameState(step.get("state"), observed.states().get(i), read)) {
                outcome = StepOutcome.STATE_DIFFERS;
                tainted = true;
            } else {
                String[] expected = pair(step.get("result"));
                String[] actual = observed.results().get(i);
                outcome = Objects.equals(describe(expected), describe(actual)) ? StepOutcome.MATCH
                        : expected == null ? StepOutcome.EXTRA_RETURN : StepOutcome.RETURN_DIFFERS;
            }
            verdicts.add(new StepVerdict(i, outcome, api));
        }
        return verdicts;
    }

    private static boolean sameState(JsonValue expected, Map<String, String[]> actual, List<String> read) {
        return read.stream().allMatch(name -> sameValue(name, pair(expected.get(name)), actual.get(name)));
    }

    private static boolean missingState(JsonValue step, List<String> read) {
        return read.stream().anyMatch(name -> !step.get("state").has(name));
    }

    /** A read entry with a call, "X^GETFRAME()", made after every step; see is_probe in crosscheck.py. */
    private static boolean isProbe(String name) {
        return name.contains("^");
    }

    /**
     * An engine that answers a probe with nothing before the first step lacks that getter.
     * It says nothing about the steps then, although the emulator does answer.
     */
    private static boolean isCompared(JsonValue recorded, String name) {
        JsonValue initial = recorded.get("initial");
        return !isProbe(name) || !initial.has(name) || !initial.get(name).isNull();
    }

    /** PIKLIB 6.1 writes logical values in lower case; that is no news in every probe. */
    private static boolean sameValue(String name, String[] expected, String[] actual) {
        if (isProbe(name) && expected != null && actual != null && expected[0].equals("BOOL")) {
            return actual[0].equals("BOOL") && expected[1].equalsIgnoreCase(actual[1]);
        }
        return Objects.equals(describe(expected), describe(actual));
    }

    private static Map<String, String[]> stateOf(Context context, List<String> read) {
        Map<String, String[]> state = new LinkedHashMap<>();
        for (String name : read) {
            if (isProbe(name)) {
                state.put(name, probe(context, name));
                continue;
            }
            Variable variable = readable(context, name);
            state.put(name, variable == null ? null
                    : new String[]{typeName(variable.getTypeName()), stateText(variable)});
        }
        return state;
    }

    private static String[] probe(Context context, String call) {
        try {
            return pair(execute(context, call));
        } catch (Exception | AssertionError error) {
            return new String[]{"ERROR", error.toString()};
        }
    }

    /**
     * The script API one step ran: TYPE.METHOD for method calls, "@.IF" for statements,
     * "[].+" for the operators written in the step itself (those inside a behaviour's code
     * are not seen, nor is @CONV there), "TIMER.ONTICK" for a TICK step, "WINDOW.FRAME"
     * for one in a scene with a window, where animations and sounds move too, "WINDOW.MOUSE"
     * for a MOUSE step.
     */
    private static List<String> apiOf(String line, Set<String> called, Set<String> statements, boolean window) {
        Set<String> api = new LinkedHashSet<>();
        if (TICK_STEP.matcher(line).matches()) {
            api.add(window ? "WINDOW.FRAME" : "TIMER.ONTICK");
        } else if (MOUSE_STEP.matcher(line).matches()) {
            api.add("WINDOW.MOUSE");
        } else {
            try {
                collectOperators(CodeParser.parseCode("{" + line + ";}"), api);
            } catch (RuntimeException ignored) {
                // The step itself reports a line that does not parse.
            }
        }
        api.addAll(statements);
        api.addAll(called);
        return List.copyOf(api);
    }

    private static void collectOperators(ASTNode node, Set<String> api) {
        switch (node) {
            case BlockNode n -> n.statements().forEach(s -> collectOperators(s, api));
            case MethodCallNode n -> {
                collectOperators(n.target(), api);
                n.arguments().forEach(a -> collectOperators(a, api));
            }
            case PointerDerefNode n -> collectOperators(n.expression(), api);
            case VarDefNode n -> { if (n.initialValue() != null) collectOperators(n.initialValue(), api); }
            case ConvNode n -> { api.add("@.CONV"); collectOperators(n.variable(), api); }
            case ArithmeticNode n -> { api.add("[]." + n.operator().symbol()); collectOperators(n.left(), api); collectOperators(n.right(), api); }
            case ComparisonNode n -> { api.add("[]." + n.operator().symbol()); collectOperators(n.left(), api); collectOperators(n.right(), api); }
            case LogicalNode n -> { api.add("[]." + n.operator().symbol()); collectOperators(n.left(), api); collectOperators(n.right(), api); }
            case null, default -> { }
        }
    }

    private static final Pattern STATEMENT = Pattern.compile("\\s*@([A-Za-z]+).*", Pattern.DOTALL);

    /** The @ statements of every step, from a trace with a "step" boundary before each one. */
    private static List<Set<String>> statementsOf(Path trace) throws IOException {
        List<Set<String>> steps = new ArrayList<>();
        for (String text : Files.readAllLines(trace, StandardCharsets.UTF_8)) {
            JsonValue event = new JsonReader().parse(text);
            String kind = event.getString("kind");
            if (kind.equals("step")) {
                steps.add(new LinkedHashSet<>());
            } else if (kind.equals("enter") && !steps.isEmpty()) {
                String statement = switch (event.getString("nodeType")) {
                    case "IfNode" -> "IF";
                    case "LoopNode" -> "LOOP";
                    case "WhileNode" -> "WHILE";
                    case "ReturnNode" -> "RETURN";
                    case "BreakNode" -> "BREAK";
                    case "OneBreakNode" -> "ONEBREAK";
                    case "VarDefNode" -> {
                        Matcher declared = STATEMENT.matcher(event.getString("snippet", ""));
                        yield declared.matches() ? declared.group(1).toUpperCase(Locale.ROOT) : "?";
                    }
                    default -> null;
                };
                if (statement != null) steps.get(steps.size() - 1).add("@." + statement);
            }
        }
        return steps;
    }

    /** The clock a scene with a window starts at, as in pikhost; 0 would mean "not started" for a sound. */
    private static final long WINDOW_CLOCK_START = 0x00100000;

    private static Observation runOnEmulator(JsonValue testCase, List<String> steps, List<String> read,
                                             CompatibilityProfile profile) {
        if (!testCase.getBoolean("window", false)) {
            return runOnEmulator(testCase, steps, read, profile, new long[]{0});
        }
        // SOUND measures how much it has played with the system clock.
        long[] clock = {WINDOW_CLOCK_START};
        Input realInput = Gdx.input;
        Graphics realGraphics = Gdx.graphics;
        try (MockedStatic<TimeUtils> time = Mockito.mockStatic(TimeUtils.class, Mockito.CALLS_REAL_METHODS)) {
            time.when(TimeUtils::nanoTime).thenAnswer(call -> clock[0] * 1_000_000L);
            return runOnEmulator(testCase, steps, read, profile, clock);
        } finally {
            Gdx.input = realInput;
            Gdx.graphics = realGraphics;
        }
    }

    /** The game's mouse, moved by MOUSE steps on a screen where one pixel is one pixel of the game. */
    private static InputManager mouseOn(Game game) {
        Gdx.input = Mockito.mock(Input.class);
        InputProcessor[] installed = new InputProcessor[1];
        Mockito.doAnswer(call -> installed[0] = call.getArgument(0)).when(Gdx.input).setInputProcessor(Mockito.any());
        Mockito.when(Gdx.input.getInputProcessor()).thenAnswer(call -> installed[0]);
        Gdx.graphics = Mockito.mock(Graphics.class);
        Mockito.when(Gdx.graphics.getWidth()).thenReturn(800);
        Mockito.when(Gdx.graphics.getHeight()).thenReturn(600);
        Mockito.when(Gdx.graphics.getBackBufferWidth()).thenReturn(800);
        Mockito.when(Gdx.graphics.getBackBufferHeight()).thenReturn(600);
        StretchViewport viewport = new StretchViewport(800, 600, new OrthographicCamera());
        viewport.update(800, 600, true);
        InputManager input = new InputManager(viewport, game, new EngineConfig());
        game.setInputManager(input);
        return input;
    }

    private static Observation runOnEmulator(JsonValue testCase, List<String> steps, List<String> read,
                                             CompatibilityProfile profile, long[] clock) {
        String cnv = testCase.getString("cnv");
        boolean window = testCase.getBoolean("window", false);
        List<String[]> results = new ArrayList<>();
        List<Map<String, String[]>> states = new ArrayList<>();
        List<Set<String>> called = new ArrayList<>();
        Map<String, String[]> initial = Map.of();
        String failure = null;
        int failedStep = -1;
        Path directory = null;
        // The engine clock moves only on TICK steps, as pikhost's does.
        try {
            Context context = new Context(new ExecutionContext());
            Game game;
            UpdateManager updates = null;
            InputManager input = null;
            try {
                directory = gameDirectory(testCase.get("files"), testCase.get("media"));
                game = gameOn(directory, () -> clock[0]);
                context.setGame(game);
                if (window) {
                    game.setCurrentSceneContext(context);
                    updates = new UpdateManager(game, null);
                    game.setCurrentSceneVariable(new SceneVariable("PIKHOST"));
                    input = mouseOn(game);
                }
                // Only now: a Game installs the profile of its own GameEntry, and this one has none.
                Compatibility.install(profile);
                // Plain scripts are decoded with the platform charset, see ScriptDecypher.
                new CNVParser().parse(new ByteArrayInputStream(cnv.getBytes(Charset.defaultCharset())), "crosscheck.cnv", context);
                initial = stateOf(context, read);
            } catch (Exception | AssertionError error) {
                return new Observation(initial, results, states, List.of(), error.toString(), -1);
            }
            Path trace = directory.resolve("crosscheck-trace.jsonl");
            try (TraceRecorder recorder = new TraceRecorder(trace.toFile(), TRACE_LIMIT, Map.of())) {
                context.exec().setTraceRecorder(recorder);
                for (int i = 0; i < steps.size() && failure == null; i++) {
                    recorder.boundary("step", context, clock[0]);
                    CALLED.clear();
                    try {
                        Matcher tick = TICK_STEP.matcher(steps.get(i));
                        Matcher mouse = MOUSE_STEP.matcher(steps.get(i));
                        if (tick.matches()) {
                            clock[0] += Long.parseLong(tick.group(1));
                            if (window) {
                                input.processLegacyInput();
                                updates.pulse();
                            } else {
                                tickTimers(context, game);
                            }
                            results.add(null);
                        } else if (mouse.matches()) {
                            InputProcessor processor = Gdx.input.getInputProcessor();
                            int x = Integer.parseInt(mouse.group(2)), y = Integer.parseInt(mouse.group(3));
                            switch (mouse.group(1)) {
                                case "DOWN" -> processor.touchDown(x, y, 0, Input.Buttons.LEFT);
                                case "UP" -> processor.touchUp(x, y, 0, Input.Buttons.LEFT);
                                default -> {
                                    if (input.isMousePressed()) processor.touchDragged(x, y, 0);
                                    else processor.mouseMoved(x, y);
                                }
                            }
                            input.processLegacyInput();
                            results.add(null);
                        } else {
                            results.add(pair(execute(context, steps.get(i))));
                        }
                    } catch (Exception | AssertionError error) {
                        failure = error.toString();
                        failedStep = i;
                    }
                    Set<String> calledInStep = new LinkedHashSet<>(CALLED);
                    if (window) calledInStep.removeIf(method -> !isInScript(testCase, method));
                    called.add(calledInStep);
                    if (failure == null) states.add(stateOf(context, read));
                }
                if (!recorder.isActive()) {
                    throw new IllegalStateException("trace incomplete: " + recorder.failure());
                }
            }
            if (!Compatibility.current().equals(profile)) {
                throw new IllegalStateException("the replay ran as " + Compatibility.current() + ", not " + profile);
            }
            List<Set<String>> statements = statementsOf(trace);
            List<List<String>> api = new ArrayList<>();
            for (int i = 0; i < called.size(); i++) {
                api.add(apiOf(steps.get(i), called.get(i), statements.get(i), window));
            }
            return new Observation(initial, results, states, api, failure, failedStep);
        } catch (IOException error) {
            throw new IllegalStateException("cannot trace the replay", error);
        } finally {
            Compatibility.reset();
            deleteDirectory(directory);
        }
    }

    private static final long TRACE_LIMIT = 256L << 20;

    /**
     * Whether the case itself calls TYPE.METHOD anywhere. A BUTTON shows and hides its pictures
     * by calling their methods, which the original does not, so they are no part of the step.
     */
    private static boolean isInScript(JsonValue testCase, String method) {
        String call = "^" + method.substring(method.indexOf('.') + 1) + "(";
        return testCase.getString("cnv").contains(call)
                || Stream.of(testCase.get("steps").asStringArray()).anyMatch(step -> step.contains(call));
    }

    /** A clean directory with the case's files, the counterpart of pikhost's working directory. */
    private static Path gameDirectory(JsonValue files, JsonValue media) throws IOException {
        Path directory = Files.createTempDirectory("crosscheck");
        // A game with no scene open resolves relative paths under DANE, and sounds in WAVS.
        Path resources = directory.resolve("DANE");
        if (files != null || media != null) Files.createDirectory(resources);
        if (media != null) {
            for (JsonValue file : media) {
                Path target = (file.name().toUpperCase(Locale.ROOT).endsWith(".WAV") ? directory.resolve("WAVS") : resources).resolve(file.name());
                Files.createDirectories(target.getParent());
                try (InflaterInputStream data = new InflaterInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(file.asString())))) {
                    Files.write(target, data.readAllBytes());
                }
            }
        }
        if (files != null) {
            // Files under common/ (class definitions in common/classes) belong to $COMMON,
            // next to DANE.
            for (JsonValue file : files) {
                boolean common = file.name().replace('\\', '/').toLowerCase(Locale.ROOT).startsWith("common/");
                Path target = (common ? directory : resources).resolve(file.name());
                Files.createDirectories(target.getParent());
                Files.write(target, file.asString().replace("\n", "\r\n").getBytes(ENGINE_CHARSET));
            }
        }
        return directory;
    }

    private static Game gameOn(Path directory, LegacyClock clock) {
        Game game = new Game(null, null, clock);
        LocalFileSystem fileSystem = new LocalFileSystem(directory.toFile());
        game.getVfs().mountAssets(fileSystem);
        game.getVfs().setStorage(fileSystem);
        return game;
    }

    private static void deleteDirectory(Path directory) {
        if (directory == null) {
            return;
        }
        try (Stream<Path> files = Files.walk(directory)) {
            files.sorted(Comparator.reverseOrder()).map(Path::toFile).forEach(File::delete);
        } catch (IOException ignored) {
            // A temp directory left behind harms nothing.
        }
    }

    /** The object's text as pikhost reads it; the engine prints an ARRAY as its elements. */
    private static String stateText(Variable variable) {
        if (variable instanceof ArrayVariable array) {
            return array.elements().stream().map(Value::toDisplayString).collect(Collectors.joining(","));
        }
        return variable.value().toDisplayString();
    }

    /** A step "TICK <ms>": the engine clock moves on by ms and one frame of timers runs. */
    private static final Pattern TICK_STEP = Pattern.compile("TICK (\\d+)");

    /** The mouse with its left button, in a scene with a window. */
    private static final Pattern MOUSE_STEP = Pattern.compile("MOUSE (MOVE|DOWN|UP) (\\d+) (\\d+)");

    /** One frame of timers, as UpdateManager.TimerManager runs it: each timer state once, in scheduling order. */
    private static void tickTimers(Context context, Game game) {
        Set<TimerVariable.TimerState> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Variable variable : new ArrayList<>(context.getTimerVariablesForScheduling())) {
            if (variable instanceof TimerVariable timer && seen.add(timer.state())) {
                Variable canonical = context.getVariable(timer.name());
                TimerVariable target = canonical instanceof TimerVariable own && own.state() == timer.state() ? own : timer;
                target.update(game::getTimerTimeMs);
            }
        }
    }

    /** Runs one script line and returns what the call itself returned. */
    private static Value execute(Context context, String line) {
        // The parser only emits a statement once it reaches its ';'.
        ASTNode parsed = CodeParser.parseCode("{" + line + ";}");
        if (((BlockNode) parsed).statements().isEmpty()) {
            throw new IllegalStateException("parsed to nothing: " + line);
        }
        ASTInterpreter interpreter = new ASTInterpreter(context);
        Value last = null;
        for (ASTNode statement : ((BlockNode) parsed).statements()) {
            last = interpreter.execute(statement).getValue();
        }
        return last;
    }

    private static String[] pair(Value value) {
        if (value == null || value instanceof NullValue) {
            return null;
        }
        return new String[]{typeName(value.getType().name()), value.toDisplayString()};
    }

    private static String[] pair(JsonValue value) {
        if (value == null || value.isNull()) {
            return null;
        }
        return value.asStringArray();
    }

    /**
     * A read name as pikhost's GET takes it: "I|V" is V among the own objects of
     * the class instance I, never an object of the same name further up.
     */
    private static Variable readable(Context context, String name) {
        String[] parts = name.split("\\|");
        Variable variable = context.getVariable(parts[0]);
        for (int i = 1; i < parts.length && variable != null; i++) {
            Context instance = variable instanceof HasInstanceContext owner ? owner.getInstanceContext() : null;
            variable = instance != null && instance.hasLocalVariable(parts[i]) ? instance.getVariable(parts[i]) : null;
        }
        return variable;
    }

    /** The engine reports BOOL where the emulator says BOOLEAN. */
    private static String typeName(String name) {
        return name.equals("BOOLEAN") ? "BOOL" : name;
    }

    private static String describe(String[] value) {
        return value == null ? "nothing" : "\"" + value[1] + "\" (" + value[0] + ")";
    }

    // ------------------------------------------------------------------ report

    @AfterAll
    static void writeReport() throws IOException {
        Gdx.app.setLogLevel(Application.LOG_NONE);
        Gdx.app.setApplicationLogger(previousLogger);
        Path directory = Path.of(System.getProperty("crosscheck.report", "build/reports/crosscheck"));
        Files.createDirectories(directory);
        List<Verdict> verdicts = new ArrayList<>(VERDICTS);
        Files.writeString(directory.resolve("summary.md"), markdown(verdicts), StandardCharsets.UTF_8);
        Files.writeString(directory.resolve("summary.json"), json(verdicts), StandardCharsets.UTF_8);
        Files.writeString(directory.resolve("steps.json"), stepsJson(verdicts), StandardCharsets.UTF_8);
    }

    /** Per-step evidence for the Atlas (ams.tracker --crosscheck), one case per line. */
    private static String stepsJson(List<Verdict> verdicts) {
        JsonValue engines = new JsonValue(JsonValue.ValueType.object);
        ENGINES.forEach((id, engine) -> {
            JsonValue entry = new JsonValue(JsonValue.ValueType.object);
            entry.addChild("variant", new JsonValue(engine.getString("variant")));
            entry.addChild("sha1", new JsonValue(engine.getString("sha1")));
            entry.addChild("sha256", new JsonValue(engine.getString("sha256")));
            engines.addChild(id, entry);
        });
        StringBuilder out = new StringBuilder("{\"schema\":\"crosscheck-steps/1\",\n\"generated\":\"")
                .append(Instant.now()).append("\",\n\"engines\":")
                .append(engines.toJson(JsonWriter.OutputType.json)).append(",\n\"verdicts\":[");
        String separator = "\n";
        for (Verdict verdict : verdicts) {
            JsonValue entry = new JsonValue(JsonValue.ValueType.object);
            entry.addChild("case", new JsonValue(verdict.caseId()));
            entry.addChild("engines", strings(verdict.engines()));
            JsonValue steps = new JsonValue(JsonValue.ValueType.array);
            for (StepVerdict step : verdict.steps()) {
                JsonValue row = new JsonValue(JsonValue.ValueType.object);
                row.addChild("step", new JsonValue(step.index()));
                row.addChild("outcome", new JsonValue(step.outcome().name().toLowerCase(Locale.ROOT)));
                row.addChild("api", strings(step.api()));
                steps.addChild(row);
            }
            entry.addChild("steps", steps);
            out.append(separator).append(entry.toJson(JsonWriter.OutputType.json));
            separator = ",\n";
        }
        return out.append("\n]}\n").toString();
    }

    private static String markdown(List<Verdict> verdicts) {
        Map<Outcome, Integer> totals = new LinkedHashMap<>();
        for (Outcome outcome : Outcome.values()) totals.put(outcome, 0);
        Map<String, Map<Outcome, Integer>> byVariant = new LinkedHashMap<>();
        for (Verdict verdict : verdicts) {
            totals.merge(verdict.outcome(), 1, Integer::sum);
            byVariant.computeIfAbsent(verdict.variant(), v -> new LinkedHashMap<>()).merge(verdict.outcome(), 1, Integer::sum);
        }

        StringBuilder out = new StringBuilder("# Engine crosscheck\n\n");
        out.append("Emulator against the original engines, one row per case and group of engines with identical results.\n\n");
        out.append("| | PASS | PARTIAL | FAIL | SKIPPED |\n|---|---|---|---|---|\n");
        out.append(row("**all**", totals));
        byVariant.forEach((variant, counts) -> out.append(row(variant, counts)));

        out.append("\n| Case | Engines | Outcome | State | Results | First difference |\n|---|---|---|---|---|---|\n");
        for (Verdict verdict : verdicts) {
            // A state difference says more than a return value does, so it is shown first.
            String first = verdict.mismatches().stream().filter(m -> m.startsWith("after ")).findFirst()
                    .orElse(!verdict.mismatches().isEmpty() ? verdict.mismatches().get(0)
                            : !verdict.notes().isEmpty() ? verdict.notes().get(0) : "");
            out.append("| `").append(verdict.caseId()).append("` | ")
                    .append(engineLabel(verdict)).append(" | ")
                    .append(verdict.outcome()).append(" | ")
                    .append(verdict.stateMatched()).append('/').append(verdict.stateChecks()).append(" | ")
                    .append(verdict.resultMatched()).append('/').append(verdict.resultChecks()).append(" | ")
                    .append(first.replace("|", "\\|")).append(" |\n");
        }
        return out.toString();
    }

    private static String row(String label, Map<Outcome, Integer> counts) {
        StringBuilder out = new StringBuilder("| ").append(label);
        for (Outcome outcome : Outcome.values()) out.append(" | ").append(counts.getOrDefault(outcome, 0));
        return out.append(" |\n").toString();
    }

    private static String engineLabel(Verdict verdict) {
        String label = verdict.engines().size() == 1 ? verdict.engines().get(0)
                : verdict.variant() + " x" + verdict.engines().size();
        return verdict.gameFamily() != null ? label + " (" + verdict.gameFamily() + ")" : label;
    }

    private static String json(List<Verdict> verdicts) {
        JsonValue root = new JsonValue(JsonValue.ValueType.array);
        for (Verdict verdict : verdicts) {
            JsonValue entry = new JsonValue(JsonValue.ValueType.object);
            entry.addChild("case", new JsonValue(verdict.caseId()));
            entry.addChild("engines", strings(verdict.engines()));
            entry.addChild("variant", new JsonValue(verdict.variant()));
            if (verdict.gameFamily() != null) entry.addChild("gameFamily", new JsonValue(verdict.gameFamily()));
            entry.addChild("outcome", new JsonValue(verdict.outcome().name()));
            entry.addChild("stateMatched", new JsonValue(verdict.stateMatched()));
            entry.addChild("stateChecks", new JsonValue(verdict.stateChecks()));
            entry.addChild("resultMatched", new JsonValue(verdict.resultMatched()));
            entry.addChild("resultChecks", new JsonValue(verdict.resultChecks()));
            entry.addChild("mismatches", strings(verdict.mismatches()));
            entry.addChild("notes", strings(verdict.notes()));
            root.addChild(entry);
        }
        return root.prettyPrint(JsonWriter.OutputType.json, 120);
    }

    private static JsonValue strings(List<String> values) {
        JsonValue array = new JsonValue(JsonValue.ValueType.array);
        values.forEach(value -> array.addChild(new JsonValue(value)));
        return array;
    }
}
