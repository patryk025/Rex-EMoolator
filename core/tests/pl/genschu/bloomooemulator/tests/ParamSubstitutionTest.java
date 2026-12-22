package pl.genschu.bloomooemulator.tests;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import pl.genschu.bloomooemulator.TestEnvironment;
import pl.genschu.bloomooemulator.builders.ContextBuilder;
import pl.genschu.bloomooemulator.interpreter.ast.BlockNode;
import pl.genschu.bloomooemulator.interpreter.context.Context;
import pl.genschu.bloomooemulator.interpreter.errors.SourceLocation;
import pl.genschu.bloomooemulator.interpreter.variable.ApplicationVariable;
import pl.genschu.bloomooemulator.interpreter.variable.AnimoVariable;
import pl.genschu.bloomooemulator.interpreter.variable.BehaviourVariable;
import pl.genschu.bloomooemulator.interpreter.variable.StringVariable;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static pl.genschu.bloomooemulator.builders.MethodHelper.createMethodContext;

/**
 * $N substitution with objects the original interpreter cannot be recorded with here (an
 * ANIMO, APPLICATION^RUN). Everything else about parameters is in
 * tools/crosscheck/cases/parameters.toml, recorded on the engines.
 */
public class ParamSubstitutionTest {
    private Context ctx;

    @BeforeAll
    static void boot() {
        TestEnvironment.init();
    }

    @BeforeEach
    void setUp() {
        ctx = new ContextBuilder()
                .withVariable("INTEGER", "VARNR", 0)
                .withVariable("STRING", "RESULT", "")
                .build();
    }

    private void defineBehaviour(String name, String script) {
        BehaviourVariable beh = (BehaviourVariable) new BehaviourVariable(
                name, new BlockNode(List.of(), SourceLocation.UNKNOWN), null)
                .withScript(script);
        ctx.setVariable(name, beh);
    }

    private void runTop(String topScript, Object... args) {
        BehaviourVariable top = (BehaviourVariable) new BehaviourVariable(
                "TOP", new BlockNode(List.of(), SourceLocation.UNKNOWN), null)
                .withScript(topScript);
        top.callMethod("RUN", List.of(), createMethodContext(ctx));
    }

    private int readInt(String name) {
        return ((Number) ctx.getVariable(name).value().unwrap()).intValue();
    }

    @Test
    void objectParameterReadsMovingPositionInsideArithmetic() {
        // RiSP, CIEMNOSC.cnv: BEH_FOLLOW uses [$1^GETPOSITIONX()-50].
        // The reported emulator log instead contains REKSIO17C"^GETPOSITIONX()
        // as a string and consequently supplies zero to MERGEALPHA.
        ctx.setVariable("REKSIO17C", new AnimoVariable("REKSIO17C"));
        defineBehaviour("FOLLOW", "{VARNR^SET([$1^GETPOSITIONX()-50]);}");
        runTop("{REKSIO17C^SETPOSITION(300,200);FOLLOW^RUN(REKSIO17C);}");
        assertEquals(250, readInt("VARNR"));

        runTop("{REKSIO17C^SETPOSITION(420,260);FOLLOW^RUN(REKSIO17C);}");
        assertEquals(370, readInt("VARNR"));
    }

    @Test
    void objectParameterPreservesNameInValueAndQuotedPositions() {
        ctx.setVariable("REKSIO17C", new AnimoVariable("REKSIO17C"));
        defineBehaviour("CHILD", "{RESULT^SET($1);}");
        runTop("{CHILD^RUN(REKSIO17C);}");
        assertEquals("REKSIO17C", ctx.getVariable("RESULT").value().toDisplayString());

        defineBehaviour("QUOTED", "{RESULT^SET(\"PREFIX_$1\");}");
        runTop("{QUOTED^RUN(REKSIO17C);}");
        assertEquals("PREFIX_REKSIO17C", ctx.getVariable("RESULT").value().toDisplayString());
    }

    /**
     * RUN indirection through a temp STRING: TOP stashes the real target name
     * "VARNR" in VARSTEMP1 and forwards <em>VARSTEMP1</em> via $1 to APP^RUN. The
     * $1 must resolve to "VARNR" (one deref) before RUN runs SET on it.
     */
    @Test
    void runIndirectionThroughTempStringResolvesToObject() {
        ctx.setVariable("APP", new ApplicationVariable("APP"));
        ctx.setVariable("VARSTEMP1", new StringVariable("VARSTEMP1", "VARNR"));
        defineBehaviour("MID", "{APP^RUN($1,\"SET\",99);}");
        runTop("{MID^RUN(\"VARSTEMP1\");}");
        assertEquals(99, readInt("VARNR"));
    }
}
